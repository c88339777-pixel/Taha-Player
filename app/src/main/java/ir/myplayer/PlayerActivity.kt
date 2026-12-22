package ir.myplayer

import android.app.*
import android.content.*
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.*
import android.widget.*
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.*
import java.io.File
import java.nio.charset.Charset

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlayerActivity : Activity() {
  private lateinit var player: ExoPlayer
  private lateinit var view: PlayerView
  private lateinit var uris: List<Uri>
  private val prefs by lazy { getSharedPreferences("p", 0) }
  private var locked = false

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    @Suppress("DEPRECATION")
    uris = intent.getParcelableArrayListExtra<Uri>("uris")!!
    player = ExoPlayer.Builder(this).setSeekBackIncrementMs(10000).setSeekForwardIncrementMs(10000).build()
    player.setAudioAttributes(AudioAttributes.DEFAULT, true)
    view = PlayerView(this); view.player = player; view.setShowSubtitleButton(true)

    val bar = LinearLayout(this)
    fun button(t: String, f: () -> Unit) = Button(this).also { it.text = t; it.setOnClickListener { f() }; bar.addView(it) }
    button("زیرنویس") { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*"), 3) }
    button("اندازه") { view.resizeMode = if (view.resizeMode == AspectRatioFrameLayout.RESIZE_MODE_FIT) AspectRatioFrameLayout.RESIZE_MODE_ZOOM else AspectRatioFrameLayout.RESIZE_MODE_FIT }
    button("پنجره") { enterPictureInPictureMode(PictureInPictureParams.Builder().build()) }
    val lock = Button(this).apply { text = "🔒" }
    lock.setOnClickListener { locked = !locked; lock.text = if (locked) "🔓" else "🔒"; view.useController = !locked; bar.visibility = if (locked) View.GONE else View.VISIBLE }
    view.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v ->
      lock.visibility = if (locked) View.VISIBLE else v; bar.visibility = if (locked) View.GONE else v })

    val root = FrameLayout(this)
    root.addView(view)
    root.addView(bar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
    root.addView(lock, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or Gravity.LEFT))
    setContentView(root)
    gestures(lock)

    player.addListener(object : Player.Listener {
      override fun onVideoSizeChanged(s: VideoSize) {
        if (s.width > 0 && !isInPictureInPictureMode) requestedOrientation =
          if (s.width * s.pixelWidthHeightRatio >= s.height) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
          else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
      }
      override fun onMediaItemTransition(m: MediaItem?, reason: Int) {
        val key = m?.mediaId ?: return
        prefs.edit().putString("last", key).apply()
        val pos = prefs.getLong(key, 0)
        if (pos > 0) player.seekTo(pos)
      }
    })
    player.setMediaItems(uris.map { MediaItem.Builder().setUri(it).setMediaId(it.toString()).build() }, intent.getIntExtra("i", 0), 0)
    player.prepare(); player.play()
  }

  private fun gestures(lock: View) {
    val audio = getSystemService(AudioManager::class.java)
    var acc = 0f
    val d = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
      override fun onDown(e: MotionEvent): Boolean { acc = 0f; return true }
      override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
        if (locked) lock.visibility = View.VISIBLE
        else if (view.isControllerFullyVisible) view.hideController() else view.showController()
        return true
      }
      override fun onDoubleTap(e: MotionEvent): Boolean {
        if (!locked) { if (e.x < view.width / 2) player.seekBack() else player.seekForward() }
        return true
      }
      override fun onScroll(a: MotionEvent?, b: MotionEvent, dx: Float, dy: Float): Boolean {
        if (locked || a == null) return true
        if (Math.abs(dx) > Math.abs(dy)) player.seekTo((player.currentPosition - dx * 100).toLong().coerceAtLeast(0))
        else {
          acc += dy
          if (Math.abs(acc) < 40) return true
          val up = acc > 0; acc = 0f
          if (a.x > view.width / 2) audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (up) 1 else -1, AudioManager.FLAG_SHOW_UI)
          else window.attributes = window.attributes.also {
            val now = if (it.screenBrightness < 0) 0.5f else it.screenBrightness
            it.screenBrightness = (now + if (up) 0.07f else -0.07f).coerceIn(0.02f, 1f)
          }
        }
        return true
      }
    })
    view.setOnTouchListener { _, e -> d.onTouchEvent(e) }
  }

  override fun onActivityResult(c: Int, r: Int, data: Intent?) {
    val u = data?.data ?: return
    val name = contentResolver.query(u, null, null, null, null)?.use {
      it.moveToFirst(); it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) } ?: ""
    val bytes = contentResolver.openInputStream(u)?.use { it.readBytes() } ?: return
    var text = String(bytes, Charsets.UTF_8)
    if (text.contains('\uFFFD')) text = String(bytes, Charset.forName("windows-1256"))
    val file = File(cacheDir, "sub").apply { writeText(text) }
    val mime = if (name.endsWith(".vtt", true)) MimeTypes.TEXT_VTT else if (name.endsWith(".ass", true)) MimeTypes.TEXT_SSA else MimeTypes.APPLICATION_SUBRIP
    val sub = MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(file)).setMimeType(mime).setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
    val i = player.currentMediaItemIndex
    val pos = player.currentPosition
    player.replaceMediaItem(i, player.getMediaItemAt(i).buildUpon().setSubtitleConfigurations(listOf(sub)).build())
    player.seekTo(i, pos)
  }

  private fun save() {
    val key = player.currentMediaItem?.mediaId ?: return
    val pos = player.currentPosition
    prefs.edit().putLong(key, if (pos < player.duration - 5000) pos else 0).apply()
  }
  override fun onPictureInPictureModeChanged(pip: Boolean, c: Configuration) { view.useController = !pip && !locked; if (pip) view.hideController() }
  override fun onStop() { super.onStop(); save(); player.pause() }
  override fun onDestroy() { super.onDestroy(); player.release() }
}
