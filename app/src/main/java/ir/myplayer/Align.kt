package ir.myplayer

// pure logic: subtitle text <-> times, and finding how far the subtitle is from the speech
class Cue(val start: Long, val end: Long, val text: String)

class Fit(val offsetMs: Long, val scale: Double, val score: Double, val margin: Double)

private val STAMP = Regex("(?:(\\d+):)?(\\d{1,2}):(\\d{2})[,.](\\d{1,3})")

private fun millis(m: MatchResult): Long {
  val (h, min, sec, ms) = m.destructured
  return (h.toLongOrNull() ?: 0L) * 3600000 + min.toLong() * 60000 + sec.toLong() * 1000 + ms.padEnd(3, '0').toLong()
}

// works for SRT and VTT
fun parseCues(text: String): List<Cue> {
  val rows = text.lines()
  val out = ArrayList<Cue>()
  var i = 0
  while (i < rows.size) {
    if (rows[i].contains("-->")) {
      val times = STAMP.findAll(rows[i]).toList()
      val body = StringBuilder()
      var j = i + 1
      while (j < rows.size && rows[j].isNotBlank()) { body.appendLine(rows[j]); j++ }
      if (times.size >= 2) out.add(Cue(millis(times[0]), millis(times[1]), body.toString().trim()))
      i = j
    } else i++
  }
  return out
}

fun stamp(ms: Long): String {
  val t = ms.coerceAtLeast(0)
  return "%02d:%02d:%02d,%03d".format(java.util.Locale.US, t / 3600000, t / 60000 % 60, t / 1000 % 60, t % 1000)
}

// every time t becomes t * scale + offset
fun toSrt(cues: List<Cue>, scale: Double = 1.0, offsetMs: Long = 0): String {
  val out = StringBuilder()
  var n = 0
  for (c in cues) {
    val end = Math.round(c.end * scale) + offsetMs
    if (end <= 0) continue
    out.append(++n).append('\n').append(stamp(Math.round(c.start * scale) + offsetMs)).append(" --> ").append(stamp(end)).append('\n').append(c.text).append("\n\n")
  }
  return out.toString()
}

const val BIN = 100L // ms

// speech heard between start and start + p.size bins, one probability per bin
class Window(val startMs: Long, val p: FloatArray)

// common frame rate mismatches between releases
private val SCALES = doubleArrayOf(1.0, 25.0 / 23.976, 23.976 / 25.0, 25.0 / 24.0, 24.0 / 25.0, 24.0 / 23.976, 23.976 / 24.0)

fun align(windows: List<Window>, cues: List<Cue>, reachMs: Long = 120000): Fit? {
  val total = windows.sumOf { it.p.size }
  if (total < 300 || cues.size < 5) return null
  val mean = windows.sumOf { w -> w.p.sumOf { it.toDouble() } } / total
  val spread = windows.sumOf { w -> w.p.sumOf { (it - mean) * (it - mean) } }
  if (spread <= 0) return null
  val last = cues.maxOf { it.end }
  val steps = (reachMs / BIN).toInt()
  var best: Fit? = null
  var plain: Fit? = null
  for (scale in SCALES) {
    // which bins of the stretched subtitle have a line on screen
    val on = ByteArray((last * scale / BIN).toInt() + 2)
    for (c in cues) {
      val a = (c.start * scale / BIN).toInt().coerceIn(0, on.size - 1)
      val b = (c.end * scale / BIN).toInt().coerceIn(0, on.size - 1)
      for (i in a until b) on[i] = 1
    }
    val scores = DoubleArray(2 * steps + 1)
    for (k in scores.indices) {
      val shift = k - steps
      var dot = 0.0
      var ones = 0
      for (w in windows) {
        var i = (w.startMs / BIN).toInt() - shift
        for (v in w.p) {
          if (i >= 0 && i < on.size && on[i].toInt() == 1) { dot += v - mean; ones++ }
          i++
        }
      }
      // Pearson correlation between "speech heard" and "line shown"
      val varOn = ones.toDouble() * (total - ones) / total
      scores[k] = if (varOn > 0) dot / Math.sqrt(spread * varOn) else 0.0
    }
    var top = 0
    for (k in scores.indices) if (scores[k] > scores[top]) top = k
    var second = 0.0
    for (k in scores.indices) if (Math.abs(k - top) > 30 && scores[k] > second) second = scores[k]
    val fit = Fit((top - steps) * BIN, scale, scores[top], scores[top] - second)
    if (scale == 1.0) plain = fit
    if (best == null || fit.score > best.score) best = fit
  }
  // only change the speed when that is clearly better
  val p = plain ?: return best
  return if (best != null && best.score > p.score * 1.12) best else p
}
