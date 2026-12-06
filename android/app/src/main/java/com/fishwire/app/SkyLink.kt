package com.fishwire.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertisingSet
import android.bluetooth.le.AdvertisingSetCallback
import android.bluetooth.le.AdvertisingSetParameters
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.web3j.utils.Numeric
import java.io.ByteArrayOutputStream
import java.math.BigInteger

/**
 * Hop Sky: our own phone-to-satellite uplink over a stock Bluetooth radio. Experimental; not flown.
 *
 * An app cannot change the Bluetooth radio, but it chooses the advertisement bytes. Bluetooth whitens (scrambles) every
 * PDU with a known LFSR seeded by the channel. We pre-whiten the manufacturer data for channel 37 so that, on 2402 MHz,
 * the payload goes on air as all 1s or all 0s: a steady +250 kHz or -250 kHz tone. One advertisement = one slow FSK
 * symbol (~10 per second). A satellite software radio listening on 2402 MHz sums the tone energy per symbol and decodes.
 * Link budget (500 km, phone +10 dBm): about 3 bit/s with an 18 dBi receive antenna, 10 bit/s with 24 dBi.
 *
 * Frame on air (bits): SYNC (32) ‖ length (8) ‖ sky packet, each data bit repeated R times, then CRC-16.
 * Sky packet (129 bytes + message): ver 3 ‖ nonce 4 ‖ sender 20 ‖ recipient 20 ‖ amount 8 ‖ fee 8 (wei) ‖ expiry 4 ‖ voucher sig 65
 *   ‖ len 1 ‖ message. msgId = keccak256("hop-sky" ‖ sender ‖ nonce), so it never travels.
 */
object SkyLink {
    const val CHANNEL = 37
    const val SYNC = 0x1ACFFC1DL            // CCSDS attached sync marker
    const val REPEAT = 3                    // repetition per data bit (tunable to the receive antenna)
    /** PDU offset of our manufacturer-data bytes: header 2 + AdvA 6 + AD len 1 + AD type 1 + company id 2. */
    var dataOffset = 12
    const val DATA_LEN = 27
    const val COMPANY = 0xFFFF              // "no company" test id

    fun skyId(sender: String, nonce: Long): String = Numeric.toHexString(Wallet.keccak(
        "hop-sky".toByteArray() + Numeric.hexStringToByteArray(sender) + Numeric.toBytesPadded(BigInteger.valueOf(nonce), 4)))

    fun pack(p: Packet, nonce: Long): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(3); o.write(Numeric.toBytesPadded(BigInteger.valueOf(nonce), 4))
        o.write(Numeric.hexStringToByteArray(p.sender)); o.write(Numeric.hexStringToByteArray(p.recipient))
        o.write(Numeric.toBytesPadded(BigInteger(p.amount), 8)); o.write(Numeric.toBytesPadded(BigInteger(p.fee), 8)); o.write(Numeric.toBytesPadded(BigInteger.valueOf(p.expiry), 4))
        o.write(Numeric.hexStringToByteArray(p.senderSig))
        val m = p.payload(); require(m.size <= 255); o.write(m.size); o.write(m)
        return o.toByteArray()
    }

    fun crc16(b: ByteArray): Int {               // CRC-16/CCITT-FALSE
        var c = 0xFFFF
        for (x in b) { c = c xor ((x.toInt() and 0xFF) shl 8); repeat(8) { c = if (c and 0x8000 != 0) (c shl 1) xor 0x1021 else c shl 1 }; c = c and 0xFFFF }
        return c
    }

    /** The symbol stream (true = tone "1") for one sky packet. */
    fun symbols(sky: ByteArray): BooleanArray {
        val body = byteArrayOf(sky.size.toByte()) + sky
        val crc = crc16(body)
        val bytes = body + byteArrayOf((crc shr 8).toByte(), crc.toByte())
        val out = ArrayList<Boolean>()
        for (i in 31 downTo 0) out.add((SYNC shr i) and 1L == 1L)        // sync is sent once, not repeated
        for (b in bytes) for (i in 7 downTo 0) { val bit = (b.toInt() shr i) and 1 == 1; repeat(REPEAT) { out.add(bit) } }
        return out.toBooleanArray()
    }

    /** Bluetooth data whitening (Core spec Vol 6 Part B 3.2): x^7 + x^4 + 1, seeded from the channel index. */
    private fun swap7(c: Int): Int { var r = 0; for (i in 0 until 8) if (c and (1 shl i) != 0) r = r or (0x80 shr i); return r }
    fun whiteningStream(channel: Int, len: Int): ByteArray {
        var w = swap7(channel) or 2
        val out = ByteArray(len)
        for (k in 0 until len) {
            var m = 1; var b = 0
            while (m < 256) { if (w and 0x80 != 0) { w = w xor 0x11; b = b or m }; w = (w shl 1) and 0xFF; m = m shl 1 }
            out[k] = b.toByte()
        }
        return out
    }
    fun whiten(data: ByteArray, channel: Int, offset: Int): ByteArray {
        val s = whiteningStream(channel, offset + data.size)
        return ByteArray(data.size) { (data[it].toInt() xor s[offset + it].toInt()).toByte() }
    }

    /** Manufacturer-data bytes that go on air (channel 37) as all 1s (tone up) or all 0s (tone down). */
    fun toneBytes(one: Boolean): ByteArray {
        val target = ByteArray(DATA_LEN) { if (one) 0xFF.toByte() else 0 }
        return whiten(target, CHANNEL, dataOffset)       // whitening is its own inverse
    }

    // --- transmitter ---------------------------------------------------------------------------------------------
    private var set: AdvertisingSet? = null
    private var job: Job? = null
    var sending = false; private set

    @SuppressLint("MissingPermission")
    fun beam(ctx: Context, p: Packet, nonce: Long, onDone: (String) -> Unit) {
        val adv = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.bluetoothLeAdvertiser
            ?: return onDone("This phone cannot advertise")
        val syms = symbols(pack(p, nonce))
        val params = AdvertisingSetParameters.Builder().setLegacyMode(true).setConnectable(false).setScannable(false)
            .setInterval(AdvertisingSetParameters.INTERVAL_MIN).setTxPowerLevel(AdvertisingSetParameters.TX_POWER_HIGH).build()
        fun data(one: Boolean) = AdvertiseData.Builder().setIncludeDeviceName(false).setIncludeTxPowerLevel(false)
            .addManufacturerData(COMPANY, toneBytes(one)).build()
        sending = true
        adv.startAdvertisingSet(params, data(syms[0]), null, null, null, object : AdvertisingSetCallback() {
            override fun onAdvertisingSetStarted(s: AdvertisingSet?, txPower: Int, status: Int) {
                if (s == null || status != ADVERTISE_SUCCESS) { sending = false; onDone("Sky beam could not start (status $status)"); return }
                set = s
                Relay.say("Sky beam: ${syms.size} symbols at ${txPower} dBm on 2402 MHz (experimental, no receiver in orbit yet)", "hop")
                job = CoroutineScope(Dispatchers.IO).launch {
                    for (i in 1 until syms.size) { delay(110); s.setAdvertisingData(data(syms[i])) }
                    delay(200); adv.stopAdvertisingSet(this@SkyLink.cb ?: this@SkyLink.dummy); sending = false
                    onDone("Sky beam: ${syms.size} symbols sent")
                }
            }
        }.also { cb = it })
    }
    private var cb: AdvertisingSetCallback? = null
    private val dummy = object : AdvertisingSetCallback() {}
    fun stop() { job?.cancel(); sending = false }
}
