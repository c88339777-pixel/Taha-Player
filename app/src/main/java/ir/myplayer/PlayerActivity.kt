package ir.myplayer

import android.app.*
import android.content.*
import android.content.pm.ActivityInfo
import android.content.res.Configuration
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
  private val voice = VoiceProcessor()
  private lateinit var enhancer: Enhancer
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
      else if (decoder == 1) all.filter { it.hardwareAccelerated }.ifEmpty { all }
      else if (decoder == 2) all.sortedBy { it.hardwareAccelerated }
      else all
    }
    val factory = object : DefaultRenderersFactory(this) {
      override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean, enableOffload: Boolean): AudioSink =
        DefaultAudioSink.Builder(context).setAudioProcessors(arrayOf<AudioProcessor>(voice))
          .setEnableFloatOutput(enableFloatOutput).setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams).build()
    }
    val renderers = factory.setMediaCodecSelector(selector).setEnableDecoderFallback(true)
      .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
    player = ExoPlayer.Builder(this, renderers).setSeekBackIncrementMs(10000).setSeekForwardIncrementMs(10000).build()
    player.setAudioAttributes(AudioAttributes.DEFAULT, true)
    view = layoutInflater.inflate(R.layout.player_view, null) as PlayerView
    view.player = player; view.useController = false
    enhancer = Enhancer(this, voice) { view.videoSurfaceView as? TextureView }
    enhancer.applyPicture()
    val root = FrameLayout(this).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR; setBackgroundColor(Color.BLACK) }
    root.addView(view)
    buildUi(root)
    setContentView(root)
    window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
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
      background = round(0x66000000); setOnClickListener { f(); poke() }
      layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { setMargins(dp(6), 0, dp(6), 0) }
      if (t.length > 4) setIcon(this, t) else text = t
    }
    ui = FrameLayout(this)
    val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(16), dp(8), dp(8)) }
    name = label("", 16f).apply { maxLines = 1; gravity = Gravity.START }
    top.addView(key(Icon.BACK, 48) { finish() })
    top.addView(name, LinearLayout.LayoutParams(0, -2, 1f))
    top.addView(key(Icon.SUB, 48) {
      AlertDialog.Builder(this).setItems(arrayOf(tr("انتخاب فایل زیرنویس", "Choose subtitle file"), tr("زیرنویس داخلی", "Embedded subtitles"))) { _, w ->
        if (w == 0) startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*"), 3)
        else TrackSelectionDialogBuilder(this, tr("زیرنویس", "Subtitles"), player, C.TRACK_TYPE_TEXT).build().show()
      }.show()
    })
    top.addView(key(Icon.AUDIO, 48) { TrackSelectionDialogBuilder(this, tr("صدا", "Audio"), player, C.TRACK_TYPE_AUDIO).build().show() })

    top.addView(key(Icon.MORE, 48) { moreMenu() })

    val mid = LinearLayout(this).apply { gravity = Gravity.CENTER }
    playBtn = key(Icon.PLAY, 76) { if (player.isPlaying) player.pause() else player.play() }
    playBtn.background = round(0xDD6C4DF6.toInt())
    mid.addView(key(Icon.PREV, 56) { player.seekToPreviousMediaItem() })
    mid.addView(playBtn)
    mid.addView(key(Icon.NEXT, 56) { player.seekToNextMediaItem() })

    val bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(16)); setBackgroundColor(0x88000000.toInt()) }
    val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    val cur = label("0:00", 13f); val dur = label("0:00", 13f)
    val seek = SeekBar(this).apply { max = 1000 }
    seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { if (user && player.duration > 0) { player.seekTo(player.duration * p / 1000); showFrame(player.duration * p / 1000); poke() } }
      override fun onStartTrackingTouch(s: SeekBar) { preview?.visibility = View.VISIBLE; showFrame(player.currentPosition) }
      override fun onStopTrackingTouch(s: SeekBar) { preview?.visibility = View.GONE }
    })
    refresh = {
      val now = player.currentPosition
      skipButton?.visibility = if (!locked && !isInPictureInPictureMode && introStart >= 0 && now >= introStart && now < introEnd - 1000) View.VISIBLE else View.GONE
      if (player.duration > 0) { cur.text = time(player.currentPosition); dur.text = if (remaining) "-" + time(player.duration - player.currentPosition) else time(player.duration); seek.progress = (player.currentPosition * 1000 / player.duration).toInt() }
    }
    dur.setOnClickListener { remaining = !remaining; refresh(); poke() }
    line.addView(cur); line.addView(seek, LinearLayout.LayoutParams(0, dp(40), 1f)); line.addView(dur)
    val tools = LinearLayout(this).apply { gravity = Gravity.CENTER }
    val unlock = key(Icon.UNLOCK, 52) {}
    unlock.visibility = View.GONE
    tools.addView(key(Icon.LOCK, 48) { locked = true; top.visibility = View.GONE; mid.visibility = View.GONE; bottom.visibility = View.GONE; unlock.visibility = View.VISIBLE })
    unlock.setOnClickListener { locked = false; top.visibility = View.VISIBLE; mid.visibility = View.VISIBLE; bottom.visibility = View.VISIBLE; unlock.visibility = View.GONE; poke() }
    tools.addView(key("1×", 48) {
      val v = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
      AlertDialog.Builder(this).setItems(v.map { "$it×" }.toTypedArray()) { _, i -> player.setPlaybackSpeed(v[i]) }.show()
    })
    val fit = key(Icon.FIT, 48) { mode = (mode + 1) % 4; zoom = 1f; applyMode(); saveView(); toast(modes()[mode]) }
    fit.setOnLongClickListener {
      val ratios = arrayOf(tr("پیش‌فرض", "Default"), "1:1", "4:3", "16:9", "16:10", "2.21:1", "2.35:1", "2.39:1", "5:4")
      val items = modes() + ratios.map { tr("نسبت", "Ratio") + ": " + it }
      AlertDialog.Builder(this).setItems(items) { _, w ->
        if (w < 4) mode = w else aspect = w - 4
        zoom = 1f; applyMode(); saveView(); toast(items[w])
      }.show()
      true
    }
    tools.addView(fit)
    tools.addView(key(Icon.ROTATE, 48) { requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE })
    tools.addView(key(Icon.PIP, 48) { enterPictureInPictureMode(PictureInPictureParams.Builder().build()) })
    bottom.addView(line); bottom.addView(tools)

    ui.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
    ui.addView(mid, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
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
        if (ui.visibility == View.VISIBLE) ui.visibility = View.GONE else poke()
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
    AlertDialog.Builder(this).setSingleChoiceItems(items, decoder) { dialog, i ->
      dialog.dismiss()
      decoder = i
      prefs.edit().putInt("decoder", i).apply()
      // stop releases the codecs, prepare picks them again at the same position
      player.stop(); player.prepare(); player.play()
    }.show()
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
    AlertDialog.Builder(this).setItems(items.toTypedArray()) { _, i -> f(i) }.show()
  }

  private fun moreMenu() {
    val bg = prefs.getBoolean("bg", false)
    val menu = listOf<Pair<String, () -> Unit>>(
      (if (pointA < 0) tr("تکرار A-B: شروع", "A-B repeat: set A") else if (pointB < 0) tr("تکرار A-B: پایان", "A-B repeat: set B") else tr("پایان تکرار A-B", "Clear A-B repeat")) to { abStep() },
      tr("تکرار پخش", "Repeat") to {
        choose(listOf(tr("خاموش", "Off"), tr("همین ویدیو", "This video"), tr("همه", "All"))) {
          player.repeatMode = intArrayOf(Player.REPEAT_MODE_OFF, Player.REPEAT_MODE_ONE, Player.REPEAT_MODE_ALL)[it]
        }
      },
      (tr("پخش تصادفی: ", "Shuffle: ") + if (player.shuffleModeEnabled) tr("روشن", "On") else tr("خاموش", "Off")) to { player.shuffleModeEnabled = !player.shuffleModeEnabled },
      tr("تایمر خواب", "Sleep timer") to { sleepMenu() },
      (tr("پخش در پس‌زمینه: ", "Background play: ") + if (bg) tr("روشن", "On") else tr("خاموش", "Off")) to { prefs.edit().putBoolean("bg", !bg).apply() },
      tr("ظاهر زیرنویس", "Subtitle style") to { subtitleMenu() },
      tr("هماهنگی زیرنویس", "Subtitle sync") to { syncMenu() },
      tr("بهبود صدا و تصویر", "Enhance audio & picture") to { enhancer.show() },
      tr("اکولایزر", "Equalizer") to { equalizerMenu() },
      tr("تقویت صدا", "Volume boost") to {
        choose(listOf(tr("خاموش", "Off"), "+3 dB", "+6 dB", "+10 dB")) { i ->
          runCatching {
            val l = booster ?: LoudnessEnhancer(player.audioSessionId).also { booster = it }
            l.setTargetGain(intArrayOf(0, 300, 600, 1000)[i]); l.setEnabled(i > 0)
          }
        }
      },
      tr("عکس از صحنه", "Screenshot") to { screenshot() },
      tr("مشخصات ویدیو", "Video info") to { info() },
      tr("دیکودر", "Decoder") to { decoderMenu() },
      tr("تیتراژ", "Intro") to { introMenu() }
    )
    choose(menu.map { it.first }) { menu[it].second() }
  }

  private fun abStep() {
    val now = player.currentPosition
    if (pointA < 0) { pointA = now; toast("A " + time(now)) }
    else if (pointB < 0 && now > pointA) { pointB = now; player.seekTo(pointA); toast("B " + time(now)) }
    else { pointA = -1; pointB = -1; toast("A-B " + tr("خاموش", "off")) }
  }

  private fun sleepMenu() {
    val minutes = intArrayOf(15, 30, 45, 60, 90)
    val items = listOf(tr("خاموش", "Off")) + minutes.map { "$it " + tr("دقیقه", "min") } + tr("آخر همین ویدیو", "End of this video")
    choose(items) { i ->
      handler.removeCallbacks(sleep)
      player.pauseAtEndOfMediaItems = i == items.lastIndex
      if (i in 1..minutes.size) handler.postDelayed(sleep, minutes[i - 1] * 60000L)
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

  private fun subtitleMenu() {
    choose(listOf(tr("بزرگ‌تر", "Larger"), tr("کوچک‌تر", "Smaller"), tr("بالاتر", "Move up"), tr("پایین‌تر", "Move down"), tr("رنگ بعدی", "Next color"), tr("پس‌زمینه", "Background"))) { i ->
      val size = prefs.getFloat("subSize", 0.053f)
      val bottom = prefs.getFloat("subBottom", 0.08f)
      val e = prefs.edit()
      when (i) {
        0 -> e.putFloat("subSize", (size + 0.007f).coerceAtMost(0.12f))
        1 -> e.putFloat("subSize", (size - 0.007f).coerceAtLeast(0.025f))
        2 -> e.putFloat("subBottom", (bottom + 0.05f).coerceAtMost(0.6f))
        3 -> e.putFloat("subBottom", (bottom - 0.05f).coerceAtLeast(0f))
        4 -> e.putInt("subColor", (prefs.getInt("subColor", 0) + 1) % 3)
        else -> e.putBoolean("subBack", !prefs.getBoolean("subBack", false))
      }
      e.apply(); styleSubtitles(); subtitleMenu()
    }
  }

  private fun syncMenu() {
    if (extText == null || extMime == MimeTypes.TEXT_SSA) { toast(tr("فقط برای فایل SRT یا VTT", "Only for SRT or VTT files")); return }
    val steps = longArrayOf(-1000, -500, 500, 1000)
    choose(listOf(tr("۱ ثانیه زودتر", "1 s earlier"), tr("نیم ثانیه زودتر", "0.5 s earlier"), tr("نیم ثانیه دیرتر", "0.5 s later"), tr("۱ ثانیه دیرتر", "1 s later"))) {
      delayMs += steps[it]; loadSubtitle(); toast("${delayMs / 1000.0}s")
    }
  }

  private fun equalizerMenu() {
    runCatching {
      val q = equalizer ?: Equalizer(0, player.audioSessionId).also { equalizer = it }
      val names = listOf(tr("خاموش", "Off")) + (0 until q.numberOfPresets).map { q.getPresetName(it.toShort()) }
      choose(names) { i -> q.setEnabled(i > 0); if (i > 0) q.usePreset((i - 1).toShort()) }
    }.onFailure { toast(tr("در این گوشی پشتیبانی نمی‌شود", "Not supported on this phone")) }
  }

  private fun screenshot() {
    val surface = view.videoSurfaceView as? TextureView ?: return
    val size = player.videoSize
    if (size.width == 0) return
    val shot = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
    surface.getBitmap(shot)
      var ok = false
      ok = runCatching {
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

  private fun info() {
    val f = player.videoFormat
    val text = "${name.text}\n\n${f?.width ?: "?"} × ${f?.height ?: "?"}\n${f?.sampleMimeType ?: ""}\n${time(player.duration)}"
    AlertDialog.Builder(this).setMessage(text).show()
  }

  @Deprecated("back") override fun onBackPressed() { if (!locked) super.onBackPressed() }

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
