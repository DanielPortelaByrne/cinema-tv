package com.danielportelabyrne.cinema.vr.render

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** A position and orientation in OpenXR's LOCAL space (metres; +Y up, -Z ahead). */
data class Pose(val qx: Float, val qy: Float, val qz: Float, val qw: Float, val px: Float, val py: Float, val pz: Float) {
    /** The direction this pose looks along (its -Z). */
    fun forward(): FloatArray = XrMath.rotate(this, floatArrayOf(0f, 0f, -1f))
    val position: FloatArray get() = floatArrayOf(px, py, pz)

    /** Heading about the vertical axis, radians; 0 looks down -Z, positive turns left (counter-clockwise from above). */
    fun yaw(): Float { val f = forward(); return atan2(-f[0], -f[2]) }

    companion object {
        val IDENTITY = Pose(0f, 0f, 0f, 1f, 0f, 0f, 0f)
        fun read(a: FloatArray, at: Int) = Pose(a[at], a[at + 1], a[at + 2], a[at + 3], a[at + 4], a[at + 5], a[at + 6])
    }
}

/** A flat panel floating in the room: centre, heading (it faces back toward the origin), and size in metres. */
data class Panel(val cx: Float, val cy: Float, val cz: Float, val yaw: Float, val width: Float, val height: Float) {
    val normal: FloatArray get() = floatArrayOf(sin(yaw), 0f, cos(yaw))
    val right: FloatArray get() = floatArrayOf(cos(yaw), 0f, -sin(yaw))

    /** Where a ray from [origin] along [dir] meets the panel, as (u, v) with (0, 0) top left; null if it misses. */
    fun hit(origin: FloatArray, dir: FloatArray): FloatArray? {
        val n = normal
        val denom = XrMath.dot(dir, n)
        if (denom > -1e-4f) return null                     // parallel, or pointing away from its face
        val toCentre = floatArrayOf(cx - origin[0], cy - origin[1], cz - origin[2])
        val t = XrMath.dot(toCentre, n) / denom
        if (t <= 0f) return null
        val p = floatArrayOf(origin[0] + dir[0] * t - cx, origin[1] + dir[1] * t - cy, origin[2] + dir[2] * t - cz)
        val u = XrMath.dot(p, right) / width + 0.5f
        val v = 0.5f - p[1] / height
        return if (u in 0f..1f && v in 0f..1f) floatArrayOf(u, v, t) else null
    }

    /** Model matrix for a quad spanning -1..1 in x and y. */
    fun model(): FloatArray = XrMath.multiply(XrMath.translation(cx, cy, cz), XrMath.multiply(XrMath.rotationY(yaw), XrMath.scale(width / 2, height / 2, 1f)))

    companion object {
        /** A panel [distance] metres ahead along heading [yaw], its centre at [height] (eye level in LOCAL space is near 0). */
        fun ahead(yaw: Float, distance: Float, height: Float, width: Float, aspect: Float) =
            Panel(-sin(yaw) * distance, height, -cos(yaw) * distance, yaw, width, width / aspect)
    }
}

/** Column-major 4x4 matrices as GLES wants them, written out so the maths is testable off the device. */
object XrMath {
    fun dot(a: FloatArray, b: FloatArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

    fun normalize(v: FloatArray): FloatArray { val l = sqrt(dot(v, v)); return if (l < 1e-9f) v else floatArrayOf(v[0] / l, v[1] / l, v[2] / l) }

    fun rotate(p: Pose, v: FloatArray): FloatArray {
        // v' = q v q*, expanded.
        val (x, y, z, w) = listOf(p.qx, p.qy, p.qz, p.qw)
        val tx = 2 * (y * v[2] - z * v[1]); val ty = 2 * (z * v[0] - x * v[2]); val tz = 2 * (x * v[1] - y * v[0])
        return floatArrayOf(v[0] + w * tx + (y * tz - z * ty), v[1] + w * ty + (z * tx - x * tz), v[2] + w * tz + (x * ty - y * tx))
    }

    fun identity() = FloatArray(16).also { it[0] = 1f; it[5] = 1f; it[10] = 1f; it[15] = 1f }

    fun translation(x: Float, y: Float, z: Float) = identity().also { it[12] = x; it[13] = y; it[14] = z }

    fun scale(x: Float, y: Float, z: Float) = identity().also { it[0] = x; it[5] = y; it[10] = z }

    fun rotationY(a: Float) = identity().also { val c = cos(a); val s = sin(a); it[0] = c; it[2] = -s; it[8] = s; it[10] = c }

    /** Rotation part of a pose. */
    fun rotation(p: Pose): FloatArray {
        val x = p.qx; val y = p.qy; val z = p.qz; val w = p.qw
        val m = identity()
        m[0] = 1 - 2 * (y * y + z * z); m[1] = 2 * (x * y + z * w); m[2] = 2 * (x * z - y * w)
        m[4] = 2 * (x * y - z * w); m[5] = 1 - 2 * (x * x + z * z); m[6] = 2 * (y * z + x * w)
        m[8] = 2 * (x * z + y * w); m[9] = 2 * (y * z - x * w); m[10] = 1 - 2 * (x * x + y * y)
        return m
    }

    fun model(p: Pose): FloatArray = rotation(p).also { it[12] = p.px; it[13] = p.py; it[14] = p.pz }

    /** The view matrix of an eye: the inverse of its pose (a rigid transform, so transpose the rotation). */
    fun view(p: Pose, withPosition: Boolean = true): FloatArray {
        val r = rotation(p)
        val v = identity()
        for (i in 0..2) for (j in 0..2) v[i * 4 + j] = r[j * 4 + i]
        if (withPosition) {
            v[12] = -(v[0] * p.px + v[4] * p.py + v[8] * p.pz)
            v[13] = -(v[1] * p.px + v[5] * p.py + v[9] * p.pz)
            v[14] = -(v[2] * p.px + v[6] * p.py + v[10] * p.pz)
        }
        return v
    }

    /** OpenXR's asymmetric field of view (angles in radians) as a GLES projection, clip z in -1..1. */
    fun projection(left: Float, right: Float, up: Float, down: Float, near: Float = 0.05f, far: Float = 100f): FloatArray {
        val l = kotlin.math.tan(left); val r = kotlin.math.tan(right); val u = kotlin.math.tan(up); val d = kotlin.math.tan(down)
        val w = r - l; val h = u - d
        val m = FloatArray(16)
        m[0] = 2 / w; m[8] = (r + l) / w
        m[5] = 2 / h; m[9] = (u + d) / h
        m[10] = -(far + near) / (far - near); m[14] = -2 * far * near / (far - near)
        m[11] = -1f
        return m
    }

    fun multiply(a: FloatArray, b: FloatArray): FloatArray {
        val r = FloatArray(16)
        for (c in 0..3) for (row in 0..3) {
            var s = 0f
            for (k in 0..3) s += a[k * 4 + row] * b[c * 4 + k]
            r[c * 4 + row] = s
        }
        return r
    }

    fun transform(m: FloatArray, x: Float, y: Float, z: Float): FloatArray {
        val w = m[3] * x + m[7] * y + m[11] * z + m[15]
        return floatArrayOf((m[0] * x + m[4] * y + m[8] * z + m[12]) / w, (m[1] * x + m[5] * y + m[9] * z + m[13]) / w, (m[2] * x + m[6] * y + m[10] * z + m[14]) / w)
    }
}
