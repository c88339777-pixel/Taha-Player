package ir.myplayer

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import org.json.JSONObject
import java.io.DataInputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocketFactory
import kotlin.concurrent.thread

private const val CLAP = "M 4 10 L 20 10 L 20 20 L 4 20 Z M 4 10 L 3 6 L 18 3 L 19 7 Z M 8 5 L 10 9 M 13 4 L 15 8"
private const val CHAT = "M 4 5 L 20 5 L 20 16 L 10 16 L 5 20 L 5 16 L 4 16 Z"
private const val CLOSE = "M 7 7 L 17 17 M 17 7 L 7 17"
private const val SEND = "M 4 4 L 21 12 L 4 20 L 7 12 Z M 7 12 L 13 12"
// reactions: heart, smile, surprise, thumb, star
private val REACTIONS = listOf(
  "M 12 20 L 3 11 L 3 7 L 7 4 L 12 8 L 17 4 L 21 7 L 21 11 Z",
  "M 4 4 L 20 4 L 20 20 L 4 20 Z M 8 9 L 8 10 M 16 9 L 16 10 M 7 14 L 10 17 L 14 17 L 17 14",
  "M 4 4 L 20 4 L 20 20 L 4 20 Z M 8 9 L 8 10 M 16 9 L 16 10 M 10 13 L 14 13 L 14 17 L 10 17 Z",
  "M 4 11 L 8 11 L 8 20 L 4 20 Z M 8 11 L 12 4 L 14 5 L 13 10 L 20 10 L 18 20 L 8 20",
  "M 12 3 L 15 9 L 21 10 L 16 14 L 18 21 L 12 17 L 6 21 L 8 14 L 3 10 L 9 9 Z")

// a tiny MQTT 3.1.1 client; messages are encrypted with a key made from the room code
class Room(code: String, private val onState: (Boolean) -> Unit, private val onMessage: (JSONObject) -> Unit) {
  private val hash = MessageDigest.getInstance("SHA-256").digest("xylen-cinema:$code".toByteArray())
  private val key = SecretKeySpec(MessageDigest.getInstance("SHA-256").digest(hash), "AES")
  private val topic = "xylen/" + hash.take(12).joinToString("") { "%02x".format(it) }
  private val writer = Executors.newSingleThreadScheduledExecutor()
  @Volatile private var out: OutputStream? = null
  @Volatile private var closed = false
  @Volatile private var socket: java.net.Socket? = null

  init {
    thread { while (!closed) { runCatching { listen() }; out = null; if (!closed) { onState(false); Thread.sleep(3000) } } }
    writer.scheduleWithFixedDelay({ write(0xC0, ByteArray(0)) }, 30, 30, java.util.concurrent.TimeUnit.SECONDS)
  }

  private fun str(s: String) = s.toByteArray().let { byteArrayOf((it.size shr 8).toByte(), it.size.toByte()) + it }

  private fun write(type: Int, body: ByteArray) {
    val o = out ?: return
    var n = body.size
    val head = mutableListOf(type.toByte())
    do { var b = n % 128; n /= 128; if (n > 0) b = b or 128; head.add(b.toByte()) } while (n > 0)
    runCatching { o.write(head.toByteArray() + body); o.flush() }
  }

