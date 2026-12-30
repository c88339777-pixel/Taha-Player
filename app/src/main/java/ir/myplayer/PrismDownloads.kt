package ir.myplayer

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

class PrismTask(val url: String) {
  @Volatile var id = ""
  @Volatile var connections = 8
  @Volatile var name = "Prism download"
  @Volatile var state = "paused"
  @Volatile var downloaded = 0L
  @Volatile var total = -1L
  @Volatile var speed = 0L
  @Volatile var activeConnections = 0
  @Volatile var targetConnections = 0
  @Volatile var resumeJson = ""
  @Volatile var path = ""
  @Volatile var uri = ""
  @Volatile var mime = "application/octet-stream"
  @Volatile var error = ""
  @Volatile var lastCheckpoint = 0L
  @Volatile var checkpointing = false
  @Volatile var importing = false
  // the engine finished; only copying into the gallery may still be pending
  @Volatile var finished = false
}

object PrismDownloads {
  val list = CopyOnWriteArrayList<PrismTask>()
  private var loaded = false
  private lateinit var app: Context
  private val active = listOf("probing", "downloading", "finalizing", "merging", "running")

  @Synchronized fun load(context: Context) {
    app = context.applicationContext
    if (loaded) return
    loaded = true
    runCatching {
      val file = File(app.filesDir, "prism-downloads.json")
      if (!file.exists()) return
      val array = JSONArray(file.readText())
      for (i in 0 until array.length()) {
        val o = array.getJSONObject(i)
        list += PrismTask(o.optString("url")).apply {
          id = o.optString("id")
          connections = o.optInt("connections", 8).coerceIn(1, 32)
          name = o.optString("name", name)
          state = o.optString("state", "paused").let { if (it in active) "interrupted" else it }
          downloaded = o.optLong("downloaded")
          total = o.optLong("total", -1L)
          speed = 0
          resumeJson = o.optString("resumeJson")
          path = o.optString("path")
          uri = o.optString("uri")
          mime = o.optString("mime", mime)
          error = o.optString("error")
          finished = o.optBoolean("finished")
        }
      }
    }
  }

  @Synchronized fun save() {
    if (!::app.isInitialized) return
    val array = JSONArray()
    list.forEach { t ->
      array.put(JSONObject().put("url", t.url).put("id", t.id).put("name", t.name).put("connections", t.connections)
        .put("state", t.state).put("downloaded", t.downloaded).put("total", t.total)
        .put("resumeJson", t.resumeJson).put("path", t.path).put("uri", t.uri)
        .put("mime", t.mime).put("error", t.error).put("finished", t.finished))
    }
    runCatching {
      val target = File(app.filesDir, "prism-downloads.json")
      val temp = File(app.filesDir, "prism-downloads.tmp")
      temp.writeText(array.toString())
      temp.renameTo(target)
    }
  }

  fun add(context: Context, url: String, connections: Int = 8) {
    load(context)
    check(PrismNative.available) { "Prism is not available on this device" }
    val task = PrismTask(url)
    task.connections = connections.coerceIn(1, 32)
    task.id = PrismNative.start(app, url, task.connections)
    task.state = "probing"
    list.add(0, task)
    save()
    startService()
  }

  fun recover(context: Context) {
    load(context)
    if (!PrismNative.available) return
    var resumed = false
    list.filter { it.state == "interrupted" }.forEach { t ->
      runCatching { start(context, t); resumed = true }.onFailure { t.state = "error"; t.error = it.message ?: "Resume failed" }
    }
    list.filter { it.state == "importing" && it.path.isNotBlank() && it.uri.isBlank() }.forEach { importAsync(it) }
    if (resumed) startService()
    save()
  }

  fun start(context: Context, task: PrismTask) {
    load(context)
    if (task.state in active) return
    // a failed gallery copy is retried without downloading the file again
    if (task.finished && task.uri.isBlank() && task.path.isNotBlank() && File(task.path).isFile) {
      task.error = ""
      task.state = "importing"
      importAsync(task)
      startService()
      return
    }
    val id = if (task.resumeJson.isNotBlank()) {
      val result = PrismNative.nativeResume(task.url, PrismNative.downloadDirectory(app).absolutePath, task.resumeJson, task.connections)
      check(!result.startsWith("ERR:")) { result.removePrefix("ERR:") }
      result
    } else {
      PrismNative.start(app, task.url, task.connections)
    }
    // resumeJson is kept until the next checkpoint, so an early app kill does not lose progress
    task.id = id
    task.finished = false
    task.state = "probing"
    task.error = ""
    save()
    startService()
  }

  fun pause(task: PrismTask) {
    if (task.id.isBlank() || task.state !in active) return
    val result = PrismNative.nativePause(task.id)
    check(!result.startsWith("ERR:")) { result.removePrefix("ERR:") }
    task.state = "paused"
    if (result.isNotBlank()) task.resumeJson = result
    task.speed = 0
    task.activeConnections = 0
    save()
  }

