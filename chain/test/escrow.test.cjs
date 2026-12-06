const { expect } = require("chai");
const { ethers, network } = require("hardhat");
const fs = require("fs");
const path = require("path");

const OUT = JSON.parse(fs.readFileSync(path.join(__dirname, "../circuit/out.json"), "utf8"));
const coder = ethers.AbiCoder.defaultAbiCoder();
const FEE = ethers.parseEther("0.01");

// Digests exactly as SPEC.md tells the phones to build them (independent of the contract's helpers).
const voucherDigest = (esc, chainId, id, s, r, fee, exp, payload) => ethers.keccak256(coder.encode(
  ["address", "uint256", "bytes32", "address", "address", "uint256", "uint64", "bytes32"],
  [esc, chainId, id, s, r, fee, exp, ethers.keccak256(payload)]));
const hopDigest = (id, prev, hop) => ethers.keccak256(coder.encode(["bytes32", "address", "address"], [id, prev, hop]));
const receiptDigest = (id) => ethers.keccak256(coder.encode(["bytes32", "string"], [id, "delivered"]));
const sign = (w, d) => w.signMessage(ethers.getBytes(d));

describe("Hop RelayEscrow + TapeOut payout circuit", function () {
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
    const sigSigner = opts.voucherSigner || sender;
    const senderSig = await sign(sigSigner, voucherDigest(escAddr, chainId, msgId, sender.address, recipient.address, fee, expiry, payload));
    const hopSigs = [];
    let prev = sender.address;
    for (let i = 0; i < hops.length; i++) {
      const w = (opts.forgeHop === i) ? relays[7] : hops[i];
      hopSigs.push(await sign(w, hopDigest(msgId, prev, hops[i].address)));
      prev = hops[i].address;
    }
    const gw = hops.length ? hops[hops.length - 1] : sender;
    const args = [msgId, sender.address, recipient.address, fee, expiry, payload, senderSig, hops.map(h => h.address), hopSigs];
    return { msgId, args, gw, expiry, payload };
  }

  it("circuit: on-chain mock evaluator matches all 256 vectors", async () => {
    for (const [x, want] of OUT.vectors) {
      const o = await cpu.eval(id, ethers.toBeHex(x, 1));
      expect(Number(o)).to.equal(want);
    }
  });

  it("digests in SPEC match the contract helpers", async () => {
    const { msgId, args, payload } = await build([relays[0]]);
    expect(await esc.voucherDigest(msgId, sender.address, recipient.address, FEE, args[4], payload))
      .to.equal(voucherDigest(escAddr, chainId, msgId, sender.address, recipient.address, FEE, args[4], payload));
    expect(await esc.hopDigest(msgId, sender.address, relays[0].address)).to.equal(hopDigest(msgId, sender.address, relays[0].address));
    expect(await esc.receiptDigest(msgId)).to.equal(receiptDigest(msgId));
  });

  for (const n of [1, 2, 3]) {
    it(`happy path, ${n} hop(s): posted, receipt, circuit pays the path`, async () => {
      const hops = relays.slice(0, n);
      const { msgId, args, gw, payload } = await build(hops);
      await expect(esc.connect(gw).post(...args)).to.emit(esc, "Posted").withArgs(msgId, sender.address, recipient.address, FEE, args[4], ethers.hexlify(payload), hops.map(h => h.address));
      expect(await esc.deposits(sender.address)).to.equal(ethers.parseEther("1") - FEE);
      const tx = await esc.connect(relays[9]).settle(msgId, await sign(recipient, receiptDigest(msgId)));
      await expect(tx).to.emit(esc, "Settled").withArgs(msgId, 1, 0b11011111);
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

  it("sender with data, no hops: delivered direct, fee returns to deposit", async () => {
    const { msgId, args } = await build([]);
    await esc.connect(sender).post(...args);
    await expect(esc.settle(msgId, await sign(recipient, receiptDigest(msgId)))).to.emit(esc, "Settled").withArgs(msgId, 2, 0b10011111);
    expect(await esc.deposits(sender.address)).to.equal(ethers.parseEther("1"));
  });

  it("forged hop signature: no payout, refund after expiry", async () => {
    const hops = relays.slice(0, 2);
    const { msgId, args, gw } = await build(hops, { forgeHop: 0 });
    await esc.connect(gw).post(...args);
    const rs = await sign(recipient, receiptDigest(msgId));
    await expect(esc.settle(msgId, rs)).to.be.revertedWithCustomError(esc, "RulesNotMet");
    await network.provider.send("evm_increaseTime", [3601]); await network.provider.send("evm_mine");
    await expect(esc.settle(msgId, rs)).to.emit(esc, "Settled").withArgs(msgId, 4, 0b11110111);
    expect(await esc.deposits(sender.address)).to.equal(ethers.parseEther("1"));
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
    await esc.settle(msgId, rs);
    await expect(esc.settle(msgId, rs)).to.be.revertedWithCustomError(esc, "RulesNotMet");
    expect(await esc.balances(relays[0].address)).to.equal(FEE - FEE / 10n);
    expect(await esc.balances(treasury.address)).to.equal(FEE / 10n);
  });

  it("expiry refund without receipt; no refund before expiry", async () => {
    const { msgId, args, gw } = await build([relays[0], relays[1]]);
    await esc.connect(gw).post(...args);
    await expect(esc.settle(msgId, "0x")).to.be.revertedWithCustomError(esc, "RulesNotMet");
    await network.provider.send("evm_increaseTime", [3601]); await network.provider.send("evm_mine");
    await expect(esc.settle(msgId, "0x")).to.emit(esc, "Settled").withArgs(msgId, 4, 0b11111011);
    expect(await esc.deposits(sender.address)).to.equal(ethers.parseEther("1"));
  });

  it("hop == sender (self-dealing) is never paid; refund after expiry", async () => {
    const hops = [sender, relays[0]];
    const { msgId, args, gw } = await build(hops);
    await esc.connect(gw).post(...args);
    const rs = await sign(recipient, receiptDigest(msgId));
    await expect(esc.settle(msgId, rs)).to.be.revertedWithCustomError(esc, "RulesNotMet");
    await network.provider.send("evm_increaseTime", [3601]); await network.provider.send("evm_mine");
    await expect(esc.settle(msgId, rs)).to.emit(esc, "Settled").withArgs(msgId, 4, 0b11101111);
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
