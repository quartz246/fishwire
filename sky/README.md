# Hop Sky: our own phone-to-satellite uplink (experimental, not flown)

## Idea
A phone app cannot change its Bluetooth radio, but it does choose the bytes in an advertisement. Bluetooth whitens
(scrambles) every PDU with a known LFSR (x^7 + x^4 + 1) seeded by the channel. The app pre-whitens its manufacturer data
for channel 37, so on 2402 MHz that part of the advertisement goes on air as all 1s or all 0s. GFSK then sends a steady
+250 kHz or -250 kHz tone for 216 µs (27 bytes × 8 µs). One advertisement is one slow FSK symbol, about 9 per second
(110 ms per symbol in the app). A satellite software radio on 2402 MHz finds the Doppler shift from a sync word, sums
the energy of the two tones per symbol, combines repeats, and checks a CRC.

The same pre-inverted-whitening trick is already used to make BLE chips emit a continuous carrier (for AoA/AoD), per the
CSDN whitening write-up cited below. What Hop adds is using it as a modulation (one advert = one symbol) from a stock
Android app, plus the frame, the receiver and the payment packet.

Frame (SkyLink.kt): SYNC 0x1ACFFC1D (32 symbols) ‖ len ‖ sky packet ‖ CRC-16, each data bit repeated R times.
Sky packet: ver 2 ‖ nonce 4 ‖ sender 20 ‖ recipient 20 ‖ fee 8 ‖ expiry 4 ‖ voucher sig 65 ‖ len 1 ‖ message
(123 bytes + message). msgId = keccak256("hop-sky" ‖ sender ‖ nonce) is never sent. A ground station forwards the
decoded packet (hex) to the Hop bridge, `POST /sky`. The bridge rebuilds the voucher and posts it to the escrow as the gateway.

## Status
| Part | State |
|---|---|
| Whitening: spec LFSR vs the app's code, channels 0–39 × 64 B | **measured: identical** (`whitening_check.py`) |
| Whitening vs the published channel 37/38 keystreams (34 B) | **measured: match** (8d d2 57 a1 3d a7 66 b0 …) |
| Tone bytes de-whiten to all 0xFF / 0x00 on channel 37, offset 12 | **measured: pass** (software only) |
| Phone advertising power on the moto (TX_POWER_HIGH, legacy) | **measured: −2 dBm** (Android caps requests at TX_POWER_MAX = +1 dBm) |
| Android puts our bytes at PDU offset 12, unchanged, on channel 37 | **not checked**: needs a 2.4 GHz SDR (HackRF or PlutoSDR, not owned) |
| Bridge `/sky` decode → voucher recovers the sender | **measured offline** (`skytest`); no mainnet tx sent |
| Uplink performance | **simulation only** (`sim.py`, results below) |
| Hop receivers in orbit | **roadmap** |

## Link budget (500 km LEO, 2402 MHz)
FSPL is 154.0 dB at zenith (500 km) and 159.2 dB at 30° elevation (909 km). The phone has −3 dBi body loss. Receiver
noise is −174 dBm/Hz + 2 dB NF.

| Phone TX | Elevation | Repeat R | Sat antenna for ≥90% packets | Pr at that gain | Symbols | Time at 110 ms/symbol |
|---|---|---|---|---|---|---|
| +1 dBm | 30 deg | 1 | **38 dBi** (92% of 12) | -123.2 dBm | 1168 | 2.1 min |
| +1 dBm | 30 deg | 3 | **35 dBi** (100% of 12) | -126.2 dBm | 3440 | 6.3 min |
| +1 dBm | 30 deg | 9 | **32 dBi** (100% of 12) | -129.2 dBm | 10256 | 18.8 min |
| +1 dBm | zenith 500 km | 1 | **34 dBi** (100% of 12) | -122.0 dBm | 1168 | 2.1 min |
| +1 dBm | zenith 500 km | 3 | **30 dBi** (92% of 12) | -126.0 dBm | 3440 | 6.3 min |
| +1 dBm | zenith 500 km | 9 | **26 dBi** (92% of 12) | -130.0 dBm | 10256 | 18.8 min |
| -2 dBm | 30 deg | 1 | **42 dBi** (100% of 12) | -122.2 dBm | 1168 | 2.1 min |
| -2 dBm | 30 deg | 3 | **39 dBi** (92% of 12) | -125.2 dBm | 3440 | 6.3 min |
| -2 dBm | 30 deg | 9 | **34 dBi** (100% of 12) | -130.2 dBm | 10256 | 18.8 min |
| -2 dBm | zenith 500 km | 1 | **36 dBi** (92% of 12) | -123.0 dBm | 1168 | 2.1 min |
| -2 dBm | zenith 500 km | 3 | **33 dBi** (92% of 12) | -126.0 dBm | 3440 | 6.3 min |
| -2 dBm | zenith 500 km | 9 | **29 dBi** (100% of 12) | -130.0 dBm | 10256 | 18.8 min |

(Simulation, 12 Monte Carlo trials per point, 1 dB gain steps, 137-byte sky packet. Sync is sent once, as in SkyLink.kt.)

## Reading
- With the moto's measured −2 dBm, a stock phone needs a high-gain receive antenna in orbit. At −2 dBm and zenith it needs about 33 dBi with R=3 (6.3 min, longer than a 3–5 min pass), 36 dBi with R=1 (2.1 min, fits a pass), or 29 dBi with R=9 (18.8 min, several passes). At 30° elevation add about 5 dB. 33–36 dBi at 2.4 GHz means a dish or array of roughly 1–1.5 m. That is feasible for a dedicated receiver satellite, but it is not a cubesat patch. Raising R to 9 saves only about 4 dB, not 9.5, because the 32-symbol sync word is not repeated and becomes the limit. Repeating the sync R times is the next change.
- The weak link is power. Android exposes at most +1 dBm for advertising, about 9–20 dB below the ≥ +10 to +20 dBm that
  BLE-to-space chips use with an added amplifier. A phone whose stack allows higher advertising power, or a dongle with a
  PA, gains dB for dB.
- Simplifications in the sim: symbol timing is assumed known (each advert is a burst the receiver finds by energy), only
  the tone part of each advert is used, and the run has no fading, no interference and constant Doppler over the frame.

## Ground validation plan (needs an SDR)
1. Capture channel 37 with a HackRF or PlutoSDR next to the phone in Sky mode. Confirm the 216 µs ±250 kHz tones and the
   byte offset (the `dataOffset` in SkyLink).
2. Add attenuators (or distance) to emulate the 154–159 dB path, then decode with `sim.py`'s receiver on real IQ.
3. Feed the decoded packet to `POST /sky` and watch the escrow post and settle.

Sources: whitening keystream and the continuous-carrier trick:
https://blog.csdn.net/bitslink/article/details/142868332 ; de-whitening polynomial and seed:
https://github.com/jorgecmc/ble_adv_packet_decode
