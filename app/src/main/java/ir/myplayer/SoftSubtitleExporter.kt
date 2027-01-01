package ir.myplayer

import cn.enaium.ffmpeg.avcodec.AvCodec
import cn.enaium.ffmpeg.avcodec.AvCodecContext
import cn.enaium.ffmpeg.avcodec.AvPacket
import cn.enaium.ffmpeg.avformat.AvioContext
import cn.enaium.ffmpeg.avformat.AvioReadCallback
import cn.enaium.ffmpeg.avformat.AvioSeekCallback
import cn.enaium.ffmpeg.avformat.AvioSeekWhence
import cn.enaium.ffmpeg.avformat.AvFormat
import cn.enaium.ffmpeg.avformat.AvFormatContext
import cn.enaium.ffmpeg.avutil.AvError
import java.io.BufferedWriter
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.math.roundToLong

/**
 * Extracts only text subtitle streams from direct HTTP(S) media links.
 * HTTP Range is used when available; HTTPS is handled by Android's URL stack.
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
    "srt", "subrip", "ass", "ssa", "text", "mov_text", "webvtt", "microdvd",
    "sami", "realtext", "jacosub", "mpl2", "vplayer", "pjs",
    "subviewer", "subviewer1", "stl", "ttml", "eia_608", "arib_caption"
  )

  fun inspect(url: String): List<Track> = withInput(url) { input, source ->
    source.throwIfFailed()
    input.streams.mapNotNull { stream ->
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

  fun export(url: String, streamIndex: Int, output: OutputStream): Int {
    val writer = BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8))
    val count = withInput(url) { input, source ->
      source.throwIfFailed()
      val stream = input.streams.firstOrNull { it.index == streamIndex }
        ?: error("Selected subtitle track is no longer available")
      val parameters = stream.codecParameters
      require(parameters.codecType == 3) { "Selected track is not a subtitle" }
      val codec = AvCodec.findDecoder(parameters.codecId)
        ?: error("No decoder is available for this subtitle format")
      val codecName = codec.name?.lowercase().orEmpty()
      require(codecName in textCodecs) { "This is not a supported text subtitle track" }
      var cues = 0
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
      source.throwIfFailed()
      cues
    }
    writer.flush()
    check(count > 0) { "The selected text track did not contain extractable cues" }
    return count
  }

  private fun <T> withInput(url: String, action: (AvFormatContext, RangeHttpInput) -> T): T {
    require(url.startsWith("http://", true) || url.startsWith("https://", true)) {
      "Only direct HTTP/HTTPS video links are supported"
    }
    AvFormat.networkInit()
    RangeHttpInput(url).use { source ->
      AvioContext.create(
        bufferSize = 64 * 1024,
        read = AvioReadCallback { buffer ->
          try {
            source.read(buffer)
          } catch (failure: Throwable) {
            source.recordFailure(failure)
            AvError.EOF
          }
        },
        seek = AvioSeekCallback { offset, whence ->
          try {
            source.seek(offset, whence)
          } catch (failure: Throwable) {
            source.recordFailure(failure)
            -1L
          }
        }
      ).use { avio ->
        AvFormatContext.openInput(avio).use { input ->
          input.findStreamInfo()
          source.throwIfFailed()
          action(input, source)
        }
      }
    }
  }

  private fun timestampMs(value: Long, numerator: Int, denominator: Int): Long {
    if (value == Long.MIN_VALUE || denominator == 0) return 0L
    return (value.toDouble() * numerator.toDouble() * 1000.0 / denominator.toDouble()).roundToLong()
  }

  private fun assDialogueText(value: String): String {
    val line = if (value.startsWith("Dialogue:", true)) value.substringAfter(':').trimStart() else value
    val fields = line.split(',', limit = 9)
    val payload = if (fields.size >= 9) fields.last() else line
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
    return String.format(Locale.US, "%02d:%02d:%02d,%03d", hours, minutes, seconds, millis)
  }

  /**
   * Small seekable HTTP reader. It probes byte-range support once and fetches
   * bounded 1 MiB windows; servers without Range fall back to one sequential GET.
   */
  private class RangeHttpInput(private val address: String) : AutoCloseable {
    private val chunkSize = 1024 * 1024
    private var position = 0L
    private var length = -1L
    private var rangeSupported = false
    private var sequential: InputStream? = null
    private var sequentialConnection: HttpURLConnection? = null
    private var cacheStart = -1L
    private var cache = ByteArray(0)
    @Volatile private var failure: Throwable? = null

    init {
      val connection = connection(0L, 0L)
      val status = connection.responseCode
      length = connection.getHeaderField("Content-Range")
        ?.substringAfterLast('/')?.toLongOrNull()
        ?: connection.contentLengthLong.takeIf { it >= 0L }
        ?: -1L
      if (status == HttpURLConnection.HTTP_PARTIAL) {
        rangeSupported = true
        connection.inputStream.close()
        connection.disconnect()
      } else if (status == HttpURLConnection.HTTP_OK) {
        sequentialConnection = connection
        sequential = connection.inputStream
      } else {
        connection.disconnect()
        throw java.io.IOException("HTTP server returned $status while checking byte-range support")
      }
    }

    fun read(buffer: ByteArray): Int {
      if (buffer.isEmpty()) return 0
      if (!rangeSupported) {
        val count = sequential?.read(buffer) ?: -1
        if (count > 0) position += count
        return if (count < 0) AvError.EOF else count
      }
      if (length >= 0L && position >= length) return AvError.EOF
      if (position < cacheStart || position >= cacheStart + cache.size) loadChunk()
      val offset = (position - cacheStart).toInt()
      if (offset !in cache.indices) return AvError.EOF
      val count = minOf(buffer.size, cache.size - offset)
      cache.copyInto(buffer, 0, offset, offset + count)
      position += count
      return count
    }

    fun seek(offset: Long, whence: Int): Long {
      if ((whence and AvioSeekWhence.SIZE) != 0) return length
      val target = when (whence and 0xFFFF) {
        AvioSeekWhence.SET -> offset
        AvioSeekWhence.CUR -> position + offset
        AvioSeekWhence.END -> if (length >= 0L) length + offset else -1L
        else -> -1L
      }
      if (target < 0L || (length >= 0L && target > length)) return -1L
      if (!rangeSupported && target != position) return -1L
      position = target
      return position
    }

    private fun loadChunk() {
      val start = position
      val end = if (length >= 0L) minOf(length - 1L, start + chunkSize - 1L) else start + chunkSize - 1L
      val connection = connection(start, end)
      try {
        if (connection.responseCode != HttpURLConnection.HTTP_PARTIAL)
          throw java.io.IOException("HTTP server stopped honoring byte-range requests")
        val bytes = connection.inputStream.use { it.readBytes() }
        if (bytes.isEmpty()) {
          cacheStart = start
          cache = ByteArray(0)
          return
        }
        if (bytes.size > chunkSize) throw java.io.IOException("Range response exceeded the configured buffer")
        cacheStart = start
        cache = bytes
      } finally {
        connection.disconnect()
      }
    }

    private fun connection(start: Long, end: Long): HttpURLConnection {
      val connection = URL(address).openConnection() as HttpURLConnection
      connection.instanceFollowRedirects = true
      connection.connectTimeout = 15_000
      connection.readTimeout = 30_000
      connection.setRequestProperty("Accept-Encoding", "identity")
      connection.setRequestProperty("User-Agent", "XylenPlayer/7.0")
      connection.setRequestProperty("Range", "bytes=$start-$end")
      return connection
    }

    fun recordFailure(error: Throwable) {
      if (failure == null) failure = error
    }

    fun throwIfFailed() {
      failure?.let { throw java.io.IOException("Network subtitle extraction failed", it) }
    }

    override fun close() {
      runCatching { sequential?.close() }
      sequential = null
      sequentialConnection?.disconnect()
      sequentialConnection = null
      cache = ByteArray(0)
    }
  }
}
