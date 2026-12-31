package ir.myplayer

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.*

// where the pill was on the previous screen, so it can slide from there
private var lastTab = 0

private fun Activity.card(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

// the animation speed row, placed under the Appearance card of the settings page
private fun addSpeedRow(a: Activity) {
  val page = (a.findViewById<FrameLayout>(android.R.id.content).getChildAt(0) as? ScrollView)?.getChildAt(0) as? LinearLayout ?: return
  if (page.findViewWithTag<View>("speed") != null) return
  with(a) {
    val prefs = getSharedPreferences("p", 0)
    val title = tr("سرعت انیمیشن", "Animation speed")
    val names = listOf(tr("آرام", "Relax"), tr("متعادل", "Balance"), tr("سریع", "Fast"))
    fun now() = prefs.getInt("anim", 1).coerceIn(0, 2)
    val row = label("$title:  ${names[now()]}", 16f).apply {
      tag = "speed"; textAlignment = View.TEXT_ALIGNMENT_VIEW_START
      setPadding(dp(18), dp(16), dp(18), dp(16))
      background = card((ACCENT and 0xFFFFFF) or (0x14 shl 24), 20)
    }
    row.setOnClickListener {
      options(title, names, checked = now()) { i -> prefs.edit().putInt("anim", i).apply(); row.text = "$title:  ${names[i]}" }
    }
    val heading = tr("ظاهر", "Appearance")
    val at = (0 until page.childCount).firstOrNull { (page.getChildAt(it) as? TextView)?.text?.toString() == heading }
    page.addView(row, if (at == null) page.childCount else at + 2, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
  }
}

private fun playLink(a: Activity) {
  with(a) {
    val prefs = getSharedPreferences("p", 0)
    val input = field(prefs.getString("lastUrl", "") ?: "", "https://…/film.mp4").apply {
      textDirection = View.TEXT_DIRECTION_LTR
      inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
      selectAll()
    }
    sheet(tr("پخش لینک", "Play a link")) { box, d ->
      box.addView(input, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(8), 0, dp(8), 0) })
      actions(box, d, tr("پخش", "Play") to {
        val address = input.text.toString().trim()
        val uri = Uri.parse(address)
        if (uri.scheme?.lowercase() in listOf("http", "https", "rtsp", "rtmp")) {
          prefs.edit().putString("lastUrl", address).apply()
          startActivity(Intent(a, PlayerActivity::class.java).putParcelableArrayListExtra("uris", arrayListOf(uri)).putExtra("i", 0))
        } else Toast.makeText(a, tr("آدرس درست نیست", "That is not a valid address"), Toast.LENGTH_LONG).show()
      }, tr("انصراف", "Cancel") to {})
    }
  }
}

