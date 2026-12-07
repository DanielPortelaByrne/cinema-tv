package com.danielportelabyrne.cinema.vr.render

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import com.danielportelabyrne.cinema.data.vr.Projection
import com.danielportelabyrne.cinema.data.vr.ProjectionMath
import com.danielportelabyrne.cinema.data.vr.StereoLayout
import com.danielportelabyrne.cinema.data.vr.VideoFormat
import com.danielportelabyrne.cinema.data.vr.VrShaders
import com.danielportelabyrne.cinema.platform.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Everything the headset draws, in GLES 3 on the render thread: the video sphere (each eye reading its own half of a
 * stereo frame, never the whole frame stretched over one sphere), a flat screen for 2D and flat 3D, the menu panel, the
 * controller rays and their cursors.
 */
class Renderer(private val srgb: Boolean) {
    /** An external texture a decoder or a virtual display draws into. Created here, on the GL thread. */
    class ExternalTexture(val id: Int) {
        val surfaceTexture = SurfaceTexture(id)
        val matrix = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }
        @Volatile var fresh = false
        var hasFrame = false
            private set

        init { surfaceTexture.setOnFrameAvailableListener { fresh = true } }

        /** Latches the newest frame, if there is one. */
        fun update() {
            if (!fresh) return
            fresh = false
            try { surfaceTexture.updateTexImage(); surfaceTexture.getTransformMatrix(matrix); hasFrame = true }
            catch (e: RuntimeException) { Log.w(TAG, "texture update failed: ${e.javaClass.simpleName}") }
        }

