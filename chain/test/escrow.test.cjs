const { expect } = require("chai");
const { ethers, network } = require("hardhat");
const fs = require("fs");
const path = require("path");

const OUT = JSON.parse(fs.readFileSync(path.join(__dirname, "../circuit/out.json"), "utf8"));
const coder = ethers.AbiCoder.defaultAbiCoder();
const FEE = ethers.parseEther("0.01");
const AMOUNT = ethers.parseEther("0.25");                // the payment every test message carries unless it says otherwise
const ONE = ethers.parseEther("1");                      // the sender's deposit

// Digests exactly as SPEC.md tells the phones to build them (independent of the contract's helpers).
const voucherDigest = (esc, chainId, id, s, r, amount, fee, exp, payload) => ethers.keccak256(coder.encode(
  ["address", "uint256", "bytes32", "address", "address", "uint256", "uint256", "uint64", "bytes32"],
  [esc, chainId, id, s, r, amount, fee, exp, ethers.keccak256(payload)]));
const hopDigest = (id, prev, hop) => ethers.keccak256(coder.encode(["bytes32", "address", "address"], [id, prev, hop]));
const receiptDigest = (id) => ethers.keccak256(coder.encode(["bytes32", "string"], [id, "delivered"]));
const sign = (w, d) => w.signMessage(ethers.getBytes(d));

const bal = (a) => ethers.provider.getBalance(a.address ?? a);

