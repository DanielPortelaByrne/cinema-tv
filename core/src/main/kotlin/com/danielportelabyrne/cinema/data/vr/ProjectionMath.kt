package com.danielportelabyrne.cinema.data.vr

import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Where a direction the viewer looks in lands in the video frame. This is the reference for the GLSL in [VrShaders]
 * (the headset and the TV preview run the same maths per pixel); it lives here so it can be tested without a GPU.
 *
 * Axes are OpenXR's: -Z ahead, +Y up, +X right. Frame coordinates are (0,0) at the top left, (1,1) at the bottom right.
 * Each eye only ever samples its own half of a stereo frame, never the whole frame.
 */
object ProjectionMath {
    /** A point in the frame, or null where the projection has no picture (behind a 180 video). */
    data class Uv(val u: Double, val v: Double)

    /** [eye] is 0 for the left eye, 1 for the right. */
    fun sample(dx: Double, dy: Double, dz: Double, format: VideoFormat, eye: Int): Uv? {
        val len = sqrt(dx * dx + dy * dy + dz * dz)
        if (len == 0.0) return null
        val x = dx / len; val y = dy / len; val z = dz / len
        val mono: Uv = when (format.projection) {
            Projection.EQUIRECT_360 -> {
                val lon = atan2(x, -z); val lat = asin(y.coerceIn(-1.0, 1.0))
                Uv(0.5 + lon / (2 * PI), 0.5 - lat / PI)
            }
            Projection.EQUIRECT_180 -> {
                val lon = atan2(x, -z); val lat = asin(y.coerceIn(-1.0, 1.0))
                if (lon < -PI / 2 || lon > PI / 2) return null
                Uv(0.5 + lon / PI, 0.5 - lat / PI)
            }
            Projection.FISHEYE -> {
                // Equidistant fisheye: distance from the centre grows evenly with the angle off the lens axis.
                val half = Math.toRadians((format.fovDegrees ?: 180).toDouble()) / 2
                val theta = acos((-z).coerceIn(-1.0, 1.0))
                if (theta > half) return null
                val r = theta / half * 0.5
                val phi = atan2(y, x)
                Uv(0.5 + r * cos(phi), 0.5 - r * sin(phi))
            }
            Projection.FLAT -> return null   // flat video is drawn on a screen, see [flat]
        }
        return eyeRegion(mono, format, eye)
    }

    /** A flat screen's own coordinates (0..1 across and down it) mapped into [eye]'s part of the frame. */
    fun flat(u: Double, v: Double, format: VideoFormat, eye: Int): Uv = eyeRegion(Uv(u, v), format, eye)

    /** Squeezes a whole-picture coordinate into one eye's half: left half / top half for the left eye. */
    fun eyeRegion(uv: Uv, format: VideoFormat, eye: Int): Uv {
        val e = if (format.swapEyes) 1 - eye else eye
        return when (format.stereo) {
            StereoLayout.MONO -> uv
            StereoLayout.SIDE_BY_SIDE -> Uv(uv.u * 0.5 + e * 0.5, uv.v)
            StereoLayout.TOP_BOTTOM -> Uv(uv.u, uv.v * 0.5 + e * 0.5)
        }
    }

    /**
     * The direction through a pixel of a flat preview: a virtual camera looking [yawDeg] right and [pitchDeg] up, with
     * a vertical field of view of [fovDeg]. [sx], [sy] run from -1 to 1 (left to right, bottom to top).
     */
    fun previewRay(sx: Double, sy: Double, aspect: Double, fovDeg: Double, yawDeg: Double, pitchDeg: Double): DoubleArray {
        val t = tan(Math.toRadians(fovDeg) / 2)
        var x = sx * t * aspect; var y = sy * t; var z = -1.0
        val p = Math.toRadians(pitchDeg)
        val y1 = y * cos(p) + (-z) * sin(p)   // tilt up about X: ahead rises towards +Y
        val z1 = -((-z) * cos(p) - y * sin(p))
        y = y1; z = z1
        val w = Math.toRadians(yawDeg)
        val x2 = x * cos(w) + (-z) * sin(w)   // turn right about Y: ahead moves towards +X
        val z2 = -((-z) * cos(w) - x * sin(w))
        return doubleArrayOf(x2, y, z2)
    }

    /** How far the preview may look around before running off the picture: within the video's own field. */
    fun yawLimit(format: VideoFormat): Double = when (format.projection) {
        Projection.EQUIRECT_360 -> 180.0
        Projection.EQUIRECT_180 -> 55.0
        Projection.FISHEYE -> ((format.fovDegrees ?: 180) / 2.0 - 35.0).coerceAtLeast(0.0)
        Projection.FLAT -> 0.0
    }

