// Deploy RelayEscrow on X Layer mainnet, pinned to the minted circuit (out/deployment.json from mint-circuit.mjs).
//   node scripts/deploy.mjs [--processor=0x.. --circuit-id=N]          dry run: checks the pin live, estimates cost
//   PRIVATE_KEY=... node scripts/deploy.mjs --dry-run=false             sends (only after the owner says go)
import { readFileSync, writeFileSync, existsSync } from "fs";
import { keccak256, encodeDeployData } from "viem";
import { pub, procAbi, live, okb, wallet, arg } from "./common.mjs";

const art = JSON.parse(readFileSync(new URL("../artifacts/contracts/RelayEscrow.sol/RelayEscrow.json", import.meta.url)));
const C = JSON.parse(readFileSync(new URL("../circuit/out.json", import.meta.url)));
const depPath = new URL("../out/deployment.json", import.meta.url);
const dep = existsSync(depPath) ? JSON.parse(readFileSync(depPath)) : {};
const processor = arg("processor", dep.processor), circuitId = BigInt(arg("circuit-id", dep.circuitId ?? 0));
const TREASURY = arg("treasury", "0xA37a8C08d0324A19893a4B55b376A79d9123aEcb");
const gasPrice = await pub.getGasPrice();
const initGasGuess = 2_600_000n;
console.log(`RelayEscrow bytecode ${(art.bytecode.length - 2) / 2} bytes; gasPrice ${gasPrice} wei; est. ${okb(initGasGuess * gasPrice)} (${initGasGuess} gas)`);
if (!processor) { console.log("No circuit minted yet (run mint-circuit.mjs first). DRY RUN only."); process.exit(0); }
const h = keccak256(await pub.readContract({ address: processor, abi: procAbi, functionName: "netlist", args: [circuitId] }));
console.log(`pin: processor ${processor} circuit #${circuitId} on-chain hash ${h} ${h === C.netlistHash ? "== build" : "!= build  <-- STOP"}`);
if (h !== C.netlistHash) process.exit(1);
const data = encodeDeployData({ abi: art.abi, bytecode: art.bytecode, args: [processor, circuitId, C.netlistHash, TREASURY] });
const W = wallet();
if (W) console.log(`estimateGas: ${await pub.estimateGas({ account: W.account.address, data })}`);
if (!live) { console.log("DRY RUN: nothing sent."); process.exit(0); }
const hash = await W.client.deployContract({ abi: art.abi, bytecode: art.bytecode, args: [processor, circuitId, C.netlistHash, TREASURY] });
const r = await pub.waitForTransactionReceipt({ hash });
console.log(`RelayEscrow at ${r.contractAddress} (tx ${hash})`);
// keep every earlier escrow: the one being replaced becomes escrowV<n> (n = first free number)
const prev = {}; if (dep.escrow) { let n = 1; while (dep['escrowV' + n]) n++; prev['escrowV' + n] = dep.escrow }
const { treasury: _t, protocolBps: _b, ...rest } = dep
writeFileSync(depPath, JSON.stringify({ ...rest, ...prev, escrow: r.contractAddress, treasury: TREASURY, protocolBps: 1000 }, null, 2));
