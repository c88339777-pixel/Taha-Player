package ir.myplayer

import android.app.*
import android.content.*
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.media.AudioManager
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
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.SeekParameters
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
  private companion object {
    const val DOOM_GREEN = 0xFF00E676.toInt()
    const val DOOM_GLOW = 0xFF69F0AE.toInt()
    const val DOOM_DARK = 0xFF050806.toInt()
    const val DOOM_PANEL = 0xB808120C.toInt()
    const val DOOM_BORDER = 0x5500E676.toInt()
  }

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
  private var equalizer: Equalizer? = null
  private var booster: LoudnessEnhancer? = null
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
    uris = intent.getParcelableArrayListExtra<Uri>("uris")!!
    decoder = prefs.getInt("decoder", 0)
    val selector = MediaCodecSelector { type, secure, tunneling ->
      val all = MediaCodecSelector.DEFAULT.getDecoderInfos(type, secure, tunneling)
      if (!type.startsWith("video/")) all
      else if (decoder == 0) all.sortedByDescending { it.hardwareAccelerated }
      else if (decoder == 1) all.filter { it.hardwareAccelerated }.ifEmpty { all }
      else all.sortedBy { it.hardwareAccelerated }
    }
    val factory = object : DefaultRenderersFactory(this) {
      override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
        DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf<AudioProcessor>(voice))
          .setEnableFloatOutput(enableFloatOutput).setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams).build()
    }
    val renderers = factory.setMediaCodecSelector(selector).setEnableDecoderFallback(true)
      .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
    val loadControl = DefaultLoadControl.Builder()
      .setBufferDurationsMs(15_000, 50_000, 1_500, 3_000)
      .build()
    player = ExoPlayer.Builder(this, renderers)
      .setLoadControl(loadControl)
      .setSeekBackIncrementMs(10000)
      .setSeekForwardIncrementMs(10000)
      .build()
    player.setAudioAttributes(AudioAttributes.DEFAULT, true)
    textured = prefs.getBoolean("enPic", false)
    view = layoutInflater.inflate(R.layout.player_view, null) as PlayerView
    player.addAnalyticsListener(object : AnalyticsListener {
      override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
        this@PlayerActivity.decoderName = decoderName
      }
    })
    view.player = player; view.useController = false
    val root = FrameLayout(this).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR; setBackgroundColor(DOOM_DARK) }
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
      override fun onIsPlayingChanged(on: Boolean) { setIcon(playBtn, if (on) Icon.PAUSE else Icon.PLAY); poke() }
      override fun onTracksChanged(t: Tracks) {
        if (!pickExternal) return
        val g = t.groups.firstOrNull { it.type == C.TRACK_TYPE_TEXT && it.getTrackFormat(0).id?.endsWith("ext") == true } ?: return
        pickExternal = false
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
          .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, 0)).build()
      }
      override fun onMediaItemTransition(m: MediaItem?, reason: Int) {
        val key = m?.mediaId ?: return
        if (key != currentKey) {
          currentKey = key
          pointA = -1; pointB = -1; extText = null; delayMs = 0
          restore(key)
        }
        name.text = contentResolver.query(Uri.parse(key), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else "" }
        prefs.edit().putString("last", key).apply()
        val pos = prefs.getLong(key, 0)
        if (pos > 0) player.seekTo(pos)
      }
    })
    player.setMediaItems(uris.map { MediaItem.Builder().setUri(it).setMediaId(it.toString()).build() }, intent.getIntExtra("i", 0), 0)
    if (textured) player.setVideoEffects(listOf(Fx))
    player.addListener(object : Player.Listener {
      override fun onPlayerError(error: PlaybackException) {
        if (!textured) return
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
  private lateinit var playBtn: TextView
  private val handler = Handler(Looper.getMainLooper())
  private val hide = Runnable { if (player.isPlaying) ui.visibility = View.GONE }
  private val hideOsd = Runnable { osd.visibility = View.GONE }
  private var refresh = {}
  private val tick = object : Runnable { override fun run() { refresh(); handler.postDelayed(this, 500) } }

  private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
  private fun round(c: Int, stroke: Int = DOOM_BORDER) = GradientDrawable().apply {
    setColor(c)
    cornerRadius = dp(40).toFloat()
    setStroke(dp(1), stroke)
  }
  private fun time(ms: Long): String { val s = ms.coerceAtLeast(0) / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }
  private fun poke() { ui.visibility = View.VISIBLE; handler.removeCallbacks(hide); handler.postDelayed(hide, 4000) }
  private fun toast(s: String, big: Boolean = false) {
    osd.text = s; osd.textSize = if (big) 40f else 19f
    osd.setTextColor(if (big) DOOM_GLOW else Color.WHITE)
    osd.background = if (big) null else round(DOOM_PANEL, DOOM_GREEN)
    osd.setShadowLayer(if (big) 10f else 0f, 0f, 0f, DOOM_DARK)
    (osd.layoutParams as FrameLayout.LayoutParams).apply {
      gravity = if (big) Gravity.CENTER else Gravity.CENTER_HORIZONTAL or Gravity.TOP
      topMargin = if (big) 0 else dp(90)
    }
    osd.requestLayout()
    osd.visibility = View.VISIBLE; handler.removeCallbacks(hideOsd); handler.postDelayed(hideOsd, 900)
  }

  private fun setIcon(v: TextView, d: String) {
    val pad = v.layoutParams.width / 4
    v.foreground = InsetDrawable(Icon(d, d == Icon.PLAY || d == Icon.PREV || d == Icon.NEXT), pad)
  }

  private fun buildUi(root: FrameLayout) {
    fun label(t: String, sp: Float) = TextView(this).apply { text = t; textSize = sp; setTextColor(Color.WHITE); gravity = Gravity.CENTER }
    fun key(t: String, size: Int, f: () -> Unit) = label("", 13f).apply {
      setOnClickListener { f(); poke() }
      layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { setMargins(dp(5), 0, dp(5), 0) }
      if (t.length > 4) setIcon(this, t) else {
        text = t
        setTextColor(DOOM_GLOW)
        background = round(DOOM_PANEL, DOOM_BORDER)
      }
    }
    ui = FrameLayout(this)
    val top = LinearLayout(this).apply {
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(8), dp(14), dp(8), dp(8))
      setBackgroundColor(0x66050806)
    }
    name = label("", 16f).apply { maxLines = 1; gravity = Gravity.START; setTextColor(0xFFF0FDF4.toInt()) }
    top.addView(key(Icon.BACK, 46) { finish() })
    top.addView(name, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
    top.addView(key(Icon.AUDIO, 44) { audioPanel() })
    top.addView(key(Icon.SUB, 44) { subtitlePanel() })
    top.addView(key(if (decoder == 2) "SW" else if (decoder == 1) "HW" else "HW+", 46) { decoderMenu() })
    top.addView(key(Icon.MORE, 44) { moreMenu() })

    val mid = LinearLayout(this).apply { gravity = Gravity.CENTER }
    playBtn = key(Icon.PLAY, 62) { if (player.isPlaying) player.pause() else player.play() }.apply {
      background = round(0xCC00E676.toInt(), DOOM_GLOW)
    }
    mid.addView(key(Icon.PREV, 48) { player.seekToPreviousMediaItem() })
    mid.addView(playBtn)
    mid.addView(key(Icon.NEXT, 48) { player.seekToNextMediaItem() })

    val quick = LinearLayout(this).apply { setPadding(dp(8), 0, dp(8), 0) }
    fun dot(t: String, f: () -> Unit) = quick.addView(key(t, 44, f).apply { background = round(DOOM_PANEL, DOOM_BORDER) })
    dot(Icon.TUNE) { enhancer.show() }
    dot("1×") { speedPanel() }
    dot(Icon.CAMERA) { screenshot() }
    dot(Icon.HEADPHONES) { val on = !prefs.getBoolean("bg", false); prefs.edit().putBoolean("bg", on).apply(); toast(tr("پخش در پس‌زمینه: ", "Background play: ") + if (on) tr("روشن", "On") else tr("خاموش", "Off")) }
    dot(Icon.ROTATE) { requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE }

    val bottom = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(12), dp(8), dp(12), dp(16))
      setBackgroundColor(0xA6050806)
    }
    val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    val cur = label("0:00", 13f).apply { setTextColor(DOOM_GLOW) }
    val dur = label("0:00", 13f).apply { setTextColor(0xFFCBD5E1.toInt()) }
    val seek = SeekBar(this).apply {
      max = 1000
      progressTintList = ColorStateList.valueOf(DOOM_GREEN)
      progressBackgroundTintList = ColorStateList.valueOf(0x44FFFFFF)
      thumbTintList = ColorStateList.valueOf(DOOM_GLOW)
    }
    seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { if (user && player.duration > 0) { player.seekTo(player.duration * p / 1000); showFrame(player.duration * p / 1000); poke() } }
      override fun onStartTrackingTouch(s: SeekBar) { player.setSeekParameters(SeekParameters.CLOSEST_SYNC); preview?.visibility = View.VISIBLE; showFrame(player.currentPosition) }
      override fun onStopTrackingTouch(s: SeekBar) {
        preview?.visibility = View.GONE
        player.setSeekParameters(SeekParameters.EXACT)
        if (player.duration > 0) player.seekTo(player.duration * s.progress / 1000)
      }
    })
    refresh = {
      val now = player.currentPosition
      skipButton?.visibility = if (!locked && !isInPictureInPictureMode && introStart >= 0 && now >= introStart && now < introEnd - 1000) View.VISIBLE else View.GONE
      if (player.duration > 0) { cur.text = time(player.currentPosition); dur.text = if (remaining) "-" + time(player.duration - player.currentPosition) else time(player.duration); seek.progress = (player.currentPosition * 1000 / player.duration).toInt() }
    }
    dur.setOnClickListener { remaining = !remaining; refresh(); poke() }
    line.addView(cur); line.addView(seek, LinearLayout.LayoutParams(0, dp(40), 1f)); line.addView(dur)

    val tools = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    val unlock = key(Icon.UNLOCK, 52) {}.apply {
      visibility = View.GONE
      background = round(DOOM_PANEL, DOOM_GREEN)
    }
    tools.addView(key(Icon.LOCK, 46) { locked = true; top.visibility = View.GONE; mid.visibility = View.GONE; bottom.visibility = View.GONE; unlock.visibility = View.VISIBLE; quick.visibility = View.GONE })
    unlock.setOnClickListener { locked = false; top.visibility = View.VISIBLE; mid.visibility = View.VISIBLE; bottom.visibility = View.VISIBLE; unlock.visibility = View.GONE; quick.visibility = View.VISIBLE; poke() }
    tools.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
    tools.addView(mid)
    tools.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
    val fit = key(Icon.FIT, 46) { mode = (mode + 1) % 4; zoom = 1f; applyMode(); saveView(); toast(modes()[mode]) }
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
    tools.addView(fit)
    tools.addView(key(Icon.PIP, 46) { enterPictureInPictureMode(PictureInPictureParams.Builder().build()) })
    bottom.addView(line); bottom.addView(tools)

    ui.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
    ui.addView(quick, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { topMargin = dp(76) })
    ui.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
    ui.addView(unlock, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER_VERTICAL or Gravity.START))
    osd = label("", 20f).apply { background = round(DOOM_PANEL, DOOM_GREEN); setPadding(dp(22), dp(12), dp(22), dp(12)); visibility = View.GONE }
    root.addView(ui)
    // keep the buttons clear of the camera while the video goes under it
    ui.setOnApplyWindowInsetsListener { v, insets ->
      val c = insets.displayCutout
      v.setPadding(c?.safeInsetLeft ?: 0, c?.safeInsetTop ?: 0, c?.safeInsetRight ?: 0, c?.safeInsetBottom ?: 0)
      insets
    }
    val box = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      visibility = View.GONE
      background = round(DOOM_PANEL, DOOM_GREEN)
      setPadding(dp(6), dp(6), dp(6), dp(6))
    }
    previewImage = ImageView(this).also { box.addView(it, dp(160), dp(90)) }
    previewTime = label("", 13f).also { it.setTextColor(DOOM_GLOW); box.addView(it) }
    preview = box
    root.addView(box, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(150) })
    skipButton = label(tr("رد کردن تیتراژ", "Skip intro"), 15f).also {
      it.setTextColor(DOOM_DARK)
      it.background = round(DOOM_GREEN, DOOM_GLOW)
      it.setPadding(dp(20), dp(10), dp(20), dp(10))
      it.visibility = View.GONE
      it.setOnClickListener { player.seekTo(introEnd) }
      root.addView(it, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { bottomMargin = dp(150); marginEnd = dp(24) })
    }
    root.addView(osd, FrameLayout.LayoutParams(-c", false).apply()
        toast(tr("بهبود تصویر روی این فیلم کار نمی‌کند", "Picture enhancement failed on this video"))
        switchSurface()
      }
    })
    player.prepare(); player.play()
  }

  private lateinit var ui: FrameLayout
  private lateinit var osd: TextView
  private lateinit var name: TextView
  private lateinit var playBtn: TextView
  private val handler = Handler(Looper.getMainLooper())
  private val hide = Runnable { if (player.isPlaying) ui.visibility = View.GONE }
  private val hideOsd = Runnable { osd.visibility = View.GONE }
  private var refresh = {}
  private val tick = object : Runnable { override fun run() { refresh(); handler.postDelayed(this, 500) } }

  private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
  private fun round(c: Int, stroke: Int = DOOM_BORDER) = GradientDrawable().apply {
    setColor(c)
    cornerRadius = dp(40).toFloat()
    setStroke(dp(1), stroke)
  }
  private fun time(ms: Long): String { val s = ms.coerceAtLeast(0) / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }
  private fun poke() { ui.visibility = View.VISIBLE; handler.removeCallbacks(hide); handler.postDelayed(hide, 4000) }
  private fun toast(s: String, big: Boolean = false) {
    osd.text = s; osd.textSize = if (big) 40f else 19f
    osd.setTextColor(if (big) DOOM_GLOW else Color.WHITE)
    osd.background = if (big) null else round(DOOM_PANEL, DOOM_GREEN)
    osd.setShadowLayer(if (big) 10f else 0f, 0f, 0f, DOOM_DARK)
    (osd.layoutParams as FrameLayout.LayoutParams).apply {
      gravity = if (big) Gravity.CENTER else Gravity.CENTER_HORIZONTAL or Gravity.TOP
      topMargin = if (big) 0 else dp(90)
    }
    osd.requestLayout()
    osd.visibility = View.VISIBLE; handler.removeCallbacks(hideOsd); handler.postDelayed(hideOsd, 900)
  }

  private fun setIcon(v: TextView, d: String) {
    val pad = v.layoutParams.width / 4
    v.foreground = InsetDrawable(Icon(d, d == Icon.PLAY || d == Icon.PREV || d == Icon.NEXT), pad)
  }

  private fun buildUi(root: FrameLayout) {
    fun label(t: String, sp: Float) = TextView(this).apply { text = t; textSize = sp; setTextColor(Color.WHITE); gravity = Gravity.CENTER }
    fun key(t: String, size: Int, f: () -> Unit) = label("", 13f).apply {
      setOnClickListener { f(); poke() }
      layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { setMargins(dp(5), 0, dp(5), 0) }
      if (t.length > 4) setIcon(this, t) else {
        text = t
        setTextColor(DOOM_GLOW)
        background = round(DOOM_PANEL, DOOM_BORDER)
      }
    }
    ui = FrameLayout(this)
    val top = LinearLayout(this).apply {
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(8), dp(14), dp(8), dp(8))
      setBackgroundColor(0x66050806)
    }
    name = label("", 16f).apply { maxLines = 1; gravity = Gravity.START; setTextColor(0xFFF0FDF4.toInt()) }
    top.addView(key(Icon.BACK, 46) { finish() })
    top.addView(name, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
    top.addView(key(Icon.AUDIO, 44) { audioPanel() })
    top.addView(key(Icon.SUB, 44) { subtitlePanel() })
    top.addView(key(if (decoder == 2) "SW" else if (decoder == 1) "HW" else "HW+", 46) { decoderMenu() })
    top.addView(key(Icon.MORE, 44) { moreMenu() })

    val mid = LinearLayout(this).apply { gravity = Gravity.CENTER }
    playBtn = key(Icon.PLAY, 62) { if (player.isPlaying) player.pause() else player.play() }.apply {
      background = round(0xCC00E676.toInt(), DOOM_GLOW)
    }
    mid.addView(key(Icon.PREV, 48) { player.seekToPreviousMediaItem() })
    mid.addView(playBtn)
    mid.addView(key(Icon.NEXT, 48) { player.seekToNextMediaItem() })

    val quick = LinearLayout(this).apply { setPadding(dp(8), 0, dp(8), 0) }
    fun dot(t: String, f: () -> Unit) = quick.addView(key(t, 44, f).apply { background = round(DOOM_PANEL, DOOM_BORDER) })
    dot(Icon.TUNE) { enhancer.show() }
    dot("1×") { speedPanel() }
    dot(Icon.CAMERA) { screenshot() }
    dot(Icon.HEADPHONES) { val on = !prefs.getBoolean("bg", false); prefs.edit().putBoolean("bg", on).apply(); toast(tr("پخش در پس‌زمینه: ", "Background play: ") + if (on) tr("روشن", "On") else tr("خاموش", "Off")) }
    dot(Icon.ROTATE) { requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE }

    val bottom = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(12), dp(8), dp(12), dp(16))
      setBackgroundColor(0xA6050806)
    }
    val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    val cur = label("0:00", 13f).apply { setTextColor(DOOM_GLOW) }
    val dur = label("0:00", 13f).apply { setTextColor(0xFFCBD5E1.toInt()) }
    val seek = SeekBar(this).apply {
      max = 1000
      progressTintList = ColorStateList.valueOf(DOOM_GREEN)
      progressBackgroundTintList = ColorStateList.valueOf(0x44FFFFFF)
      thumbTintList = ColorStateList.valueOf(DOOM_GLOW)
    }
    seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { if (user && player.duration > 0) { player.seekTo(player.duration * p / 1000); showFrame(player.duration * p / 1000); poke() } }
      override fun onStartTrackingTouch(s: SeekBar) { player.setSeekParameters(SeekParameters.CLOSEST_SYNC); preview?.visibility = View.VISIBLE; showFrame(player.currentPosition) }
      override fun onStopTrackingTouch(s: SeekBar) {
        preview?.visibility = View.GONE
        player.setSeekParameters(SeekParameters.EXACT)
        if (player.duration > 0) player.seekTo(player.duration * s.progress / 1000)
      }
    })
    refresh = {
      val now = player.currentPosition
      skipButton?.visibility = if (!locked && !isInPictureInPictureMode && introStart >= 0 && now >= introStart && now < introEnd - 1000) View.VISIBLE else View.GONE
      if (player.duration > 0) { cur.text = time(player.currentPosition); dur.text = if (remaining) "-" + time(player.duration - player.currentPosition) else time(player.duration); seek.progress = (player.currentPosition * 1000 / player.duration).toInt() }
    }
    dur.setOnClickListener { remaining = !remaining; refresh(); poke() }
    line.addView(cur); line.addView(seek, LinearLayout.LayoutParams(0, dp(40), 1f)); line.addView(dur)

    val tools = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    val unlock = key(Icon.UNLOCK, 52) {}.apply {
      visibility = View.GONE
      background = round(DOOM_PANEL, DOOM_GREEN)
    }
    tools.addView(key(Icon.LOCK, 46) { locked = true; top.visibility = View.GONE; mid.visibility = View.GONE; bottom.visibility = View.GONE; unlock.visibility = View.VISIBLE; quick.visibility = View.GONE })
    unlock.setOnClickListener { locked = false; top.visibility = View.VISIBLE; mid.visibility = View.VISIBLE; bottom.visibility = View.VISIBLE; unlock.visibility = View.GONE; quick.visibility = View.VISIBLE; poke() }
    tools.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
    tools.addView(mid)
    tools.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
    val fit = key(Icon.FIT, 46) { mode = (mode + 1) % 4; zoom = 1f; applyMode(); saveView(); toast(modes()[mode]) }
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
    tools.addView(fit)
    tools.addView(key(Icon.PIP, 46) { enterPictureInPictureMode(PictureInPictureParams.Builder().build()) })
    bottom.addView(line); bottom.addView(tools)

    ui.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
    ui.addView(quick, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { topMargin = dp(76) })
    ui.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
    ui.addView(unlock, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER_VERTICAL or Gravity.START))
    osd = label("", 20f).apply { background = round(DOOM_PANEL, DOOM_GREEN); setPadding(dp(22), dp(12), dp(22), dp(12)); visibility = View.GONE }
    root.addView(ui)
    // keep the buttons clear of the camera while the video goes under it
    ui.setOnApplyWindowInsetsListener { v, insets ->
      val c = insets.displayCutout
      v.setPadding(c?.safeInsetLeft ?: 0, c?.safeInsetTop ?: 0, c?.safeInsetRight ?: 0, c?.safeInsetBottom ?: 0)
      insets
    }
    val box = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      visibility = View.GONE
      background = round(DOOM_PANEL, DOOM_GREEN)
      setPadding(dp(6), dp(6), dp(6), dp(6))
    }
    previewImage = ImageView(this).also { box.addView(it, dp(160), dp(90)) }
    previewTime = label("", 13f).also { it.setTextColor(DOOM_GLOW); box.addView(it) }
    preview = box
    root.addView(box, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(150) })
    skipButton = label(tr("رد کردن تیتراژ", "Skip intro"), 15f).also {
      it.setTextColor(DOOM_DARK)
      it.background = round(DOOM_GREEN, DOOM_GLOW)
      it.setPadding(dp(20), dp(10), dp(20), dp(10))
      it.visibility = View.GONE
      it.setOnClickListener { player.seekTo(introEnd) }
      root.addView(it, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { bottomMargin = dp(150); marginEnd = dp(24) })
    }
    root.addView(osd, FrameLayout.LayoutParams(- {}
  private val tick = object : Runnable { override fun run() { refresh(); handler.postDelayed(this, 500) } }

  private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
  private fun round(c: Int) = GradientDrawable().apply { setColor(c); cornerRadius = dp(40).toFloat() }
  private fun time(ms: Long): String { val s = ms.coerceAtLeast(0) / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }
  private fun poke() { if (locked) ui.visibility = View.VISIBLE else ui.visibility = View.VISIBLE; handler.removeCallbacks(hide); handler.postDelayed(hide, 4000) }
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

  private fun setIcon(v: TextView, d: String) {
    val pad = v.layoutParams.width / 4
    v.foreground = InsetDrawable(Icon(d, d == Icon.PLAY || d == Icon.PREV || d == Icon.NEXT), pad)
  }

  private fun buildUi(root: FrameLayout) {
    fun label(t: String, sp: Float) = TextView(this).apply { text = t; textSize = sp; setTextColor(Color.WHITE); gravity = Gravity.CENTER }
    fun key(t: String, size: Int, f: () -> Unit) = label("", 14f).apply {
      setOnClickListener { f(); poke() }
      layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { setMargins(dp(6), 0, dp(6), 0) }
      if (t.length > 4) setIcon(this, t) else text = t
    }
    ui = FrameLayout(this)
    val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(16), dp(8), dp(8)) }
    name = label("", 16f).apply { maxLines = 1; gravity = Gravity.START }
    top.addView(key(Icon.BACK, 48) { finish() })
    top.addView(name, LinearLayout.LayoutParams(0, -2, 1f))
    top.addView(key(Icon.AUDIO, 48) { audioPanel() })
    top.addView(key(Icon.SUB, 48) { subtitlePanel() })
    top.addView(key(if (decoder == 2) "SW" else "HW", 48) { decoderMenu() })
    top.addView(key(Icon.MORE, 48) { moreMenu() })

    val mid = LinearLayout(this).apply { gravity = Gravity.CENTER }
    playBtn = key(Icon.PLAY, 56) { if (player.isPlaying) player.pause() else player.play() }
    mid.addView(key(Icon.PREV, 48) { player.seekToPreviousMediaItem() })
    mid.addView(playBtn)
    mid.addView(key(Icon.NEXT, 48) { player.seekToNextMediaItem() })

    val quick = LinearLayout(this).apply { setPadding(dp(8), 0, dp(8), 0) }
    fun dot(t: String, f: () -> Unit) = quick.addView(key(t, 48, f).apply { background = round(0x88000000.toInt()) })
    dot(Icon.TUNE) { enhancer.show() }
    dot("1×") { speedPanel() }
    dot(Icon.CAMERA) { screenshot() }
    dot(Icon.HEADPHONES) { val on = !prefs.getBoolean("bg", false); prefs.edit().putBoolean("bg", on).apply(); toast(tr("پخش در پس‌زمینه: ", "Background play: ") + if (on) tr("روشن", "On") else tr("خاموش", "Off")) }
    dot(Icon.ROTATE) { requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE }
    val bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(16)); setBackgroundColor(0x88000000.toInt()) }
    val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    val cur = label("0:00", 13f); val dur = label("0:00", 13f)
    val seek = SeekBar(this).apply { max = 1000; progressTintList = android.content.res.ColorStateList.valueOf(ACCENT); thumbTintList = progressTintList }
    seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { if (user && player.duration > 0) { player.seekTo(player.duration * p / 1000); showFrame(player.duration * p / 1000); poke() } }
      override fun onStartTrackingTouch(s: SeekBar) { player.setSeekParameters(SeekParameters.CLOSEST_SYNC); preview?.visibility = View.VISIBLE; showFrame(player.currentPosition) }
      override fun onStopTrackingTouch(s: SeekBar) {
        preview?.visibility = View.GONE
        player.setSeekParameters(SeekParameters.EXACT)
        if (player.duration > 0) player.seekTo(player.duration * s.progress / 1000)
      }
    })
    refresh = {
      val now = player.currentPosition
      skipButton?.visibility = if (!locked && !isInPictureInPictureMode && introStart >= 0 && now >= introStart && now < introEnd - 1000) View.VISIBLE else View.GONE
      if (player.duration > 0) { cur.text = time(player.currentPosition); dur.text = if (remaining) "-" + time(player.duration - player.currentPosition) else time(player.duration); seek.progress = (player.currentPosition * 1000 / player.duration).toInt() }
    }
    dur.setOnClickListener { remaining = !remaining; refresh(); poke() }
    line.addView(cur); line.addView(seek, LinearLayout.LayoutParams(0, dp(40), 1f)); line.addView(dur)
    val tools = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    val unlock = key(Icon.UNLOCK, 52) {}
    unlock.visibility = View.GONE
    tools.addView(key(Icon.LOCK, 48) { locked = true; top.visibility = View.GONE; mid.visibility = View.GONE; bottom.visibility = View.GONE; unlock.visibility = View.VISIBLE; quick.visibility = View.GONE })
    unlock.setOnClickListener { locked = false; top.visibility = View.VISIBLE; mid.visibility = View.VISIBLE; bottom.visibility = View.VISIBLE; unlock.visibility = View.GONE; quick.visibility = View.VISIBLE; poke() }
    tools.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
    tools.addView(mid)
    tools.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
    val fit = key(Icon.FIT, 48) { mode = (mode + 1) % 4; zoom = 1f; applyMode(); saveView(); toast(modes()[mode]) }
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
    tools.addView(fit)
    tools.addView(key(Icon.PIP, 48) { enterPictureInPictureMode(PictureInPictureParams.Builder().build()) })
    bottom.addView(line); bottom.addView(tools)

    ui.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
    ui.addView(quick, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { topMargin = dp(76) })
    ui.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
    ui.addView(unlock, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER_VERTICAL or Gravity.START))
    osd = label("", 20f).apply { background = round(0xBB000000.toInt()); setPadding(dp(22), dp(12), dp(22), dp(12)); visibility = View.GONE }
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
    root.addView(box, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(150) })
    skipButton = label(tr("رد کردن تیتراژ", "Skip intro"), 15f).also {
      it.background = round(0xDD6C4DF6.toInt()); it.setPadding(dp(20), dp(10), dp(20), dp(10)); it.visibility = View.GONE
      it.setOnClickListener { player.seekTo(introEnd) }
      root.addView(it, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { bottomMargin = dp(150); marginEnd = dp(24) })
    }
    root.addView(osd, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = dp(90) })
  }

  private fun gestures() {
    val audio = getSystemService(AudioManager::class.java)
    var acc = 0f
    val d = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
      override fun onDown(e: MotionEvent): Boolean { acc = 0f; return true }
      override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
        if (panel.isOpen) panel.close() else if (ui.visibility == View.VISIBLE) ui.visibility = View.GONE else poke()
        return true
      }
      override fun onLongPress(e: MotionEvent) {
        if (locked || !player.isPlaying) return
        oldSpeed = player.playbackParameters.speed
        player.setPlaybackSpeed(2f)
        toast("2×"); handler.removeCallbacks(hideOsd); ui.visibility = View.GONE
      }
      override fun onDoubleTap(e: MotionEvent): Boolean {
        if (!locked) {
          if (e.x < view.width / 3) { player.seekBack(); toast("−10s") }
          else if (e.x > view.width * 2 / 3) { player.seekForward(); toast("+10s") }
          else if (player.isPlaying) player.pause() else player.play()
        }
        return true
      }
      override fun onScroll(a: MotionEvent?, b: MotionEvent, dx: Float, dy: Float): Boolean {
        if (locked || a == null) return true
        if (Math.abs(dx) > Math.abs(dy)) player.seekTo((player.currentPosition - dx * 100).toLong().coerceAtLeast(0)).also { toast(time(player.currentPosition)) }
        else {
          acc += dy
          if (Math.abs(acc) < 40) return true
          val up = acc > 0; acc = 0f
          if (a.x > view.width / 2) audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (up) 1 else -1, 0).also { toast(tr("صدا", "Volume") + " " + audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) + "%") }
          else window.attributes = window.attributes.also {
            val now = if (it.screenBrightness < 0) 0.5f else it.screenBrightness
            it.screenBrightness = (now + if (up) 0.07f else -0.07f) .coerceIn(0.02f, 1f)
            toast(tr("نور", "Brightness") + " " + (it.screenBrightness * 100).toInt() + "%")
          }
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
        val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
        d.onTouchEvent(cancel); cancel.recycle()
        if (oldSpeed > 0) { player.setPlaybackSpeed(oldSpeed); oldSpeed = 0f }
        ui.visibility = View.GONE
      }
      if (multi) return@setOnTouchListener true
      if (oldSpeed > 0 && (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL)) {
        player.setPlaybackSpeed(oldSpeed); oldSpeed = 0f; osd.visibility = View.GONE
      }
      d.onTouchEvent(e)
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
    delayMs = 0
    loadSubtitle()
  }

  private fun mime(n: String) = if (n.endsWith(".vtt", true)) MimeTypes.TEXT_VTT else if (n.endsWith(".ass", true) || n.endsWith(".ssa", true)) MimeTypes.TEXT_SSA else MimeTypes.APPLICATION_SUBRIP

  private fun shifted(text: String): String {
    val stamp = Regex("(?:(\\d+):)?(\\d{2}):(\\d{2})([,.])(\\d{3})")
    return text.lines().joinToString("\n") { row ->
      if (!row.contains("-->")) row else stamp.replace(row) { m ->
        val (h, min, sec, sep, ms) = m.destructured
        val t = ((h.toLongOrNull() ?: 0L) * 3600000 + min.toLong() * 60000 + sec.toLong() * 1000 + ms.toLong() + delayMs).coerceAtLeast(0)
        "%02d:%02d:%02d%s%03d".format(java.util.Locale.US, t / 3600000, t / 60000 % 60, t / 1000 % 60, sep, t % 1000)
      }
    }
  }

  private fun loadSubtitle() {
    val source = extText ?: return
    val id = currentKey.hashCode()
    File(filesDir, "sub_$id").writeText(source)
    prefs.edit().putString("sm_$currentKey", extMime).putLong("sd_$currentKey", delayMs).apply()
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

  private fun decoderMenu() {
    val items = arrayOf(tr("خودکار (HW+)", "Auto (HW+)"), tr("فقط سخت‌افزاری (HW)", "Hardware (HW)"), tr("نرم‌افزاری (SW)", "Software (SW)"))
    ui.visibility = View.GONE
    panel.open(tr("دیکودر", "Decoder"))
    items.forEachIndexed { n, t ->
      panel.radio(t, n == decoder) {
        panel.close()
        decoder = n
        prefs.edit().putInt("decoder", n).apply()
        // stop releases the codecs, prepare picks them again at the same position
        player.stop(); player.prepare(); player.play()
      }
    }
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
    ui.visibility = View.GONE
    panel.open("")
    items.forEachIndexed { i, t -> panel.item(t) { panel.close(); f(i) } }
  }

  private fun speedPanel() {
    ui.visibility = View.GONE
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
    ui.visibility = View.GONE
    panel.open(tr("صدا", "Audio Track"))
    tracks(C.TRACK_TYPE_AUDIO) { audioPanel() }
    panel.divider()
    panel.item(tr("بهبود صدا", "Enhance audio")) { enhancer.show() }
    panel.item(tr("اکولایزر", "Equalizer")) { equalizerMenu() }
  }

  private fun subtitlePanel() {
    ui.visibility = View.GONE
    panel.open(tr("زیرنویس", "Subtitle"))
    tracks(C.TRACK_TYPE_TEXT) { subtitlePanel() }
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
    ui.visibility = View.GONE
    panel.open(tr("امکانات", "More"))
    val bg = prefs.getBoolean("bg", false)
    fun go(f: () -> Unit): () -> Unit = { panel.close(); f() }
    panel.grid(listOf(
      Tile(Icon.TUNE, tr("بهبود", "Enhance")) { enhancer.show() },
      Tile(Icon.TUNE, tr("اکولایزر", "Equalizer"), equalizer?.enabled == true) { equalizerMenu() },
      Tile(Icon.SPEAKER, tr("تقویت صدا", "Boost")) { boostMenu() },
      Tile(Icon.REPEAT, if (pointA < 0) "A-B" else if (pointB < 0) "A-B: B?" else "A-B ✓", pointA >= 0, go { abStep() }),
      Tile(Icon.REPEAT, tr("تکرار", "Repeat"), player.repeatMode != Player.REPEAT_MODE_OFF) { repeatMenu() },
      Tile(Icon.SHUFFLE, tr("تصادفی", "Shuffle"), player.shuffleModeEnabled) { player.shuffleModeEnabled = !player.shuffleModeEnabled; moreMenu() },
      Tile(Icon.TIMER, tr("تایمر خواب", "Sleep")) { sleepMenu() },
      Tile(Icon.HEADPHONES, tr("پس‌زمینه", "Background"), bg) { prefs.edit().putBoolean("bg", !bg).apply(); moreMenu() },
      Tile(Icon.SUB, tr("زیرنویس", "Subtitle")) { subtitlePanel() },
      Tile(Icon.CAMERA, tr("عکس", "Screenshot"), false, go { screenshot() }),
      Tile(Icon.INFO, tr("مشخصات", "Info")) { info() },
      Tile(Icon.GRID, tr("دیکودر", "Decoder")) { decoderMenu() },
      Tile(Icon.NEXT, tr("تیتراژ", "Intro"), false, go { introMenu() })
    ))
  }

  private fun repeatMenu() {
    panel.open(tr("تکرار پخش", "Repeat"))
    val modes = intArrayOf(Player.REPEAT_MODE_OFF, Player.REPEAT_MODE_ONE, Player.REPEAT_MODE_ALL)
    panel.chips(listOf(tr("خاموش", "Off"), tr("همین ویدیو", "This video"), tr("همه", "All")), modes.indexOf(player.repeatMode)) { player.repeatMode = modes[it]; repeatMenu() }
  }

  private var boost = 0.0
  private fun boostMenu() {
    panel.open(tr("تقویت صدا", "Volume boost"))
    panel.number(tr("تقویت", "Boost"), boost, 0.0, 30.0, 0.5, " dB") {
      runCatching {
        val l = booster ?: LoudnessEnhancer(player.audioSessionId).also { e -> booster = e }
        l.setTargetGain(Math.round(it * 100).toInt()); l.setEnabled(it > 0); boost = it
      }
    }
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
    panel.item(tr("⌨ زمان دلخواه (دقیقه)", "⌨ Custom minutes")) {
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
    ui.visibility = View.GONE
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
    if (textured == prefs.getBoolean("enPic", false)) return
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
    val text = "${name.text}\n\n${f?.width ?: "?"} × ${f?.height ?: "?"}\n${f?.sampleMimeType ?: ""}\n${time(player.duration)}\n${f?.frameRate ?: "?"} fps\n$decoderName\n" + tr("فریم‌های جاافتاده: ", "Dropped frames: ") + (player.videoDecoderCounters?.droppedBufferCount ?: 0)
    panel.open(tr("مشخصات ویدیو", "Video info")); panel.note(text)
  }

  @Deprecated("back") override fun onBackPressed() { if (panel.isOpen) panel.close() else if (!locked) super.onBackPressed() }

  private fun save() {
    val key = player.currentMediaItem?.mediaId ?: return
    val pos = player.currentPosition
    prefs.edit().putLong(key, if (pos < player.duration - 5000) pos else 0).apply()
  }
  override fun onPictureInPictureModeChanged(pip: Boolean, c: Configuration) { if (pip) {
      val keep = zoom; applyZoom(1f); zoom = keep
      ui.visibility = View.GONE; osd.visibility = View.GONE; skipButton?.visibility = View.GONE
    } else view.postDelayed({ applyMode() }, 300)
  }
  override fun onStop() { super.onStop(); save(); if (isFinishing || !prefs.getBoolean("bg", false)) player.pause() }
  override fun onDestroy() { super.onDestroy(); handler.removeCallbacksAndMessages(null); frames.execute { retriever?.release() }; frames.shutdown(); equalizer?.release(); booster?.release(); player.release() }
}
