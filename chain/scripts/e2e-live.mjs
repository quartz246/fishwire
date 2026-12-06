// Live mainnet run: sender (offline voucher) -> hop1 -> hop2 (gateway with data) posts -> recipient phone settles.
import { createPublicClient, createWalletClient, http, parseEther, formatEther, keccak256, toHex, defineChain } from 'viem'
import { privateKeyToAccount, generatePrivateKey } from 'viem/accounts'
import fs from 'fs'
const H = process.env.HOME + '/.hop/'
const xl = defineChain({ id: 196, name: 'X Layer', nativeCurrency: { name: 'OKB', symbol: 'OKB', decimals: 18 }, rpcUrls: { default: { http: ['https://rpc.xlayer.tech'] } } })
const pub = createPublicClient({ chain: xl, transport: http() })
const key = n => { const f = H + n + '.key'; if (!fs.existsSync(f)) fs.writeFileSync(f, generatePrivateKey(), { mode: 0o600 }); return privateKeyToAccount(fs.readFileSync(f, 'utf8').trim()) }
const sender = key('deployer'), hop1 = key('hop1'), hop2 = key('hop2')
const dep = JSON.parse(fs.readFileSync('out/deployment.json')); const E = dep.escrow
const abi = JSON.parse(fs.readFileSync('out/RelayEscrow.abi.json'))
const selfRecv = !process.argv[2] || process.argv[2] === 'self'
const recv = key('recv')
const recipient = selfRecv ? recv.address : process.argv[2]
const w = a => createWalletClient({ account: a, chain: xl, transport: http() })
const wait = h => pub.waitForTransactionReceipt({ hash: h })
const send = async (a, to, v) => { const h = await w(a).sendTransaction({ to, value: parseEther(v) }); await wait(h); console.log(`fund ${to} ${v} OKB tx ${h}`) }
if ((await pub.getBalance({ address: hop2.address })) < parseEther('0.0002')) await send(sender, hop2.address, '0.0004')
if ((await pub.getBalance({ address: recipient })) < parseEther('0.0002')) await send(sender, recipient, '0.0005')
const fee = parseEther('0.0002')
if ((await pub.readContract({ address: E, abi, functionName: 'deposits', args: [sender.address] })) < fee) {
  const h = await w(sender).writeContract({ address: E, abi, functionName: 'deposit', value: parseEther('0.0006') }); await wait(h); console.log('sender deposit 0.0006 OKB tx', h) }
const msgId = keccak256(toHex('hop-' + Date.now())), expiry = BigInt(Math.floor(Date.now() / 1000) + 86400)
const payload = toHex(process.argv[3] || 'Hello from the mesh: no signal here, sent over Bluetooth')
const vd = await pub.readContract({ address: E, abi, functionName: 'voucherDigest', args: [msgId, sender.address, recipient, fee, expiry, payload] })
const senderSig = await sender.signMessage({ message: { raw: vd } })
const h1 = await hop1.signMessage({ message: { raw: await pub.readContract({ address: E, abi, functionName: 'hopDigest', args: [msgId, sender.address, hop1.address] }) } })
const h2 = await hop2.signMessage({ message: { raw: await pub.readContract({ address: E, abi, functionName: 'hopDigest', args: [msgId, hop1.address, hop2.address] }) } })
const ph = await w(hop2).writeContract({ address: E, abi, functionName: 'post', args: [msgId, sender.address, recipient, fee, expiry, payload, senderSig, [hop1.address, hop2.address], [h1, h2]] })
await wait(ph); console.log('gateway posted msg', msgId, 'tx', ph)
if (selfRecv) {
  const rd = await pub.readContract({ address: E, abi, functionName: 'receiptDigest', args: [msgId] })
  const st = await w(recv).writeContract({ address: E, abi, functionName: 'settle', args: [msgId, await recv.signMessage({ message: { raw: rd } })] })
  await wait(st); console.log('recipient settled tx', st)
}
const tre = dep.treasury
console.log('waiting for settlement...')
for (let i = 0; i < 60; i++) {
  const m = await pub.readContract({ address: E, abi, functionName: 'getMsg', args: [msgId] })
  if (m.settled) { console.log('SETTLED.', 'hop1 earned', formatEther(await pub.readContract({ address: E, abi, functionName: 'balances', args: [hop1.address] })), 'hop2 earned', formatEther(await pub.readContract({ address: E, abi, functionName: 'balances', args: [hop2.address] })), 'treasury', formatEther(await pub.readContract({ address: E, abi, functionName: 'balances', args: [tre] })), 'fee', formatEther(fee)); process.exit(0) }
  await new Promise(r => setTimeout(r, 5000))
}
console.log('not settled after 5 min')
