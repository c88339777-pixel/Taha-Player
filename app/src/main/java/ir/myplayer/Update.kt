package ir.myplayer

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

private const val LATEST = "https://api.github.com/repos/c88339777-pixel/Taha-Player/releases/latest"

fun Activity.versionName(): String = packageManager.getPackageInfo(packageName, 0).versionName ?: ""

private fun newer(a: String, b: String): Boolean {
  val x = a.split('.').map { it.toIntOrNull() ?: 0 }
  val y = b.split('.').map { it.toIntOrNull() ?: 0 }
  for (i in 0 until maxOf(x.size, y.size)) {
    val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
    if (d != 0) return d > 0
  }
  return false
}

// asks the release page for the newest version and downloads the file that suits this device
fun Activity.checkUpdate() {
  fun say(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
  say(tr("در حال بررسی…", "Checking…"))
  Thread {
    val found = runCatching {
      val c = URL(LATEST).openConnection() as HttpURLConnection
      c.connectTimeout = 15000; c.readTimeout = 15000
      c.setRequestProperty("User-Agent", "XylenPlayer")
      val json = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
      val version = json.getString("tag_name").removePrefix("v")
      val arm = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"
      val assets = json.getJSONArray("assets")
      val address = (0 until assets.length()).map { assets.getJSONObject(it) }
        .first { it.getString("name").let { n -> n.endsWith(".apk") && n.endsWith("-arm64.apk") == arm } }
        .getString("browser_download_url")
      version to address
    }.getOrNull()
    runOnUiThread {
      if (isFinishing) return@runOnUiThread
      if (found == null) { say(tr("بررسی نشد؛ اینترنت را ببین", "Could not check; see your connection")); return@runOnUiThread }
      val (version, address) = found
      if (!newer(version, versionName())) { say(tr("نسخه‌ی جدیدی نیست", "There is no new version")); return@runOnUiThread }
      sheet(tr("نسخه‌ی $version آماده است", "Version $version is ready")) { box, d ->
        box.addView(label(tr("بعد از دانلود، دکمه‌ی ▶ را بزن تا نصب شود", "When the download ends, press ▶ to install"), 14f).apply { setPadding(dp(16), 0, dp(16), 0) })
        actions(box, d, tr("دانلود", "Download") to { startActivity(Intent(this, DownloadsActivity::class.java).putExtra("add", address)) }, tr("بعداً", "Later") to {})
      }
    }
  }.start()
}
