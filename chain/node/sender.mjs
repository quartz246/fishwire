// A Fishwire sender with no data: signs a payment voucher offline and hands it to a nearby phone over the mesh.
// The phone (which has data) signs its hop, posts to the escrow on X Layer, and earns when the receiver signs.
// Usage: node node/sender.mjs <phone> <recipient> "<note>" [feeOKB] [amountOKB]      (amountOKB default 0.001: the payment the note carries)
import net from 'net'; import fs from 'fs'; import os from 'os'; import crypto from 'crypto'
import { Bonjour } from 'bonjour-service'
import { createPublicClient, http, defineChain, parseEther, toHex } from 'viem'
import { privateKeyToAccount } from 'viem/accounts'
const [phone, recipient, body = 'Pay the farm 40 dollars for the seeds.', feeOkb = '0.0002', amountOkb = '0.001'] = process.argv.slice(2)
const H = os.homedir() + '/.hop/'
const xl = defineChain({ id: 196, name: 'X Layer', nativeCurrency: { name: 'OKB', symbol: 'OKB', decimals: 18 }, rpcUrls: { default: { http: ['https://rpc.xlayer.tech'] } } })
const pub = createPublicClient({ chain: xl, transport: http(), pollingInterval: 400 })
const me = privateKeyToAccount(fs.readFileSync(H + (process.env.SENDER_KEY || 'hop1') + '.key', 'utf8').trim())
const dep = JSON.parse(fs.readFileSync(new URL('../out/deployment.json', import.meta.url))); const E = dep.escrow
const abi = JSON.parse(fs.readFileSync(new URL('../out/RelayEscrow.abi.json', import.meta.url)))
const NAME = me.address.toLowerCase(), PHONE = phone.toLowerCase()
const log = (...a) => console.log(new Date().toISOString().slice(11, 19), ...a)
// the voucher is signed before any connection: the sender needs no data for this step (digest fetched here only to reuse the contract's encoder)
const id = '0x' + crypto.randomBytes(32).toString('hex'), fee = parseEther(feeOkb), amount = parseEther(amountOkb), expiry = BigInt(Math.floor(Date.now() / 1000) + 86400)
const digest = await pub.readContract({ address: E, abi, functionName: 'voucherDigest', args: [id, me.address, recipient, amount, fee, expiry, toHex(body)] })
const senderSig = await me.signMessage({ message: { raw: digest } })
const packet = { t: 'msg', id, sender: NAME, recipient: recipient.toLowerCase(), amount: amount.toString(), fee: fee.toString(), expiry: Number(expiry), body, senderSig, hops: [], next: PHONE, bin: '' }
const frame = b => { const h = Buffer.alloc(4); h.writeUInt32BE(b.length); return Buffer.concat([h, b]) }
let done = false, sent = false
function wire(s, how) {
  let buf = Buffer.alloc(0)
  s.setNoDelay(true)
  s.write(frame(Buffer.concat([Buffer.from([1]), Buffer.from(NAME)])))
  const hello = () => { try { s.write(frame(Buffer.from(JSON.stringify({ t: 'hello', a: NAME, dist: 99, name: process.env.NICK || 'Sender' })))) } catch {} }
  hello(); const hi = setInterval(hello, 3000)
  s.on('data', d => { buf = Buffer.concat([buf, d]); while (buf.length >= 4) { const n = buf.readUInt32BE(0); if (buf.length < 4 + n) break
    const f = buf.subarray(4, 4 + n); buf = buf.subarray(4 + n); if (f[0] === 1) { log('linked to', f.subarray(1, 11).toString(), how); continue }
    let m; try { m = JSON.parse(f.toString()) } catch { continue }
    if (m.t === 'hello' && m.a === PHONE && m.dist === 0 && !sent) { sent = true; setTimeout(() => { s.write(frame(Buffer.from(JSON.stringify(packet)))); log('handed payment', id.slice(0, 10), 'to the phone, amount', amountOkb, 'OKB, fee', feeOkb, 'OKB') }, Number(process.env.DELAY_MS || 0)) }
    if (m.t === 'ack' && m.id === id && !done) { log('phone confirmed it has the payment'); done = true; setTimeout(() => process.exit(0), 800) } } })
  s.on('error', () => {}); s.on('close', () => clearInterval(hi))
}
const bj = new Bonjour({ interface: process.env.IFACE }); const tried = new Set()
// advertise like any Fishwire node: the phone finds us and dials (and we also dial it if we see it first)
const server = net.createServer(s => wire(s, '(phone dialed in)')).listen(0, () => bj.publish({ name: NAME, type: 'hopmesh', protocol: 'tcp', port: server.address().port }))
bj.find({ type: 'hopmesh', protocol: 'tcp' }, svc => { if (svc.name !== PHONE) return
  const host = (svc.addresses || []).find(a => a.includes('.')) || svc.host, k = host + ':' + svc.port; if (tried.has(k)) return; tried.add(k)
  const s = net.connect(svc.port, host); s.on('connect', () => wire(s, '(dialed phone)')); s.on('error', e => log('dial failed', k, e.code)) })
setTimeout(() => { if (!done) { log('gave up: phone not found or no ack'); process.exit(1) } }, Number(process.env.TIMEOUT_MS || 40000))
