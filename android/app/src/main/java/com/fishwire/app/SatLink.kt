package com.fishwire.app

import android.content.Context
import android.content.Intent
import org.web3j.utils.Numeric
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.util.Base64

/**
 * Satellite path for when there is no phone with data in reach.
 * (1) A phone on a satellite network (Android 15+ TRANSPORT_SATELLITE, e.g. carrier direct-to-cell) counts as a gateway:
 *     the app declares PROPERTY_SATELLITE_DATA_OPTIMIZED so it may use the constrained link; posting is one small tx.
 * (2) Satellite text messengers carry short texts. The packet is packed to binary (~180 bytes + message), base64url,
 *     split into 150-char parts "HOP1 i/n tag <data>", and handed to the messenger app with the share sheet.
 *     The Fishwire bridge rebuilds it and posts it as the gateway.
 */
object SatLink {
    const val PART = 150

    fun pack(p: Packet): ByteArray {
        val o = ByteArrayOutputStream()
        fun w(b: ByteArray) = o.write(b)
        w(byteArrayOf(1))
        w(Numeric.hexStringToByteArray(p.id))
        w(Numeric.hexStringToByteArray(p.sender)); w(Numeric.hexStringToByteArray(p.recipient))
        w(Numeric.toBytesPadded(BigInteger(p.amount), 12)); w(Numeric.toBytesPadded(BigInteger(p.fee), 12)); w(Numeric.toBytesPadded(BigInteger.valueOf(p.expiry), 8))
        w(Numeric.hexStringToByteArray(p.senderSig))
        w(byteArrayOf(p.hops.size.toByte()))
        for (h in p.hops) { w(Numeric.hexStringToByteArray(h.a)); w(Numeric.hexStringToByteArray(h.s)) }
        val pl = p.payload(); w(byteArrayOf((pl.size shr 8).toByte(), pl.size.toByte())); w(pl)
        o.write(if (p.isPrivate) 1 else 0)
        return o.toByteArray()
    }

    fun parts(p: Packet): List<String> {
        val s = Base64.getUrlEncoder().withoutPadding().encodeToString(pack(p))
        val chunks = s.chunked(PART)
        val tag = p.id.removePrefix("0x").take(6)
        return chunks.mapIndexed { i, c -> "HOP1 ${i + 1}/${chunks.size} $tag $c" }
    }

    fun share(ctx: Context, p: Packet) {
        val text = parts(p).joinToString("\n")
        android.util.Log.i("HopSat", text.replace("\n", " | "))
        ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) },
            "Send with a satellite messenger").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
