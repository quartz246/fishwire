"""SIMULATION ONLY. Monte Carlo of the Hop Sky uplink: phone Bluetooth advert tones -> satellite software radio.
Frame and symbol mapping follow SkyLink.kt: SYNC 0x1ACFFC1D (32 bits, once), then [len, sky packet, CRC16] bits each
repeated REPEAT times. One advert = one symbol: a 216 us tone (27 bytes x 8 us) at +250 kHz ("1") or -250 kHz ("0")
on 2402 MHz, as pre-whitened manufacturer data makes it. Receiver: complex baseband 2 Msps, AWGN, unknown Doppler
(+-57 kHz) found by a coarse search on the sync word, noncoherent two-tone energy per symbol, majority vote, CRC.
Simplifications (stated): symbol timing is known (each advert is a separate burst the receiver can find by energy);
only the tone part of each advert is used; no fading, no interference, Doppler constant over the frame."""
import numpy as np, sys, os, json

FS, TSYM, DEV = 2e6, 216e-6, 250e3
NS = int(FS * TSYM)                       # 432 samples per symbol
SYNC, REPEAT_DEFAULT = 0x1ACFFC1D, 3
N_DBM = -174 + 2 + 10 * np.log10(FS)      # noise power in the 2 MHz complex band, dBm

def crc16(b):
    c = 0xFFFF
    for x in b:
        c ^= x << 8
        for _ in range(8): c = ((c << 1) ^ 0x1021) if c & 0x8000 else (c << 1)
        c &= 0xFFFF
    return c

def sky_packet(rng):
    # ver 2 | nonce 4 | sender 20 | recipient 20 | fee 8 | expiry 4 | sig 65 | len 1 | 16-byte message = 137 bytes
    msg = b"Pay the farm 40$"          # 16-byte message -> 137-byte sky packet (as measured on the phone)
    assert len(msg) == 16
    return bytes([2]) + rng.bytes(4 + 20 + 20 + 8 + 4 + 65) + bytes([len(msg)]) + msg

SYNC_REP = int(os.environ.get("SYNC_REP", 1))   # 1 = as in SkyLink.kt (sync sent once)

def symbols(sky, repeat):
    body = bytes([len(sky)]) + sky
    c = crc16(body); data = body + bytes([c >> 8, c & 0xFF])
    s = [b for i in range(31, -1, -1) for b in [(SYNC >> i) & 1] * SYNC_REP]
    for b in data:
        for i in range(7, -1, -1): s += [(b >> i) & 1] * repeat
    return np.array(s, dtype=np.int8), data

def run(pr_dbm, repeat, trials, rng):
    sky = sky_packet(rng); syms, data = symbols(sky, repeat)
    n = len(syms); t = np.arange(NS) / FS
    amp = np.sqrt(10 ** ((pr_dbm - N_DBM) / 10))   # signal amplitude relative to unit noise power
    grid = np.arange(-60e3, 60e3 + 1, 2e3)        # coarse Doppler search
    ok = 0; bit_err = 0; bits = 0
    for _ in range(trials):
        fd = rng.uniform(-57e3, 57e3)
        f = np.where(syms == 1, DEV, -DEV) + fd
        ph = rng.uniform(0, 2 * np.pi, n)
        x = amp * np.exp(1j * (2 * np.pi * f[:, None] * t[None, :] + ph[:, None]))
        x += (rng.standard_normal((n, NS)) + 1j * rng.standard_normal((n, NS))) / np.sqrt(2)
        # Doppler search on the 32 sync symbols
        L = 32 * SYNC_REP
        sync = syms[:L] * 2 - 1
        best, bf = -1e30, 0.0
        for g in grid:
            e1 = np.abs(x[:L] @ np.exp(-2j * np.pi * (DEV + g) * t)) ** 2
            e0 = np.abs(x[:L] @ np.exp(-2j * np.pi * (-DEV + g) * t)) ** 2
            m = np.sum((e1 - e0) * sync)
            if m > best: best, bf = m, g
        e1 = np.abs(x @ np.exp(-2j * np.pi * (DEV + bf) * t)) ** 2
        e0 = np.abs(x @ np.exp(-2j * np.pi * (-DEV + bf) * t)) ** 2
        soft = (e1 - e0)[L:].reshape(-1, repeat).sum(axis=1)   # combine repeats (soft majority)
        rx = (soft > 0).astype(np.int8)
        tx = syms[L:].reshape(-1, repeat)[:, 0]
        bit_err += int(np.sum(rx != tx)); bits += len(tx)
        rb = np.packbits(rx).tobytes()
        if rb[-2:] == bytes([crc16(rb[:-2]) >> 8, crc16(rb[:-2]) & 0xFF]) and rb == data: ok += 1
    return ok / trials, bit_err / bits, n

def threshold(tx, fspl, rep, trials, rng, lo=20, hi=60):
    """Smallest satellite antenna gain (1 dB steps) giving >= 90% packet success. Returns (gain, success, symbols)."""
    res = {}
    def ok(g):
        if g not in res: res[g] = run(tx - 3 + g - fspl, rep, trials, rng)
        return res[g][0] >= 0.9
    while not ok(hi): hi += 6
    while hi - lo > 1:
        mid = (lo + hi) // 2
        if ok(mid): hi = mid
        else: lo = mid
    return hi, res[hi][0], res[hi][2], res

if __name__ == "__main__":
    rng = np.random.default_rng(int(os.environ.get("SEED", 7)))
    trials = int(os.environ.get("TRIALS", 20))
    rows = []
    print(f"SIMULATION. 137-byte sky packet, body loss -3 dBi, noise -174 dBm/Hz + 2 dB NF, 110 ms/symbol, sync repeated x{SYNC_REP}, {trials} trials/point")
    cfg = os.environ.get("CONFIG")   # "tx,elev,rep" to run one point (parallel runs)
    E = {"zenith": ("zenith 500 km", 154.0), "30": ("30 deg", 159.2)}
    todo = [(int(c.split(",")[0]), E[c.split(",")[1]], int(c.split(",")[2])) for c in [cfg]] if cfg else \
           [(tx, e, r) for tx in (-2, 1) for e in E.values() for r in (1, 3, 9)]
    for tx, (elev, fspl), rep in todo:
            if True:
                g, p, n, res = threshold(tx, fspl, rep, trials, rng, lo=int(os.environ.get("LO", 24)), hi=int(os.environ.get("HI", 48)))
                below = res.get(g - 1)
                rows.append(dict(tx_dbm=tx, elev=elev, repeat=rep, sync_rep=SYNC_REP, gain_dbi_for_90pct=g, success_at_gain=p,
                                 success_1db_below=None if below is None else below[0], pr_dbm=round(tx - 3 + g - fspl, 1), symbols=n, minutes=round(n * 0.11 / 60, 1)))
                print(f"tx {tx:+d} dBm  {elev:13s} R={rep}  needs {g} dBi ({p*100:.0f}% ok; Pr {tx-3+g-fspl:.1f} dBm)  {n} symbols = {n*0.11/60:.1f} min", flush=True)
    json.dump(rows, open(os.path.join(os.path.dirname(os.path.abspath(__file__)), f"res_{(cfg or 'all').replace(',', '_')}_sync{SYNC_REP}.json"), "w"), indent=1)
