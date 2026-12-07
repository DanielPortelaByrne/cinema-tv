package com.danielportelabyrne.cinema.vr.xr

import android.app.Activity

/**
 * The OpenXR layer in libcinema_vr (src/main/cpp). Every call is made from the render thread, which owns the EGL
 * context the native side creates.
 */
object XrBridge {
    init { System.loadLibrary("cinema_vr") }

    /** Starts OpenXR, EGL, the swapchains and the controllers. Null on success, otherwise why it failed. */
    fun create(activity: Activity): String? = nativeCreate(activity)

    /** width, height, sRGB (1 or 0), images per eye. */
    fun swapchainInfo(): IntArray = IntArray(4).also { nativeSwapchainInfo(it) }

    fun poll(): Int = nativePoll()

    /** 0 no frame, 1 end without drawing, 2 draw: [frame] and [textures] are filled. */
    fun beginFrame(frame: FloatArray, textures: IntArray): Int = nativeBeginFrame(frame, textures)
    fun endFrame(drawn: Boolean) = nativeEndFrame(drawn)
    fun haptic(hand: Int, amplitude: Float, seconds: Float) = nativeHaptic(hand, amplitude, seconds)
    fun requestExit() = nativeRequestExit()
    fun destroy() = nativeDestroy()

    const val RUNNING = 1
    const val EXIT = 2
    const val FOCUSED = 4
    const val VISIBLE = 8
    const val RECENTERED = 16

    // The frame record's layout (cinema_vr.cpp has the same).
    const val EYE0 = 0; const val FOV0 = 7; const val EYE1 = 11; const val FOV1 = 18; const val HEAD = 22
    const val AIM_L = 29; const val AIM_R = 36; const val AIM_L_OK = 43; const val AIM_R_OK = 44
    const val TRIGGER_L = 45; const val TRIGGER_R = 46; const val SQUEEZE_L = 47; const val SQUEEZE_R = 48
    const val STICK_L = 49; const val STICK_R = 51; const val BUTTONS = 53
    const val FRAME_SIZE = 56

    const val BTN_A = 1; const val BTN_B = 2; const val BTN_X = 4; const val BTN_Y = 8; const val BTN_MENU = 16
    const val BTN_LSTICK = 32; const val BTN_RSTICK = 64

    private external fun nativeCreate(activity: Activity): String?
    private external fun nativeSwapchainInfo(out: IntArray)
    private external fun nativePoll(): Int
    private external fun nativeBeginFrame(out: FloatArray, textures: IntArray): Int
    private external fun nativeEndFrame(drawn: Boolean)
    private external fun nativeHaptic(hand: Int, amplitude: Float, seconds: Float)
    private external fun nativeRequestExit()
    private external fun nativeDestroy()
}
