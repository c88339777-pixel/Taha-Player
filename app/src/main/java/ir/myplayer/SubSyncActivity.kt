package ir.myplayer

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.media3.common.MimeTypes
import java.nio.ByteOrder
import kotlin.math.ln

// subtitle timing is fixed on the phone itself, from the player's subtitle menu
private const val BIN_US = 100_000L
private const val MAX_BINS = 24000 // the first 40 minutes are enough
private val TIME = Regex("(\\d+):(\\d\\d):(\\d\\d)[,.](\\d{1,3})")

private fun millis(m: MatchResult): Long {
  val (h, min, s, f) = m.destructured
  return h.toLong() * 3600000 + min.toLong() * 60000 + s.toLong() * 1000 + f.padEnd(3, '0').toLong()
}

private fun stamp(ms: Long, sep: Char): String {
  val t = ms.coerceAtLeast(0)
  return String.format(java.util.Locale.US, "%02d:%02d:%02d%c%03d", t / 3600000, t / 60000 % 60, t / 1000 % 60, sep, t % 1000)
}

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

// the player keeps these private; the release build is not minified, so the names stay
private fun Activity.member(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }

private fun findText(v: View, text: String): TextView? {
  if (v is TextView && v.text?.toString() == text) return v
  if (v is ViewGroup) for (i in 0 until v.childCount) findText(v.getChildAt(i), text)?.let { return it }
  return null
}

// adds "automatic sync" under "open file" whenever the subtitle menu is shown
fun attachSubSync(a: Activity) {
  val root = a.window.decorView
  if (root.getTag(android.R.id.content) != null) return
  root.setTag(android.R.id.content, true)
  root.viewTreeObserver.addOnGlobalLayoutListener {
    var row: View = findText(root, a.tr("باز کردن فایل", "Open")) ?: return@addOnGlobalLayoutListener
    while (true) {
      val p = row.parent as? ViewGroup ?: return@addOnGlobalLayoutListener
      if (p is LinearLayout && p.orientation == LinearLayout.VERTICAL) {
        if (p.findViewWithTag<View>("subsync") == null) {
          val item = a.label(a.tr("✨ هماهنگ‌سازی خودکار با فیلم", "✨ Sync with the film"), 16f).apply {
            tag = "subsync"; setTextColor(Color.WHITE); isFocusable = true
            setPadding(a.dp(16), a.dp(14), a.dp(16), a.dp(14))
            setOnClickListener { sync(a) }
          }
          p.addView(item, p.indexOfChild(row) + 1)
        }
        return@addOnGlobalLayoutListener
      }
      row = p
    }
  }
}

private fun sync(a: Activity) {
  fun say(s: String) = Toast.makeText(a, s, Toast.LENGTH_LONG).show()
  runCatching {
    val text = a.member("extText").get(a) as String?
    if (text == null || a.member("extMime").get(a) == MimeTypes.TEXT_SSA) {
      say(a.tr("اول یک فایل زیرنویس srt یا vtt باز کنید", "Open an .srt or .vtt subtitle file first"))
      return
    }
    val key = a.member("currentKey").get(a) as String
    val lines = text.lines()
    val cues = lines.filter { it.contains("-->") }.mapNotNull { line ->
      val t = TIME.findAll(line).toList()
      if (t.size < 2) null else millis(t[0]) to millis(t[1])
    }
    require(cues.size >= 10) { a.tr("زیرنویس خیلی کوتاه است", "The subtitle is too short") }
    var worker: Thread? = null
    val title = a.tr("در حال گوش دادن به فیلم", "Listening to the film")
    val dialog = AlertDialog.Builder(a).setMessage(title).setCancelable(false)
      .setNegativeButton(android.R.string.cancel) { _, _ -> worker?.interrupt() }.show()
    worker = Thread {
      val result = runCatching { match(loudness(a, Uri.parse(key)) { p -> a.runOnUiThread { dialog.setMessage("$title: $p%") } }, cues) }
      a.runOnUiThread {
        if (a.isDestroyed) return@runOnUiThread
        dialog.dismiss()
        result.onSuccess { found ->
          // another video may have started meanwhile
          if (a.member("currentKey").get(a) != key) return@onSuccess
          val fixed = lines.joinToString("\n") { line ->
            if (!line.contains("-->")) line else TIME.replace(line) { stamp((millis(it) * found.scale).toLong() + found.shiftMs, if (line.contains(',')) ',' else '.') }
          }
          a.member("extText").set(a, fixed)
          a.member("delayMs").setLong(a, 0L)
          a.javaClass.getDeclaredMethod("loadSubtitle", Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(a, false)
          val note = if (found.sure) "" else a.tr(" (اطمینان پایین)", " (low confidence)")
          say(a.tr("هماهنگ شد: ", "Synced: ") + "${found.shiftMs / 1000.0} s" + note)
        }.onFailure { if (it !is InterruptedException) say(it.message ?: it.javaClass.simpleName) }
      }
    }.also { it.start() }
  }.onFailure { say(it.message ?: it.javaClass.simpleName) }
}
