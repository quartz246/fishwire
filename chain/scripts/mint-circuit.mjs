// Tape out the Hop payout circuit on X Layer mainnet.
//   node scripts/mint-circuit.mjs                       dry run: reads live fees, prints the plan and the cost
//   node scripts/mint-circuit.mjs --mode=existing --processor=0x..   use NAND from an existing processor
//   PRIVATE_KEY=... node scripts/mint-circuit.mjs --dry-run=false     sends (only after the owner says go)
// mode=own (default): create our own "Hop" processor (deployFee in BEM), mint NAND from it (we are paid the mint
// price ourselves), tape out. mode=existing: mint NAND on someone else's processor, tape out there.
import { readFileSync, writeFileSync } from "fs";
import { parseEventLogs } from "viem";
import { pub, FACTORY, factoryAbi, procAbi, trAbi, erc20Abi, live, bem, okb, wallet, arg } from "./common.mjs";

const C = JSON.parse(readFileSync(new URL("../circuit/out.json", import.meta.url)));
const mode = arg("mode", "own");
const NAND = 0n, SUPPLY = 100_000n, MINT_PRICE = 1_000n, MINT_AMOUNT = BigInt(Math.max(C.gates, 50)); // spare for a re-spin
const MAX = { deploy: 10_000_000n, protocol: 1_000_000n, tapeout: 1_300_000_000_000_000n }; // ceilings as measured 2026-12-05

const W = wallet();
const me = W?.account.address;
const BEM = await pub.readContract({ address: FACTORY, abi: factoryAbi, functionName: "bem" });
const deployFee = await pub.readContract({ address: FACTORY, abi: factoryAbi, functionName: "deployFee" });
const facProtocol = await pub.readContract({ address: FACTORY, abi: factoryAbi, functionName: "protocolFee" });
const gasPrice = await pub.getGasPrice();
console.log(`chain 196 block ${await pub.getBlockNumber()} gasPrice ${gasPrice} wei`);
console.log(`circuit: ${C.gates} NAND, nIn ${C.nIn}, nOut ${C.nOut}, hash ${C.netlistHash}`);
console.log(`factory: BEM ${BEM}, deployFee ${bem(deployFee)}, protocolFee ${bem(facProtocol)}`);

let processor = arg("processor"), transistors, mintPrice, protocolFee, tapeoutFee;
if (mode === "existing") {
  if (!processor) throw new Error("--processor=0x... required for mode=existing");
  if (!(await pub.readContract({ address: FACTORY, abi: factoryAbi, functionName: "isCPU", args: [processor] }))) throw new Error("not a TapeOut processor");
  transistors = await pub.readContract({ address: processor, abi: procAbi, functionName: "transistors" });
  mintPrice = await pub.readContract({ address: transistors, abi: trAbi, functionName: "mintPrice" });
  protocolFee = await pub.readContract({ address: transistors, abi: trAbi, functionName: "protocolFee" });
  tapeoutFee = await pub.readContract({ address: processor, abi: procAbi, functionName: "TAPEOUT_FEE" });
  const left = (await pub.readContract({ address: transistors, abi: trAbi, functionName: "supplyCap" })) - (await pub.readContract({ address: transistors, abi: trAbi, functionName: "minted" }));
  if (left < MINT_AMOUNT) throw new Error(`processor has only ${left} NAND left`);
} else {
  mintPrice = MINT_PRICE; protocolFee = facProtocol;
  // TAPEOUT_FEE is the same on every processor built by the factory: read it from a live one.
  tapeoutFee = await pub.readContract({ address: "0x34efCc0a3191A48Feec787252E6d817b063A4017", abi: procAbi, functionName: "TAPEOUT_FEE" });
}
if (deployFee > MAX.deploy || protocolFee > MAX.protocol || tapeoutFee > MAX.tapeout) throw new Error("fee above ceiling: TapeOut raised fees, re-check");

