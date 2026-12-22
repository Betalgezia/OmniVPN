package com.betalgezia.omnivpn.vpn

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.json.JSONObject

class WarpAutotuneTest {

    private fun awg(
        i1: String? = WarpMasks.FRESH_QUIC_I1,
        endpoint: String? = "188.114.96.1:2408",
        maskId: String? = WarpMasks.QUIC_FRESH
    ) = AwgObfuscation(jc = 3, jmin = 64, jmax = 128, i1 = i1, endpoint = endpoint, maskId = maskId)

    // ---- Mask catalog -----------------------------------------------------

    @Test
    fun masksStartWithTheProvenQuicShapeAndStayUnique() {
        val masks = WarpMasks.build(Random(1))
        assertEquals(WarpMasks.QUIC, masks.first().id)
        assertEquals(WarpAccount.DEFAULT_OBFUSCATION.i1, masks.first().i1)
        assertEquals(masks.size, masks.map { it.id }.distinct().size)
        assertTrue(masks.any { it.id == WarpMasks.DNS })
        assertTrue(masks.any { it.id == WarpMasks.STUN })
        assertTrue(masks.any { it.id == WarpMasks.ICLOUD })
        assertTrue(masks.any { it.id == WarpMasks.SIP })
        assertTrue(masks.any { it.id == WarpMasks.NONE && it.i1 == null })
    }

    @Test
    fun everyMaskUsesOnlySingBoxSpecialPacketTokens() {
        // sing-box's AmneziaWG I1 parser accepts a sequence of <b 0x...> and
        // <r N> tokens. A stray byte outside a token makes sing-box reject the
        // whole probe config, which would look like "every endpoint is dead".
        val anyToken = Regex("<(b 0x[0-9a-f]+|r [0-9]+)>")
        for (mask in WarpMasks.build(Random(42))) {
            val i1 = mask.i1 ?: continue
            assertTrue(i1.isNotBlank(), "${mask.id} is blank")
            assertEquals(i1.count { it == '<' }, i1.count { it == '>' }, "${mask.id} has unbalanced tokens")
            assertTrue(anyToken.replace(i1, "").isEmpty(), "${mask.id} has text outside tokens")
        }
    }

    @Test
    fun dnsStunAndSipDecoysAreWellFormed() {
        val random = Random(7)
        val dns = WarpMasks.dnsDecoy(random)
        assertTrue(dns.startsWith("<r 2><b 0x01000001000000000001"))
        assertTrue(dns.contains("><r "))
        assertTrue(dns.endsWith(">"))

        val stun = WarpMasks.stunDecoy(random)
        assertTrue(stun.startsWith("<b 0x0001"))
        assertTrue(stun.contains("2112a442><r 12><b 0x8022"))

        val sip = WarpMasks.sipDecoy(random)
        assertTrue(sip.startsWith("<b 0x4f5054494f4e53")) // "OPTIONS" in hex
        assertTrue(sip.endsWith(">"))
    }

    @Test
    fun freshDecoysDifferBetweenRuns() {
        // A static public blob is itself a fingerprint - see the class doc.
        assertTrue(WarpMasks.dnsDecoy(Random(1)) != WarpMasks.dnsDecoy(Random(2)))
        assertTrue(WarpMasks.sipDecoy(Random(1)) != WarpMasks.sipDecoy(Random(2)))
    }

    // ---- Scan plan --------------------------------------------------------

    @Test
    fun planStartsWithTheSavedProfileOnItsSavedEndpoint() {
        val current = awg(
            endpoint = "162.159.192.7:500",
            maskId = WarpMasks.QUIC_FRESH
        )
        val stages = WarpAutotunePlanner.plan(current, WarpAccount.DEFAULT_ENDPOINT, Random(1))
        val first = stages.first()
        assertEquals("Текущая связка", first.label)
        assertEquals("162.159.192.7:500", first.candidates.single().endpoint)
        assertEquals(current.i1, first.candidates.single().i1)
        assertEquals(WarpMasks.QUIC_FRESH, first.candidates.single().maskId)
    }

    @Test
    fun planCoversCloudflarePoolsPortsAndEveryMask() {
        val stages = WarpAutotunePlanner.plan(WarpAccount.DEFAULT_OBFUSCATION, WarpAccount.DEFAULT_ENDPOINT, Random(7))
        val all = stages.flatMap { it.candidates }

        assertTrue(all.size <= WarpAutotunePlanner.MAX_CANDIDATES, "plan of ${all.size} exceeds the budget")
        assertTrue(all.all { WarpAccount.isLiteralIpEndpoint(it.endpoint!!) })

        val ports = all.mapNotNull { it.endpoint?.substringAfterLast(':')?.toIntOrNull() }.toSet()
        assertTrue(ports.containsAll(listOf(2408, 500, 4500, 1701, 987)), "base ports missing: $ports")

        val masks = stages.map { it.mask.id }.toSet()
        assertEquals(
            setOf(
                WarpMasks.QUIC, WarpMasks.QUIC_FRESH, WarpMasks.DNS,
                WarpMasks.STUN, WarpMasks.ICLOUD, WarpMasks.SIP, WarpMasks.NONE
            ),
            masks
        )

        // All published pools are represented by their .1 address.
        val known = WarpEndpointPool.knownHosts()
        assertTrue(all.any { it.endpoint?.substringBefore(':') == known.first() })
        assertTrue(all.any { it.endpoint?.substringBefore(':') == known.last() })
    }

