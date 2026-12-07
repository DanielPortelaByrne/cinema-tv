package com.danielportelabyrne.cinema.vr.player

import com.danielportelabyrne.cinema.data.vr.Projection
import com.danielportelabyrne.cinema.data.vr.StereoLayout
import com.danielportelabyrne.cinema.data.vr.VideoFormat

/**
 * What the render thread draws, set from the main thread. Plain volatile fields: the renderer reads them once per frame.
 */
class Scene {
    enum class Mode { MENU, VIDEO }

    @Volatile var mode = Mode.MENU
    /** How to show the video. Null while nothing says: it is shown flat (never guessed from its shape) and the viewer is asked. */
    @Volatile var format: VideoFormat? = null
    @Volatile var videoWidth = 0
    @Volatile var videoHeight = 0
    /** The controls panel over a playing video. */
    @Volatile var controlsVisible = true
    /** Size of a flat screen, 1 = 3.6 m wide at 3.2 m. */
    @Volatile var zoom = 1f
    /** Set to put the menu and the picture straight ahead again on the next frame. */
    @Volatile var recenterRequested = true
    /** Frames drawn per second, measured. */
    @Volatile var renderFps = 0f
    /** Whether the person can see the app (headset on, no system menu over it). */
    @Volatile var visible = false

    val immersive: Boolean get() = format.let { it != null && it.projection != Projection.FLAT }

    /** The picture size one eye sees, for a flat screen's shape: half the frame for stereo, unless it is squeezed half-SBS/TB. */
    fun flatAspect(): Float {
        val w = videoWidth.toFloat(); val h = videoHeight.toFloat()
        if (w <= 0f || h <= 0f) return 16f / 9f
        return when (format?.stereo ?: StereoLayout.MONO) {
            StereoLayout.MONO -> w / h
            StereoLayout.SIDE_BY_SIDE -> (w / 2 / h).let { if (it < 1.1f) w / h else it }
            StereoLayout.TOP_BOTTOM -> (w / (h / 2)).let { if (it > 2.6f) w / h else it }
        }
    }
}
