package com.danielportelabyrne.cinema.vr

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import com.danielportelabyrne.cinema.data.vr.StereoLayout
import com.danielportelabyrne.cinema.platform.Log
import com.danielportelabyrne.cinema.vr.panel.PanelHost
import com.danielportelabyrne.cinema.vr.player.Scene
import com.danielportelabyrne.cinema.vr.render.Panel
import com.danielportelabyrne.cinema.vr.render.Pose
import com.danielportelabyrne.cinema.vr.render.Renderer
import com.danielportelabyrne.cinema.vr.render.XrMath
import com.danielportelabyrne.cinema.vr.xr.XrBridge
import kotlin.math.abs

/**
 * The render thread: runs the OpenXR frame loop, draws both eyes, and turns the controllers into panel touches and
 * player commands. Only this thread touches OpenXR and GL; anything for the UI is posted to the main thread.
 */
class VrSession(
    private val activity: Activity,
    private val scene: Scene,
    private val panel: PanelHost,
    private val actions: Actions
) : Thread("cinema-vr-render") {
    interface Actions {
        fun videoSurface(surface: Surface)
        fun failed(reason: String)
        fun back()
        fun playPause()
        fun seekBy(ms: Long)
        fun visibilityChanged(visible: Boolean)
        fun exit()
    }

    @Volatile var stopRequested = false
    private val main = Handler(Looper.getMainLooper())

    private val frame = FloatArray(XrBridge.FRAME_SIZE)
    private val textures = IntArray(2)
    private var menuPanel = Panel.ahead(0f, 1.9f, 0f, 1.6f, panel.widthPx.toFloat() / panel.heightPx)
    private var controlsPanel = menuPanel
    private var videoYaw = 0f
    private var screenHeight = 0f
    private var wasControls = false

    // Input state.
    private var activeHand = 1
    private var triggerHeld = false
    private var lastButtons = 0
    private var stickArmed = true
    private var lastScroll = 0L

    override fun run() {
        val error = try { XrBridge.create(activity) } catch (e: Throwable) { "Cinema VR's OpenXR library didn't load (${e.javaClass.simpleName})" }
        if (error != null) { Log.w(TAG, error); main.post { actions.failed(error) }; return }
        val info = XrBridge.swapchainInfo()
        val width = info[0]; val height = info[1]
        val renderer = Renderer(srgb = info[2] == 1)
        val panelTex = renderer.newExternalTexture()
        val videoTex = renderer.newExternalTexture()
        main.post { panel.attach(panelTex.surfaceTexture); actions.videoSurface(Surface(videoTex.surfaceTexture)) }

        var frames = 0
        var fpsStart = SystemClock.uptimeMillis()
        var wasVisible = false
        try {
            while (!stopRequested) {
                val bits = XrBridge.poll()
                if (bits and XrBridge.EXIT != 0) { main.post { actions.exit() }; break }
                val visible = bits and XrBridge.VISIBLE != 0
                if (visible != wasVisible) { wasVisible = visible; scene.visible = visible; main.post { actions.visibilityChanged(visible) } }
                if (bits and XrBridge.RECENTERED != 0) scene.recenterRequested = true
                if (bits and XrBridge.RUNNING == 0) { sleep(30); continue }

                val state = XrBridge.beginFrame(frame, textures)
                if (state == 0) continue
                if (state == 2) {
                    panelTex.update(); videoTex.update()
                    handleInput(bits and XrBridge.FOCUSED != 0)
                    for (eye in 0..1) drawEye(renderer, eye, textures[eye], width, height, panelTex, videoTex)
                    frames++
                    val now = SystemClock.uptimeMillis()
                    if (now - fpsStart >= 1000) { scene.renderFps = frames * 1000f / (now - fpsStart); frames = 0; fpsStart = now }
                }
                XrBridge.endFrame(state == 2)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "render loop stopped", e)
            main.post { actions.failed("The headset view stopped (${e.javaClass.simpleName})") }
        } finally {
            panelTex.release(); videoTex.release()
            XrBridge.destroy()
        }
    }

    private fun head() = Pose.read(frame, XrBridge.HEAD)

    private fun placeIfNeeded() {
        val h = head()
        val aspect = panel.widthPx.toFloat() / panel.heightPx
        if (scene.recenterRequested) {
            scene.recenterRequested = false
            val yaw = h.yaw()
            menuPanel = Panel.ahead(yaw, 1.9f, h.py - 0.05f, 1.6f, aspect)
            videoYaw = yaw
            screenHeight = h.py
        }
        val controls = scene.mode == Scene.Mode.VIDEO && scene.controlsVisible
        if (controls && !wasControls) controlsPanel = Panel.ahead(h.yaw(), 1.5f, h.py - 0.42f, 1.15f, aspect)
        wasControls = controls
    }

    private fun drawEye(renderer: Renderer, eye: Int, texture: Int, w: Int, h: Int, panelTex: Renderer.ExternalTexture, videoTex: Renderer.ExternalTexture) {
        placeIfNeeded()
        val pose = Pose.read(frame, if (eye == 0) XrBridge.EYE0 else XrBridge.EYE1)
        val f = if (eye == 0) XrBridge.FOV0 else XrBridge.FOV1
        val proj = XrMath.projection(frame[f], frame[f + 1], frame[f + 2], frame[f + 3])
        val viewProj = XrMath.multiply(proj, XrMath.view(pose))
        val video = scene.mode == Scene.Mode.VIDEO
        val format = scene.format

        if (video && scene.immersive && videoTex.hasFrame) {
            renderer.beginEye(texture, w, h, 0f, 0f, 0f)
            // Rotation only: the picture is at infinity, so it never moves when the head does (3DoF).
            val rotOnly = XrMath.multiply(proj, XrMath.multiply(XrMath.view(pose, withPosition = false), XrMath.rotationY(videoYaw)))
            renderer.drawImmersive(videoTex, format!!, eye, rotOnly)
        } else if (video) {
            renderer.beginEye(texture, w, h, 0.02f, 0.016f, 0.014f)
            if (videoTex.hasFrame) {
                val width = 3.6f * scene.zoom
                val screen = Panel.ahead(videoYaw, 3.2f, screenHeight, width, scene.flatAspect())
                renderer.drawFlat(videoTex, format?.stereo ?: StereoLayout.MONO, format?.swapEyes == true, eye, XrMath.multiply(viewProj, screen.model()))
            }
        } else {
            renderer.beginEye(texture, w, h, 0.043f, 0.031f, 0.027f)
        }

        val shown = if (!video) menuPanel else if (scene.controlsVisible) controlsPanel else null
        if (shown != null && panelTex.hasFrame) {
            renderer.drawFlat(panelTex, StereoLayout.MONO, false, eye, XrMath.multiply(viewProj, shown.model()), if (video) 0.96f else 1f)
            cursor?.let { c ->
                val n = shown.normal
                val m = XrMath.multiply(XrMath.translation(c[0] + n[0] * 0.003f, c[1] + n[1] * 0.003f, c[2] + n[2] * 0.003f),
                    XrMath.multiply(XrMath.rotationY(shown.yaw), XrMath.scale(0.009f, 0.009f, 1f)))
                renderer.drawSolid(XrMath.multiply(viewProj, m), if (triggerHeld) floatArrayOf(0.96f, 0.54f, 0.15f, 1f) else floatArrayOf(0.93f, 0.75f, 0.34f, 0.95f))
            }
        }
        renderer.endEye()
    }

    /** Where the pointer meets the panel, in room space, for the cursor. */
    private var cursor: FloatArray? = null

    private fun handleInput(focused: Boolean) {
        cursor = null
        if (!focused) { if (triggerHeld) { triggerHeld = false; panel.pointer(null, null, false) }; return }
        val triggers = floatArrayOf(frame[XrBridge.TRIGGER_L], frame[XrBridge.TRIGGER_R])
        // The hand that last pulled its trigger points.
        for (h in 0..1) if (triggers[h] > 0.6f && triggers[1 - h] < 0.3f && h != activeHand && !triggerHeld) activeHand = h
        val value = triggers[activeHand]
        val pressedNow = if (triggerHeld) value > 0.35f else value > 0.65f
        val pressEdge = pressedNow && !triggerHeld

        val video = scene.mode == Scene.Mode.VIDEO
        val panelShown = if (!video) menuPanel else if (scene.controlsVisible) controlsPanel else null
        val aimOk = frame[if (activeHand == 0) XrBridge.AIM_L_OK else XrBridge.AIM_R_OK] > 0.5f
        var hit: FloatArray? = null
        if (panelShown != null && aimOk) {
            val aim = Pose.read(frame, if (activeHand == 0) XrBridge.AIM_L else XrBridge.AIM_R)
            val dir = aim.forward()
            hit = panelShown.hit(aim.position, dir)
            if (hit != null) {
                val t = hit[2]
                cursor = floatArrayOf(aim.px + dir[0] * t, aim.py + dir[1] * t, aim.pz + dir[2] * t)
            }
        }

        if (panelShown != null) {
            if (hit != null || triggerHeld) panel.pointer(hit?.let { it[0] * panel.widthPx }, hit?.let { it[1] * panel.heightPx }, pressedNow)
            if (pressEdge && hit != null) XrBridge.haptic(activeHand, 0.25f, 0.02f)
            // Clicking away from the controls over a film hides them.
            if (pressEdge && hit == null && video) scene.controlsVisible = false
        } else if (video && pressEdge) {
            scene.controlsVisible = true
        }
        triggerHeld = pressedNow

        val stick = floatArrayOf(frame[XrBridge.STICK_L + 0] + frame[XrBridge.STICK_R + 0], frame[XrBridge.STICK_L + 1] + frame[XrBridge.STICK_R + 1])
        val now = SystemClock.uptimeMillis()
        if (panelShown != null && abs(stick[1]) > 0.3f && now - lastScroll > 60) { lastScroll = now; panel.scroll(-stick[1] * 1.2f) }
        if (video && !scene.controlsVisible) {
            if (stickArmed && abs(stick[0]) > 0.75f) { stickArmed = false; val ms = if (stick[0] > 0) 10_000L else -10_000L; main.post { actions.seekBy(ms) } }
            if (abs(stick[0]) < 0.3f) stickArmed = true
        }

        val buttons = frame[XrBridge.BUTTONS].toInt()
        val down = buttons and lastButtons.inv()
        lastButtons = buttons
        if (down and XrBridge.BTN_A != 0 && video) main.post { actions.playPause() }
        if (down and (XrBridge.BTN_B or XrBridge.BTN_MENU) != 0) {
            if (video && scene.controlsVisible) scene.controlsVisible = false else main.post { actions.back() }
        }
        if (down and (XrBridge.BTN_X or XrBridge.BTN_Y or XrBridge.BTN_LSTICK or XrBridge.BTN_RSTICK) != 0) scene.recenterRequested = true
    }

    private companion object { const val TAG = "VrSession" }
}
