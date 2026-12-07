package com.danielportelabyrne.cinema.vr

import com.danielportelabyrne.cinema.data.vr.Projection
import com.danielportelabyrne.cinema.data.vr.StereoLayout
import com.danielportelabyrne.cinema.data.vr.VideoFormat
import com.danielportelabyrne.cinema.vr.player.Scene
import com.danielportelabyrne.cinema.vr.render.Panel
import com.danielportelabyrne.cinema.vr.render.Pose
import com.danielportelabyrne.cinema.vr.render.XrMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class XrMathTest {
    private fun yawPose(yaw: Float) = Pose(0f, sin(yaw / 2), 0f, cos(yaw / 2), 0f, 0f, 0f)

    @Test fun identity_looks_down_minus_z() {
        val f = Pose.IDENTITY.forward()
        assertEquals(-1f, f[2], 1e-6f)
        assertEquals(0f, Pose.IDENTITY.yaw(), 1e-6f)
    }

    @Test fun yaw_reads_back_from_a_turned_head() {
        for (deg in listOf(-170, -90, -30, 0, 45, 90, 170)) {
            val a = (deg * PI / 180).toFloat()
            assertEquals(a, yawPose(a).yaw(), 1e-4f)
        }
        // Turning left (positive yaw) looks toward -X.
        assertTrue(yawPose((PI / 2).toFloat()).forward()[0] < -0.99f)
    }

    @Test fun a_ray_straight_at_the_panel_hits_its_centre() {
        val p = Panel.ahead(0f, 2f, 0f, 1.6f, 1.6f)
        val hit = p.hit(floatArrayOf(0f, 0f, 0f), floatArrayOf(0f, 0f, -1f))!!
        assertEquals(0.5f, hit[0], 1e-5f); assertEquals(0.5f, hit[1], 1e-5f); assertEquals(2f, hit[2], 1e-5f)
    }

    @Test fun panel_corners_map_to_pixel_corners() {
        val p = Panel.ahead(0f, 2f, 0f, 1.6f, 1.6f)   // 1.6 x 1.0 m
        val topLeft = p.hit(floatArrayOf(0f, 0f, 0f), XrMath.normalize(floatArrayOf(-0.79f, 0.49f, -2f)))!!
        assertTrue(topLeft[0] < 0.02f && topLeft[1] < 0.03f)
        val bottomRight = p.hit(floatArrayOf(0f, 0f, 0f), XrMath.normalize(floatArrayOf(0.79f, -0.49f, -2f)))!!
        assertTrue(bottomRight[0] > 0.98f && bottomRight[1] > 0.97f)
    }

    @Test fun rays_away_from_or_beside_the_panel_miss() {
        val p = Panel.ahead(0f, 2f, 0f, 1.6f, 1.6f)
        assertNull(p.hit(floatArrayOf(0f, 0f, 0f), floatArrayOf(0f, 0f, 1f)))
        assertNull(p.hit(floatArrayOf(0f, 0f, 0f), XrMath.normalize(floatArrayOf(1f, 0f, -1f))))
    }

    @Test fun a_turned_panel_is_hit_by_a_ray_along_its_heading() {
        val yaw = (PI / 3).toFloat()
        val p = Panel.ahead(yaw, 1.9f, 0.1f, 1.6f, 1.6f)
        val dir = yawPose(yaw).forward()
        val hit = p.hit(floatArrayOf(0f, 0.1f, 0f), dir)
        assertNotNull(hit)
        assertEquals(0.5f, hit!![0], 1e-4f)
        // Its right edge is to the viewer's right.
        val right = p.hit(floatArrayOf(0f, 0.1f, 0f), yawPose(yaw - 0.2f).forward())!!
        assertTrue(right[0] > 0.5f)
    }

    @Test fun the_panel_model_puts_its_corners_where_the_hit_test_expects() {
        val p = Panel.ahead(0.4f, 2f, 0.2f, 1.2f, 1.5f)
        val corner = XrMath.transform(p.model(), 1f, 1f, 0f)   // top right of the quad
        val origin = floatArrayOf(0f, 0f, 0f)
        val hit = p.hit(origin, XrMath.normalize(floatArrayOf(corner[0] * 0.999f + p.cx * 0.001f, corner[1] * 0.999f + p.cy * 0.001f, corner[2] * 0.999f + p.cz * 0.001f)))!!
        assertTrue("u ${hit[0]}", hit[0] > 0.99f)
        assertTrue("v ${hit[1]}", hit[1] < 0.01f)
    }

    @Test fun view_undoes_the_pose() {
        val pose = Pose(0.1f, 0.3f, -0.05f, 0.948f, 0.2f, 1.6f, -0.3f).let { q ->
            val n = kotlin.math.sqrt(q.qx * q.qx + q.qy * q.qy + q.qz * q.qz + q.qw * q.qw); q.copy(qx = q.qx / n, qy = q.qy / n, qz = q.qz / n, qw = q.qw / n)
        }
        val m = XrMath.multiply(XrMath.view(pose), XrMath.model(pose))
        for (i in 0..15) assertEquals(if (i % 5 == 0) 1f else 0f, m[i], 1e-4f)
    }

    @Test fun projection_puts_the_view_centre_in_the_middle_of_a_symmetric_eye() {
        val proj = XrMath.projection(-0.8f, 0.8f, 0.8f, -0.8f)
        val c = XrMath.transform(proj, 0f, 0f, -2f)
        assertEquals(0f, c[0], 1e-5f); assertEquals(0f, c[1], 1e-5f)
        val edge = XrMath.transform(proj, kotlin.math.tan(0.8f) * 2f, 0f, -2f)
        assertEquals(1f, edge[0], 1e-4f)
    }

    @Test fun flat_screen_shape_is_one_eye_of_a_stereo_frame() {
        val s = Scene()
        s.videoWidth = 3840; s.videoHeight = 1080
        s.format = VideoFormat(Projection.FLAT, StereoLayout.SIDE_BY_SIDE)
        assertEquals(1920f / 1080f, s.flatAspect(), 1e-4f)
        // Half-SBS: squeezed into a normal frame, shown at the frame's own shape.
        s.videoWidth = 1920; s.videoHeight = 1080
        assertEquals(1920f / 1080f, s.flatAspect(), 1e-4f)
        s.format = null
        assertEquals(1920f / 1080f, s.flatAspect(), 1e-4f)
        assertTrue(!s.immersive)
        s.format = VideoFormat(Projection.EQUIRECT_180, StereoLayout.SIDE_BY_SIDE)
        assertTrue(s.immersive)
    }
}