    @Test
    fun planDeduplicatesEndpointMaskPairs() {
        val stages = WarpAutotunePlanner.plan(WarpAccount.DEFAULT_OBFUSCATION, WarpAccount.DEFAULT_ENDPOINT, Random(3))
        val keys = stages.flatMap { stage ->
            stage.candidates.map { "${it.endpoint}|${it.maskId}|${it.jc}/${it.jmin}/${it.jmax}" }
        }
        assertEquals(keys.size, keys.distinct().size)
    }

    @Test
    fun planFallsBackToTheDefaultEndpointWhenTheSavedOneIsAHostname() {
        val current = awg(endpoint = "engage.cloudflareclient.com:2408")
        val stages = WarpAutotunePlanner.plan(current, "engage.cloudflareclient.com:2408", Random(4))
        assertTrue(stages.flatMap { it.candidates }.all { WarpAccount.isLiteralIpEndpoint(it.endpoint!!) })
    }

    @Test
    fun finalistsKeepOnlyTheFastestFew() {
        val reachable = listOf(awg(endpoint = "1.1.1.1:2408") to 90, awg(endpoint = "2.2.2.2:2408") to 10, awg(endpoint = "3.3.3.3:2408") to 50)
        val finalists = WarpAutotunePlanner.finalists(reachable, 2)
        assertEquals(listOf(10, 50), finalists.map { it.second })
    }

    // ---- Exit ranking -----------------------------------------------------

    @Test
    fun russianExitsAreDetectedByCountryOrColo() {
        assertTrue(WarpExit(colo = "DME", country = "RU").isRussia)
        assertTrue(WarpExit(colo = "SVO", country = "RU").isRussia)
        assertTrue(WarpExit(colo = "led", country = null).isRussia)
        assertFalse(WarpExit(colo = "FRA", country = "DE").isRussia)
        assertFalse(WarpExit().isRussia)
    }

    @Test
    fun bestNeverPicksARussianExit() {
        val onlyRussian = listOf(
            WarpVerifiedCandidate(awg(), 10, WarpExit(colo = "DME", country = "RU")),
            WarpVerifiedCandidate(awg(endpoint = "8.8.8.8:2408"), 20, WarpExit(colo = "LED", country = "RU"))
        )
        assertNull(WarpAutotunePlanner.best(onlyRussian))
    }

    @Test
    fun bestPrefersAKnownNonRussianExitOverUnknownThenLatency() {
        val unknownFast = WarpVerifiedCandidate(awg(endpoint = "1.1.1.1:2408"), 10, null)
        val germanSlower = WarpVerifiedCandidate(awg(endpoint = "2.2.2.2:2408"), 60, WarpExit(colo = "FRA", country = "DE"))
        val germanFaster = WarpVerifiedCandidate(awg(endpoint = "3.3.3.3:2408"), 40, WarpExit(colo = "FRA", country = "DE"))
        val russian = WarpVerifiedCandidate(awg(endpoint = "4.4.4.4:2408"), 5, WarpExit(colo = "DME", country = "RU"))

        val best = WarpAutotunePlanner.best(listOf(unknownFast, germanSlower, germanFaster, russian))
        assertNotNull(best)
        assertEquals(40, best.latencyMs)
        assertEquals("3.3.3.3:2408", best.obfuscation.endpoint)
    }

    // ---- Persistence ------------------------------------------------------

    @Test
    fun obfuscationJsonRoundTripsMaskAndExitMetadata() {
        val obf = AwgObfuscation(
            jc = 3, jmin = 64, jmax = 128, i1 = WarpMasks.ICLOUD_DNS_I1,
            endpoint = "162.159.193.10:2408", tunedLatencyMs = 42,
            maskId = WarpMasks.ICLOUD, colo = "FRA", country = "DE",
            city = "Frankfurt", exitIp = "203.0.113.7"
        )
        val parsed = AwgObfuscation.fromJson(obf.toJson())
        assertEquals(obf, parsed)
        assertEquals("FRA · DE", parsed?.exit?.label)
    }

    @Test
    fun oldProfilesWithoutNewFieldsStillLoad() {
        val old = JSONObject()
            .put("jc", 3).put("jmin", 64).put("jmax", 128)
            .put("i1", WarpMasks.FRESH_QUIC_I1)
            .put("endpoint", "188.114.97.1:500")
            .toString()
        val parsed = AwgObfuscation.fromJson(old)
        assertNotNull(parsed)
        assertNull(parsed.maskId)
        assertNull(parsed.exit)
        assertEquals("188.114.97.1:500", parsed.endpoint)
    }
}
