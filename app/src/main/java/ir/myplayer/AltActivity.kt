package ir.myplayer

import android.app.Activity
import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.*
import android.widget.*
import java.io.File
import java.nio.charset.Charset
import java.util.concurrent.Executors

// VLC and MPV: the same screen and the same features as the Exo player
class AltActivity : Activity() {
  private val prefs by lazy { getSharedPreferences("p", 0) }
  private var engine: Engine? = null
  private var effects: Effects? = null
  private lateinit var kind: String
  private lateinit var uris: List<Uri>
  private var index = 0
  private var currentKey = ""
  private var locked = false
  private var mode = 0
  private var aspect = 0
  private var zoom = 1f
  private var oldSpeed = 0f
  private var axis = 0
  private var acc = 0f
  private var scrubTo = -1L
  private var scrubFrom = 0L
  private var dragging = false
  private var multi = false
  private var remaining = false
  private var introStart = -1L
  private var introEnd = -1L
  private var pointA = -1L
  private var pointB = -1L
  private var repeat = 0
  private var shuffle = false
  private var stopAtEnd = false
  private var sleepChoice = 0
  private var preset = -1
  private var extText: String? = null
  private var extExt = "srt"
  private var delayMs = 0L
  private var subScale = 1.0
  private var playingShown = false

  private lateinit var root: FrameLayout
  private lateinit var ui: FrameLayout
  private lateinit var top: LinearLayout
  private lateinit var bottom: LinearLayout
  private lateinit var side: LinearLayout
  private lateinit var unlock: View
  private lateinit var playBtn: View
  private lateinit var name: TextView
  private lateinit var cur: TextView
  private lateinit var dur: TextView
  private lateinit var seek: SeekBar
  private lateinit var speedKey: TextView
  private lateinit var osd: TextView
  private lateinit var stats: TextView
  private lateinit var restartChip: TextView
  private lateinit var skipButton: TextView
  private lateinit var preview: LinearLayout
  private lateinit var previewImage: ImageView
  private lateinit var previewTime: TextView
  private lateinit var level: LevelBar
  private lateinit var panel: SidePanel

  private val frames = Executors.newSingleThreadExecutor()
  private var retriever: MediaMetadataRetriever? = null
  private var retrieverKey = ""
  private var loadingFrame = false

  private val handler = Handler(Looper.getMainLooper())
  private val hide = Runnable { if (engine?.playing == true) hideUi() }
  private val hideOsd = Runnable { osd.fadeOut() }
  private val hideLevel = Runnable { level.fadeOut() }
  private val hideRestart = Runnable { restartChip.visibility = View.GONE }
  private val sleep = Runnable { engine?.pause() }
  private var ticks = 0
  private val tick = object : Runnable { override fun run() { refresh(); handler.postDelayed(this, 500) } }
  private val abLoop = object : Runnable {
    override fun run() {
      val e = engine
      if (e != null && pointA >= 0 && pointB > pointA && e.time >= pointB) e.seek(pointA)
      handler.postDelayed(this, 200)
    }
  }

  private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
  private fun time(ms: Long): String { val s = ms.coerceAtLeast(0) / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }
  private fun modes() = arrayOf(tr("اندازه‌ی صفحه", "Fit to screen"), tr("کشیده", "Stretch"), tr("برش", "Crop"), "100%")

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    window.attributes = window.attributes.also {
      it.layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }
    @Suppress("DEPRECATION")
    uris = intent.getParcelableArrayListExtra<Uri>("uris") ?: listOfNotNull(intent.data)
    if (uris.isEmpty()) { finish(); return }
    index = (b?.getInt("i") ?: intent.getIntExtra("i", 0)).coerceIn(0, uris.lastIndex)
    repeat = b?.getInt("repeat") ?: 0
    shuffle = b?.getBoolean("shuffle") ?: false
    loadSkin()
    kind = if (prefs.getInt("engine", 0) == 2) "MPV" else "VLC"

