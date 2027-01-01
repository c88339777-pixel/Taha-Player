package ir.myplayer

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.*
import android.widget.FrameLayout
import dev.jdtech.mpv.MPVLib
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File

class Track(val id: Int, val name: String, val selected: Boolean)

enum class Event { PLAYING, PAUSED, ENDED, ERROR, SIZE }

// what the player screen needs from a playback engine
interface Engine {
  val label: String
  val view: View
  var listener: (Event) -> Unit
  fun open(uri: Uri, startMs: Long)
  fun play()
  fun pause()
  val playing: Boolean
  val time: Long
  val length: Long
  fun seek(ms: Long, fast: Boolean = false)
  var rate: Float
  fun tracks(audio: Boolean): List<Track>
  fun select(audio: Boolean, id: Int)
  fun addSubtitle(file: File)
  var subDelay: Long
  fun scale(mode: Int, ratio: Float)
  val videoWidth: Int
  val videoHeight: Int
  val fps: Float
  val dropped: String
  val decoderName: String
  val surface: SurfaceView?
  // the view the film is drawn on
  val picture: View?
  // raise the subtitles this many pixels above their usual place
  fun lift(px: Int)
  fun snapshot(done: (Bitmap?) -> Unit)
  fun frame(step: Int)
  fun picture(on: Boolean, bright: Float, contrast: Float, saturation: Float, sharp: Float)
  fun resume()
  fun suspend(audioOnly: Boolean)
  fun release()
}

private fun findView(v: View, match: (View) -> Boolean): View? {
  if (match(v)) return v
  if (v is ViewGroup) for (i in 0 until v.childCount) findView(v.getChildAt(i), match)?.let { return it }
  return null
}

private fun pixels(a: Activity, v: SurfaceView?, done: (Bitmap?) -> Unit) {
  if (v == null || v.width == 0 || !v.holder.surface.isValid) return done(null)
  val bitmap = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
  runCatching { PixelCopy.request(v, bitmap, { done(if (it == PixelCopy.SUCCESS) bitmap else null) }, Handler(Looper.getMainLooper())) }.onFailure { done(null) }
}

class VlcEngine(private val a: Activity, session: Int, private val textured: Boolean) : Engine {
  override val label = "VLC"
  private val prefs = a.getSharedPreferences("p", 0)
  private val layout = VLCVideoLayout(a)
  override val view: View = layout
  override var listener: (Event) -> Unit = {}
  private val lib: LibVLC
  private val mp: MediaPlayer
  private var descriptor: ParcelFileDescriptor? = null
  private var attached = false
  private var lost = false
  private var waiting: File? = null
  private var delay = 0L
  private var mode = 0
  private var ratio = 0f

