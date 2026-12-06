package com.fishwire.app

import org.bouncycastle.asn1.x9.X9ECParameters
import org.bouncycastle.crypto.ec.CustomNamedCurves
import org.bouncycastle.crypto.params.ECDomainParameters
import org.bouncycastle.math.ec.ECPoint
import org.web3j.crypto.ECKeyPair
import org.web3j.crypto.Keys
import org.web3j.crypto.Sign
import org.web3j.utils.Numeric
import java.math.BigInteger
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Private sends: one-time (stealth) recipient addresses + end-to-end encryption.
 * The recipient shares a private address "hop:<compressed pubkey P>". For each message the sender picks a random r:
 *   R = r·G, S = r·P, h = keccak(S), one-time address = addr(P + h·G), key = keccak(S ‖ "enc").
 * Payload on chain = 0x48 ‖ R(33) ‖ nonce(12) ‖ AES-GCM(body). Relays and chain watchers see a fresh address nobody has
 * seen before and ciphertext; only the recipient (p·R = S) can find, read and sign the receipt (one-time key p + h).
 */
object Privacy {
    private val params: X9ECParameters = CustomNamedCurves.getByName("secp256k1")
    private val curve = ECDomainParameters(params.curve, params.g, params.n, params.h)
    private val n: BigInteger = curve.n
    private val rnd = SecureRandom()
    const val MARK: Byte = 0x48   // 'H'

    fun myPrivateAddress(): String = "hop:" + Numeric.toHexStringNoPrefix(pubPoint(Wallet.creds.ecKeyPair.privateKey).getEncoded(true))
    fun isPrivateAddress(s: String) = s.trim().lowercase().let { it.startsWith("hop:") && it.length == 4 + 66 }

    private fun pubPoint(k: BigInteger): ECPoint = curve.g.multiply(k).normalize()
    private fun addrOf(p: ECPoint): String {
        val raw = p.normalize().getEncoded(false).copyOfRange(1, 65)
        return "0x" + Numeric.toHexStringNoPrefix(Wallet.keccak(raw).copyOfRange(12, 32))
    }
    private fun h(s: ECPoint) = BigInteger(1, Wallet.keccak(s.normalize().getEncoded(true))).mod(n)
    private fun encKey(s: ECPoint) = Wallet.keccak(s.normalize().getEncoded(true) + "enc".toByteArray())

    data class Sealed(val oneTimeAddress: String, val payload: ByteArray)

    fun seal(privateAddress: String, body: String): Sealed {
        val P = curve.curve.decodePoint(Numeric.hexStringToByteArray(privateAddress.trim().removePrefix("hop:")))
        val r = BigInteger(256, rnd).mod(n)
        val R = pubPoint(r); val S = P.multiply(r).normalize()
        val stealth = P.add(curve.g.multiply(h(S))).normalize()
        val nonce = ByteArray(12).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(encKey(S), "AES"), GCMParameterSpec(128, nonce))
        return Sealed(addrOf(stealth), byteArrayOf(MARK) + R.getEncoded(true) + nonce + c.doFinal(body.toByteArray()))
    }

    data class Opened(val body: String, val oneTimeKey: ECKeyPair)

    /** Try to open a Posted payload addressed to `recipient`. Null if it is not for me. */
    fun open(recipient: String, payload: ByteArray): Opened? = try {
        if (payload.size < 1 + 33 + 12 + 16 || payload[0] != MARK) null else {
            val p = Wallet.creds.ecKeyPair.privateKey
            val R = curve.curve.decodePoint(payload.copyOfRange(1, 34))
            val S = R.multiply(p).normalize()
            val k = p.add(h(S)).mod(n)
            if (addrOf(pubPoint(k)) != recipient.lowercase()) null else {
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, SecretKeySpec(encKey(S), "AES"), GCMParameterSpec(128, payload.copyOfRange(34, 46)))
                Opened(String(c.doFinal(payload.copyOfRange(46, payload.size))), ECKeyPair.create(k))
            }
        }
    } catch (_: Exception) { null }

    fun signWith(key: ECKeyPair, hash32: ByteArray): ByteArray { val s = Sign.signPrefixedMessage(hash32, key); return s.r + s.s + s.v }
    fun addressOf(key: ECKeyPair) = "0x" + Keys.getAddress(key).lowercase()
}
