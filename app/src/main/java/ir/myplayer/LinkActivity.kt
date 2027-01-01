package ir.myplayer

import android.app.Activity
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.*

// the page for playing a network address, with the ones played before
class LinkActivity : Activity() {
  private lateinit var input: EditText
  private lateinit var recent: LinearLayout

  override fun onCreate(b: Bundle?) {
    applyLook()
    super.onCreate(b)
    val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(10), dp(16), dp(28)) }
    page.addView(label(tr("پخش لینک", "Play a link"), 26f).apply { setTypeface(null, Typeface.BOLD); setPadding(dp(8), dp(8), dp(8), dp(16)) })
    input = field(getSharedPreferences("p", 0).getString("lastUrl", "") ?: "", "https://…/film.mp4").apply {
      textDirection = View.TEXT_DIRECTION_LTR
      inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
    }
    page.addView(input, LinearLayout.LayoutParams(-1, -2))
    val row = LinearLayout(this)
    row.addView(pill(tr("چسباندن", "Paste"), false) {
      val clip = getSystemService(ClipboardManager::class.java).primaryClip
      if (clip != null && clip.itemCount > 0) input.setText(clip.getItemAt(0).coerceToText(this).toString().trim())
    }, LinearLayout.LayoutParams(0, dp(52), 1f).apply { setMargins(0, 0, dp(6), 0) })
    row.addView(pill(tr("پخش", "Play"), true) { play(input.text.toString().trim()) }, LinearLayout.LayoutParams(0, dp(52), 2f).apply { setMargins(dp(6), 0, 0, 0) })
    page.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
    page.addView(pill(tr("هماهنگ‌سازی زیرنویس", "Subtitle sync"), false) { startActivity(Intent(this, SubSyncActivity::class.java)) },
      LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(12) })
    recent = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    page.addView(recent, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })
    setContentView(ScrollView(this).apply { addView(page) })
  }

  override fun onResume() { super.onResume(); showRecent() }

  private fun links() = (getSharedPreferences("p", 0).getString("links", "") ?: "").split("\n").filter { it.isNotBlank() }

  private fun save(list: List<String>) = getSharedPreferences("p", 0).edit().putString("links", list.joinToString("\n")).apply()

  private fun pill(text: String, filled: Boolean, f: () -> Unit) = label(text, 16f).apply {
    gravity = Gravity.CENTER; textAlignment = View.TEXT_ALIGNMENT_GRAVITY
    setTypeface(null, Typeface.BOLD)
    setTextColor(if (filled) 0xFF050806.toInt() else ACCENT)
    background = GradientDrawable().apply { setColor(if (filled) ACCENT else (ACCENT and 0xFFFFFF) or (0x22 shl 24)); cornerRadius = dp(18).toFloat() }
    isFocusable = true
    setOnClickListener { f() }
  }

  private fun play(address: String) {
    val uri = Uri.parse(address)
    if (uri.scheme?.lowercase() !in listOf("http", "https", "rtsp", "rtmp")) {
      Toast.makeText(this, tr("آدرس درست نیست", "That is not a valid address"), Toast.LENGTH_LONG).show()
      return
    }
    getSharedPreferences("p", 0).edit().putString("lastUrl", address).apply()
    save((listOf(address) + links().filter { it != address }).take(20))
    startActivity(Intent(this, PlayerActivity::class.java).putParcelableArrayListExtra("uris", arrayListOf(uri)).putExtra("i", 0))
  }

  private fun showRecent() {
    recent.removeAllViews()
    val list = links()
    if (list.isEmpty()) return
    recent.addView(label(tr("لینک‌های اخیر (برای حذف نگه دارید)", "Recent links (hold to remove)"), 14f).apply { alpha = .6f; setPadding(dp(8), 0, dp(8), 0) })
    list.forEach { address ->
      val item = label(address, 14f).apply {
        textDirection = View.TEXT_DIRECTION_LTR; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        setPadding(dp(16), dp(14), dp(16), dp(14))
        background = GradientDrawable().apply { setColor((ACCENT and 0xFFFFFF) or (0x14 shl 24)); cornerRadius = dp(18).toFloat() }
        isFocusable = true
        setOnClickListener { play(address) }
        setOnLongClickListener { save(links().filter { it != address }); showRecent(); true }
      }
      recent.addView(item, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }
  }
}
