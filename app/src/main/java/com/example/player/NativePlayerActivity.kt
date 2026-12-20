package com.example.player

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Rational
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.SeekBar
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.ui.AspectRatioFrameLayout
import com.example.R
import com.example.databinding.ActivityNativePlayerBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(UnstableApi::class)
class NativePlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityNativePlayerBinding
    private lateinit var positionStore: PlaybackPositionStore
    private lateinit var audioManager: AudioManager

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null

    private var currentMediaUri: Uri? = null
    private var currentMediaTitle: String = ""
    private var currentArtworkUri: Uri? = null
    private var pendingSubtitleConfig: MediaItem.SubtitleConfiguration? = null
    private var networkRetryCount: Int = 0
    private var isFullscreen: Boolean = false
    private var isSeeking: Boolean = false
    private var aspectModeIndex: Int = 0

    private val handler = Handler(Looper.getMainLooper())
    private val hideControlsRunnable = Runnable { setControlsVisible(false) }
    private val hideHudRunnable = Runnable { binding.tvGestureHud.isVisible = false }
    private val retryPlaybackRunnable = Runnable { mediaController?.prepare(); mediaController?.play() }

    private val progressUpdater = object : Runnable {
        override fun run() {
            updateProgressUi()
            savePositionPeriodically()
            handler.postDelayed(this, 500L)
        }
    }

    private var lastPositionSaveMs = 0L

    private val pickMediaLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val title = queryDisplayName(uri) ?: uri.lastPathSegment ?: "Local Media"
        loadAndPlay(uri, title, artworkUri = null)
    }

    private val pickSubtitleLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val name = queryDisplayName(uri) ?: "Subtitle"
        val subMime = MediaFormatHelper.inferSubtitleMimeType(name)
        val config = MediaItem.SubtitleConfiguration.Builder(uri)
            .setMimeType(subMime)
            .setLabel(name)
            .setSelectionFlags(androidx.media3.common.C.SELECTION_FLAG_DEFAULT)
            .build()
        pendingSubtitleConfig = config
        val currentUri = currentMediaUri
        if (currentUri != null) {
            val pos = mediaController?.currentPosition ?: 0L
            loadAndPlay(currentUri, currentMediaTitle, currentArtworkUri, resumeAtMs = pos)
        }
        Snackbar.make(binding.root, getString(R.string.player_subtitle_loaded, name), Snackbar.LENGTH_SHORT).show()
    }

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val player = mediaController ?: return
            when (intent?.action) {
                ACTION_PIP_PLAY_PAUSE -> {
                    if (player.isPlaying) player.pause() else player.play()
                    updatePipParams()
                }
            }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            binding.btnPlayPause.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
            if (!isPlaying) saveCurrentPositionNow()
            updatePipParams()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            binding.bufferingSpinner.isVisible = playbackState == Player.STATE_BUFFERING
            if (playbackState == Player.STATE_READY) {
                networkRetryCount = 0
                binding.playerErrorState.isVisible = false
            }
            if (playbackState == Player.STATE_ENDED) {
                saveCurrentPositionNow()
            }
            updateProgressUi()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            mediaItem?.let {
                binding.tvMediaTitle.text = it.mediaMetadata.title ?: currentMediaTitle
                binding.tvMediaSubtitle.text = MediaFormatHelper.extensionOf(it.mediaId).uppercase(Locale.US)
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            updatePipParams()
        }

        override fun onPlayerError(error: PlaybackException) {
            handlePlaybackError(error)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityNativePlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        positionStore = PlaybackPositionStore(applicationContext)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        applyPlayerInsets()
        registerPipReceiver()
        setupControls()
        setupGestures()
        extractLaunchMedia(intent)
        connectMediaSession()
    }

    private fun applyPlayerInsets() {
        val topBaseLeft = binding.topControlsBar.paddingLeft
        val topBaseTop = binding.topControlsBar.paddingTop
        val topBaseRight = binding.topControlsBar.paddingRight
        val bottomBaseLeft = binding.bottomControlsBar.paddingLeft
        val bottomBaseRight = binding.bottomControlsBar.paddingRight
        val bottomBaseBottom = binding.bottomControlsBar.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.controlsOverlay) { _, insets ->
            val safeInsets = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val inPip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode
            binding.topControlsBar.updatePadding(
                left = topBaseLeft + if (inPip) 0 else safeInsets.left,
                top = topBaseTop + if (inPip) 0 else safeInsets.top,
                right = topBaseRight + if (inPip) 0 else safeInsets.right
            )
            binding.bottomControlsBar.updatePadding(
                left = bottomBaseLeft + if (inPip) 0 else safeInsets.left,
                right = bottomBaseRight + if (inPip) 0 else safeInsets.right,
                bottom = bottomBaseBottom + if (inPip) 0 else safeInsets.bottom
            )
            insets
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ViewCompat.requestApplyInsets(binding.controlsOverlay)
        updatePipParams()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractLaunchMedia(intent)
        val uri = currentMediaUri
        if (uri != null && mediaController != null) {
            loadAndPlay(uri, currentMediaTitle, currentArtworkUri)
        }
    }

    private fun extractLaunchMedia(intent: Intent?) {
        val rawUrl = intent?.getStringExtra(EXTRA_MEDIA_URL)
        val uri = rawUrl?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: intent?.data
        if (uri != null) {
            currentMediaUri = uri
            currentMediaTitle = intent?.getStringExtra(EXTRA_MEDIA_TITLE)
                ?.takeIf { it.isNotBlank() }
                ?: queryDisplayName(uri)
                ?: MediaFormatHelper.sanitizeTitle(null, uri.toString())
            currentArtworkUri = intent?.getStringExtra(EXTRA_ARTWORK_URL)
                ?.let { MediaFormatHelper.sanitizeHttpUrl(it) }
                ?.let { Uri.parse(it) }
            binding.playerEmptyState.isVisible = false
            binding.tvMediaTitle.text = currentMediaTitle
            binding.tvMediaSubtitle.text = MediaFormatHelper.extensionOf(uri.toString()).uppercase(Locale.US)
        } else if (mediaController?.currentMediaItem == null) {
            binding.playerEmptyState.isVisible = true
        }
    }

    private fun connectMediaSession() {
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync()
        controllerFuture?.addListener({
            val controller = runCatching { controllerFuture?.get() }.getOrNull() ?: return@addListener
            mediaController = controller
            binding.playerView.player = controller
            controller.addListener(playerListener)
            binding.btnPlayPause.setImageResource(
                if (controller.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
            )

            val launchUri = currentMediaUri
            if (launchUri != null) {
                loadAndPlay(launchUri, currentMediaTitle, currentArtworkUri)
            } else if (controller.currentMediaItem != null) {
                binding.playerEmptyState.isVisible = false
                binding.tvMediaTitle.text = controller.currentMediaItem?.mediaMetadata?.title ?: getString(R.string.player_empty_title)
            }
            handler.post(progressUpdater)
            scheduleHideControls()
        }, MoreExecutors.directExecutor())
    }

    private fun loadAndPlay(
        uri: Uri,
        title: String,
        artworkUri: Uri?,
        resumeAtMs: Long? = null
    ) {
        val controller = mediaController ?: run {
            currentMediaUri = uri
            currentMediaTitle = title
            currentArtworkUri = artworkUri
            return
        }

        currentMediaUri = uri
        currentMediaTitle = title
        currentArtworkUri = artworkUri
        networkRetryCount = 0
        binding.playerEmptyState.isVisible = false
        binding.playerErrorState.isVisible = false
        binding.tvMediaTitle.text = title
        binding.tvMediaSubtitle.text = MediaFormatHelper.extensionOf(uri.toString())
            .ifBlank { contentResolver.getType(uri)?.substringAfter('/').orEmpty() }
            .uppercase(Locale.US)

        val mediaId = uri.toString()
        val mimeType = MediaFormatHelper.inferMimeType(mediaId, contentResolver.getType(uri))
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setArtist("SiteHub")
            .apply { artworkUri?.let { setArtworkUri(it) } }
            .build()

        val itemBuilder = MediaItem.Builder()
            .setMediaId(mediaId)
            .setUri(uri)
            .setMediaMetadata(metadata)
            .apply {
                if (!mimeType.isNullOrBlank()) setMimeType(mimeType)
                pendingSubtitleConfig?.let { setSubtitleConfigurations(listOf(it)) }
            }

        lifecycleScope.launch {
            val savedPos = resumeAtMs ?: withContext(Dispatchers.IO) {
                positionStore.getSavedPosition(mediaId)
            }
            controller.setMediaItem(itemBuilder.build(), savedPos)
            controller.prepare()
            controller.play()
            if (savedPos > 2_000L && resumeAtMs == null) {
                Snackbar.make(
                    binding.root,
                    getString(R.string.player_resumed_position, formatTime(savedPos)),
                    Snackbar.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun setupControls() {
        binding.btnPlayerBack.setOnClickListener { finish() }
        binding.btnEmptyClose.setOnClickListener { finish() }
        binding.btnPickFileTop.setOnClickListener { pickMediaLauncher.launch(MediaFormatHelper.SAF_MEDIA_MIME_TYPES) }
        binding.btnEmptyPickFile.setOnClickListener { pickMediaLauncher.launch(MediaFormatHelper.SAF_MEDIA_MIME_TYPES) }
        binding.btnOpenUrlTop.setOnClickListener {
            PlayerTrackDialogs.showOpenUrlDialog(this) { url ->
                loadAndPlay(Uri.parse(url), MediaFormatHelper.sanitizeTitle(null, url), null)
            }
        }
        binding.btnEmptyOpenUrl.setOnClickListener {
            PlayerTrackDialogs.showOpenUrlDialog(this) { url ->
                loadAndPlay(Uri.parse(url), MediaFormatHelper.sanitizeTitle(null, url), null)
            }
        }
        binding.btnExternalPlayerTop.setOnClickListener { openCurrentInExternalPlayer() }
        binding.btnOpenExternalError.setOnClickListener { openCurrentInExternalPlayer() }

        binding.btnPlayPause.setOnClickListener {
            val p = mediaController ?: return@setOnClickListener
            if (p.isPlaying) p.pause() else p.play()
            scheduleHideControls()
        }
        binding.btnPrev.setOnClickListener {
            val p = mediaController ?: return@setOnClickListener
            if (p.hasPreviousMediaItem()) p.seekToPreviousMediaItem() else p.seekTo(0L)
            scheduleHideControls()
        }
        binding.btnNext.setOnClickListener {
            val p = mediaController ?: return@setOnClickListener
            if (p.hasNextMediaItem()) p.seekToNextMediaItem() else p.seekTo(p.currentPosition + 10_000L)
            scheduleHideControls()
        }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val dur = mediaController?.duration ?: 0L
                if (dur > 0L) {
                    binding.tvPosition.text = formatTime((dur * progress) / 1000L)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isSeeking = true
                handler.removeCallbacks(hideControlsRunnable)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isSeeking = false
                val dur = mediaController?.duration ?: 0L
                val progress = seekBar?.progress ?: 0
                if (dur > 0L) {
                    mediaController?.seekTo((dur * progress) / 1000L)
                }
                scheduleHideControls()
            }
        })

        binding.btnSpeed.setOnClickListener {
            val p = mediaController ?: return@setOnClickListener
            PlayerTrackDialogs.showSpeedDialog(this, p.playbackParameters.speed) { speed ->
                p.setPlaybackSpeed(speed)
                binding.btnSpeed.text = "${speed}x"
            }
        }

        binding.btnTracks.setOnClickListener {
            val p = mediaController ?: return@setOnClickListener
            PlayerTrackDialogs.showTracksDialog(this, p) {
                pickSubtitleLauncher.launch(MediaFormatHelper.SAF_SUBTITLE_MIME_TYPES)
            }
        }

        binding.btnAspectRatio.setOnClickListener { cycleAspectRatio() }
        binding.btnPip.setOnClickListener { enterPipModeIfSupported() }
        binding.btnFullscreen.setOnClickListener { toggleFullscreen() }

        binding.btnPlayerRetry.setOnClickListener {
            networkRetryCount = 0
            binding.playerErrorState.isVisible = false
            mediaController?.prepare()
            mediaController?.play()
        }

        binding.btnTryLibVlc.setOnClickListener {
            val uri = currentMediaUri
            if (uri != null && LibVlcFallbackHelper.launchInstalledVlc(this, uri, currentMediaTitle)) {
                return@setOnClickListener
            }
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.player_try_libvlc)
                .setMessage(LibVlcFallbackHelper.instructionsText())
                .setPositiveButton(android.R.string.ok, null)
                .setNeutralButton(R.string.player_open_external) { _, _ -> openCurrentInExternalPlayer() }
                .show()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        var initialY = 0f
        var initialBrightness = 0.5f
        var initialVolume = 0
        var isAdjusting = false

        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                setControlsVisible(!binding.controlsOverlay.isVisible)
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val p = mediaController ?: return false
                val width = binding.gestureOverlay.width.coerceAtLeast(1)
                if (e.x < width / 2f) {
                    p.seekTo((p.currentPosition - 10_000L).coerceAtLeast(0L))
                    showHud(getString(R.string.player_seek_back_hud))
                } else {
                    val dur = p.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
                    p.seekTo((p.currentPosition + 10_000L).coerceAtMost(dur))
                    showHud(getString(R.string.player_seek_fwd_hud))
                }
                return true
            }
        })

        binding.gestureOverlay.setOnTouchListener { view, event ->
            gestureDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialY = event.y
                    val lp = window.attributes
                    initialBrightness = if (lp.screenBrightness in 0f..1f) lp.screenBrightness else 0.5f
                    initialVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    isAdjusting = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaY = initialY - event.y
                    if (!isAdjusting && abs(deltaY) > 36f) {
                        isAdjusting = true
                    }
                    if (isAdjusting) {
                        val height = view.height.coerceAtLeast(1).toFloat()
                        val deltaRatio = deltaY / height
                        if (event.x < view.width / 2f) {
                            val newBrightness = (initialBrightness + deltaRatio).coerceIn(0.05f, 1f)
                            window.attributes = window.attributes.apply { screenBrightness = newBrightness }
                            showHud(getString(R.string.player_brightness_hud, (newBrightness * 100).toInt()))
                        } else {
                            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                            val newVol = (initialVolume + deltaRatio * maxVol).toInt().coerceIn(0, maxVol)
                            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, newVol, 0)
                            showHud(getString(R.string.player_volume_hud, (newVol * 100) / maxVol))
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> isAdjusting = false
            }
            true
        }
    }

    private fun cycleAspectRatio() {
        val modes = listOf(
            AspectRatioFrameLayout.RESIZE_MODE_FIT to R.string.player_aspect_fit,
            AspectRatioFrameLayout.RESIZE_MODE_FILL to R.string.player_aspect_fill,
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM to R.string.player_aspect_zoom,
            AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH to R.string.player_aspect_16_9,
            AspectRatioFrameLayout.RESIZE_MODE_FIXED_HEIGHT to R.string.player_aspect_4_3
        )
        aspectModeIndex = (aspectModeIndex + 1) % modes.size
        val (resizeMode, labelRes) = modes[aspectModeIndex]
        binding.playerView.resizeMode = resizeMode
        binding.btnAspectRatio.text = getString(labelRes)
    }

    private fun toggleFullscreen() {
        isFullscreen = !isFullscreen
        requestedOrientation = if (isFullscreen) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        binding.btnFullscreen.setImageResource(
            if (isFullscreen) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen
        )
        val controller = WindowCompat.getInsetsController(window, binding.root)
        if (isFullscreen) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun handlePlaybackError(error: PlaybackException) {
        val isNetworkError = error.errorCode in setOf(
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        )
        binding.playerErrorState.isVisible = true
        if (isNetworkError && networkRetryCount < 3) {
            networkRetryCount++
            binding.tvPlayerErrorMessage.text = getString(R.string.player_error_network, networkRetryCount)
            handler.removeCallbacks(retryPlaybackRunnable)
            handler.postDelayed(retryPlaybackRunnable, 1500L * networkRetryCount)
        } else if (isNetworkError) {
            binding.tvPlayerErrorMessage.text = getString(R.string.player_error_network_final)
        } else {
            val detail = error.localizedMessage?.takeIf { it.isNotBlank() } ?: error.errorCodeName
            binding.tvPlayerErrorMessage.text = "${getString(R.string.player_error_unsupported)}\n($detail)"
        }
    }

    private fun openCurrentInExternalPlayer() {
        val uri = currentMediaUri ?: return
        val mime = MediaFormatHelper.inferMimeType(uri.toString(), contentResolver.getType(uri)) ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(intent) }.onFailure {
            Snackbar.make(binding.root, R.string.player_no_external_app, Snackbar.LENGTH_SHORT).show()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (mediaController?.isPlaying == true) {
            enterPipModeIfSupported()
        }
    }

    private fun enterPipModeIfSupported() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val params = buildPipParams() ?: return
            enterPictureInPictureMode(params)
        }
    }

    private fun updatePipParams() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && isInPictureInPictureMode) {
            buildPipParams()?.let { setPictureInPictureParams(it) }
        }
    }

    private fun computeClampedPipRatio(): Rational {
        val videoSize = mediaController?.videoSize
        val rawRatio = if (videoSize != null && videoSize.width > 0 && videoSize.height > 0) {
            (videoSize.width * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
        } else if (binding.playerRoot.width > 0 && binding.playerRoot.height > 0) {
            binding.playerRoot.width.toFloat() / binding.playerRoot.height.toFloat()
        } else {
            16f / 9f
        }
        val clamped = rawRatio.coerceIn(0.418410f, 2.39f)
        return Rational((clamped * 1000f).roundToInt(), 1000)
    }

    private fun buildPipParams(): PictureInPictureParams? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val isPlaying = mediaController?.isPlaying == true
        val icon = Icon.createWithResource(this, if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        val title = getString(if (isPlaying) R.string.player_pip_pause else R.string.player_pip_play)
        val pendingIntent = PendingIntent.getBroadcast(
            this,
            101,
            Intent(ACTION_PIP_PLAY_PAUSE).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val action = RemoteAction(icon, title, title, pendingIntent)
        return PictureInPictureParams.Builder()
            .setAspectRatio(computeClampedPipRatio())
            .setActions(listOf(action))
            .build()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            binding.controlsOverlay.isVisible = false
            binding.tvGestureHud.isVisible = false
        } else {
            binding.controlsOverlay.isVisible = true
            ViewCompat.requestApplyInsets(binding.controlsOverlay)
            scheduleHideControls()
        }
    }

    private fun setControlsVisible(visible: Boolean) {
        binding.controlsOverlay.isVisible = visible
        handler.removeCallbacks(hideControlsRunnable)
        if (visible) scheduleHideControls()
    }

    private fun scheduleHideControls() {
        handler.removeCallbacks(hideControlsRunnable)
        if (mediaController?.isPlaying == true) {
            handler.postDelayed(hideControlsRunnable, 4000L)
        }
    }

    private fun showHud(text: String) {
        binding.tvGestureHud.text = text
        binding.tvGestureHud.isVisible = true
        handler.removeCallbacks(hideHudRunnable)
        handler.postDelayed(hideHudRunnable, 900L)
    }

    private fun updateProgressUi() {
        val p = mediaController ?: return
        val dur = p.duration.takeIf { it > 0L } ?: 0L
        val pos = p.currentPosition.coerceAtLeast(0L)
        if (!isSeeking) {
            binding.tvPosition.text = formatTime(pos)
            binding.tvDuration.text = formatTime(dur)
            binding.seekBar.progress = if (dur > 0L) ((pos * 1000L) / dur).toInt() else 0
        }
    }

    private fun savePositionPeriodically() {
        val now = System.currentTimeMillis()
        if (now - lastPositionSaveMs >= 5_000L && mediaController?.isPlaying == true) {
            lastPositionSaveMs = now
            saveCurrentPositionNow()
        }
    }

    private fun saveCurrentPositionNow() {
        val p = mediaController ?: return
        val mediaId = p.currentMediaItem?.mediaId ?: return
        val pos = p.currentPosition
        val dur = p.duration
        lifecycleScope.launch(Dispatchers.IO) {
            positionStore.savePosition(mediaId, pos, dur)
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun registerPipReceiver() {
        val filter = IntentFilter(ACTION_PIP_PLAY_PAUSE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(pipReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(pipReceiver, filter)
        }
    }

    private fun formatTime(ms: Long): String {
        val totalSeconds = TimeUnit.MILLISECONDS.toSeconds(ms.coerceAtLeast(0L))
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    override fun onDestroy() {
        saveCurrentPositionNow()
        handler.removeCallbacksAndMessages(null)
        runCatching { unregisterReceiver(pipReceiver) }
        mediaController?.removeListener(playerListener)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_MEDIA_URL = "extra_media_url"
        const val EXTRA_MEDIA_TITLE = "extra_media_title"
        const val EXTRA_ARTWORK_URL = "extra_artwork_url"
        private const val ACTION_PIP_PLAY_PAUSE = "com.example.sitehub.action.PLAYER_PIP_TOGGLE"

        fun createIntent(
            context: Context,
            mediaUrl: String? = null,
            title: String? = null,
            artworkUrl: String? = null
        ): Intent = Intent(context, NativePlayerActivity::class.java).apply {
            mediaUrl?.let { putExtra(EXTRA_MEDIA_URL, it) }
            title?.let { putExtra(EXTRA_MEDIA_TITLE, it) }
            artworkUrl?.let { putExtra(EXTRA_ARTWORK_URL, it) }
        }
    }
}
