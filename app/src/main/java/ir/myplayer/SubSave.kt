package ir.myplayer

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import android.widget.*
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap

// saves the loaded subtitle, or the soft subtitles inside an MKV, as .srt files
private val hooked: MutableSet<Activity> = Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())

private class Cue(val start: Long, var length: Long, val text: String)
private class Sub { var codec = ""; var lang = "eng"; var packed = false; val cues = ArrayList<Cue>() }

private class Mkv(private val input: InputStream, private val progress: (Long) -> Unit) {
  private var read = 0L
  private var told = 0L
  private fun byte(): Int { val b = input.read(); if (b < 0) throw EOFException(); read++; return b }
  private fun number(keepMarker: Boolean): Long {
    val first = byte()
    require(first != 0) { "Damaged MKV file" }
    val length = Integer.numberOfLeadingZeros(first) - 23
    val mask = 0xFF shr length
    var v = (if (keepMarker) first else first and mask).toLong()
    var unknown = !keepMarker && (first and mask) == mask
    for (i in 1 until length) { val b = byte(); v = (v shl 8) or b.toLong(); if (b != 0xFF) unknown = false }
    return if (unknown) -1L else v
  }
  private fun bytes(n: Int): ByteArray {
    val out = ByteArray(n)
    var at = 0
    while (at < n) { val got = input.read(out, at, n - at); if (got < 0) throw EOFException(); at += got }
    read += n
    return out
  }
  private fun skip(n: Long) {
    var left = n
    val buffer = ByteArray(65536)
    while (left > 0) {
      if (Thread.currentThread().isInterrupted) throw InterruptedException()
      val got = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
      if (got < 0) throw EOFException()
      left -= got; read += got
      if (read - told > 2_000_000) { told = read; progress(read) }
    }
  }
  private fun uint(n: Long) = bytes(n.toInt()).fold(0L) { v, b -> (v shl 8) or (b.toLong() and 255) }

  fun subtitles(): Collection<Sub> {
    val tracks = LinkedHashMap<Long, Sub>()
    var entry = Sub()
    var scale = 1_000_000L
    var cluster = 0L
    var lastCue: Cue? = null
    var ended = false
    try {
      while (true) {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val id = number(true)
        val size = number(false)
        when (id) {
          // containers: go inside
          0x18538067L, 0x1549A966L, 0x1654AE6BL, 0x1F43B675L, 0xA0L, 0x6D80L, 0x6240L -> {}
          0xAEL -> entry = Sub()
          0xD7L -> tracks[uint(size)] = entry
          0x86L -> entry.codec = String(bytes(size.toInt())).trimEnd('\u0000')
          0x22B59CL -> entry.lang = String(bytes(size.toInt())).trimEnd('\u0000')
          0x5034L -> { entry.packed = true; skip(size) }
          0x2AD7B1L -> scale = uint(size)
          0xE7L -> cluster = uint(size)
          0x9BL -> { val d = uint(size); lastCue?.length = d * scale / 1_000_000 }
          0xA1L, 0xA3L -> {
            lastCue = null
            val before = read
            val track = tracks[number(false)]
            if (track != null && track.codec.startsWith("S_TEXT/")) {
              val time = bytes(2).let { ((it[0].toInt() shl 8) or (it[1].toInt() and 255)).toLong() }
              byte()
              var text = String(bytes((size - (read - before)).toInt()), Charsets.UTF_8)
              if (track.codec.endsWith("ASS") || track.codec.endsWith("SSA"))
                text = text.split(",", limit = 9).last().replace(Regex("\\{[^}]*\\}"), "").replace("\\N", "\n")
              val cue = Cue((cluster + time) * scale / 1_000_000, 0, text.trim())
              track.cues.add(cue); lastCue = cue
            } else skip(size - (read - before))
          }
          else -> { require(size >= 0) { "Unsupported MKV file" }; skip(size) }
        }
      }
    } catch (e: EOFException) { ended = true }
    check(ended)
    return tracks.values.filter { it.cues.isNotEmpty() }
  }
}

private fun stamp(ms: Long) = String.format(Locale.US, "%02d:%02d:%02d,%03d", ms / 3600000, ms / 60000 % 60, ms / 1000 % 60, ms % 1000)

private fun srt(cues: List<Cue>): String {
  val sorted = cues.sortedBy { it.start }
  return sorted.mapIndexed { i, c ->
    val end = if (c.length > 0) c.start + c.length else minOf(c.start + 4000, sorted.getOrNull(i + 1)?.start ?: (c.start + 4000))
    "${i + 1}\n${stamp(c.start)} --> ${stamp(end)}\n${c.text}\n"
  }.joinToString("\n")
}

