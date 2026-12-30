package ir.myplayer

import android.app.*
import android.content.*
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLongArray

private const val PARTS = 8

class Task(val url: String) {
  @Volatile var name = ""
  @Volatile var mime = ""
  @Volatile var uri = ""
  @Volatile var total = -1L
  @Volatile var chunk = 0L
  @Volatile var ranged = false
  @Volatile var tag = ""
  @Volatile var state = "paused" // running, paused, done, error
  @Volatile var error = ""
  @Volatile var parts = AtomicLongArray(0) // bytes finished in each piece
  @Volatile var speed = 0L
  @Volatile var run = 0 // threads of an earlier start see a new number and stop
  var last = 0L
  val done: Long get() = parts.let { p -> (0 until p.length()).sumOf { p.get(it) } }
}

// downloads a file in pieces over several connections and writes each straight to its place
object Downloads {
  val list = CopyOnWriteArrayList<Task>()
  private var loaded = false
  private lateinit var app: Context

  @Synchronized fun load(c: Context) {
    app = c.applicationContext
    if (loaded) return
    loaded = true
    runCatching {
      val a = JSONArray(File(app.filesDir, "downloads.json").readText())
      for (i in 0 until a.length()) a.getJSONObject(i).let { o ->
        list += Task(o.getString("url")).apply {
          name = o.getString("name"); mime = o.getString("mime"); uri = o.getString("uri"); total = o.getLong("total")
          chunk = o.getLong("chunk"); ranged = o.getBoolean("ranged"); tag = o.getString("tag")
          state = o.getString("state").let { if (it == "running") "paused" else it }
          val p = o.getJSONArray("parts")
          parts = AtomicLongArray(LongArray(p.length()) { p.getLong(it) })
        }
      }
    }
  }

  @Synchronized fun save() {
    val a = JSONArray()
    list.forEach { t ->
      val p = JSONArray(); val now = t.parts; for (i in 0 until now.length()) p.put(now.get(i))
      a.put(JSONObject().put("url", t.url).put("name", t.name).put("mime", t.mime).put("uri", t.uri).put("total", t.total)
        .put("chunk", t.chunk).put("ranged", t.ranged).put("tag", t.tag).put("state", t.state).put("parts", p))
    }
    runCatching {
      val temp = File(app.filesDir, "downloads.tmp")
      temp.writeText(a.toString()); temp.renameTo(File(app.filesDir, "downloads.json"))
    }
  }

  fun add(c: Context, url: String) {
    load(c)
    val t = Task(url)
    t.name = runCatching { URLDecoder.decode(Uri.parse(url).lastPathSegment ?: "", "UTF-8") }.getOrNull()?.ifEmpty { null } ?: "video"
    list.add(0, t)
    start(c, t)
  }

  fun start(c: Context, t: Task) {
    load(c)
    if (t.state == "running") return
    t.state = "running"; t.error = ""; t.run++
    val run = t.run
    save()
    c.startForegroundService(Intent(c, DownloadService::class.java))
    Thread { work(t, run) }.start()
  }

  fun pause(t: Task) { if (t.state == "running") { t.run++; t.state = "paused"; t.speed = 0; save() } }

  // an unfinished file is removed; a finished one stays on the phone
  fun remove(t: Task) {
    pause(t)
    list.remove(t)
    if (t.state != "done" && t.uri.isNotEmpty()) runCatching { app.contentResolver.delete(Uri.parse(t.uri), null, null) }
    save()
  }

  private fun alive(t: Task, run: Int) = t.run == run && t.state == "running"

