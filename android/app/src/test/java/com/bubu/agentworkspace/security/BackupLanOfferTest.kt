package com.bubu.agentworkspace.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class BackupLanOfferTest {

    @Test
    fun parsesValidLanOfferAndRoundTrips() {
        val offer = BackupManager.LanOffer.parse("192.168.1.42:49152:a1b2c3d4e5f60708")
        assertNotNull(offer)
        assertEquals("192.168.1.42", offer!!.host)
        assertEquals(49152, offer.port)
        assertEquals("a1b2c3d4e5f60708", offer.token)
        assertEquals("192.168.1.42:49152:a1b2c3d4e5f60708", offer.code())
    }

    @Test
    fun rejectsMalformedOrOutOfRangeLanOffers() {
        assertNull(BackupManager.LanOffer.parse(""))
        assertNull(BackupManager.LanOffer.parse("192.168.1.42:0:a1b2c3d4e5f6"))
        assertNull(BackupManager.LanOffer.parse("192.168.1.42:70000:a1b2c3d4e5f6"))
        assertNull(BackupManager.LanOffer.parse("192.168.1.42:8080:short"))
        assertNull(BackupManager.LanOffer.parse(":8080:a1b2c3d4e5f6"))
        assertNull(BackupManager.LanOffer.parse("192.168.1.42:notaport:a1b2c3d4e5f6"))
    }
}