// the bottom bar that switches between the player, the downloads and the cinema
fun attachNav(a: Activity) {
  if (a is SettingsActivity) { addSpeedRow(a); return }
  val tab = when (a) { is MainActivity -> 0; is DownloadsActivity -> 1; is CinemaActivity -> 2; else -> return }
  // no bar over a film that is playing in the cinema
  if (a is CinemaActivity && a.window.attributes.flags and WindowManager.LayoutParams.FLAG_FULLSCREEN != 0) return
  val screen = a.findViewById<FrameLayout>(android.R.id.content)
  screen.findViewWithTag<View>("nav")?.let { screen.removeView(it) }
  screen.findViewWithTag<View>("link")?.let { screen.removeView(it) }
  val page = screen.getChildAt(0) ?: return
  // the + button is gone: its choices live in the bar, the downloads page and the settings
  if (tab == 0) {
    val found = ArrayList<View>()
    page.findViewsWithText(found, a.tr("باز کردن", "Open"), View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
    found.forEach { (it.parent as? ViewGroup)?.removeView(it) }
  }
  page.setPadding(page.paddingLeft, page.paddingTop, page.paddingRight, a.dp(if (tab == 1) 146 else 84))
  if (tab == 1) {
    val link = a.label(a.tr("پخش لینک", "Play a link"), 16f).apply {
      this.tag = "link"; gravity = Gravity.CENTER; textAlignment = View.TEXT_ALIGNMENT_CENTER
      setTextColor(ACCENT); setTypeface(null, Typeface.BOLD); elevation = a.dp(6).toFloat()
      background = a.card((ACCENT and 0xFFFFFF) or (0x33 shl 24), 20)
      setOnClickListener { playLink(a) }
    }
    screen.addView(link, FrameLayout.LayoutParams(-1, a.dp(52), Gravity.BOTTOM).apply { setMargins(a.dp(16), 0, a.dp(16), a.dp(86)) })
  }
  val bar = FrameLayout(a).apply {
    this.tag = "nav"
    layoutDirection = View.LAYOUT_DIRECTION_LTR
    elevation = a.dp(10).toFloat()
    setPadding(a.dp(5), a.dp(5), a.dp(5), a.dp(5))
    background = a.card(0xF2161A20.toInt(), 36).apply { setStroke(a.dp(1), 0x26FFFFFF) }
  }
  val pill = View(a).apply { background = a.card((ACCENT and 0xFFFFFF) or (0x33 shl 24), 30) }
  bar.addView(pill, FrameLayout.LayoutParams(0, -1))
  val row = LinearLayout(a)
  val items = listOf(
    a.tr("پلیر", "Player") to "M 7 5 L 19 12 L 7 19 Z",
    a.tr("دانلود", "Downloads") to "M 12 4 L 12 16 M 7 11 L 12 16 L 17 11 M 5 20 L 19 20",
    a.tr("سینما", "Cinema") to "M 4 10 L 20 10 L 20 20 L 4 20 Z M 4 10 L 3 6 L 18 3 L 19 7 Z M 8 5 L 10 9 M 13 4 L 15 8")
  items.forEachIndexed { i, item ->
    val color = if (i == tab) ACCENT else Color.WHITE
    val cell = LinearLayout(a).apply {
      orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; isFocusable = true
      setOnClickListener { if (i != tab) switchTab(a, i) }
    }
    cell.addView(ImageView(a).apply { setImageDrawable(Icon(item.second).tint(color)) }, LinearLayout.LayoutParams(a.dp(24), a.dp(24)).apply { gravity = Gravity.CENTER_HORIZONTAL })
    val name = a.label(item.first, 12f).apply {
      setTextColor(color); setPadding(0, a.dp(2), 0, 0); maxLines = 1
      textAlignment = View.TEXT_ALIGNMENT_CENTER; gravity = Gravity.CENTER_HORIZONTAL
    }
    cell.addView(name, LinearLayout.LayoutParams(-1, -2))
    row.addView(cell, LinearLayout.LayoutParams(0, -1, 1f))
  }
  bar.addView(row, FrameLayout.LayoutParams(-1, -1))
  screen.addView(bar, FrameLayout.LayoutParams(-1, a.dp(68), Gravity.BOTTOM).apply { setMargins(a.dp(16), 0, a.dp(16), a.dp(10)) })
  val from = lastTab
  lastTab = tab
  bar.post {
    val width = (bar.width - a.dp(10)) / 3
    pill.layoutParams = FrameLayout.LayoutParams(width, -1)
    pill.translationX = (width * from).toFloat()
    val time = longArrayOf(700, 500, 320)[a.getSharedPreferences("p", 0).getInt("anim", 1).coerceIn(0, 2)]
    pill.animate().translationX((width * tab).toFloat()).setDuration(time).setInterpolator(OvershootInterpolator(.9f))
  }
}

@Suppress("DEPRECATION")
private fun switchTab(a: Activity, i: Int) {
  val target = when (i) { 0 -> MainActivity::class.java; 1 -> DownloadsActivity::class.java; else -> CinemaActivity::class.java }
  val intent = Intent(a, target)
  if (i == 0) intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
  a.startActivity(intent)
  if (a !is MainActivity) a.finish()
  a.overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
}
