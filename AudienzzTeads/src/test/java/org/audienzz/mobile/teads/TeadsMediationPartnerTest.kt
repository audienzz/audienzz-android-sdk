package org.audienzz.mobile.teads

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TeadsMediationPartnerTest {

    @After fun cleanup() {
        AudienzzTeads.articleUrl = null
    }

    /**
     * The core SDK finds the partner by this class name (MediationPartners.KNOWN_PARTNERS) and reads
     * its Kotlin object INSTANCE. A rename here would silently switch Teads off.
     */
    @Test fun partnerIsWhereTheCoreSdkLooks() {
        val instance = Class.forName("org.audienzz.mobile.teads.TeadsMediationPartner")
            .getField("INSTANCE")
            .get(null)
        assertEquals(TeadsMediationPartner, instance)
    }

    /** The class Ad Manager's custom event names, and ResponseInfo reports for a Teads fill. */
    @Test fun adapterClassIsTheCustomEventClass() {
        assertEquals(
            setOf("tv.teads.adapter.admob.TeadsAdapter"),
            TeadsMediationPartner.adapterClassNames,
        )
        Class.forName("tv.teads.adapter.admob.TeadsAdapter")
    }

    /** Names the ad config switch (mediation.teads.enabled) and the key-value (au_teads). */
    @Test fun partnerName() {
        assertEquals("teads", TeadsMediationPartner.name)
    }

    @Test fun onlyAbsoluteHttpArticleUrlsAreSent() {
        AudienzzTeads.articleUrl = " https://example.com/article/1 "
        assertEquals("https://example.com/article/1", AudienzzTeads.validArticleUrl())
        AudienzzTeads.articleUrl = "example.com/article/1"
        assertNull(AudienzzTeads.validArticleUrl())
        AudienzzTeads.articleUrl = null
        assertNull(AudienzzTeads.validArticleUrl())
    }
}
