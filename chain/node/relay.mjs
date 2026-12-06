// Fishwire relay node (any device with data): joins the phone mesh over Wi-Fi (mDNS _hopmesh._tcp + TCP frames),
// advertises "has data" (dist 0), signs its hop on packets handed to it and posts them to the escrow on X Layer.
// Also acts as the recipient inbox for RECIPIENT_KEY: settles messages addressed to it (signs the receipt, which pays it the amount).
import net from 'net'; import http2 from 'http'; import fs from 'fs'; import os from 'os'
import { Bonjour } from 'bonjour-service'
import { createPublicClient, createWalletClient, http, defineChain, formatEther, recoverMessageAddress, keccak256 } from 'viem'
import { privateKeyToAccount } from 'viem/accounts'
const H = os.homedir() + '/.hop/'
const xl = defineChain({ id: 196, name: 'X Layer', nativeCurrency: { name: 'OKB', symbol: 'OKB', decimals: 18 }, rpcUrls: { default: { http: ['https://rpc.xlayer.tech'] } } })
const pub = createPublicClient({ chain: xl, transport: http(), pollingInterval: 400 })   // check the chain often: confirmations show up within a block
const me = privateKeyToAccount(fs.readFileSync(H + (process.env.RELAY_KEY || 'hop2') + '.key', 'utf8').trim())
const inbox = privateKeyToAccount(fs.readFileSync(H + (process.env.RECIPIENT_KEY || 'deployer') + '.key', 'utf8').trim())
const dep = JSON.parse(fs.readFileSync(new URL('../out/deployment.json', import.meta.url))); const E = dep.escrow
const abi = JSON.parse(fs.readFileSync(new URL('../out/RelayEscrow.abi.json', import.meta.url)))
const NAME = me.address.toLowerCase(), NICK = process.env.NICK || 'Shop relay'
const t = () => new Date().toISOString().slice(11, 19)
const log = (...a) => console.log(t(), ...a)
const conns = new Set()
const frame = b => { const h = Buffer.alloc(4); h.writeUInt32BE(b.length); return Buffer.concat([h, b]) }
function adopt(s) {
  s.setNoDelay(true); const c = { s, name: null, buf: Buffer.alloc(0) }; conns.add(c)
  s.write(frame(Buffer.concat([Buffer.from([1]), Buffer.from(NAME)])))
  s.on('data', d => { c.buf = Buffer.concat([c.buf, d]); while (c.buf.length >= 4) { const n = c.buf.readUInt32BE(0); if (c.buf.length < 4 + n) break
    const body = c.buf.subarray(4, 4 + n); c.buf = c.buf.subarray(4 + n)
    if (body[0] === 1) { c.name = body.subarray(1).toString(); log('peer connected', c.name.slice(0, 10)) } else onData(body.toString(), c) } })
  s.on('error', () => {}); s.on('close', () => conns.delete(c))
}
const send = str => { for (const c of conns) if (c.name) try { c.s.write(frame(Buffer.from(str))) } catch {} }
const server = process.env.NOMESH ? null : net.createServer(adopt).listen(Number(process.env.PORT || 47474), () => {
  const port = server.address().port
  const bj = new Bonjour({ interface: process.env.IFACE }); bj.publish({ name: NAME, type: 'hopmesh', protocol: 'tcp', port })
  const dialed = new Set()
  bj.find({ type: 'hopmesh', protocol: 'tcp' }, svc => {
    if (svc.name === NAME || dialed.has(svc.name)) return; dialed.add(svc.name)
    const host = (svc.addresses || []).find(a => a.includes('.')) || svc.host
    log('found phone', svc.name.slice(0, 10), host + ':' + svc.port); adopt(net.connect(svc.port, host))
  })
  log(`${NICK} ${NAME} listening :${port}, has data, escrow ${E}`)
})
if (process.env.NOMESH) log('mesh off: satellite bridge only on :47475')
setInterval(() => send(JSON.stringify({ t: 'hello', a: NAME, dist: 0, name: NICK })), 3000)
const seen = new Set()
// Payments this relay posted that are not settled yet: id -> sender. When the receiver signs, the sender is told
// over the mesh ("done"), so a phone with no data still learns that its payment arrived.
const pending = new Map()
setInterval(async () => {
  for (const [id, sender] of [...pending]) {
    try {
      const m = await pub.readContract({ address: E, abi, functionName: 'getMsg', args: [id] })
      if (!m.settled) continue
      pending.delete(id); log('DELIVERED', id.slice(0, 10), '-> telling the sender over the mesh')
      const note = JSON.stringify({ t: 'done', id, to: sender })
      send(note); setTimeout(() => send(note), 1200); setTimeout(() => send(note), 3000)
    } catch {}
  }
}, 1000)
async function onData(s, c) {
  let p; try { p = JSON.parse(s) } catch { return }
  if (p.t !== 'msg' || p.next !== NAME) return
  const from = p.hops.length ? p.hops[p.hops.length - 1].a : p.sender
  send(JSON.stringify({ t: 'ack', id: p.id, by: NAME, to: from }))
  if (seen.has(p.id)) return; seen.add(p.id)
  await carry(p, 'mesh')
}
async function carry(p, via) {
  const amount = BigInt(p.amount || '0')   // decimal wei string; packets without it carry no payment
  log(`[${via}] packet ${p.id.slice(0, 10)} from ${p.sender.slice(0, 10)} -> ${p.recipient.slice(0, 10)} amount ${formatEther(amount)} OKB, fee ${formatEther(BigInt(p.fee))} OKB, ${p.hops.length} hops so far`)
  const prev = p.hops.length ? p.hops[p.hops.length - 1].a : p.sender
  const hd = await pub.readContract({ address: E, abi, functionName: 'hopDigest', args: [p.id, prev, me.address] })
  const hops = [...p.hops.map(h => h.a), me.address], sigs = [...p.hops.map(h => h.s), await me.signMessage({ message: { raw: hd } })]
  const payload = p.bin ? (p.bin.startsWith('0x') ? p.bin : '0x' + p.bin) : '0x' + Buffer.from(p.body, 'utf8').toString('hex')
  if (p.bin) log('private send: one-time recipient, encrypted payload', (payload.length - 2) / 2, 'bytes')
  try {
    const tx = await createWalletClient({ account: me, chain: xl, transport: http() }).writeContract({ address: E, abi, functionName: 'post',
      args: [p.id, p.sender, p.recipient, amount, BigInt(p.fee), BigInt(p.expiry), payload, p.senderSig, hops, sigs] })
    await pub.waitForTransactionReceipt({ hash: tx }); log('POSTED on X Layer tx', tx)
    pending.set(p.id, p.sender)                  // tell the sender over the mesh once the receiver has signed
  } catch (e) { log('post failed', e.shortMessage || e.message) }
}
// Satellite bridge: Bluetooth satellite messengers deliver the packet as text parts "HOP1 i/n tag <base64url>".
// POST them (any order, one or many per request) to http://<bridge>:47475/sat; the bridge rebuilds and posts as gateway.
// Rebuilt bytes: ver 1 | id 32 | sender 20 | recipient 20 | amount 12 | fee 12 | expiry 8 | sig 65 | nHops 1 | hops (20+65 each) | len 2 | payload | priv 1.
const parts = new Map()
function unpack(b) {
  let o = 0; const take = n => { const x = b.subarray(o, o + n); o += n; return x }, hex = x => '0x' + Buffer.from(x).toString('hex')
  if (take(1)[0] !== 1) throw new Error('bad version')
  const id = hex(take(32)), sender = hex(take(20)), recipient = hex(take(20))
  const amount = BigInt(hex(take(12))).toString(), fee = BigInt(hex(take(12))).toString(), expiry = Number(BigInt(hex(take(8))))
  const senderSig = hex(take(65)), n = take(1)[0], hops = []
  for (let i = 0; i < n; i++) hops.push({ a: hex(take(20)), s: hex(take(65)) })
  const len = take(2).readUInt16BE(0), pl = take(len), priv = take(1)[0] === 1
  return { t: 'msg', id, sender, recipient, amount, fee, expiry, senderSig, hops, body: priv ? '' : Buffer.from(pl).toString('utf8'), bin: priv ? hex(pl) : '' }
}
// Hop Sky: a satellite ground station forwards the decoded sky packet (hex) to POST /sky.
// Format (SkyLink.kt): ver 3 | nonce 4 | sender 20 | recipient 20 | amount 8 | fee 8 | expiry 4 | sig 65 | len 1 | msg.
// msgId never travels: keccak256("hop-sky" | sender | nonce4).
export function unpackSky(b) {
  let o = 0; const take = n => { if (o + n > b.length) throw new Error('short packet'); const x = b.subarray(o, o + n); o += n; return x }
  const hex = x => '0x' + Buffer.from(x).toString('hex')
  if (take(1)[0] !== 3) throw new Error('bad sky version')
  const nonce = take(4), senderB = take(20), sender = hex(senderB), recipient = hex(take(20))
  const amount = BigInt(hex(take(8))).toString(), fee = BigInt(hex(take(8))).toString(), expiry = Number(BigInt(hex(take(4)))), senderSig = hex(take(65))
  const len = take(1)[0], msg = take(len)
  const id = keccak256(Buffer.concat([Buffer.from('hop-sky'), senderB, nonce]))
  const priv = len >= 62 && msg[0] === 0x48
  return { t: 'msg', id, sender, recipient, amount, fee, expiry, senderSig, hops: [], body: priv ? '' : Buffer.from(msg).toString('utf8'), bin: priv ? hex(msg) : '' }
}
http2.createServer((q, r) => {
  if (q.method === 'POST' && q.url.startsWith('/sky')) {
    let body = ''; q.on('data', d => body += d); q.on('end', async () => {
      try { const p = unpackSky(Buffer.from(body.trim().replace(/^0x/, ''), 'hex'))
        if (seen.has(p.id)) { r.writeHead(200); return r.end('already posted') }; seen.add(p.id)
        r.writeHead(200); r.end('sky packet ' + p.id); await carry(p, 'sky') }
      catch (e) { r.writeHead(400); r.end('bad sky packet ' + e.message) }
    }); return
  }
  if (q.method !== 'POST' || !q.url.startsWith('/sat')) { r.writeHead(404); return r.end() }
  let body = ''; q.on('data', d => body += d); q.on('end', async () => {
    const got = [...body.matchAll(/HOP1 (\d+)\/(\d+) ([0-9a-f]{6}) ([A-Za-z0-9_-]+)/g)]
    if (!got.length) { r.writeHead(400); return r.end('no HOP1 parts') }
    const total = +got[0][2], key = got[0][3] + '/' + total
    const m = parts.get(key) || new Map(); for (const g of got) m.set(+g[1], g[4]); parts.set(key, m)
    if (m.size < total) { r.writeHead(202); return r.end(`have ${m.size}/${total}`) }
    parts.delete(key)
    try { const p = unpack(Buffer.from([...Array(total)].map((_, i) => m.get(i + 1)).join(''), 'base64url'))
      if (seen.has(p.id)) { r.writeHead(200); return r.end('already posted') }; seen.add(p.id)
      r.writeHead(200); r.end('rebuilt packet ' + p.id); await carry(p, 'satellite') }
    catch (e) { r.writeHead(400); r.end('bad packet ' + e.message) }
  })
}).listen(Number(process.env.SAT_PORT || 47475), '127.0.0.1')
// recipient inbox: settle anything posted to RECIPIENT_KEY
let from = (await pub.getBlockNumber()) - 50n
let inboxBusy = false
setInterval(async () => { if (inboxBusy) return; inboxBusy = true; try {
  const head = await pub.getBlockNumber(); if (head < from) return
  const to = from + 99n < head ? from + 99n : head
  const ev = await pub.getContractEvents({ address: E, abi, eventName: 'Posted', args: { recipient: inbox.address }, fromBlock: from, toBlock: to }); from = to + 1n
  for (const l of ev) {
    const id = l.args.msgId; log(`INBOX ${inbox.address.slice(0, 10)} received ${formatEther(l.args.amount)} OKB, note "${Buffer.from(l.args.payload.slice(2), 'hex')}" via ${l.args.hops.length} relays`)
    const rd = await pub.readContract({ address: E, abi, functionName: 'receiptDigest', args: [id] })
    const tx = await createWalletClient({ account: inbox, chain: xl, transport: http() }).writeContract({ address: E, abi, functionName: 'settle', args: [id, await inbox.signMessage({ message: { raw: rd } })] })
    await pub.waitForTransactionReceipt({ hash: tx }); log('RECEIPT signed, relays paid, tx', tx)
  } } catch (e) { log('inbox err', e.shortMessage || e.message) } finally { inboxBusy = false } }, 700)