describe("Fishwire RelayEscrow v3 + TapeOut payout circuit", function () {
  let esc, cpu, id, signers, sender, recipient, relays, chainId, escAddr, treasury;

  beforeEach(async () => {
    signers = await ethers.getSigners();
    [sender, recipient, ...relays] = signers;
    treasury = signers[signers.length - 1];
    const M = await ethers.getContractFactory("MockCircuits");
    cpu = await M.deploy();
    await cpu.tapeout(OUT.netlist, OUT.nIn, OUT.nOut);
    id = 1n;
    const E = await ethers.getContractFactory("RelayEscrow");
    esc = await E.deploy(await cpu.getAddress(), id, OUT.netlistHash, treasury.address);
    escAddr = await esc.getAddress();
    chainId = (await ethers.provider.getNetwork()).chainId;
    await esc.connect(sender).deposit({ value: ethers.parseEther("1") });
  });

  async function build(hops, opts = {}) {
    const msgId = ethers.hexlify(ethers.randomBytes(32));
    const payload = ethers.toUtf8Bytes(opts.text || "hello from the valley");
    const now = (await ethers.provider.getBlock("latest")).timestamp;
    const expiry = BigInt(now + 3600);
    const fee = opts.fee ?? FEE;
    const amount = opts.amount ?? AMOUNT;
    const to = opts.recipient || recipient;
    const sigSigner = opts.voucherSigner || sender;
    const senderSig = await sign(sigSigner, voucherDigest(escAddr, chainId, msgId, sender.address, to.address, amount, fee, expiry, payload));
    const hopSigs = [];
    let prev = sender.address;
    for (let i = 0; i < hops.length; i++) {
      const w = (opts.forgeHop === i) ? relays[7] : hops[i];
      hopSigs.push(await sign(w, hopDigest(msgId, prev, hops[i].address)));
      prev = hops[i].address;
    }
    const gw = hops.length ? hops[hops.length - 1] : sender;
    const args = [msgId, sender.address, to.address, amount, fee, expiry, payload, senderSig, hops.map(h => h.address), hopSigs];
    return { msgId, args, gw, expiry, payload };
  }

  // everything the escrow owes (deposits + pull balances) must equal the coins it holds
  async function solvent(who) {
    let owed = await esc.deposits(sender.address);
    for (const a of new Set([treasury.address, ...who.map(w => w.address ?? w)])) owed += await esc.balances(a);
    expect(await bal(escAddr)).to.equal(owed);
  }

  // put a test contract's code at a signer's address: a recipient that has a key (signs the receipt) and code
  async function codeAt(signer, contract) {
    await network.provider.send("hardhat_setCode", [signer.address, await ethers.provider.getCode(await contract.getAddress())]);
    return contract.attach(signer.address);
  }

  it("circuit: on-chain mock evaluator matches all 256 vectors", async () => {
    for (const [x, want] of OUT.vectors) {
      const o = await cpu.eval(id, ethers.toBeHex(x, 1));
      expect(Number(o)).to.equal(want);
    }
  });

  it("digests in SPEC match the contract helpers", async () => {
    const { msgId, args, payload } = await build([relays[0]]);
    expect(await esc.voucherDigest(msgId, sender.address, recipient.address, AMOUNT, FEE, args[5], payload))
      .to.equal(voucherDigest(escAddr, chainId, msgId, sender.address, recipient.address, AMOUNT, FEE, args[5], payload));
    // the voucher preimage is 9 x 32 = 288 bytes with amount in word 5 and fee in word 6
    const pre = coder.encode(["address", "uint256", "bytes32", "address", "address", "uint256", "uint256", "uint64", "bytes32"],
      [escAddr, chainId, msgId, sender.address, recipient.address, AMOUNT, FEE, args[5], ethers.keccak256(payload)]);
    expect(ethers.dataLength(pre)).to.equal(288);
    expect(BigInt(ethers.dataSlice(pre, 160, 192))).to.equal(AMOUNT);
    expect(BigInt(ethers.dataSlice(pre, 192, 224))).to.equal(FEE);
    expect(await esc.hopDigest(msgId, sender.address, relays[0].address)).to.equal(hopDigest(msgId, sender.address, relays[0].address));
    expect(await esc.receiptDigest(msgId)).to.equal(receiptDigest(msgId));
  });

  for (const n of [1, 2, 3]) {
    it(`happy path, ${n} hop(s): posted, receipt, the amount reaches the recipient and the circuit pays the path`, async () => {
      const hops = relays.slice(0, n);
      const { msgId, args, gw, payload } = await build(hops);
      await expect(esc.connect(gw).post(...args)).to.emit(esc, "Posted").withArgs(msgId, sender.address, recipient.address, AMOUNT, FEE, args[5], ethers.hexlify(payload), hops.map(h => h.address));
      expect(await esc.deposits(sender.address)).to.equal(ONE - AMOUNT - FEE);       // amount + fee locked
      const r0 = await bal(recipient), e0 = await bal(escAddr);
      const tx = await esc.connect(relays[9]).settle(msgId, await sign(recipient, receiptDigest(msgId)));
      await expect(tx).to.emit(esc, "Settled").withArgs(msgId, 1, 0b11011111);
      await expect(tx).to.emit(esc, "Delivered").withArgs(msgId, recipient.address, AMOUNT);
      expect(await bal(recipient)).to.equal(r0 + AMOUNT);                            // exactly the amount, pushed
      expect(await bal(escAddr)).to.equal(e0 - AMOUNT);                              // and nothing else left the escrow
      expect(await esc.balances(recipient.address)).to.equal(0n);
      expect(await esc.deposits(sender.address)).to.equal(ONE - AMOUNT - FEE);
      const got = await Promise.all(hops.map(h => esc.balances(h.address)));
      const sum = got.reduce((a, b) => a + b, 0n);
      const CUT = FEE * 1000n / 10000n, SHARE = FEE - CUT;
      expect(await esc.balances(treasury.address)).to.equal(CUT);          // exactly 10% to Hop
      expect(sum).to.equal(SHARE);                                         // exactly 90% to the relays
      expect(sum + CUT).to.equal(FEE);
      await expect(tx).to.emit(esc, "ProtocolFee").withArgs(msgId, CUT);
      if (n === 1) expect(got[0]).to.equal(SHARE);
      else {
        const each = (SHARE - SHARE * 4000n / 10000n) / BigInt(n - 1);
        for (let i = 0; i < n - 1; i++) expect(got[i]).to.equal(each);
        expect(got[n - 1]).to.equal(SHARE - each * BigInt(n - 1));
      }
      const b0 = await ethers.provider.getBalance(gw.address);
      const w = await (await esc.connect(gw).withdraw()).wait();
      expect(await ethers.provider.getBalance(gw.address)).to.equal(b0 + got[n - 1] - w.gasUsed * w.gasPrice);
      await solvent(hops);
    });
  }

  it("odd fee: 10% cut rounds down, relays + treasury get every wei (dust to gateway)", async () => {
    const hops = relays.slice(0, 3);
    const { msgId, args, gw } = await build(hops, { fee: 1003n });
    await esc.connect(gw).post(...args);
    await esc.settle(msgId, await sign(recipient, receiptDigest(msgId)));
    const got = await Promise.all(hops.map(h => esc.balances(h.address)));
    const cut = await esc.balances(treasury.address);
    expect(cut).to.equal(100n);                                  // floor(1003 * 10%)
    expect(got.reduce((a, b) => a + b, 0n) + cut).to.equal(1003n);
    // relays' share 903: each non-gateway hop (903 - floor(903*40%)) / 2 = 271, gateway 903 - 542 = 361 (40% + dust)
    expect(got[0]).to.equal(271n); expect(got[1]).to.equal(271n); expect(got[2]).to.equal(361n);
  });

  it("sender with data, no hops: delivered direct pays the amount, fee returns to deposit", async () => {
    const { msgId, args } = await build([]);
    await esc.connect(sender).post(...args);
    expect(await esc.deposits(sender.address)).to.equal(ONE - AMOUNT - FEE);
    const r0 = await bal(recipient);
    const tx = await esc.connect(relays[9]).settle(msgId, await sign(recipient, receiptDigest(msgId)));
    await expect(tx).to.emit(esc, "Settled").withArgs(msgId, 2, 0b10011111);
    await expect(tx).to.emit(esc, "Delivered").withArgs(msgId, recipient.address, AMOUNT);
    await expect(tx).to.not.emit(esc, "Paid");
    expect(await bal(recipient)).to.equal(r0 + AMOUNT);
    expect(await esc.deposits(sender.address)).to.equal(ONE - AMOUNT);                // only the fee came back
    expect(await esc.balances(treasury.address)).to.equal(0n);
    await solvent([recipient]);
  });

  it("forged hop signature: no payout, refund after expiry", async () => {
    const hops = relays.slice(0, 2);
    const { msgId, args, gw } = await build(hops, { forgeHop: 0 });
    await esc.connect(gw).post(...args);
    const rs = await sign(recipient, receiptDigest(msgId));
    await expect(esc.settle(msgId, rs)).to.be.revertedWithCustomError(esc, "RulesNotMet");
    await network.provider.send("evm_increaseTime", [3601]); await network.provider.send("evm_mine");
    await expect(esc.settle(msgId, rs)).to.emit(esc, "Settled").withArgs(msgId, 4, 0b11110111);
    expect(await esc.deposits(sender.address)).to.equal(ONE);                         // amount + fee back
  });

  it("forged receipt (signed by a relay, not the recipient) is rejected", async () => {
    const { msgId, args, gw } = await build([relays[0]]);
    await esc.connect(gw).post(...args);
    await expect(esc.settle(msgId, await sign(relays[0], receiptDigest(msgId)))).to.be.revertedWithCustomError(esc, "RulesNotMet");
  });

  it("forged voucher (not signed by the sender) cannot lock the sender's deposit", async () => {
    const { args, gw } = await build([relays[0]], { voucherSigner: relays[5] });
    await expect(esc.connect(gw).post(...args)).to.be.revertedWith("voucher");
  });

  it("double settle and double post are rejected", async () => {
    const { msgId, args, gw } = await build([relays[0]]);
    await esc.connect(gw).post(...args);
    await expect(esc.connect(gw).post(...args)).to.be.revertedWith("msgId used");
    const rs = await sign(recipient, receiptDigest(msgId));
    const r0 = await bal(recipient);
    await esc.connect(relays[9]).settle(msgId, rs);
    await expect(esc.connect(relays[9]).settle(msgId, rs)).to.be.revertedWithCustomError(esc, "RulesNotMet");
    await expect(esc.connect(relays[9]).settle(msgId, "0x")).to.be.revertedWithCustomError(esc, "RulesNotMet");
    expect(await bal(recipient)).to.equal(r0 + AMOUNT);                               // paid once
    expect(await esc.balances(relays[0].address)).to.equal(FEE - FEE / 10n);
    expect(await esc.balances(treasury.address)).to.equal(FEE / 10n);
    await solvent([relays[0], recipient]);
  });

  it("expiry refund without receipt; no refund before expiry", async () => {
    const { msgId, args, gw } = await build([relays[0], relays[1]]);
    await esc.connect(gw).post(...args);
    await expect(esc.settle(msgId, "0x")).to.be.revertedWithCustomError(esc, "RulesNotMet");
    await network.provider.send("evm_increaseTime", [3601]); await network.provider.send("evm_mine");
    expect(await esc.deposits(sender.address)).to.equal(ONE - AMOUNT - FEE);
    const r0 = await bal(recipient), e0 = await bal(escAddr);
    const tx = await esc.connect(relays[9]).settle(msgId, "0x");
    await expect(tx).to.emit(esc, "Settled").withArgs(msgId, 4, 0b11111011);
    await expect(tx).to.not.emit(esc, "Delivered");
    await expect(tx).to.not.emit(esc, "Paid");
    expect(await esc.deposits(sender.address)).to.equal(ONE);                         // amount + fee back to the sender
    expect(await bal(recipient)).to.equal(r0);                                        // the recipient got nothing
    expect(await bal(escAddr)).to.equal(e0);
    expect(await esc.balances(recipient.address)).to.equal(0n);
    await solvent([recipient, relays[0], relays[1]]);
  });

  it("hop == sender (self-dealing) is never paid; refund after expiry", async () => {
    const hops = [sender, relays[0]];
    const { msgId, args, gw } = await build(hops);
    await esc.connect(gw).post(...args);
    const rs = await sign(recipient, receiptDigest(msgId));
    await expect(esc.settle(msgId, rs)).to.be.revertedWithCustomError(esc, "RulesNotMet");
    await network.provider.send("evm_increaseTime", [3601]); await network.provider.send("evm_mine");
    await expect(esc.settle(msgId, rs)).to.emit(esc, "Settled").withArgs(msgId, 4, 0b11101111);
    expect(await esc.deposits(sender.address)).to.equal(ONE);
  });

  it("repeated hop is never paid", async () => {
    const { msgId, args, gw } = await build([relays[0], relays[1], relays[0]]);
    await esc.connect(gw).post(...args);
    await expect(esc.settle(msgId, await sign(recipient, receiptDigest(msgId)))).to.be.revertedWithCustomError(esc, "RulesNotMet");
  });

  it("front-running: only the last hop can post", async () => {
    const { args } = await build([relays[0], relays[1]]);
    await expect(esc.connect(relays[0]).post(...args)).to.be.revertedWith("not gateway");
    await expect(esc.connect(relays[6]).post(...args)).to.be.revertedWith("not gateway");
  });

  it("deposit too small: post reverts", async () => {
    await esc.connect(sender).requestWithdraw(ethers.parseEther("1"));
    await network.provider.send("evm_increaseTime", [6 * 3600]); await network.provider.send("evm_mine");
    await esc.connect(sender).finishWithdraw();
    const { args, gw } = await build([relays[0]]);
    await expect(esc.connect(gw).post(...args)).to.be.revertedWith("deposit");
  });

  it("deposit covers the fee or the amount but not amount + fee: post reverts; exactly amount + fee posts", async () => {
    // deposit is 1 and the fee is 0.01: an amount of 1 leaves the sum 0.01 short, an amount of 0.99 + 1 wei leaves it 1 wei short
    for (const amount of [ONE, ONE - FEE + 1n]) {
      const { args, gw } = await build([relays[0]], { amount });
      await expect(esc.connect(gw).post(...args)).to.be.revertedWith("deposit");
      expect(await esc.deposits(sender.address)).to.equal(ONE);
    }
    const { msgId, args, gw } = await build([relays[0]], { amount: ONE - FEE });
    await esc.connect(gw).post(...args);
    expect(await esc.deposits(sender.address)).to.equal(0n);
    const r0 = await bal(recipient);
    await esc.connect(relays[9]).settle(msgId, await sign(recipient, receiptDigest(msgId)));
    expect(await bal(recipient)).to.equal(r0 + ONE - FEE);
    await solvent([relays[0]]);
  });

  it("the voucher binds the amount: a gateway cannot post a different amount", async () => {
    const { args, gw } = await build([relays[0]]);
    for (const other of [AMOUNT + 1n, AMOUNT - 1n, 0n]) {
      const a = [...args]; a[3] = other;
      await expect(esc.connect(gw).post(...a)).to.be.revertedWith("voucher");
    }
    const swapped = [...args]; swapped[3] = args[4]; swapped[4] = args[3];             // amount and fee swapped
    await expect(esc.connect(gw).post(...swapped)).to.be.revertedWith("voucher");
  });

  it("amount = 0 still works: fee split exact, no transfer to the recipient", async () => {
    const hops = relays.slice(0, 2);
    const { msgId, args, gw } = await build(hops, { amount: 0n });
    await esc.connect(gw).post(...args);
    expect(await esc.deposits(sender.address)).to.equal(ONE - FEE);
    const r0 = await bal(recipient), e0 = await bal(escAddr);
    const tx = await esc.connect(relays[9]).settle(msgId, await sign(recipient, receiptDigest(msgId)));
    await expect(tx).to.emit(esc, "Settled").withArgs(msgId, 1, 0b11011111);
    await expect(tx).to.not.emit(esc, "Delivered");
    expect(await bal(recipient)).to.equal(r0);
    expect(await bal(escAddr)).to.equal(e0);
    const CUT = FEE / 10n, SHARE = FEE - CUT, each = SHARE - SHARE * 4000n / 10000n;
    expect(await esc.balances(treasury.address)).to.equal(CUT);
    expect(await esc.balances(hops[0].address)).to.equal(each);
    expect(await esc.balances(hops[1].address)).to.equal(SHARE - each);
    // amount 0 with no hops: delivered direct, the whole deposit is back
    const d = await build([], { amount: 0n });
    await esc.connect(sender).post(...d.args);
    await expect(esc.settle(d.msgId, await sign(recipient, receiptDigest(d.msgId)))).to.emit(esc, "Settled").withArgs(d.msgId, 2, 0b10011111);
    expect(await esc.deposits(sender.address)).to.equal(ONE - FEE);
    // amount 0 refund
    const f = await build([relays[0]], { amount: 0n });
    await esc.connect(relays[0]).post(...f.args);
    await network.provider.send("evm_increaseTime", [3601]); await network.provider.send("evm_mine");
    await expect(esc.settle(f.msgId, "0x")).to.emit(esc, "Settled").withArgs(f.msgId, 4, 0b11111011);
    expect(await esc.deposits(sender.address)).to.equal(ONE - FEE);
    await solvent(hops);
  });

  it("getMsg layout: settled stays the 5th static field, amount sits after voucherValid", async () => {
    const { msgId, args, gw } = await build([relays[0]]);
    await esc.connect(gw).post(...args);
    const word = async (i) => ethers.dataSlice(await ethers.provider.call({ to: escAddr, data: esc.interface.encodeFunctionData("getMsg", [msgId]) }), 32 * i, 32 * i + 32);
    // word 0 is the offset of the tuple; then sender, recipient, fee, expiry, settled, pathValid, distinct, voucherValid, amount, hops
    expect(BigInt(await word(0))).to.equal(32n);
    expect(ethers.getAddress(ethers.dataSlice(await word(1), 12))).to.equal(sender.address);
    expect(ethers.getAddress(ethers.dataSlice(await word(2), 12))).to.equal(recipient.address);
    expect(BigInt(await word(3))).to.equal(FEE);
    expect(BigInt(await word(4))).to.equal(args[5]);
    expect(BigInt(await word(5))).to.equal(0n);                                       // settled: not yet
    expect(BigInt(await word(8))).to.equal(1n);                                       // voucherValid
    expect(BigInt(await word(9))).to.equal(AMOUNT);
    await esc.settle(msgId, await sign(recipient, receiptDigest(msgId)));
    expect(BigInt(await word(5))).to.equal(1n);                                       // settled
    const m = await esc.getMsg(msgId);
    expect(m.settled).to.equal(true); expect(m[4]).to.equal(true); expect(m.amount).to.equal(AMOUNT); expect(m.hops).to.deep.equal([relays[0].address]);
  });

  it("recipient contract that reverts on receive: the amount is credited to balances and withdraw() works later", async () => {
    const rcpt = relays[8];
    const closed = await codeAt(rcpt, await (await ethers.getContractFactory("ClosedRecipient")).deploy());
    const hops = relays.slice(0, 2);
    const { msgId, args, gw } = await build(hops, { recipient: rcpt });
    await esc.connect(gw).post(...args);
    const r0 = await bal(rcpt), e0 = await bal(escAddr);
    const tx = await esc.connect(relays[9]).settle(msgId, await sign(rcpt, receiptDigest(msgId)));
    await expect(tx).to.emit(esc, "Settled").withArgs(msgId, 1, 0b11011111);           // settle did not revert
    await expect(tx).to.emit(esc, "Delivered").withArgs(msgId, rcpt.address, AMOUNT);
    expect(await bal(rcpt)).to.equal(r0);                                             // the push was refused
    expect(await bal(escAddr)).to.equal(e0);                                          // the coins are still in the escrow
    expect(await esc.balances(rcpt.address)).to.equal(AMOUNT);                        // credited instead
    expect(await esc.balances(treasury.address)).to.equal(FEE / 10n);                 // relays and treasury paid as usual
    expect((await esc.balances(hops[0].address)) + (await esc.balances(hops[1].address))).to.equal(FEE - FEE / 10n);
    await solvent([...hops, rcpt]);
    await expect(esc.connect(relays[9]).settle(msgId, await sign(rcpt, receiptDigest(msgId)))).to.be.revertedWithCustomError(esc, "RulesNotMet");
    await expect(closed.connect(relays[9]).pull(escAddr)).to.be.revertedWith("send"); // still closed: nothing lost, credit stays
    expect(await esc.balances(rcpt.address)).to.equal(AMOUNT);
    await closed.connect(relays[9]).setOpen(true);
    await closed.connect(relays[9]).pull(escAddr);                                    // withdraw() pays it out
    expect(await bal(rcpt)).to.equal(r0 + AMOUNT);
    expect(await esc.balances(rcpt.address)).to.equal(0n);
    await solvent([...hops, rcpt]);
  });

  it("recipient contract that needs more gas than the push gives: credited, then withdraw() works", async () => {
    const rcpt = relays[8];
    const hungry = await codeAt(rcpt, await (await ethers.getContractFactory("HungryRecipient")).deploy());
    const { msgId, args } = await build([], { recipient: rcpt });                     // delivered direct
    await esc.connect(sender).post(...args);
    const r0 = await bal(rcpt);
    const tx = await esc.connect(relays[9]).settle(msgId, await sign(rcpt, receiptDigest(msgId)));
    await expect(tx).to.emit(esc, "Settled").withArgs(msgId, 2, 0b10011111);
    expect(await bal(rcpt)).to.equal(r0);
    expect(await esc.balances(rcpt.address)).to.equal(AMOUNT);
    await hungry.connect(relays[9]).pull(escAddr);                                    // withdraw() forwards enough gas
    expect(await bal(rcpt)).to.equal(r0 + AMOUNT);
    expect(await esc.deposits(sender.address)).to.equal(ONE - AMOUNT);
    await solvent([rcpt]);
  });

  it("reentrancy: a recipient contract that replays settle() while being paid cannot double-settle", async () => {
    const rcpt = relays[8];
    const hops = relays.slice(0, 2);
    const { msgId, args, gw } = await build(hops, { recipient: rcpt });
    const rs = await sign(rcpt, receiptDigest(msgId));
    const sig = ethers.Signature.from(rs);
    const R = await ethers.getContractFactory("ReentrantRecipient");
    const evil = await codeAt(rcpt, await R.deploy(escAddr, msgId, sig.r, sig.s, sig.v));
    await esc.connect(gw).post(...args);
    const r0 = await bal(rcpt), e0 = await bal(escAddr);
    const tx = await esc.connect(relays[9]).settle(msgId, rs);
    const rc = await tx.wait();
    // the attack ran: inside the payment the escrow already showed the message as settled (facts bit1 notSettled = 0),
    // and for every such facts byte the circuit pays nothing, so the replay cannot pay however much gas it has
    const seen = rc.logs.filter(l => l.address === rcpt.address).map(l => R.interface.parseLog(l));
    expect(seen.length).to.equal(1);
    expect(seen[0].name).to.equal("Reentered");
    expect(Number(seen[0].args.factsSeen) & 2).to.equal(0);
    expect(seen[0].args.settledAgain).to.equal(false);
    for (const [x, want] of OUT.vectors) if ((x & 2) === 0) expect(want).to.equal(0);
    expect(await esc.decide(Number(seen[0].args.factsSeen) | 4)).to.equal(0n);        // the same facts with the valid receipt
    // settled once, paid once
    const mine = rc.logs.filter(l => l.address === escAddr).map(l => esc.interface.parseLog(l).name);
    expect(mine.filter(n => n === "Settled").length).to.equal(1);
    expect(mine.filter(n => n === "Delivered").length).to.equal(1);
    expect(mine.filter(n => n === "Paid").length).to.equal(3);                        // treasury + 2 hops, once each
    expect(await bal(rcpt)).to.equal(r0 + AMOUNT);
    expect(await bal(escAddr)).to.equal(e0 - AMOUNT);
    expect(await esc.balances(rcpt.address)).to.equal(0n);
    expect(await esc.balances(treasury.address)).to.equal(FEE / 10n);
    expect((await esc.balances(hops[0].address)) + (await esc.balances(hops[1].address))).to.equal(FEE - FEE / 10n);
    expect(await esc.deposits(sender.address)).to.equal(ONE - AMOUNT - FEE);
    await solvent([...hops, rcpt]);
    await expect(esc.connect(relays[9]).settle(msgId, rs)).to.be.revertedWithCustomError(esc, "RulesNotMet");
  });

  it("withdraw delay: not before 6 h", async () => {
    await esc.connect(sender).requestWithdraw(1n);
    await expect(esc.connect(sender).finishWithdraw()).to.be.revertedWith("not ready");
  });

  it("swapped circuit netlist is detected (hash pin)", async () => {
    const { msgId, args, gw } = await build([relays[0]]);
    await esc.connect(gw).post(...args);
    await cpu.setNetlist(id, OUT.netlist.slice(0, -14));
    await expect(esc.settle(msgId, await sign(recipient, receiptDigest(msgId)))).to.be.revertedWithCustomError(esc, "CircuitChanged");
  });
});
