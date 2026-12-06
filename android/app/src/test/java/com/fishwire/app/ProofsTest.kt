package com.fishwire.app

import org.junit.Assert.assertEquals
import org.junit.Test
import org.web3j.utils.Numeric
import java.math.BigInteger

/** The phone's digests must equal Solidity's abi.encode digests (values from viem, see chain/SPEC.md). */
class ProofsTest {
    @Test fun digestsMatchSolidity() {
        Chain.escrow = "0x1111111111111111111111111111111111111111"
        val id = "0x" + "ab".repeat(32)
        val s = "0x2222222222222222222222222222222222222222"; val r = "0x3333333333333333333333333333333333333333"
        assertEquals("0x421485c130d8d42214e9879fa51b518fd7630b5d6b3c8e50f744224c42ba6bcf",
            Numeric.toHexString(Proofs.voucherHash(id, s, r, BigInteger("1000000000000000"), BigInteger("100000000000000"), 1765000000L, "hello mesh".toByteArray())))
        assertEquals("0xcb272d0d188526b917201e15ec96735b2a1c8a7bbbd679da2df8e8ff11fd31c2",
            Numeric.toHexString(Proofs.hopHash(id, s, "0x4444444444444444444444444444444444444444")))
        assertEquals("0x88c357da1d893f2ea213fd915f8a4d2f397b132020e7ce0be731960685c81059", Numeric.toHexString(Proofs.receiptHash(id)))
    }
}
