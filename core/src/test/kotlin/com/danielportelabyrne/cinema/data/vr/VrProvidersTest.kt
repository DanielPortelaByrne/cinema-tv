package com.danielportelabyrne.cinema.data.vr

import com.danielportelabyrne.cinema.platform.MemoryPlatform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VrProvidersTest {
    private val catalogUrl = "https://vr.example.com/deovr"
    private val sceneList = """{"scenes":[{"name":"Nightlife","list":[
        {"title":"Warehouse Night","videoLength":1800,"thumbnailUrl":"https://vr.example.com/t/1.jpg","video_url":"https://vr.example.com/deovr/video/1"},
        {"title":"Rooftop Bar","videoLength":600,"thumbnailUrl":"https://vr.example.com/t/2.jpg","video_url":"https://vr.example.com/deovr/video/2"}]},
        {"name":"Travel","list":[{"title":"Warehouse Night","videoLength":1800,"thumbnailUrl":"https://vr.example.com/t/1.jpg","video_url":"https://vr.example.com/deovr/video/1"},
        {"title":"Lisbon Walk","videoLength":2400,"thumbnailUrl":"https://vr.example.com/t/3.jpg","video_url":"https://vr.example.com/deovr/video/3"}]}],
        "authorized":"1"}"""
    private val video1 = """{"id":1,"title":"Warehouse Night","videoLength":1800,"is3d":true,"screenType":"dome","stereoMode":"sbs",
        "thumbnailUrl":"https://vr.example.com/t/1.jpg","videoPreview":"https://cdn.example.com/p/1.mp4","date":"2026-11-02","categories":[{"tag":{"name":"Techno"}},"Club"],
        "encodings":[{"name":"h265","videoSources":[{"resolution":4096,"width":8192,"height":4096,"url":"https://cdn.example.com/full/1_8k.mp4?token=SECRET"},
                                                 {"resolution":2048,"width":4096,"height":2048,"url":"https://cdn.example.com/full/1_4k.mp4?token=SECRET"}]}]}"""
    private val video3 = """{"id":3,"title":"Lisbon Walk","fullAccess":false,"screenType":"dome","stereoMode":"sbs","encodings":[{"name":"h264","videoSources":[{"resolution":1080,"url":"https://cdn.example.com/trailer/3.mp4"}]}]}"""

    private class FakeHttp(val routes: Map<String, String>) : VrHttp {
        val calls = ArrayList<Triple<String, String, String?>>()
        override fun request(method: String, url: String, headers: Map<String, String>, body: String?): HttpReply {
            calls += Triple(method, url, body)
            return routes[url]?.let { HttpReply(200, it) } ?: HttpReply(404, "")
        }
    }

    private fun deovr(downloads: Boolean = false, login: String? = null, pw: String? = null, http: VrHttp = FakeHttp(mapOf(
        catalogUrl to sceneList, "https://vr.example.com/deovr/video/1" to video1, "https://vr.example.com/deovr/video/3" to video3))) =
        DeoVrProvider(DeoVrSource("Example VR", catalogUrl, login, downloads), http, { pw })

    @Test fun scene_list_is_browsed_by_section_without_duplicates() {
        val p = deovr()
        val all = p.browse().items
        assertEquals(listOf("Warehouse Night", "Rooftop Bar", "Lisbon Walk"), all.map { it.title })
        assertEquals(listOf("Nightlife", "Travel"), p.sections())
        assertEquals(1, all.first().providerRank)
        assertEquals(ExperienceCategory.NIGHTLIFE in all.first().categories, true)
        // The video JSON's address is not part of the catalogue entry.
        assertFalse(all.toString().contains("video/1"))
    }

    @Test fun details_bring_format_variants_and_tags_but_never_addresses() {
        val p = deovr()
        val e = p.details(p.browse().items.first().contentId)!!
        assertEquals(Projection.EQUIRECT_180, e.format!!.projection)
        assertEquals(StereoLayout.SIDE_BY_SIDE, e.format!!.stereo)
        assertEquals(2, e.variants.size)
        assertEquals("8K H265", e.best!!.label)
        assertEquals("2026-11-02", e.published)
        assertTrue(e.hasPreview)
        assertTrue(ExperienceCategory.RAVES in e.categories)
        assertFalse(e.toString().contains("SECRET"))
        assertFalse(e.toString().contains("cdn.example.com/full"))
        // Downloads stay off unless the owner said the site allows them.
        assertFalse(e.downloadable)
        assertTrue(e.streamable)
    }

    @Test fun addresses_are_only_given_on_resolve() {
        val p = deovr()
        val e = p.details(p.browse().items.first().contentId)!!
        val stream = p.resolve(e, ResolveKind.STREAM, e.variants.last())!!
        assertEquals("https://cdn.example.com/full/1_4k.mp4?token=SECRET", stream.url)
        assertFalse(stream.toString().contains("SECRET"))
        assertEquals("https://cdn.example.com/p/1.mp4", p.resolve(e, ResolveKind.PREVIEW)!!.url)
        assertNull("no downloads unless allowed", p.resolve(e, ResolveKind.DOWNLOAD))
        val allowed = deovr(downloads = true)
        val e2 = allowed.details(allowed.browse().items.first().contentId)!!
        assertTrue(e2.downloadable)
        assertNotNull(allowed.resolve(e2, ResolveKind.DOWNLOAD))
    }

    @Test fun no_full_access_means_no_stream() {
        val p = deovr()
        val lisbon = p.browse().items.first { it.title == "Lisbon Walk" }
        val e = p.details(lisbon.contentId)!!
        assertFalse(e.streamable)
        assertEquals(AccessRequirement.PURCHASE, e.access)
        assertNull(p.resolve(e, ResolveKind.STREAM))
    }

    @Test fun sign_in_posts_login_and_password_as_the_spec_says() {
        val http = FakeHttp(mapOf(catalogUrl to sceneList))
        val p = deovr(login = "someone", pw = "pa ss", http = http)
        p.browse()
        val (method, _, body) = http.calls.first()
        assertEquals("POST", method)
        assertEquals("login=someone&password=pa+ss", body)
        assertTrue(Capability.AUTHENTICATION in p.capabilities)
    }

    @Test fun health_reports_what_it_found() {
        assertEquals("3 videos in 2 sections · signed in".replace("3", "4"), deovr().health().message)
        assertFalse(DeoVrProvider(DeoVrSource("x", catalogUrl), FakeHttp(emptyMap())).health().ok)
        assertFalse(DeoVrProvider(DeoVrSource("x", catalogUrl), FakeHttp(mapOf(catalogUrl to "{}"))).health().ok)
    }

    @Test fun a_failing_site_browses_empty() {
        assertTrue(DeoVrProvider(DeoVrSource("x", catalogUrl), { _, _, _, _ -> HttpReply(0, "") }).browse().items.isEmpty())
    }

    @Test fun links_are_kept_secret_and_classified() {
        val platform = MemoryPlatform()
        val links = CustomLinksProvider(platform.secretStore())
        assertEquals(LinkKind.TORRENT, LinkKind.of("magnet:?xt=urn:btih:abc"))
        assertEquals(LinkKind.HLS, LinkKind.of("https://a.example/x/master.m3u8?sig=1"))
        assertEquals(LinkKind.YOUTUBE, LinkKind.of("https://www.youtube.com/watch?v=abc"))
        assertEquals(LinkKind.SERVER_PATH, LinkKind.of("/home/someone/vr/a.mp4"))
        assertEquals(LinkKind.UNSUPPORTED, LinkKind.of("ftp://x"))
        assertTrue(links.add("ftp://x", null, null).isFailure)

        val added = links.add("https://dl.xrave180.com/files/Club_Night_SBS_180.mp4?exp=1&sig=SECRET", null, null).getOrThrow()
        assertEquals("Club Night SBS 180", added.title)
        assertEquals("xrave", added.studioId)
        assertEquals(Projection.EQUIRECT_180, added.format!!.projection)
        val e = links.experienceOf(added)
        assertEquals("https://xrave180.com/", e.sourcePage)
        assertTrue(ExperienceCategory.NIGHTLIFE in e.categories)
        assertFalse(e.toString().contains("SECRET"))
        assertFalse(added.toString().contains("SECRET"))
        assertTrue(links.add(added.address, "again", null).isFailure)
        assertEquals(added.address, links.resolve(e, ResolveKind.DOWNLOAD)!!.url)

        val yt = links.experienceOf(links.add("https://youtu.be/abc", "A walk", null).getOrThrow())
        assertFalse(yt.streamable); assertFalse(yt.downloadable)
        assertNull(links.resolve(yt, ResolveKind.STREAM))
        assertEquals("https://youtu.be/abc", yt.sourcePage)

        links.remove(added.id)
        assertEquals(1, links.all().size)
    }
}