  private fun open(t: Task, range: String?): HttpURLConnection = (URL(t.url).openConnection() as HttpURLConnection).apply {
    connectTimeout = 15000; readTimeout = 20000
    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) XylenPlayer")
    setRequestProperty("Accept-Encoding", "identity")
    range?.let { setRequestProperty("Range", it) }
  }

  // asks for one byte to learn the size, the name and whether pieces are allowed
  private fun probe(t: Task) {
    val c = open(t, "bytes=0-0")
    try {
      val code = c.responseCode
      if (code != 200 && code != 206) throw IOException("HTTP $code")
      t.mime = (c.contentType ?: "").substringBefore(';').trim().lowercase()
      if (t.mime == "text/html") throw IOException(app.tr("این لینک صفحه‌ی وب است، نه خود فایل", "This link is a web page, not the file"))
      if (t.mime.contains("mpegurl")) throw IOException(app.tr("دانلود پخش زنده پشتیبانی نمی‌شود", "Streams cannot be downloaded"))
      val size = c.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull()
      t.ranged = code == 206 && size != null && size > 0
      t.total = size ?: c.getHeaderFieldLong("Content-Length", -1)
      t.tag = c.getHeaderField("ETag")?.takeUnless { it.startsWith("W/") } ?: c.getHeaderField("Last-Modified") ?: ""
      c.getHeaderField("Content-Disposition")?.let { d ->
        Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)", RegexOption.IGNORE_CASE).find(d)?.let { m ->
          t.name = runCatching { URLDecoder.decode(m.groupValues[1], "UTF-8") }.getOrDefault(m.groupValues[1])
        }
      }
    } finally { c.disconnect() }
    t.name = t.name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").takeLast(120)
    val map = android.webkit.MimeTypeMap.getSingleton()
    val ext = t.name.substringAfterLast('.', "").lowercase()
    val known = map.getMimeTypeFromExtension(ext) ?: mapOf("mkv" to "video/x-matroska", "ts" to "video/mp2t")[ext]
    if (known != null) t.mime = known
    else map.getExtensionFromMimeType(t.mime)?.let { t.name += ".$it" }
    t.chunk = if (t.ranged) maxOf(2L shl 20, t.total / 64) else 0
    t.parts = AtomicLongArray(if (t.ranged) ((t.total + t.chunk - 1) / t.chunk).toInt() else 1)
  }

  private fun create(t: Task) {
    val video = t.mime.startsWith("video/")
    val base = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Downloads.EXTERNAL_CONTENT_URI
    val values = ContentValues().apply {
      put(MediaStore.MediaColumns.DISPLAY_NAME, t.name)
      if (t.mime.isNotEmpty()) put(MediaStore.MediaColumns.MIME_TYPE, t.mime)
      put(MediaStore.MediaColumns.RELATIVE_PATH, (if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_DOWNLOADS) + "/Xylen")
      put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    t.uri = app.contentResolver.insert(base, values)?.toString() ?: throw IOException(app.tr("ساخت فایل ممکن نشد", "Cannot create the file"))
  }

  private fun work(t: Task, run: Int) {
    try {
      if (t.uri.isEmpty()) { probe(t); if (!alive(t, run)) return; create(t); save() }
      app.contentResolver.openFileDescriptor(Uri.parse(t.uri), "rw")!!.use { file ->
        FileOutputStream(file.fileDescriptor).channel.use { out ->
          val parts = t.parts
          var failed: Exception? = null
          if (t.ranged) {
            val queue = ConcurrentLinkedQueue((0 until parts.length()).toList())
            val threads = (1..minOf(PARTS, parts.length())).map {
              Thread {
                while (alive(t, run) && failed == null) {
                  val i = queue.poll() ?: break
                  val from = i * t.chunk
                  val end = minOf(from + t.chunk, t.total)
                  var tries = 0
                  while (alive(t, run) && failed == null && from + parts.get(i) < end) {
                    val before = parts.get(i)
                    try {
                      val c = open(t, "bytes=${from + before}-${end - 1}")
                      if (t.tag.isNotEmpty()) c.setRequestProperty("If-Range", t.tag)
                      if (c.responseCode != 206) { c.disconnect(); throw IOException("HTTP ${c.responseCode}") }
                      copy(t, run, c, out, from + before, end - from - before) { parts.addAndGet(i, it) }
                    } catch (e: Exception) {
                      if (parts.get(i) > before) tries = 0
                      if (++tries > 5) failed = e else Thread.sleep(1000L * tries)
                    }
                  }
                }
              }.apply { start() }
            }
            threads.forEach { it.join() }
          } else {
            // no pieces: one connection, from the beginning
            parts.set(0, 0); out.truncate(0)
            val c = open(t, null)
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            copy(t, run, c, out, 0, Long.MAX_VALUE) { parts.addAndGet(0, it) }
            if (t.total > 0 && parts.get(0) < t.total && alive(t, run)) throw IOException(app.tr("اتصال قطع شد", "The connection dropped"))
          }
          failed?.let { throw it }
        }
      }
      if (!alive(t, run)) return
      if (t.total <= 0) t.total = t.done
      app.contentResolver.update(Uri.parse(t.uri), ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
      t.state = "done"
    } catch (e: Exception) {
      if (!alive(t, run)) return
      t.state = "error"; t.error = e.message ?: e.javaClass.simpleName
    }
    t.speed = 0
    save()
  }

  private fun copy(t: Task, run: Int, c: HttpURLConnection, out: java.nio.channels.FileChannel, at: Long, want: Long, count: (Long) -> Unit) {
    var position = at
    var left = want
    val buffer = ByteArray(64 * 1024)
    try {
      c.inputStream.use { input ->
        while (left > 0 && alive(t, run)) {
          val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
          if (n < 0) break
          val b = ByteBuffer.wrap(buffer, 0, n)
          while (b.hasRemaining()) position += out.write(b, position)
          left -= n
          count(n.toLong())
        }
      }
    } finally { c.disconnect() }
  }

  fun size(n: Long) = if (n >= 1L shl 30) "%.2f GB".format(n / 1073741824.0) else "%.1f MB".format(n / 1048576.0)
}

// keeps downloading while the app is closed and shows the progress
class DownloadService : Service() {
  private val handler = Handler(Looper.getMainLooper())
  private var lock: PowerManager.WakeLock? = null
  private var ticks = 0
  private val tick = object : Runnable {
    override fun run() {
      PrismDownloads.tick(this@DownloadService)
      val running = Downloads.list.filter { it.state == "running" }
      running.forEach { t -> val now = t.done; if (t.last > 0) t.speed = maxOf(0, now - t.last); t.last = now }
      val prismRunning = PrismDownloads.hasRunning()
      if (running.isEmpty() && !prismRunning) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return }
      getSystemService(NotificationManager::class.java).notify(1, notice(running))
      if (++ticks % 2 == 0) { Downloads.save(); PrismDownloads.save() }
      handler.postDelayed(this, 1000)
    }
  }

  private fun notice(running: List<Task>): Notification {
    val prism = PrismDownloads.list.filter { it.state in listOf("probing", "downloading", "finalizing", "running") }
    val total = running.sumOf { maxOf(it.total, 0) } + prism.sumOf { maxOf(it.total, 0) }
    val done = running.sumOf { it.done } + prism.sumOf { it.downloaded }
    val speed = running.sumOf { it.speed } + prism.sumOf { it.speed }
    return Notification.Builder(this, "dl").setSmallIcon(android.R.drawable.stat_sys_download).setOngoing(true).setOnlyAlertOnce(true)
      .setContentTitle(running.firstOrNull()?.name ?: prism.firstOrNull()?.name ?: tr("دانلود", "Download"))
      .setContentText(Downloads.size(speed) + "/s")
      .setProgress(100, if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0, total <= 0)
      .setContentIntent(PendingIntent.getActivity(this, 0, Intent(this, DownloadsActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
      .build()
  }

  override fun onBind(i: Intent?): IBinder? = null
  override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
    Downloads.load(this)
    PrismDownloads.load(this)
    getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("dl", tr("دانلود", "Downloads"), NotificationManager.IMPORTANCE_LOW))
    startForeground(1, notice(Downloads.list.filter { it.state == "running" }))
    PrismDownloads.recover(this)
    if (lock == null) lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "xylen:dl").apply { acquire(6 * 3600_000L) }
    handler.removeCallbacks(tick); handler.postDelayed(tick, 500)
    return START_STICKY
  }
  override fun onDestroy() { handler.removeCallbacks(tick); lock?.let { if (it.isHeld) it.release() }; Downloads.save(); PrismDownloads.save() }
}