        fun release() { surfaceTexture.release(); GLES30.glDeleteTextures(1, intArrayOf(id), 0) }
    }

    private val immersive = program(VrShaders.SPHERE_VERTEX, VrShaders.IMMERSIVE_FRAGMENT)
    private val flat = program(VrShaders.FLAT_VERTEX, VrShaders.FLAT_FRAGMENT)
    private val colour = program(COLOUR_VERTEX, COLOUR_FRAGMENT)
    private val sphere = Mesh.sphere(radius = 50f, rings = 64, segments = 128)
    private val quad = Mesh.quad()
    private val fbo = IntArray(1).also { GLES30.glGenFramebuffers(1, it, 0) }[0]

    fun newExternalTexture(): ExternalTexture {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return ExternalTexture(ids[0])
    }

    /** Points drawing at one eye's swapchain image and clears it to [r], [g], [b]. */
    fun beginEye(texture: Int, width: Int, height: Int, r: Float, g: Float, b: Float) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texture, 0)
        GLES30.glViewport(0, 0, width, height)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        val c = if (srgb) floatArrayOf(lin(r), lin(g), lin(b)) else floatArrayOf(r, g, b)
        GLES30.glClearColor(c[0], c[1], c[2], 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
    }

    fun endEye() {
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, 0, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    /**
     * The immersive picture around the head. [rotationOnlyViewProj] has no head position in it: the video is at infinity,
     * so leaning never makes it swim (3DoF). [eye] 0 is left. [format] must not be flat.
     */
    fun drawImmersive(tex: ExternalTexture, format: VideoFormat, eye: Int, rotationOnlyViewProj: FloatArray) {
        GLES30.glUseProgram(immersive.id)
        GLES30.glUniformMatrix4fv(immersive.loc("uViewProj"), 1, false, rotationOnlyViewProj, 0)
        GLES30.glUniformMatrix4fv(immersive.loc("uTexMatrix"), 1, false, tex.matrix, 0)
        GLES30.glUniform1i(immersive.loc("uProjection"), ProjectionMath.projectionCode(format.projection))
        GLES30.glUniform1i(immersive.loc("uStereo"), ProjectionMath.stereoCode(format.stereo))
        GLES30.glUniform1i(immersive.loc("uEye"), if (format.swapEyes) 1 - eye else eye)
        GLES30.glUniform1f(immersive.loc("uHalfFov"), ((format.fovDegrees ?: 180) * PI / 360.0).toFloat())
        GLES30.glUniform1i(immersive.loc("uLinearize"), if (srgb) 1 else 0)
        bindExternal(tex, immersive.loc("uTex"))
        sphere.draw()
    }

    /** A flat rectangle showing [tex]: a flat film (each eye its half when it is flat 3D), or the menu panel. */
    fun drawFlat(tex: ExternalTexture, stereo: StereoLayout, swapEyes: Boolean, eye: Int, mvp: FloatArray, alpha: Float = 1f) {
        GLES30.glUseProgram(flat.id)
        GLES30.glUniformMatrix4fv(flat.loc("uMvp"), 1, false, mvp, 0)
        GLES30.glUniformMatrix4fv(flat.loc("uTexMatrix"), 1, false, tex.matrix, 0)
        GLES30.glUniform1i(flat.loc("uStereo"), ProjectionMath.stereoCode(stereo))
        GLES30.glUniform1i(flat.loc("uEye"), if (swapEyes) 1 - eye else eye)
        GLES30.glUniform1f(flat.loc("uAlpha"), alpha)
        GLES30.glUniform1i(flat.loc("uLinearize"), if (srgb) 1 else 0)
        bindExternal(tex, flat.loc("uTex"))
        blend(alpha < 1f) { quad.draw() }
    }

    /** A solid quad in [rgba] (the cursor, the ray, a backdrop), in sRGB values. */
    fun drawSolid(mvp: FloatArray, rgba: FloatArray) {
        GLES30.glUseProgram(colour.id)
        GLES30.glUniformMatrix4fv(colour.loc("uMvp"), 1, false, mvp, 0)
        val c = if (srgb) floatArrayOf(lin(rgba[0]), lin(rgba[1]), lin(rgba[2]), rgba[3]) else rgba
        GLES30.glUniform4fv(colour.loc("uColour"), 1, c, 0)
        blend(rgba[3] < 1f) { quad.draw() }
    }

    private inline fun blend(on: Boolean, draw: () -> Unit) {
        if (on) { GLES30.glEnable(GLES30.GL_BLEND); GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA) }
        draw()
        if (on) GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun bindExternal(tex: ExternalTexture, location: Int) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex.id)
        GLES30.glUniform1i(location, 0)
    }

    private class Program(val id: Int) {
        private val cache = HashMap<String, Int>()
        fun loc(name: String) = cache.getOrPut(name) { GLES30.glGetUniformLocation(id, name) }
    }

    private fun program(vertex: String, fragment: String): Program {
        fun shader(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val status = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, status, 0)
            check(status[0] != 0) { "shader did not compile: " + GLES30.glGetShaderInfoLog(s) }
            return s
        }
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, shader(GLES30.GL_VERTEX_SHADER, vertex))
        GLES30.glAttachShader(p, shader(GLES30.GL_FRAGMENT_SHADER, fragment))
        GLES30.glLinkProgram(p)
        val status = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, status, 0)
        check(status[0] != 0) { "program did not link: " + GLES30.glGetProgramInfoLog(p) }
        return Program(p)
    }

    /** Vertex data on the GPU: positions (and texture coordinates for quads), drawn as indexed triangles. */
    private class Mesh(vertices: FloatArray, indices: IntArray, private val stride: Int, private val hasUv: Boolean) {
        private val vao = IntArray(1).also { GLES30.glGenVertexArrays(1, it, 0) }[0]
        private val count = indices.size

        init {
            GLES30.glBindVertexArray(vao)
            val bufs = IntArray(2)
            GLES30.glGenBuffers(2, bufs, 0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, bufs[0])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, vertices.size * 4, floats(vertices), GLES30.GL_STATIC_DRAW)
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, bufs[1])
            val ib = ByteBuffer.allocateDirect(indices.size * 4).order(ByteOrder.nativeOrder()).asIntBuffer().put(indices).also { it.position(0) }
            GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, indices.size * 4, ib, GLES30.GL_STATIC_DRAW)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, stride * 4, 0)
            if (hasUv) { GLES30.glEnableVertexAttribArray(1); GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, stride * 4, 12) }
            GLES30.glBindVertexArray(0)
        }

        fun draw() {
            GLES30.glBindVertexArray(vao)
            GLES30.glDrawElements(GLES30.GL_TRIANGLES, count, GLES30.GL_UNSIGNED_INT, 0)
            GLES30.glBindVertexArray(0)
        }

        companion object {
            fun floats(a: FloatArray): FloatBuffer = ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(a).also { it.position(0) }

            /** A sphere seen from inside; the fragment shader works out the picture from each point's direction. */
            fun sphere(radius: Float, rings: Int, segments: Int): Mesh {
                val v = ArrayList<Float>()
                for (r in 0..rings) {
                    val lat = PI / 2 - PI * r / rings
                    for (s in 0..segments) {
                        val lon = 2 * PI * s / segments
                        v += (radius * cos(lat) * sin(lon)).toFloat(); v += (radius * sin(lat)).toFloat(); v += (-radius * cos(lat) * cos(lon)).toFloat()
                    }
                }
                val idx = ArrayList<Int>()
                for (r in 0 until rings) for (s in 0 until segments) {
                    val a = r * (segments + 1) + s; val b = a + segments + 1
                    idx += listOf(a, b, a + 1, a + 1, b, b + 1)
                }
                return Mesh(v.toFloatArray(), idx.toIntArray(), 3, false)
            }

            /** -1..1 in x and y at z = 0, v running down so (0,0) is the top left of the picture. */
            fun quad() = Mesh(floatArrayOf(-1f, -1f, 0f, 0f, 1f, 1f, -1f, 0f, 1f, 1f, 1f, 1f, 0f, 1f, 0f, -1f, 1f, 0f, 0f, 0f),
                intArrayOf(0, 1, 2, 0, 2, 3), 5, true)
        }
    }

    companion object {
        private const val TAG = "Renderer"
        private fun lin(c: Float) = Math.pow(c.toDouble(), 2.2).toFloat()

        private const val COLOUR_VERTEX = """#version 300 es
layout(location = 0) in vec3 aPos;
uniform mat4 uMvp;
void main() { gl_Position = uMvp * vec4(aPos, 1.0); }
"""
        private const val COLOUR_FRAGMENT = """#version 300 es
precision mediump float;
uniform vec4 uColour;
out vec4 outColor;
void main() { outColor = uColour; }
"""
    }
}