  init {
    val color = intArrayOf(0xFFFFFF, 0xFFFF00, 0x00FFFF)[prefs.getInt("subColor", 0)]
    val size = Math.round(prefs.getFloat("subSize", 0.053f) / 0.053f * 100).coerceIn(10, 500)
    val margin = Math.round(prefs.getFloat("subBottom", 0.08f) * a.resources.displayMetrics.heightPixels.coerceAtMost(a.resources.displayMetrics.widthPixels))
    lib = LibVLC(a, arrayListOf("--audio-time-stretch", "--audiotrack-session-id=$session", "--sub-text-scale=$size",
      "--freetype-color=$color", "--sub-margin=$margin",
      "--freetype-background-opacity=${if (prefs.getBoolean("subBack", false)) 170 else 0}"))
    mp = MediaPlayer(lib)
    mp.setEventListener { e ->
      when (e.type) {
        MediaPlayer.Event.Playing -> {
          waiting?.let { mp.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(it), true); waiting = null }
          if (delay != 0L) mp.setSpuDelay(delay * 1000)
          listener(Event.PLAYING)
        }
        MediaPlayer.Event.Paused, MediaPlayer.Event.Stopped -> listener(Event.PAUSED)
        MediaPlayer.Event.Vout -> { listener(Event.SIZE); applyScale() }
        MediaPlayer.Event.ESSelected -> if (delay != 0L) mp.setSpuDelay(delay * 1000)
        MediaPlayer.Event.EndReached -> listener(Event.ENDED)
        MediaPlayer.Event.EncounteredError -> listener(Event.ERROR)
      }
    }
    attach()
  }

  private fun attach() {
    if (attached) return
    mp.attachViews(layout, null, true, textured)
    attached = true
  }

  override fun open(uri: Uri, startMs: Long) {
    mp.stop()
    descriptor?.close(); descriptor = null
    waiting = null; delay = 0
    val media = if (uri.scheme == "content") {
      val d = a.contentResolver.openFileDescriptor(uri, "r")!!
      descriptor = d
      Media(lib, d.fileDescriptor)
    } else Media(lib, uri)
    media.setHWDecoderEnabled(prefs.getBoolean("vlcHw", true), false)
    // open at the saved position, so decoding starts from a key frame instead of jumping mid-way
    if (startMs > 0) media.addOption(":start-time=${startMs / 1000.0}")
    mp.media = media
    media.release()
    mp.play()
  }

  override fun play() {
    mp.play()
  }
  override fun pause() { mp.pause() }
  override val playing get() = mp.isPlaying
  override val time get() = mp.time.coerceAtLeast(0)
  override val length get() = mp.length.coerceAtLeast(0)
  override fun seek(ms: Long, fast: Boolean) { if (mp.length > 0) mp.time = ms.coerceIn(0, mp.length) }
  override var rate: Float
    get() = mp.rate
    set(v) { mp.rate = v }

  override fun tracks(audio: Boolean): List<Track> {
    val list = (if (audio) mp.audioTracks else mp.spuTracks) ?: return emptyList()
    val now = if (audio) mp.audioTrack else mp.spuTrack
    return list.filter { it.id >= 0 }.map { Track(it.id, it.name, it.id == now) }
  }
  override fun select(audio: Boolean, id: Int) { if (audio) mp.setAudioTrack(id) else mp.setSpuTrack(id) }
  override fun addSubtitle(file: File) {
    if (mp.isPlaying) mp.addSlave(IMedia.Slave.Type.Subtitle, Uri.fromFile(file), true) else waiting = file
  }
  override var subDelay: Long
    get() = delay
    set(v) { delay = v; mp.setSpuDelay(v * 1000) }

  private fun applyScale() {
    mp.videoScale = when (mode) {
      1 -> MediaPlayer.ScaleType.SURFACE_FILL
      2 -> MediaPlayer.ScaleType.SURFACE_FIT_SCREEN
      3 -> MediaPlayer.ScaleType.SURFACE_ORIGINAL
      else -> MediaPlayer.ScaleType.SURFACE_BEST_FIT
    }
    if (ratio > 0) mp.aspectRatio = "${Math.round(ratio * 1000)}:1000"
  }
  override fun scale(mode: Int, ratio: Float) {
    this.mode = mode
    if (ratio <= 0 && this.ratio > 0) mp.aspectRatio = null
    this.ratio = ratio
    applyScale()
  }

  override val videoWidth get() = mp.currentVideoTrack?.width ?: 0
  override val videoHeight get() = mp.currentVideoTrack?.height ?: 0
  override val fps: Float get() {
    val t = mp.currentVideoTrack ?: return 0f
    return if (t.frameRateDen > 0) t.frameRateNum.toFloat() / t.frameRateDen else 0f
  }
  override val dropped = ""
  override val decoderName get() = if (prefs.getBoolean("vlcHw", true)) "VLC hardware" else "VLC software"
  private fun video(): View? {
    val id = a.resources.getIdentifier("surface_video", "id", a.packageName)
    return (if (id != 0) layout.findViewById<View>(id) else null) ?: findView(layout) { it is SurfaceView || it is TextureView }
  }
  override val surface get() = video() as? SurfaceView
  override val picture get() = video()
  override fun lift(px: Int) {
    val id = a.resources.getIdentifier("surface_subtitles", "id", a.packageName)
    val v = (if (id != 0) layout.findViewById<View>(id) else null) ?: return
    val free = v.height * prefs.getFloat("subBottom", 0.08f)
    v.translationY = -Math.max(0f, px - free)
  }

  override fun snapshot(done: (Bitmap?) -> Unit) {
    val v = video()
    if (v is TextureView) done(v.bitmap) else pixels(a, v as? SurfaceView, done)
  }

  // libVLC has no single-frame command here, so move by the length of one frame
  override fun frame(step: Int) {
    val length = 1000f / (if (fps > 0) fps else 30f)
    seek(time + step * Math.ceil(length.toDouble()).toLong())
  }

  override fun picture(on: Boolean, bright: Float, contrast: Float, saturation: Float, sharp: Float) {
    val v = video() as? TextureView ?: return
    if (!on) { v.setLayerPaint(null); return }
    val m = ColorMatrix().apply { setSaturation(saturation) }
    val s = contrast * bright
    val t = 127.5f * (1 - contrast)
    m.postConcat(ColorMatrix(floatArrayOf(s, 0f, 0f, 0f, t, 0f, s, 0f, 0f, t, 0f, 0f, s, 0f, t, 0f, 0f, 0f, 1f, 0f)))
    v.setLayerPaint(Paint().apply { colorFilter = ColorMatrixColorFilter(m) })
  }

  private var muted = false
  override fun resume() {
    attach()
    if (muted) { mp.setVideoTrackEnabled(true); muted = false }
    // the new surface has no reference picture: seek to where we are to decode from a key frame
    if (lost && mp.length > 0) mp.time = mp.time
    lost = false
  }
  override fun suspend(audioOnly: Boolean) {
    if (audioOnly) { mp.setVideoTrackEnabled(false); muted = true }
    if (attached) { mp.detachViews(); attached = false; lost = true }
  }

  override fun release() {
    mp.setEventListener(null)
    mp.stop()
    if (attached) mp.detachViews()
    attached = false
    mp.release(); lib.release()
    descriptor?.close(); descriptor = null
  }
}

