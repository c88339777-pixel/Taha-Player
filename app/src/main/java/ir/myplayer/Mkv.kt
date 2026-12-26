package ir.myplayer

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.zip.Inflater

// reads only the text subtitle track out of a Matroska file, skipping picture and sound
class Mkv(private val file: FileChannel) {
  private class Track(var number: Long = 0, var type: Long = 0, var codec: String = "", var language: String = "eng", var zlib: Boolean = false, var strip: ByteArray = ByteArray(0))
  private class El(val id: Long, val data: Long, val size: Long) { val end get() = data + size }
  private class Point(val time: Long, val cluster: Long, val inside: Long)

  private val buf = ByteBuffer.allocate(64)
  private var bufAt = -1L
  private var bufLen = 0
  private var scale = 1000000L

  private fun byteAt(pos: Long): Int {
    if (bufAt < 0 || pos < bufAt || pos >= bufAt + bufLen) {
      buf.clear()
      bufLen = file.read(buf, pos)
      bufAt = pos
      if (bufLen <= 0) { bufAt = -1; return -1 }
    }
    return buf.get((pos - bufAt).toInt()).toInt() and 255
  }

  // variable length number: returns value and its length in bytes
  private fun vint(pos: Long, keepMarker: Boolean): Pair<Long, Int>? {
    val first = byteAt(pos)
    if (first <= 0) return null
    val n = Integer.numberOfLeadingZeros(first) - 23
    var v = (if (keepMarker) first else first and (0xFF shr n)).toLong()
    for (i in 1 until n) { val b = byteAt(pos + i); if (b < 0) return null; v = (v shl 8) or b.toLong() }
    return v to n
  }

  private fun element(pos: Long): El? {
    val (id, a) = vint(pos, true) ?: return null
    val (size, b) = vint(pos + a, false) ?: return null
    val unknown = size == (1L shl (7 * b)) - 1
    val data = pos + a + b
    return El(id, data, if (unknown) file.size() - data else size)
  }

  private fun children(from: Long, to: Long, f: (El) -> Unit) {
    var p = from
    while (p < to) {
      val e = element(p) ?: return
      f(e)
      p = e.end
    }
  }

  private fun number(e: El): Long { var v = 0L; for (i in 0 until e.size) v = (v shl 8) or byteAt(e.data + i).toLong(); return v }

  private fun bytes(from: Long, length: Int): ByteArray {
    val b = ByteBuffer.allocate(length)
    while (b.hasRemaining()) if (file.read(b, from + b.position()) < 0) break
    return b.array()
  }

  private fun string(e: El) = String(bytes(e.data, e.size.toInt()), Charsets.UTF_8).trimEnd('\u0000')

  private fun track(e: El): Track {
    val t = Track()
    children(e.data, e.end) { c ->
      when (c.id) {
        0xD7L -> t.number = number(c)
        0x83L -> t.type = number(c)
        0x86L -> t.codec = string(c)
        0x22B59CL -> t.language = string(c)
        0x6D80L -> children(c.data, c.end) { encoding -> children(encoding.data, encoding.end) { x ->
          if (x.id == 0x5034L) {
            var algo = 0L
            var settings = ByteArray(0)
            children(x.data, x.end) { y -> if (y.id == 0x4254L) algo = number(y) else if (y.id == 0x4255L) settings = bytes(y.data, y.size.toInt()) }
            if (algo == 0L) t.zlib = true else if (algo == 3L) t.strip = settings
          }
        } }
      }
    }
    return t
  }

