package ir.myplayer

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.widget.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import kotlin.math.ln

private const val BIN_US = 100_000L
private const val MAX_BINS = 24000 // the first 40 minutes are enough
private val TIME = Regex("(\\d+):(\\d\\d):(\\d\\d)[,.](\\d{1,3})")

private fun millis(m: MatchResult): Long {
  val (h, min, s, f) = m.destructured
  return h.toLong() * 3600000 + min.toLong() * 60000 + s.toLong() * 1000 + f.padEnd(3, '0').toLong()
}

private fun stamp(ms: Long): String {
  val t = ms.coerceAtLeast(0)
  return String.format(java.util.Locale.US, "%02d:%02d:%02d,%03d", t / 3600000, t / 60000 % 60, t / 1000 % 60, t % 1000)
}

// Persian subtitle files are often windows-1256
private fun decodeText(b: ByteArray): String = runCatching {
  Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString()
}.getOrElse { String(b, Charset.forName("windows-1256")) }.removePrefix("\uFEFF")

// loudness of the voice band for every 100 ms of the first audio track
private fun loudness(a: Activity, video: Uri, progress: (Int) -> Unit): FloatArray {
  val ex = MediaExtractor()
  var codec: MediaCodec? = null
  try {
    ex.setDataSource(a, video, null)
    val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") } ?: error("No audio track")
    val format = ex.getTrackFormat(track)
    ex.selectTrack(track)
    val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
    val end = if (duration > 0) minOf(duration, MAX_BINS * BIN_US) else MAX_BINS * BIN_US
    val c = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
    codec = c
    c.configure(format, null, null, 0)
    c.start()
    val sum = DoubleArray(MAX_BINS)
    val count = IntArray(MAX_BINS)
    var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
    var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
    var float = false
    var low = 0f; var lowPrev = 0f; var high = 0f
    val info = MediaCodec.BufferInfo()
    var inputDone = false
    var last = -1
    var shown = -1
    var idle = 0
    while (true) {
      if (Thread.currentThread().isInterrupted) throw InterruptedException()
      if (!inputDone) {
        val i = c.dequeueInputBuffer(5000)
        if (i >= 0) {
          val n = ex.readSampleData(c.getInputBuffer(i)!!, 0)
          if (n < 0 || ex.sampleTime > end) {
            c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
          } else { c.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
        }
      }
      val o = c.dequeueOutputBuffer(info, 5000)
      if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
        val f = c.outputFormat
        rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        float = f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
      }
      if (o < 0) { if (inputDone && ++idle > 400) break; continue }
      idle = 0
      val data = c.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
      data.position(info.offset); data.limit(info.offset + info.size)
      val width = if (float) 4 else 2
      val frames = info.size / (width * channels)
      val hp = 1f - (1256f / rate) // about 200 Hz
      val lp = minOf(1f, 21000f / rate) // about 3400 Hz
      for (n in 0 until frames) {
        var v = 0f
        for (ch in 0 until channels) {
          val s = if (float) data.float else data.short / 32768f
          // in surround sound the dialogue is in the centre channel
          if (channels < 6) v += s / channels else if (ch == 2) v = s
        }
        high = hp * (high + v - lowPrev); lowPrev = v
        low += lp * (high - low)
        val bin = ((info.presentationTimeUs + n * 1_000_000L / rate) / BIN_US).toInt()
        if (bin in 0 until MAX_BINS) { sum[bin] += (low * low).toDouble(); count[bin]++; if (bin > last) last = bin }
      }
      c.releaseOutputBuffer(o, false)
      val percent = (info.presentationTimeUs * 100 / end).toInt().coerceIn(0, 100)
      if (percent != shown) { shown = percent; progress(percent) }
      if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
    }
    return FloatArray(last + 1) { if (count[it] > 0) (10 * ln(sum[it] / count[it] + 1e-10) / ln(10.0)).toFloat() else -100f }
  } finally {
    runCatching { codec?.stop() }
    runCatching { codec?.release() }
    ex.release()
  }
}

private class Match(val scale: Double, val shiftMs: Long, val sure: Boolean)

// tries every delay up to two minutes and the usual frame rate differences
private fun match(db: FloatArray, cues: List<Pair<Long, Long>>): Match {
  require(db.size > 600) { "Audio is too short" }
  val sorted = db.copyOf().also { it.sort() }
  val floor = sorted[sorted.size / 5]
  val range = (sorted[sorted.size * 9 / 10] - floor).coerceAtLeast(1f)
  val speech = FloatArray(db.size) { ((db[it] - floor) / range).coerceIn(0f, 1f) }
  val mean = speech.average()
  val prefix = DoubleArray(db.size + 1)
  for (i in speech.indices) prefix[i + 1] = prefix[i] + speech[i] - mean
  val rates = doubleArrayOf(1.0, 25 / 23.976, 23.976 / 25, 24 / 23.976, 23.976 / 24, 25 / 24.0, 24 / 25.0)
  val best = DoubleArray(2401) { -1e18 } // best score for each delay
  var top = -1e18; var topScale = 1.0; var topShift = 0
  for (r in rates) {
    val from = IntArray(cues.size) { (cues[it].first * r / 100).toInt() }
    val to = IntArray(cues.size) { (cues[it].second * r / 100).toInt() }
    for (shift in -1200..1200) {
      var score = 0.0
      for (i in from.indices) score += prefix[(to[i] + shift).coerceIn(0, db.size)] - prefix[(from[i] + shift).coerceIn(0, db.size)]
      if (score > best[shift + 1200]) best[shift + 1200] = score
      if (score > top) { top = score; topScale = r; topShift = shift }
    }
  }
  var second = 0.0
  for (i in best.indices) if (kotlin.math.abs(i - 1200 - topShift) > 30) second = maxOf(second, best[i])
  return Match(topScale, topShift * 100L, top > 0 && top > second * 1.15)
}