    /** Small integers the shaders take for a format: projection 0 flat, 1 180, 2 360, 3 fisheye; stereo 0 mono, 1 SBS, 2 TB. */
    fun projectionCode(p: Projection) = when (p) { Projection.FLAT -> 0; Projection.EQUIRECT_180 -> 1; Projection.EQUIRECT_360 -> 2; Projection.FISHEYE -> 3 }
    fun stereoCode(s: StereoLayout) = when (s) { StereoLayout.MONO -> 0; StereoLayout.SIDE_BY_SIDE -> 1; StereoLayout.TOP_BOTTOM -> 2 }
}

/**
 * The GLSL both apps compile. Video arrives as an external (decoder-owned) texture, so no frame is ever copied on the CPU.
 * [IMMERSIVE_FRAGMENT] is drawn on a sphere around the head (the headset) or a full-screen quad (the TV's flat preview):
 * either way vDir is the direction being looked in, and the projection maths in [ProjectionMath] turns it into the eye's
 * own part of the frame.
 */
object VrShaders {
    const val SPHERE_VERTEX = """#version 300 es
layout(location = 0) in vec3 aPos;
uniform mat4 uViewProj;
out vec3 vDir;
void main() {
    vDir = aPos;
    gl_Position = uViewProj * vec4(aPos, 1.0);
}
"""

    /** A full-screen quad for the TV preview: each pixel's ray through a virtual camera, rotated by uRotation. */
    const val PREVIEW_VERTEX = """#version 300 es
layout(location = 0) in vec2 aPos;
uniform mat3 uRotation;
uniform vec2 uHalfExtent;
out vec3 vDir;
void main() {
    vDir = uRotation * vec3(aPos.x * uHalfExtent.x, aPos.y * uHalfExtent.y, -1.0);
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

    const val IMMERSIVE_FRAGMENT = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uTex;
uniform mat4 uTexMatrix;
uniform int uProjection;
uniform int uStereo;
uniform int uEye;
uniform float uHalfFov;
// 1 when drawing into an sRGB framebuffer (the headset): decoded video is already sRGB-encoded, so undo it once here.
uniform int uLinearize;
in vec3 vDir;
out vec4 outColor;
const float PI = 3.14159265358979;
void main() {
    vec3 d = normalize(vDir);
    vec2 uv;
    if (uProjection == 3) {
        float theta = acos(clamp(-d.z, -1.0, 1.0));
        if (theta > uHalfFov) { outColor = vec4(0.0, 0.0, 0.0, 1.0); return; }
        float r = theta / uHalfFov * 0.5;
        float phi = atan(d.y, d.x);
        uv = vec2(0.5 + r * cos(phi), 0.5 - r * sin(phi));
    } else {
        float lon = atan(d.x, -d.z);
        float lat = asin(clamp(d.y, -1.0, 1.0));
        if (uProjection == 1) {
            if (abs(lon) > PI * 0.5) { outColor = vec4(0.0, 0.0, 0.0, 1.0); return; }
            uv = vec2(0.5 + lon / PI, 0.5 - lat / PI);
        } else {
            uv = vec2(0.5 + lon / (2.0 * PI), 0.5 - lat / PI);
        }
    }
    if (uStereo == 1) uv.x = uv.x * 0.5 + float(uEye) * 0.5;
    else if (uStereo == 2) uv.y = uv.y * 0.5 + float(uEye) * 0.5;
    // The decoder's transform expects a bottom-left origin.
    vec2 st = (uTexMatrix * vec4(uv.x, 1.0 - uv.y, 0.0, 1.0)).xy;
    vec4 c = texture(uTex, st);
    if (uLinearize == 1) c.rgb = pow(c.rgb, vec3(2.2));
    outColor = c;
}
"""

    /** A flat screen (flat 2D or flat 3D video, and the menu panel), its own coordinates in vUv. */
    const val FLAT_VERTEX = """#version 300 es
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec2 aUv;
uniform mat4 uMvp;
out vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = uMvp * vec4(aPos, 1.0);
}
"""

    const val FLAT_FRAGMENT = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uTex;
uniform mat4 uTexMatrix;
uniform int uStereo;
uniform int uEye;
uniform float uAlpha;
uniform int uLinearize;
in vec2 vUv;
out vec4 outColor;
void main() {
    vec2 uv = vUv;
    if (uStereo == 1) uv.x = uv.x * 0.5 + float(uEye) * 0.5;
    else if (uStereo == 2) uv.y = uv.y * 0.5 + float(uEye) * 0.5;
    vec2 st = (uTexMatrix * vec4(uv.x, 1.0 - uv.y, 0.0, 1.0)).xy;
    vec4 c = texture(uTex, st);
    if (uLinearize == 1) c.rgb = pow(c.rgb, vec3(2.2));
    outColor = vec4(c.rgb, c.a * uAlpha);
}
"""
}
