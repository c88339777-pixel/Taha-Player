package ir.myplayer

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import java.io.File

// keeps the text of a crash so it can be sent on the next start
class App : Application() {
  override fun onCreate() {
    super.onCreate()
    // Initialize Prism's Android TLS verifier and embedded Rust engine.
    PrismNative.initialize(this)
    val before = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { t, e ->
      runCatching { File(filesDir, "crash.txt").writeText(header() + e.stackTraceToString().take(12000)) }
      before?.uncaughtException(t, e)
    }
    registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
      override fun onActivityResumed(a: Activity) {
        attachNav(a)
        if (a is PlayerActivity) a.window.decorView.postDelayed({ fastestScreen(a) }, 2000)
      }
      override fun onActivityCreated(a: Activity, b: Bundle?) {}
      override fun onActivityStarted(a: Activity) {}
      override fun onActivityPaused(a: Activity) {}
      override fun onActivityStopped(a: Activity) {}
      override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
      override fun onActivityDestroyed(a: Activity) {}
    })
  }
}

// trial: run the screen at its highest rate while a film plays, so 60 fps frames are not held unevenly at 60 Hz
@Suppress("DEPRECATION")
private fun fastestScreen(a: Activity) {
  if (a.isDestroyed) return
  val screen = a.windowManager.defaultDisplay
  val now = screen.mode
  val best = screen.supportedModes
    .filter { it.physicalWidth == now.physicalWidth && it.physicalHeight == now.physicalHeight }
    .maxByOrNull { it.refreshRate } ?: return
  a.window.attributes = a.window.attributes.also { it.preferredDisplayModeId = best.modeId }
}

fun Application.header() = "Xylen ${packageManager.getPackageInfo(packageName, 0).versionName} · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}\n" +
  java.util.Date().toString() + "\n\n"

// a crash inside a player engine or a freeze is only known to the system
private fun Activity.noteExit() {
  if (Build.VERSION.SDK_INT < 30) return
  val prefs = getSharedPreferences("p", 0)
  val exit = runCatching { getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(packageName, 0, 5)
    .firstOrNull { it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || it.reason == ApplicationExitInfo.REASON_ANR } }.getOrNull() ?: return
  if (exit.timestamp <= prefs.getLong("exitSeen", 0)) return
  prefs.edit().putLong("exitSeen", exit.timestamp).apply()
  val kind = if (exit.reason == ApplicationExitInfo.REASON_ANR) "ANR" else "Native crash"
  File(filesDir, "crash.txt").writeText(application.header() + "$kind: ${exit.description}\n${java.util.Date(exit.timestamp)}")
}

// after a crash, offers the report once
fun Activity.offerCrash() {
  noteExit()
  val file = File(filesDir, "crash.txt")
  val prefs = getSharedPreferences("p", 0)
  if (!file.exists() || file.lastModified() <= prefs.getLong("crashSeen", 0)) return
  prefs.edit().putLong("crashSeen", file.lastModified()).apply()
  showCrash()
}

fun Activity.showCrash() {
  val file = File(filesDir, "crash.txt")
  if (!file.exists()) { Toast.makeText(this, tr("خطایی ثبت نشده است", "No error has been recorded"), Toast.LENGTH_SHORT).show(); return }
  val report = file.readText()
  sheet(tr("گزارش آخرین خطا", "Last error report")) { box, d ->
    box.addView(label(report.take(1500), 12f).apply { setPadding(dp(16), 0, dp(16), 0); textDirection = android.view.View.TEXT_DIRECTION_LTR })
    actions(box, d, tr("ارسال", "Send") to {
      startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report), null))
    }, tr("کپی", "Copy") to { getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Xylen", report)) },
      tr("بستن", "Close") to {})
  }
}