  fun remove(task: PrismTask) {
    if (task.id.isNotBlank() && task.state !in listOf("completed", "done")) runCatching { PrismNative.nativeCancel(task.id, true) }
    if (task.uri.isNotBlank() && task.state !in listOf("completed", "done"))
      runCatching { app.contentResolver.delete(Uri.parse(task.uri), null, null) }
    if (task.path.isNotBlank() && task.state !in listOf("completed", "done")) runCatching { File(task.path).delete() }
    list.remove(task)
    save()
  }

  fun updateSnapshots(context: Context) {
    load(context)
    if (!PrismNative.available) return
    list.filter { it.id.isNotBlank() && it.state in active }.forEach { t ->
      runCatching {
        val raw = PrismNative.nativeProgress(t.id)
        if (raw.startsWith("ERR:")) throw IllegalStateException(raw.removePrefix("ERR:"))
        val o = JSONObject(raw)
        if (o.has("error") && !o.isNull("error")) throw IllegalStateException(o.optString("error"))
        t.state = o.optString("state", t.state)
        t.downloaded = o.optLong("downloaded")
        t.total = if (o.isNull("total")) -1L else o.optLong("total", -1L)
        t.speed = o.optLong("speed")
        t.activeConnections = o.optInt("active_connections")
        t.targetConnections = o.optInt("target_connections")
        if (!o.isNull("path")) t.path = o.optString("path")
        if (!o.isNull("file_name")) t.name = o.optString("file_name")
        val ext = t.name.substringAfterLast('.', "").lowercase()
        t.mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: t.mime
        when (t.state) {
          "completed" -> {
            t.finished = true
            t.state = "importing"
            if (t.uri.isBlank()) importAsync(t)
          }
          "failed" -> { t.error = "Prism download failed"; t.speed = 0 }
          "cancelled" -> { t.state = "paused"; t.speed = 0 }
        }
      }.onFailure {
        t.state = "error"; t.error = it.message ?: "Prism error"; t.speed = 0
      }
    }
    save()
  }

  @Synchronized private fun importAsync(task: PrismTask) {
    if (task.importing) return
    task.importing = true
    Thread { importCompleted(task) }.start()
  }

  private fun importCompleted(task: PrismTask) {
    var pending: Uri? = null
    try {
      val source = File(task.path)
      check(source.isFile) { "Downloaded file not found" }
      val video = task.mime.startsWith("video/")
      val collection = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Downloads.EXTERNAL_CONTENT_URI
      val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, task.name.ifBlank { source.name })
        put(MediaStore.MediaColumns.MIME_TYPE, task.mime)
        put(MediaStore.MediaColumns.RELATIVE_PATH, (if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_DOWNLOADS) + "/Xylen")
        put(MediaStore.MediaColumns.IS_PENDING, 1)
      }
      val created = app.contentResolver.insert(collection, values) ?: error("Could not add file to Downloads")
      pending = created
      app.contentResolver.openOutputStream(created, "w")!!.use { out -> source.inputStream().use { it.copyTo(out) } }
      app.contentResolver.update(created, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
      task.uri = created.toString()
      task.state = "done"
      task.speed = 0
      source.delete()
      task.path = ""
    } catch (e: Exception) {
      pending?.let { runCatching { app.contentResolver.delete(it, null, null) } }
      task.state = "error"
      task.error = e.message ?: "Could not import completed file"
    } finally {
      task.importing = false
      save()
    }
  }

  fun tick(context: Context) {
    updateSnapshots(context)
    val now = System.currentTimeMillis()
    list.filter { it.state in active && it.id.isNotBlank() && !it.checkpointing && now - it.lastCheckpoint > 5000 }.forEach { t ->
      t.checkpointing = true
      Thread {
        try {
          val saved = PrismNative.nativeCheckpoint(t.id)
          // a late checkpoint must not overwrite the newer state saved by pause
          if (t.state in active && !saved.startsWith("ERR:") && saved.isNotBlank()) t.resumeJson = saved
          t.lastCheckpoint = System.currentTimeMillis()
          save()
        } finally { t.checkpointing = false }
      }.start()
    }
  }

  fun hasRunning(): Boolean = list.any { it.state in active || it.state == "importing" }
  fun runningSpeed(): Long = list.filter { it.state in active }.sumOf { it.speed }
  fun runningName(): String = list.firstOrNull { it.state in active }?.name ?: "Prism"
  fun size(n: Long): String = Downloads.size(n)

  private fun startService() {
    if (!::app.isInitialized) return
    runCatching { app.startForegroundService(android.content.Intent(app, DownloadService::class.java)) }
  }
}