class MpvEngine(private val a: Activity, session: Int) : Engine, SurfaceHolder.Callback, MPVLib.EventObserver {
  companion object {
    // the library holds a single player per process
    private var current: MpvEngine? = null
  }

  override val label = "MPV"
  private val prefs = a.getSharedPreferences("p", 0)
  private val handler = Handler(Looper.getMainLooper())
  private val screen = SurfaceView(a)
  override val view: View = screen
  override val surface: SurfaceView get() = screen
  override val picture: View get() = screen
  override fun lift(px: Int) {
    if (!alive || screen.height <= 0) return
    val usual = 100 - prefs.getFloat("subBottom", 0.08f) * 100
    val raised = Math.min(usual, 100 - px * 100f / screen.height)
    MPVLib.setPropertyString("sub-pos", "${Math.round(raised).coerceIn(0, 100)}")
  }
  override var listener: (Event) -> Unit = {}
  private var alive = false
  private var ready = false
  private var pending: Pair<Uri, Long>? = null
  private var subtitle: File? = null
  private var loaded = false
  private var starting = false
  @Volatile private var position = 0.0
  @Volatile private var duration = 0.0
  @Volatile private var paused = false

  init {
    current?.release()
    MPVLib.create(a.applicationContext)
    alive = true
    current = this
    // libass on Android needs font files of its own
    val fonts = File(a.filesDir, "fonts").apply { mkdirs() }
    for (name in listOf("NotoNaskhArabic-Regular.ttf", "NotoNaskhArabicUI-Regular.ttf", "Roboto-Regular.ttf")) {
      val source = File("/system/fonts/$name")
      val copy = File(fonts, name)
      if (source.exists() && !copy.exists()) runCatching { source.copyTo(copy) }
    }
    val fallback = File(a.filesDir, "subfont.ttf")
    val arabic = fonts.listFiles()?.firstOrNull { it.name.startsWith("NotoNaskh") } ?: fonts.listFiles()?.firstOrNull()
    if (!fallback.exists() && arabic != null) runCatching { arabic.copyTo(fallback) }

    fun option(n: String, v: String) { MPVLib.setOptionString(n, v) }
    option("config", "yes")
    option("config-dir", a.filesDir.absolutePath)
    option("profile", "fast")
    option("vo", "gpu")
    option("gpu-context", "android")
    option("opengl-es", "yes")
    option("hwdec", hwdec())
    option("ao", "audiotrack,opensles")
    option("audiotrack-session-id", session.toString())
    option("volume-max", "200")
    option("keep-open", "yes")
    option("sub-fonts-dir", fonts.absolutePath)
    option("sub-font", "Noto Naskh Arabic")
    option("sub-ass-override", "force")
    option("demuxer-max-bytes", "64MiB")
    option("demuxer-max-back-bytes", "32MiB")
    MPVLib.init()
    MPVLib.addObserver(this)
    MPVLib.observeProperty("time-pos", MPVLib.MPV_FORMAT_DOUBLE)
    MPVLib.observeProperty("duration", MPVLib.MPV_FORMAT_DOUBLE)
    MPVLib.observeProperty("pause", MPVLib.MPV_FORMAT_FLAG)
    MPVLib.observeProperty("eof-reached", MPVLib.MPV_FORMAT_FLAG)
    style()
    screen.holder.addCallback(this)
  }

