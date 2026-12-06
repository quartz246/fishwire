package com.fishwire.app

import android.content.Context
import org.web3j.abi.DefaultFunctionEncoder
import org.web3j.abi.datatypes.Address
import org.web3j.abi.datatypes.Type
import org.web3j.crypto.Credentials
import org.web3j.crypto.ECKeyPair
import org.web3j.crypto.Hash
import org.web3j.crypto.Keys
import org.web3j.crypto.Sign
import org.web3j.utils.Numeric
import java.io.File

/** The phone's own key, made on first run and kept in the app's private storage. Never leaves the phone. */
object Wallet {
    lateinit var creds: Credentials; private set
    val address: String get() = creds.address.lowercase()

    fun useKey(hex: String) { creds = Credentials.create(ECKeyPair.create(Numeric.toBigInt(hex))) }

    fun load(ctx: Context) {
        val f = File(ctx.filesDir, "key.hex")
        if (!f.exists()) f.writeText(Numeric.toHexStringNoPrefixZeroPadded(Keys.createEcKeyPair().privateKey, 64))
        creds = Credentials.create(ECKeyPair.create(Numeric.toBigInt(f.readText().trim())))
    }

    /** EIP-191 signature over a 32-byte hash, 65 bytes r|s|v. */
    fun sign(hash32: ByteArray): ByteArray {
        val s = Sign.signPrefixedMessage(hash32, creds.ecKeyPair)
        return s.r + s.s + s.v
    }

    fun recover(hash32: ByteArray, sig: ByteArray): String? = try {
        val sd = Sign.SignatureData(sig[64], sig.copyOfRange(0, 32), sig.copyOfRange(32, 64))
        "0x" + Keys.getAddress(Sign.signedPrefixedMessageToKey(hash32, sd)).lowercase()
    } catch (_: Exception) { null }

    fun keccak(b: ByteArray): ByteArray = Hash.sha3(b)
    fun abiEncode(vararg t: Type<*>): ByteArray = Numeric.hexStringToByteArray(DefaultFunctionEncoder().encodeParameters(t.toList()))
    fun addr(a: String) = Address(a)
    fun short(a: String) = if (a.length > 10) a.substring(0, 6) + "…" + a.takeLast(4) else a
}
