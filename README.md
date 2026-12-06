<p align="center"><img src="brand/fishwire_logo_256.png" width="128" alt="Fishwire"></p>

# Fishwire: pay with no signal

**Every phone with data becomes a paid cell tower.** A Fishwire payment hops from phone to phone over Bluetooth and Wi-Fi until it reaches someone with data, who posts it on X Layer. Relays are paid only when the receiver signs that it arrived, and a public **TapeOut circuit** decides who gets paid. No delivery, no charge.

Built for **OKX X Layer TapeOut Accelerate (Build X Series)**.

- Chain: X Layer mainnet (chain id 196)

| What | Address |
|---|---|
| TapeOut processor (named "Hop" on-chain) | `0x97eF916F5787B5577fE7Fb874c291694d20f3A8D` |
| Circuit ID | `1` (20 NAND, 8 inputs, 3 outputs, netlist hash `0xb051c43df3ad63016368ac4a479779a375fb0a5c5401e0772e4b2438c00b1be3`) |
| Relay escrow (v2, 10% protocol fee) | `0xac28d3b39a68560116d07da4ac4be0ede5e988d1` |
| Relay escrow (v1, first runs) | `0x0f96d6b102f969b51d5f8f67919907134287d7f4` |

## How it works

1. **Sender, offline:** prepays a small deposit into the escrow while online. Later, with no data, the phone signs a *voucher* for one message: receiver, fee, expiry, payload hash.
2. **Relays:** each phone that carries the packet signs its hop. Each phone's agent hands the packet to the neighbour closest to data. If nobody is near, it holds the packet and passes it on later (store and forward). It re-sends until the next hop confirms.
3. **Gateway (the first relay with data):** calls `post()`. The message travels in the `Posted` event, so no server is needed.
4. **Receiver:** finds the message on chain and signs a receipt. `settle()` reads eight signed facts, asks the TapeOut circuit, and pays out:
   - `PAY_PATH`: 10% to the protocol. The other 90% goes to the relays (the gateway gets 40% of it, the rest is split equally).
   - `DELIVERED_DIRECT`: fee back to the sender.
   - `REFUND`: fee back to the sender after expiry.

**Circuit inputs (bit 0 first):** locked, notSettled, receiptValid, pathValid, distinct, expired, pathNonEmpty, voucherValid. The escrow pins the netlist hash and checks it on every settle. Phones can evaluate the same netlist offline (TAP-02).

**Trust:** every input is signed by the party a lie would hurt: sender voucher, relay hops, receiver receipt.

## Privacy
- **Private addresses** (`hop:<pubkey>`): each send goes to a fresh one-time (stealth) address, and the payload is AES-GCM encrypted to the receiver. Relays and chain watchers see a never-seen address and ciphertext.
- **One-time key receipts:** the receiver signs the receipt with the one-time key.
- **No SIM, no IP:** the mesh hops carry neither.
- **Limit:** the sender's deposit address is visible on chain.

## When nobody is near
- **Satellite text:** a held packet packs into ~270 characters (two 150-character parts, `HOP1 i/n tag data`) for any satellite text messenger. The Fishwire bridge (`POST /sat`) rebuilds and posts it.
- **Satellite networks:** phones on direct-to-cell satellite (Android 15+ `TRANSPORT_SATELLITE`; the app declares `PROPERTY_SATELLITE_DATA_OPTIMIZED`) act as gateways.
- **Sky beam (experimental, our own uplink):** a stock phone's Bluetooth sends pre-whitened advertisements that air as a slow tone on 2402 MHz. See [`sky/README.md`](sky/README.md).

## Measured, simulated, not done

**Measured live on mainnet:**
- Mesh payment from a phone set to no data, through a relay with data: posted, then settled with a receipt, 16 s from send to payout.
- Private send: received, decrypted, and settled with a one-time key.
- 10% / 90% split on escrow v2.
- Circuit eval matches the reference on all 256 inputs on chain.

**Simulated:**
- The satellite messenger's own hop: the text parts were delivered to the bridge by us.
- The Sky-beam receiver in orbit. A real phone transmits at −2 dBm; the simulation needs about a 33 dBi antenna in orbit for 90% delivery.

**Not done:**
- No receiver in orbit.
- No ground SDR capture of Sky beam yet.

## Repo

| Path | What |
|---|---|
| `android/` | Fishwire app (Kotlin, Compose): wallet, Wi-Fi + Bluetooth mesh links, agent routing, private sends, satellite text, Sky beam |
| `chain/contracts/RelayEscrow.sol` | escrow that asks the TapeOut circuit |
| `chain/circuit/` | netlist builder, reference simulator, TAP-02 cross-check |
| `chain/scripts/` | mint circuit, deploy, live end-to-end run |
| `chain/node/relay.mjs` | relay node and satellite bridge, for any device with data |
| `chain/SPEC.md` | exact bytes every phone signs |
| `sky/` | Sky beam whitening check, link budget, simulation |

**Build the app:** `cd android && ./gradlew :app:assembleDebug` (JDK 21).

**Run the contract tests:** `cd chain && npm install && npx hardhat test`.
