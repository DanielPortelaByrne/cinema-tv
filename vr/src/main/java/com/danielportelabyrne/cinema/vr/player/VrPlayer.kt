package com.danielportelabyrne.cinema.vr.player

import android.content.Context
import android.view.Surface
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.danielportelabyrne.cinema.data.vr.CompatReport
import com.danielportelabyrne.cinema.data.vr.Experience
import com.danielportelabyrne.cinema.data.vr.FormatOverride
import com.danielportelabyrne.cinema.data.vr.FormatResolver
import com.danielportelabyrne.cinema.data.vr.JellyfinStream
import com.danielportelabyrne.cinema.data.vr.JellyfinVrPlayback
import com.danielportelabyrne.cinema.data.vr.PlayMethod
import com.danielportelabyrne.cinema.data.vr.PlaybackChoice
import com.danielportelabyrne.cinema.data.vr.QuestDeviceProfile
import com.danielportelabyrne.cinema.data.vr.ResolvedMedia
import com.danielportelabyrne.cinema.data.vr.VideoFormat
import com.danielportelabyrne.cinema.platform.Log
import com.danielportelabyrne.cinema.vr.data.VrModel
import com.danielportelabyrne.cinema.vr.device.QuestDecoders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Plays one experience on the headset. Three kinds of source, always named on screen so they are never confused:
 * the library copy on the owner's Jellyfin (Direct Play first, then a remux; a real-time 8K transcode is refused), a
 * stream straight from its provider, or the provider's short preview. Video decodes into the renderer's external texture.
 */
@OptIn(UnstableApi::class)
class VrPlayer(context: Context, private val model: VrModel, private val scene: Scene) {
    enum class Source(val label: String) { LIBRARY("From your VR library"), PROVIDER("Streaming from the provider"), PREVIEW("Preview") }

    /** What the diagnostics overlay shows, all measured or reported by the player and Jellyfin. */
    data class Diagnostics(
        val method: String = "", val resolution: String = "", val codec: String = "", val decoder: String = "",
        val bitrate: String = "", val fps: String = "", val dropped: Int = 0, val rendered: Int = 0,
        val buffering: Boolean = false, val bufferedSec: Int = 0, val renderFps: Int = 0
    )

    var current by mutableStateOf<Experience?>(null); private set
    var source by mutableStateOf<Source?>(null); private set
    var sourceDetail by mutableStateOf<String?>(null); private set
    var playing by mutableStateOf(false); private set
    var positionMs by mutableStateOf(0L); private set
    var durationMs by mutableStateOf(0L); private set
    var error by mutableStateOf<String?>(null); private set
    var loading by mutableStateOf(false); private set
    var diagnostics by mutableStateOf(Diagnostics()); private set
    var showDiagnostics by mutableStateOf(false)
    /** The format in use and where it came from; null while unknown (shown flat, the viewer is asked). */
    var format by mutableStateOf<VideoFormat?>(null); private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var stream: JellyfinStream? = null
    private var reporter: Job? = null
    private var surface: Surface? = null
    private var decoderName = ""
    private var dropped = 0