    root = FrameLayout(this).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR; setBackgroundColor(Color.BLACK) }
    buildUi()
    panel = SidePanel(this, root)
    setContentView(root)
    @Suppress("DEPRECATION")
    window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY

    val session = getSystemService(AudioManager::class.java).generateAudioSessionId()
    effects = Effects(this, session).also { it.apply() }
    val made = runCatching { if (kind == "MPV") MpvEngine(this, session) else VlcEngine(this, session, prefs.getBoolean("enPic", false)) }
    val e = made.getOrElse { return fail(it.message) }
    engine = e
    root.addView(e.view, 0, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
    gestures()
    e.listener = { onEvent(it) }
    open(index, false)
    tick.run()
    abLoop.run()
  }

  private fun onEvent(event: Event) {
    val e = engine ?: return
    when (event) {
      Event.PLAYING -> {
        playing(true)
        e.scale(mode, ratio())
        applyPicture()
        handler.postDelayed({ matchRefreshRate() }, 800)
      }
      Event.PAUSED -> playing(false)
      Event.SIZE -> {
        val w = e.videoWidth; val h = e.videoHeight
        if (w > 0 && h > 0 && !isInPictureInPictureMode) requestedOrientation =
          if (w >= h) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        applyPicture()
        matchRefreshRate()
      }
      Event.ENDED -> handler.post { ended() }
      Event.ERROR -> fail(null)
    }
  }

  private fun playing(on: Boolean) {
    playingShown = on
    setIcon(playBtn, if (on) Icon.PAUSE_BOLD else Icon.PLAY, Color.BLACK)
    poke()
  }

  private fun ended() {
    prefs.edit().putLong(currentKey, 0).apply()
    when {
      stopAtEnd -> { engine?.pause(); playing(false) }
      repeat == 1 -> open(index, false)
      shuffle && uris.size > 1 -> open((uris.indices - index).random(), false)
      index < uris.lastIndex -> open(index + 1, false)
      repeat == 2 -> open(0, false)
      else -> finish()
    }
  }

  private fun fail(reason: String?) {
    if (isFinishing) return
    AlertDialog.Builder(this).setTitle(tr("$kind نتوانست این ویدیو را پخش کند", "$kind could not play this video"))
      .setMessage(reason ?: "")
      .setPositiveButton(tr("موتور Exo", "Use Exo")) { _, _ -> switchEngine(0) }
      .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }.show()
  }

  private fun title(uri: Uri) = runCatching {
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
  }.getOrNull() ?: uri.lastPathSegment ?: ""

  private fun open(i: Int, keep: Boolean = true) {
    val e = engine ?: return
    if (keep) save()
    index = i
    val uri = uris[i]
    val fresh = uri.toString() != currentKey
    currentKey = uri.toString()
    val key = currentKey
    prefs.edit().putString("last", key).apply()
    val pos = prefs.getLong(key, 0)
    name.text = title(uri)
    if (fresh) {
      pointA = -1; pointB = -1
      zoom = prefs.getFloat("z_$key", 1f); mode = prefs.getInt("m_$key", 0); aspect = prefs.getInt("a_$key", 0)
      val intro = introKey()
      introStart = prefs.getLong("is_$intro", -1); introEnd = prefs.getLong("ie_$intro", -1)
      extText = null; delayMs = 0; subScale = 1.0
      val saved = File(filesDir, "sub_${key.hashCode()}")
      val mime = prefs.getString("sm_$key", null)
      if (mime != null && saved.exists()) {
        extText = saved.readText()
        extExt = if (mime.contains("vtt")) "vtt" else if (mime.contains("ssa")) "ass" else "srt"
        delayMs = prefs.getLong("sd_$key", 0)
        val factor = prefs.getFloat("sr_$key", 1f)
        subScale = if (factor == 1f) 1.0 else factor.toDouble()
      }
    }
    runCatching { e.open(uri, pos) }.onFailure { return fail(it.message) }
    loadSubtitle()
    applyZoom(zoom)
    restartChip.visibility = if (pos > 5000) View.VISIBLE else View.GONE
    handler.removeCallbacks(hideRestart); handler.postDelayed(hideRestart, 6000)
  }

  private fun save() {
    val e = engine ?: return
    val length = e.length
    if (length <= 0 || currentKey.isEmpty()) return
    val pos = e.time
    prefs.edit().putLong(currentKey, if (pos < length - 5000) pos else 0).apply()
  }

  private fun saveView() {
    prefs.edit().putFloat("z_$currentKey", zoom).putInt("m_$currentKey", mode).putInt("a_$currentKey", aspect).apply()
  }

  private fun introKey(): String = runCatching {
    contentResolver.query(Uri.parse(currentKey), arrayOf(MediaStore.Video.Media.BUCKET_ID), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
  }.getOrNull() ?: currentKey

  // subtitle file picked by the user or synchronised by the AI; the delay is applied by the engine
  private fun loadSubtitle() {
    val e = engine ?: return
    val source = extText ?: return
    File(filesDir, "sub_${currentKey.hashCode()}").writeText(source)
    val mime = if (extExt == "vtt") "text/vtt" else if (extExt == "ass") "text/x-ssa" else "application/x-subrip"
    prefs.edit().putString("sm_$currentKey", mime).putLong("sd_$currentKey", delayMs).putFloat("sr_$currentKey", subScale.toFloat()).apply()
    val text = if (subScale != 1.0 && extExt != "ass") toSrt(parseCues(source), subScale, 0) else source
    val file = File(cacheDir, "alt_sub_${text.hashCode()}." + if (subScale != 1.0 && extExt != "ass") "srt" else extExt).apply { writeText(text) }
    e.addSubtitle(file)
    e.subDelay = delayMs
  }

  private fun smartSync() {
    if (extText != null && extExt == "ass") return toast(tr("برای ASS پشتیبانی نمی‌شود", "ASS is not supported"))
    val key = currentKey
    autoSync(Uri.parse(key), extText) { cues, fit ->
      if (key != currentKey) return@autoSync
      if (extText == null || fit.rewritten) { extText = toSrt(cues); extExt = "srt" }
      delayMs = if (fit.rewritten) 0 else fit.offsetMs
      subScale = if (fit.rewritten) 1.0 else fit.scale
      loadSubtitle()
    }
  }

  private fun matchRefreshRate() {
    val e = engine ?: return
    val fps = e.fps
    if (fps <= 0) return
    val rate = if (Math.abs(fps - Math.round(fps)) < 0.1f) Math.round(fps).toFloat() else fps
    @Suppress("DEPRECATION") val screen = windowManager.defaultDisplay
    val current = screen.mode
    val best = screen.supportedModes.filter {
      val times = Math.round(it.refreshRate / rate)
      it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight && times >= 1 && Math.abs(it.refreshRate - times * rate) < 0.8f
    }.maxByOrNull { it.refreshRate }
    if (best != null) window.attributes = window.attributes.also { it.preferredDisplayModeId = best.modeId }
    val surface = e.surface?.holder?.surface
    if (Build.VERSION.SDK_INT >= 30 && surface != null && surface.isValid)
      runCatching { surface.setFrameRate(rate, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE) }
  }

  private fun seekTo(ms: Long, fast: Boolean = false) {
    val e = engine ?: return
    val length = e.length
    if (length > 0) e.seek(ms.coerceIn(0, length), fast)
  }

  private fun toggle() { val e = engine ?: return; if (e.playing) e.pause() else e.play() }

  private fun refresh() {
    val e = engine ?: return
    val length = e.length
    val now = e.time
    if (length > 0 && !dragging) {
      cur.text = time(now); dur.text = if (remaining) "-" + time(length - now) else time(length)
      seek.progress = (now * 1000 / length).toInt()
    }
    if (e.playing != playingShown) { playingShown = e.playing; setIcon(playBtn, if (playingShown) Icon.PAUSE_BOLD else Icon.PLAY, Color.BLACK) }
    val speed = e.rate
    val text = (if (speed == speed.toInt().toFloat()) "${speed.toInt()}" else "$speed") + "×"
    if (speedKey.text.toString() != text) speedKey.text = text
    skipButton.visibility = if (!locked && !isInPictureInPictureMode && introStart >= 0 && now >= introStart && now < introEnd - 1000) View.VISIBLE else View.GONE
    if (++ticks % 10 == 0 && e.playing) save()
    val live = prefs.getBoolean("stats", false) && !isInPictureInPictureMode
    stats.visibility = if (live) View.VISIBLE else View.GONE
    if (live) {
      @Suppress("DEPRECATION") val hz = Math.round(windowManager.defaultDisplay.refreshRate)
      stats.text = "${e.videoWidth}×${e.videoHeight}  ${if (e.fps > 0) Math.round(e.fps) else "?"}fps\n${e.decoderName}\n" +
        (if (e.dropped.isEmpty()) "" else "dropped: ${e.dropped}\n") + "screen: ${hz}Hz"
    }
  }

  private fun setIcon(v: View, d: String, color: Int = Color.WHITE) {
    val filled = d == Icon.PLAY || d == Icon.PAUSE_BOLD || d == Icon.PREV || d == Icon.NEXT
    v.foreground = InsetDrawable(Icon(d, filled).tint(color), dp(if (v.tag == "big") 13 else 10))
  }

  private fun showUi() {
    ui.fadeIn()
    if (!locked) { top.fadeIn(-dp(24).toFloat()); bottom.fadeIn(dp(24).toFloat()) }
  }
  private fun hideUi() = ui.fadeOut()
  private fun poke() { showUi(); handler.removeCallbacks(hide); handler.postDelayed(hide, 4000) }

  private fun toast(s: String) {
    osd.text = s; osd.fadeIn()
    handler.removeCallbacks(hideOsd); handler.postDelayed(hideOsd, 900)
  }

  private fun buildUi() {
    fun pill(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    fun label(t: String, sp: Float) = TextView(this).apply { text = t; textSize = sp; setTextColor(Color.WHITE); gravity = Gravity.CENTER }
    fun button(d: String, what: String, size: Int = 44, f: () -> Unit) = View(this).apply {
      layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { setMargins(dp(2), 0, dp(2), 0) }
      if (size > 48) tag = "big"
      contentDescription = what; tooltipText = what
      setIcon(this, d)
      setOnClickListener { f(); if (!locked && !panel.isOpen) poke() }
      pressable()
    }
    ui = FrameLayout(this)
    top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; layoutDirection = if (isFa) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR; setPadding(dp(16), dp(10), dp(16), dp(10)); setBackgroundColor(skin.bar) }
    name = label("", 15f).apply { setTypeface(null, Typeface.BOLD); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; gravity = Gravity.START; setPadding(dp(8), 0, dp(8), 0) }
    top.addView(button(if (isFa) Icon.BACK_RTL else Icon.BACK, tr("بازگشت", "Back")) { finish() })
    top.addView(name, LinearLayout.LayoutParams(0, -2, 1f))
    top.addView(label(kind, 14f).apply { setTypeface(null, Typeface.BOLD); setOnClickListener { engineMenu() } }, dp(48), dp(44))
    top.addView(button(Icon.AUDIO, tr("صدا", "Audio")) { audioPanel() })
    top.addView(button(Icon.SUB, tr("زیرنویس", "Subtitle")) { subtitlePanel() })
    top.addView(button(Icon.MORE, tr("امکانات", "More")) { moreMenu() })

    side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; background = pill(0xAA000000.toInt(), 24); setPadding(dp(6), dp(6), dp(6), dp(6)) }
    speedKey = label("1×", 14f).apply { setTypeface(null, Typeface.BOLD); setOnClickListener { speedPanel() } }
    side.addView(speedKey, dp(44), dp(44))
    side.addView(button(Icon.CAMERA, tr("عکس", "Screenshot")) { screenshot() })
    side.addView(button(Icon.ROTATE, tr("چرخش", "Rotate")) {
      requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    })

    bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_LTR; setPadding(dp(16), dp(6), dp(16), dp(10)); setBackgroundColor(skin.bar) }
    val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    cur = label("0:00", 12f).apply { setTextColor(ACCENT) }; dur = label("0:00", 12f)
    dur.setOnClickListener { remaining = !remaining; refresh(); poke() }
    seek = SeekBar(this).apply {
      max = 1000; progressDrawable = seekTrack(this@AltActivity)
      thumb = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ACCENT); setSize(dp(12), dp(12)) }
      splitTrack = false; setPadding(dp(12), 0, dp(12), 0)
    }
    seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) {
        val length = engine?.length ?: 0L
        if (user && length > 0) { val target = length * p / 1000; cur.text = time(target); showFrame(target); poke() }
      }
      override fun onStartTrackingTouch(s: SeekBar) { dragging = true; preview.visibility = View.VISIBLE; showFrame(engine?.time ?: 0L) }
      override fun onStopTrackingTouch(s: SeekBar) { dragging = false; preview.visibility = View.GONE; seekTo((engine?.length ?: 0L) * s.progress / 1000) }
    })
    line.addView(cur); line.addView(seek, LinearLayout.LayoutParams(0, dp(32), 1f)); line.addView(dur)

    val tools = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    tools.addView(button(Icon.LOCK, tr("قفل صفحه", "Lock")) {
      locked = true; top.visibility = View.GONE; side.visibility = View.GONE; bottom.visibility = View.GONE; unlock.visibility = View.VISIBLE
    })
    tools.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
    tools.addView(button(Icon.PREV, tr("قبلی", "Previous")) { if (index > 0) open(index - 1) else seekTo(0) })
    playBtn = button(Icon.PLAY, tr("پخش و توقف", "Play/Pause"), 64) { toggle() }
    playBtn.background = pill(ACCENT, 32)
    setIcon(playBtn, Icon.PLAY, Color.BLACK)
    tools.addView(playBtn)
    tools.addView(button(Icon.NEXT, tr("بعدی", "Next")) { if (index < uris.lastIndex) open(index + 1) })
    tools.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
    val fit = button(Icon.FIT, tr("اندازه‌ی تصویر", "Picture size")) { mode = (mode + 1) % 4; zoom = 1f; applyMode(); toast(modes()[mode]) }
    fit.setOnLongClickListener { ratioMenu(); true }
    tools.addView(fit)
    tools.addView(button(Icon.PIP, tr("تصویر در تصویر", "Picture in picture")) { enterPictureInPictureMode(PictureInPictureParams.Builder().build()) })
    bottom.addView(line); bottom.addView(tools)

    unlock = button(Icon.UNLOCK, tr("باز کردن قفل", "Unlock"), 48) {}
    unlock.background = pill(0xAA000000.toInt(), 24); unlock.visibility = View.GONE
    unlock.setOnClickListener { locked = false; unlock.visibility = View.GONE; side.visibility = View.VISIBLE; top.visibility = View.VISIBLE; bottom.visibility = View.VISIBLE; poke() }

    ui.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
    ui.addView(side, FrameLayout.LayoutParams(dp(60), -2, Gravity.TOP or Gravity.RIGHT).apply { topMargin = dp(80); rightMargin = dp(14) })
    ui.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
    ui.addView(unlock, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER_VERTICAL or Gravity.LEFT).apply { leftMargin = dp(14) })
    ui.setOnApplyWindowInsetsListener { v, insets ->
      val c = insets.displayCutout
      v.setPadding(c?.safeInsetLeft ?: 0, c?.safeInsetTop ?: 0, c?.safeInsetRight ?: 0, c?.safeInsetBottom ?: 0)
      insets
    }
    root.addView(ui)
    preview = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
    previewImage = ImageView(this).also { preview.addView(it, dp(160), dp(90)) }
    previewTime = label("", 14f).also { preview.addView(it) }
    root.addView(preview, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(140) })
    skipButton = label(tr("رد کردن تیتراژ", "Skip intro"), 15f).apply {
      background = pill(skin.bar, 22); setPadding(dp(20), dp(10), dp(20), dp(10)); visibility = View.GONE
      setOnClickListener { seekTo(introEnd) }
    }
    root.addView(skipButton, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.RIGHT).apply { bottomMargin = dp(140); rightMargin = dp(24) })
    restartChip = label(tr("پخش از اول", "Start over"), 14f).apply {
      background = pill(skin.bar, 22); setPadding(dp(18), dp(10), dp(18), dp(10)); visibility = View.GONE
      setOnClickListener { seekTo(0); visibility = View.GONE }
    }
    root.addView(restartChip, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.LEFT).apply { bottomMargin = dp(140); leftMargin = dp(24) })
    stats = label("", 11f).apply { gravity = Gravity.LEFT; background = pill(0x99000000.toInt(), 10); setPadding(dp(10), dp(6), dp(10), dp(6)); visibility = View.GONE; textDirection = View.TEXT_DIRECTION_LTR }
    root.addView(stats, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.LEFT).apply { topMargin = dp(80); leftMargin = dp(24) })
    level = LevelBar(this).apply { visibility = View.GONE }
    root.addView(level, FrameLayout.LayoutParams(dp(72), dp(200), Gravity.CENTER_VERTICAL or Gravity.LEFT).apply { leftMargin = dp(32); rightMargin = dp(32) })
    osd = label("", 20f).apply { background = pill(0xBB000000.toInt(), 40); setPadding(dp(22), dp(12), dp(22), dp(12)); visibility = View.GONE }
    root.addView(osd, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply { topMargin = dp(90) })
  }

  private fun showLevel(label: String, value: Float, left: Boolean) {
    level.set(label, value)
    (level.layoutParams as FrameLayout.LayoutParams).gravity = Gravity.CENTER_VERTICAL or if (left) Gravity.LEFT else Gravity.RIGHT
    level.requestLayout(); level.fadeIn()
    handler.removeCallbacks(hideLevel); handler.postDelayed(hideLevel, 900)
  }

  private fun volume(up: Boolean) {
    val fx = effects ?: return
    val audio = getSystemService(AudioManager::class.java)
    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    val now = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
    if (up && now == max) fx.setBoost((fx.boost + 1.5).coerceAtMost(15.0))
    else if (!up && fx.boost > 0) fx.setBoost((fx.boost - 1.5).coerceAtLeast(0.0))
    else audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (up) 1 else -1, 0)
    val percent = audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max + Math.round(fx.boost / 15 * 100).toInt()
    showLevel(tr("صدا", "Volume") + "\n$percent%", percent / 200f, true)
  }

  private fun brightness(up: Boolean) {
    window.attributes = window.attributes.also {
      val now = if (it.screenBrightness < 0) 0.5f else it.screenBrightness
      it.screenBrightness = (now + if (up) 0.05f else -0.05f).coerceIn(0.02f, 1f)
      showLevel(tr("نور", "Brightness") + "\n${(it.screenBrightness * 100).toInt()}%", it.screenBrightness, false)
    }
  }

  private fun applyZoom(z: Float) {
    zoom = z.coerceIn(0.25f, 4f)
    engine?.view?.let { it.scaleX = zoom; it.scaleY = zoom }
  }

  // 0 keeps the video's own shape
  private fun ratio() = floatArrayOf(0f, 1f, 4f / 3, 16f / 9, 1.6f, 2.21f, 2.35f, 2.39f, 1.25f)[aspect.coerceIn(0, 8)]

  private fun applyMode() {
    engine?.scale(mode, ratio())
    applyZoom(zoom)
    saveView()
  }

  private fun ratioMenu() {
    val ratios = arrayOf(tr("پیش‌فرض", "Default"), "1:1", "4:3", "16:9", "16:10", "2.21:1", "2.35:1", "2.39:1", "5:4")
    val items = modes() + ratios.map { tr("نسبت", "Ratio") + ": " + it }
    choose(items.toList()) { w ->
      if (w < 4) mode = w else aspect = w - 4
      zoom = 1f; applyMode(); toast(items[w])
    }
    panel.number(tr("اندازه‌ی تصویر", "Picture size"), Math.round(zoom * 100).toDouble(), 25.0, 400.0, 1.0, "%") { applyZoom((it / 100).toFloat()); saveView() }
  }

  private fun endScrub() {
    if (scrubTo < 0) return
    seekTo(scrubTo)
    scrubTo = -1
  }

  private fun gestures() {
    val touch = View(this)
    root.addView(touch, 1, FrameLayout.LayoutParams(-1, -1))
    val d = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
      override fun onDown(e: MotionEvent): Boolean { axis = 0; acc = 0f; scrubTo = -1; return true }
      override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
        if (panel.isOpen) panel.close() else if (ui.isShowing) hideUi() else poke()
        return true
      }
      override fun onDoubleTap(e: MotionEvent): Boolean {
        if (locked) return true
        val step = prefs.getInt("step", 10)
        val now = engine?.time ?: return true
        if (e.x < touch.width / 3) { seekTo(now - step * 1000L); toast("−${step}s") }
        else if (e.x > touch.width * 2 / 3) { seekTo(now + step * 1000L); toast("+${step}s") }
        else toggle()
        return true
      }
      override fun onLongPress(e: MotionEvent) {
        val p = engine ?: return
        if (locked || multi || !p.playing) return
        oldSpeed = p.rate; p.rate = 2f; toast("2×"); handler.removeCallbacks(hideOsd); hideUi()
      }
      override fun onScroll(a: MotionEvent?, b: MotionEvent, dx: Float, dy: Float): Boolean {
        val p = engine ?: return true
        if (locked || a == null) return true
        if (axis == 0) axis = if (Math.abs(dx) > Math.abs(dy)) 1 else 2
        if (axis == 1) {
          val length = p.length
          if (length > 0) {
            if (scrubTo < 0) { scrubFrom = p.time; scrubTo = scrubFrom }
            scrubTo = (scrubTo - dx * 100).toLong().coerceIn(0, length)
            seekTo(scrubTo, true)
            val moved = (scrubTo - scrubFrom) / 1000
            toast(time(scrubTo) + "  [" + (if (moved >= 0) "+" else "−") + Math.abs(moved) + "s]")
          }
        } else {
          acc += dy
          if (Math.abs(acc) < 24) return true
          val up = acc > 0; acc = 0f
          if (a.x > touch.width / 2) volume(up) else brightness(up)
        }
        return true
      }
    })
    val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
      override fun onScale(s: ScaleGestureDetector): Boolean { applyZoom(zoom * s.scaleFactor); toast("${Math.round(zoom * 100)}%"); return true }
      override fun onScaleEnd(s: ScaleGestureDetector) { saveView() }
    })
    pinch.isQuickScaleEnabled = false
    fun release() { if (oldSpeed > 0) { engine?.rate = oldSpeed; oldSpeed = 0f; osd.fadeOut() } }
    touch.setOnTouchListener { _, e ->
      if (e.actionMasked == MotionEvent.ACTION_DOWN) multi = false
      if (!locked) pinch.onTouchEvent(e)
      if (e.pointerCount > 1 && !locked && !multi) {
        multi = true
        endScrub(); release()
        val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
        d.onTouchEvent(cancel); cancel.recycle()
        hideUi()
      }
      if (multi) return@setOnTouchListener true
      if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) { endScrub(); release() }
      d.onTouchEvent(e)
    }
  }

  private fun openPanel(title: String) { hideUi(); panel.open(title) }

  private fun choose(items: List<String>, f: (Int) -> Unit) {
    openPanel("")
    items.forEachIndexed { i, t -> panel.item(t) { panel.close(); f(i) } }
  }

  private fun speedPanel() {
    val e = engine ?: return
    openPanel(tr("سرعت پخش", "Speed"))
    val v = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)
    panel.chips(v.map { "$it×" }, v.indexOf(e.rate)) { e.rate = v[it]; handler.postDelayed({ speedPanel() }, 100) }
    panel.number(tr("سرعت دلخواه", "Custom"), e.rate.toDouble(), 0.1, 4.0, 0.05, "×") { e.rate = it.toFloat() }
  }

  private fun tracks(audio: Boolean, again: () -> Unit) {
    val e = engine ?: return
    val list = e.tracks(audio)
    fun pick(id: Int) { e.select(audio, id); handler.postDelayed({ again() }, 250) }
    list.forEach { t -> panel.radio(t.name, t.selected) { pick(t.id) } }
    panel.radio(tr("خاموش", "Disable"), list.none { it.selected }) { pick(-1) }
  }

  private fun audioPanel() {
    openPanel(tr("صدا", "Audio Track"))
    tracks(true) { audioPanel() }
    panel.divider()
    panel.item(tr("بهبود صدا", "Enhance audio")) { enhancePanel() }
    panel.item(tr("اکولایزر", "Equalizer")) { equalizerMenu() }
  }

  private fun subtitlePanel() {
    val e = engine ?: return
    openPanel(tr("زیرنویس", "Subtitle"))
    tracks(false) { subtitlePanel() }
    panel.divider()
    panel.item(tr("هماهنگی خودکار با هوش مصنوعی", "Auto sync (AI)")) { panel.close(); smartSync() }
    panel.item(tr("باز کردن فایل", "Open")) { panel.close(); startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*"), 3) }
    panel.number(tr("هماهنگی", "Synchronization"), delayMs / 1000.0, -600.0, 600.0, 0.1, "s") {
      delayMs = Math.round(it * 1000); e.subDelay = delayMs
      prefs.edit().putLong("sd_$currentKey", delayMs).apply()
    }
    // MPV restyles live, VLC reads the style when it starts
    fun styled() { (engine as? MpvEngine)?.style() }
    fun adjust(key: String, def: Float, lo: Double, hi: Double, title: String) =
      panel.number(title, Math.round(prefs.getFloat(key, def) * 1000) / 10.0, lo, hi, 0.1, "%") {
        prefs.edit().putFloat(key, (it / 100).toFloat()).apply(); styled()
      }
    adjust("subSize", 0.053f, 1.0, 30.0, tr("اندازه", "Size"))
    adjust("subBottom", 0.08f, 0.0, 90.0, tr("ارتفاع", "Position"))
    panel.chips(listOf(tr("سفید", "White"), tr("زرد", "Yellow"), tr("آبی", "Cyan")), prefs.getInt("subColor", 0)) { prefs.edit().putInt("subColor", it).apply(); styled(); subtitlePanel() }
    panel.check(tr("پس‌زمینه", "Background"), prefs.getBoolean("subBack", false)) { prefs.edit().putBoolean("subBack", it).apply(); styled() }
    if (kind == "VLC") panel.item(tr("اعمال ظاهر زیرنویس", "Apply subtitle style")) { restart() }
  }

  private fun enhancePanel() {
    val fx = effects ?: return
    openPanel(tr("بهبود صدا و تصویر", "Enhance"))
    fun change() { if (!fx.apply()) toast(tr("در این گوشی پشتیبانی نمی‌شود", "Not supported on this phone")) }
    panel.toggle(tr("تنظیم خودکار بلندی (کل فیلم)", "Automatic level (whole film)"), fx.auto) { fx.auto = it; change() }
    panel.note(tr("تنظیم با هوش مصنوعی مخصوص موتور Exo است", "The AI sound mode is on the Exo engine"))
    panel.toggle(tr("بهبود صدا (دستی)", "Manual enhance"), fx.manual) { fx.manual = it; change() }
    panel.slider(tr("حذف همهمه", "Rumble cut"), 20, 1000, fx.bass) { fx.bass = it; change() }
    panel.slider(tr("وضوح گفتگو", "Dialogue"), -12, 24, fx.voice) { fx.voice = it; change() }
    panel.slider(tr("مرز خش", "Hiss limit"), 1000, 20000, fx.hiss) { fx.hiss = it; change() }
    panel.slider(tr("بلندی", "Gain"), -12, 24, fx.gain) { fx.gain = it; change() }
    panel.divider()
    panel.toggle(tr("بهبود تصویر", "Enhance picture"), prefs.getBoolean("enPic", false)) {
      prefs.edit().putBoolean("enPic", it).apply()
      // VLC needs a different video surface for this
      if (kind == "VLC") restart() else applyPicture()
    }
    fun picture(title: String, key: String, def: Int, hi: Int) =
      panel.slider(title, 0, hi, prefs.getInt(key, def)) { prefs.edit().putInt(key, it).apply(); applyPicture() }
    picture(tr("روشنایی", "Brightness"), "enBr", 110, 300)
    picture(tr("کنتراست", "Contrast"), "enCt", 110, 300)
    picture(tr("رنگ", "Color"), "enSa", 110, 300)
    if (kind == "MPV") picture(tr("وضوح تصویر", "Sharpness"), "enSh", 30, 100)
  }

  private fun applyPicture() {
    engine?.picture(prefs.getBoolean("enPic", false), prefs.getInt("enBr", 110) / 100f, prefs.getInt("enCt", 110) / 100f,
      prefs.getInt("enSa", 110) / 100f, prefs.getInt("enSh", 30) / 200f)
  }

  private fun equalizerMenu() {
    val fx = effects ?: return
    hideUi()
    runCatching {
      val q = fx.equalizer
      panel.open(tr("اکولایزر", "Equalizer"))
      panel.toggle(tr("فعال", "Enabled"), q.enabled) { q.setEnabled(it) }
      val names = (0 until q.numberOfPresets).map { q.getPresetName(it.toShort()) }
      panel.chips(names, preset) { q.usePreset(it.toShort()); q.setEnabled(true); preset = it; equalizerMenu() }
      panel.divider()
      val range = q.bandLevelRange
      val count = q.numberOfBands.toInt()
      val labels = (0 until count).map { val hz = q.getCenterFreq(it.toShort()) / 1000; if (hz >= 1000) "${hz / 1000}k" else "$hz" }
      panel.bands(labels, range[0].toInt(), range[1].toInt(), (0 until count).map { q.getBandLevel(it.toShort()).toInt() }) { band, value ->
        q.setBandLevel(band.toShort(), value.toShort()); q.setEnabled(true); preset = -1
      }
    }.onFailure { toast(tr("در این گوشی پشتیبانی نمی‌شود", "Not supported on this phone")) }
  }

  private fun moreMenu() {
    openPanel(tr("امکانات", "More"))
    val bg = prefs.getBoolean("bg", false)
    fun go(f: () -> Unit): () -> Unit = { panel.close(); f() }
    panel.grid(listOf(
      Tile(Icon.STAR, tr("بهبود", "Enhance")) { enhancePanel() },
      Tile(Icon.TUNE, tr("اکولایزر", "Equalizer"), effects?.equalizerOn == true) { equalizerMenu() },
      Tile(Icon.SPEAKER, tr("تقویت صدا", "Boost")) { boostMenu() },
      Tile(Icon.AB, if (pointA < 0) "A-B" else if (pointB < 0) "A-B: B?" else "A-B ✓", pointA >= 0, go { abStep() }),
      Tile(Icon.REPEAT, tr("تکرار", "Repeat"), repeat != 0) { repeatMenu() },
      Tile(Icon.SHUFFLE, tr("تصادفی", "Shuffle"), shuffle) { shuffle = !shuffle; moreMenu() },
      Tile(Icon.TIMER, tr("تایمر خواب", "Sleep")) { sleepMenu() },
      Tile(Icon.HEADPHONES, tr("پس‌زمینه", "Background"), bg) { prefs.edit().putBoolean("bg", !bg).apply(); moreMenu() },
      Tile(Icon.SUB, tr("زیرنویس", "Subtitle")) { subtitlePanel() },
      Tile(Icon.CAMERA, tr("عکس", "Screenshot"), false, go { screenshot() }),
      Tile(Icon.INFO, tr("مشخصات", "Info")) { info() },
      Tile(Icon.CHIP, tr("دیکودر", "Decoder")) { engineMenu() },
      Tile(Icon.SKIP, tr("تیتراژ", "Intro"), false, go { introMenu() }),
      Tile(Icon.LIST, tr("لیست پخش", "Playlist")) { playlistPanel() },
      Tile(Icon.CLOCK, tr("پرش به زمان", "Go to time"), false, go { goToTime() }),
      Tile(Icon.FRAME, tr("فریم‌به‌فریم", "Frame step")) { framePanel() },
      Tile(Icon.DOUBLE, tr("پرش دوضربه", "Seek step")) { stepPanel() },
      Tile(Icon.PALETTE, tr("رنگ پلیر", "Color"), false, go { pickSkin { restart() } }),
      Tile(Icon.STATS, tr("آمار زنده", "Live stats"), prefs.getBoolean("stats", false)) { prefs.edit().putBoolean("stats", !prefs.getBoolean("stats", false)).apply(); moreMenu() }
    ))
  }

  private fun boostMenu() {
    val fx = effects ?: return
    openPanel(tr("تقویت صدا", "Volume boost"))
    panel.number(tr("تقویت", "Boost"), fx.boost, 0.0, 30.0, 0.5, " dB") { fx.setBoost(it) }
  }

  private fun abStep() {
    val now = engine?.time ?: return
    if (pointA < 0) { pointA = now; toast("A " + time(now)) }
    else if (pointB < 0 && now > pointA) { pointB = now; seekTo(pointA); toast("B " + time(now)) }
    else { pointA = -1; pointB = -1; toast("A-B " + tr("خاموش", "off")) }
  }

  private fun repeatMenu() {
    openPanel(tr("تکرار پخش", "Repeat"))
    panel.chips(listOf(tr("خاموش", "Off"), tr("همین ویدیو", "This video"), tr("همه", "All")), repeat) { repeat = it; repeatMenu() }
  }

  private fun sleepMenu() {
    openPanel(tr("تایمر خواب", "Sleep timer"))
    val minutes = intArrayOf(15, 30, 45, 60, 90)
    val items = listOf(tr("خاموش", "Off")) + minutes.map { "$it " + tr("دقیقه", "min") } + tr("آخر ویدیو", "End of video")
    panel.chips(items, sleepChoice) { i ->
      sleepChoice = i
      handler.removeCallbacks(sleep)
      stopAtEnd = i == items.lastIndex
      if (i in 1..minutes.size) handler.postDelayed(sleep, minutes[i - 1] * 60000L)
      sleepMenu()
    }
    panel.item(tr("زمان دلخواه (دقیقه)", "Custom minutes")) {
      panel.ask(tr("دقیقه", "Minutes"), "20") {
        sleepChoice = -1
        handler.removeCallbacks(sleep); stopAtEnd = false
        if (it > 0) handler.postDelayed(sleep, (it * 60000).toLong())
        toast(tr("تنظیم شد", "Set"))
      }
    }
  }

  private fun info() {
    val e = engine ?: return
    val text = "${name.text}\n\n${e.videoWidth} × ${e.videoHeight}\n${time(e.length)}\n${e.fps} fps\n${e.decoderName}" +
      (if (e.dropped.isEmpty()) "" else "\n" + tr("فریم‌های جاافتاده: ", "Dropped frames: ") + e.dropped)
    openPanel(tr("مشخصات ویدیو", "Video info")); panel.note(text)
  }

  private fun introMenu() {
    val now = engine?.time ?: return
    choose(listOf(tr("شروع تیتراژ همین‌جاست", "Intro starts here"), tr("پایان تیتراژ همین‌جاست", "Intro ends here"), tr("پاک کردن", "Clear"))) { i ->
      if (i == 0) { introStart = now; if (introEnd <= now) introEnd = -1 }
      else if (i == 1) { introEnd = now; if (introStart < 0 || introStart >= now) introStart = 0 }
      else { introStart = -1; introEnd = -1 }
      val intro = introKey()
      prefs.edit().putLong("is_$intro", introStart).putLong("ie_$intro", introEnd).apply()
      toast(tr("ذخیره شد", "Saved"))
    }
  }

  private fun playlistPanel() {
    openPanel(tr("لیست پخش", "Playlist"))
    uris.forEachIndexed { i, u -> panel.radio(title(u), i == index) { panel.close(); open(i) } }
  }

  private fun goToTime() {
    val e = engine ?: return
    val input = EditText(this).apply { hint = "1:23:45"; setText(time(e.time)); selectAll() }
    AlertDialog.Builder(this).setTitle(tr("پرش به زمان", "Go to time")).setView(input)
      .setPositiveButton("OK") { _, _ ->
        val parts = input.text.toString().trim().split(":").map { it.toLongOrNull() }
        if (parts.size <= 3 && parts.all { it != null && it >= 0 }) seekTo(parts.fold(0L) { sum, v -> sum * 60 + v!! } * 1000)
        else toast(tr("زمان نادرست است", "Invalid time"))
      }
      .setNegativeButton(android.R.string.cancel, null).show()
  }

  private fun framePanel() {
    val e = engine ?: return
    e.pause()
    openPanel(tr("فریم‌به‌فریم", "Frame step"))
    panel.item(tr("فریم بعد", "Next frame")) { e.frame(1) }
    panel.item(tr("فریم قبل", "Previous frame")) { e.frame(-1) }
    panel.item(tr("عکس از این فریم", "Screenshot this frame")) { screenshot() }
  }

  private fun stepPanel() {
    openPanel(tr("پرش با دو ضربه", "Double-tap seek"))
    val steps = listOf(5, 10, 15, 30, 60)
    panel.chips(steps.map { "$it " + tr("ثانیه", "s") }, steps.indexOf(prefs.getInt("step", 10))) { prefs.edit().putInt("step", steps[it]).apply(); stepPanel() }
  }

  private fun engineMenu() {
    openPanel(tr("موتور پخش", "Engine"))
    panel.radio("Exo", false) { switchEngine(0) }
    panel.radio("VLC", kind == "VLC") { if (kind != "VLC") switchEngine(1) }
    panel.radio("MPV", kind == "MPV") { if (kind != "MPV") switchEngine(2) }
    panel.divider()
    if (kind == "VLC") {
      val hardware = prefs.getBoolean("vlcHw", true)
      fun use(hw: Boolean) { panel.close(); prefs.edit().putBoolean("vlcHw", hw).apply(); open(index) }
      panel.radio(tr("سخت‌افزاری", "Hardware"), hardware) { use(true) }
      panel.radio(tr("نرم‌افزاری", "Software"), !hardware) { use(false) }
    } else {
      listOf(tr("خودکار (HW+)", "Auto (HW+)"), tr("سخت‌افزاری با کپی (HW)", "Hardware copy (HW)"), tr("نرم‌افزاری (SW)", "Software (SW)")).forEachIndexed { n, t ->
        panel.radio(t, prefs.getInt("mpvDecoder", 0) == n) { panel.close(); prefs.edit().putInt("mpvDecoder", n).apply(); (engine as? MpvEngine)?.applyDecoder() }
      }
    }
  }

  private fun drop() {
    handler.removeCallbacksAndMessages(null)
    engine?.release(); engine = null
    effects?.release(); effects = null
  }

  private fun switchEngine(n: Int) {
    save()
    prefs.edit().putInt("engine", n).apply()
    drop()
    startActivity(Intent(intent).setClass(this, if (n == 0) PlayerActivity::class.java else AltActivity::class.java)
      .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).putParcelableArrayListExtra("uris", ArrayList(uris)).putExtra("i", index))
    finish()
  }

  private fun restart() {
    save()
    drop()
    recreate()
  }

  private fun showFrame(ms: Long) {
    previewTime.text = time(ms)
    if (loadingFrame) return
    loadingFrame = true
    val key = currentKey
    frames.execute {
      val frame = runCatching {
        if (retrieverKey != key) {
          retriever?.release()
          retriever = MediaMetadataRetriever().apply { setDataSource(this@AltActivity, Uri.parse(key)) }
          retrieverKey = key
        }
        retriever?.getScaledFrameAtTime(ms * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 180)
      }.getOrNull()
      handler.post { loadingFrame = false; previewImage.setImageBitmap(frame) }
    }
  }

  private fun screenshot() {
    engine?.snapshot { shot ->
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

  override fun onActivityResult(c: Int, r: Int, data: Intent?) {
    val u = data?.data ?: return
    runCatching {
      val file = title(u)
      val bytes = contentResolver.openInputStream(u)!!.use { it.readBytes() }
      val utf16 = bytes.size >= 2 && ((bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) || (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()))
      var text = String(bytes, if (utf16) Charsets.UTF_16 else Charsets.UTF_8)
      if (!utf16 && text.contains('\uFFFD')) text = String(bytes, Charset.forName("windows-1256"))
      extText = text.removePrefix("\uFEFF")
      extExt = if (file.endsWith(".vtt", true)) "vtt" else if (file.endsWith(".ass", true) || file.endsWith(".ssa", true)) "ass" else "srt"
      delayMs = 0; subScale = 1.0
      loadSubtitle()
    }.onFailure { toast(tr("ناموفق", "Failed")) }
  }

  override fun onSaveInstanceState(b: Bundle) { super.onSaveInstanceState(b); b.putInt("i", index); b.putInt("repeat", repeat); b.putBoolean("shuffle", shuffle) }
  override fun onStart() { super.onStart(); engine?.resume() }
  override fun onStop() {
    super.onStop()
    val e = engine ?: return
    save()
    if (isFinishing || !prefs.getBoolean("bg", false)) e.pause()
    e.suspend()
  }
  override fun onPictureInPictureModeChanged(pip: Boolean, c: Configuration) { if (pip) {
      ui.visibility = View.GONE; osd.visibility = View.GONE; level.visibility = View.GONE
      stats.visibility = View.GONE; skipButton.visibility = View.GONE; restartChip.visibility = View.GONE
    }
  }
  @Deprecated("back") override fun onBackPressed() { if (::panel.isInitialized && panel.isOpen) panel.close() else if (!locked) super.onBackPressed() }
  override fun onDestroy() {
    super.onDestroy()
    drop()
    frames.execute { retriever?.release() }
    frames.shutdown()
  }
}
