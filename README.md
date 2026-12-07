<p align="center"><img src="brand/fishwire_logo_256.png" width="128" alt="Fishwire"></p>

# Fishwire: pay with no signal

**Turn it on and get paid as a relay. Pay anyone with no data. Private when you need it.** A Fishwire payment hops from phone to phone over Bluetooth and Wi-Fi until it reaches someone with data, who posts it on X Layer. When the receiver signs that it arrived, the escrow pays the receiver the amount and pays the relays their fee. A public **TapeOut circuit** decides every payout. No delivery, no charge.

Built for **OKX X Layer TapeOut Accelerate (Build X Series)**.

**Site and demo film:** https://fishwire.pages.dev · **White paper:** [`docs/Fishwire_Whitepaper.pdf`](docs/Fishwire_Whitepaper.pdf)

- Chain: X Layer mainnet (chain id 196)

| What | Address |
|---|---|
| TapeOut processor (named "Hop" on-chain) | `0x97eF916F5787B5577fE7Fb874c291694d20f3A8D` |
| Circuit ID | `1` (20 NAND, 8 inputs, 3 outputs, netlist hash `0xb051c43df3ad63016368ac4a479779a375fb0a5c5401e0772e4b2438c00b1be3`) |
| Relay escrow (v3: real payments, 10% protocol fee) | `0xc1a8e6a84386406fbf16288b942e06d7653450b6` |
| Earlier escrows (fee only) | v2 `0xac28d3b39a68560116d07da4ac4be0ede5e988d1`, v1 `0x0f96d6b102f969b51d5f8f67919907134287d7f4` |

## How it works

1. **Sender, offline:** adds money to a Fishwire balance in the escrow while online. Later, with no data, the phone signs a *voucher* for one payment: receiver, amount, relay fee, expiry, hash of the note.
2. **Relays:** each phone that carries the packet signs its hop. Each phone's agent hands the packet to the neighbour closest to data. If nobody is near, it holds the packet and passes it on later (store and forward). It re-sends until the next hop confirms. The relay runs as a background service and notifies its owner when a delivery is paid.
3. **Gateway (the first relay with data):** calls `post()`, which locks the amount and the fee. The note travels in the `Posted` event, so no server is needed.
4. **Receiver:** finds the payment on chain and signs a receipt. `settle()` reads eight signed facts, asks the TapeOut circuit, and pays out:
   - `PAY_PATH`: the amount goes to the receiver. Of the fee, 10% goes to the protocol and 90% to the relays (the gateway gets 40% of that, the rest is split equally).
   - `DELIVERED_DIRECT`: the amount goes to the receiver and the fee goes back to the sender.
   - `REFUND`: the amount and the fee go back to the sender after expiry.

**Circuit inputs (bit 0 first):** locked, notSettled, receiptValid, pathValid, distinct, expired, pathNonEmpty, voucherValid. The escrow pins the netlist hash and checks it on every settle. Phones can evaluate the same netlist offline (TAP-02).

**Trust:** every input is signed by the party a lie would hurt: sender voucher, relay hops, receiver receipt.

## Privacy
- **Private addresses** (`hop:<pubkey>`): each payment goes to a fresh one-time (stealth) address, and the note is AES-GCM encrypted to the receiver. Relays and chain watchers see a never-seen address and ciphertext.
- **One-time key receipts:** the receiver signs the receipt with the one-time key.
- **Not a mixer:** amounts and the sender's balance address are public, money enters and leaves through public X Layer addresses, and every payment ends with the receiver's signed receipt on chain.
- **Limit:** a private payment lands at its one-time address. A one-tap sweep to the main wallet is not built yet.

## When nobody is near
- **Satellite text:** a held packet packs into ~270 characters (two 150-character parts, `HOP1 i/n tag data`) for any satellite text messenger. The Fishwire bridge (`POST /sat`) rebuilds and posts it.
- **Satellite networks:** phones on direct-to-cell satellite (Android 15+ `TRANSPORT_SATELLITE`; the app declares `PROPERTY_SATELLITE_DATA_OPTIMIZED`) act as gateways.
- **Sky beam (experimental, our own uplink):** a stock phone's Bluetooth sends pre-whitened advertisements that air as a slow tone on 2402 MHz. See [`sky/README.md`](sky/README.md).

## Measured, simulated, not done

**Measured live on mainnet (escrow v3):**
- Earning as a relay: a phone with the app in the background carried a 0.0005 OKB payment. The receiver got 0.0005 OKB, the phone earned 0.00018 OKB (90% of the 0.0002 fee) and the protocol got 0.00002 (10%). Tx `0xc3991d2bfd81e90122e29c0f1f99aa40d8f4b46ebf6b524f299c6a3efb2c2ad1`.
- Paying with no data: a phone set to no data paid 0.001 OKB through a relay with data. The phone showed "Delivered" 7 s after the tap. Tx `0xc8c15e0728574afad04f7b113bf97dd6164015bfded319c3fd4e2ce4e3f8de0b`.
- Private payment: one-time address, 70 encrypted bytes, 0.0005 OKB received and settled with the one-time key.
- Circuit eval matches the reference on all 256 inputs on chain.

**Simulated:**
- The satellite messenger's own hop: the text parts were delivered to the bridge by us (run on the earlier escrow).
- The Sky-beam receiver in orbit. A real phone transmits at −2 dBm; the simulation needs about a 33 dBi antenna in orbit for 90% delivery.

**Not done:**
- The demo uses one phone and Fishwire relay nodes on the same Wi-Fi mesh. A multi-phone Bluetooth field test is next.
- Payments are in OKB; stablecoins are next.
- No iOS app and no third-party audit yet.
- No receiver in orbit.
- No ground SDR capture of Sky beam yet.

## Repo

| Path | What |
|---|---|
| `android/` | Fishwire app (Kotlin, Compose): wallet, pay screen, background relay service, Wi-Fi + Bluetooth mesh links, agent routing, private payments, satellite text, Sky beam |
| `chain/contracts/RelayEscrow.sol` | escrow that asks the TapeOut circuit |
| `chain/circuit/` | netlist builder, reference simulator, TAP-02 cross-check |
| `chain/scripts/` | mint circuit, deploy, live end-to-end run |
| `chain/node/relay.mjs`, `sender.mjs` | relay node with satellite bridge, and a sender node, for any device on the mesh |
| `chain/SPEC.md` | exact bytes every phone signs |
| `sky/` | Sky beam whitening check, link budget, simulation |
| `docs/` | white paper (HTML source and PDF) |
| `pages/` | the website (static page and a small function that serves the film with byte ranges) |

**Build the app:** `cd android && ./gradlew :app:assembleDebug` (JDK 21).

**Run the contract tests:** `cd chain && npm install && npx hardhat test`.
