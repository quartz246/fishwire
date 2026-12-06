"""Fishwire Bluetooth link for a relay node: a BLE GATT peripheral speaking the app's mesh framing
(service 4B0F0001-..., phone writes RX, relay notifies TX; frames = 4-byte big-endian length + payload).
Each phone that connects is piped to the local relay node's mesh port (127.0.0.1:47474) as one mesh peer,
so a phone with Wi-Fi and mobile data OFF can still hand its packet to a relay with data."""
import asyncio, struct, logging, sys
from bless import BlessServer, GATTCharacteristicProperties as P, GATTAttributePermissions as A

SERVICE = "4b0f0001-2e6a-4c11-8f00-484f50524c59"
RX = "4b0f0002-2e6a-4c11-8f00-484f50524c59"
TX = "4b0f0003-2e6a-4c11-8f00-484f50524c59"
RELAY = ("127.0.0.1", 47474)
CHUNK = 180   # notification piece size; the app asks for no MTU, Android negotiates up to 517 with BlueZ

logging.basicConfig(level=logging.INFO, format="%(asctime)s ble %(message)s", datefmt="%H:%M:%S", stream=sys.stdout)
log = logging.getLogger()

class Bridge:
    def __init__(self):
        self.server = None; self.inbuf = b""; self.writer = None; self.loop = None

    async def to_relay(self, frame: bytes):
        if self.writer is None or self.writer.is_closing():
            r, w = await asyncio.open_connection(*RELAY); self.writer = w
            asyncio.ensure_future(self.from_relay(r))
            log.info("phone linked over Bluetooth -> relay mesh port")
        self.writer.write(struct.pack(">I", len(frame)) + frame); await self.writer.drain()

    async def from_relay(self, r):
        try:
            while True:
                n = struct.unpack(">I", await r.readexactly(4))[0]
                body = await r.readexactly(n)
                data = struct.pack(">I", n) + body
                for i in range(0, len(data), CHUNK):
                    c = self.server.get_characteristic(TX); c.value = bytearray(data[i:i + CHUNK])
                    self.server.update_value(SERVICE, TX); await asyncio.sleep(0.015)
        except Exception as e:
            log.info(f"relay side closed: {e}"); self.writer = None

    def on_write(self, ch, value, **kw):
        if str(ch.uuid).lower() != RX: return
        self.inbuf += bytes(value)
        while len(self.inbuf) >= 4:
            n = struct.unpack(">I", self.inbuf[:4])[0]
            if n <= 0 or n > 200000: self.inbuf = b""; return
            if len(self.inbuf) < 4 + n: return
            frame, self.inbuf = self.inbuf[4:4 + n], self.inbuf[4 + n:]
            if frame[:1] == b"\x01": log.info(f"phone named {frame[1:11].decode(errors='ignore')}")
            elif b'"t":"msg"' in frame: log.info(f"packet from phone over Bluetooth, {len(frame)} bytes")
            asyncio.run_coroutine_threadsafe(self.to_relay(frame), self.loop)

    def on_read(self, ch, **kw): return ch.value

    async def run(self):
        self.loop = asyncio.get_running_loop()
        s = BlessServer(name="FW", loop=self.loop); self.server = s
        s.read_request_func = self.on_read; s.write_request_func = self.on_write
        await s.add_new_service(SERVICE)
        await s.add_new_characteristic(SERVICE, RX, P.write | P.write_without_response, None, A.writeable)
        await s.add_new_characteristic(SERVICE, TX, P.notify | P.read, None, A.readable)
        await s.start()
        log.info("advertising Fishwire mesh service over Bluetooth")
        while True: await asyncio.sleep(3600)

asyncio.run(Bridge().run())
