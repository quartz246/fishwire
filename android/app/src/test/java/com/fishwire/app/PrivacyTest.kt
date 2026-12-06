package com.fishwire.app

import org.junit.Assert.*
import org.junit.Test

class PrivacyTest {
    @Test fun sealOpenRoundTrip() {
        Wallet.useKey("0x" + "11".repeat(32))
        val bobPrivate = Privacy.myPrivateAddress()
        Wallet.useKey("0x" + "22".repeat(32))          // alice seals
        val s = Privacy.seal(bobPrivate, "No signal here. Pay the farm for the seeds, 40 dollars.")
        assertNull("alice cannot open", Privacy.open(s.oneTimeAddress, s.payload))
        val s2 = Privacy.seal(bobPrivate, "x")
        assertNotEquals("fresh one-time address each send", s.oneTimeAddress, s2.oneTimeAddress)
        Wallet.useKey("0x" + "11".repeat(32))          // bob opens
        val o = Privacy.open(s.oneTimeAddress, s.payload)!!
        assertEquals("No signal here. Pay the farm for the seeds, 40 dollars.", o.body)
        assertEquals(s.oneTimeAddress, Privacy.addressOf(o.oneTimeKey))
        val h = Proofs.receiptHash("0x" + "ab".repeat(32))
        assertEquals(s.oneTimeAddress, Wallet.recover(h, Privacy.signWith(o.oneTimeKey, h)))
    }
}
