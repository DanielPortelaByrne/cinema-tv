package com.danielportelabyrne.cinema.vr.panel

import android.app.Presentation
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.danielportelabyrne.cinema.platform.Log

/**
 * The menus: ordinary Compose, laid out on a private virtual display whose picture goes into a texture the renderer
 * shows on a floating panel. The controller's ray becomes touch events at the point it hits, so every Compose control
 * (lists, buttons, scrolling) works as it would on a touch screen. Nothing here is visible outside the app.
 */
class PanelHost(private val activity: ComponentActivity, val widthPx: Int, val heightPx: Int, private val densityDpi: Int,
                private val content: @Composable () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private var display: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var surface: Surface? = null

    // Pointer state, touched only on the main thread.
    private var downTime = 0L
    private var pressed = false
    private var lastX = 0f
    private var lastY = 0f

    /** Puts the panel on [texture]. Call on the main thread. */
    fun attach(texture: SurfaceTexture) {
        texture.setDefaultBufferSize(widthPx, heightPx)
        val s = Surface(texture).also { surface = it }
        val dm = activity.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val vd = dm.createVirtualDisplay("cinema-vr-panel", widthPx, heightPx, densityDpi, s, DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY)
            ?: run { Log.w(TAG, "no virtual display"); return }
        display = vd
        presentation = object : Presentation(activity, vd.display) {
            override fun onCreate(savedInstanceState: Bundle?) {
                super.onCreate(savedInstanceState)
                val view = ComposeView(context).apply { setContent(content) }
                window?.decorView?.let { decor ->
                    decor.setViewTreeLifecycleOwner(activity)
                    decor.setViewTreeViewModelStoreOwner(activity)
                    decor.setViewTreeSavedStateRegistryOwner(activity)
                }
                setContentView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
        }.also { it.show() }
    }

    /**
     * Where the controller points on the panel, in its pixels, and whether the trigger is held. A null point while held
     * ends the press where it last was. Safe from any thread.
     */
    fun pointer(x: Float?, y: Float?, held: Boolean) = main.post { deliver(x, y, held) }

    /** A scroll of [lines] (positive scrolls down), from the thumbstick, at the pointer's last position. */
    fun scroll(lines: Float) = main.post {
        val view = presentation?.window?.decorView ?: return@post
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { x = lastX; y = lastY; setAxisValue(MotionEvent.AXIS_VSCROLL, -lines) })
        val now = SystemClock.uptimeMillis()
        val ev = MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
        view.dispatchGenericMotionEvent(ev)
        ev.recycle()
    }

    private fun deliver(x: Float?, y: Float?, held: Boolean) {
        val view = presentation?.window?.decorView ?: return
        val now = SystemClock.uptimeMillis()
        if (x != null && y != null) { lastX = x; lastY = y }
        val action = when {
            held && !pressed && x != null -> { pressed = true; downTime = now; MotionEvent.ACTION_DOWN }
            held && pressed -> MotionEvent.ACTION_MOVE
            !held && pressed -> { pressed = false; MotionEvent.ACTION_UP }
            else -> null
        }
        if (action == null) {
            if (x == null) return
            val hover = MotionEvent.obtain(now, now, MotionEvent.ACTION_HOVER_MOVE, lastX, lastY, 0).apply { source = InputDevice.SOURCE_MOUSE }
            view.dispatchGenericMotionEvent(hover)
            hover.recycle()
            return
        }
        val ev = MotionEvent.obtain(downTime, now, action, lastX, lastY, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
        view.dispatchTouchEvent(ev)
        ev.recycle()
    }

    fun release() {
        presentation?.dismiss(); presentation = null
        display?.release(); display = null
        surface?.release(); surface = null
    }

    private companion object { const val TAG = "PanelHost" }
}
