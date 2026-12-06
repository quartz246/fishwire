// Live mainnet run: sender (offline voucher that carries a payment) -> hop1 -> hop2 (gateway with data) posts ->
// the recipient signs the receipt -> the escrow pushes the amount to the recipient and pays the relays.
//   node scripts/e2e-live.mjs [self|<recipient address>] ["note"]        AMOUNT=0.0005 (OKB) by default
// self (default): the recipient is the local recv key. It only signs; the gateway submits the receipt, so the
// recipient spends no gas and its balance change is exactly the amount. With a phone address, the phone settles.
import { createPublicClient, createWalletClient, http, parseEther, formatEther, keccak256, toHex, defineChain, parseEventLogs } from 'viem'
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
const read = (functionName, args, blockNumber) => pub.readContract({ address: E, abi, functionName, args, blockNumber })
const again = async f => { for (let i = 0; ; i++) try { return await f() } catch (e) { if (i > 8) throw e; await new Promise(r => setTimeout(r, 1500)) } }  // an RPC node may be a block behind
const tre = dep.treasury
// recipient's coins and what the escrow owes each party, at one block (latest if none given)
const snap = bn => again(async () => ({ rcpt: await pub.getBalance({ address: recipient, blockNumber: bn }), owed: await read('balances', [recipient], bn),
  hop1: await read('balances', [hop1.address], bn), hop2: await read('balances', [hop2.address], bn), tre: await read('balances', [tre], bn) }))
console.log('escrow', E, 'sender', sender.address, 'recipient', recipient)
const spent0 = await pub.getBalance({ address: sender.address })
if ((await pub.getBalance({ address: hop2.address })) < parseEther('0.0002')) await send(sender, hop2.address, '0.0004')
if (!selfRecv && (await pub.getBalance({ address: recipient })) < parseEther('0.0002')) await send(sender, recipient, '0.0005')  // gas for the phone's settle
const fee = parseEther('0.0002'), amount = parseEther(process.env.AMOUNT || '0.0005')
const have = await read('deposits', [sender.address])
if (have < amount + fee) {
  const h = await w(sender).writeContract({ address: E, abi, functionName: 'deposit', value: amount + fee - have }); await wait(h); console.log('sender deposit', formatEther(amount + fee - have), 'OKB tx', h) }
const msgId = keccak256(toHex('hop-' + Date.now())), expiry = BigInt(Math.floor(Date.now() / 1000) + 86400)
const payload = toHex(process.argv[3] || 'Hello from the mesh: no signal here, sent over Bluetooth')
const vd = await again(() => read('voucherDigest', [msgId, sender.address, recipient, amount, fee, expiry, payload]))
const senderSig = await sender.signMessage({ message: { raw: vd } })
const h1 = await hop1.signMessage({ message: { raw: await read('hopDigest', [msgId, sender.address, hop1.address]) } })
const h2 = await hop2.signMessage({ message: { raw: await read('hopDigest', [msgId, hop1.address, hop2.address]) } })
const before = await snap(await pub.getBlockNumber())
const ph = await again(() => w(hop2).writeContract({ address: E, abi, functionName: 'post', args: [msgId, sender.address, recipient, amount, fee, expiry, payload, senderSig, [hop1.address, hop2.address], [h1, h2]] }))
await wait(ph); console.log('gateway posted msg', msgId, 'tx', ph, `(locked amount ${formatEther(amount)} + fee ${formatEther(fee)} OKB from the sender's deposit)`)
let settledAt
if (selfRecv) {
  const rd = await read('receiptDigest', [msgId])
  const st = await again(async () => w(hop2).writeContract({ address: E, abi, functionName: 'settle', args: [msgId, await recv.signMessage({ message: { raw: rd } })] }))
  const r = await wait(st); settledAt = r.blockNumber
  console.log('receipt signed by the recipient, submitted by the gateway, settle tx', st, 'status', r.status)
  for (const l of parseEventLogs({ abi, logs: r.logs })) if (['Settled', 'Delivered', 'ProtocolFee', 'Paid'].includes(l.eventName))
    console.log('  event', l.eventName, Object.entries(l.args).filter(([k]) => k !== 'msgId').map(([k, v]) => `${k} ${typeof v === 'bigint' ? formatEther(v) : v}`).join(' '))
}
console.log('waiting for settlement...')
for (let i = 0; i < 60; i++) {
  const m = await again(() => read('getMsg', [msgId], settledAt))
  if (m.settled) {
    if (!selfRecv) await new Promise(r => setTimeout(r, 3000))
    const a = await snap(settledAt), d = k => a[k] - before[k], got = d('rcpt') + d('owed'), relays = d('hop1') + d('hop2')
    console.log(`SETTLED. recipient ${recipient} balance ${formatEther(before.rcpt)} -> ${formatEther(a.rcpt)} OKB: change ${formatEther(d('rcpt'))}` +
      (d('owed') ? ` (+ ${formatEther(d('owed'))} credited in the escrow)` : '') + `, amount ${formatEther(amount)}, exact ${got === amount}` + (selfRecv ? '' : ' (the phone paid its own settle gas out of this)'))
    console.log(`fee ${formatEther(fee)}: treasury +${formatEther(d('tre'))} (10% ${d('tre') === fee / 10n}), relays +${formatEther(relays)} (90% ${relays === fee - fee / 10n}): hop1 +${formatEther(d('hop1'))} hop2 +${formatEther(d('hop2'))}`)
    console.log(`sender wallet spent ${formatEther(spent0 - await pub.getBalance({ address: sender.address }))} OKB in this run (deposit + funding + gas); deposit left ${formatEther(await read('deposits', [sender.address]))}`)
    process.exit(0)
  }
  await new Promise(r => setTimeout(r, 5000))
}
console.log('not settled after 5 min')
