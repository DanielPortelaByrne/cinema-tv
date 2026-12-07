package com.danielportelabyrne.cinema.data.vr

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VrActionsTest {
    private class FakeProvider(override val capabilities: Set<Capability>, private val media: ResolvedMedia?) : VrProvider {
        override val id = "fake"
        override val name = "Fake"
        var asked: ResolveKind? = null
        override fun resolve(experience: Experience, kind: ResolveKind, variant: QualityVariant?): ResolvedMedia? { asked = kind; return media }
    }

    private val sent = ArrayList<JSONObject>()
    private val client = VrAcquisitionClient("http://server:5058", "token-123456789012", VrHttp { _, _, _, body ->
        body?.let { sent += JSONObject(it) }
        HttpReply(200, JSONObject().put("item", JSONObject().put("id", "a1").put("experience_id", "fake:1").put("title", "Clip").put("status", "queued")).toString())
    })

    private val keepable = Experience("fake", "1", "Clip", acquisitionAllowed = true,
        variants = listOf(QualityVariant("8K", 8192, 4096, 60.0, "hevc", downloadable = true, streamable = true, sizeBytes = 9_000_000_000)))

    @Test fun refuses_what_the_provider_does_not_allow() {
        val p = FakeProvider(setOf(Capability.DOWNLOAD), null)
        assertNotNull(VrActions.cannotRequest(keepable, p, null))
        assertNotNull(VrActions.cannotRequest(keepable.copy(acquisitionAllowed = false), p, client))
        assertNotNull(VrActions.cannotRequest(keepable, FakeProvider(emptySet(), null), client))
        assertNotNull(VrActions.cannotRequest(keepable.copy(jellyfinItemId = "x"), p, client))
        assertNull(VrActions.cannotRequest(keepable, p, client))
        assertTrue(VrActions.cannotRequest(keepable.copy(acquisitionAllowed = false, access = AccessRequirement.PURCHASE), p, client)!!.contains("bought"))
    }

    @Test fun a_direct_file_goes_to_the_server_as_http_with_its_address_only_in_the_request() {
        val p = FakeProvider(setOf(Capability.DOWNLOAD), ResolvedMedia("https://cdn.example/private?token=abc", kind = "http"))
        val r = VrActions.requestCopy(keepable, p, client, QualityPreference.BEST_COMPATIBLE)
        assertTrue(r is VrAcquisitionClient.Outcome.Ok)
        assertEquals(ResolveKind.DOWNLOAD, p.asked)
        assertEquals("http", sent.single().getString("strategy"))
        assertEquals("https://cdn.example/private?token=abc", sent.single().getString("source"))
        assertEquals(9_000_000_000, sent.single().getLong("expected_size"))
    }

    @Test fun torrents_and_server_paths_and_links_map_to_their_strategies() {
        VrActions.requestCopy(keepable, FakeProvider(setOf(Capability.DOWNLOAD), ResolvedMedia("magnet:?xt=urn:btih:abc", kind = "torrent")), client, QualityPreference.SMALLEST)
        VrActions.requestCopy(keepable, FakeProvider(setOf(Capability.DOWNLOAD), ResolvedMedia("/srv/vr/a.mp4", kind = "path")), client, QualityPreference.SMALLEST)
        VrActions.requestCopy(keepable, FakeProvider(setOf(Capability.DOWNLOAD, Capability.LINK_IMPORT), ResolvedMedia("https://x/y.mp4")), client, QualityPreference.SMALLEST)
        assertEquals(listOf("torrent", "path", "link"), sent.map { it.getString("strategy") })
    }

    @Test fun nothing_is_sent_when_the_provider_will_not_resolve() {
        val r = VrActions.requestCopy(keepable, FakeProvider(setOf(Capability.DOWNLOAD), null), client, QualityPreference.BEST_COMPATIBLE)
        assertTrue(r is VrAcquisitionClient.Outcome.Failed)
        assertTrue(sent.isEmpty())
    }

    @Test fun streaming_needs_the_capability_and_a_streamable_version() {
        val (none, why) = VrActions.streamFromProvider(keepable, FakeProvider(emptySet(), null), QualityPreference.BEST_COMPATIBLE)
        assertNull(none); assertNotNull(why)
        val (media, _) = VrActions.streamFromProvider(keepable, FakeProvider(setOf(Capability.STREAM), ResolvedMedia("https://x/s.m3u8")), QualityPreference.BEST_COMPATIBLE)
        assertNotNull(media)
    }

    @Test fun progress_line_reads_plainly() {
        val a = Acquisition("a", "fake:1", "Clip", AcquisitionStatus.DOWNLOADING, AcquisitionStrategy.HTTP, 0.25, 2L shl 30, 8L shl 30,
            12L shl 20, 600, null, null, null, null, "cdn.example", 0, true)
        assertEquals("2.0 GB of 8.0 GB · 12 MB/s · 10 min left", VrActions.progressLine(a))
        assertFalse(VrActions.progressLine(a.copy(status = AcquisitionStatus.PAUSED)).contains("/s"))
    }

    @Test fun compat_report_matches_the_server_fields() {
        val o = JSONObject(CompatReport("fake:1", "8K", "c2.qti.hevc.decoder", true, 3, 9000).toJson())
        assertTrue(o.getBoolean("ok")); assertEquals("c2.qti.hevc.decoder", o.getString("decoder")); assertEquals(3, o.getInt("dropped_frames"))
    }
}