const bemNeed = (mode === "own" ? deployFee : 0n) + MINT_AMOUNT * mintPrice + protocolFee;
const gasEst = (mode === "own" ? 3_500_000n : 0n) + 4n * 80_000n + 60_000n + BigInt(C.gates) * 25_000n; // rough upper bound
console.log(`\nPLAN (mode=${mode}):`);
let i = 1;
if (mode === "own") {
  console.log(` ${i++}. BEM.approve(factory, ${bem(deployFee)})`);
  console.log(` ${i++}. factory.createCPU("Hop", "HOP", "Pay-to-relay phone mesh: a public circuit decides who gets paid", ${SUPPLY}, ${MINT_PRICE})`);
}
console.log(` ${i++}. BEM.approve(transistors, ${bem(MINT_AMOUNT * mintPrice + protocolFee)})`);
console.log(` ${i++}. transistors.mint(NAND, ${MINT_AMOUNT})`);
console.log(` ${i++}. processor.tapeout{value: ${okb(tapeoutFee)}}(netlist ${(C.netlist.length - 2) / 2} bytes, ${C.nIn}, ${C.nOut})`);
console.log(` ${i++}. check: circuitInfo, keccak(netlist) == ${C.netlistHash}, eval on all 256 vectors`);
console.log(`\nCOST: ${bem(bemNeed)} (${mode === "own" ? `deploy ${bem(deployFee)} + ` : ""}mint ${bem(MINT_AMOUNT * mintPrice)} + protocol ${bem(protocolFee)})` +
  `${mode === "own" ? " — the mint price comes back to us as processor owner" : ""}`);
console.log(`      ${okb(tapeoutFee)} tapeout fee + ~${okb(gasEst * gasPrice)} gas (upper bound ${gasEst} gas)`);
if (me) {
  const b = await pub.readContract({ address: BEM, abi: erc20Abi, functionName: "balanceOf", args: [me] });
  const o = await pub.getBalance({ address: me });
  console.log(`wallet ${me}: ${bem(b)}, ${okb(o)}${b < bemNeed ? "  <-- NOT ENOUGH BEM" : ""}`);
}
if (!live) { console.log("\nDRY RUN: nothing sent. Add --dry-run=false with PRIVATE_KEY set to send."); process.exit(0); }

if (!W) throw new Error("PRIVATE_KEY not set");
const send = async (req) => { const h = await W.client.writeContract(req); const r = await pub.waitForTransactionReceipt({ hash: h }); if (r.status !== "success") throw new Error("tx failed " + h); console.log("  tx", h); return r; };
if (mode === "own") {
  await send({ address: BEM, abi: erc20Abi, functionName: "approve", args: [FACTORY, deployFee] });
  const { result } = await pub.simulateContract({ account: W.account, address: FACTORY, abi: factoryAbi, functionName: "createCPU", args: ["Hop", "HOP", "Pay-to-relay phone mesh: a public circuit decides who gets paid", SUPPLY, MINT_PRICE] });
  await send({ address: FACTORY, abi: factoryAbi, functionName: "createCPU", args: ["Hop", "HOP", "Pay-to-relay phone mesh: a public circuit decides who gets paid", SUPPLY, MINT_PRICE] });
  [transistors, processor] = result;
  protocolFee = await pub.readContract({ address: transistors, abi: trAbi, functionName: "protocolFee" });
  if (protocolFee > MAX.protocol) throw new Error("protocol fee above ceiling");
}
await send({ address: BEM, abi: erc20Abi, functionName: "approve", args: [transistors, MINT_AMOUNT * mintPrice + protocolFee] });
await send({ address: transistors, abi: trAbi, functionName: "mint", args: [NAND, MINT_AMOUNT] });
const r = await send({ address: processor, abi: procAbi, functionName: "tapeout", args: [C.netlist, C.nIn, C.nOut], value: tapeoutFee });
const minted = parseEventLogs({ abi: procAbi, logs: r.logs, eventName: "Transfer" }).find((l) => l.address.toLowerCase() === processor.toLowerCase());
const id = minted.args.tokenId;
const info = await pub.readContract({ address: processor, abi: procAbi, functionName: "circuitInfo", args: [id] });
const { keccak256 } = await import("viem");
const onchainHash = keccak256(await pub.readContract({ address: processor, abi: procAbi, functionName: "netlist", args: [id] }));
if (onchainHash !== C.netlistHash) throw new Error("netlist hash mismatch");
let ok = 0;
for (const [x, want] of C.vectors) {
  const o = await pub.readContract({ address: processor, abi: procAbi, functionName: "eval", args: [id, `0x${x.toString(16).padStart(2, "0")}`] });
  if (parseInt(o.slice(2, 4) || "0", 16) === want) ok++;
}
console.log(`circuit #${id} on ${processor}: info ${info}, hash ok, eval ${ok}/256 vectors match`);
writeFileSync(new URL("../out/deployment.json", import.meta.url), JSON.stringify({ chainId: 196, processor, transistors, circuitId: id.toString(), netlistHash: C.netlistHash, evalMatches: ok }, null, 2));
