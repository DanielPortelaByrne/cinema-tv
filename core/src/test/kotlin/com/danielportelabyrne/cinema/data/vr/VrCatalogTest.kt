package com.danielportelabyrne.cinema.data.vr

import com.danielportelabyrne.cinema.data.settings.CinemaSettings
import com.danielportelabyrne.cinema.data.settings.Integration
import com.danielportelabyrne.cinema.data.update.UpdateCheck
import com.danielportelabyrne.cinema.data.update.VrUpdates
import com.danielportelabyrne.cinema.platform.MemoryPlatform
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VrCatalogTest {
    private fun exp(provider: String, id: String, title: String, tags: List<String> = emptyList(), rank: Int? = null, lib: String? = null,
                    variants: List<QualityVariant> = emptyList(), duration: Int? = 600, published: String? = null, format: VideoFormat? = null) =
        Experience(provider, id, title, tags = tags, providerRank = rank, jellyfinItemId = lib, variants = variants, durationSec = duration,
            published = published, format = format, artworkUrl = "https://img.example/$id.jpg")

    private class ListProvider(override val id: String, val items: List<Experience>, val fail: Boolean = false, val slowMs: Long = 0) : VrProvider {
        override val name = "Provider $id"
        override val capabilities = setOf(Capability.BROWSE, Capability.SEARCH)
        override fun browse(section: String?, cursor: String?): CatalogPage { if (slowMs > 0) Thread.sleep(slowMs); if (fail) error("down"); return CatalogPage(items) }
        override fun search(query: String, cursor: String?) = CatalogPage(items.filter { it.title.contains(query, true) })
    }

    @Test fun a_failing_or_slow_provider_only_loses_its_own_rows() {
        val good = ListProvider("a", listOf(exp("a", "1", "Techno Warehouse", listOf("techno"), rank = 1)))
        val catalog = VrCatalog({ listOf(good, ListProvider("b", emptyList(), fail = true), ListProvider("c", emptyList(), slowMs = 2_000)) }, { null }, timeoutMs = 500)
        val home = catalog.home()
        assertEquals("Techno Warehouse", home.featured!!.title)
        assertEquals(listOf("Provider b", "Provider c"), home.failures)
    }

    @Test fun library_copy_absorbs_its_source_once() {
        val source = exp("deovr-x", "9", "Lisbon Walk", listOf("city walk"), duration = 2400).copy(description = "Old town at dawn", creator = "Studio")
        val library = exp("jellyfin", "abc", "Lisbon walk", lib = "abc", duration = 2402)
        val merged = VrCatalog({ emptyList() }, { null }).dedupe(listOf(source, library))
        assertEquals(1, merged.size)
        assertEquals("abc", merged[0].jellyfinItemId)
        assertEquals("Old town at dawn", merged[0].description)
        assertTrue(ExperienceCategory.CITY_WALKS in merged[0].categories)
    }

    @Test fun shelves_are_only_built_from_real_data() {
        val items = listOf(
            exp("a", "1", "Warehouse", listOf("rave"), rank = 1),
            exp("a", "2", "Forest Morning", listOf("nature"), rank = 2, published = "2026-10-01"),
            exp("a", "3", "Untagged Thing", rank = 3)
        )
        val home = VrCatalog({ listOf(ListProvider("a", items)) }, { null }).home()
        val keys = home.shelves.map { it.key }
        assertFalse("no trending without provider data", "trending" in keys)
        assertFalse("no recommendations without history", "recommended" in keys)
        assertTrue("cat:NATURE" in keys)
        // The untagged item still has a home: its provider's own row.
        assertTrue(home.shelves.any { s -> s.items.any { it.title == "Untagged Thing" } })
    }

    @Test fun recommendations_follow_what_was_watched() {
        val platform = MemoryPlatform()
        val state = VrLocalState(platform, "scope")
        val watched = exp("a", "1", "Warehouse", listOf("rave"))
        state.recordWatch(watched, 120_000, 1_800_000)
        val items = listOf(watched, exp("a", "2", "Festival Main Stage", listOf("festival")), exp("a", "3", "Forest", listOf("nature")))
        val home = VrCatalog({ listOf(ListProvider("a", items)) }, { state }).home()
        assertEquals(listOf("Festival Main Stage"), home.shelves.first { it.key == "recommended" }.items.map { it.title })
        assertEquals(listOf("Warehouse"), home.shelves.first { it.key == "continue" }.items.map { it.title })
    }

    @Test fun filters_never_match_unknown_values() {
        val e8k = exp("a", "1", "8K", variants = listOf(QualityVariant("8K", 8192, 4096, 60.0, "hevc", streamable = true)), format = VideoFormat(Projection.EQUIRECT_180, StereoLayout.SIDE_BY_SIDE))
        val unknown = exp("a", "2", "Unknown", duration = null)
        val catalog = VrCatalog({ listOf(ListProvider("a", listOf(e8k, unknown))) }, { null })
        assertEquals(listOf("8K"), catalog.search("", VrFilters(projection = Projection.EQUIRECT_180)).items.map { it.title })
        assertEquals(listOf("8K"), catalog.search("", VrFilters(minDurationSec = 60)).items.map { it.title })
        assertEquals(listOf("8K"), catalog.search("", VrFilters(questCompatible = true)).items.map { it.title })
        assertEquals(listOf("8K"), catalog.search("", VrFilters(minFps = 50.0)).items.map { it.title })
        assertEquals(0, catalog.search("", VrFilters(free = true)).total)
        assertEquals(2, catalog.search("", VrFilters()).total)
        assertEquals(1, catalog.search("unk").total)
        assertEquals(1, catalog.search("", offset = 1, limit = 5).items.size)
    }

    @Test fun quest_compatibility_uses_codec_and_pixel_rate() {
        val hevc8k60 = QualityVariant("8K", 8192, 4096, 60.0, "hevc")
        val av1 = QualityVariant("8K AV1", 8192, 4096, 60.0, "av1")
        val h264_8k = QualityVariant("8K H264", 8192, 4096, 30.0, "h264")
        assertEquals(true, QuestCompatibility.likely(exp("a", "1", "x", variants = listOf(hevc8k60))))
        assertEquals(false, QuestCompatibility.likely(exp("a", "1", "x", variants = listOf(av1))))
        assertEquals(false, QuestCompatibility.likely(exp("a", "1", "x", variants = listOf(h264_8k))))
        assertNull(QuestCompatibility.likely(exp("a", "1", "x", variants = listOf(QualityVariant("?")))))
        // Measured decoders that only do 4K: the 4K copy is chosen.
        val small = listOf(DecoderCaps("hevc", true, 4096, 2160, 60.0))
        val e = exp("a", "1", "x", variants = listOf(hevc8k60.copy(streamable = true), QualityVariant("4K", 3840, 1920, 60.0, "hevc", streamable = true)))
        assertEquals("4K", QuestCompatibility.pick(e, QualityPreference.BEST_COMPATIBLE, small)!!.label)
        assertEquals("8K", QuestCompatibility.pick(e, QualityPreference.BEST_COMPATIBLE)!!.label)
        assertEquals("4K", QuestCompatibility.pick(e, QualityPreference.UP_TO_4K)!!.label)
    }

    @Test fun vr_experiences_are_off_for_everyone_until_switched_on() {
        val platform = MemoryPlatform()
        assertFalse(CinemaSettings(platform).isOn(Integration.VR_EXPERIENCES))
        val vr = VrSettings(platform)
        assertFalse(vr.enabled)
        vr.enabled = true
        assertTrue(CinemaSettings(platform).isOn(Integration.VR_EXPERIENCES))
    }

    @Test fun settings_keep_passwords_and_tokens_secret() {
        val platform = MemoryPlatform()
        val vr = VrSettings(platform)
        vr.acquisitionUrl = "192.168.1.20:5058/"
        vr.acquisitionToken = "tok"
        vr.addDeoVrSource(DeoVrSource("Site", "https://vr.example.com/deovr", "someone"), "pw")
        assertEquals("http://192.168.1.20:5058", vr.acquisitionUrl)
        val plain = platform.preferences("vr_settings").all.values.joinToString()
        assertFalse(plain.contains("tok")); assertFalse(plain.contains("pw\""))
        assertEquals("pw", vr.deoVrPassword(vr.deoVrSources.single()))
        assertEquals("Jellyfin is left out when not signed in", 2, vr.providers(null).size)
    }

    @Test fun local_state_favourites_resume_and_overrides() {
        val s = VrLocalState(MemoryPlatform(), "x")
        val e = exp("a", "1", "One")
        assertTrue(s.toggleFavourite(e)); assertTrue(s.isFavourite(e.id))
        assertFalse(s.toggleFavourite(e)); assertFalse(s.isFavourite(e.id))
        s.recordWatch(e, 10_000, 600_000); assertNull("too near the start", s.resumeMs(e.id))
        s.recordWatch(e, 300_000, 600_000); assertEquals(300_000L, s.resumeMs(e.id))
        s.recordWatch(e, 590_000, 600_000); assertNull("too near the end", s.resumeMs(e.id))
        s.setOverride(e.id, FormatOverride(Projection.EQUIRECT_360, StereoLayout.TOP_BOTTOM, null, true, 1.2f))
        assertEquals(StereoLayout.TOP_BOTTOM, s.override(e.id)!!.stereo)
        s.setOverride(e.id, null); assertNull(s.override(e.id))
    }

    @Test fun acquisition_client_parses_and_hides_sources() {
        val calls = ArrayList<Pair<String, String?>>()
        val http = VrHttp { method, url, headers, body ->
            calls += "$method $url ${headers["Authorization"]}" to body
            when {
                url.endsWith("/v1/acquisitions") && method == "POST" -> HttpReply(201, """{"item":{"id":"q1","experience_id":"links:1","title":"Club","status":"queued","strategy":"link","bytes_done":0,"source_host":"dl.example.com","can_pause":true}}""")
                url.endsWith("/v1/acquisitions") -> HttpReply(200, """{"items":[{"id":"q1","experience_id":"links:1","title":"Club","status":"downloading","strategy":"http","progress":0.5,"bytes_done":5,"bytes_total":10,"speed_bps":100,"eta_sec":4}]}""")
                url.endsWith("/health") -> HttpReply(200, """{"ok":true,"storage":{"free_bytes":100,"total_bytes":200,"library_bytes":10,"library_count":1},"torrent_client":"qbittorrent","jellyfin_library":true}""")
                else -> HttpReply(401, "{}")
            }
        }
        val c = VrAcquisitionClient("192.168.1.20:5058", "tok", http)
        val req = AcquisitionRequest(exp("links", "1", "Club"), AcquisitionStrategy.LINK, "https://dl.example.com/a.mp4?sig=SECRET", "8K")
        assertFalse(req.toString().contains("SECRET"))
        val queued = (c.request(req) as VrAcquisitionClient.Outcome.Ok).value
        assertEquals(AcquisitionStatus.QUEUED, queued.status)
        assertEquals("dl.example.com", queued.sourceHost)
        assertTrue(calls.first().first.contains("Bearer tok"))
        assertTrue("the token is never in the address", calls.none { it.first.substringBefore(' ', "").let { _ -> it.first.split(' ')[1].contains("tok") } })
        val list = (c.list() as VrAcquisitionClient.Outcome.Ok).value
        assertEquals(0.5, list.single().progress!!, 0.0)
        assertEquals(4L, list.single().etaSec)
        assertTrue(c.health().jellyfinLibrary)
        assertTrue(c.pause("q1") is VrAcquisitionClient.Outcome.Failed)
    }

    @Test fun jellyfin_playback_prefers_direct_play_and_refuses_silent_8k_transcodes() {
        val direct = """{"PlaySessionId":"s1","MediaSources":[{"Id":"m1","Container":"mp4","SupportsDirectPlay":true,"MediaStreams":[{"Type":"Video","Codec":"hevc","Width":8192,"Height":4096,"RealFrameRate":60}]}]}"""
        val play = JellyfinVrPlayback.choose("http://192.168.1.20:8096", "i1", direct, "MediaBrowser Token=\"t\"", false) as PlaybackChoice.Play
        assertEquals(PlayMethod.DIRECT_PLAY, play.stream.method)
        assertFalse(play.stream.url.contains("Token"))
        assertTrue(play.stream.url.contains("static=true"))

        val remux = """{"MediaSources":[{"Id":"m1","SupportsDirectPlay":false,"TranscodingUrl":"/videos/i1/master.m3u8?VideoCodec=copy&TranscodeReasons=ContainerNotSupported","MediaStreams":[{"Type":"Video","Codec":"hevc","Width":8192,"Height":4096}]}]}"""
        assertEquals(PlayMethod.DIRECT_STREAM, (JellyfinVrPlayback.choose("http://h", "i1", remux, "a", false) as PlaybackChoice.Play).stream.method)

        val encode = """{"MediaSources":[{"Id":"m1","SupportsDirectPlay":false,"TranscodingUrl":"/videos/i1/master.m3u8?VideoCodec=hevc&TranscodeReasons=VideoCodecNotSupported","MediaStreams":[{"Type":"Video","Codec":"av1","Width":8192,"Height":4096}]}]}"""
        assertTrue(JellyfinVrPlayback.choose("http://h", "i1", encode, "a", false) is PlaybackChoice.Refused)
        assertEquals(PlayMethod.TRANSCODE, (JellyfinVrPlayback.choose("http://h", "i1", encode, "a", true) as PlaybackChoice.Play).stream.method)
    }

    @Test fun device_profile_lists_only_real_hardware_codecs() {
        val decoders = listOf(DecoderCaps("hevc", true, 8192, 4096, 60.0, tenBit = true), DecoderCaps("h264", true, 4096, 4096, 60.0), DecoderCaps("av1", false, 8192, 4096, 30.0))
        val profile = QuestDeviceProfile.build(decoders, listOf("aac", "opus"))
        val text = profile.toString()
        assertFalse("software AV1 is not offered", profile.getJSONArray("DirectPlayProfiles").toString().contains("av1"))
        assertTrue(text.contains("\"Value\":\"8192\""))
        assertEquals(listOf("hevc", "h264"), QuestDeviceProfile.usableVideoCodecs(decoders))
    }

    @Test fun jellyfin_items_become_library_experiences() {
        val json = """{"Items":[{"Id":"j1","Name":"Club Night","Path":"/home/someone/Media/VR/Club Night_180_SBS.mp4","Tags":["nightlife"],"RunTimeTicks":18000000000,
            "ImageTags":{"Primary":"x"},"MediaSources":[{"Container":"mp4","Size":9000000000,"Bitrate":80000000,"MediaStreams":[{"Type":"Video","Codec":"hevc","Width":8192,"Height":4096,"RealFrameRate":60},{"Type":"Audio","Codec":"aac","Channels":2}]}]}]}"""
        val e = JellyfinVrProvider.parseItems(json, "http://192.168.1.20:8096").single()
        assertEquals("jellyfin:j1", e.id)
        assertEquals(Projection.EQUIRECT_180, e.format!!.projection)
        assertEquals(1800, e.durationSec)
        assertEquals("8K HEVC", e.variants.single().label)
        assertEquals(AcquisitionStatus.AVAILABLE, e.acquisition)
        assertTrue(ExperienceCategory.NIGHTLIFE in e.categories)
        assertEquals("AAC 2ch", e.audio)
    }

    @Test fun vr_updates_take_only_the_vr_asset_and_refuse_bad_files() {
        val release = JSONObject("""{"tag_name":"build-412","name":"Cinema build 412","body":"x","assets":[
            {"name":"cinema-tv.apk","browser_download_url":"https://github.com/o/r/releases/download/build-412/cinema-tv.apk","size":1},
            {"name":"cinema-vr.apk","browser_download_url":"https://github.com/o/r/releases/download/build-412/cinema-vr.apk","size":2,"digest":"sha256:${"a".repeat(64)}"}]}""").toString()
        val u = VrUpdates.parse(release, experimental = false)!!
        assertTrue(u.apkUrl.endsWith("cinema-vr.apk"))
        assertEquals("a".repeat(64), u.sha256)
        assertEquals("cinema-tv.apk", UpdateCheck.parse(release)!!.apkUrl.substringAfterLast('/'))
        val good = VrUpdates.refusal(u, 400, "a".repeat(64), VrUpdates.PACKAGE, 412, setOf("k"), setOf("k"))
        assertNull(good)
        assertTrue(VrUpdates.refusal(u, 400, "b".repeat(64), VrUpdates.PACKAGE, 412, setOf("k"), setOf("k"))!!.contains("damaged"))
        assertTrue(VrUpdates.refusal(u, 400, "a".repeat(64), "com.danielportelabyrne.cinema", 412, setOf("k"), setOf("k"))!!.contains("not Cinema VR"))
        assertTrue(VrUpdates.refusal(u, 412, "a".repeat(64), VrUpdates.PACKAGE, 412, setOf("k"), setOf("k"))!!.contains("not newer"))
        assertTrue(VrUpdates.refusal(u, 400, "a".repeat(64), VrUpdates.PACKAGE, 412, setOf("other"), setOf("k"))!!.contains("different key"))
        val list = "[" + release.replace("\"build-412\"", "\"build-413\"").replace("\"tag_name\"", "\"prerelease\":true,\"tag_name\"") + "," + release + "]"
        assertEquals(412, VrUpdates.parse(list.let { "[" + release + "]" }, experimental = true)!!.build)
        assertEquals(413, VrUpdates.parse(list, experimental = true)!!.build)
        assertEquals(412, UpdateCheck.parseNewest(list, VrUpdates.ASSET, includePrerelease = false)!!.build)
    }
}
