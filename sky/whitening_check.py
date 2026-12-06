"""Check Bluetooth LE data whitening two independent ways, and Hop Sky's tone bytes.
(a) spec-literal 7-bit LFSR, Core Spec Vol 6 Part B 3.2: x^7 + x^4 + 1, position 0 = 1, positions 1..6 = channel
    index MSB->LSB, data processed LSB first, whitening bit = position 6.
(b) port of SkyLink.whiteningStream (Grinberg-style shift register: swapbits(ch)|2, tap mask 0x11, out = bit 7)."""

def spec_stream(ch, nbytes):
    reg = [1] + [(ch >> (5 - i)) & 1 for i in range(6)]   # reg[0]=1, reg[1]=b5 (MSB) ... reg[6]=b0 (LSB)
    out = []
    for _ in range(nbytes):
        b = 0
        for bit in range(8):          # LSB first
            w = reg[6]
            b |= w << bit
            # shift: x^7 output feeds position 0 and is XORed into position 4
            new = [w] + reg[:6]
            new[4] ^= w
            reg = new
        out.append(b)
    return bytes(out)

def swap7(c):
    r = 0
    for i in range(8):
        if c & (1 << i): r |= 0x80 >> i
    return r

def skylink_stream(ch, nbytes):
    w = swap7(ch) | 2
    out = []
    for _ in range(nbytes):
        m, b = 1, 0
        while m < 256:
            if w & 0x80:
                w ^= 0x11; b |= m
            w = (w << 1) & 0xFF; m <<= 1
        out.append(b)
    return bytes(out)

def whiten(data, ch, off, stream=skylink_stream):
    s = stream(ch, off + len(data))
    return bytes(d ^ s[off + i] for i, d in enumerate(data))

if __name__ == "__main__":
    ok = all(spec_stream(c, 64) == skylink_stream(c, 64) for c in range(40))
    print("A) spec LFSR == SkyLink port, channels 0..39 x 64 bytes:", "PASS" if ok else "FAIL")
    for c in (37, 38, 39):
        print(f"   ch{c} first 8 bytes:", spec_stream(c, 8).hex(" "))
    # Tone bytes: what the app puts in manufacturer data (offset 12 in the PDU, 27 bytes)
    for one in (True, False):
        target = bytes([0xFF if one else 0x00]) * 27
        tone = whiten(target, 37, 12)                       # app: toneBytes(one)
        onair = whiten(tone, 37, 12, stream=spec_stream)    # radio applies spec whitening
        print(f"B) tone {'1' if one else '0'}: data={tone.hex()} -> on air {onair.hex()[:16]}... ",
              "PASS" if onair == target else "FAIL")

# Published channel-37 keystream (CSDN "蓝牙(BLE)白化运算", https://blog.csdn.net/bitslink/article/details/142868332)
PUB37 = bytes.fromhex("8dd257a13da766b07531114896 77f8e346e9abd09e5333d8ba980824cb3bfc71a3f4".replace(" ", ""))
PUB38 = bytes.fromhex("d6c5442059dee18f1ba5af427b4ecd60eb6222902ceff0c78dd257a13da766b07531")
if __name__ == "__main__":
    print("C) ch37 vs published keystream (34 B):", "PASS" if spec_stream(37, 34) == PUB37 else "FAIL")
    print("   ch38 vs published keystream (34 B):", "PASS" if spec_stream(38, 34) == PUB38 else "FAIL")
