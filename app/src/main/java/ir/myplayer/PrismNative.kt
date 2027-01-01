package ir.myplayer

import android.content.Context
import android.util.Log
import java.io.File

/**
 * Prism is compiled into Xylen as a native Android library.
 * No Termux, shell process, or local HTTP server is required.
 */
object PrismNative {
  private const val TAG = "XylenPrism"
  @Volatile var available: Boolean = false
    private set

  init {
    available = try {
      System.loadLibrary("xylen_prism")
      true
    } catch (e: Throwable) {
      Log.e(TAG, "Prism native library could not be loaded", e)
      false
    }
  }

  external fun nativeInit(context: Context): Boolean
  external fun nativeStart(url: String, directory: String, connections: Int): String
  external fun nativeProgress(id: String): String
  external fun nativeCheckpoint(id: String): String
  external fun nativePause(id: String): String
  external fun nativeResume(url: String, directory: String, resumeJson: String, connections: Int): String
  external fun nativeCancel(id: String, deleteFile: Boolean): Boolean
  external fun nativeSetConnections(id: String, count: Int): Boolean

  fun initialize(context: Context): Boolean {
    if (!available) return false
    return try {
      available = nativeInit(context.applicationContext)
      available
    } catch (e: Throwable) {
      Log.e(TAG, "Prism initialization failed", e)
      available = false
      false
    }
  }

  fun downloadDirectory(context: Context): File =
    File(context.getExternalFilesDir(null) ?: context.filesDir, "Prism").apply { mkdirs() }

  fun start(context: Context, url: String, connections: Int = 8): String {
    check(available) { "Prism is not available on this device" }
    val result = nativeStart(url, downloadDirectory(context).absolutePath, connections.coerceIn(1, 32))
    check(!result.startsWith("ERR:")) { result.removePrefix("ERR:") }
    return result
  }
}
