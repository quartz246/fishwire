import { createPublicClient, createWalletClient, http, parseAbi, defineChain, formatUnits, formatEther } from "viem";
import { privateKeyToAccount } from "viem/accounts";

export const xlayer = defineChain({ id: 196, name: "X Layer", nativeCurrency: { name: "OKB", symbol: "OKB", decimals: 18 },
  rpcUrls: { default: { http: [process.env.RPC || "https://rpc.xlayer.tech"] } },
  blockExplorers: { default: { name: "OKLink", url: "https://www.oklink.com/xlayer" } } });
export const pub = createPublicClient({ chain: xlayer, transport: http() });

export const FACTORY = "0x1f09DAeFA827f02CBb40967cc91b259763760761";
export const factoryAbi = parseAbi([
  "function createCPU(string,string,string,uint256,uint256) returns (address transistors, address circuits)",
  "function bem() view returns (address)", "function protocolFee() view returns (uint256)", "function deployFee() view returns (uint256)",
  "function cpuCount() view returns (uint256)", "function isCPU(address) view returns (bool)"]);
export const procAbi = parseAbi([
  "function tapeout(bytes,uint32,uint32) payable returns (uint256)", "function TAPEOUT_FEE() view returns (uint256)",
  "function transistors() view returns (address)", "function circuitInfo(uint256) view returns (uint32,uint32,uint32,uint32)",
  "function netlist(uint256) view returns (bytes)", "function eval(uint256,bytes) view returns (bytes)", "function nextId() view returns (uint256)",
  "event Transfer(address indexed from, address indexed to, uint256 indexed tokenId)"]);
export const trAbi = parseAbi([
  "function mint(uint256,uint256)", "function mintPrice() view returns (uint256)", "function protocolFee() view returns (uint256)",
  "function supplyCap() view returns (uint256)", "function minted() view returns (uint256)", "function balanceOf(address,uint256) view returns (uint256)"]);
export const erc20Abi = parseAbi(["function approve(address,uint256) returns (bool)", "function balanceOf(address) view returns (uint256)",
  "function allowance(address,address) view returns (uint256)"]);

export const live = !process.argv.includes("--dry-run=false") ? false : true;
export const bem = (x) => formatUnits(x, 8) + " BEM";
export const okb = (x) => formatEther(x) + " OKB";

export function wallet() {
  const pk = process.env.PRIVATE_KEY;
  if (!pk) return null;                       // dry run works without a key
  const account = privateKeyToAccount(pk.startsWith("0x") ? pk : "0x" + pk);
  return { account, client: createWalletClient({ account, chain: xlayer, transport: http() }) };
}
export function arg(name, dflt) {
  const a = process.argv.find((x) => x.startsWith(`--${name}=`));
  return a ? a.split("=").slice(1).join("=") : (process.env[name.toUpperCase().replace(/-/g, "_")] ?? dflt);
}