// fixes the timing of an .srt file by listening to the film, on the phone itself
class SubSyncActivity : Activity() {
  private var video: Uri? = null
  private var subtitle: Uri? = null
  private var result: String? = null
  private var worker: Thread? = null
  private lateinit var status: TextView

  override fun onCreate(b: Bundle?) {
    applyLook()
    super.onCreate(b)
    val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(32)) }
    page.addView(label(tr("هماهنگ‌سازی زیرنویس", "Subtitle sync"), 24f).apply { setTypeface(null, Typeface.BOLD) })
    page.addView(label(tr("رایگان، آفلاین و بدون مصرف توکن", "Free, offline, no tokens"), 14f).apply { alpha = .6f })
    fun row(text: String, f: () -> Unit) = Button(this).apply { this.text = text; isAllCaps = false; setOnClickListener { f() }; page.addView(this, -1, dp(56)) }
    row(tr("۱. انتخاب فیلم", "1. Choose the video")) { pick(1) }
    row(tr("۲. انتخاب زیرنویس srt", "2. Choose the .srt file")) { pick(2) }
    row(tr("۳. هماهنگ کن", "3. Synchronize")) { start() }
    status = label("", 15f).apply { setPadding(0, dp(16), 0, 0) }
    page.addView(status)
    setContentView(ScrollView(this).apply { addView(page) })
  }

  private fun pick(code: Int) {
    if (worker?.isAlive == true) return
    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(if (code == 1) "video/*" else "*/*"), code)
  }

  override fun onActivityResult(code: Int, res: Int, data: Intent?) {
    val uri = data?.data
    if (res != RESULT_OK || uri == null) return
    when (code) {
      1 -> { video = uri; status.text = tr("فیلم انتخاب شد", "Video chosen") }
      2 -> { subtitle = uri; status.text = tr("زیرنویس انتخاب شد", "Subtitle chosen") }
      3 -> runCatching { contentResolver.openOutputStream(uri, "wt")!!.use { it.write(("\uFEFF" + result).toByteArray()) } }
        .onSuccess { status.text = tr("ذخیره شد. این فایل را در پلیر به‌عنوان زیرنویس انتخاب کنید.", "Saved. Load this file as the subtitle in the player.") }
        .onFailure { status.text = it.message }
    }
  }

  private fun start() {
    val v = video
    val s = subtitle
    if (v == null || s == null || worker?.isAlive == true) return
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    worker = Thread {
      runCatching {
        val text = decodeText(contentResolver.openInputStream(s)!!.use { it.readBytes() })
        val lines = text.lines()
        val cues = lines.filter { it.contains("-->") }.mapNotNull { line ->
          val t = TIME.findAll(line).toList()
          if (t.size < 2) null else millis(t[0]) to millis(t[1])
        }
        require(cues.size >= 10) { tr("فایل زیرنویس srt معتبر نیست", "Not a valid .srt file") }
        val found = match(loudness(this, v) { p -> runOnUiThread { status.text = tr("در حال گوش دادن به فیلم: ", "Listening to the film: ") + "$p%" } }, cues)
        val fixed = lines.joinToString("\r\n") { line ->
          if (!line.contains("-->")) line else TIME.replace(line) { stamp((millis(it) * found.scale).toLong() + found.shiftMs) }
        }
        fixed to found
      }.onSuccess { (fixed, found) ->
        runOnUiThread {
          if (isFinishing) return@runOnUiThread
          result = fixed
          val note = if (found.sure) "" else tr("\nاطمینان پایین است؛ نتیجه را بررسی کنید.", "\nLow confidence, please check the result.")
          status.text = tr("جابه‌جایی: ", "Shift: ") + "${found.shiftMs / 1000.0} s, x${String.format(java.util.Locale.US, "%.4f", found.scale)}" + note
          startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/x-subrip").putExtra(Intent.EXTRA_TITLE, "synced.srt"), 3)
        }
      }.onFailure { e -> runOnUiThread { status.text = e.message ?: e.javaClass.simpleName } }
    }.also { it.start() }
  }

  override fun onDestroy() { worker?.interrupt(); super.onDestroy() }
}
