# Hop on-chain spec (for the phone apps)

Chain: X Layer mainnet, chain id **196**, RPC `https://rpc.xlayer.tech`. Fee currency: native OKB (wei, 18 dp).
Escrow (v2, live): `0xac28d3b39a68560116d07da4ac4be0ede5e988d1` · circuit #1 on processor `0x97eF916F5787B5577fE7Fb874c291694d20f3A8D` (also in `out/deployment.json`). v1 `0x0f96…d7f4` is retired (no protocol cut). ABI: `out/RelayEscrow.abi.json`.

Every signature is a standard Ethereum **personal_sign (EIP-191)** over a 32-byte digest:
`sig = sign( keccak256("\x19Ethereum Signed Message:\n32" ‖ digest) )`, 65 bytes `r ‖ s ‖ v`, v = 27/28, low-s.
web3j: `Sign.signPrefixedMessage(digest, keyPair)`. Each phone has one secp256k1 key; its address is its mesh id.

All `abi.encode` below = standard Solidity ABI encoding: every static field left-padded to 32 bytes.

## 1. Voucher (sender, offline, once per message)
```
digest = keccak256( abi.encode(
  address escrow, uint256 chainId(=196), bytes32 msgId, address sender, address recipient,
  uint256 fee, uint64 expiry, bytes32 keccak256(payload) ) )      // 8 × 32 = 256 bytes before hashing
```
- `msgId`: 32 random bytes chosen by the sender.
- `fee`: wei; must fit uint96 and be ≤ the sender's on-chain deposit when the gateway posts.
- `expiry`: unix seconds; post must happen before it; refund possible from it on.
- `payload`: the message bytes, ≤ 2048 (encrypt to the recipient if private; the escrow only hashes it).

## 2. Hop stamp (every phone that carries the message)
```
digest = keccak256( abi.encode(bytes32 msgId, address prev, address hop) )   // 96 bytes
prev = sender for the first hop, else the previous hop's address; hop = this phone's address.
```
The message carries `hops[]` and `hopSigs[]` in order. A hop must not be the sender, the recipient, or repeat.

## 3. Post (gateway = last hop, the first phone with data)
`post(bytes32 msgId, address sender, address recipient, uint96 fee, uint64 expiry, bytes payload, bytes senderSig, address[] hops, bytes[] hopSigs)` — selector `0x378130ff`.
`msg.sender` must be the last hop (or the sender itself when `hops` is empty). Max 8 hops.
Emits `Posted(bytes32 indexed msgId, address indexed sender, address indexed recipient, uint256 fee, uint64 expiry, bytes payload, address[] hops)`
topic0 `0xcb3dd4ca9ac729e277ecad04c662ad189cf9ed7bc89dbd9c537e1dc5aba9996b`. The recipient app reads its messages
with `eth_getLogs` filtered on topic3 = its address.

## 4. Receipt (recipient)
```
digest = keccak256( abi.encode(bytes32 msgId, string "delivered") )
       = keccak256( msgId ‖ 0x…40 ‖ 0x…09 ‖ "delivered" right-padded to 32 bytes )   // 128 bytes
```
Anyone submits `settle(bytes32 msgId, bytes receiptSig)` — selector `0x2eb42332` (the recipient, or the receipt
travels back over the mesh to any phone with data). `settle(msgId, 0x)` after expiry = refund.

## 5. Decision (TapeOut circuit, 20 NAND, hash in `circuit/out.json`)
Input byte, bit 0 first: `locked, notSettled, receiptValid, pathValid, distinct, expired, pathNonEmpty, voucherValid`.
Outputs: bit0 **PAY_PATH** (10 % of the fee to the Hop `treasury` (PROTOCOL_BPS 1000, event `ProtocolFee(msgId, amount)`); the relays' 90 % splits gateway 40 % + dust, the rest equal among other hops; 1 hop = all 90 %),
bit1 **DELIVERED_DIRECT** (no hops: fee back to the sender's deposit), bit2 **REFUND** (expired and not all checks good:
fee back to the deposit). Nothing set → revert `RulesNotMet(facts, out)`. Event `Settled(msgId, decision, facts)`
topic0 `0x5266982bec15834748c78e0da01fd3aa34bfb3de5583fc321e91d0d534055c53`; `Paid(msgId, hop, amount)`
topic0 `0x606160394df2742a67735645b7e783304d61d2dbc5b550e8c6acfaf27b6291d7`.
Phones can evaluate the same netlist offline (TAP-02: NAND over signals 0=0, 1=1, inputs from 2) to show
"you will be paid X" before anything is posted.

## 6. Money
| call | selector | who |
|---|---|---|
| `deposit()` payable | `0xd0e30db0` | sender, while online |
| `requestWithdraw(uint256)` / `finishWithdraw()` | `0x745400c9` / `0x0cad1d41` | sender; 6 h delay so outstanding vouchers stay good |
| `withdraw()` | `0x3ccfd60b` | relays pull earnings |
| `deposits(address)` / `balances(address)` | `0xfc7e286d` / `0x27e235e3` | views: gateways check the deposit before carrying |
| `voucherDigest` / `hopDigest` / `receiptDigest` | `0x82f32d27` / `0x4fe5d0ae` / `0xf74c8cac` | views to self-test the phone's encoding |
| `getMsg(bytes32)` / `facts(bytes32,bytes)` | `0x0eb66f87` / `0xe30beb79` | views |
