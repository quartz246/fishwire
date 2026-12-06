# Fishwire on-chain spec (for the phone apps): escrow v3, a relayed message carries a real payment

Chain: X Layer mainnet, chain id **196**, RPC `https://rpc.xlayer.tech`. Currency: native OKB (wei, 18 dp), for the amount and for the fee.
Escrow (v3, live): `0xc1a8e6a84386406fbf16288b942e06d7653450b6` · circuit #1 on processor `0x97eF916F5787B5577fE7Fb874c291694d20f3A8D` (also in `out/deployment.json`). The circuit is the same one v2 used (not re-minted).
Retired: v2 `0xac28d3b39a68560116d07da4ac4be0ede5e988d1` (only the fee moved), v1 `0x0f96…d7f4` (no protocol cut). ABI: `out/RelayEscrow.abi.json`.

What changed from v2: the voucher, `post`, `Posted` and `getMsg` gained `amount`; `settle` pays the amount to the recipient; new event `Delivered`. Hop stamp, receipt, circuit, facts, deposit and withdraw calls are the same.

Every signature is a standard Ethereum **personal_sign (EIP-191)** over a 32-byte digest:
`sig = sign( keccak256("\x19Ethereum Signed Message:\n32" ‖ digest) )`, 65 bytes `r ‖ s ‖ v`, v = 27/28, low-s.
web3j: `Sign.signPrefixedMessage(digest, keyPair)`. Each phone has one secp256k1 key; its address is its mesh id.

All `abi.encode` below = standard Solidity ABI encoding: every static field left-padded to 32 bytes.

## 1. Voucher (sender, offline, once per message)
```
digest = keccak256( abi.encode(
  address escrow, uint256 chainId(=196), bytes32 msgId, address sender, address recipient,
  uint256 amount, uint256 fee, uint64 expiry, bytes32 keccak256(payload) ) )      // 9 × 32 = 288 bytes before hashing
byte offsets: escrow 0 · chainId 32 · msgId 64 · sender 96 · recipient 128 · amount 160 · fee 192 · expiry 224 · payloadHash 256
```
- `msgId`: 32 random bytes chosen by the sender.
- `amount`: wei paid to the recipient; must fit uint96; 0 is allowed (a message with no payment).
- `fee`: wei paid to the relays and the treasury; must fit uint96.
- `amount + fee` must be ≤ the sender's on-chain deposit when the gateway posts (both are locked at post).
- `expiry`: unix seconds; post must happen before it; refund possible from it on.
- `payload`: the message bytes, ≤ 2048 (encrypt to the recipient if private; the escrow only hashes it).

## 2. Hop stamp (every phone that carries the message) — same as v2
```
digest = keccak256( abi.encode(bytes32 msgId, address prev, address hop) )   // 96 bytes
prev = sender for the first hop, else the previous hop's address; hop = this phone's address.
```
The message carries `hops[]` and `hopSigs[]` in order. A hop must not be the sender, the recipient, or repeat.

## 3. Post (gateway = last hop, the first phone with data)
`post(bytes32 msgId, address sender, address recipient, uint96 amount, uint96 fee, uint64 expiry, bytes payload, bytes senderSig, address[] hops, bytes[] hopSigs)` — selector `0xcfd3dba5`.
`msg.sender` must be the last hop (or the sender itself when `hops` is empty). Max 8 hops. Locks `amount + fee` from the
sender's deposit; reverts `"deposit"` if the deposit is smaller, `"voucher"` if any signed field (amount included) differs.
Emits `Posted(bytes32 indexed msgId, address indexed sender, address indexed recipient, uint256 amount, uint256 fee, uint64 expiry, bytes payload, address[] hops)`
topic0 `0x538714b52810b2de54900d43d22b15bf5d203811cf3d072f2695f1e8e94bc0e8`. Log data words: 0 amount · 1 fee · 2 expiry · 3 offset of payload · 4 offset of hops.
The recipient app reads its messages with `eth_getLogs` filtered on topic3 = its address.

## 4. Receipt (recipient) — same digest as v2; signing it is what releases the amount
```
digest = keccak256( abi.encode(bytes32 msgId, string "delivered") )
       = keccak256( msgId ‖ 0x…40 ‖ 0x…09 ‖ "delivered" right-padded to 32 bytes )   // 128 bytes
```
Anyone submits `settle(bytes32 msgId, bytes receiptSig)` — selector `0x2eb42332` (the recipient, or the receipt
travels back over the mesh to any phone with data; the recipient needs no gas to be paid). `settle(msgId, 0x)` after expiry = refund.
When the amount is paid: `Delivered(bytes32 indexed msgId, address indexed recipient, uint256 amount)`
topic0 `0x412a2e49e2fbaa8106a12b6da52f3230d42664f1820de27b3a1806eecb295450` (topic2 = recipient). Not emitted when the amount is 0 or on a refund.
The amount is pushed to the recipient's address in the same transaction (plain transfer, 30 000 gas). A recipient that
cannot take a push (a contract that reverts or needs more gas) is credited in `balances(recipient)` instead and pulls it with `withdraw()`.

