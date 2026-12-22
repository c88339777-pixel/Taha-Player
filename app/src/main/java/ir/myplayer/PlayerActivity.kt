package ir.myplayer

import android.app.*
import android.content.*
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.net.Uri
import android.os.*
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.provider.OpenableColumns
import android.view.*
import android.widget.*
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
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
    applyZoom(1f)
    val size = player.videoSize
    if (size.height == 0) return
    val width = size.width * size.pixelWidthHeightRatio
    val ratio = floatArrayOf(width / size.height, 1f, 4f / 3, 16f / 9, 1.6f, 2.21f, 2.35f, 2.39f, 1.25f)[aspect]
    view.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame).setAspectRatio(ratio)
    if (mode == 3) view.post { view.videoSurfaceView?.let { if (it.width > 0) applyZoom(width / (it.parent as View).width) } }
  }

  override fun onConfigurationChanged(c: Configuration) {
    super.onConfigurationChanged(c)
    view.postDelayed({ applyMode() }, 300)
  }
  private var multi = false

  private fun applyZoom(z: Float) {
    val v = view.videoSurfaceView ?: return
    val frame = v.parent as View
    zoom = z.coerceIn(0.25f, 4f)
    val normal = zoom == 1f
    v.layoutParams = FrameLayout.LayoutParams(
      if (normal) -1 else (frame.width * zoom).toInt(),
      if (normal) -1 else (frame.height * zoom).toInt(),
      Gravity.CENTER)
  }

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    @Suppress("DEPRECATION")
    uris = intent.getParcelableArrayListExtra<Uri>("uris")!!
    player = ExoPlayer.Builder(this).setSeekBackIncrementMs(10000).setSeekForwardIncrementMs(10000).build()
    player.setAudioAttributes(AudioAttributes.DEFAULT, true)
    view = PlayerView(this); view.player = player; view.useController = false
    val root = FrameLayout(this).apply { layoutDirection = View.LAYOUT_DIRECTION_LTR; setBackgroundColor(Color.BLACK) }
    root.addView(view)
    buildUi(root)
    setContentView(root)
    window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    gestures()
    tick.run()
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
        if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) applyZoom(1f)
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
      override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { if (user && player.duration > 0) { player.seekTo(player.duration * p / 1000); poke() } }
      override fun onStartTrackingTouch(s: SeekBar) {}
      override fun onStopTrackingTouch(s: SeekBar) {}
    })
    refresh = { if (player.duration > 0) { cur.text = time(player.currentPosition); dur.text = time(player.duration); seek.progress = (player.currentPosition * 1000 / player.duration).toInt() } }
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
    val fit = key(Icon.FIT, 48) { mode = (mode + 1) % 4; applyMode(); toast(modes()[mode]) }
    fit.setOnLongClickListener {
      val ratios = arrayOf(tr("پیش‌فرض", "Default"), "1:1", "4:3", "16:9", "16:10", "2.21:1", "2.35:1", "2.39:1", "5:4")
      val items = modes() + ratios.map { tr("نسبت", "Ratio") + ": " + it }
      AlertDialog.Builder(this).setItems(items) { _, w ->
        if (w < 4) mode = w else aspect = w - 4
        applyMode(); toast(items[w])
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
        if (!locked) { if (e.x < view.width / 2) { player.seekBack(); toast("−10s") } else { player.seekForward(); toast("+10s") } }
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
    val file = File(cacheDir, "sub").apply { writeText(text) }
    val mime = if (name.endsWith(".vtt", true)) MimeTypes.TEXT_VTT else if (name.endsWith(".ass", true)) MimeTypes.TEXT_SSA else MimeTypes.APPLICATION_SUBRIP
    val sub = MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(file)).setId("ext").setMimeType(mime).setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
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

  private fun save() {
    val key = player.currentMediaItem?.mediaId ?: return
    val pos = player.currentPosition
    prefs.edit().putLong(key, if (pos < player.duration - 5000) pos else 0).apply()
  }
  override fun onPictureInPictureModeChanged(pip: Boolean, c: Configuration) { if (pip) { applyZoom(1f); ui.visibility = View.GONE; osd.visibility = View.GONE } }
  override fun onStop() { super.onStop(); save(); player.pause() }
  override fun onDestroy() { super.onDestroy(); handler.removeCallbacksAndMessages(null); player.release() }
}
