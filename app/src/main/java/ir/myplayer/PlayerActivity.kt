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
  private var retriever: MediaMetadataRetriever? = null
  private var retrieverKey = ""
  private var loadingFrame = false
  private var pointA = -1L
  private var pointB = -1L
  private var remaining = false
  private var extText: String? = null
  private var extMime = MimeTypes.APPLICATION_SUBRIP
  private var delayMs = 0L
  private var subScale = 1.0
  private var equalizer: Equalizer? = null
  private var booster: LoudnessEnhancer? = null
  // smoothness
  private var fps = 0f
  private var lastPts = -1L
  private val deltas = ArrayList<Long>()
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

  private val frameClock = VideoFrameMetadataListener { pts, _, _, _ ->
    synchronized(deltas) {
    if (lastPts >= 0 && pts > lastPts && pts - lastPts < 200000 && deltas.size < 41) {
      deltas.add(pts - lastPts)
      if (deltas.size == 41) {
        val median = deltas.sorted()[20]
        handler.post { fps = 1000000f / median; matchRefreshRate() }
      }
    }
    lastPts = pts
    }
  }

  // run the screen at a whole multiple of the video's frame rate, otherwise frames stay on screen unevenly
  private fun matchRefreshRate() {
    if (fps <= 0) return
    // measured values such as 59.99 or 23.98 are close enough to the standard rates
    val rate = if (Math.abs(fps - Math.round(fps)) < 0.1f) Math.round(fps).toFloat() else fps
    @Suppress("DEPRECATION") val screen = windowManager.defaultDisplay
    val current = screen.mode
    val best = screen.supportedModes.filter {
      val times = Math.round(it.refreshRate / rate)
      it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight &&
        times >= 1 && Math.abs(it.refreshRate - times * rate) < 0.8f
    }.maxByOrNull { it.refreshRate }
    if (best != null) window.attributes = window.attributes.also { it.preferredDisplayModeId = best.modeId }
    // the video surface states its rate too; some phones only listen to this
    val surface = (view.videoSurfaceView as? SurfaceView)?.holder?.surface
    if (Build.VERSION.SDK_INT >= 30 && surface != null && surface.isValid)
      runCatching { surface.setFrameRate(rate, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE) }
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
  private val reloadSub = Runnable { loadSubtitle() }
  private val abLoop = object : Runnable {
    override fun run() {
      if (pointB > pointA && pointA >= 0 && player.currentPosition >= pointB) player.seekTo(pointA)
      handler.postDelayed(this, 200)
    }
  }

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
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
      else all
    }
    val factory = object : DefaultRenderersFactory(this) {
      override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
        DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf<AudioProcessor>(voice))
          .setEnableFloatOutput(enableFloatOutput).setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams).build()
    }
    val renderers = factory.setMediaCodecSelector(selector).setEnableDecoderFallback(true)
      .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
    player = ExoPlayer.Builder(this, renderers).setSeekBackIncrementMs(10000).setSeekForwardIncrementMs(10000).build()
    player.setAudioAttributes(AudioAttributes.DEFAULT, true)
    textured = prefs.getBoolean("enPic", false)
    view = layoutInflater.inflate(R.layout.player_view, null) as PlayerView
    player.addAnalyticsListener(object : AnalyticsListener {
      override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
        this@PlayerActivity.decoderName = decoderName
      }
      override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) { onDrops(droppedFrames) }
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
      override fun onRenderedFirstFrame() { matchRefreshRate() }
      override fun onIsPlayingChanged(on: Boolean) { setIcon(playBtn, if (on) Icon.PAUSE else Icon.PLAY); poke() }
      override fun onTracksChanged(t: Tracks) {
        val video = t.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        if (video.isNotEmpty() && video.none { it.isSelected }) showProblem(tr("هیچ دیکودری تصویر این فیلم را پخش نمی‌کند", "No decoder can play this picture"))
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
          fps = 0f; synchronized(deltas) { lastPts = -1; deltas.clear() }
          currentKey = key
          pointA = -1; pointB = -1; extText = null; delayMs = 0; subScale = 1.0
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
  private lateinit var playBtn: View
  private val handler = Handler(Looper.getMainLooper())
  private val hide = Runnable { if (player.isPlaying) hideUi() }
  private lateinit var topBar: View
  private lateinit var bottomBar: View
  private fun hideUi() = ui.fadeOut()
  private val hideOsd = Runnable { osd.visibility = View.GONE }
  private var refresh = {}
  private val tick = object : Runnable { override fun run() { refresh(); handler.postDelayed(this, 500) } }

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
  private fun poke() { ui.fadeIn(); if (!locked) { topBar.fadeIn(-dp(24).toFloat()); bottomBar.fadeIn(dp(24).toFloat()) }; handler.removeCallbacks(hide); handler.postDelayed(hide, 4000) }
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

  private fun setIcon(v: View, d: String) {
    val play = v === playBtn
    val shape = if (play && d == Icon.PAUSE) Icon.PAUSE_BOLD else d
    val icon = Icon(shape, shape == Icon.PLAY || shape == Icon.PAUSE_BOLD || shape == Icon.PREV || shape == Icon.NEXT)
    if (play) icon.tint(Color.BLACK)
    v.foreground = InsetDrawable(icon, v.layoutParams.width / if (play) 5 else 4)
  }

  private fun decoderLabel() = when (decoder) { 1 -> "HW"; 2 -> "SW"; else -> "HW+" }

  // design 2 (MX style): flat bars, text buttons, blue round play button
  private fun buildUi(root: FrameLayout) {
    val direction = if (isFa) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
    fun label(t: String, sp: Float) = TextView(this).apply { text = t; textSize = sp; setTextColor(Color.WHITE); gravity = Gravity.CENTER; typeface = face }
    fun pill(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    // a 44dp text button
    fun word(t: String, f: () -> Unit) = label(t, 14f).apply {
      setTypeface(face, Typeface.BOLD); minWidth = dp(44); maxLines = 1
      setPadding(dp(10), 0, dp(10), 0); contentDescription = t
      layoutParams = LinearLayout.LayoutParams(-2, dp(44))
      setOnClickListener { f(); poke() }
    }
    // a round icon button
    fun round(d: String, size: Int, what: String, f: () -> Unit) = View(this).apply {
      layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { setMargins(dp(2), 0, dp(2), 0) }
      contentDescription = what
      setOnClickListener { f(); poke() }
      pressable()
    }

    // an icon button, its name shows on long press
    fun tool(d: String, what: String, f: () -> Unit) = round(d, 44, what, f).apply {
      foreground = InsetDrawable(Icon(d), dp(10)); tooltipText = what
    }

    ui = FrameLayout(this)

    val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; layoutDirection = direction; setPadding(dp(16), dp(10), dp(16), dp(10)); setBackgroundColor(skin.bar) }
    name = label("", 15f).apply { setTypeface(face, Typeface.BOLD); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; gravity = Gravity.START; setPadding(dp(8), 0, dp(8), 0) }
    top.addView(tool(if (isFa) Icon.BACK_RTL else Icon.BACK, tr("بازگشت", "Back")) { finish() })
    top.addView(name, LinearLayout.LayoutParams(0, -2, 1f))
    decoderKey = word(decoderLabel()) { decoderMenu() }
    top.addView(decoderKey)
    top.addView(tool(Icon.AUDIO, tr("صدا", "Audio")) { audioPanel() })
    top.addView(tool(Icon.SUB, tr("زیرنویس", "Subtitle")) { subtitlePanel() })
    top.addView(tool(Icon.MORE, tr("امکانات", "More")) { moreMenu() })

    val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; background = pill(0xAA000000.toInt(), 24); setPadding(dp(6), dp(6), dp(6), dp(6)) }
    speedKey = word("1×") { speedPanel() }
    val shot = tool(Icon.CAMERA, tr("عکس", "Screenshot")) { screenshot() }
    val turn = tool(Icon.ROTATE, tr("چرخش", "Rotate")) { requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE }
    listOf(speedKey, shot, turn).forEachIndexed { i, v -> column.addView(v, LinearLayout.LayoutParams(-1, dp(44)).apply { if (i > 0) topMargin = dp(6) }) }

    val bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_LTR; setPadding(dp(16), dp(6), dp(16), dp(10)); setBackgroundColor(skin.bar) }
    val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    val cur = label("0:00", 12f).apply { setTextColor(ACCENT) }; val dur = label("0:00", 12f)
    val seek = SeekBar(this).apply {
      max = 1000; progressDrawable = seekTrack(this@PlayerActivity)
      thumb = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ACCENT); setSize(dp(12), dp(12)) }
      splitTrack = false; setPadding(dp(12), 0, dp(12), 0)
    }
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
    line.addView(cur); line.addView(seek, LinearLayout.LayoutParams(0, dp(32), 1f)); line.addView(dur)

    val tools = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    val prev = round(Icon.PREV, 44, tr("قبلی", "Previous")) { player.seekToPreviousMediaItem() }
    playBtn = round(Icon.PLAY, 64, tr("پخش و توقف", "Play/Pause")) { if (player.isPlaying) player.pause() else player.play() }
    playBtn.background = pill(ACCENT, 32)
    val next = round(Icon.NEXT, 44, tr("بعدی", "Next")) { player.seekToNextMediaItem() }
    setIcon(prev, Icon.PREV); setIcon(playBtn, Icon.PLAY); setIcon(next, Icon.NEXT)
    val unlock = round(Icon.UNLOCK, 48, tr("باز کردن قفل", "Unlock")) {}
    unlock.background = pill(0xAA000000.toInt(), 24); setIcon(unlock, Icon.UNLOCK); unlock.visibility = View.GONE
    val lock = tool(Icon.LOCK, tr("قفل صفحه", "Lock")) {}
    lock.setOnClickListener {
      locked = true; top.visibility = View.GONE; column.visibility = View.GONE; bottom.visibility = View.GONE
      restartChip.visibility = View.GONE; unlock.visibility = View.VISIBLE; poke()
    }
    unlock.setOnClickListener { locked = false; top.visibility = View.VISIBLE; column.visibility = View.VISIBLE; bottom.visibility = View.VISIBLE; unlock.visibility = View.GONE; poke() }
    val fit = tool(Icon.FIT, tr("اندازه‌ی تصویر", "Picture size")) { mode = (mode + 1) % 4; zoom = 1f; applyMode(); saveView(); toast(modes()[mode]) }
    fit.setOnLongClickListener {
      val ratios = arrayOf(tr("پیش‌فرض", "Default"), "1:1", "4:3", "16:9", "16:10", "2.21:1", "2.35:1", "2.39:1", "5:4")
      val items = modes() + ratios.map { tr("نسبت", "Ratio") + ": " + it }
      choose(items.toList()) { w ->
        if (w < 4) mode = w else aspect = w - 4
        zoom = 1f; applyMode(); saveView(); toast(items[w])
      }
      panel.number(tr("اندازه‌ی تصویر", "Picture size"), Math.round(zoom * 100).toDouble(), 25.0, 400.0, 1.0, "%") { applyZoom((it / 100).toFloat()); saveView() }
      true
    }
    tools.addView(lock)
    tools.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
    tools.addView(prev); tools.addView(playBtn); tools.addView(next)
    tools.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
    tools.addView(fit)
    tools.addView(tool(Icon.PIP, tr("تصویر در تصویر", "Picture in picture")) { enterPictureInPictureMode(PictureInPictureParams.Builder().build()) })
    bottom.addView(line); bottom.addView(tools)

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
        stats.text = "${f?.width ?: "?"}×${f?.height ?: "?"}  ${if (fps > 0) Math.round(fps) else "?"}fps\n$decoderName\n" +
          "dropped: ${player.videoDecoderCounters?.droppedBufferCount ?: 0}\nscreen: ${Math.round(screenRate())}Hz\nbuffer: ${player.totalBufferedDuration / 1000}s"
      }
    }

    topBar = top; bottomBar = bottom
    ui.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
    ui.addView(column, FrameLayout.LayoutParams(dp(64), -2, Gravity.TOP or Gravity.RIGHT).apply { topMargin = dp(80); rightMargin = dp(14) })
    ui.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
    ui.addView(unlock, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER_VERTICAL or Gravity.LEFT).apply { leftMargin = dp(14) })
    osd = label("", 20f).apply { background = pill(0xBB000000.toInt(), 40); setPadding(dp(22), dp(12), dp(22), dp(12)); visibility = View.GONE }
    root.addView(ui)
    // keep the buttons clear of the camera while the video goes under it
    ui.setOnApplyWindowInsetsListener { v, insets ->
      val c = insets.displayCutout
      v.setPadding(c?.safeInsetLeft ?: 0, c?.safeInsetTop ?: 0, c?.safeInsetRight ?: 0, c?.safeInsetBottom ?: 0)
      insets
    }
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
    root.addView(stats, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.LEFT).apply { topMargin = dp(80); leftMargin = dp(24) })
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
    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    val now = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
    if (up && now == max) setBoost((boost + 1.5).coerceAtMost(15.0))
    else if (!up && boost > 0) setBoost((boost - 1.5).coerceAtLeast(0.0))
    else audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (up) 1 else -1, 0)
    val percent = audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max + Math.round(boost / 15 * 100).toInt()
    showLevel(tr("صدا", "Volume") + "\n$percent%", percent / 200f, true)
  }

  private fun changeBrightness(up: Boolean) {
    window.attributes = window.attributes.also {
      val now = if (it.screenBrightness < 0) 0.5f else it.screenBrightness
      it.screenBrightness = (now + if (up) 0.05f else -0.05f).coerceIn(0.02f, 1f)
      showLevel(tr("نور", "Brightness") + "\n${(it.screenBrightness * 100).toInt()}%", it.screenBrightness, false)
    }
  }

  override fun onActivityResult(c: Int, r: Int, data: Intent?) {
    val u = data?.data ?: return
    val name = contentResolver.query(u, null, null, null, null)?.use {
      it.moveToFirst(); it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) } ?: ""
    val bytes = contentResolver.openInputStream(u)?.use { it.readBytes() } ?: return
    val utf16 = bytes.size >= 2 && ((bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) || (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()))
    var text = String(bytes, if (utf16) Charsets.UTF_16 else Charsets.UTF_8)
    if (!utf16 && text.contains('\uFFFD')) text = String(bytes, Charset.forName("windows-1256"))
    text = text.removePrefix("\uFEFF")
    extText = text
    extMime = mime(name)
    delayMs = 0; subScale = 1.0
    loadSubtitle()
  }

  private fun mime(n: String) = if (n.endsWith(".vtt", true)) MimeTypes.TEXT_VTT else if (n.endsWith(".ass", true) || n.endsWith(".ssa", true)) MimeTypes.TEXT_SSA else MimeTypes.APPLICATION_SUBRIP

  private fun shifted(text: String): String {
    val stamp = Regex("(?:(\\d+):)?(\\d{2}):(\\d{2})([,.])(\\d{3})")
    return text.lines().joinToString("\n") { row ->
      if (!row.contains("-->")) row else stamp.replace(row) { m ->
        val (h, min, sec, sep, ms) = m.destructured
        val t = ((h.toLongOrNull() ?: 0L) * 3600000 + min.toLong() * 60000 + sec.toLong() * 1000 + ms.toLong()).let { Math.round(it * subScale) + delayMs }.coerceAtLeast(0)
        "%02d:%02d:%02d%s%03d".format(java.util.Locale.US, t / 3600000, t / 60000 % 60, t / 1000 % 60, sep, t % 1000)
      }
    }
  }

  private fun loadSubtitle() {
    val source = extText ?: return
    val id = currentKey.hashCode()
    File(filesDir, "sub_$id").writeText(source)
    prefs.edit().putString("sm_$currentKey", extMime).putLong("sd_$currentKey", delayMs).putFloat("sr_$currentKey", subScale.toFloat()).apply()
    val file = File(cacheDir, "sub_$id").apply { writeText(shifted(source)) }
    val sub = MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(file)).setId("ext").setMimeType(extMime).setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
    val i = player.currentMediaItemIndex
    val pos = player.currentPosition
    val items = (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }.toMutableList()
    items[i] = items[i].buildUpon().setSubtitleConfigurations(listOf(sub)).build()
    pickExternal = true
    player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
      .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).clearOverridesOfType(C.TRACK_TYPE_TEXT).build()
    // replaceMediaItem does not reload subtitles; rebuild the playlist instead
    player.setMediaItems(items, i, pos)
    player.prepare()
    player.seekTo(i, pos)
    player.play()
  }

  private fun smartSync() {
    if (extText != null && extMime == MimeTypes.TEXT_SSA) return toast(tr("برای ASS پشتیبانی نمی‌شود", "ASS is not supported"))
    val key = currentKey
    autoSync(Uri.parse(key), extText) { cues, fit ->
      if (key != currentKey) return@autoSync
      // a subtitle from inside the video becomes a separate one, so that it can be shifted
      if (extText == null || fit.rewritten) { extText = toSrt(cues); extMime = MimeTypes.APPLICATION_SUBRIP }
      delayMs = if (fit.rewritten) 0 else fit.offsetMs
      subScale = if (fit.rewritten) 1.0 else fit.scale
      loadSubtitle()
    }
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
    val saved_scale = prefs.getFloat("sr_$key", 1f)
    subScale = if (saved_scale == 1f) 1.0 else saved_scale.toDouble()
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
      panel.radio(title, g.isTrackSelected(i)) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
          .setTrackTypeDisabled(type, false).setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build()
        view.postDelayed({ again() }, 200)
      }
    }
    panel.radio(tr("خاموش", "Disable"), player.trackSelectionParameters.disabledTrackTypes.contains(type)) {
      player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(type, true).build()
      view.postDelayed({ again() }, 200)
    }
  }

  private fun audioPanel() {
    hideUi()
    panel.open(tr("صدا", "Audio Track"))
    tracks(C.TRACK_TYPE_AUDIO) { audioPanel() }
    panel.divider()
    panel.item(tr("بهبود صدا", "Enhance audio")) { enhancer.show() }
    panel.item(tr("اکولایزر", "Equalizer")) { equalizerMenu() }
  }

  private fun subtitlePanel() {
    hideUi()
    panel.open(tr("زیرنویس", "Subtitle"))
    tracks(C.TRACK_TYPE_TEXT) { subtitlePanel() }
    panel.divider()
    panel.item(tr("هماهنگی خودکار با هوش مصنوعی", "Auto sync (AI)")) { panel.close(); smartSync() }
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
      PixelCopy.request(v, bitmap, { done(if (it == PixelCopy.SUCCESS) bitmap else null) }, handler)
    else done(null)
  }

  private fun switchSurface() {
    if (textured != prefs.getBoolean("enPic", false)) restart()
  }

  private fun restart() {
    save()
    intent.putExtra("i", player.currentMediaItemIndex)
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
    val text = "${name.text}\n\n${f?.width ?: "?"} × ${f?.height ?: "?"}\n${f?.sampleMimeType ?: ""}\n${time(player.duration)}\n${f?.frameRate ?: "?"} fps\n$decoderName\n${hevc10()}\n" + tr("فریم‌های جاافتاده: ", "Dropped frames: ") + (player.videoDecoderCounters?.droppedBufferCount ?: 0)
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
  override fun onStop() { super.onStop(); if (!::player.isInitialized) return; save(); if (isFinishing || !prefs.getBoolean("bg", false)) player.pause() }
  override fun onDestroy() { super.onDestroy(); handler.removeCallbacksAndMessages(null); if (!::player.isInitialized) { frames.shutdown(); return }; frames.execute { retriever?.release() }; frames.shutdown(); equalizer?.release(); booster?.release(); player.release(); voice.live?.close() }
}
