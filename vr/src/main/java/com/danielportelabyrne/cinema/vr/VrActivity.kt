package com.danielportelabyrne.cinema.vr

import android.os.Bundle
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.danielportelabyrne.cinema.vr.panel.PanelHost
import com.danielportelabyrne.cinema.vr.player.Scene
import com.danielportelabyrne.cinema.vr.player.VrPlayer
import com.danielportelabyrne.cinema.vr.ui.CinemaVrTheme
import com.danielportelabyrne.cinema.vr.ui.Palette
import com.danielportelabyrne.cinema.vr.ui.VrRoot
import com.danielportelabyrne.cinema.vr.ui.Nav

/**
 * The one activity. The headset shows the OpenXR layers the render thread draws; this window is only seen if OpenXR
 * could not start (on a phone, for one), and then it says why.
 */
class VrActivity : ComponentActivity() {
    private lateinit var scene: Scene
    private lateinit var player: VrPlayer
    private lateinit var panel: PanelHost
    private lateinit var nav: Nav
    private var session: VrSession? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val model = (application as VrApp).model
        scene = Scene()
        player = VrPlayer(this, model, scene)
        nav = Nav(model, player)
        panel = PanelHost(this, PANEL_W, PANEL_H, PANEL_DPI) { CinemaVrTheme { VrRoot(model, player, scene, nav) } }
        setContent { CinemaVrTheme { Box(Modifier.fillMaxSize().background(Palette.bg), contentAlignment = Alignment.Center) { Text("Put on your headset to use Cinema VR", color = Palette.ivory) } } }

        session = VrSession(this, scene, panel, object : VrSession.Actions {
            override fun videoSurface(surface: Surface) = player.setSurface(surface)
            override fun failed(reason: String) {
                setContent { CinemaVrTheme { Box(Modifier.fillMaxSize().background(Palette.bg).padding(48.dp), contentAlignment = Alignment.Center) {
                    Text("Cinema VR couldn't start the headset view: $reason\n\nIt runs on Meta Quest headsets.", color = Palette.ivory) } } }
            }
            override fun back() { if (!nav.back()) Unit }
            override fun playPause() = player.togglePause()
            override fun seekBy(ms: Long) = player.seekBy(ms)
            override fun visibilityChanged(visible: Boolean) { if (!visible) player.pause() }
            override fun exit() = finish()
        }).also { it.start() }

        if (model.settings.autoUpdateCheck) model.checkUpdate(quiet = true)
        model.refreshHome()
    }

    override fun onPause() {
        super.onPause()
        player.pause()
    }

    override fun onDestroy() {
        session?.let { it.stopRequested = true; it.join(2000) }
        session = null
        panel.release()
        player.release()
        super.onDestroy()
    }

    private companion object {
        // 16:10 panel; at 240 dpi Compose lays it out as 1067 × 667 dp, about a laptop screen at arm's length.
        const val PANEL_W = 1600
        const val PANEL_H = 1000
        const val PANEL_DPI = 240
    }
}