private fun write(a: Activity, name: String, text: String) {
  val data = ("\uFEFF" + text).toByteArray()
  if (Build.VERSION.SDK_INT >= 29) {
    val values = ContentValues().apply {
      put(MediaStore.Downloads.DISPLAY_NAME, name)
      put(MediaStore.Downloads.MIME_TYPE, "application/x-subrip")
      put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
    }
    val uri = a.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Cannot create the file")
    a.contentResolver.openOutputStream(uri)!!.use { it.write(data) }
  } else File(a.getExternalFilesDir(null), name).writeBytes(data)
}

private fun findText(v: View, text: String): TextView? {
  if (v is TextView && v.text?.toString() == text) return v
  if (v is ViewGroup) for (i in 0 until v.childCount) findText(v.getChildAt(i), text)?.let { return it }
  return null
}

fun attachSubSave(a: Activity) {
  if (!hooked.add(a)) return
  val root = a.window.decorView
  root.viewTreeObserver.addOnGlobalLayoutListener {
    val open = findText(root, a.tr("باز کردن فایل", "Open")) ?: return@addOnGlobalLayoutListener
    val list = open.parent as? LinearLayout ?: return@addOnGlobalLayoutListener
    if (list.orientation != LinearLayout.VERTICAL || list.findViewWithTag<View>("subsave") != null) return@addOnGlobalLayoutListener
    val item = a.label(a.tr("💾 ذخیرهٔ زیرنویس (SRT)", "💾 Save subtitle (SRT)"), 16f).apply {
      tag = "subsave"; setTextColor(Color.WHITE); isFocusable = true
      setPadding(0, a.dp(12), 0, a.dp(12))
      setOnClickListener { save(a) }
    }
    list.addView(item, list.indexOfChild(open) + 1)
  }
}

private fun save(a: Activity) {
  fun say(s: String) = Toast.makeText(a, s, Toast.LENGTH_LONG).show()
  fun field(name: String) = a.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(a) as String?
  runCatching {
    val loaded = field("extText")
    val key = field("currentKey") ?: return
    val name = (Uri.parse(key).lastPathSegment ?: "subtitle").substringAfterLast('/').substringBeforeLast('.').take(80)
    var worker: Thread? = null
    val title = a.tr("در حال استخراج زیرنویس", "Extracting subtitles")
    var connection: HttpURLConnection? = null
    val dialog = AlertDialog.Builder(a).setMessage(title).setCancelable(false)
      .setNegativeButton(android.R.string.cancel) { _, _ -> worker?.interrupt() }.show()
    worker = Thread {
      val result = runCatching {
        if (loaded != null && loaded.contains("-->")) {
          val text = loaded.removePrefix("\uFEFF")
          val body = if (!text.startsWith("WEBVTT")) text else text.substringAfter("\n\n").lines().joinToString("\n") { if (it.contains("-->")) it.replace('.', ',') else it }
          write(a, "$name.srt", body)
          1
        } else {
          val uri = Uri.parse(key)
          val stream = if (uri.scheme?.startsWith("http") == true) {
            val c = URL(key).openConnection() as HttpURLConnection
            c.connectTimeout = 15000; c.readTimeout = 30000; connection = c
            c.inputStream
          } else a.contentResolver.openInputStream(uri)!!
          val found = BufferedInputStream(stream, 65536).use { input ->
            Mkv(input) { n -> a.runOnUiThread { dialog.setMessage("$title: ${n / 1_000_000} MB") } }.subtitles()
          }
          val usable = found.filter { !it.packed }
          require(usable.isNotEmpty()) { a.tr("زیرنویس متنی قابل استخراجی در این MKV پیدا نشد", "No extractable text subtitle in this MKV") }
          usable.forEachIndexed { i, sub -> write(a, "$name.${sub.lang}${if (i > 0) ".$i" else ""}.srt", srt(sub.cues)) }
          usable.size
        }
      }
      connection?.disconnect()
      a.runOnUiThread {
        if (a.isDestroyed) return@runOnUiThread
        dialog.dismiss()
        result.onSuccess { say(a.tr("ذخیره شد: ", "Saved: ") + it + a.tr(" فایل در پوشهٔ دانلود", " file(s) in Downloads")) }
          .onFailure { if (it !is InterruptedException) say(it.message ?: it.javaClass.simpleName) }
      }
    }.also { it.start() }
  }.onFailure { say(it.message ?: it.javaClass.simpleName) }
}
