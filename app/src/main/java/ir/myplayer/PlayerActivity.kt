package ir.myplayer

import android.app.*
import android.content.*
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.net.Uri
import android.os.*
import android.graphics.Color
import android.graphics.Bitmap
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.provider.MediaStore
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.provider.OpenableColumns
import android.view.*
import android.widget.*
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import android.graphics.Typeface
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import android.media.MediaMetadataRetriever
import java.util.concurrent.Executors
import androidx.media3.ui.*
import java.io.File
import java.nio.charset.Charset

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlayerActivity : Activity() {
  private lateinit var player: ExoPlayer
  private lateinit var view: PlayerView
  private lateinit var uris: List<Uri>
  private val prefs by lazy { getSharedPreferences("p", 0) }
  private var locked = false
  private var oldSpeed = 0f
  private var pickExternal = false
  private var zoom = 1f
  private var aspect = 0

  private var mode = 0

  private fun ratioMenu() {
    val ratios = arrayOf(tr("پیش‌فرض", "Default"), "1:1", "4:3", "16:9", "16:10", "2.21:1", "2.35:1", "2.39:1", "5:4")
    val items = modes() + ratios.map { tr("نسبت", "Ratio") + ": " + it }
    choose(items.toList()) { w ->
      if (w < 4) mode = w else aspect = w - 4
      zoom = 1f; applyMode(); saveView(); toast(items[w])
    }
    panel.number(tr("اندازه‌ی تصویر", "Picture size"), Math.round(zoom * 100).toDouble(), 25.0, 400.0, 1.0, "%") { applyZoom((it / 100).toFloat()); saveView() }
  }

  private fun modes() = arrayOf(tr("اندازه‌ی صفحه", "Fit to screen"), tr("کشیده", "Stretch"), tr("برش", "Crop"), "100%")

  private fun applyMode() {
    view.resizeMode = when (mode) {
      1 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
      2 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
      else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
    }
    val keep = zoom
    applyZoom(1f)
    zoom = keep
    val size = player.videoSize
    if (size.height == 0) return
    val width = size.width * size.pixelWidthHeightRatio
    val ratio = floatArrayOf(width / size.height, 1f, 4f / 3, 16f / 9, 1.6f, 2.21f, 2.35f, 2.39f, 1.25f)[aspect]
    view.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame).setAspectRatio(ratio)
    view.post {
      val frame = view.videoSurfaceView?.parent as? View
      applyZoom(if (mode == 3 && keep == 1f && frame != null && frame.width > 0) width / frame.width else keep)
    }
  }

  override fun onConfigurationChanged(c: Configuration) {
    super.onConfigurationChanged(c)
    view.postDelayed({ applyMode() }, 300)
  }
  private var multi = false

  // scale the whole picture, not the picture inside its frame; subtitles stay put
  private fun applyZoom(z: Float) {
    val v = view.videoSurfaceView ?: return
    val frame = v.parent as ViewGroup
    zoom = z.coerceIn(0.25f, 4f)
    frame.clipChildren = false
    view.clipChildren = false
    v.scaleX = zoom
    v.scaleY = zoom
  }

  private var decoder = 0
  private var decoderName = ""
  // the GPU effect is installed only while picture enhancement is on
  private var textured = false
  private val voice = VoiceProcessor()
  private lateinit var enhancer: Enhancer
  private lateinit var panel: SidePanel
  private var currentKey = ""
  private var introStart = -1L
  private var introEnd = -1L
  private var skipButton: TextView? = null
  private var preview: LinearLayout? = null
  private var previewImage: ImageView? = null
  private var previewTime: TextView? = null
  private val frames = Executors.newSingleThreadExecutor()
  private val subtitleExportExecutor = Executors.newSingleThreadExecutor()
  private var retriever: MediaMetadataRetriever? = null
  private var retrieverKey = ""
  private var loadingFrame = false
  private var pointA = -1L
  private var pointB = -1L
  private var remaining = true
  private var extText: String? = null
  private var extMime = MimeTypes.APPLICATION_SUBRIP
  private var delayMs = 0L
  private var equalizer: Equalizer? = null
  private var booster: LoudnessEnhancer? = null
  // smoothness
  private var fps = 0f
  private var lastPts = -1L
  private var medianFrameDeltaUs = 0L
  private val deltas = ArrayList<Long>()
  private var samplesSinceFpsUpdate = 0
  // Independent playback-clock and renderer-callback measurements. These do not
  // claim to measure photons on screen; they help isolate clock drift from pacing.
  @Volatile private var playbackClockRate = Double.NaN
  private var clockSamplePositionMs = -1L
  private var clockSampleElapsedMs = -1L
  @Volatile private var metadataCallbacksPerSecond = 0f
  private var metadataWindowStartMs = 0L
  private var metadataWindowCount = 0
  @Volatile private var droppedFramesTotal = 0L
  @Volatile private var processingOffsetAverageUs = Double.NaN
  @Volatile private var processingOffsetSamples = 0L
  private var decoderInitializationMs = -1L
  private var dropCount = 0
  private var dropSince = 0L
  private var warnedSoftware = false
  // touch
  private var axis = 0
  private var scrubTo = -1L
  private var scrubFrom = 0L
  private var ticks = 0

  private lateinit var level: LevelBar
  private lateinit var stats: TextView
  private lateinit var restartChip: TextView
  private lateinit var speedKey: TextView
  private lateinit var decoderKey: TextView
  private val hideLevel = Runnable { level.fadeOut() }
  private val hideRestart = Runnable { restartChip.visibility = View.GONE }
  private val face by lazy {
    // optional: drop res/font/vazirmatn.ttf into the project to use the design font
    val id = resources.getIdentifier("vazirmatn", "font", packageName)
    if (id != 0) resources.getFont(id) else Typeface.DEFAULT
  }

  // Measure source timestamp cadence continuously. Media3's VideoFrameReleaseHelper owns
  // VSync alignment and Surface frame-rate signaling; do not override it from the UI thread.
  private val frameClock = VideoFrameMetadataListener { pts, _, _, _ ->
    val callbackNow = SystemClock.elapsedRealtime()
    synchronized(deltas) {
      if (metadataWindowStartMs == 0L) metadataWindowStartMs = callbackNow
      metadataWindowCount++
      val callbackElapsed = callbackNow - metadataWindowStartMs
      if (callbackElapsed >= 1000L) {
        metadataCallbacksPerSecond = metadataWindowCount * 1000f / callbackElapsed
        metadataWindowCount = 0
        metadataWindowStartMs = callbackNow
      }
      if (lastPts >= 0 && pts > lastPts) {
        val delta = pts - lastPts
        if (delta in 5_000L..200_000L) {
          if (deltas.size == 120) deltas.removeAt(0)
          deltas.add(delta)
          samplesSinceFpsUpdate++
          if (deltas.size >= 31 && samplesSinceFpsUpdate >= 15) {
            samplesSinceFpsUpdate = 0
            medianFrameDeltaUs = deltas.sorted()[deltas.size / 2]
          }
        }
      }
      lastPts = pts
    }
    if (medianFrameDeltaUs > 0) handler.post { fps = 1_000_000f / medianFrameDeltaUs }
  }

  private fun onDrops(count: Int) {
    val now = SystemClock.elapsedRealtime()
    if (now - dropSince > 15000) { dropSince = now; dropCount = 0 }
    dropCount += count
    if (dropCount < 50) return
    dropCount = 0
    if (textured) {
      prefs.edit().putBoolean("enPic", false).apply()
      toast(tr("برای روان ماندن پخش، بهبود تصویر خاموش شد", "Picture enhancement turned off to keep playback smooth"))
      switchSurface()
    } else if (decoder == 2 && !warnedSoftware) {
      warnedSoftware = true
      toast(tr("دیکودر نرم‌افزاری کند است؛ HW+ را انتخاب کن", "Software decoder is slow, switch to HW+"))
    }
  }

  private val sleep = Runnable { player.pause() }
  private val reloadSub = Runnable { loadSubtitle(keepPaused = true) }
  private val abLoop = object : Runnable {
    override fun run() {
      if (pointB > pointA && pointA >= 0 && player.currentPosition >= pointB) player.seekTo(pointA)
      handler.postDelayed(this, if (pointB > pointA && pointA >= 0) 200L else 1000L)
    }
  }

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    ownBrightness()
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    // draw the video under the selfie camera
    window.attributes = window.attributes.also {
      it.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }
    @Suppress("DEPRECATION")
    uris = intent.getParcelableArrayListExtra<Uri>("uris") ?: listOfNotNull(intent.data)
    if (uris.isEmpty()) { finish(); return }
    if (prefs.getInt("engine", 0) != 0) { startAlt(intent.getIntExtra("i", 0)); return }
    loadSkin()
    decoder = prefs.getInt("decoder", 0)
    val selector = MediaCodecSelector { type, secure, tunneling ->
      val all = MediaCodecSelector.DEFAULT.getDecoderInfos(type, secure, tunneling)
      if (!type.startsWith("video/")) all
      else if (decoder == 1) all.filter { it.hardwareAccelerated }.ifEmpty { all }
      else if (decoder == 2) all.sortedBy { it.hardwareAccelerated }
      // Auto mode prefers hardware codecs while preserving the platform's order
      // within each group. Decoder fallback remains enabled for compatibility.
      else all.sortedByDescending { it.hardwareAccelerated }
    }
    val factory = object : DefaultRenderersFactory(this) {
      override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
        DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf<AudioProcessor>(voice))
          .setEnableFloatOutput(enableFloatOutput).setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams).build()
    }
    val renderers = factory.setMediaCodecSelector(selector).setEnableDecoderFallback(true)
      // Let ExoPlayer schedule renderer work around the next MediaCodec output when supported.
      .setEnableMediaCodecVideoRendererDurationToProgressUs(true)
      .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
    player = ExoPlayer.Builder(this, renderers).setSeekBackIncrementMs(10000).setSeekForwardIncrementMs(10000).build()
    player.setAudioAttributes(AudioAttributes.DEFAULT, true)
    textured = prefs.getBoolean("enPic", false)
    view = layoutInflater.inflate(R.layout.player_view, null) as PlayerView
    player.addAnalyticsListener(object : AnalyticsListener {
      override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
        this@PlayerActivity.decoderName = decoderName
        decoderInitializationMs = initializationDurationMs
      }
      override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
        droppedFramesTotal += droppedFrames.toLong()
        onDrops(droppedFrames)
      }
      override fun onVideoFrameProcessingOffset(eventTime: AnalyticsListener.EventTime, totalProcessingOffsetUs: Long, frameCount: Int) {
        if (frameCount <= 0) return
        val sampleAverage = totalProcessingOffsetUs.toDouble() / frameCount
        val previousSamples = processingOffsetSamples
        val combinedSamples = previousSamples + frameCount
        processingOffsetAverageUs = if (previousSamples == 0L) sampleAverage
          else (processingOffsetAverageUs * previousSamples + totalProcessingOffsetUs.toDouble()) / combinedSamples
        processingOffsetSamples = combinedSamples
      }
    })
    view.player = player; view.useController = false
    player.setVideoFrameMetadataListener(frameClock)
    val root = FrameLayout(this).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR; setBackgroundColor(Color.BLACK) }
    root.addView(view)
    buildUi(root)
    panel = SidePanel(this, root)
    enhancer = Enhancer(this, voice, panel, ::grab, ::switchSurface)
    enhancer.applyPicture()
    setContentView(root)
    window.setBackgroundDrawableResource(android.R.color.black)
    if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
    window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    gestures()
    tick.run()
    abLoop.run()
    styleSubtitles()
    player.addListener(object : Player.Listener {
      override fun onVideoSizeChanged(s: VideoSize) {
        view.post { applyMode() }
        if (s.width > 0 && !isInPictureInPictureMode) requestedOrientation =
          if (s.width * s.pixelWidthHeightRatio >= s.height) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
          else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
      }
      override fun onIsPlayingChanged(on: Boolean) { chrome.setPlaying(on); keepAwake(on); poke() }
      override fun onTracksChanged(t: Tracks) {
        val video = t.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        if (video.isNotEmpty() && video.none { it.isSelected }) showProblem(tr("هیچ دیکودری تصویر این فیلم را پخش نمی‌کند", "No decoder can play this picture"))
        restoreTracks(t)
        if (!pickExternal) return
        val g = t.groups.firstOrNull { it.type == C.TRACK_TYPE_TEXT && it.getTrackFormat(0).id?.endsWith("ext") == true } ?: return
        pickExternal = false
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
          .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, 0)).build()
      }
      override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
        // remember where the previous video was left when moving to another one
        val key = old.mediaItem?.mediaId ?: return
        if (key == new.mediaItem?.mediaId) return
        prefs.edit().putLong(key, if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) 0 else old.positionMs).apply()
      }
      override fun onMediaItemTransition(m: MediaItem?, reason: Int) {
        val key = m?.mediaId ?: return
        val fresh = key != currentKey
        if (fresh) {
          fps = 0f; droppedFramesTotal = 0; processingOffsetAverageUs = Double.NaN; processingOffsetSamples = 0; decoderInitializationMs = -1; decoderName = ""
          playbackClockRate = Double.NaN; clockSamplePositionMs = -1L; clockSampleElapsedMs = -1L
          metadataCallbacksPerSecond = 0f; metadataWindowStartMs = 0L; metadataWindowCount = 0
          synchronized(deltas) { lastPts = -1; deltas.clear(); samplesSinceFpsUpdate = 0 }
          currentKey = key
          pointA = -1; pointB = -1; extText = null; delayMs = 0
          restore(key)
        }
        name.text = title(key)
        prefs.edit().putString("last", key).apply()
        val pos = prefs.getLong(key, 0)
        if (pos > 0) player.seekTo(pos)
        if (fresh && pos > 5000) {
          restartChip.visibility = View.VISIBLE
          handler.removeCallbacks(hideRestart); handler.postDelayed(hideRestart, 6000)
        }
      }
    })
    player.setMediaItems(uris.map { MediaItem.Builder().setUri(it).setMediaId(it.toString()).build() }, intent.getIntExtra("i", 0), 0)
    if (textured) player.setVideoEffects(listOf(Fx))
    player.repeatMode = intent.getIntExtra("repeat", Player.REPEAT_MODE_OFF)
    player.shuffleModeEnabled = intent.getBooleanExtra("shuffle", false)
    player.addListener(object : Player.Listener {
      override fun onPlayerError(error: PlaybackException) {
        if (!textured) return showProblem("${error.errorCodeName}\n${error.cause?.message ?: error.message}")
        // this phone or video cannot run the effect: go back to plain playback
        prefs.edit().putBoolean("enPic", false).apply()
        toast(tr("بهبود تصویر روی این فیلم کار نمی‌کند", "Picture enhancement failed on this video"))
        switchSurface()
      }
    })
    player.prepare(); player.play()
  }

  private lateinit var ui: FrameLayout
  private lateinit var osd: TextView
  private lateinit var name: TextView
  private lateinit var chrome: Chrome
  private val handler = Handler(Looper.getMainLooper())
  private val hide = Runnable { if (player.isPlaying) hideUi() }
  private fun hideUi() = ui.fadeOut()

  override fun dispatchKeyEvent(e: android.view.KeyEvent): Boolean {
    if (e.action != android.view.KeyEvent.ACTION_DOWN || !::ui.isInitialized || !::panel.isInitialized || panel.isOpen || locked) return super.dispatchKeyEvent(e)
    ringFocus(ui)
    val shown = ui.visibility == android.view.View.VISIBLE
    when (e.keyCode) {
      android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> if (player.isPlaying) player.pause() else player.play()
      android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> player.seekTo(maxOf(0L, player.currentPosition + prefs.getInt("step", 10) * 1000L))
      android.view.KeyEvent.KEYCODE_MEDIA_REWIND -> player.seekTo(maxOf(0L, player.currentPosition - prefs.getInt("step", 10) * 1000L))
      android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER -> if (shown) return super.dispatchKeyEvent(e) else { if (player.isPlaying) player.pause() else player.play(); poke() }
      android.view.KeyEvent.KEYCODE_DPAD_LEFT -> if (shown) { poke(); return super.dispatchKeyEvent(e) } else player.seekTo(maxOf(0L, player.currentPosition - prefs.getInt("step", 10) * 1000L))
      android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> if (shown) { poke(); return super.dispatchKeyEvent(e) } else player.seekTo(maxOf(0L, player.currentPosition + prefs.getInt("step", 10) * 1000L))
      android.view.KeyEvent.KEYCODE_DPAD_UP, android.view.KeyEvent.KEYCODE_DPAD_DOWN, android.view.KeyEvent.KEYCODE_MENU -> { val was = shown; poke(); if (was) return super.dispatchKeyEvent(e) }
      else -> return super.dispatchKeyEvent(e)
    }
    return true
  }
  private fun liftSubtitles(px: Int) {
    val v = view.subtitleView ?: return
    val free = v.height * prefs.getFloat("subBottom", 0.08f)
    v.animate().translationY(-Math.max(0f, px - free)).setDuration(150).start()
  }
  private val hideOsd = Runnable { osd.visibility = View.GONE }
  private var refresh = {}
  private val tick = object : Runnable { override fun run() { refresh(); handler.postDelayed(this, if (chrome.ui.isShown) 500L else 1000L) } }

  @Suppress("DEPRECATION")
  private fun screenRate() = windowManager.defaultDisplay.refreshRate

  private var problem: AlertDialog? = null

  // does the phone have a hardware decoder for 10-bit HEVC?
  private fun hevc10(): String {
    val found = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { codec ->
      !codec.isEncoder && codec.isHardwareAccelerated && codec.supportedTypes.any { it.equals("video/hevc", true) } &&
        codec.getCapabilitiesForType("video/hevc").profileLevels.any {
          it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 || it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
            it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
        }
    }
    return "HEVC 10-bit HW: " + if (found) tr("دارد", "yes") else tr("ندارد", "no")
  }

  private fun showProblem(reason: String) {
    if (isFinishing || problem?.isShowing == true) return
    val f = player.videoFormat
    val report = "$reason\n\n${hevc10()}\n${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n" +
      "${f?.sampleMimeType ?: ""} ${f?.codecs ?: ""} ${f?.width ?: ""}×${f?.height ?: ""}\n$decoderName"
    problem = AlertDialog.Builder(this).setTitle(tr("این ویدیو پخش نشد", "Could not play this video")).setMessage(report)
      .setPositiveButton(tr("کپی گزارش", "Copy report")) { _, _ ->
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Xylen", report))
      }
      .setNeutralButton(tr("تغییر دیکودر", "Change decoder")) { _, _ -> decoderMenu() }
      .setNegativeButton(android.R.string.cancel, null).show()
  }

  private fun title(key: String): String {
    val u = Uri.parse(key)
    return runCatching {
      contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull() ?: u.lastPathSegment ?: ""
  }

  private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
  private fun round(c: Int) = GradientDrawable().apply { setColor(c); cornerRadius = dp(40).toFloat() }
  private fun time(ms: Long): String { val s = ms.coerceAtLeast(0) / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }
  private fun poke() { if (isInPictureInPictureMode) return; ui.fadeIn(); if (!locked) { chrome.top.fadeIn(-dp(24).toFloat()); chrome.bottom.fadeIn(dp(24).toFloat()) }; handler.removeCallbacks(hide); handler.postDelayed(hide, 4000) }
  private fun toast(s: String, big: Boolean = false) {
    osd.text = s; osd.textSize = if (big) 40f else 20f
    osd.background = if (big) null else round(0xBB000000.toInt())
    osd.setShadowLayer(if (big) 8f else 0f, 0f, 0f, Color.BLACK)
    (osd.layoutParams as FrameLayout.LayoutParams).apply {
      gravity = if (big) Gravity.CENTER else Gravity.CENTER_HORIZONTAL or Gravity.TOP
      topMargin = if (big) 0 else dp(90)
    }
    osd.requestLayout()
    osd.visibility = View.VISIBLE; handler.removeCallbacks(hideOsd); handler.postDelayed(hideOsd, 900)
  }

  private fun decoderLabel() = when (decoder) { 1 -> "HW"; 2 -> "SW"; else -> "HW+" }

  private fun buildUi(root: FrameLayout) {
    fun label(t: String, sp: Float) = TextView(this).apply { text = t; textSize = sp; setTextColor(Color.WHITE); gravity = Gravity.CENTER; typeface = face }
    fun pill(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

    chrome = Chrome(this, root, face, Actions(
      back = { finish() }, audio = { audioPanel() }, subtitle = { subtitlePanel() }, engine = { decoderMenu() }, more = { moreMenu() },
      equalizer = { equalizerMenu() }, speed = { speedPanel() }, screenshot = { screenshot() },
      background = { val on = !prefs.getBoolean("bg", false); prefs.edit().putBoolean("bg", on).apply(); chrome.setBackgroundPlay(on); toast(tr("پخش در پس‌زمینه: ", "Background play: ") + onOff(on)) },
      rotate = { requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE },
      abRepeat = { abStep() }, repeat = { hideUi(); repeatMenu() }, sleep = { hideUi(); sleepMenu() }, playlist = { hideUi(); playlistPanel() }, goTo = { goToTime() },
      previous = { player.seekToPreviousMediaItem() }, play = { if (player.isPlaying) player.pause() else player.play() }, next = { player.seekToNextMediaItem() },
      fit = { mode = (mode + 1) % 4; zoom = 1f; applyMode(); saveView(); toast(modes()[mode]) }, fitLong = { ratioMenu() },
      pip = { enterPictureInPictureMode(PictureInPictureParams.Builder().build()) },
      lock = { locked = it; if (it) restartChip.visibility = View.GONE },
      touched = { if (!panel.isOpen) poke() },
      video = { view.videoSurfaceView },
      lift = { px -> liftSubtitles(px) }
    ))
    ui = chrome.ui; name = chrome.name; speedKey = chrome.speedKey; decoderKey = chrome.engineKey
    decoderKey.text = decoderLabel()
    chrome.setBackgroundPlay(prefs.getBoolean("bg", false))
    val cur = chrome.cur; val dur = chrome.dur; val seek = chrome.seek
    seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) {
        if (!user || player.duration <= 0) return
        val target = player.duration * p / 1000
        // never queue a new jump while the last one is still loading
        if (player.playbackState != Player.STATE_BUFFERING) player.seekTo(target)
        showFrame(target); poke()
      }
      override fun onStartTrackingTouch(s: SeekBar) { player.setSeekParameters(SeekParameters.CLOSEST_SYNC); preview?.visibility = View.VISIBLE; showFrame(player.currentPosition) }
      override fun onStopTrackingTouch(s: SeekBar) {
        preview?.visibility = View.GONE
        player.setSeekParameters(SeekParameters.EXACT)
        if (player.duration > 0) player.seekTo(player.duration * s.progress / 1000)
      }
    })
    dur.setOnClickListener { remaining = !remaining; refresh(); poke() }

    refresh = {
      val now = player.currentPosition
      skipButton?.visibility = if (!locked && !isInPictureInPictureMode && introStart >= 0 && now >= introStart && now < introEnd - 1000) View.VISIBLE else View.GONE
      if (player.duration > 0) {
        cur.text = time(now); dur.text = if (remaining) "-" + time(player.duration - now) else time(player.duration)
        if (!seek.isPressed) seek.progress = (now * 1000 / player.duration).toInt()
        seek.secondaryProgress = (player.bufferedPosition * 1000 / player.duration).toInt()
      }
      val speed = player.playbackParameters.speed
      val speedText = (if (speed == speed.toInt().toFloat()) "${speed.toInt()}" else "$speed") + "×"
      if (speedKey.text.toString() != speedText) speedKey.text = speedText
      // keep the resume point even if the app is killed
      if (++ticks % 10 == 0 && player.isPlaying) save()
      val live = prefs.getBoolean("stats", false) && !isInPictureInPictureMode
      stats.visibility = if (live) View.VISIBLE else View.GONE
      if (live) {
        val f = player.videoFormat
        val nowElapsed = SystemClock.elapsedRealtime()
        if (!player.isPlaying) {
          clockSamplePositionMs = -1L; clockSampleElapsedMs = -1L; playbackClockRate = Double.NaN
        } else if (clockSampleElapsedMs < 0L) {
          clockSamplePositionMs = now; clockSampleElapsedMs = nowElapsed
        } else if (nowElapsed - clockSampleElapsedMs >= 1000L) {
          val elapsedDelta = nowElapsed - clockSampleElapsedMs
          val mediaDelta = now - clockSamplePositionMs
          val speed = player.playbackParameters.speed.toDouble().coerceAtLeast(0.01)
          playbackClockRate = mediaDelta.toDouble() / elapsedDelta / speed
          clockSamplePositionMs = now; clockSampleElapsedMs = nowElapsed
        }
        // Media3 processing offset is signed scheduling headroom, not decode duration.
        val offset = if (processingOffsetAverageUs.isNaN()) "—" else
          String.format(java.util.Locale.US, "%+.1fms (%d)", processingOffsetAverageUs / 1000.0, processingOffsetSamples)
        val clock = if (playbackClockRate.isNaN()) "—" else
          String.format(java.util.Locale.US, "%.3fx", playbackClockRate)
        val callbacks = String.format(java.util.Locale.US, "%.1f/s", metadataCallbacksPerSecond)
        stats.text = "${f?.width ?: "?"}×${f?.height ?: "?"}  source PTS ${if (fps > 0) String.format(java.util.Locale.US, "%.2f", fps) else "?"}fps\n$decoderName\n" +
          "decoder drops: $droppedFramesTotal · PTS callbacks: $callbacks\nclock rate: $clock · processing offset: $offset\nscreen: ${String.format(java.util.Locale.US, "%.2f", screenRate())}Hz · buffer: ${player.totalBufferedDuration / 1000}s"
      }
    }

    osd = label("", 20f).apply { background = pill(0xBB000000.toInt(), 40); setPadding(dp(22), dp(12), dp(22), dp(12)); visibility = View.GONE }
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
    previewImage = ImageView(this).also { box.addView(it, dp(160), dp(90)) }
    previewTime = label("", 14f).also { box.addView(it) }
    preview = box
    root.addView(box, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(140) })
    skipButton = label(tr("رد کردن تیتراژ", "Skip intro"), 15f).also {
      it.background = pill(skin.bar, 22); it.setPadding(dp(20), dp(10), dp(20), dp(10)); it.visibility = View.GONE
      it.setOnClickListener { player.seekTo(introEnd) }
      root.addView(it, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.RIGHT).apply { bottomMargin = dp(140); rightMargin = dp(24) })
    }
    restartChip = label(tr("پخش از اول", "Start over"), 14f).apply {
      background = pill(skin.bar, 22); setPadding(dp(18), dp(10), dp(18), dp(10)); visibility = View.GONE
      setOnClickListener { player.seekTo(0); visibility = View.GONE }
    }
    root.addView(restartChip, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.LEFT).apply { bottomMargin = dp(140); leftMargin = dp(24) })
    stats = label("", 11f).apply { gravity = Gravity.LEFT; background = pill(0x99000000.toInt(), 10); setPadding(dp(10), dp(6), dp(10), dp(6)); visibility = View.GONE; textDirection = View.TEXT_DIRECTION_LTR }
    root.addView(stats, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.LEFT).apply { topMargin = dp(140); leftMargin = dp(24) })
    level = LevelBar(this).apply { visibility = View.GONE }
    root.addView(level, FrameLayout.LayoutParams(dp(72), dp(200), Gravity.CENTER_VERTICAL or Gravity.LEFT).apply { leftMargin = dp(32); rightMargin = dp(32) })
    root.addView(osd, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = dp(90) })
  }

  private fun gestures() {
    val audio = getSystemService(AudioManager::class.java)
    var acc = 0f
    val d = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
      override fun onDown(e: MotionEvent): Boolean { acc = 0f; axis = 0; scrubTo = -1; return true }
      override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
        if (panel.isOpen) panel.close() else if (ui.isShowing) hideUi() else poke()
        return true
      }
      override fun onLongPress(e: MotionEvent) {
        if (locked || !player.isPlaying) return
        oldSpeed = player.playbackParameters.speed
        player.setPlaybackSpeed(2f)
        toast("2×"); handler.removeCallbacks(hideOsd); hideUi()
      }
      override fun onDoubleTap(e: MotionEvent): Boolean {
        if (!locked) {
          val step = prefs.getInt("step", 10)
          if (e.x < view.width / 3) { player.seekTo((player.currentPosition - step * 1000L).coerceAtLeast(0)); toast("−${step}s") }
          else if (e.x > view.width * 2 / 3) { player.seekTo(player.currentPosition + step * 1000L); toast("+${step}s") }
          else if (player.isPlaying) player.pause() else player.play()
        }
        return true
      }
      override fun onScroll(a: MotionEvent?, b: MotionEvent, dx: Float, dy: Float): Boolean {
        if (locked || a == null) return true
        if (axis == 0) axis = if (Math.abs(dx) > Math.abs(dy)) 1 else 2
        if (axis == 1) scrub(dx)
        else {
          acc += dy
          if (Math.abs(acc) < 24) return true
          val up = acc > 0; acc = 0f
          if (a.x > view.width / 2) changeVolume(audio, up) else changeBrightness(up)
        }
        return true
      }
    })
    val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
      override fun onScaleEnd(s: ScaleGestureDetector) { saveView() }
      override fun onScale(s: ScaleGestureDetector): Boolean {
        applyZoom(zoom * s.scaleFactor)
        toast("${Math.round(zoom * 100)}%", true)
        return true
      }
    })
    pinch.isQuickScaleEnabled = false
    view.setOnTouchListener { _, e ->
      if (e.actionMasked == MotionEvent.ACTION_DOWN) multi = false
      if (!locked) pinch.onTouchEvent(e)
      if (e.pointerCount > 1 && !locked && !multi) {
        multi = true
        endScrub()
        val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
        d.onTouchEvent(cancel); cancel.recycle()
        if (oldSpeed > 0) { player.setPlaybackSpeed(oldSpeed); oldSpeed = 0f }
        hideUi()
      }
      if (multi) return@setOnTouchListener true
      if (oldSpeed > 0 && (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL)) {
        player.setPlaybackSpeed(oldSpeed); oldSpeed = 0f; osd.visibility = View.GONE
      }
      if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) endScrub()
      d.onTouchEvent(e)
    }
  }

  // while the finger moves, jump between key frames (fast); land exactly on release
  private fun scrub(dx: Float) {
    if (player.duration <= 0) return
    if (scrubTo < 0) { scrubFrom = player.currentPosition; scrubTo = scrubFrom; player.setSeekParameters(SeekParameters.CLOSEST_SYNC) }
    scrubTo = (scrubTo - dx * 100).toLong().coerceIn(0, player.duration)
    if (player.playbackState != Player.STATE_BUFFERING) player.seekTo(scrubTo)
    val moved = (scrubTo - scrubFrom) / 1000
    toast(time(scrubTo) + "  [" + (if (moved >= 0) "+" else "−") + Math.abs(moved) + "s]")
  }

  private fun endScrub() {
    if (scrubTo < 0) return
    player.setSeekParameters(SeekParameters.EXACT)
    player.seekTo(scrubTo)
    scrubTo = -1
  }

  private fun showLevel(label: String, value: Float, left: Boolean) {
    level.set(label, value)
    (level.layoutParams as FrameLayout.LayoutParams).gravity = Gravity.CENTER_VERTICAL or if (left) Gravity.LEFT else Gravity.RIGHT
    level.requestLayout()
    level.fadeIn()
    handler.removeCallbacks(hideLevel); handler.postDelayed(hideLevel, 900)
  }

  private fun setBoost(db: Double) {
    runCatching {
      val l = booster ?: LoudnessEnhancer(player.audioSessionId).also { e -> booster = e }
      l.setTargetGain(Math.round(db * 100).toInt()); l.setEnabled(db > 0); boost = db
    }
  }

  // swiping past full volume keeps going up to 200%, like MX Player
  private fun changeVolume(audio: AudioManager, up: Boolean) {
    val n = stepVolume(audio, up, boost) { setBoost(it) }
    showLevel(tr("صدا", "Volume") + "\n$n / $STEPS", n / (STEPS * 2f), true)
  }

  private fun changeBrightness(up: Boolean) {
    val n = stepBrightness(up)
    showLevel(tr("نور", "Brightness") + "\n$n / $STEPS", n / STEPS.toFloat(), false)
  }

  override fun onActivityResult(c: Int, r: Int, data: Intent?) {
    val u = data?.data ?: return
    // a file that cannot be read must not close the player
    runCatching {
      val name = contentResolver.query(u, null, null, null, null)?.use {
        it.moveToFirst(); it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) } ?: ""
      val bytes = contentResolver.openInputStream(u)?.use { it.readBytes() } ?: return@runCatching
      val utf16 = bytes.size >= 2 && ((bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) || (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()))
      var text = String(bytes, if (utf16) Charsets.UTF_16 else Charsets.UTF_8)
      if (!utf16 && text.contains('\uFFFD')) text = String(bytes, Charset.forName("windows-1256"))
      text = text.removePrefix("\uFEFF")
      extText = text
      extMime = mime(name)
      delayMs = 0
      loadSubtitle()
    }.onFailure { toast(tr("ناموفق", "Failed")) }
  }

  private fun mime(n: String) = if (n.endsWith(".vtt", true)) MimeTypes.TEXT_VTT else if (n.endsWith(".ass", true) || n.endsWith(".ssa", true)) MimeTypes.TEXT_SSA else MimeTypes.APPLICATION_SUBRIP

  private fun shifted(text: String): String {
    val stamp = Regex("(?:(\\d+):)?(\\d{2}):(\\d{2})([,.])(\\d{3})")
    return text.lines().joinToString("\n") { row ->
      if (!row.contains("-->")) row else stamp.replace(row) { m ->
        val (h, min, sec, sep, ms) = m.destructured
        val t = ((h.toLongOrNull() ?: 0L) * 3600000 + min.toLong() * 60000 + sec.toLong() * 1000 + ms.toLong()).let { it + delayMs }.coerceAtLeast(0)
        "%02d:%02d:%02d%s%03d".format(java.util.Locale.US, t / 3600000, t / 60000 % 60, t / 1000 % 60, sep, t % 1000)
      }
    }
  }

  private fun loadSubtitle(keepPaused: Boolean = false) {
    val source = extText ?: return
    val id = currentKey.hashCode()
    File(filesDir, "sub_$id").writeText(source)
    prefs.edit().putString("sm_$currentKey", extMime).putLong("sd_$currentKey", delayMs).apply()
    val file = File(cacheDir, "sub_$id").apply { writeText(shifted(source)) }
    val sub = MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(file)).setId("ext").setMimeType(extMime).setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
    val i = player.currentMediaItemIndex
    val pos = player.currentPosition
    val wasPlaying = player.playWhenReady
    val items = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }.toMutableList()
    items[i] = items[i].buildUpon().setSubtitleConfigurations(listOf(sub)).build()
    pickExternal = true
    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
      .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).clearOverridesOfType(C.TRACK_TYPE_TEXT).build()
    // replaceMediaItem does not reload subtitles; rebuild the playlist instead
    player.setMediaItems(items, i, pos)
    player.prepare()
    player.seekTo(i, pos)
    player.playWhenReady = !keepPaused || wasPlaying
  }

  private fun saveView() {
    if (currentKey.isEmpty()) return
    prefs.edit().putFloat("z_$currentKey", zoom).putInt("m_$currentKey", mode).putInt("a_$currentKey", aspect).apply()
  }

  // Episodes in one folder share the same intro marks
  private fun introKey(): String {
    val folder = runCatching {
      contentResolver.query(Uri.parse(currentKey), arrayOf(MediaStore.Video.Media.BUCKET_ID), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()
    return folder ?: currentKey
  }

  private fun restore(key: String) {
    zoom = prefs.getFloat("z_$key", 1f)
    mode = prefs.getInt("m_$key", 0)
    aspect = prefs.getInt("a_$key", 0)
    val intro = introKey()
    introStart = prefs.getLong("is_$intro", -1)
    introEnd = prefs.getLong("ie_$intro", -1)
    view.post { applyMode() }
    val mimeType = prefs.getString("sm_$key", null) ?: return
    val saved = File(filesDir, "sub_${key.hashCode()}")
    if (!saved.exists()) return
    extText = saved.readText()
    extMime = mimeType
    delayMs = prefs.getLong("sd_$key", 0)
    view.post { if (currentKey == key) loadSubtitle() }
  }

  private fun startAlt(i: Int) {
    startActivity(Intent(intent).setClass(this, AltActivity::class.java).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      .putParcelableArrayListExtra("uris", ArrayList(uris)).putExtra("i", i))
    finish()
  }

  private fun decoderMenu() {
    val items = arrayOf(tr("خودکار (HW+)", "Auto (HW+)"), tr("فقط سخت‌افزاری (HW)", "Hardware (HW)"), tr("نرم‌افزاری (SW)", "Software (SW)"))
    hideUi()
    panel.open(tr("دیکودر", "Decoder"))
    items.forEachIndexed { n, t ->
      panel.radio(t, n == decoder) {
        panel.close()
        decoder = n
        decoderKey.text = decoderLabel()
        prefs.edit().putInt("decoder", n).apply()
        // stop releases the codecs, prepare picks them again at the same position
        player.stop(); player.prepare(); player.play()
      }
    }
    fun use(n: Int) { save(); prefs.edit().putInt("engine", n).apply(); startAlt(player.currentMediaItemIndex) }
    panel.radio(tr("موتور VLC", "VLC engine"), false) { use(1) }
    panel.radio(tr("موتور MPV", "MPV engine"), false) { use(2) }
  }

  private fun introMenu() {
    val now = player.currentPosition
    choose(listOf(tr("شروع تیتراژ همین‌جاست", "Intro starts here"), tr("پایان تیتراژ همین‌جاست", "Intro ends here"), tr("پاک کردن", "Clear"))) { i ->
      if (i == 0) { introStart = now; if (introEnd <= now) introEnd = -1 }
      else if (i == 1) { introEnd = now; if (introStart < 0 || introStart >= now) introStart = 0 }
      else { introStart = -1; introEnd = -1 }
      val intro = introKey()
      prefs.edit().putLong("is_$intro", introStart).putLong("ie_$intro", introEnd).apply()
      toast(tr("ذخیره شد", "Saved"))
    }
  }

  private fun showFrame(ms: Long) {
    previewTime?.text = time(ms)
    if (loadingFrame) return
    loadingFrame = true
    val key = currentKey
    // a preview would download the film a second time
    val scheme = Uri.parse(key).scheme
    if (scheme != "content" && scheme != "file") { loadingFrame = false; return }
    frames.execute {
      val frame = runCatching {
        if (retrieverKey != key) {
          retriever?.release()
          retriever = MediaMetadataRetriever().apply { setDataSource(this@PlayerActivity, Uri.parse(key)) }
          retrieverKey = key
        }
        retriever?.getScaledFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 180)
      }.getOrNull()
      handler.post { loadingFrame = false; previewImage?.setImageBitmap(frame) }
    }
  }

  private fun choose(items: List<String>, f: (Int) -> Unit) {
    hideUi()
    panel.open("")
    items.forEachIndexed { i, t -> panel.item(t) { panel.close(); f(i) } }
  }

  private fun speedPanel() {
    hideUi()
    panel.open(tr("سرعت پخش", "Speed"))
    val v = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)
    panel.chips(v.map { "$it×" }, v.indexOf(player.playbackParameters.speed)) { player.setPlaybackSpeed(v[it]); speedPanel() }
    panel.number(tr("سرعت دلخواه", "Custom"), player.playbackParameters.speed.toDouble(), 0.1, 8.0, 0.05, "×") { player.setPlaybackSpeed(it.toFloat()) }
  }

  private fun tracks(type: Int, again: () -> Unit) {
    var n = 0
    for (g in player.currentTracks.groups.filter { it.type == type }) for (i in 0 until g.length) {
      val f = g.getTrackFormat(i)
      n++
      val title = listOfNotNull(f.label, f.language).joinToString(" - ").ifEmpty { "$n" }
      val order = n - 1
      panel.radio(title, g.isTrackSelected(i)) {
        keepTrack(type == C.TRACK_TYPE_AUDIO, order)
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
          .setTrackTypeDisabled(type, false).setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build()
        view.postDelayed({ again() }, 200)
      }
    }
    panel.radio(tr("خاموش", "Disable"), player.trackSelectionParameters.disabledTrackTypes.contains(type)) {
      keepTrack(type == C.TRACK_TYPE_AUDIO, -1)
      player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(type, true).build()
      view.postDelayed({ again() }, 200)
    }
  }

  private fun keepTrack(audio: Boolean, n: Int) {
    val key = player.currentMediaItem?.mediaId ?: return
    prefs.edit().putInt((if (audio) "ta_" else "ts_") + key, n).apply()
  }

  private var restored = ""
  // put back the audio and subtitle chosen last time for this film
  private fun restoreTracks(t: Tracks) {
    val key = player.currentMediaItem?.mediaId ?: return
    val mark = "$key@${System.identityHashCode(player)}"
    if (restored == mark || t.groups.isEmpty()) return
    restored = mark
    if (!prefs.getBoolean("keepTracks", true)) return
    val p = player.trackSelectionParameters.buildUpon()
    for (type in intArrayOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT)) {
      val saved = prefs.getInt((if (type == C.TRACK_TYPE_AUDIO) "ta_" else "ts_") + key, -2)
      // a subtitle file the user has just added wins over the remembered one
      if (saved == -2 || (type == C.TRACK_TYPE_TEXT && pickExternal)) continue
      if (saved < 0) { p.setTrackTypeDisabled(type, true); continue }
      var n = saved
      for (g in t.groups.filter { it.type == type }) {
        if (n < g.length) { p.setTrackTypeDisabled(type, false).setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, n)); break }
        n -= g.length
      }
    }
    player.trackSelectionParameters = p.build()
  }

  private fun audioPanel() {
    hideUi()
    panel.open(tr("صدا", "Audio Track"))
    tracks(C.TRACK_TYPE_AUDIO) { audioPanel() }
    panel.divider()
    panel.item(tr("بهبود صدا", "Enhance audio")) { enhancer.show() }
    panel.item(tr("اکولایزر", "Equalizer")) { equalizerMenu() }
  }

  private fun exportEmbeddedSubtitle() {
    val source = player.currentMediaItem?.localConfiguration?.uri?.toString()
    if (source == null || Uri.parse(source).scheme?.lowercase() !in listOf("http", "https")) {
      toast(tr("این قابلیت برای لینک مستقیم HTTP/HTTPS است", "Subtitle export requires a direct HTTP/HTTPS video link"))
      return
    }
    toast(tr("در حال بررسی زیرنویس‌های داخلی…", "Scanning embedded subtitles…"))
    subtitleExportExecutor.execute {
      try {
        val tracks = SoftSubtitleExporter.inspect(source)
        runOnUiThread {
          if (isFinishing || isDestroyed) return@runOnUiThread
          if (tracks.isEmpty()) {
            toast(tr("زیرنویس متنی داخلی پیدا نشد", "No embedded text subtitle track found"))
            return@runOnUiThread
          }
          val labels = tracks.map { track ->
            buildString {
              append(track.language.uppercase())
              append(" · ")
              append(track.codec.uppercase())
              if (track.title.isNotBlank()) append(" · ").append(track.title)
            }
          }.toTypedArray()
          AlertDialog.Builder(this)
            .setTitle(tr("انتخاب زیرنویس برای ذخیره", "Choose subtitle to export"))
            .setItems(labels) { _, selected -> saveEmbeddedSubtitle(source, tracks[selected]) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        }
      } catch (error: Throwable) {
        runOnUiThread {
          if (!isFinishing && !isDestroyed)
            toast(tr("بررسی زیرنویس ناموفق بود", "Could not read subtitle tracks") + ": " + (error.message ?: ""))
        }
      }
    }
  }

  private fun saveEmbeddedSubtitle(source: String, track: SoftSubtitleExporter.Track) {
    toast(tr("در حال استخراج زیرنویس…", "Extracting subtitle…"))
    subtitleExportExecutor.execute {
      var saved: Uri? = null
      try {
        val rawName = Uri.parse(source).lastPathSegment.orEmpty().substringBeforeLast('.')
        val safeName = rawName.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_').ifBlank { "video" }
        val language = track.language.replace(Regex("[^A-Za-z0-9_-]+"), "").ifBlank { "und" }
        val values = ContentValues().apply {
          put(MediaStore.MediaColumns.DISPLAY_NAME, "$safeName-$language.srt")
          put(MediaStore.MediaColumns.MIME_TYPE, "application/x-subrip")
          put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Xylen")
          put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val target = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
          ?: error("Could not create the subtitle file")
        saved = target
        val output = contentResolver.openOutputStream(target) ?: error("Could not open the subtitle file")
        val tempSubtitle = File(cacheDir, "xylen-subtitle-${System.nanoTime()}.srt")
        val count = try {
          SoftSubtitleExporter.export(source, track.index, tempSubtitle)
          tempSubtitle.inputStream().use { input -> output.use { input.copyTo(it) } }
          countSrtCues(tempSubtitle)
        } finally {
          tempSubtitle.delete()
        }
        if (count <= 0) error("No subtitle cues were extracted")
        contentResolver.update(target, ContentValues().apply {
          put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null)
        runOnUiThread {
          if (!isFinishing && !isDestroyed)
            toast(tr("زیرنویس در Downloads/Xylen ذخیره شد", "Subtitle saved to Downloads/Xylen") + " ($count)")
        }
      } catch (error: Throwable) {
        saved?.let { runCatching { contentResolver.delete(it, null, null) } }
        runOnUiThread {
          if (!isFinishing && !isDestroyed)
            toast(tr("استخراج زیرنویس ناموفق بود", "Subtitle export failed") + ": " + (error.message ?: ""))
        }
      }
    }
  }

  private fun countSrtCues(file: File): Int =
    Regex("(?m)^\\d+\\s*$").findAll(file.readText(Charsets.UTF_8)).count()

  private fun subtitlePanel() {
    hideUi()
    panel.open(tr("زیرنویس", "Subtitle"))
    tracks(C.TRACK_TYPE_TEXT) { subtitlePanel() }
    panel.item(tr("استخراج زیرنویس داخلی", "Export embedded subtitle")) { panel.close(); exportEmbeddedSubtitle() }
    panel.divider()
    panel.item(tr("باز کردن فایل", "Open")) { panel.close(); startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*"), 3) }
    if (extText != null && extMime != MimeTypes.TEXT_SSA)
      panel.number(tr("هماهنگی", "Synchronization"), delayMs / 1000.0, -600.0, 600.0, 0.1, "s") {
        delayMs = Math.round(it * 1000)
        handler.removeCallbacks(reloadSub); handler.postDelayed(reloadSub, 300)
      }
    fun adjust(key: String, def: Float, lo: Double, hi: Double, title: String) =
      panel.number(title, Math.round(prefs.getFloat(key, def) * 1000) / 10.0, lo, hi, 0.1, "%") {
        prefs.edit().putFloat(key, (it / 100).toFloat()).apply(); styleSubtitles()
      }
    adjust("subSize", 0.053f, 1.0, 30.0, tr("اندازه", "Size"))
    adjust("subBottom", 0.08f, 0.0, 90.0, tr("ارتفاع", "Position"))
    panel.chips(listOf(tr("سفید", "White"), tr("زرد", "Yellow"), tr("آبی", "Cyan")), prefs.getInt("subColor", 0)) { prefs.edit().putInt("subColor", it).apply(); styleSubtitles(); subtitlePanel() }
    panel.check(tr("پس‌زمینه", "Background"), prefs.getBoolean("subBack", false)) { prefs.edit().putBoolean("subBack", it).apply(); styleSubtitles() }
  }

  private fun onOff(on: Boolean) = if (on) tr("روشن", "On") else tr("خاموش", "Off")

  private fun moreMenu() {
    hideUi()
    panel.open(tr("امکانات", "More"))
    val bg = prefs.getBoolean("bg", false)
    fun go(f: () -> Unit): () -> Unit = { panel.close(); f() }
    panel.grid(listOf(
      Tile(Icon.STAR, tr("بهبود", "Enhance")) { enhancer.show() },
      Tile(Icon.TUNE, tr("اکولایزر", "Equalizer"), equalizer?.enabled == true) { equalizerMenu() },
      Tile(Icon.SPEAKER, tr("تقویت صدا", "Boost")) { boostMenu() },
      Tile(Icon.AB, if (pointA < 0) "A-B" else if (pointB < 0) "A-B: B?" else "A-B ✓", pointA >= 0, go { abStep() }),
      Tile(Icon.REPEAT, tr("تکرار", "Repeat"), player.repeatMode != Player.REPEAT_MODE_OFF) { repeatMenu() },
      Tile(Icon.SHUFFLE, tr("تصادفی", "Shuffle"), player.shuffleModeEnabled) { player.shuffleModeEnabled = !player.shuffleModeEnabled; moreMenu() },
      Tile(Icon.TIMER, tr("تایمر خواب", "Sleep")) { sleepMenu() },
      Tile(Icon.HEADPHONES, tr("پس‌زمینه", "Background"), bg) { prefs.edit().putBoolean("bg", !bg).apply(); moreMenu() },
      Tile(Icon.SUB, tr("زیرنویس", "Subtitle")) { subtitlePanel() },
      Tile(Icon.CAMERA, tr("عکس", "Screenshot"), false, go { screenshot() }),
      Tile(Icon.INFO, tr("مشخصات", "Info")) { info() },
      Tile(Icon.CHIP, tr("دیکودر", "Decoder")) { decoderMenu() },
      Tile(Icon.SKIP, tr("تیتراژ", "Intro"), false, go { introMenu() }),
      Tile(Icon.LIST, tr("لیست پخش", "Playlist")) { playlistPanel() },
      Tile(Icon.CLOCK, tr("پرش به زمان", "Go to time"), false, go { goToTime() }),
      Tile(Icon.FRAME, tr("فریم‌به‌فریم", "Frame step")) { framePanel() },
      Tile(Icon.DOUBLE, tr("پرش دوضربه", "Seek step")) { stepPanel() },
      Tile(Icon.PALETTE, tr("رنگ پلیر", "Color"), false, go { pickSkin { restart() } }),
      Tile(Icon.STATS, tr("آمار زنده", "Live stats"), prefs.getBoolean("stats", false)) { prefs.edit().putBoolean("stats", !prefs.getBoolean("stats", false)).apply(); moreMenu() }
    ))
    panel.glass(this) { chrome.applyGlass() }
  }

  private fun playlistPanel() {
    panel.open(tr("لیست پخش", "Playlist"))
    for (i in 0 until player.mediaItemCount)
      panel.radio(title(player.getMediaItemAt(i).mediaId), i == player.currentMediaItemIndex) {
        panel.close(); player.seekTo(i, 0); player.play()
      }
  }

  private fun goToTime() {
    val input = EditText(this).apply { hint = "1:23:45"; setText(time(player.currentPosition)); selectAll() }
    AlertDialog.Builder(this).setTitle(tr("پرش به زمان", "Go to time")).setView(input)
      .setPositiveButton("OK") { _, _ ->
        val parts = input.text.toString().trim().split(":").map { it.toLongOrNull() }
        if (parts.size <= 3 && parts.all { it != null && it >= 0 }) {
          val seconds = parts.fold(0L) { sum, v -> sum * 60 + v!! }
          player.seekTo((seconds * 1000).coerceAtMost(player.duration.coerceAtLeast(0)))
        } else toast(tr("زمان نادرست است", "Invalid time"))
      }
      .setNegativeButton(android.R.string.cancel, null).show()
  }

  private fun framePanel() {
    player.pause()
    panel.open(tr("فریم‌به‌فریم", "Frame step"))
    fun step(sign: Int) {
      val frame = 1000.0 / (if (fps > 0) fps else 30f)
      player.seekTo((player.currentPosition + sign * Math.ceil(frame).toLong()).coerceAtLeast(0))
    }
    panel.item(tr("فریم بعد", "Next frame")) { step(1) }
    panel.item(tr("فریم قبل", "Previous frame")) { step(-1) }
    panel.item(tr("عکس از این فریم", "Screenshot this frame")) { screenshot() }
  }

  private fun stepPanel() {
    panel.open(tr("پرش با دو ضربه", "Double-tap seek"))
    val steps = listOf(5, 10, 15, 30, 60)
    panel.chips(steps.map { "$it " + tr("ثانیه", "s") }, steps.indexOf(prefs.getInt("step", 10))) { prefs.edit().putInt("step", steps[it]).apply(); stepPanel() }
  }

  private fun repeatMenu() {
    panel.open(tr("تکرار پخش", "Repeat"))
    val modes = intArrayOf(Player.REPEAT_MODE_OFF, Player.REPEAT_MODE_ONE, Player.REPEAT_MODE_ALL)
    panel.chips(listOf(tr("خاموش", "Off"), tr("همین ویدیو", "This video"), tr("همه", "All")), modes.indexOf(player.repeatMode)) { player.repeatMode = modes[it]; repeatMenu() }
  }

  private var boost = 0.0
  private fun boostMenu() {
    panel.open(tr("تقویت صدا", "Volume boost"))
    panel.number(tr("تقویت", "Boost"), boost, 0.0, 30.0, 0.5, " dB") { setBoost(it) }
  }

  private fun abStep() {
    val now = player.currentPosition
    if (pointA < 0) { pointA = now; toast("A " + time(now)) }
    else if (pointB < 0 && now > pointA) { pointB = now; player.seekTo(pointA); toast("B " + time(now)) }
    else { pointA = -1; pointB = -1; toast("A-B " + tr("خاموش", "off")) }
  }

  private var sleepChoice = 0
  private fun sleepMenu() {
    panel.open(tr("تایمر خواب", "Sleep timer"))
    val minutes = intArrayOf(15, 30, 45, 60, 90)
    val items = listOf(tr("خاموش", "Off")) + minutes.map { "$it " + tr("دقیقه", "min") } + tr("آخر ویدیو", "End of video")
    panel.chips(items, sleepChoice) { i ->
      sleepChoice = i
      handler.removeCallbacks(sleep)
      player.pauseAtEndOfMediaItems = i == items.lastIndex
      if (i in 1..minutes.size) handler.postDelayed(sleep, minutes[i - 1] * 60000L)
      sleepMenu()
    }
    panel.item(tr("زمان دلخواه (دقیقه)", "Custom minutes")) {
      panel.ask(tr("دقیقه", "Minutes"), "20") {
        sleepChoice = -1
        handler.removeCallbacks(sleep); player.pauseAtEndOfMediaItems = false
        if (it > 0) handler.postDelayed(sleep, (it * 60000).toLong())
        toast(tr("تنظیم شد", "Set"))
      }
    }
  }

  private fun styleSubtitles() {
    val v = view.subtitleView ?: return
    val color = intArrayOf(Color.WHITE, Color.YELLOW, Color.CYAN)[prefs.getInt("subColor", 0)]
    val back = if (prefs.getBoolean("subBack", false)) 0xAA000000.toInt() else Color.TRANSPARENT
    v.setApplyEmbeddedStyles(false)
    v.setStyle(CaptionStyleCompat(color, back, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null))
    v.setFractionalTextSize(prefs.getFloat("subSize", 0.053f))
    v.setBottomPaddingFraction(prefs.getFloat("subBottom", 0.08f))
  }

  private var preset = -1
  private fun equalizerMenu() {
    hideUi()
    runCatching {
      val q = equalizer ?: Equalizer(0, player.audioSessionId).also { equalizer = it }
      panel.open(tr("اکولایزر", "Equalizer"))
      panel.toggle(tr("فعال", "Enabled"), q.enabled) { q.setEnabled(it) }
      val names = (0 until q.numberOfPresets).map { q.getPresetName(it.toShort()) }
      panel.chips(names, preset) { q.usePreset(it.toShort()); q.setEnabled(true); preset = it; equalizerMenu() }
      panel.divider()
      val range = q.bandLevelRange
      val count = q.numberOfBands.toInt()
      val labels = (0 until count).map { val hz = q.getCenterFreq(it.toShort()) / 1000; if (hz >= 1000) "${hz / 1000}k" else "$hz" }
      panel.bands(labels, range[0].toInt(), range[1].toInt(), (0 until count).map { q.getBandLevel(it.toShort()).toInt() }) { band, level ->
        q.setBandLevel(band.toShort(), level.toShort()); q.setEnabled(true); preset = -1
      }
    }.onFailure { toast(tr("در این گوشی پشتیبانی نمی‌شود", "Not supported on this phone")) }
  }

  private fun grab(w: Int, h: Int, done: (Bitmap?) -> Unit) {
    val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val v = view.videoSurfaceView
    if (v is SurfaceView && v.holder.surface.isValid)
      // throws while the surface has no picture yet
      runCatching { PixelCopy.request(v, bitmap, { done(if (it == PixelCopy.SUCCESS) bitmap else null) }, handler) }.onFailure { done(null) }
    else done(null)
  }

  private fun switchSurface() {
    if (textured != prefs.getBoolean("enPic", false)) restart()
  }

  private fun restart() {
    save()
    intent.putExtra("i", player.currentMediaItemIndex)
    intent.putExtra("repeat", player.repeatMode).putExtra("shuffle", player.shuffleModeEnabled)
    recreate()
  }

  private fun screenshot() {
    val size = player.videoSize
    if (size.width == 0) return
    grab(size.width, size.height) { shot ->
      val ok = shot != null && runCatching {
        val values = ContentValues().apply {
          put(MediaStore.Images.Media.DISPLAY_NAME, "xylen_${System.currentTimeMillis()}.png")
          put(MediaStore.Images.Media.MIME_TYPE, "image/png")
          put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Xylen")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
        contentResolver.openOutputStream(uri)!!.use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
      }.isSuccess
      toast(if (ok) tr("ذخیره شد", "Saved") else tr("ناموفق", "Failed"))
    }
  }

  private fun info() {
    val f = player.videoFormat
    val processing = if (processingOffsetAverageUs.isNaN()) "—" else "${processingOffsetAverageUs.toLong()} µs/frame"
    val text = "${name.text}\n\n${f?.width ?: "?"} × ${f?.height ?: "?"}\n${f?.sampleMimeType ?: ""}\n${time(player.duration)}\n${f?.frameRate ?: "?"} fps\n$decoderName (init ${decoderInitializationMs}ms)\n${hevc10()}\n" +
      "Decoder dropped frames: $droppedFramesTotal\nFrame processing offset: $processing\nDisplay: ${screenRate()}Hz"
    panel.open(tr("مشخصات ویدیو", "Video info")); panel.note(text)
  }

  @Deprecated("back") override fun onBackPressed() { if (panel.isOpen) panel.close() else if (!locked) super.onBackPressed() }

  private fun save() {
    val key = player.currentMediaItem?.mediaId ?: return
    val pos = player.currentPosition
    if (player.duration <= 0) return
    prefs.edit().putLong(key, if (pos < player.duration - 5000) pos else 0).apply()
  }
  override fun onPictureInPictureModeChanged(pip: Boolean, c: Configuration) { if (pip) {
      val keep = zoom; applyZoom(1f); zoom = keep
      ui.visibility = View.GONE; osd.visibility = View.GONE; skipButton?.visibility = View.GONE
      level.visibility = View.GONE; stats.visibility = View.GONE; restartChip.visibility = View.GONE
    } else view.postDelayed({ applyMode() }, 300)
  }
  private var audioOnly = false
  private fun videoDecoding(on: Boolean) {
    audioOnly = !on
    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !on).build()
  }
  private fun keepAwake(on: Boolean) =
    if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
  override fun onStart() { super.onStart(); if (::player.isInitialized && audioOnly) videoDecoding(true) }
  override fun onStop() {
    super.onStop()
    if (!::player.isInitialized) return
    save()
    if (isFinishing || !prefs.getBoolean("bg", false)) player.pause() else videoDecoding(false)
  }
  override fun onDestroy() { super.onDestroy(); handler.removeCallbacksAndMessages(null); if (!::player.isInitialized) { frames.shutdown(); return }; frames.execute { retriever?.release() }; frames.shutdown(); equalizer?.release(); booster?.release(); player.release(); voice.live?.close() }
}
