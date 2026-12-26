package ir.myplayer

// pure logic: subtitle text <-> times, and finding how far the subtitle is from the speech
class Cue(val start: Long, val end: Long, val text: String)

// rewritten: the lines themselves were moved piece by piece, so nothing is left to shift
class Fit(val offsetMs: Long, val scale: Double, val score: Double, val margin: Double, val rewritten: Boolean = false, val pieces: Int = 1)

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

class Pieces(val cues: List<Cue>, val offsets: List<Long>, val scale: Double, val trust: Double)

// For a subtitle made for a different cut: the shift may change at a few places in the film.
// `windows` cover the whole film in equal parts. A shift changes only where the sound clearly asks for it.
fun alignPieces(windows: List<Window>, cues: List<Cue>, reachMs: Long = 600000): Pieces? {
  if (windows.size < 2 || cues.size < 20) return null
  val total = windows.sumOf { it.p.size }
  val mean = windows.sumOf { w -> w.p.sumOf { it.toDouble() } } / total
  val steps = (reachMs / BIN).toInt()
  val shifts = 2 * steps + 1
  // running sum of "more speech than usual", so that one line costs two lookups per shift
  val sums = windows.map { w ->
    val s = DoubleArray(w.p.size + 1)
    for (i in w.p.indices) s[i + 1] = s[i] + (w.p[i] - mean)
    s
  }
  var best: Pieces? = null
  var bestTotal = 0.0
  var plainTotal = 0.0
  var plain: Pieces? = null
  for (scale in SCALES) {
    val from = IntArray(cues.size) { (cues[it].start * scale / BIN).toInt() }
    val to = IntArray(cues.size) { (cues[it].end * scale / BIN).toInt() }
    val gain = Array(windows.size) { n ->
      val first = (windows[n].startMs / BIN).toInt()
      val size = windows[n].p.size
      val g = DoubleArray(shifts)
      for (c in cues.indices) {
        if (to[c] + steps <= first || from[c] - steps >= first + size) continue
        for (k in 0 until shifts) {
          val a = (from[c] + k - steps - first).coerceIn(0, size)
          val b = (to[c] + k - steps - first).coerceIn(0, size)
          if (b > a) g[k] += sums[n][b] - sums[n][a]
        }
      }
      g
    }
    var noise = 0.0
    for (g in gain) { val m = g.average(); noise += Math.sqrt(g.sumOf { (it - m) * (it - m) } / shifts) }
    val cost = 4.0 * noise / windows.size
    // best path of shifts through the film (Viterbi)
    var score = gain[0].copyOf()
    val back = Array(windows.size) { IntArray(shifts) }
    for (n in 1 until windows.size) {
      var top = 0
      for (k in 1 until shifts) if (score[k] > score[top]) top = k
      val next = DoubleArray(shifts)
      for (k in 0 until shifts) {
        var at = k
        if (k > 0 && score[k - 1] > score[at]) at = k - 1
        if (k < shifts - 1 && score[k + 1] > score[at]) at = k + 1
        if (score[top] - cost > score[at]) at = top
        next[k] = gain[n][k] + if (at == top && Math.abs(at - k) > 1) score[top] - cost else score[at]
        back[n][k] = at
      }
      score = next
    }
    var k = 0
    for (i in 1 until shifts) if (score[i] > score[k]) k = i
    val value = score[k]
    val path = IntArray(windows.size)
    for (n in windows.size - 1 downTo 0) { path[n] = k; if (n > 0) k = back[n][k] }

    var changes = 0
    for (n in 1 until windows.size) if (Math.abs(path[n] - path[n - 1]) > 1) changes++
    val offsets = path.map { (it - steps) * BIN }
    val moved = cues.indices.map { c ->
      // the part of the film this line lands in, using that part's own shift
      var chosen = -1
      for (n in windows.indices) {
        val at = cues[c].start * scale + offsets[n]
        if (at >= windows[n].startMs && at < windows[n].startMs + windows[n].p.size * BIN) { chosen = n; break }
      }
      if (chosen < 0) chosen = windows.indices.minByOrNull { Math.abs(cues[c].start * scale + offsets[it] - windows[it].startMs - windows[it].p.size * BIN / 2) }!!
      Cue(Math.round(cues[c].start * scale) + offsets[chosen], Math.round(cues[c].end * scale) + offsets[chosen], cues[c].text)
    }.filter { it.end > 0 }.sortedBy { it.start }
    // how well the moved lines agree with the speech heard: the same correlation as for a single shift
    val on = ByteArray(total + 1)
    var base = 0
    var dot = 0.0
    var ones = 0
    var spread = 0.0
    for (w in windows) {
      val first = (w.startMs / BIN).toInt()
      for (c in moved) {
        val a = ((c.start / BIN).toInt() - first).coerceIn(0, w.p.size)
        val b = ((c.end / BIN).toInt() - first).coerceIn(0, w.p.size)
        for (i in a until b) on[base + i] = 1
      }
      for (i in w.p.indices) { spread += (w.p[i] - mean) * (w.p[i] - mean); if (on[base + i].toInt() == 1) { dot += w.p[i] - mean; ones++ } }
      base += w.p.size
    }
    val varOn = ones.toDouble() * (total - ones) / total
    val match = if (varOn > 0 && spread > 0) dot / Math.sqrt(spread * varOn) else 0.0
    // many jumps mean the path is chasing noise
    val found = Pieces(moved, offsets, scale, if (changes > 12) 0.0 else match)
    // every change of shift has already been paid for in the score
    if (scale == 1.0) { plain = found; plainTotal = value }
    if (best == null || value > bestTotal) { best = found; bestTotal = value }
  }
  // only change the speed when that is clearly better
  return if (bestTotal > plainTotal * 1.12) best else plain
}
