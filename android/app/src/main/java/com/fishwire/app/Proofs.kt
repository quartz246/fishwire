package com.fishwire.app

import org.web3j.abi.datatypes.Utf8String
import org.web3j.abi.datatypes.generated.Bytes32
import org.web3j.abi.datatypes.generated.Uint256
import org.web3j.utils.Numeric
import java.math.BigInteger

/** The exact bytes each phone signs (must match chain/SPEC.md and RelayEscrow.sol). All signatures are EIP-191 over the hash. */
object Proofs {
    private fun b32(h: String) = Bytes32(Numeric.hexStringToByteArray(h))

    fun voucherHash(id: String, sender: String, recipient: String, amount: BigInteger, fee: BigInteger, expiry: Long, body: ByteArray): ByteArray =
        Wallet.keccak(Wallet.abiEncode(Wallet.addr(Chain.escrow), Uint256(Chain.CHAIN_ID), b32(id), Wallet.addr(sender), Wallet.addr(recipient),
            Uint256(amount), Uint256(fee), Uint256(BigInteger.valueOf(expiry)), Bytes32(Wallet.keccak(body))))

    fun hopHash(id: String, prev: String, hop: String): ByteArray =
        Wallet.keccak(Wallet.abiEncode(b32(id), Wallet.addr(prev), Wallet.addr(hop)))

    fun receiptHash(id: String): ByteArray = Wallet.keccak(Wallet.abiEncode(b32(id), Utf8String("delivered")))

    fun checkVoucher(p: Packet): Boolean =
        Wallet.recover(voucherHash(p.id, p.sender, p.recipient, BigInteger(p.amount), BigInteger(p.fee), p.expiry, p.payload()), Numeric.hexStringToByteArray(p.senderSig)) == p.sender

    fun checkHops(p: Packet): Boolean {
        var prev = p.sender
        for (h in p.hops) {
            if (Wallet.recover(hopHash(p.id, prev, h.a), Numeric.hexStringToByteArray(h.s)) != h.a) return false
            prev = h.a
        }
        return true
    }
}
