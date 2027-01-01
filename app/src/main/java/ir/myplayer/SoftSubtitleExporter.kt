package ir.myplayer

import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.BufferedWriter
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.util.Locale

/**
 * Exports embedded text subtitle samples from direct HTTP(S) media URLs.
 *
 * Uses Android's platform MediaExtractor; it adds no native dependency and does
 * not touch the playback pipeline. Support depends on the device's extractor
 * implementation and the subtitle format exposed by the container.
 */
object SoftSubtitleExporter {
  data class Track(
    val index: Int,
    val language: String,
    val title: String,
    val codec: String
  )

  private val supportedMimeTypes = mapOf(
    "application/x-subrip" to "subrip",
    "text/srt" to "subrip",
    "text/vtt" to "webvtt",
    "application/x-mp4-vtt" to "webvtt",
    "text/x-ssa" to "ssa",
    "application/x-ssa" to "ssa",
    "text/x-ass" to "ass",
    "application/x-ass" to "ass",
    "application/x-quicktime-tx3g" to "tx3g"
  )

  fun inspect(url: String): List<Track> {
    requireHttpUrl(url)
    val extractor = MediaExtractor()
    try {
      extractor.setDataSource(url, emptyMap())
      return (0 until extractor.trackCount).mapNotNull { index ->
        val format = extractor.getTrackFormat(index)
        val mime = format.getString(MediaFormat.KEY_MIME)?.lowercase(Locale.US) ?: return@mapNotNull null
        val codec = supportedMimeTypes[mime] ?: return@mapNotNull null
        Track(
          index = index,
          language = format.stringOrNull(MediaFormat.KEY_LANGUAGE)?.takeIf { it.isNotBlank() } ?: "und",
          title = format.stringOrNull("title").orEmpty(),
          codec = codec
        )
      }
    } finally {
      extractor.release()
    }
  }

  fun export(url: String, streamIndex: Int, output: OutputStream): Int {
    requireHttpUrl(url)
    val extractor = MediaExtractor()
    val writer = BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8))
    try {
      extractor.setDataSource(url, emptyMap())
      require(streamIndex in 0 until extractor.trackCount) { "Selected subtitle track is no longer available" }
      val format = extractor.getTrackFormat(streamIndex)
      val mime = format.getString(MediaFormat.KEY_MIME)?.lowercase(Locale.US)
        ?: error("Subtitle format is unknown")
      val codec = supportedMimeTypes[mime]
        ?: error("This device does not expose this subtitle format as supported text")
      extractor.selectTrack(streamIndex)

      var pending: Cue? = null
      var count = 0
      val buffer = ByteBuffer.allocate(1024 * 1024)
      while (true) {
        buffer.clear()
        val size = extractor.readSampleData(buffer, 0)
        if (size < 0) break
        val sampleTrack = extractor.sampleTrackIndex
        val timeUs = extractor.sampleTime
        if (sampleTrack == streamIndex) {
          require(size <= buffer.capacity()) { "Subtitle sample is too large" }
          val bytes = ByteArray(size)
          buffer.position(0)
          buffer.get(bytes, 0, size)
          val text = decodeSample(bytes, codec)
          if (text.isNotBlank()) {
            val startMs = (timeUs / 1000L).coerceAtLeast(0L)
            pending?.let { previous ->
              val end = if (startMs > previous.startMs) startMs else previous.startMs + 3000L
              writeCue(writer, ++count, previous, end)
            }
            pending = Cue(startMs, text)
          }
        }
        if (!extractor.advance()) break
      }
      pending?.let { writeCue(writer, ++count, it, it.startMs + 3000L) }
      writer.flush()
      check(count > 0) { "No extractable text cues were found in this track" }
      return count
    } finally {
      extractor.release()
    }
  }

  private data class Cue(val startMs: Long, val text: String)

  private fun decodeSample(bytes: ByteArray, codec: String): String {
    val payload = when (codec) {
      "tx3g" -> {
        if (bytes.size < 2) return ""
        val declared = ((bytes[0].toInt() and 0xff) shl 8) or (bytes[1].toInt() and 0xff)
        val length = declared.coerceAtMost(bytes.size - 2)
        bytes.copyOfRange(2, 2 + length)
      }
      else -> bytes
    }
    val raw = payload.toString(Charset.forName("UTF-8")).trim('\u0000', '\uFEFF', ' ', '\r', '\n')
    return when (codec) {
      "ass", "ssa" -> assDialogueText(raw)
      "webvtt" -> raw.lineSequence().filterNot { it.startsWith("WEBVTT", true) || it.matches(Regex("\\d+")) || "-->" in it }.joinToString("\n").trim()
      else -> raw
    }
  }

  private fun assDialogueText(value: String): String {
    val line = if (value.startsWith("Dialogue:", true)) value.substringAfter(':').trimStart() else value
    val fields = line.split(',', limit = 9)
    val payload = if (fields.size >= 9) fields.last() else line
    return payload.replace(Regex("\\{[^}]*}"), "")
      .replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ").trim()
  }

  private fun writeCue(writer: BufferedWriter, number: Int, cue: Cue, endMs: Long) {
    writer.write(number.toString())
    writer.newLine()
    writer.write(formatTime(cue.startMs))
    writer.write(" --> ")
    writer.write(formatTime(endMs))
    writer.newLine()
    writer.write(cue.text)
    writer.newLine()
    writer.newLine()
  }

  private fun formatTime(value: Long): String {
    val ms = value.coerceAtLeast(0L)
    return String.format(
      Locale.US, "%02d:%02d:%02d,%03d",
      ms / 3_600_000L, (ms / 60_000L) % 60L, (ms / 1_000L) % 60L, ms % 1_000L
    )
  }

  private fun MediaFormat.stringOrNull(key: String): String? =
    if (containsKey(key)) runCatching { getString(key) }.getOrNull() else null

  private fun requireHttpUrl(url: String) {
    require(url.startsWith("http://", true) || url.startsWith("https://", true)) {
      "Only direct HTTP/HTTPS video links are supported"
    }
  }
}
