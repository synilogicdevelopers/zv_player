package com.synilogic.zv_player

import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.WindowManager
import androidx.annotation.OptIn
import androidx.annotation.RequiresApi
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

/**
 * One playback session backed by ExoPlayer (AndroidX Media3).
 *
 * Owns the player, its channels and its event stream. Views attach and detach;
 * the player outlives them. Everything Flutter learns arrives as an event -
 * Flutter never polls this class for state.
 */
@OptIn(UnstableApi::class)
class ZvPlayerInstance(
    private val context: Context,
    messenger: BinaryMessenger,
    private val playerId: Int,
    private val activityProvider: () -> Activity?,
    /**
     * Told when this player has just asked the system for PiP, so the plugin
     * can start watching for the window being closed again.
     */
    private val onPictureInPictureEntered: () -> Unit = {}
) : MethodChannel.MethodCallHandler, EventChannel.StreamHandler, Player.Listener {

    private val methodChannel = MethodChannel(messenger, "zv_player/player_$playerId")
    private val eventChannel = EventChannel(messenger, "zv_player/events_$playerId")
    private val mainHandler = Handler(Looper.getMainLooper())

    private var eventSink: EventChannel.EventSink? = null
    private var attachedView: PlayerView? = null
    private var activity: Activity? = activityProvider()
    private var appliedSecureFlag = false
    private var lastReportedStatus: String? = null
    private var unmutedVolume: Float = 1f

    /** Applied to every view this player attaches to, so fit survives rebuilds. */
    private var resizeMode: Int = AspectRatioFrameLayout.RESIZE_MODE_FIT

    /** Ids are `groupIndex:trackIndex`, stable for as long as the tracks are. */
    private var trackIndex: Map<String, Pair<Tracks.Group, Int>> = emptyMap()

    private val player: ExoPlayer by lazy { buildPlayer() }

    private var tickerRunning = false

    private val positionTicker = object : Runnable {
        override fun run() {
            if (!tickerRunning) return
            if (player.isPlaying || player.isLoading) {
                emitPosition()
            }
            mainHandler.postDelayed(this, POSITION_INTERVAL_MS)
        }
    }

    init {
        methodChannel.setMethodCallHandler(this)
        eventChannel.setStreamHandler(this)
        // The ticker deliberately does NOT start here. It touches `player`,
        // and `player` is lazy - so starting it at construction built an
        // ExoPlayer on the main thread half a second later, in the middle of
        // the navigation transition. It starts when media is actually loaded.
    }

    private fun startTicker() {
        if (tickerRunning) return
        tickerRunning = true
        mainHandler.postDelayed(positionTicker, POSITION_INTERVAL_MS)
    }

    private fun stopTicker() {
        tickerRunning = false
        mainHandler.removeCallbacks(positionTicker)
    }

    private fun buildPlayer(): ExoPlayer {
        val dataSourceFactory = DefaultDataSource.Factory(context, httpDataSourceFactory)

        return ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .build()
            .also { exo ->
                // Handing audio focus to the platform is what makes calls,
                // alarms and other apps behave correctly without custom code.
                exo.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                        .build(),
                    /* handleAudioFocus = */ true
                )
                // Pause when headphones are unplugged, as viewers expect.
                exo.setHandleAudioBecomingNoisy(true)
                exo.addListener(this)
            }
    }

    // Created eagerly, not inside the lazy player: open() applies a source's
    // headers before the player is first touched, and a factory that did not
    // exist yet silently dropped them (an AES-128 key request then went out
    // without the user's token and failed with 401).
    private val httpDataSourceFactory: DefaultHttpDataSource.Factory =
        DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(CONNECT_TIMEOUT_MS)
            .setReadTimeoutMs(READ_TIMEOUT_MS)

    // --- View attachment -----------------------------------------------------

    fun createView(): PlayerView {
        val view = PlayerView(context).apply {
            useController = false
            // Never a stretching mode: FIT letterboxes, ZOOM crops. The chosen
            // mode is re-applied here so a new view inherits it.
            resizeMode = this@ZvPlayerInstance.resizeMode
            setShutterBackgroundColor(Color.BLACK)
            // Captions are drawn by Flutter (movable, above the controls);
            // cues arrive through onCues below.
            subtitleView?.visibility = android.view.View.GONE
        }
        view.player = player
        attachedView = view
        // Keep the PiP source rect current as the view moves (mini card,
        // fullscreen), so an auto-entered PiP morphs from the right place.
        view.addOnLayoutChangeListener { v, l, t, r, b, ol, ot, or, ob ->
            if (attachedView === v && (l != ol || t != ot || r != or || b != ob)) {
                refreshPictureInPictureActions()
            }
        }
        return view
    }

    /**
     * Detaches [view], or the current view when null.
     *
     * The identity check matters: during a rebuild the replacement view can
     * attach before the old one is disposed, and an unconditional detach would
     * then blank the new surface while playback continued behind it.
     */
    fun detachView(view: PlayerView? = null) {
        if (view != null && attachedView !== view) return
        attachedView?.player = null
        attachedView = null
    }

    fun attachActivity(activity: Activity?) {
        this.activity = activity
    }

    // --- Method channel ------------------------------------------------------

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "load" -> {
                load(call)
                result.success(null)
            }

            "play" -> {
                player.play()
                result.success(null)
            }

            "pause" -> {
                player.pause()
                result.success(null)
            }

            "seekTo" -> {
                val positionMs = (call.argument<Number>("positionMs") ?: 0).toLong()
                player.seekTo(positionMs)
                emitPosition()
                result.success(null)
            }

            "setSpeed" -> {
                val speed = (call.argument<Number>("speed") ?: 1.0).toFloat()
                player.playbackParameters = PlaybackParameters(speed)
                result.success(null)
            }

            "setVolume" -> {
                val volume = (call.argument<Number>("volume") ?: 1.0).toFloat()
                player.volume = volume.coerceIn(0f, 1f)
                if (player.volume > 0f) unmutedVolume = player.volume
                emitVolume()
                result.success(null)
            }

            "setMuted" -> {
                val muted = call.argument<Boolean>("muted") ?: false
                if (muted && player.volume > 0f) unmutedVolume = player.volume
                player.volume = if (muted) 0f else unmutedVolume
                emitVolume()
                result.success(null)
            }

            "selectVideoTrack" -> {
                selectTrack(C.TRACK_TYPE_VIDEO, call.argument<String>("trackId"))
                result.success(null)
            }

            "selectAudioTrack" -> {
                selectTrack(C.TRACK_TYPE_AUDIO, call.argument<String>("trackId"))
                result.success(null)
            }

            "selectSubtitleTrack" -> {
                selectTrack(C.TRACK_TYPE_TEXT, call.argument<String>("trackId"))
                result.success(null)
            }

            "enterPictureInPicture" -> result.success(enterPictureInPicture())

            "setAutoPictureInPicture" -> {
                setAutoPictureInPicture(call.argument<Boolean>("enabled") ?: false)
                result.success(null)
            }

            "setVideoFit" -> {
                // ZOOM crops the overflow while preserving the aspect ratio;
                // FIT letterboxes; FILL stretches, and is only ever used when
                // the viewer picks "Stretch" themselves.
                resizeMode = when (call.argument<String>("fit")) {
                    "fill" -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    "stretch" -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
                attachedView?.resizeMode = resizeMode
                result.success(null)
            }

            "setSecureSurface" -> {
                setSecureSurface(call.argument<Boolean>("secure") ?: false)
                result.success(null)
            }

            else -> result.notImplemented()
        }
    }

    private fun load(call: MethodCall) {
        val uri = call.argument<String>("uri").orEmpty()
        if (uri.isBlank()) {
            emitError("source_unavailable", "Empty media URI", null, false)
            return
        }

        // DRM is an extension point, not a feature. Refuse clearly rather than
        // playing protected content unprotected or failing silently.
        val drm = call.argument<Map<String, Any?>>("drm")
        val scheme = drm?.get("scheme") as? String
        if (drm != null && scheme != null && scheme != "none") {
            emitError(
                "drm_unsupported",
                "DRM scheme '$scheme' is not implemented in ZV Player",
                null,
                false
            )
            return
        }

        // Always applied: an empty map clears the previous source's headers, so
        // one title's credentials never ride along with the next title.
        val headers = (call.argument<Map<String, String>>("headers") ?: emptyMap())
        httpDataSourceFactory.setDefaultRequestProperties(headers)

        val type = call.argument<String>("type").orEmpty()
        val builder = MediaItem.Builder().setUri(Uri.parse(uri))
        when (type) {
            "hls" -> builder.setMimeType(MimeTypes.APPLICATION_M3U8)
            "dash" -> builder.setMimeType(MimeTypes.APPLICATION_MPD)
        }

        // Side-loaded subtitle files join the same text-track list as any
        // in-manifest tracks, so the UI treats them identically.
        val externalSubtitles = call.argument<List<Map<String, Any?>>>("externalSubtitles")
        if (!externalSubtitles.isNullOrEmpty()) {
            builder.setSubtitleConfigurations(
                externalSubtitles.mapNotNull { subtitle ->
                    val subtitleUri = subtitle["uri"] as? String ?: return@mapNotNull null
                    MediaItem.SubtitleConfiguration.Builder(Uri.parse(subtitleUri))
                        .setMimeType(mimeTypeForSubtitle(subtitle["format"] as? String, subtitleUri))
                        .setLanguage(subtitle["language"] as? String)
                        .setLabel(subtitle["label"] as? String)
                        .setSelectionFlags(
                            if (subtitle["isDefault"] == true) C.SELECTION_FLAG_DEFAULT else 0
                        )
                        .build()
                }
            )
        }

        val startPositionMs = (call.argument<Number>("startPositionMs") ?: 0).toLong()
        val autoPlay = call.argument<Boolean>("autoPlay") ?: true

        applyPreferredLanguages(
            call.argument<String>("preferredAudioLanguage"),
            call.argument<String>("preferredSubtitleLanguage")
        )

        player.setMediaItem(builder.build(), startPositionMs)
        player.playWhenReady = autoPlay
        player.prepare()
        emitStatus("loading")
        startTicker()
    }

    private fun applyPreferredLanguages(audio: String?, text: String?) {
        var parameters = player.trackSelectionParameters.buildUpon()
        if (!audio.isNullOrBlank()) {
            parameters = parameters.setPreferredAudioLanguage(audio)
        }
        if (!text.isNullOrBlank()) {
            parameters = parameters.setPreferredTextLanguage(text)
        }
        player.trackSelectionParameters = parameters.build()
    }

    private fun mimeTypeForSubtitle(format: String?, uri: String): String {
        return when (format?.lowercase()) {
            "vtt", "webvtt" -> MimeTypes.TEXT_VTT
            "srt", "subrip" -> MimeTypes.APPLICATION_SUBRIP
            "ttml", "dfxp" -> MimeTypes.APPLICATION_TTML
            else -> when {
                uri.endsWith(".vtt", true) -> MimeTypes.TEXT_VTT
                uri.endsWith(".ttml", true) || uri.endsWith(".dfxp", true) -> MimeTypes.APPLICATION_TTML
                else -> MimeTypes.APPLICATION_SUBRIP
            }
        }
    }

    /**
     * Applies a track override, or restores automatic selection when [trackId]
     * is null. For text, null means "off" rather than "automatic": viewers
     * expect subtitles they turned off to stay off.
     */
    private fun selectTrack(trackType: Int, trackId: String?) {
        var parameters = player.trackSelectionParameters.buildUpon()

        if (trackId == null) {
            parameters = parameters.clearOverridesOfType(trackType)
            if (trackType == C.TRACK_TYPE_TEXT) {
                parameters = parameters.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            }
            player.trackSelectionParameters = parameters.build()
            return
        }

        val entry = trackIndex[trackId] ?: return
        parameters = parameters
            .setTrackTypeDisabled(trackType, false)
            .setOverrideForType(
                TrackSelectionOverride(entry.first.mediaTrackGroup, listOf(entry.second))
            )
        player.trackSelectionParameters = parameters.build()
    }

    // --- Picture-in-picture controls -----------------------------------------
    //
    // The system draws PiP buttons from RemoteActions; each fires a broadcast
    // back to this player. The action string carries the player id so two
    // players never drive each other.

    private val pipControlAction = "${context.packageName}.zv_player.PIP_CONTROL.$playerId"
    private var pipReceiverRegistered = false
    private var inPictureInPicture = false

    /**
     * Leaving the app (Home, gesture, app switch) while this player plays
     * slides it into PiP, the way YouTube does - instead of needing the PiP
     * button. Android 12+ does it natively via setAutoEnterEnabled; older
     * versions go through [onUserLeaveHint].
     */
    private var autoPip = false

    /** Whether this instance last told the Activity to auto-enter. */
    private var autoEnterApplied = false

    fun wantsAutoPictureInPicture(): Boolean = autoPip && player.isPlaying && !inPictureInPicture

    private fun setAutoPictureInPicture(enabled: Boolean) {
        autoPip = enabled
        refreshPictureInPictureActions()
    }

    /** Pre-Android 12 fallback, called by the plugin when the user leaves. */
    fun onUserLeaveHint() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return
        if (wantsAutoPictureInPicture()) enterPictureInPicture()
    }

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(receiverContext: Context?, intent: Intent?) {
            if (intent?.action != pipControlAction) return
            when (intent.getIntExtra(EXTRA_PIP_CONTROL, -1)) {
                PIP_PLAY_PAUSE -> if (player.isPlaying) player.pause() else player.play()
                PIP_REWIND -> player.seekTo((player.currentPosition - PIP_SEEK_MS).coerceAtLeast(0L))
                PIP_FORWARD -> {
                    val target = player.currentPosition + PIP_SEEK_MS
                    val duration = player.duration
                    player.seekTo(if (duration != C.TIME_UNSET) target.coerceAtMost(duration) else target)
                }
            }
            emitPosition()
        }
    }

    private fun registerPipReceiver() {
        if (pipReceiverRegistered) return
        val filter = IntentFilter(pipControlAction)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(pipReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(pipReceiver, filter)
        }
        pipReceiverRegistered = true
    }

    private fun unregisterPipReceiver() {
        if (!pipReceiverRegistered) return
        try {
            context.unregisterReceiver(pipReceiver)
        } catch (_: IllegalArgumentException) {
            // Already gone; nothing to undo.
        }
        pipReceiverRegistered = false
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun pipAction(control: Int, iconRes: Int, title: String): RemoteAction {
        val intent = Intent(pipControlAction)
            .setPackage(context.packageName)
            .putExtra(EXTRA_PIP_CONTROL, control)
        val pending = PendingIntent.getBroadcast(
            context,
            playerId * 10 + control,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return RemoteAction(Icon.createWithResource(context, iconRes), title, title, pending)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun pictureInPictureParams(): PictureInPictureParams {
        val size = player.videoSize
        val width = if (size.width > 0) size.width else 16
        val height = if (size.height > 0) size.height else 9
        val playing = player.isPlaying
        val actions = listOf(
            pipAction(PIP_REWIND, android.R.drawable.ic_media_rew, "Back 10 seconds"),
            pipAction(
                PIP_PLAY_PAUSE,
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (playing) "Pause" else "Play"
            ),
            pipAction(PIP_FORWARD, android.R.drawable.ic_media_ff, "Forward 10 seconds")
        )
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(clampedPipAspect(width, height))
            .setActions(actions)
        // Morph from where the video is on screen instead of shrinking the
        // whole window: this is what makes the enter/exit animation smooth.
        videoBoundsOnScreen()?.let { builder.setSourceRectHint(it) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Video: no cross-fade resize, the frame is simply scaled.
            builder.setSeamlessResizeEnabled(false)
            val auto = autoPip && playing
            builder.setAutoEnterEnabled(auto)
            autoEnterApplied = auto
        }
        return builder.build()
    }

    /** The visible video area in window coordinates, or null if unknown. */
    private fun videoBoundsOnScreen(): android.graphics.Rect? {
        val view = attachedView ?: return null
        if (!view.isAttachedToWindow) return null
        val rect = android.graphics.Rect()
        if (!view.getGlobalVisibleRect(rect) || rect.width() < 16 || rect.height() < 16) return null
        val size = player.videoSize
        if (size.width <= 0 || size.height <= 0) return rect
        // Fit the picture inside the view (it letterboxes), so the hint has
        // the PiP window's shape - Android ignores a hint of another shape.
        val aspect = clampedPipAspect(size.width, size.height).toFloat()
        val w = rect.width(); val h = rect.height()
        return if (w.toFloat() / h > aspect) {
            val fw = (h * aspect).toInt(); val l = rect.left + (w - fw) / 2
            android.graphics.Rect(l, rect.top, l + fw, rect.bottom)
        } else {
            val fh = (w / aspect).toInt(); val t = rect.top + (h - fh) / 2
            android.graphics.Rect(rect.left, t, rect.right, t + fh)
        }
    }

    /**
     * Android rejects PiP outside 0.418..2.39 (1:2.39 to 2.39:1) with an
     * IllegalArgumentException - so scope films such as Tears of Steel
     * (2.4:1) could not enter PiP at all. Clamp; the video letterboxes.
     */
    private fun clampedPipAspect(width: Int, height: Int): Rational {
        val ratio = width.toDouble() / height.toDouble()
        return when {
            ratio > 2.39 -> Rational(239, 100)
            ratio < 1 / 2.39 -> Rational(100, 239)
            else -> Rational(width, height)
        }
    }

    /** Keeps the PiP play/pause button in step with the player. */
    private fun refreshPictureInPictureActions() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        // Outside PiP the params only matter for auto-enter: set them while it
        // is wanted, and once more to switch it off again.
        if (!inPictureInPicture && !autoPip && !autoEnterApplied) return
        val currentActivity = activity ?: activityProvider() ?: return
        try {
            currentActivity.setPictureInPictureParams(pictureInPictureParams())
        } catch (_: Exception) {
            // The window may already be closing; the next change will retry.
        }
    }

    private fun enterPictureInPicture(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val currentActivity = activity ?: activityProvider() ?: return false
        if (!currentActivity.packageManager.hasSystemFeature(
                android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE
            )
        ) {
            return false
        }
        return try {
            registerPipReceiver()
            val entered = currentActivity.enterPictureInPictureMode(pictureInPictureParams())
            if (entered) {
                inPictureInPicture = true
                onPictureInPictureEntered()
            } else {
                unregisterPipReceiver()
            }
            entered
        } catch (error: Exception) {
            // A device can refuse PiP outright; report that rather than crashing.
            false
        }
    }

    fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        inPictureInPicture = isInPictureInPictureMode
        // Auto-entered PiP never passes through enterPictureInPicture(), so
        // the buttons' receiver is registered here as well.
        if (isInPictureInPictureMode) registerPipReceiver() else unregisterPipReceiver()
        emit(mapOf("event" to "pip", "isInPip" to isInPictureInPictureMode))
    }

    private fun setSecureSurface(secure: Boolean) {
        val window = (activity ?: activityProvider())?.window ?: return
        mainHandler.post {
            if (secure) {
                window.setFlags(
                    WindowManager.LayoutParams.FLAG_SECURE,
                    WindowManager.LayoutParams.FLAG_SECURE
                )
                appliedSecureFlag = true
            } else if (appliedSecureFlag) {
                // Only clear what this player set, so app-level protection on
                // other screens is left exactly as the app configured it.
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                appliedSecureFlag = false
            }
        }
    }

    // --- Player.Listener -----------------------------------------------------

    override fun onPlaybackStateChanged(playbackState: Int) {
        when (playbackState) {
            Player.STATE_IDLE -> emitStatus("idle")
            Player.STATE_BUFFERING -> emitStatus("buffering")
            Player.STATE_READY -> {
                emitStatus(if (player.isPlaying) "playing" else "ready")
                emitPosition()
            }
            Player.STATE_ENDED -> {
                emitStatus("completed")
                emit(mapOf("event" to "completed"))
            }
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        refreshPictureInPictureActions()
        if (isPlaying) {
            emitStatus("playing")
        } else if (player.playbackState == Player.STATE_READY) {
            emitStatus("paused")
        }
    }

    override fun onTracksChanged(tracks: Tracks) {
        val index = mutableMapOf<String, Pair<Tracks.Group, Int>>()
        val video = mutableListOf<Map<String, Any?>>()
        val audio = mutableListOf<Map<String, Any?>>()
        val text = mutableListOf<Map<String, Any?>>()

        tracks.groups.forEachIndexed { groupIndex, group ->
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val format = group.getTrackFormat(i)
                val id = "$groupIndex:$i"
                index[id] = group to i
                val selected = group.isTrackSelected(i)

                when (group.type) {
                    C.TRACK_TYPE_VIDEO -> video.add(
                        mapOf(
                            "id" to id,
                            "label" to labelForVideo(format),
                            "width" to format.width.takeIf { it != Format.NO_VALUE },
                            "height" to format.height.takeIf { it != Format.NO_VALUE },
                            "bitrate" to format.bitrate.takeIf { it != Format.NO_VALUE },
                            "codec" to format.codecs,
                            // Media3 reports frame rate only when the media
                            // declares it; NO_VALUE stays absent rather than
                            // becoming a guess.
                            "frameRate" to format.frameRate.takeIf {
                                it != Format.NO_VALUE.toFloat() && it > 0f
                            },
                            "isSelected" to selected
                        )
                    )

                    C.TRACK_TYPE_AUDIO -> audio.add(
                        mapOf(
                            "id" to id,
                            "language" to (format.language ?: ""),
                            "label" to (format.label ?: format.language ?: "Audio"),
                            "codec" to format.codecs,
                            "channels" to format.channelCount.takeIf { it != Format.NO_VALUE },
                            "bitrate" to format.bitrate.takeIf { it != Format.NO_VALUE },
                            "isSelected" to selected
                        )
                    )

                    C.TRACK_TYPE_TEXT -> text.add(
                        mapOf(
                            "id" to id,
                            "language" to (format.language ?: ""),
                            "label" to (format.label ?: format.language ?: "Subtitle"),
                            "format" to format.sampleMimeType,
                            "isExternal" to false,
                            // Selection flags as the media declares them, so
                            // forced narrative subtitles can be told apart
                            // from ordinary ones.
                            "isForced" to
                                ((format.selectionFlags and C.SELECTION_FLAG_FORCED) != 0),
                            "isDefault" to
                                ((format.selectionFlags and C.SELECTION_FLAG_DEFAULT) != 0),
                            "isSelected" to selected
                        )
                    )
                }
            }
        }

        trackIndex = index
        emit(
            mapOf(
                "event" to "tracks",
                "video" to video,
                "audio" to audio,
                "text" to text
            )
        )
    }

    private fun labelForVideo(format: Format): String {
        val height = format.height
        if (height == Format.NO_VALUE) return format.label ?: "Track"
        return when {
            height >= 2160 -> "4K"
            height >= 1440 -> "1440p"
            height >= 1080 -> "1080p"
            height >= 720 -> "720p"
            height >= 480 -> "480p"
            height >= 360 -> "360p"
            else -> "240p"
        }
    }

    override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) {
        val text = cueGroup.cues.mapNotNull { it.text?.toString()?.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        emit(mapOf("event" to "cues", "text" to text))
    }

    override fun onVideoSizeChanged(videoSize: VideoSize) {
        emit(
            mapOf(
                "event" to "videoSize",
                "width" to videoSize.width,
                "height" to videoSize.height
            )
        )
    }

    override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
        emit(mapOf("event" to "speed", "speed" to playbackParameters.speed.toDouble()))
    }

    override fun onVolumeChanged(volume: Float) {
        emitVolume()
    }

    override fun onPlayerError(error: PlaybackException) {
        val code = error.errorCodeName
        emitError(
            code = code,
            message = error.message ?: "Playback failed",
            detail = error.cause?.toString(),
            recoverable = isRecoverable(error.errorCode)
        )
    }

    /** Transient transport failures are worth a bounded retry; format and DRM failures are not. */
    private fun isRecoverable(errorCode: Int): Boolean = when (errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
        PlaybackException.ERROR_CODE_TIMEOUT -> true
        else -> false
    }

    // --- Events --------------------------------------------------------------

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        eventSink = events
    }

    override fun onCancel(arguments: Any?) {
        eventSink = null
    }

    private fun emit(payload: Map<String, Any?>) {
        mainHandler.post { eventSink?.success(payload) }
    }

    private fun emitStatus(status: String) {
        if (status == lastReportedStatus) return
        lastReportedStatus = status
        emit(mapOf("event" to "status", "status" to status))
    }

    private fun emitPosition() {
        val duration = player.duration
        emit(
            mapOf(
                "event" to "position",
                "positionMs" to player.currentPosition,
                "bufferedMs" to player.bufferedPosition,
                "durationMs" to if (duration == C.TIME_UNSET) 0L else duration
            )
        )
    }

    private fun emitVolume() {
        emit(
            mapOf(
                "event" to "volume",
                "volume" to player.volume.toDouble(),
                "muted" to (player.volume == 0f)
            )
        )
    }

    private fun emitError(code: String, message: String, detail: String?, recoverable: Boolean) {
        emit(
            mapOf(
                "event" to "error",
                "code" to code,
                "message" to message,
                "detail" to detail,
                "recoverable" to recoverable
            )
        )
    }

    fun dispose() {
        // A closed player must never pull the app into PiP.
        if (autoPip || autoEnterApplied) {
            autoPip = false
            refreshPictureInPictureActions()
        }
        stopTicker()
        unregisterPipReceiver()
        setSecureSurface(false)
        detachView()
        player.removeListener(this)
        player.release()
        methodChannel.setMethodCallHandler(null)
        eventChannel.setStreamHandler(null)
        eventSink = null
    }

    private companion object {
        const val POSITION_INTERVAL_MS = 500L
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 15_000
        const val EXTRA_PIP_CONTROL = "zv_pip_control"
        const val PIP_REWIND = 1
        const val PIP_PLAY_PAUSE = 2
        const val PIP_FORWARD = 3
        const val PIP_SEEK_MS = 10_000L
    }
}