    private val http = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true).setConnectTimeoutMs(10_000).setReadTimeoutMs(20_000)

    private val exo: ExoPlayer = ExoPlayer.Builder(context)
        .setRenderersFactory(DefaultRenderersFactory(context).setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON))
        .setMediaSourceFactory(DefaultMediaSourceFactory(http))
        // A bigger buffer than a phone's: 8K files are 100+ Mbit/s and Wi-Fi stalls are what break immersion.
        .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(15_000, 60_000, 2_500, 5_000).build())
        .build().apply {
            addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying }
                override fun onPlaybackStateChanged(state: Int) {
                    loading = state == Player.STATE_BUFFERING
                    if (state == Player.STATE_READY) durationMs = duration.coerceAtLeast(0)
                    if (state == Player.STATE_ENDED) finished()
                }
                override fun onVideoSizeChanged(size: VideoSize) { scene.videoWidth = size.width; scene.videoHeight = size.height }
                override fun onPlayerError(e: PlaybackException) {
                    error = when (e.errorCode) {
                        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
                        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ->
                            "This headset can't decode this version. Pick a smaller quality, or make a Quest copy from Downloads."
                        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> "The server refused the video (the link may have expired)"
                        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                            "Lost the connection to the server"
                        else -> "Playback stopped: ${e.errorCodeName}"
                    }
                    Log.w(TAG, "playback error ${e.errorCodeName}")
                    report(playedWell = false, note = e.errorCodeName)
                }
            })
            addAnalyticsListener(object : AnalyticsListener {
                override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoder: String, initializedTimestampMs: Long, initializationDurationMs: Long) { decoderName = decoder }
                override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) { dropped += droppedFrames }
                override fun onVideoInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) {}
            })
        }

    fun setSurface(s: Surface) { surface = s; exo.setVideoSurface(s) }

    /** Plays the copy in the owner's Jellyfin library, resuming where they stopped. */
    fun playLibrary(e: Experience, fromStart: Boolean = false) {
        val itemId = e.jellyfinItemId ?: return
        begin(e, Source.LIBRARY)
        scope.launch {
            val gateway = model.jellyfin.vrGateway()
            val auth = gateway.authorization() ?: run { fail("Sign in to Jellyfin first"); return@launch }
            val start = if (fromStart) 0L else model.local.resumeMs(e.id) ?: 0L
            val profile = QuestDeviceProfile.build(QuestDecoders.video, QuestDecoders.audio)
            val body = JellyfinVrPlayback.playbackInfoBody(profile, start, model.settings.allowServerTranscode)
            val uid = gateway.userId ?: run { fail("Sign in to Jellyfin first"); return@launch }
            val reply = withContext(Dispatchers.IO) { gateway.call("POST", "/Items/$itemId/PlaybackInfo?UserId=$uid", body) }
                ?: run { fail("Couldn't reach Jellyfin"); return@launch }
            when (val c = JellyfinVrPlayback.choose(gateway.base, itemId, reply, auth, model.settings.allowServerTranscode)) {
                is PlaybackChoice.Refused -> fail(c.reason)
                is PlaybackChoice.Play -> {
                    stream = c.stream
                    sourceDetail = c.stream.method.label + (c.stream.transcodeReasons.takeIf { it.isNotEmpty() }?.let { " (${it.joinToString()})" } ?: "")
                    load(c.stream.url, c.stream.headers, start, c.stream.url.contains(".m3u8"))
                    startReporting(c.stream)
                }
            }
        }
    }

    /** Streams from the provider directly (not the library copy). */
    fun playResolved(e: Experience, media: ResolvedMedia, src: Source) {
        begin(e, src)
        sourceDetail = media.variant?.label
        load(media.url, media.headers, if (src == Source.PREVIEW) 0L else model.local.resumeMs(e.id) ?: 0L,
            media.url.substringBefore('?').endsWith(".m3u8"), media.format)
    }

    private fun begin(e: Experience, src: Source) {
        stop(report = true)
        current = e; source = src; error = null; loading = true; dropped = 0; decoderName = ""
        scene.videoWidth = 0; scene.videoHeight = 0
        applyFormat(e, null)
        scene.mode = Scene.Mode.VIDEO
        scene.controlsVisible = false
        scene.recenterRequested = true
    }

    private fun load(url: String, headers: Map<String, String>, startMs: Long, hls: Boolean, providerFormat: VideoFormat? = null) {
        if (providerFormat != null) current?.let { applyFormat(it, providerFormat) }
        http.setDefaultRequestProperties(headers)
        val item = MediaItem.Builder().setUri(url).apply { if (hls) setMimeType(MimeTypes.APPLICATION_M3U8) }.build()
        surface?.let { exo.setVideoSurface(it) }
        exo.setMediaItem(item, startMs)
        exo.prepare()
        exo.playWhenReady = true
        startStats()
    }

    /** Works out the format: the viewer's own choice for this experience, else the evidence (never the frame's shape). */
    private fun applyFormat(e: Experience, fromSource: VideoFormat?) {
        val f = FormatResolver.resolve(provider = fromSource ?: e.format, manual = model.local.override(e.id))
        format = f
        scene.format = f
        scene.zoom = model.local.override(e.id)?.zoom ?: 1f
    }

    /** The viewer's choice, kept for next time. Null fields keep what the evidence said. */
    fun override(o: FormatOverride?) {
        val e = current ?: return
        model.local.setOverride(e.id, o)
        applyFormat(e, null)
    }

    fun togglePause() { if (exo.isPlaying) exo.pause() else exo.play() }
    fun pause() { exo.pause() }
    fun seekBy(ms: Long) { exo.seekTo((exo.currentPosition + ms).coerceIn(0, exo.duration.takeIf { it > 0 } ?: Long.MAX_VALUE)) }
    fun seekTo(ms: Long) { exo.seekTo(ms.coerceAtLeast(0)) }

    private fun fail(reason: String) { loading = false; error = reason }

    private fun finished() {
        current?.let { model.local.recordWatch(it, exo.duration, exo.duration) }
        report(playedWell = dropped < 60)
    }

    private var stats: Job? = null
    private fun startStats() {
        stats?.cancel()
        stats = scope.launch {
            while (isActive) {
                positionMs = exo.currentPosition
                durationMs = exo.duration.coerceAtLeast(0)
                val v = exo.videoFormat
                val rendered = exo.videoDecoderCounters?.renderedOutputBufferCount ?: 0
                diagnostics = Diagnostics(
                    method = when (source) { Source.LIBRARY -> stream?.method?.label ?: "Jellyfin"; Source.PROVIDER -> "Direct from provider"; Source.PREVIEW -> "Preview"; null -> "" },
                    resolution = v?.let { "${it.width}×${it.height}" } ?: "",
                    codec = listOfNotNull(v?.sampleMimeType?.substringAfter('/'), v?.codecs).joinToString(" "),
                    decoder = decoderName,
                    bitrate = (v?.bitrate?.takeIf { it > 0 } ?: stream?.bitrateKbps?.times(1000))?.let { "${it / 1_000_000} Mbit/s" } ?: "",
                    fps = v?.frameRate?.takeIf { it > 0 }?.let { "%.2f".format(it) } ?: "",
                    dropped = dropped, rendered = rendered, buffering = exo.playbackState == Player.STATE_BUFFERING,
                    bufferedSec = ((exo.bufferedPosition - exo.currentPosition) / 1000).toInt().coerceAtLeast(0),
                    renderFps = scene.renderFps.toInt()
                )
                current?.let { if (exo.currentPosition > 0) model.local.recordWatch(it, exo.currentPosition, exo.duration.takeIf { d -> d > 0 }) }
                delay(1000)
            }
        }
    }

    private fun startReporting(s: JellyfinStream) {
        reporter?.cancel()
        val gateway = model.jellyfin.vrGateway()
        reporter = scope.launch {
            withContext(Dispatchers.IO) { gateway.call("POST", "/Sessions/Playing", JellyfinVrPlayback.report(s, exo.currentPosition, false)) }
            while (isActive) {
                delay(10_000)
                val body = JellyfinVrPlayback.report(s, exo.currentPosition, !exo.isPlaying)
                withContext(Dispatchers.IO) { gateway.call("POST", "/Sessions/Playing/Progress", body) }
            }
        }
    }

    /** Tells the server how this playback went, measured from the decoder (for "plays well on Quest" on the TV). */
    private fun report(playedWell: Boolean, note: String? = null) {
        val e = current ?: return
        val client = model.acquisition ?: return
        val rendered = exo.videoDecoderCounters?.renderedOutputBufferCount ?: 0
        if (rendered < 120 && playedWell) return   // too short to say anything
        val r = CompatReport(e.id, sourceDetail, decoderName, playedWell && dropped * 50 < rendered.coerceAtLeast(1), dropped, rendered, note)
        scope.launch(Dispatchers.IO) { client.reportCompat(r) }
    }

    /** Stops playback and goes back to the menu. */
    fun stop(report: Boolean = true) {
        val e = current
        if (e != null && report) {
            if (exo.currentPosition > 0) model.local.recordWatch(e, exo.currentPosition, exo.duration.takeIf { it > 0 })
            report(playedWell = true)
        }
        stream?.let { s ->
            val body = JellyfinVrPlayback.report(s, exo.currentPosition, true)
            val gateway = model.jellyfin.vrGateway()
            scope.launch(Dispatchers.IO) { gateway.call("POST", "/Sessions/Playing/Stopped", body) }
        }
        reporter?.cancel(); stats?.cancel()
        stream = null
        exo.stop(); exo.clearMediaItems()
        current = null; source = null; sourceDetail = null; playing = false
        scene.mode = Scene.Mode.MENU
        scene.format = null
        scene.recenterRequested = true
    }

    fun release() { stop(); exo.release() }

    val isActive: Boolean get() = current != null

    private companion object { const val TAG = "VrPlayer"; @Suppress("unused") const val UNSET = C.TIME_UNSET }
}