## 5. Decision (TapeOut circuit, 20 NAND, hash in `circuit/out.json`) — circuit and facts same as v2
Input byte, bit 0 first: `locked, notSettled, receiptValid, pathValid, distinct, expired, pathNonEmpty, voucherValid`.
Outputs:
- bit0 **PAY_PATH**: `amount` to the recipient; then the fee: 10 % to the Fishwire `treasury` (PROTOCOL_BPS 1000, event `ProtocolFee(msgId, amount)`); the relays' 90 % splits gateway 40 % + dust, the rest equal among other hops; 1 hop = all 90 %.
- bit1 **DELIVERED_DIRECT** (no hops): `amount` to the recipient; fee back to the sender's deposit.
- bit2 **REFUND** (expired and not all checks good): `amount + fee` back to the sender's deposit.

Nothing set → revert `RulesNotMet(facts, out)`. Event `Settled(msgId, decision, facts)`
topic0 `0x5266982bec15834748c78e0da01fd3aa34bfb3de5583fc321e91d0d534055c53`; `Paid(msgId, hop, amount)`
topic0 `0x606160394df2742a67735645b7e783304d61d2dbc5b550e8c6acfaf27b6291d7` (relay and treasury credits).
A posted message whose path is bad (forged or repeated hop) never pays anyone: it can only refund after expiry.
Phones can evaluate the same netlist offline (TAP-02: NAND over signals 0=0, 1=1, inputs from 2) to show
"you will be paid X" before anything is posted.

## 6. Money
| call | selector | who |
|---|---|---|
| `deposit()` payable | `0xd0e30db0` | sender, while online; must cover amount + fee of what it will send |
| `requestWithdraw(uint256)` / `finishWithdraw()` | `0x745400c9` / `0x0cad1d41` | sender; 6 h delay so outstanding vouchers stay good |
| `withdraw()` | `0x3ccfd60b` | relays pull earnings (and a recipient whose push failed) |
| `deposits(address)` / `balances(address)` | `0xfc7e286d` / `0x27e235e3` | views: gateways check the deposit ≥ amount + fee before carrying |
| `voucherDigest(bytes32 msgId, address sender, address recipient, uint256 amount, uint256 fee, uint64 expiry, bytes payload)` | `0x79e71da7` | view to self-test the phone's encoding |
| `hopDigest` / `receiptDigest` | `0x4fe5d0ae` / `0xf74c8cac` | views to self-test the phone's encoding |
| `getMsg(bytes32)` / `facts(bytes32,bytes)` | `0x0eb66f87` / `0xe30beb79` | views |

`getMsg` returns the tuple `(address sender, address recipient, uint96 fee, uint64 expiry, bool settled, bool pathValid, bool distinct, bool voucherValid, uint96 amount, address[] hops)`.
Raw return words: 0 = 0x20 · 1 sender · 2 recipient · 3 fee · 4 expiry · 5 **settled** (same place as v2) · 6 pathValid · 7 distinct · 8 voucherValid · 9 **amount** · 10 offset of hops.

## 7. Packets (what travels between phones and to a relay node)
**Mesh packet** (JSON, one per frame; frame = 4-byte big-endian length + bytes):
```
{ "t":"msg", "id":"0x…32", "sender":"0x…", "recipient":"0x…", "amount":"<wei, decimal string>", "fee":"<wei, decimal string>",
  "expiry":<unix seconds>, "body":"<text>", "bin":"<hex payload when private, else \"\">", "senderSig":"0x…65",
  "hops":[{"a":"0x… hop address","s":"0x…65 hop stamp"}], "next":"0x… address of the phone it is handed to" }
```
`amount` is new in v3. A packet without it is posted with amount 0 (its voucher must then have been signed with amount 0).

**Satellite text** (`POST /sat`, parts `HOP1 i/n tag <base64url>`); the rebuilt bytes, big-endian:
```
ver 1 (=1) | id 32 | sender 20 | recipient 20 | amount 12 | fee 12 | expiry 8 | sig 65 | nHops 1 | hops (20 + 65 each) | len 2 | payload | priv 1
```
**Sky** (`POST /sky`, hex), big-endian:
```
ver 1 (=3) | nonce 4 | sender 20 | recipient 20 | amount 8 | fee 8 | expiry 4 | sig 65 | len 1 | msg
msgId = keccak256( "hop-sky" ‖ sender ‖ nonce4 )   (never travels)
```
Sky `amount` and `fee` are 8 bytes each: at most 2^64 − 1 wei ≈ 18.44 OKB.
