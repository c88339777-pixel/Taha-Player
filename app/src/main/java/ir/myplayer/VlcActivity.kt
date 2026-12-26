package ir.myplayer

import android.app.Activity
import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.*
import android.provider.OpenableColumns
import android.view.*
import android.widget.*
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File
import java.nio.charset.Charset

// the second engine: libVLC with the same look and the everyday controls
class VlcActivity : Activity() {
  private val prefs by lazy { getSharedPreferences("p", 0) }
  private var lib: LibVLC? = null
  private var player: MediaPlayer? = null
  private lateinit var video: VLCVideoLayout
  private lateinit var uris: List<Uri>
  private var index = 0
  private var descriptor: ParcelFileDescriptor? = null
  private var surfaceLost = false
  private var subtitle: Uri? = null
  private var externalText: String? = null
  private var attached = false
  private var locked = false
  private var scale = 0
  private var oldSpeed = 0f
  private var axis = 0
  private var acc = 0f
  private var scrubTo = -1L
  private var dragging = false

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
  private lateinit var level: LevelBar
  private lateinit var panel: SidePanel

  private val handler = Handler(Looper.getMainLooper())
  private val hide = Runnable { if (player?.isPlaying == true) hideUi() }
  private val hideOsd = Runnable { osd.fadeOut() }
  private val hideLevel = Runnable { level.fadeOut() }
  private var ticks = 0
  private val tick = object : Runnable { override fun run() { refresh(); handler.postDelayed(this, 500) } }

  private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
  private fun time(ms: Long): String { val s = ms.coerceAtLeast(0) / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }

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
    loadSkin()

