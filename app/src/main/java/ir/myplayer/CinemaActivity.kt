package ir.myplayer

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.view.Gravity
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.*
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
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
  private lateinit var seats: TextView
  private lateinit var chat: LinearLayout
  private lateinit var scroll: ScrollView
  private lateinit var stage: FrameLayout
  private val gold = 0xFFFFC857.toInt()

  private fun px(n: Int) = (n * resources.displayMetrics.density).toInt()
  private fun round(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = px(22).toFloat() }
  private fun text(s: String, sp: Float) = TextView(this).apply { text = s; textSize = sp; setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(px(10), px(6), px(10), px(6)) }
  private fun key(s: String, f: () -> Unit) = text(s, 16f).apply { background = round(0x33FFC857); setPadding(px(16), px(12), px(16), px(12)); setOnClickListener { f() } }
  private fun input(h: String) = EditText(this).apply { hint = h; setSingleLine(); setTextColor(Color.WHITE); setHintTextColor(0x99FFFFFF.toInt()); background = round(0x22FFFFFF); setPadding(px(16), px(12), px(16), px(12)) }
  private fun page() = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xFF3A0A14.toInt(), 0xFF07070B.toInt()))
    fitsSystemWindows = true
  }
  private fun space(top: Int = 10) = LinearLayout.LayoutParams(-1, -2).apply { setMargins(px(12), px(top), px(12), 0) }

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    val prefs = getSharedPreferences("p", 0)
    val box = page().apply { gravity = Gravity.CENTER_VERTICAL }
    val name = input("اسم تو").apply { setText(prefs.getString("nick", "")) }
    val roomCode = input("کد اتاق (برای ورود)")
    fun go(c: String) {
      nick = name.text.toString().trim().ifEmpty { "مهمان" }
      code = c
      prefs.edit().putString("nick", nick).apply()
      startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("video/*").addCategory(Intent.CATEGORY_OPENABLE), 1)
    }
    box.addView(text("🎬 سینما زایلن", 30f).apply { setTextColor(gold) }, space())
    box.addView(text("هر نفر همان فایل فیلم را روی گوشی خودش انتخاب می‌کند", 13f), space())
    box.addView(name, space(20))
    box.addView(key("ساخت اتاق و انتخاب فیلم") {
      val letters = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
      val random = SecureRandom()
      go((1..8).map { letters[random.nextInt(letters.length)] }.joinToString(""))
    }, space(16))
    box.addView(roomCode, space(24))
    box.addView(key("ورود به اتاق") {
      val c = roomCode.text.toString().trim().uppercase()
      if (c.length == 8) go(c) else Toast.makeText(this, "کد اتاق ۸ حرف است", Toast.LENGTH_SHORT).show()
    }, space())
    setContentView(box)
  }

  override fun onActivityResult(request: Int, result: Int, data: Intent?) {
    val uri = data?.data ?: return
    if (request == 1 && player == null) enter(uri)
  }

  private fun enter(uri: Uri) {
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    val renderers = DefaultRenderersFactory(this).setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
    val p = ExoPlayer.Builder(this, renderers).build()
    player = p
    val box = page()
    stage = FrameLayout(this).apply { addView(PlayerView(this@CinemaActivity).apply { player = p }) }
    seats = text("در حال اتصال…", 13f)
    chat = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    scroll = ScrollView(this).apply { addView(chat) }
    val message = input("پیام…")
    box.addView(text("کد اتاق: $code  (برای کپی لمس کن)", 15f).apply {
      setTextColor(gold)
      setOnClickListener { getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("code", code)) }
    })
    box.addView(stage, LinearLayout.LayoutParams(-1, 0, 1.2f))
    box.addView(seats)
    val faces = LinearLayout(this).apply { gravity = Gravity.CENTER }
    listOf("😂", "😍", "😱", "👏", "🍿").forEach { e -> faces.addView(text(e, 24f).apply { setOnClickListener { send("e", e); float(e) } }) }
    box.addView(faces)
    box.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    val row = LinearLayout(this)
    row.addView(message, LinearLayout.LayoutParams(0, -2, 1f))
    row.addView(key("ارسال") {
      val m = message.text.toString().trim().take(500)
      if (m.isNotEmpty()) { send("c", m); say(nick, m); message.setText("") }
    })
    box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { setMargins(px(8), px(8), px(8), px(8)) })
    setContentView(box)
    p.setMediaItem(MediaItem.fromUri(uri))
    p.prepare()
    p.addListener(object : Player.Listener {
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
    room = Room(code, { ok -> runOnUiThread { if (ok) { seats.text = "🍿 $nick"; send("hi") } else seats.text = "اتصال قطع است؛ دوباره تلاش می‌شود…" } },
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
    if (type == "bye") { people.remove(id); say("", "$who رفت") }
    else {
      if (people.put(id, who) == null) {
        say("", "$who وارد سالن شد")
        if (p.duration > 0 && o.optLong("d") > 0 && Math.abs(p.duration - o.optLong("d")) > 3000) say("", "هشدار: طول فیلم $who فرق دارد")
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
    seats.text = (listOf(nick) + people.values).joinToString("   ") { "🍿 $it" }
  }

  private fun say(who: String, m: String) {
    val line = text(if (who.isEmpty()) m else "$who: $m", 14f).apply { background = round(if (who == nick) 0x44FFC857 else 0x22FFFFFF) }
    chat.addView(line, LinearLayout.LayoutParams(-2, -2).apply { setMargins(px(12), px(4), px(12), 0) })
    line.alpha = 0f
    line.translationY = px(18).toFloat()
    line.animate().alpha(1f).translationY(0f).setDuration(280).setInterpolator(OvershootInterpolator())
    scroll.post { scroll.smoothScrollTo(0, chat.height) }
  }

  private fun float(e: String) {
    val face = text(e.take(4), 36f)
    stage.addView(face, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
    face.translationX = (-px(120)..px(120)).random().toFloat()
    face.animate().translationY(-px(180).toFloat()).alpha(0f).setDuration(1600).withEndAction { stage.removeView(face) }
  }

  override fun onStop() { super.onStop(); player?.pause() }
  override fun onDestroy() {
    send("bye")
    room?.close()
    player?.release()
    player = null
    super.onDestroy()
  }
}
