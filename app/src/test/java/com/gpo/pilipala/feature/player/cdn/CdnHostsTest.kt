package com.gpo.pilipala.feature.player.cdn

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

/** Host classification, rewriting and failover against URLs shaped like 2026-12 playurl answers. */
class CdnHostsTest {
    private val path = "/upgcxcode/18/05/44426660518/44426660518-1-30032.m4s"
    private val query = "?e=ig8euxZM2rNc&os=cosovbv&platform=pc&deadline=1797235798&og=hw&upsig=e0c6" +
        "&uparams=e,os,platform,deadline,trid,mid,nbs,og,oi,uipk,gen&bvc=vod&orderid=0,2"
    private val cosov = "https://upos-sz-mirrorcosov.bilivideo.com$path$query"
    private val akam = "https://upos-hz-mirrorakam.akamaized.net$path" + query.replace("os=cosovbv", "os=akam")
    private val pool = CdnHosts.POOL.map { it.host }

    @After
    fun reset() {
        CdnHealth.clear()
        CdnHealth.clock = System::currentTimeMillis
    }

    @Test
    fun classify() {
        assertEquals(CdnHosts.Kind.Upos, CdnHosts.classify(cosov))
        assertEquals(CdnHosts.Kind.Upos, CdnHosts.classify("https://cn-gddg-ct-01-02.bilivideo.com$path$query"))
        assertEquals(CdnHosts.Kind.Akamai, CdnHosts.classify(akam))
        assertEquals(CdnHosts.Kind.Mcdn, CdnHosts.classify("https://cn-hk-eq-01-13.mcdn.bilivideo.cn$path"))
        assertEquals(CdnHosts.Kind.Pcdn, CdnHosts.classify("https://xy1x2x3x4xy.mcdn.bilivideo.cn:4483$path"))
        assertEquals(CdnHosts.Kind.Pcdn, CdnHosts.classify("http://1.2.3.4:8080$path"))
        assertEquals(CdnHosts.Kind.Pcdn, CdnHosts.classify("https://[240e:1::1]$path"))
        assertEquals(CdnHosts.Kind.Pcdn, CdnHosts.classify("https://upos-sz-mirrorcos.bilivideo.com$path?os=mcdn&x=1"))
        // Where upos-sz-mirrorhw / estghw redirect since 2026-12.
        assertEquals(CdnHosts.Kind.Pcdn, CdnHosts.classify("https://zz12.yirujs.com$path$query"))
        assertEquals(CdnHosts.Kind.Pcdn, CdnHosts.classify("https://a.b.szbdyd.com:4483$path"))
        assertEquals(CdnHosts.Kind.Other, CdnHosts.classify("https://example.com/a.m4s"))
        assertEquals(CdnHosts.Kind.Other, CdnHosts.classify("not a url"))
        assertEquals(CdnHosts.Kind.Other, CdnHosts.classify(""))
    }

    @Test
    fun urlParts() {
        assertEquals("upos-sz-mirrorcosov.bilivideo.com", CdnHosts.hostOf(cosov))
        assertEquals("xy1x2x3x4xy.mcdn.bilivideo.cn", CdnHosts.hostOf("https://XY1x2x3x4xy.mcdn.bilivideo.cn:4483/a"))
        assertEquals(path, CdnHosts.pathOf(cosov))
        assertEquals(path, CdnHosts.pathOf(akam))
        assertEquals("/", CdnHosts.pathOf("https://h.com?x=1"))
        assertNull(CdnHosts.pathOf("ftp://h.com/a"))
        assertEquals("", CdnHosts.hostOf("garbage"))
    }

    @Test
    fun swapKeepsSignedPathAndQuery() {
        val moved = CdnHosts.swap(cosov, "upos-sz-mirrorali.bilivideo.com")
        assertEquals("https://upos-sz-mirrorali.bilivideo.com$path$query", moved)
        // PCDN on an odd port over http: port and scheme go, path and query stay.
        val pcdn = "http://xy1x2x3x4xy.mcdn.bilivideo.cn:4483$path$query"
        assertEquals("https://upos-sz-mirrorcosov.bilivideo.com$path$query", CdnHosts.swap(pcdn, CdnHosts.DEFAULT_TARGET))
        assertNull(CdnHosts.swap(akam, "upos-sz-mirrorali.bilivideo.com"))
        assertNull(CdnHosts.swap("https://cn-hk-eq-01-13.mcdn.bilivideo.cn$path", CdnHosts.DEFAULT_TARGET))
    }