    val root = FrameLayout(this).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR; setBackgroundColor(Color.BLACK) }
    video = VLCVideoLayout(this)
    root.addView(video, FrameLayout.LayoutParams(-1, -1))
    buildUi(root)
    panel = SidePanel(this, root)
    setContentView(root)
    @Suppress("DEPRECATION")
    window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    gestures()

    val engine = runCatching { LibVLC(this, arrayListOf("--audio-time-stretch")) }.getOrElse { return fail(it.message) }
    lib = engine
    val mp = MediaPlayer(engine)
    player = mp
    mp.setEventListener { e ->
      when (e.type) {
        MediaPlayer.Event.Playing -> {
          setIcon(playBtn, Icon.PAUSE_BOLD, Color.BLACK)
          subtitle?.let { mp.addSlave(IMedia.Slave.Type.Subtitle, it, true); subtitle = null }
          poke()
        }
        MediaPlayer.Event.Paused, MediaPlayer.Event.Stopped -> setIcon(playBtn, Icon.PLAY, Color.BLACK)
        MediaPlayer.Event.Vout -> matchRefreshRate()
        MediaPlayer.Event.EndReached -> {
          prefs.edit().putLong(uris[index].toString(), 0).apply()
          handler.post { if (index < uris.lastIndex) open(index + 1) else finish() }
        }
        MediaPlayer.Event.EncounteredError -> fail(null)
      }
    }
    attach()
    open(index)
    tick.run()
  }

  private fun fail(reason: String?) {
    if (isFinishing) return
    AlertDialog.Builder(this).setTitle(tr("VLC نتوانست این ویدیو را پخش کند", "VLC could not play this video"))
      .setMessage(reason ?: "")
      .setPositiveButton(tr("موتور Exo", "Use Exo")) { _, _ -> useExo() }
      .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }.show()
  }

  private fun attach() {
    if (attached) return
    player?.attachViews(video, null, true, false)
    attached = true
  }

  private fun open(i: Int) {
    val mp = player ?: return
    val engine = lib ?: return
    save()
    index = i
    val uri = uris[i]
    val key = uri.toString()
    prefs.edit().putString("last", key).apply()
    val resumeAt = prefs.getLong(key, 0)
    subtitle = null; externalText = null
    name.text = runCatching {
      contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull() ?: uri.lastPathSegment ?: ""
    runCatching {
      mp.stop()
      descriptor?.close(); descriptor = null
      val media = if (uri.scheme == "content") {
        val d = contentResolver.openFileDescriptor(uri, "r")!!
        descriptor = d
        Media(engine, d.fileDescriptor)
      } else Media(engine, uri)
      val hardware = prefs.getBoolean("vlcHw", true)
      media.setHWDecoderEnabled(hardware, false)
      // open at the saved position, so decoding starts from a key frame instead of jumping mid-way
      if (resumeAt > 0) media.addOption(":start-time=${resumeAt / 1000.0}")
      mp.media = media
      media.release()
      mp.play()
    }.onFailure { fail(it.message) }
  }

  private fun save() {
    val mp = player ?: return
    val length = mp.length
    if (length <= 0) return
    val pos = mp.time
    prefs.edit().putLong(uris[index].toString(), if (pos < length - 5000) pos else 0).apply()
  }

  private fun matchRefreshRate() {
    val track = player?.currentVideoTrack ?: return
    if (track.frameRateDen <= 0 || track.frameRateNum <= 0) return
    val rate = track.frameRateNum.toFloat() / track.frameRateDen
    @Suppress("DEPRECATION") val screen = windowManager.defaultDisplay
    val current = screen.mode
    val best = screen.supportedModes.filter {
      val times = Math.round(it.refreshRate / rate)
      it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight && times >= 1 && Math.abs(it.refreshRate - times * rate) < 0.8f
    }.maxByOrNull { it.refreshRate } ?: return
    window.attributes = window.attributes.also { it.preferredDisplayModeId = best.modeId }
  }

  private fun seekTo(ms: Long) {
    val mp = player ?: return
    if (mp.length > 0) mp.time = ms.coerceIn(0, mp.length)
  }

  private fun toggle() { val mp = player ?: return; if (mp.isPlaying) mp.pause() else mp.play() }

  private fun refresh() {
    val mp = player ?: return
    val length = mp.length
    if (length > 0 && !dragging) {
      val now = mp.time
      cur.text = time(now); dur.text = time(length); seek.progress = (now * 1000 / length).toInt()
    }
    val speed = mp.rate
    val text = (if (speed == speed.toInt().toFloat()) "${speed.toInt()}" else "$speed") + "×"
    if (speedKey.text.toString() != text) speedKey.text = text
    if (++ticks % 10 == 0 && mp.isPlaying) save()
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

  private fun buildUi(root: FrameLayout) {
    fun pill(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    fun label(t: String, sp: Float) = TextView(this).apply { text = t; textSize = sp; setTextColor(Color.WHITE); gravity = Gravity.CENTER }
    fun button(d: String, what: String, size: Int = 44, f: () -> Unit) = View(this).apply {
      layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { setMargins(dp(2), 0, dp(2), 0) }
      if (size > 48) tag = "big"
      contentDescription = what; tooltipText = what
      setIcon(this, d)
      setOnClickListener { f(); if (!locked) poke() }
      pressable()
    }
    ui = FrameLayout(this)
    top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; layoutDirection = if (isFa) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR; setPadding(dp(16), dp(10), dp(16), dp(10)); setBackgroundColor(skin.bar) }
    name = label("", 15f).apply { setTypeface(null, Typeface.BOLD); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; gravity = Gravity.START; setPadding(dp(8), 0, dp(8), 0) }
    top.addView(button(if (isFa) Icon.BACK_RTL else Icon.BACK, tr("بازگشت", "Back")) { finish() })
    top.addView(name, LinearLayout.LayoutParams(0, -2, 1f))
    top.addView(label("VLC", 14f).apply { setTypeface(null, Typeface.BOLD); setOnClickListener { engineMenu() } }, dp(48), dp(44))
    top.addView(button(Icon.AUDIO, tr("صدا", "Audio")) { audioPanel() })
    top.addView(button(Icon.SUB, tr("زیرنویس", "Subtitle")) { subtitlePanel() })

    side = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; background = pill(0xAA000000.toInt(), 24); setPadding(dp(6), dp(6), dp(6), dp(6)) }
    speedKey = label("1×", 14f).apply { setTypeface(null, Typeface.BOLD); setOnClickListener { speedPanel() } }
    side.addView(speedKey, dp(44), dp(44))
    side.addView(button(Icon.ROTATE, tr("چرخش", "Rotate")) {
      requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    })

    bottom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_LTR; setPadding(dp(16), dp(6), dp(16), dp(10)); setBackgroundColor(skin.bar) }
    val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    cur = label("0:00", 12f).apply { setTextColor(ACCENT) }; dur = label("0:00", 12f)
    seek = SeekBar(this).apply {
      max = 1000; progressDrawable = seekTrack(this@VlcActivity)
      thumb = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ACCENT); setSize(dp(12), dp(12)) }
      splitTrack = false; setPadding(dp(12), 0, dp(12), 0)
    }
    seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
      override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { val length = player?.length ?: 0L; if (user && length > 0) { cur.text = time(length * p / 1000); poke() } }
      override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
      override fun onStopTrackingTouch(s: SeekBar) { dragging = false; seekTo((player?.length ?: 0L) * s.progress / 1000) }
    })
    line.addView(cur); line.addView(seek, LinearLayout.LayoutParams(0, dp(32), 1f)); line.addView(dur)

    val tools = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    tools.addView(button(Icon.LOCK, tr("قفل صفحه", "Lock")) {
      locked = true; top.fadeOut(); side.fadeOut(); bottom.fadeOut(); unlock.fadeIn()
    })
    tools.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
    tools.addView(button(Icon.PREV, tr("قبلی", "Previous")) { if (index > 0) open(index - 1) })
    playBtn = button(Icon.PLAY, tr("پخش و توقف", "Play/Pause"), 64) { toggle() }
    playBtn.background = pill(ACCENT, 32)
    setIcon(playBtn, Icon.PLAY, Color.BLACK)
    tools.addView(playBtn)
    tools.addView(button(Icon.NEXT, tr("بعدی", "Next")) { if (index < uris.lastIndex) open(index + 1) })
    tools.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
    tools.addView(button(Icon.FIT, tr("اندازه‌ی تصویر", "Picture size")) {
      val types = listOf(MediaPlayer.ScaleType.SURFACE_BEST_FIT, MediaPlayer.ScaleType.SURFACE_FILL, MediaPlayer.ScaleType.SURFACE_FIT_SCREEN, MediaPlayer.ScaleType.SURFACE_ORIGINAL)
      val names = listOf(tr("اندازه‌ی صفحه", "Fit to screen"), tr("کشیده", "Stretch"), tr("برش", "Crop"), "100%")
      scale = (scale + 1) % types.size
      player?.videoScale = types[scale]
      toast(names[scale])
    })
    tools.addView(button(Icon.PIP, tr("تصویر در تصویر", "Picture in picture")) { enterPictureInPictureMode(PictureInPictureParams.Builder().build()) })
    bottom.addView(line); bottom.addView(tools)

    unlock = button(Icon.UNLOCK, tr("باز کردن قفل", "Unlock"), 48) {}
    unlock.background = pill(0xAA000000.toInt(), 24); unlock.visibility = View.GONE
    unlock.setOnClickListener { locked = false; unlock.fadeOut(); side.fadeIn(); poke() }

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
    val mp = player ?: return
    val audio = getSystemService(AudioManager::class.java)
    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
    val now = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
    val boost = (mp.volume - 100).coerceAtLeast(0)
    if (up && now == max) mp.volume = (100 + boost + 10).coerceAtMost(200)
    else if (!up && boost > 0) mp.volume = 100 + (boost - 10).coerceAtLeast(0)
    else audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (up) 1 else -1, 0)
    val percent = audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max + (mp.volume - 100).coerceAtLeast(0)
    showLevel(tr("صدا", "Volume") + "\n$percent%", percent / 200f, true)
  }

  private fun brightness(up: Boolean) {
    window.attributes = window.attributes.also {
      val now = if (it.screenBrightness < 0) 0.5f else it.screenBrightness
      it.screenBrightness = (now + if (up) 0.05f else -0.05f).coerceIn(0.02f, 1f)
      showLevel(tr("نور", "Brightness") + "\n${(it.screenBrightness * 100).toInt()}%", it.screenBrightness, false)
    }
  }

  private fun gestures() {
    val d = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
      override fun onDown(e: MotionEvent): Boolean { axis = 0; acc = 0f; scrubTo = -1; return true }
      override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
        if (panel.isOpen) panel.close()
        else if (locked) { if (ui.isShowing) hideUi() else poke() }
        else if (ui.isShowing) hideUi() else poke()
        return true
      }
      override fun onDoubleTap(e: MotionEvent): Boolean {
        if (locked) return true
        val step = prefs.getInt("step", 10)
        val now = player?.time ?: return true
        if (e.x < video.width / 3) { seekTo(now - step * 1000L); toast("−${step}s") }
        else if (e.x > video.width * 2 / 3) { seekTo(now + step * 1000L); toast("+${step}s") }
        else toggle()
        return true
      }
      override fun onLongPress(e: MotionEvent) {
        val mp = player ?: return
        if (locked || !mp.isPlaying) return
        oldSpeed = mp.rate; mp.rate = 2f; toast("2×"); handler.removeCallbacks(hideOsd); hideUi()
      }
      override fun onScroll(a: MotionEvent?, b: MotionEvent, dx: Float, dy: Float): Boolean {
        val mp = player ?: return true
        if (locked || a == null) return true
        if (axis == 0) axis = if (Math.abs(dx) > Math.abs(dy)) 1 else 2
        if (axis == 1) {
          if (mp.length > 0) {
            if (scrubTo < 0) scrubTo = mp.time
            scrubTo = (scrubTo - dx * 100).toLong().coerceIn(0, mp.length)
            toast(time(scrubTo))
          }
        } else {
          acc += dy
          if (Math.abs(acc) < 24) return true
          val up = acc > 0; acc = 0f
          if (a.x > video.width / 2) volume(up) else brightness(up)
        }
        return true
      }
    })
    // the VLC video layout holds its own surfaces, so listen on a plain view above it
    val touch = View(this)
    (video.parent as FrameLayout).addView(touch, 1, FrameLayout.LayoutParams(-1, -1))
    touch.setOnTouchListener { _, e ->
      if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
        if (scrubTo >= 0) { seekTo(scrubTo); scrubTo = -1 }
        if (oldSpeed > 0) { player?.rate = oldSpeed; oldSpeed = 0f; osd.fadeOut() }
      }
      d.onTouchEvent(e)
    }
  }

  private fun openPanel(title: String) { hideUi(); panel.open(title) }

  private fun speedPanel() {
    val mp = player ?: return
    openPanel(tr("سرعت پخش", "Speed"))
    val v = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)
    panel.chips(v.map { "$it×" }, v.indexOf(mp.rate)) { mp.rate = v[it]; speedPanel() }
  }

  private fun audioPanel() {
    val mp = player ?: return
    openPanel(tr("صدا", "Audio Track"))
    mp.audioTracks?.forEach { t -> panel.radio(t.name, t.id == mp.audioTrack) { mp.setAudioTrack(t.id); audioPanel() } }
  }

  private fun subtitlePanel() {
    val mp = player ?: return
    openPanel(tr("زیرنویس", "Subtitle"))
    mp.spuTracks?.forEach { t -> panel.radio(t.name, t.id == mp.spuTrack) { mp.setSpuTrack(t.id); subtitlePanel() } }
    panel.divider()
    panel.item(tr("هماهنگی خودکار با هوش مصنوعی", "Auto sync (AI)")) { panel.close(); smartSync() }
    panel.item(tr("باز کردن فایل", "Open")) { panel.close(); startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*"), 3) }
    panel.number(tr("هماهنگی", "Synchronization"), mp.spuDelay / 1000000.0, -600.0, 600.0, 0.1, "s") { mp.setSpuDelay(Math.round(it * 1000000)) }
  }

  private fun smartSync() {
    val opened = index
    autoSync(uris[index], externalText) { cues, fit ->
      if (opened != index) return@autoSync
      val copy = File(cacheDir, "vlc_synced_${fit.offsetMs}.srt").apply { writeText(toSrt(cues, fit.scale, fit.offsetMs)) }
      player?.setSpuDelay(0)
      player?.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(copy), true)
    }
  }

  private fun engineMenu() {
    openPanel(tr("موتور پخش", "Engine"))
    val hardware = prefs.getBoolean("vlcHw", true)
    fun vlc(hw: Boolean) { panel.close(); save(); prefs.edit().putBoolean("vlcHw", hw).apply(); open(index) }
    panel.radio("Exo", false) { useExo() }
    panel.radio(tr("VLC - سخت‌افزاری", "VLC - hardware"), hardware) { vlc(true) }
    panel.radio(tr("VLC - نرم‌افزاری", "VLC - software"), !hardware) { vlc(false) }
  }

  private fun useExo() {
    save()
    prefs.edit().putInt("engine", 0).apply()
    startActivity(Intent(intent).setClass(this, PlayerActivity::class.java).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      .putParcelableArrayListExtra("uris", ArrayList(uris)).putExtra("i", index))
    finish()
  }

  override fun onActivityResult(c: Int, r: Int, data: Intent?) {
    val u = data?.data ?: return
    runCatching {
      val file = contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "sub.srt"
      val bytes = contentResolver.openInputStream(u)!!.use { it.readBytes() }
      val utf16 = bytes.size >= 2 && ((bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) || (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()))
      var text = String(bytes, if (utf16) Charsets.UTF_16 else Charsets.UTF_8)
      if (!utf16 && text.contains('\uFFFD')) text = String(bytes, Charset.forName("windows-1256"))
      val copy = File(cacheDir, "vlc_sub." + file.substringAfterLast('.', "srt")).apply { writeText(text.removePrefix("\uFEFF")) }
      externalText = text.removePrefix("\uFEFF")
      val uri = Uri.fromFile(copy)
      // picking a file stops this screen; apply now if playing, otherwise when playback starts
      if (player?.isPlaying == true) player?.addSlave(IMedia.Slave.Type.Subtitle, uri, true) else subtitle = uri
    }.onFailure { toast(tr("ناموفق", "Failed")) }
  }

  override fun onSaveInstanceState(b: Bundle) { super.onSaveInstanceState(b); b.putInt("i", index) }
  override fun onStart() {
    super.onStart()
    val mp = player ?: return
    attach()
    // the new surface has no reference picture: seek to where we are to decode from a key frame
    if (surfaceLost && mp.length > 0) mp.time = mp.time
    surfaceLost = false
  }
  override fun onStop() {
    super.onStop()
    val mp = player ?: return
    save()
    if (isFinishing || !prefs.getBoolean("bg", false)) mp.pause()
    mp.detachViews(); attached = false; surfaceLost = true
  }
  override fun onPictureInPictureModeChanged(pip: Boolean, c: Configuration) { if (pip) { ui.visibility = View.GONE; osd.visibility = View.GONE; level.visibility = View.GONE } }
  @Deprecated("back") override fun onBackPressed() { if (::panel.isInitialized && panel.isOpen) panel.close() else if (!locked) super.onBackPressed() }
  override fun onDestroy() {
    super.onDestroy()
    handler.removeCallbacksAndMessages(null)
    player?.setEventListener(null)
    player?.stop(); player?.release(); player = null
    lib?.release(); lib = null
    descriptor?.close()
  }
}
