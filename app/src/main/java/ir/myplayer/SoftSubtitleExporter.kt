package ir.myplayer

import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.ReturnCode
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Demuxes embedded text subtitle streams from a direct HTTP(S) media URL.
 * FFmpeg reads the container/stream directly; the video is not saved locally.
 */
object SoftSubtitleExporter {
  data class Track(
    val index: Int,
    val language: String,
    val title: String,
    val codec: String
  )

  private val textCodecs = setOf(
    "subrip", "ass", "ssa", "webvtt", "mov_text", "text",
    "microdvd", "mpl2", "jacosub", "realtext", "sami",
    "subviewer", "subviewer1", "vplayer", "stl", "ttml",
    "eia_608", "arib_caption"
  )

  fun inspect(url: String): List<Track> {
    requireHttpUrl(url)
    val session = FFprobeKit.executeWithArguments(
      arrayOf("-v", "error", "-rw_timeout", "20000000", "-user_agent", "Mozilla/5.0 (Linux; Android 14) XylenPlayer", "-show_streams", "-of", "json", url)
    )
    if (!ReturnCode.isSuccess(session.returnCode)) {
      error("FFprobe failed: " + session.allLogsAsString.takeLast(1200))
    }

    val root = JSONObject(session.output)
    val streams = root.optJSONArray("streams") ?: return emptyList()
    return (0 until streams.length()).mapNotNull { position ->
      val stream = streams.optJSONObject(position) ?: return@mapNotNull null
      if (stream.optString("codec_type") != "subtitle") return@mapNotNull null
      val codec = stream.optString("codec_name").lowercase(Locale.US)
      if (codec !in textCodecs) return@mapNotNull null
      val tags = stream.optJSONObject("tags")
      Track(
        index = stream.optInt("index", -1),
        language = tags?.optString("language")?.takeIf { !it.isNullOrBlank() && it != "null" } ?: "und",
        title = tags?.optString("title")?.takeIf { !it.isNullOrBlank() && it != "null" }.orEmpty(),
        codec = codec
      ).takeIf { it.index >= 0 }
    }
  }

  fun export(url: String, streamIndex: Int, outputFile: File): Int {
    requireHttpUrl(url)
    outputFile.parentFile?.mkdirs()
    outputFile.delete()
    val session = FFmpegKit.executeWithArguments(
      arrayOf(
        "-hide_banner", "-loglevel", "error", "-y",
        "-rw_timeout", "20000000",
        "-user_agent", "Mozilla/5.0 (Linux; Android 14) XylenPlayer",
        "-i", url,
        "-map", "0:$streamIndex",
        "-vn", "-an", "-c:s", "srt", "-f", "srt",
        outputFile.absolutePath
      )
    )
    if (!ReturnCode.isSuccess(session.returnCode)) {
      outputFile.delete()
      error("FFmpeg extraction failed: " + session.allLogsAsString.takeLast(1600))
    }
    check(outputFile.isFile && outputFile.length() > 0L) {
      "FFmpeg produced an empty subtitle file"
    }
    val text = outputFile.readText(Charsets.UTF_8)
    val count = Regex("(?m)^\\d+\\s*$").findAll(text).count()
    check(count > 0) { "The selected track contains no extractable text cues" }
    return count
  }

  private fun requireHttpUrl(url: String) {
    require(url.startsWith("http://", true) || url.startsWith("https://", true)) {
      "Only direct HTTP/HTTPS video links are supported"
    }
  }
}