  private fun hwdec() = when (prefs.getInt("mpvDecoder", 0)) { 1 -> "mediacodec-copy"; 2 -> "no"; else -> "mediacodec,mediacodec-copy" }
  fun applyDecoder() { if (alive) MPVLib.setPropertyString("hwdec", hwdec()) }

  fun style() {
    if (!alive) return
    val color = arrayOf("#FFFFFFFF", "#FFFFFF00", "#FF00FFFF")[prefs.getInt("subColor", 0)]
    MPVLib.setPropertyString("sub-scale", "${prefs.getFloat("subSize", 0.053f) / 0.053f}")
    MPVLib.setPropertyString("sub-pos", "${Math.round(100 - prefs.getFloat("subBottom", 0.08f) * 100).coerceIn(0, 100)}")
    MPVLib.setPropertyString("sub-color", color)
    val back = prefs.getBoolean("subBack", false)
    MPVLib.setPropertyString("sub-border-style", if (back) "opaque-box" else "outline-and-shadow")
    MPVLib.setPropertyString("sub-back-color", if (back) "#AA000000" else "#00000000")
  }

  private fun string(name: String): String? = if (alive) MPVLib.getPropertyString(name) else null
  private fun number(name: String): Double = string(name)?.toDoubleOrNull() ?: 0.0

  override fun open(uri: Uri, startMs: Long) {
    if (!alive) return
    subtitle = null; position = startMs / 1000.0; duration = 0.0; loaded = false
    MPVLib.setPropertyString("sub-delay", "0")
    if (!ready) { pending = uri to startMs; return }
    load(uri, startMs)
  }

  private fun load(uri: Uri, startMs: Long) {
    val path = runCatching {
      if (uri.scheme == "content") "fdclose://" + a.contentResolver.openFileDescriptor(uri, "r")!!.detachFd()
      else if (uri.scheme == "file") uri.path!!
      else uri.toString()
    }.getOrElse { listener(Event.ERROR); return }
    loaded = false; starting = false
    MPVLib.setPropertyString("start", if (startMs > 0) "${startMs / 1000.0}" else "none")
    MPVLib.command(arrayOf("loadfile", path))
    MPVLib.setPropertyBoolean("pause", false)
  }

