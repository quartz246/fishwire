// Hop payout rule as a TapeOut NAND netlist (TAP-02). Builds it, checks all 256 inputs against a plain
// reference function, and writes circuit/out.json (netlist hex, sizes, keccak hash, vectors).
import { writeFileSync } from "fs";
import { keccak256 } from "viem";

const N_IN = 8, N_OUT = 3, FIRST = 2;            // signal 0 = const 0, 1 = const 1, inputs start at 2
export const INPUTS = ["locked", "notSettled", "receiptValid", "pathValid", "distinct", "expired", "pathNonEmpty", "voucherValid"];
export const OUTPUTS = ["PAY_PATH", "DELIVERED_DIRECT", "REFUND"];

const gates = [];
let next = FIRST + N_IN;
const nand = (a, b) => { gates.push([a, b]); return next++; };
const not = (a) => nand(a, a);
const and = (a, b) => not(nand(a, b));
const [L, U, R, P, D, E, N, V] = INPUTS.map((_, i) => FIRST + i);

const live = and(L, U);                    // money locked and not yet settled
const good = and(and(R, V), and(P, D));    // receipt + voucher + path signatures + no self-dealing hops
const delivered = and(live, good);
const payPre = nand(delivered, N);         // NOT(delivered AND path non-empty)
const directPre = nand(delivered, not(N)); // NOT(delivered AND path empty)
const refundPre = nand(and(live, E), not(good)); // NOT(live AND expired AND NOT good)
const outs = [not(payPre), not(directPre), not(refundPre)];
if (outs[0] !== next - 3 || outs[2] !== next - 1) throw new Error("outputs must be the last 3 signals");

export function simulate(netlistGates, x) {
  const w = [0, 1];
  for (let i = 0; i < N_IN; i++) w.push((x >> i) & 1);
  for (const [a, b] of netlistGates) w.push(1 - (w[a] & w[b]));
  let o = 0;
  for (let j = 0; j < N_OUT; j++) o |= w[w.length - N_OUT + j] << j;
  return o;
}

export function reference(x) {
  const [l, u, r, p, d, e, n, v] = INPUTS.map((_, i) => (x >> i) & 1);
  const live = l & u, good = r & v & p & d;
  return (live & good & n) | ((live & good & (1 - n)) << 1) | ((live & e & (1 - good)) << 2);
}

const vectors = [];
for (let x = 0; x < 256; x++) {
  const got = simulate(gates, x), want = reference(x);
  if (got !== want) throw new Error(`mismatch at 0x${x.toString(16)}: ${got} vs ${want}`);
  if (got & (got - 1)) throw new Error(`two outputs at 0x${x.toString(16)}`);
  vectors.push([x, got]);
}
const h24 = (n) => n.toString(16).padStart(6, "0");
const netlist = "0x" + gates.map(([a, b]) => "00" + h24(a) + h24(b)).join("");
const out = { name: "Hop relay payout rule", nIn: N_IN, nOut: N_OUT, gates: gates.length, inputs: INPUTS, outputs: OUTPUTS,
  netlist, netlistHash: keccak256(netlist), vectors };
writeFileSync(new URL("./out.json", import.meta.url), JSON.stringify(out, null, 1));
console.log(`OK ${gates.length} NAND gates, 256/256 inputs match reference; hash ${out.netlistHash}`);