  // returns the cue list of the Persian text track, or of the first one
  fun subtitles(progress: (Int) -> Unit = {}): List<Cue> {
    var segment: El? = null
    var p = 0L
    while (p < file.size()) {
      val e = element(p) ?: break
      if (e.id == 0x18538067L) { segment = e; break }
      p = e.end
    }
    val seg = segment ?: return emptyList()
    val tracks = ArrayList<Track>()
    var cuesAt = -1L
    var firstCluster = -1L
    // header elements come before the first cluster; the index is found through the seek head
    var q = seg.data
    while (q < seg.end) {
      val e = element(q) ?: break
      when (e.id) {
        0x114D9B74L -> children(e.data, e.end) { seek ->
          var id = 0L; var at = -1L
          children(seek.data, seek.end) { c -> if (c.id == 0x53ABL) id = number(c) else if (c.id == 0x53ACL) at = number(c) }
          if (id == 0x1C53BB6BL && at >= 0) cuesAt = seg.data + at
        }
        0x1549A966L -> children(e.data, e.end) { if (it.id == 0x2AD7B1L) scale = number(it) }
        0x1654AE6BL -> children(e.data, e.end) { if (it.id == 0xAEL) tracks.add(track(it)) }
        0x1F43B675L -> { firstCluster = q }
      }
      if (firstCluster >= 0) break
      q = e.end
    }
    val text = tracks.filter { it.type == 17L && it.codec == "S_TEXT/UTF8" }
    val wanted = text.firstOrNull { it.language == "per" || it.language == "fas" || it.language == "fa" } ?: text.firstOrNull() ?: return emptyList()
    if (firstCluster < 0) return emptyList()

    val points = ArrayList<Point>()
    if (cuesAt >= 0) element(cuesAt)?.takeIf { it.id == 0x1C53BB6BL }?.let { cues ->
      children(cues.data, cues.end) { point ->
        var time = 0L
        children(point.data, point.end) { c ->
          if (c.id == 0xB3L) time = number(c)
          if (c.id == 0xB7L) {
            var track = 0L; var cluster = -1L; var inside = -1L
            children(c.data, c.end) { x -> when (x.id) { 0xF7L -> track = number(x); 0xF1L -> cluster = number(x); 0xF0L -> inside = number(x) } }
            if (track == wanted.number && cluster >= 0) points.add(Point(time, seg.data + cluster, inside))
          }
        }
      }
    }

    val found = HashMap<Long, Pair<Long, String>>() // start -> (end, text)
    fun add(block: El, clusterTime: Long, duration: Long) {
      val (track, n) = vint(block.data, false) ?: return
      if (track != wanted.number) return
      val rel = ((byteAt(block.data + n) shl 8) or byteAt(block.data + n + 1)).toShort()
      val head = n + 3
      var body = wanted.strip + bytes(block.data + head, (block.size - head).toInt())
      if (wanted.zlib) body = inflate(body)
      val start = (clusterTime + rel) * scale / 1000000
      val end = if (duration > 0) start + duration * scale / 1000000 else start + 3000
      found[start] = end to String(body, Charsets.UTF_8).trimEnd('\u0000').trim()
    }
    fun entry(e: El, clusterTime: Long) {
      if (e.id == 0xA3L) add(e, clusterTime, 0)
      else if (e.id == 0xA0L) {
        var block: El? = null; var duration = 0L
        children(e.data, e.end) { c -> if (c.id == 0xA1L) block = c else if (c.id == 0x9BL) duration = number(c) }
        block?.let { add(it, clusterTime, duration) }
      }
    }
    fun cluster(c: El) {
      var time = 0L
      children(c.data, c.end) { if (it.id == 0xE7L) time = number(it) else entry(it, time) }
    }

    if (points.size >= 20) {
      // fast path: the index says where every line is
      val whole = HashSet<Long>()
      points.forEachIndexed { i, point ->
        if (i % 100 == 0) progress(i * 100 / points.size)
        val c = element(point.cluster) ?: return@forEachIndexed
        if (c.id != 0x1F43B675L) return@forEachIndexed
        if (point.inside >= 0) {
          // the cluster's time is one of its first children (a checksum may come before it)
          var time = 0L
          var at = c.data
          for (n in 0 until 4) {
            val child = element(at) ?: break
            if (child.id == 0xE7L) { time = number(child); break }
            at = child.end
          }
          element(c.data + point.inside)?.let { entry(it, time) }
        } else if (whole.add(point.cluster)) cluster(c)
      }
    } else {
      var at = firstCluster
      var count = 0
      while (at < seg.end) {
        val e = element(at) ?: break
        if (e.id == 0x1F43B675L) { if (count++ % 100 == 0) progress((at * 100 / file.size()).toInt()); cluster(e) }
        at = e.end
      }
    }
    return found.entries.sortedBy { it.key }.map { Cue(it.key, it.value.first, it.value.second) }.filter { it.text.isNotEmpty() }
  }

  private fun inflate(data: ByteArray): ByteArray {
    val z = Inflater(); z.setInput(data)
    val out = ByteArrayOutputStream(); val chunk = ByteArray(1024)
    while (!z.finished()) { val n = z.inflate(chunk); if (n == 0) break; out.write(chunk, 0, n) }
    z.end()
    return out.toByteArray()
  }
}
