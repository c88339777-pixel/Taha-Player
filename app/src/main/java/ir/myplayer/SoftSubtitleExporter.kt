package ir.myplayer

import cn.enaium.ffmpeg.avcodec.AvCodec
import cn.enaium.ffmpeg.avcodec.AvCodecContext
import cn.enaium.ffmpeg.avcodec.AvPacket
import cn.enaium.ffmpeg.avcodec.AvSubtitle
import cn.enaium.ffmpeg.avformat.AvFormat
import cn.enaium.ffmpeg.avformat.AvFormatContext
import java.io.BufferedWriter
import java.io.OutputStream
import java.io.OutputStreamWriter
import kotlin.math.roundToLong

/**
 * Extracts only text subtitle streams from a direct media URL.
 * Bitmap subtitle formats are intentionally excluded: this feature does not OCR images.
 */
object SoftSubtitleExporter {
  data class Track(
    val index: Int,
    val language: String,
    val title: String,
    val codec: String
  )

  private val textCodecs = setOf(
    "subrip", "ass", "ssa", "text", "mov_text", "webvtt", "microdvd",
    "sami", "realtext", "jacosub", "mpl2", "vplayer", "pjs",
    "subviewer", "subviewer1", "stl", "ttml", "eia_608", "arib_caption"
  )

  fun inspect(url: String): List<Track> {
    require(url.startsWith("http://", true) || url.startsWith("https://", true)) {
      "Only direct HTTP/HTTPS video links are supported"
    }
    AvFormat.networkInit()
    AvFormatContext.openInput(url).use { input ->
      input.findStreamInfo()
      return input.streams.mapNotNull { stream ->
        val parameters = stream.codecParameters
        if (parameters.codecType != 3) return@mapNotNull null
        val decoder = AvCodec.findDecoder(parameters.codecId) ?: return@mapNotNull null
        val codec = decoder.name?.lowercase() ?: return@mapNotNull null
        if (codec !in textCodecs) return@mapNotNull null
        Track(
          index = stream.index,
          language = stream.metadata("language")?.takeIf { it.isNotBlank() } ?: "und",
          title = stream.metadata("title").orEmpty(),
          codec = codec
        )
      }
    }
  }

  fun export(url: String, streamIndex: Int, output: OutputStream): Int {
    AvFormat.networkInit()
    val writer = BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8))
    var cues = 0
    AvFormatContext.openInput(url).use { input ->
      input.findStreamInfo()
      val stream = input.streams.firstOrNull { it.index == streamIndex }
        ?: error("Selected subtitle track is no longer available")
      val parameters = stream.codecParameters
      require(parameters.codecType == 3) { "Selected track is not a subtitle" }
      val codec = AvCodec.findDecoder(parameters.codecId)
        ?: error("No decoder is available for this subtitle format")
      val codecName = codec.name?.lowercase().orEmpty()
      require(codecName in textCodecs) { "This is not a supported text subtitle track" }
      AvCodecContext.create(codec).use { decoder ->
        parameters.applyTo(decoder)
        decoder.open()
        AvPacket.create().use { packet ->
          while (input.readFrame(packet)) {
            try {
              if (packet.streamIndex != streamIndex) continue
              val decoded = decoder.decodeSubtitle(packet) ?: continue
              decoded.use { subtitle ->
                val packetStart = timestampMs(packet.pts, stream.timeBase.numerator, stream.timeBase.denominator)
                val base = if (subtitle.pts != Long.MIN_VALUE) subtitle.pts / 1000L else packetStart
                val start = (base + subtitle.startDisplayTime).coerceAtLeast(0L)
                var end = base + subtitle.endDisplayTime
                if (end <= start) {
                  val packetDuration = if (packet.duration > 0 && stream.timeBase.denominator != 0)
                    timestampMs(packet.duration, stream.timeBase.numerator, stream.timeBase.denominator)
                  else 0L
                  end = start + packetDuration.coerceAtLeast(3000L)
                }
                val text = subtitle.rects.mapNotNull { rect ->
                  rect.text?.takeIf { it.isNotBlank() } ?: rect.ass?.let(::assDialogueText)?.takeIf { it.isNotBlank() }
                }.joinToString("\n").trim()
                if (text.isNotEmpty()) {
                  writer.write((cues + 1).toString())
                  writer.newLine()
                  writer.write(formatTime(start))
                  writer.write(" --> ")
                  writer.write(formatTime(end))
                  writer.newLine()
                  writer.write(text)
                  writer.newLine()
                  writer.newLine()
                  cues++
                }
              }
            } finally {
              packet.unref()
            }
          }
        }
      }
    }
    writer.flush()
    check(cues > 0) { "The selected text track did not contain extractable cues" }
    return cues
  }

  private fun timestampMs(value: Long, numerator: Int, denominator: Int): Long {
    if (value == Long.MIN_VALUE || denominator == 0) return 0L
    return (value.toDouble() * numerator.toDouble() * 1000.0 / denominator.toDouble()).roundToLong()
  }

  private fun assDialogueText(value: String): String {
    val payload = if (value.startsWith("Dialogue:", true)) {
      value.substringAfter(':').trimStart().split(',', limit = 10).lastOrNull().orEmpty()
    } else value
    return payload
      .replace(Regex("\\{[^}]*}"), "")
      .replace("\\N", "\n")
      .replace("\\n", "\n")
      .replace("\\h", " ")
      .replace("\u0000", "")
      .trim()
  }

  private fun formatTime(value: Long): String {
    val ms = value.coerceAtLeast(0L)
    val hours = ms / 3_600_000L
    val minutes = (ms / 60_000L) % 60L
    val seconds = (ms / 1_000L) % 60L
    val millis = ms % 1_000L
    return "%02d:%02d:%02d,%03d".format(hours, minutes, seconds, millis)
  }
}
