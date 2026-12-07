package com.danielportelabyrne.cinema.data.vr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class VrFormatTest {
    private val sbs180 = VideoFormat(Projection.EQUIRECT_180, StereoLayout.SIDE_BY_SIDE)

    @Test fun filename_flags_follow_deovr_conventions() {
        assertEquals(VideoFormat(Projection.EQUIRECT_180, StereoLayout.SIDE_BY_SIDE, source = FormatSource.FILENAME), FormatResolver.fromFileName("Club_Night_SBS_180.mp4"))
        assertEquals(StereoLayout.TOP_BOTTOM, FormatResolver.fromFileName("/media/vr/Alps 360 TB.mkv")!!.stereo)
        assertEquals(Projection.EQUIRECT_360, FormatResolver.fromFileName("Alps_360_TB.mkv")!!.projection)
        assertEquals(190, FormatResolver.fromFileName("trip_fisheye190_LR.mp4")!!.fovDegrees)
        assertEquals(200, FormatResolver.fromFileName("x_MKX200_3dh.mp4")!!.fovDegrees)
        assertEquals(Projection.EQUIRECT_180, FormatResolver.fromFileName("Market VR180.mp4")!!.projection)
        // A stereo flag alone is a flat 3D film.
        assertEquals(VideoFormat(Projection.FLAT, StereoLayout.SIDE_BY_SIDE, source = FormatSource.FILENAME), FormatResolver.fromFileName("Film.SBS.mkv"))
    }

    @Test fun nothing_is_guessed_from_an_ordinary_name() {
        assertNull(FormatResolver.fromFileName("holiday-2024.mp4"))
        assertNull(FormatResolver.fromFileName("Barcelona.mp4"))
        // "1800" is not 180, and "tablet" is not TB.
        assertNull(FormatResolver.fromFileName("clip1800_tablet.mp4"))
    }

    @Test fun deovr_screen_types_map_exactly() {
        assertEquals(sbs180.copy(source = FormatSource.PROVIDER), FormatResolver.fromDeoVr("dome", "sbs"))
        assertEquals(Projection.EQUIRECT_360, FormatResolver.fromDeoVr("sphere", "tb")!!.projection)
        assertEquals(StereoLayout.TOP_BOTTOM, FormatResolver.fromDeoVr("sphere", "tb")!!.stereo)
        assertEquals(200, FormatResolver.fromDeoVr("mkx200", "sbs")!!.fovDegrees)
        assertEquals(190, FormatResolver.fromDeoVr("rf52", "cuv")!!.fovDegrees)
        // is3d false forces mono, as the spec says.
        assertEquals(StereoLayout.MONO, FormatResolver.fromDeoVr("dome", "sbs", is3d = false)!!.stereo)
        assertNull(FormatResolver.fromDeoVr("cubemap", "sbs"))
        assertNull(FormatResolver.fromDeoVr("dome", "weird"))
    }

    @Test fun embedded_metadata_tells_180_from_360_by_its_bounds() {
        assertEquals(Projection.EQUIRECT_180, FormatResolver.fromEmbedded("equirectangular", 0.25, 0.25, "side by side")!!.projection)
        assertEquals(Projection.EQUIRECT_360, FormatResolver.fromEmbedded("equirectangular", 0.0, 0.0, null)!!.projection)
        assertEquals(StereoLayout.TOP_BOTTOM, FormatResolver.fromEmbedded("equirectangular", null, null, "top and bottom")!!.stereo)
        assertNull(FormatResolver.fromEmbedded("cubemap", null, null, null))
        assertNull(FormatResolver.fromEmbedded(null, null, null, null))
    }

    @Test fun evidence_is_taken_strongest_first_and_manual_wins() {
        val provider = VideoFormat(Projection.EQUIRECT_360, StereoLayout.MONO)
        assertEquals(FormatSource.PROVIDER, FormatResolver.resolve(provider = provider, fileName = "a_180_sbs.mp4")!!.source)
        assertEquals(FormatSource.FILENAME, FormatResolver.resolve(fileName = "a_180_sbs.mp4")!!.source)
        val manual = FormatResolver.resolve(provider = provider, manual = FormatOverride(null, StereoLayout.TOP_BOTTOM, null, true))!!
        assertEquals(Projection.EQUIRECT_360, manual.projection)
        assertEquals(StereoLayout.TOP_BOTTOM, manual.stereo)
        assertTrue(manual.swapEyes)
        assertEquals(FormatSource.MANUAL, manual.source)
        assertNull(FormatResolver.resolve(fileName = "plain.mp4"))
    }

    private fun near(a: ProjectionMath.Uv?, u: Double, v: Double) {
        requireNotNull(a)
        assertTrue("u ${a.u} != $u", abs(a.u - u) < 1e-6)
        assertTrue("v ${a.v} != $v", abs(a.v - v) < 1e-6)
    }

    @Test fun straight_ahead_is_the_centre_of_each_eye() {
        near(ProjectionMath.sample(0.0, 0.0, -1.0, sbs180, eye = 0), 0.25, 0.5)
        near(ProjectionMath.sample(0.0, 0.0, -1.0, sbs180, eye = 1), 0.75, 0.5)
        val tb360 = VideoFormat(Projection.EQUIRECT_360, StereoLayout.TOP_BOTTOM)
        near(ProjectionMath.sample(0.0, 0.0, -1.0, tb360, eye = 0), 0.5, 0.25)
        near(ProjectionMath.sample(0.0, 0.0, -1.0, tb360, eye = 1), 0.5, 0.75)
    }

    @Test fun each_eye_stays_in_its_own_half() {
        for (eye in 0..1) for (yaw in -89..89 step 7) for (pitch in -80..80 step 10) {
            val d = ProjectionMath.previewRay(0.0, 0.0, 1.0, 90.0, yaw.toDouble(), pitch.toDouble())
            val uv = ProjectionMath.sample(d[0], d[1], d[2], sbs180, eye)!!
            assertTrue(uv.u >= eye * 0.5 - 1e-9 && uv.u <= eye * 0.5 + 0.5 + 1e-9)
        }
    }

    @Test fun swapped_eyes_read_the_other_half() {
        near(ProjectionMath.sample(0.0, 0.0, -1.0, sbs180.copy(swapEyes = true), eye = 0), 0.75, 0.5)
    }

    @Test fun edges_and_behind() {
        // Right at 90 degrees is the right edge of a 180 eye; behind has no picture.
        near(ProjectionMath.sample(1.0, 0.0, 0.0, VideoFormat(Projection.EQUIRECT_180, StereoLayout.MONO), 0), 1.0, 0.5)
        assertNull(ProjectionMath.sample(0.0, 0.0, 1.0, VideoFormat(Projection.EQUIRECT_180, StereoLayout.MONO), 0))
        // Straight up is the top row; behind in 360 wraps to the edge.
        near(ProjectionMath.sample(0.0, 1.0, -1e-9, VideoFormat(Projection.EQUIRECT_360, StereoLayout.MONO), 0), 0.5, 0.0)
        near(ProjectionMath.sample(0.0, 0.0, 1.0, VideoFormat(Projection.EQUIRECT_360, StereoLayout.MONO), 0), 1.0, 0.5)
    }

    @Test fun fisheye_is_equidistant() {
        val f = VideoFormat(Projection.FISHEYE, StereoLayout.MONO, fovDegrees = 180)
        near(ProjectionMath.sample(0.0, 0.0, -1.0, f, 0), 0.5, 0.5)
        near(ProjectionMath.sample(1.0, 0.0, 0.0, f, 0), 1.0, 0.5)   // 90 degrees off axis is the rim
        val d = ProjectionMath.previewRay(0.0, 0.0, 1.0, 90.0, 0.0, 45.0)
        near(ProjectionMath.sample(d[0], d[1], d[2], f, 0), 0.5, 0.25)  // halfway up the rim
    }

    @Test fun preview_ray_turns_the_right_way() {
        val right = ProjectionMath.previewRay(0.0, 0.0, 1.0, 90.0, 90.0, 0.0)
        assertTrue(right[0] > 0.99)
        val up = ProjectionMath.previewRay(0.0, 0.0, 1.0, 90.0, 0.0, 90.0)
        assertTrue(up[1] > 0.99)
        val corner = ProjectionMath.previewRay(1.0, 1.0, 16.0 / 9, 90.0, 0.0, 0.0)
        assertTrue(corner[0] > 0 && corner[1] > 0 && corner[2] < 0)
    }

    @Test fun categories_come_from_whole_words_only() {
        assertEquals(setOf(ExperienceCategory.NIGHTLIFE), ExperienceCategory.fromTags(listOf("Nightclub")))
        assertTrue(ExperienceCategory.fromTags(listOf("Barcelona")).isEmpty())
        assertTrue(ExperienceCategory.RAVES in ExperienceCategory.fromTags(listOf("Techno festival")))
    }

    @Test fun resolution_labels() {
        assertEquals("8K", QualityVariant.resolutionLabel(8192, 4096))
        assertEquals("8K", QualityVariant.resolutionLabel(null, 3840))   // height of a 2:1 SBS frame
        assertEquals("5.7K", QualityVariant.resolutionLabel(5760, 2880))
        assertNull(QualityVariant.resolutionLabel(null, null))
    }
}