  override fun surfaceCreated(holder: SurfaceHolder) {
    if (!alive) return
    MPVLib.attachSurface(holder.surface)
    MPVLib.setOptionString("force-window", "yes")
    ready = true
    val next = pending
    if (next != null) { pending = null; load(next.first, next.second) }
    else MPVLib.setPropertyString("vo", "gpu")
  }
  override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
    if (alive) MPVLib.setPropertyString("android-surface-size", "${width}x$height")
  }
  override fun surfaceDestroyed(holder: SurfaceHolder) {
    if (!alive) return
    ready = false
    MPVLib.setPropertyString("vo", "null")
    MPVLib.setOptionString("force-window", "no")
    MPVLib.detachSurface()
  }

  // these arrive on mpv's own thread
  override fun eventProperty(property: String) {}
  override fun eventProperty(property: String, value: Long) {}
  override fun eventProperty(property: String, value: String) {}
  override fun eventProperty(property: String, value: Double) {
    if (property == "time-pos") position = value
    if (property == "duration") duration = value
  }
  override fun eventProperty(property: String, value: Boolean) {
    if (property == "pause") { paused = value; handler.post { if (alive) listener(if (value) Event.PAUSED else Event.PLAYING) } }
    if (property == "eof-reached" && value) handler.post { if (alive && loaded) listener(Event.ENDED) }
  }
  override fun event(eventId: Int) {
    handler.post {
      if (!alive) return@post
      when (eventId) {
        MPVLib.MPV_EVENT_START_FILE -> starting = true
        MPVLib.MPV_EVENT_FILE_LOADED -> {
          loaded = true
          subtitle?.let { MPVLib.command(arrayOf("sub-add", it.absolutePath, "select")) }
          subtitle = null
          listener(Event.PLAYING)
        }
        MPVLib.MPV_EVENT_VIDEO_RECONFIG -> listener(Event.SIZE)
        MPVLib.MPV_EVENT_END_FILE -> if (starting && !loaded) listener(Event.ERROR)
      }
    }
  }

  override fun play() {
    if (!alive) return
    if (string("eof-reached") == "yes") seek(0)
    MPVLib.setPropertyBoolean("pause", false)
  }
  override fun pause() { if (alive) MPVLib.setPropertyBoolean("pause", true) }
  override val playing get() = alive && loaded && !paused
  override val time get() = (position * 1000).toLong().coerceAtLeast(0)
  override val length get() = (duration * 1000).toLong().coerceAtLeast(0)
  override fun seek(ms: Long, fast: Boolean) {
    if (!alive || !loaded) return
    position = ms / 1000.0
    MPVLib.command(arrayOf("seek", "${ms / 1000.0}", if (fast) "absolute+keyframes" else "absolute+exact"))
  }
  override var rate: Float
    get() = number("speed").toFloat().let { if (it > 0) it else 1f }
    set(v) { if (alive) MPVLib.setPropertyString("speed", "$v") }

  override fun tracks(audio: Boolean): List<Track> {
    val count = string("track-list/count")?.toIntOrNull() ?: return emptyList()
    return (0 until count).mapNotNull { i ->
      if (string("track-list/$i/type") != if (audio) "audio" else "sub") return@mapNotNull null
      val id = string("track-list/$i/id")?.toIntOrNull() ?: return@mapNotNull null
      val title = listOfNotNull(string("track-list/$i/title"), string("track-list/$i/lang")).joinToString(" - ").substringAfterLast('/')
      Track(id, title.ifEmpty { "$id" }, string("track-list/$i/selected") == "yes")
    }
  }
  override fun select(audio: Boolean, id: Int) { if (alive) MPVLib.setPropertyString(if (audio) "aid" else "sid", if (id < 0) "no" else "$id") }
  override fun addSubtitle(file: File) {
    if (!alive) return
    if (loaded) MPVLib.command(arrayOf("sub-add", file.absolutePath, "select")) else subtitle = file
  }
  override var subDelay: Long
    get() = Math.round(number("sub-delay") * 1000)
    set(v) { if (alive) MPVLib.setPropertyString("sub-delay", "${v / 1000.0}") }

  override fun scale(mode: Int, ratio: Float) {
    if (!alive) return
    MPVLib.setPropertyString("keepaspect", if (mode == 1) "no" else "yes")
    MPVLib.setPropertyString("panscan", if (mode == 2) "1.0" else "0.0")
    MPVLib.setPropertyString("video-unscaled", if (mode == 3) "yes" else "no")
    MPVLib.setPropertyString("video-aspect-override", if (ratio > 0) "$ratio" else "no")
  }

  override val videoWidth get() = string("video-params/dw")?.toIntOrNull() ?: 0
  override val videoHeight get() = string("video-params/dh")?.toIntOrNull() ?: 0
  override val fps get() = number("container-fps").toFloat()
  override val dropped get() = "${number("frame-drop-count").toInt() + number("decoder-frame-drop-count").toInt()}"
  override val decoderName get() = "MPV ${string("video-codec") ?: ""}\n" + (string("hwdec-current") ?: "")
  override fun snapshot(done: (Bitmap?) -> Unit) = pixels(a, screen, done)
  override fun frame(step: Int) { if (alive) MPVLib.command(arrayOf(if (step > 0) "frame-step" else "frame-back-step")) }

  override fun picture(on: Boolean, bright: Float, contrast: Float, saturation: Float, sharp: Float) {
    if (!alive) return
    fun set(name: String, v: Float) = MPVLib.setPropertyString(name, "${Math.round(if (on) v else 0f).coerceIn(-100, 100)}")
    set("brightness", (bright - 1) * 50)
    set("contrast", (contrast - 1) * 100)
    set("saturation", (saturation - 1) * 100)
    MPVLib.setPropertyString("sharpen", "${if (on) sharp * 2 else 0f}")
  }

  private var picked: String? = null
  override fun resume() {
    val id = picked ?: return
    picked = null
    if (alive) MPVLib.setPropertyString("vid", id)
  }
  // listening with the screen off: stop decoding the picture
  override fun suspend(audioOnly: Boolean) {
    if (!audioOnly || !alive || picked != null) return
    picked = MPVLib.getPropertyString("vid") ?: "auto"
    MPVLib.setPropertyString("vid", "no")
  }

  override fun release() {
    if (!alive) return
    screen.holder.removeCallback(this)
    MPVLib.removeObserver(this)
    if (ready) { MPVLib.setPropertyString("vo", "null"); MPVLib.detachSurface(); ready = false }
    alive = false
    MPVLib.destroy()
    if (current === this) current = null
  }
}
