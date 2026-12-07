package com.danielportelabyrne.cinema.ui.vr

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.Surface
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.danielportelabyrne.cinema.data.vr.Projection
import com.danielportelabyrne.cinema.data.vr.ProjectionMath
import com.danielportelabyrne.cinema.data.vr.StereoLayout
import com.danielportelabyrne.cinema.data.vr.VideoFormat
import com.danielportelabyrne.cinema.data.vr.VrShaders
import com.danielportelabyrne.cinema.design.Cinema
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/**
 * A VR experience on the TV, as a preview. Immersive video is shown the way a person would see it, not as the raw
 * frame: one eye only (never both halves side by side), and 180/360/fisheye as an ordinary camera view into it, which
 * the D-pad turns. A flat video shows one eye of a stereo frame. The file is never changed, and the page says that full
 * playback is in Cinema VR on the headset.
 */
@OptIn(UnstableApi::class)
class VrPreviewActivity : Activity() {
    private lateinit var player: ExoPlayer
    private lateinit var view: GLSurfaceView
    private lateinit var renderer: PreviewRenderer
    private lateinit var hint: android.widget.TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent.getStringExtra(EXTRA_URL) ?: return finish()
        val headers = intent.getBundleExtra(EXTRA_HEADERS)?.let { b -> b.keySet().associateWith { b.getString(it).orEmpty() } }.orEmpty()
        val format = Projection.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_PROJECTION) }?.let { p ->
            VideoFormat(p, StereoLayout.entries.firstOrNull { it.name == intent.getStringExtra(EXTRA_STEREO) } ?: StereoLayout.MONO,
                intent.getIntExtra(EXTRA_FOV, 0).takeIf { it > 0 }, intent.getBooleanExtra(EXTRA_SWAP, false))
        }

        renderer = PreviewRenderer(format) { view.requestRender() }
        view = GLSurfaceView(this).apply {
            setEGLContextClientVersion(3)
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
        }
        val root = FrameLayout(this).apply { setBackgroundColor(Cinema.BG) }
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
        val caption = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(Cinema.px(context, 80), 0, Cinema.px(context, 80), Cinema.px(context, 60)) }
        caption.addView(Cinema.text(this, intent.getStringExtra(EXTRA_TITLE).orEmpty(), 40, Cinema.CREAM, serif = true).apply { setShadowLayer(12f, 0f, 2f, 0xCC000000.toInt()) })
        hint = Cinema.text(this, hintFor(format), 22, Cinema.MUTED).apply { setShadowLayer(10f, 0f, 2f, 0xCC000000.toInt()) }
        caption.addView(hint)
        root.addView(caption, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)

        val http = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true).setDefaultRequestProperties(headers)
        player = ExoPlayer.Builder(this).setMediaSourceFactory(DefaultMediaSourceFactory(http)).build()
        player.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(size: VideoSize) { renderer.videoSize(size.width, size.height); view.requestRender() }
            override fun onPlayerError(error: PlaybackException) {
                hint.text = when (error.errorCode) {
                    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ->
                        "This TV can't decode this version. Watch it in Cinema VR on the headset."
                    else -> "The preview stopped (${error.errorCodeName})."
                }
            }
        })
        renderer.onSurface = { surface -> runOnUiThread { player.setVideoSurface(surface) } }
        val item = MediaItem.Builder().setUri(url).apply { if (url.substringBefore('?').endsWith(".m3u8") || url.contains("master.m3u8")) setMimeType(MimeTypes.APPLICATION_M3U8) }.build()
        player.setMediaItem(item, intent.getLongExtra(EXTRA_START_MS, 0))
        player.prepare()
        player.playWhenReady = true
    }

    private fun hintFor(f: VideoFormat?): String = when {
        f == null -> "Preview · the video doesn't say how it was filmed, so it's shown as it is · full playback is in Cinema VR on the headset"
        f.projection == Projection.FLAT -> "Preview" + (if (f.stereo.stereo) " · one eye of a 3D film" else "") + " · OK pauses · full playback is in Cinema VR"
        else -> "Preview · ◀ ▶ ▲ ▼ look around · OK pauses · full immersive playback is in Cinema VR on a Meta Quest"
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> renderer.turn(-10f, 0f)
            KeyEvent.KEYCODE_DPAD_RIGHT -> renderer.turn(10f, 0f)
            KeyEvent.KEYCODE_DPAD_UP -> renderer.turn(0f, 8f)
            KeyEvent.KEYCODE_DPAD_DOWN -> renderer.turn(0f, -8f)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { if (player.isPlaying) player.pause() else player.play(); return true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> player.seekTo(player.currentPosition + 15_000)
            KeyEvent.KEYCODE_MEDIA_REWIND -> player.seekTo((player.currentPosition - 15_000).coerceAtLeast(0))
            else -> return super.onKeyDown(keyCode, event)
        }
        view.requestRender()
        return true
    }

    // Each guarded: with no address the activity finishes before anything is made.
    override fun onPause() { super.onPause(); if (::player.isInitialized) { player.pause(); view.onPause() } }
    override fun onResume() { super.onResume(); if (::view.isInitialized) view.onResume() }
    override fun onDestroy() { if (::player.isInitialized) { player.release(); renderer.release() }; super.onDestroy() }

    /** Draws the decoder's frames: a camera view into an immersive video, or one eye of a flat one, fitted to the screen. */
    private class PreviewRenderer(private val format: VideoFormat?, private val dirty: () -> Unit) : GLSurfaceView.Renderer {
        var onSurface: (Surface) -> Unit = {}
        @Volatile private var yaw = 0f
        @Volatile private var pitch = 0f
        @Volatile private var videoW = 0
        @Volatile private var videoH = 0
        private var screenW = 1
        private var screenH = 1
        private var texture: SurfaceTexture? = null
        private var textureId = 0
        private var surface: Surface? = null
        private val texMatrix = FloatArray(16)
        private var immersiveProgram = 0
        private var flatProgram = 0
        private val immersive = format != null && format.projection != Projection.FLAT

        fun videoSize(w: Int, h: Int) { videoW = w; videoH = h }

        fun turn(dYaw: Float, dPitch: Float) {
            if (!immersive) return
            val limit = ProjectionMath.yawLimit(format!!).toFloat()
            yaw = (yaw + dYaw).let { if (limit >= 180f) ((it + 540f) % 360f) - 180f else it.coerceIn(-limit, limit) }
            pitch = (pitch + dPitch).coerceIn(-60f, 60f)
        }

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            textureId = ids[0]
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            texture = SurfaceTexture(ids[0]).apply { setOnFrameAvailableListener { dirty() } }
            surface = Surface(texture).also { onSurface(it) }
            immersiveProgram = program(VrShaders.PREVIEW_VERTEX, VrShaders.IMMERSIVE_FRAGMENT)
            flatProgram = program(FLAT_2D_VERTEX, VrShaders.FLAT_FRAGMENT)
            val quad = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
            val buf = ByteBuffer.allocateDirect(quad.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(quad).also { it.position(0) }
            val vbo = IntArray(1); GLES30.glGenBuffers(1, vbo, 0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo[0])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quad.size * 4, buf, GLES30.GL_STATIC_DRAW)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0)
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) { screenW = width; screenH = height; GLES30.glViewport(0, 0, width, height) }

        override fun onDrawFrame(gl: GL10?) {
            val t = texture ?: return
            t.updateTexImage(); t.getTransformMatrix(texMatrix)
            GLES30.glClearColor(0.043f, 0.031f, 0.027f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            val aspect = screenW.toFloat() / screenH
            if (immersive) {
                val f = format!!
                GLES30.glUseProgram(immersiveProgram)
                val halfV = tan(Math.toRadians(37.5)).toFloat()   // a 75° tall view, like a person's
                GLES30.glUniform2f(loc(immersiveProgram, "uHalfExtent"), halfV * aspect, halfV)
                GLES30.glUniformMatrix3fv(loc(immersiveProgram, "uRotation"), 1, false, rotation(yaw, pitch), 0)
                GLES30.glUniformMatrix4fv(loc(immersiveProgram, "uTexMatrix"), 1, false, texMatrix, 0)
                GLES30.glUniform1i(loc(immersiveProgram, "uProjection"), ProjectionMath.projectionCode(f.projection))
                GLES30.glUniform1i(loc(immersiveProgram, "uStereo"), ProjectionMath.stereoCode(f.stereo))
                GLES30.glUniform1i(loc(immersiveProgram, "uEye"), if (f.swapEyes) 1 else 0)
                GLES30.glUniform1f(loc(immersiveProgram, "uHalfFov"), Math.toRadians((f.fovDegrees ?: 180) / 2.0).toFloat())
                GLES30.glUniform1i(loc(immersiveProgram, "uLinearize"), 0)
                GLES30.glUniform1i(loc(immersiveProgram, "uTex"), 0)
            } else {
                // One eye's picture, letterboxed to fit the screen at its own shape.
                val stereo = format?.stereo ?: StereoLayout.MONO
                val w = videoW.toFloat().coerceAtLeast(1f); val h = videoH.toFloat().coerceAtLeast(1f)
                val eyeAspect = when (stereo) { StereoLayout.SIDE_BY_SIDE -> (w / 2 / h).let { if (it < 1.1f) w / h else it }; StereoLayout.TOP_BOTTOM -> (w / (h / 2)).let { if (it > 2.6f) w / h else it }; else -> w / h }
                val sx = if (eyeAspect > aspect) 1f else eyeAspect / aspect
                val sy = if (eyeAspect > aspect) aspect / eyeAspect else 1f
                GLES30.glUseProgram(flatProgram)
                GLES30.glUniform2f(loc(flatProgram, "uScale"), sx, sy)
                GLES30.glUniformMatrix4fv(loc(flatProgram, "uTexMatrix"), 1, false, texMatrix, 0)
                GLES30.glUniform1i(loc(flatProgram, "uStereo"), ProjectionMath.stereoCode(stereo))
                GLES30.glUniform1i(loc(flatProgram, "uEye"), if (format?.swapEyes == true) 1 else 0)
                GLES30.glUniform1f(loc(flatProgram, "uAlpha"), 1f)
                GLES30.glUniform1i(loc(flatProgram, "uLinearize"), 0)
                GLES30.glUniform1i(loc(flatProgram, "uTex"), 0)
            }
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }

        fun release() { surface?.release(); texture?.release() }

        private val locations = HashMap<Pair<Int, String>, Int>()
        private fun loc(p: Int, name: String) = locations.getOrPut(p to name) { GLES30.glGetUniformLocation(p, name) }

        /** Column-major yaw-then-pitch rotation; positive yaw turns right, as the D-pad does. */
        private fun rotation(yawDeg: Float, pitchDeg: Float): FloatArray {
            val y = Math.toRadians(-yawDeg.toDouble()); val p = Math.toRadians(pitchDeg.toDouble())
            val cy = cos(y).toFloat(); val sy = sin(y).toFloat(); val cp = cos(p).toFloat(); val sp = sin(p).toFloat()
            // R = Ry(y) * Rx(p)
            return floatArrayOf(
                cy, 0f, -sy,
                sy * sp, cp, cy * sp,
                sy * cp, -sp, cy * cp
            )
        }

        private fun program(vs: String, fs: String): Int {
            fun shader(type: Int, src: String) = GLES30.glCreateShader(type).also { GLES30.glShaderSource(it, src); GLES30.glCompileShader(it) }
            return GLES30.glCreateProgram().also { p ->
                GLES30.glAttachShader(p, shader(GLES30.GL_VERTEX_SHADER, vs)); GLES30.glAttachShader(p, shader(GLES30.GL_FRAGMENT_SHADER, fs)); GLES30.glLinkProgram(p)
            }
        }
    }

    companion object {
        private const val EXTRA_URL = "url"
        private const val EXTRA_HEADERS = "headers"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_PROJECTION = "projection"
        private const val EXTRA_STEREO = "stereo"
        private const val EXTRA_FOV = "fov"
        private const val EXTRA_SWAP = "swap"
        private const val EXTRA_START_MS = "start"

        /** A full-screen quad, scaled to fit, with texture coordinates running down from the top left. */
        private const val FLAT_2D_VERTEX = """#version 300 es
layout(location = 0) in vec2 aPos;
uniform vec2 uScale;
out vec2 vUv;
void main() {
    vUv = vec2(aPos.x * 0.5 + 0.5, 0.5 - aPos.y * 0.5);
    gl_Position = vec4(aPos * uScale, 0.0, 1.0);
}
"""

        /** Opens the preview. [headers] can hold a sign-in; it stays inside the app. */
        fun launch(context: Context, url: String, headers: Map<String, String>, title: String, format: VideoFormat?, startMs: Long = 0) {
            context.startActivity(Intent(context, VrPreviewActivity::class.java)
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_HEADERS, Bundle().apply { headers.forEach { (k, v) -> putString(k, v) } })
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_PROJECTION, format?.projection?.name)
                .putExtra(EXTRA_STEREO, format?.stereo?.name)
                .putExtra(EXTRA_FOV, format?.fovDegrees ?: 0)
                .putExtra(EXTRA_SWAP, format?.swapEyes ?: false)
                .putExtra(EXTRA_START_MS, startMs))
        }
    }
}