  private fun listen() {
    val s = SSLSocketFactory.getDefault().createSocket("broker.emqx.io", 8883)
    socket = s
    s.soTimeout = 70000
    val input = DataInputStream(s.getInputStream())
    out = s.getOutputStream()
    val client = "xy" + UUID.randomUUID().toString().take(12)
    writer.execute {
      write(0x10, str("MQTT") + byteArrayOf(4, 2, 0, 60) + str(client))
      write(0x82, byteArrayOf(0, 1) + str(topic) + byteArrayOf(0))
    }
    while (!closed) {
      val type = input.readUnsignedByte()
      var length = 0
      var shift = 0
      do { val b = input.readUnsignedByte(); length = length or ((b and 127) shl shift); shift += 7 } while (b and 128 != 0 && shift < 28)
      check(length in 0..65536)
      val body = ByteArray(length)
      input.readFully(body)
      if (type shr 4 == 9) onState(true)
      if (type shr 4 != 3) continue
      val start = 2 + ((body[0].toInt() and 255) shl 8) + (body[1].toInt() and 255)
      runCatching {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, body, start, 12))
        onMessage(JSONObject(String(c.doFinal(body, start + 12, body.size - start - 12))))
      }
    }
  }

  fun send(o: JSONObject) {
    if (writer.isShutdown) return
    writer.execute {
      val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
      val c = Cipher.getInstance("AES/GCM/NoPadding")
      c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
      write(0x30, str(topic) + iv + c.doFinal(o.toString().toByteArray()))
    }
  }

  fun close() {
    writer.execute { closed = true; runCatching { socket?.close() } }
    writer.shutdown()
  }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class CinemaActivity : Activity() {
  private var room: Room? = null
  private var player: ExoPlayer? = null
  private val me = UUID.randomUUID().toString().take(8)
  private var nick = ""
  private var code = ""
  private var wantPlay = false
  private var wantPos = 0L
  private val people = linkedMapOf<String, String>()
  private val handler = Handler(Looper.getMainLooper())
  private lateinit var seats: TextView
  private lateinit var chat: LinearLayout
  private lateinit var scroll: ScrollView
  private lateinit var root: FrameLayout
  private lateinit var controls: FrameLayout
  private lateinit var panel: LinearLayout
  private val hide = Runnable { controls.visibility = View.GONE }

  private fun glass(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(22).toFloat() }
  private fun white(s: String, sp: Float) = label(s, sp).apply { setTextColor(Color.WHITE); setPadding(dp(10), dp(6), dp(10), dp(6)) }
  private fun pill(s: String, f: () -> Unit) = label(s, 16f).apply {
    gravity = Gravity.CENTER; setTextColor(ACCENT); setTypeface(null, Typeface.BOLD); setPadding(dp(16), dp(13), dp(16), dp(13))
    background = glass((ACCENT and 0xFFFFFF) or (0x2A shl 24)); setOnClickListener { f() }
  }
  private fun icon(path: String, f: () -> Unit) = ImageView(this).apply {
    setImageDrawable(Icon(path).tint(ACCENT)); setPadding(dp(11), dp(11), dp(11), dp(11)); setOnClickListener { f() }
  }
  private fun space(top: Int = 10) = LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), dp(top), dp(16), 0) }

  override fun onCreate(b: Bundle?) {
    applyLook()
    super.onCreate(b)
    loadSkin()
    val prefs = getSharedPreferences("p", 0)
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL }
    val name = field(prefs.getString("nick", "") ?: "", tr("اسم تو", "Your name"))
    val roomCode = field("", tr("کد اتاق", "Room code"))
    fun go(c: String) {
      nick = name.text.toString().trim().ifEmpty { tr("مهمان", "Guest") }
      code = c
      prefs.edit().putString("nick", nick).apply()
      startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("video/*").addCategory(Intent.CATEGORY_OPENABLE), 1)
    }
    box.addView(ImageView(this).apply { setImageDrawable(Icon(CLAP).tint(ACCENT)) }, LinearLayout.LayoutParams(dp(56), dp(56)).apply { gravity = Gravity.CENTER_HORIZONTAL })
    box.addView(label(tr("سینما", "Cinema"), 30f).apply { setTypeface(null, Typeface.BOLD); gravity = Gravity.CENTER }, space())
    box.addView(label(tr("هر نفر همان فیلم را از گوشی خودش انتخاب می‌کند", "Everyone picks the same film on their own phone"), 13f).apply { gravity = Gravity.CENTER; alpha = .75f }, space())
    box.addView(name, space(20))
    box.addView(pill(tr("ساخت اتاق", "Create a room")) {
      val letters = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
      val random = SecureRandom()
      go((1..8).map { letters[random.nextInt(letters.length)] }.joinToString(""))
    }, space(16))
    box.addView(roomCode, space(28))
    box.addView(pill(tr("ورود به اتاق", "Join")) {
      val c = roomCode.text.toString().trim().uppercase()
      if (c.length == 8) go(c) else Toast.makeText(this, tr("کد اتاق ۸ حرف است", "The code has 8 characters"), Toast.LENGTH_SHORT).show()
    }, space())
    setContentView(box)
  }

  override fun onActivityResult(request: Int, result: Int, data: Intent?) {
    val uri = data?.data ?: return
    if (request == 1 && player == null) enter(uri)
  }

  @Suppress("DEPRECATION")
  private fun fullScreen() {
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_FULLSCREEN)
    window.attributes = window.attributes.also {
      it.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }
    if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
    window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
  }

  override fun onWindowFocusChanged(focus: Boolean) { super.onWindowFocusChanged(focus); if (focus && player != null) fullScreen() }

  private fun show() {
    controls.visibility = View.VISIBLE
    handler.removeCallbacks(hide); handler.postDelayed(hide, 4000)
  }

  private fun time(ms: Long): String { val s = ms.coerceAtLeast(0) / 1000; return "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) }

  private fun closeChat() {
    panel.visibility = View.GONE
    getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(panel.windowToken, 0)
    fullScreen()
  }

  // the chat floats over the film: at the side when wide, at the top when tall so the keyboard does not cover it
  private fun toggleChat() {
    if (panel.visibility == View.VISIBLE) { closeChat(); return }
    val wide = root.width > root.height
    panel.layoutParams = FrameLayout.LayoutParams(if (wide) root.width * 2 / 5 else -1, if (wide) -1 else root.height / 2,
      if (wide) Gravity.RIGHT else Gravity.TOP).apply { setMargins(dp(10), dp(if (wide) 10 else 70), dp(10), dp(10)) }
    panel.visibility = View.VISIBLE
  }

  @Deprecated("back") override fun onBackPressed() {
    if (player != null && panel.visibility == View.VISIBLE) closeChat() else super.onBackPressed()
  }

  private fun enter(uri: Uri) {
    fullScreen()
    val renderers = DefaultRenderersFactory(this).setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
    val p = ExoPlayer.Builder(this, renderers).build()
    player = p
    root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); layoutDirection = View.LAYOUT_DIRECTION_LTR }
    root.addView(PlayerView(this).apply { this.player = p; useController = false }, FrameLayout.LayoutParams(-1, -1))
    // a tap on the film closes the chat first
    root.setOnClickListener {
      if (panel.visibility == View.VISIBLE) closeChat()
      else if (controls.visibility == View.VISIBLE) { controls.visibility = View.GONE }
      else { show() }
    }

    controls = FrameLayout(this)
    val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; background = glass(0x99000000.toInt()) }
    top.addView(icon("M 15 5 L 8 12 L 15 19") { finish() }, dp(48), dp(48))
    seats = white(tr("در حال اتصال…", "Connecting…"), 13f)
    top.addView(seats, LinearLayout.LayoutParams(0, -2, 1f))
    top.addView(white(code, 14f).apply {
      setTextColor(ACCENT)
      setOnClickListener { getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("code", code)) }
    })
    top.addView(icon(CHAT) { toggleChat() }, dp(48), dp(48))
    controls.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { setMargins(dp(12), dp(12), dp(12), 0) })

    val bottom = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; background = glass(0x99000000.toInt()) }
    val play = icon("M 8 5 L 19 12 L 8 19 Z") { if (p.playWhenReady) p.pause() else p.play(); show() }
    val now = white("0:00:00", 12f)
    val total = white("0:00:00", 12f)
    val seek = SeekBar(this).apply {
      max = 1000
      progressTintList = android.content.res.ColorStateList.valueOf(ACCENT)
      thumbTintList = android.content.res.ColorStateList.valueOf(ACCENT)
      setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(s: SeekBar, v: Int, user: Boolean) { if (user) show() }
        override fun onStartTrackingTouch(s: SeekBar) {}
        override fun onStopTrackingTouch(s: SeekBar) { if (p.duration > 0) p.seekTo(p.duration * s.progress / 1000) }
      })
    }
    bottom.addView(play, dp(52), dp(52))
    bottom.addView(now)
    bottom.addView(seek, LinearLayout.LayoutParams(0, -2, 1f))
    bottom.addView(total)
    controls.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(dp(12), 0, dp(12), dp(16)) })
    root.addView(controls)

    panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE; background = glass(0xCC10141A.toInt()); isClickable = true; setPadding(dp(8), dp(8), dp(8), dp(8)) }
    val faces = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    faces.addView(icon(CLOSE) { closeChat() }, dp(44), dp(44))
    faces.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
    REACTIONS.forEachIndexed { i, path -> faces.addView(icon(path) { send("e", "$i"); float("$i") }, dp(44), dp(44)) }
    chat = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    scroll = ScrollView(this).apply { addView(chat) }
    val message = field("", tr("پیام…", "Message…")).apply { setTextColor(Color.WHITE); setHintTextColor(0x99FFFFFF.toInt()) }
    val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    row.addView(message, LinearLayout.LayoutParams(0, -2, 1f))
    row.addView(icon(SEND) {
      val m = message.text.toString().trim().take(500)
      if (m.isNotEmpty()) { send("c", m); say(nick, m); message.setText("") }
    }, dp(48), dp(48))
    panel.addView(faces)
    panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    panel.addView(row)
    root.addView(panel)
    setContentView(root)
    show()

    val tick = object : Runnable {
      override fun run() {
        now.text = time(p.currentPosition)
        total.text = time(p.duration)
        if (p.duration > 0 && !seek.isPressed) seek.progress = (p.currentPosition * 1000 / p.duration).toInt()
        play.setImageDrawable(Icon(if (p.playWhenReady) "M 9 6 L 9 18 M 15 6 L 15 18" else "M 8 5 L 19 12 L 8 19 Z").tint(ACCENT))
        handler.postDelayed(this, 500)
      }
    }
    tick.run()
    p.setMediaItem(MediaItem.fromUri(uri))
    p.prepare()
    p.addListener(object : Player.Listener {
      override fun onVideoSizeChanged(s: VideoSize) {
        if (s.width > 0) requestedOrientation = if (s.width * s.pixelWidthHeightRatio >= s.height)
          ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        panel.visibility = View.GONE
      }
      override fun onPlayWhenReadyChanged(on: Boolean, reason: Int) {
        if (on == wantPlay) return
        wantPlay = on
        send("s")
      }
      override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
        if (reason != Player.DISCONTINUITY_REASON_SEEK || Math.abs(new.positionMs - wantPos) < 1500) return
        wantPos = new.positionMs
        send("s")
      }
    })
    room = Room(code, { ok -> runOnUiThread { if (ok) { seats.text = nick; send("hi") } else seats.text = tr("اتصال قطع شد…", "Reconnecting…") } },
      { o -> runOnUiThread { receive(o) } })
  }

  private fun send(type: String, message: String = "") {
    val p = player ?: return
    room?.send(JSONObject().put("t", type).put("id", me).put("n", nick).put("m", message)
      .put("p", p.playWhenReady).put("x", p.currentPosition).put("d", p.duration))
  }

  private fun receive(o: JSONObject) {
    val p = player ?: return
    val id = o.optString("id")
    if (id == me || isDestroyed) return
    val who = o.optString("n")
    val type = o.optString("t")
    if (type == "bye") { people.remove(id); say("", who + tr(" رفت", " left")) }
    else {
      if (people.put(id, who) == null) {
        say("", who + tr(" وارد سالن شد", " joined"))
        if (p.duration > 0 && o.optLong("d") > 0 && Math.abs(p.duration - o.optLong("d")) > 3000) say("", tr("هشدار: طول فیلم فرق دارد", "Warning: the films differ in length"))
        if (type != "hi") send("here")
      }
      when (type) {
        "hi" -> send("s")
        "c" -> say(who, o.optString("m"))
        "e" -> float(o.optString("m"))
        "s" -> {
          wantPlay = o.optBoolean("p")
          wantPos = o.optLong("x")
          if (Math.abs(p.currentPosition - wantPos) > 1500) p.seekTo(wantPos)
          p.playWhenReady = wantPlay
        }
      }
    }
    seats.text = (listOf(nick) + people.values).joinToString("  ·  ")
  }

  // a new message also shows briefly over the film while the chat is closed
  private fun say(who: String, m: String) {
    val text = if (who.isEmpty()) m else "$who: $m"
    val line = white(text, 14f).apply { background = glass(if (who == nick) (ACCENT and 0xFFFFFF) or (0x44 shl 24) else 0x22FFFFFF) }
    chat.addView(line, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })
    line.alpha = 0f; line.translationY = dp(18).toFloat()
    line.animate().alpha(1f).translationY(0f).setDuration(280)
    scroll.post { scroll.smoothScrollTo(0, chat.height) }
    if (panel.visibility != View.VISIBLE) {
      val bubble = white(text, 14f).apply { background = glass(0xBB000000.toInt()) }
      root.addView(bubble, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.LEFT).apply { leftMargin = dp(16); bottomMargin = dp(90) })
      bubble.animate().alpha(0f).setStartDelay(3500).setDuration(500).withEndAction { root.removeView(bubble) }
    }
  }

  private fun float(index: String) {
    val path = REACTIONS.getOrNull(index.toIntOrNull() ?: return) ?: return
    val face = ImageView(this).apply { setImageDrawable(Icon(path).tint(ACCENT)) }
    root.addView(face, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
    face.translationX = (-dp(120)..dp(120)).random().toFloat()
    face.animate().translationY(-dp(220).toFloat()).alpha(0f).setDuration(1600).withEndAction { root.removeView(face) }
  }

  override fun onStop() { super.onStop(); player?.pause() }
  override fun onDestroy() {
    send("bye")
    handler.removeCallbacksAndMessages(null)
    room?.close()
    player?.release()
    player = null
    super.onDestroy()
  }
}
