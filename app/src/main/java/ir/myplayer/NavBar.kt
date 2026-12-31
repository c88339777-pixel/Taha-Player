package ir.myplayer

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.OvershootInterpolator
import android.widget.*

// where the pill was on the previous screen, so it can slide from there
private var lastTab = 0

// the bottom bar that switches between the player, the downloads and the cinema
fun attachNav(a: Activity) {
  val tab = when (a) { is MainActivity -> 0; is DownloadsActivity -> 1; is CinemaActivity -> 2; else -> return }
  // no bar over a film that is playing in the cinema
  if (a is CinemaActivity && a.window.attributes.flags and WindowManager.LayoutParams.FLAG_FULLSCREEN != 0) return
  val screen = a.findViewById<FrameLayout>(android.R.id.content)
  screen.findViewWithTag<View>("nav")?.let { screen.removeView(it) }
  val page = screen.getChildAt(0) ?: return
  page.setPadding(page.paddingLeft, page.paddingTop, page.paddingRight, a.dp(84))
  val bar = FrameLayout(a).apply {
    this.tag = "nav"
    layoutDirection = View.LAYOUT_DIRECTION_LTR
    elevation = a.dp(10).toFloat()
    setPadding(a.dp(5), a.dp(5), a.dp(5), a.dp(5))
    background = GradientDrawable().apply { setColor(0xF2161A20.toInt()); cornerRadius = a.dp(36).toFloat(); setStroke(a.dp(1), 0x26FFFFFF) }
  }
  val pill = View(a).apply { background = GradientDrawable().apply { setColor((ACCENT and 0xFFFFFF) or (0x33 shl 24)); cornerRadius = a.dp(30).toFloat() } }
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