    @Test
    fun poolHasNoRetiredHost() {
        assertTrue(CdnHosts.POOL.none { it.host in CdnHosts.RETIRED })
        assertFalse(CdnHosts.usable("upos-sz-mirrorhwov.bilivideo.com"))
        assertTrue(CdnHosts.usable(CdnHosts.DEFAULT_TARGET))
        assertTrue(CdnHosts.find(CdnHosts.DEFAULT_TARGET) != null)
    }

    @Test
    fun alternativeKeepsIssuedUrlWhenItIsUp() {
        // 固定线路 on a dead mirror: the issued URL itself.
        val down = setOf("upos-sz-mirroraliov.bilivideo.com")
        assertEquals(cosov, CdnHosts.alternative(cosov, listOf(cosov, akam), pool) { it in down })
    }

    @Test
    fun alternativeUsesBackupThenPool() {
        // Issued UPOS host down: the issued Akamai backup of the same file.
        var down = setOf("upos-sz-mirrorcosov.bilivideo.com")
        assertEquals(akam, CdnHosts.alternative(cosov, listOf(cosov, akam), pool) { it in down })
        // Both issued hosts down: the issued UPOS URL moved onto the first pool mirror that is up.
        down = setOf("upos-sz-mirrorcosov.bilivideo.com", "upos-hz-mirrorakam.akamaized.net", "upos-sz-mirroraliov.bilivideo.com")
        assertEquals(
            "https://upos-sz-mirrorali.bilivideo.com$path$query",
            CdnHosts.alternative(cosov, listOf(cosov, akam), pool) { it in down },
        )
        // Starting from the Akamai URL: prefer the issued UPOS sibling's signature for the move.
        assertEquals(
            "https://upos-sz-mirrorali.bilivideo.com$path$query",
            CdnHosts.alternative(akam, listOf(akam, cosov), pool) { it in down },
        )
    }

    @Test
    fun alternativeMovesAkamaiOnlyUrlOntoUpos() {
        val down = setOf("upos-hz-mirrorakam.akamaized.net")
        val moved = CdnHosts.alternative(akam, listOf(akam), pool) { it in down }
        assertEquals("https://upos-sz-mirrorcosov.bilivideo.com$path" + query.replace("os=cosovbv", "os=akam"), moved)
    }

    @Test
    fun alternativeNeverPicksPcdnOrRetired() {
        val pcdn = "https://zz12.yirujs.com$path$query"
        val down = setOf("upos-sz-mirrorcosov.bilivideo.com")
        val pick = CdnHosts.alternative(pcdn, listOf(pcdn), listOf("upos-sz-mirrorhwov.bilivideo.com") + pool) { it in down }
        assertEquals("https://upos-sz-mirroraliov.bilivideo.com$path$query", pick)
    }

    @Test
    fun alternativeIsNullWhenEverythingIsDown() {
        assertNull(CdnHosts.alternative(cosov, listOf(cosov, akam), pool) { true })
        assertNull(CdnHosts.alternative("https://cn-hk-eq-01-13.mcdn.bilivideo.cn/x.m4s", emptyList(), pool) { false })
    }

    @Test
    fun healthExpiresAndClears() {
        var now = 1_000_000L
        CdnHealth.clock = { now }
        val h = "upos-sz-mirroraliov.bilivideo.com"
        assertFalse(CdnHealth.isDown(h))
        CdnHealth.markDown(h)
        assertTrue(CdnHealth.isDown(h))
        now += CdnHealth.TtlMs - 1
        assertTrue(CdnHealth.isDown(h))
        now += 1
        assertFalse(CdnHealth.isDown(h))
        CdnHealth.markDown(h)
        CdnHealth.markUp(h)
        assertFalse(CdnHealth.isDown(h))
    }

    @Test
    fun hostFailureKinds() {
        // (Media3's InvalidResponseCodeException needs android.net.Uri for its DataSpec; same rule.)
        assertTrue(CdnHealth.isHostFailure(HttpStatusException(403)))
        assertTrue(CdnHealth.isHostFailure(IOException(HttpStatusException(404))))
        assertTrue(CdnHealth.isHostFailure(HttpStatusException(502)))
        assertFalse(CdnHealth.isHostFailure(HttpStatusException(416)))
        assertTrue(CdnHealth.isHostFailure(IOException(UnknownHostException("upos-sz-mirrorhwov.bilivideo.com"))))
        assertTrue(CdnHealth.isHostFailure(SSLHandshakeException("x")))
        assertFalse(CdnHealth.isHostFailure(IOException("unexpected end of stream")))
        assertFalse(CdnHealth.isHostFailure(CdnSwitchException()))
    }
}
