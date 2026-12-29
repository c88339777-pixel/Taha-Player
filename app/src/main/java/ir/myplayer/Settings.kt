package ir.myplayer

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.*

val THEMES = intArrayOf(R.style.Dark, R.style.Black, R.style.Light, R.style.Purple, R.style.Phone)

// theme, player color, dark tint and reading direction, shared by the list and the settings page
fun Activity.applyLook() {
  val prefs = getSharedPreferences("p", 0)
  loadSkin()
  val theme = prefs.getInt("theme", 0)
  setTheme(THEMES[theme])
  actionBar?.hide()
  if (theme == 0) {
    // the dark theme leans toward the player color
    fun mix(a: Int, b: Int) = (a + (b - a) * .07f).toInt()
    val back = Color.rgb(mix(0x11, Color.red(ACCENT)), mix(0x15, Color.green(ACCENT)), mix(0x1C, Color.blue(ACCENT)))
    window.setBackgroundDrawable(ColorDrawable(back))
    window.statusBarColor = back
    window.navigationBarColor = back
  }
  window.decorView.layoutDirection = if (isFa) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
}

fun Activity.lookKey() = getSharedPreferences("p", 0).let { "${it.getInt("theme", 0)}|${it.getString("lang", "")}|${it.getInt("skin", 0)}" }

class SettingsActivity : Activity() {
  private val prefs by lazy { getSharedPreferences("p", 0) }
  private lateinit var page: LinearLayout
  private lateinit var scroll: ScrollView
  private lateinit var card: LinearLayout

  private fun text(s: String, sp: Float) = TextView(this).apply { text = s; textSize = sp; textAlignment = View.TEXT_ALIGNMENT_VIEW_START }

  override fun onCreate(b: Bundle?) {
    applyLook()
    super.onCreate(b)
    scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
    page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(10), dp(16), dp(28)) }
    scroll.addView(page)
    setContentView(scroll)
    build()
    val y = b?.getInt("y") ?: 0
    if (b != null) scroll.post { scroll.scrollTo(0, y) } else for (i in 0 until page.childCount) page.getChildAt(i).apply {
      alpha = 0f; translationY = dp(24).toFloat()
      animate().alpha(1f).translationY(0f).setStartDelay(minOf(i, 8) * 35L).setDuration(260).setInterpolator(DecelerateInterpolator(1.8f))
    }
  }

  override fun onSaveInstanceState(b: Bundle) { super.onSaveInstanceState(b); b.putInt("y", scroll.scrollY) }
  @Suppress("DEPRECATION") override fun finish() { super.finish(); overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out) }

  private fun section(title: String) {
    page.addView(text(title, 13f).apply { setTextColor(ACCENT); setTypeface(null, Typeface.BOLD); setPaddingRelative(dp(8), dp(18), dp(8), dp(8)) })
    card = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL; setPadding(0, dp(4), 0, dp(4)); clipToOutline = true
      background = GradientDrawable().apply { setColor((ACCENT and 0xFFFFFF) or (0x14 shl 24)); cornerRadius = dp(20).toFloat() }
    }
    page.addView(card, -1, -2)
  }

  private fun row(title: String, value: String?, end: View?, f: () -> Unit): TextView {
    val row = LinearLayout(this).apply {
      gravity = Gravity.CENTER_VERTICAL; setPadding(dp(18), dp(12), dp(18), dp(12)); minimumHeight = dp(56)
      val out = android.util.TypedValue()
      theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
      setBackgroundResource(out.resourceId)
      setOnClickListener { f() }
    }
    val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    col.addView(text(title, 16f), -1, -2)
    val sub = text(value ?: "", 13f).apply { setTextColor(ACCENT); visibility = if (value == null) View.GONE else View.VISIBLE }
    col.addView(sub, -1, -2)
    row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
    end?.let { row.addView(it) }
    card.addView(row, -1, -2)
    return sub
  }

  private fun toggle(title: String, on: Boolean, set: (Boolean) -> Unit) {
    val s = Switch(this).apply {
      isChecked = on
      val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
      thumbTintList = ColorStateList(states, intArrayOf(ACCENT, 0xFFB8BEC8.toInt()))
      trackTintList = ColorStateList(states, intArrayOf((ACCENT and 0xFFFFFF) or (0x88 shl 24), 0x66808C99))
      setOnCheckedChangeListener { _, c -> set(c) }
    }
    row(title, null, s) { s.toggle() }
  }

  private fun flag(title: String, key: String, def: Boolean = false) = toggle(title, prefs.getBoolean(key, def)) { prefs.edit().putBoolean(key, it).apply() }

  private fun choice(title: String, names: List<String>, current: () -> Int, set: (Int) -> Unit) {
    var sub: TextView? = null
    sub = row(title, names[current().coerceIn(0, names.lastIndex)], null) {
      options(title, names, checked = current()) { i -> set(i); sub?.text = names[i] }
    }
  }

  private fun number(title: String, key: String, names: List<String>, def: Int = 0) =
    choice(title, names, { prefs.getInt(key, def) }) { prefs.edit().putInt(key, it).apply() }

  private fun slider(title: String, max: Int, now: Int, set: (Int) -> Unit) {
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(8), dp(18), dp(4)) }
    val label = text("$title  $now٪", 14f)
    box.addView(label, -1, -2)
    box.addView(SeekBar(this).apply {
      this.max = max; progress = now
      progressTintList = ColorStateList.valueOf(ACCENT); thumbTintList = progressTintList
      setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { label.text = "$title  $p٪"; if (user) set(p) }
        override fun onStartTrackingTouch(s: SeekBar) {}
        override fun onStopTrackingTouch(s: SeekBar) {}
      })
    }, -1, dp(40))
    card.addView(box, -1, -2)
  }

  private fun build() {
    val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    head.addView(ImageView(this).apply {
      setImageDrawable(Icon(if (isFa) "M 9 5 L 16 12 L 9 19" else "M 15 5 L 8 12 L 15 19").tint(ACCENT))
      setPadding(dp(12), dp(12), dp(12), dp(12)); contentDescription = tr("بازگشت", "Back"); setOnClickListener { finish() }
    }, dp(48), dp(48))
    head.addView(text(tr("تنظیمات", "Settings"), 26f).apply { setTypeface(null, Typeface.BOLD); setPaddingRelative(dp(8), 0, 0, 0) })
    page.addView(head)

    val views = listOf(tr("فهرست", "List"), tr("شبکه", "Grid"))
    section(tr("فهرست", "List"))
    choice(tr("نمای پوشه‌ها", "Folder view"), views, { if (prefs.getBoolean("folderGrid", false)) 1 else 0 }) { prefs.edit().putBoolean("folderGrid", it == 1).apply() }
    choice(tr("نمای ویدیوها", "Video view"), views, { if (prefs.getBoolean("grid", true)) 1 else 0 }) { prefs.edit().putBoolean("grid", it == 1).apply() }
    choice(tr("مرتب‌سازی", "Sort by"), listOf(tr("تاریخ", "Date"), tr("نام", "Name")), { if (prefs.getBoolean("byName", false)) 1 else 0 }) { prefs.edit().putBoolean("byName", it == 1).apply() }

    section(tr("ظاهر", "Appearance"))
    choice(tr("تم", "Theme"), listOf(tr("تیره", "Dark"), tr("مشکی", "Black"), tr("روشن", "Light"), tr("بنفش", "Purple"), tr("گوشی", "System")),
      { prefs.getInt("theme", 0) }) { prefs.edit().putInt("theme", it).apply(); recreate() }
    row(tr("رنگ پلیر", "Player color"), tr(skin.fa, skin.en), null) { pickSkin { recreate() } }
    flag(tr("لیکویید گلس", "Liquid glass"), "glass")
    slider(tr("میزان شیشه‌ای بودن", "Glass strength"), 100, prefs.getInt("glassAmount", 70)) { prefs.edit().putInt("glassAmount", it).apply() }

    section(tr("تصویر", "Picture"))
    var look: TextView? = null
    val custom = tr("دلخواه", "Custom")
    look = row(tr("حالت رنگ", "Color mode"), lookNames().getOrNull(colorLook()) ?: custom, null) {
      options(tr("حالت رنگ", "Color mode"), lookNames(), checked = colorLook()) { setColorLook(it); look?.text = lookNames()[it] }
    }

    section(tr("پخش‌کننده", "Player"))
    number(tr("موتور پخش", "Engine"), "engine", listOf("Exo", "VLC", "MPV"))
    flag(tr("پخش در پس‌زمینه", "Background play"), "bg")
    val steps = listOf(5, 10, 15, 30, 60)
    choice(tr("پرش با دو ضربه", "Double-tap seek"), steps.map { "$it " + tr("ثانیه", "s") }, { steps.indexOf(prefs.getInt("step", 10)) }) { prefs.edit().putInt("step", steps[it]).apply() }
    flag(tr("به خاطر سپردن صدا و زیرنویس هر فیلم", "Remember audio and subtitle per film"), "keepTracks", true)
    flag(tr("آمار زنده", "Live stats"), "stats")

    section(tr("دیکودر", "Decoder"))
    number("Exo", "decoder", listOf(tr("خودکار (HW+)", "Auto (HW+)"), tr("فقط سخت‌افزاری (HW)", "Hardware (HW)"), tr("نرم‌افزاری (SW)", "Software (SW)")))
    choice("VLC", listOf(tr("سخت‌افزاری", "Hardware"), tr("نرم‌افزاری", "Software")), { if (prefs.getBoolean("vlcHw", true)) 0 else 1 }) { prefs.edit().putBoolean("vlcHw", it == 0).apply() }
    number("MPV", "mpvDecoder", listOf(tr("خودکار (HW+)", "Auto (HW+)"), tr("سخت‌افزاری با کپی (HW)", "Hardware copy (HW)"), tr("نرم‌افزاری (SW)", "Software (SW)")))

    section(tr("صدا", "Audio"))
    flag(tr("تنظیم صدا با هوش مصنوعی (Exo)", "AI sound (Exo)"), "enAi")
    toggle(tr("صدای هوشمند خودکار", "Smart audio"), prefs.getBoolean("enSmart", false)) { prefs.edit().putBoolean("enSmart", it).putBoolean("enAlt", it).apply() }
    flag(tr("بهبود صدا", "Enhance audio"), "enAudio")

    section(tr("زیرنویس", "Subtitle"))
    slider(tr("اندازه", "Size"), 300, Math.round(prefs.getFloat("subSize", 0.053f) / 0.053f * 100)) { prefs.edit().putFloat("subSize", it.coerceAtLeast(20) / 100f * 0.053f).apply() }
    slider(tr("ارتفاع", "Position"), 90, Math.round(prefs.getFloat("subBottom", 0.08f) * 100)) { prefs.edit().putFloat("subBottom", it / 100f).apply() }
    number(tr("رنگ", "Color"), "subColor", listOf(tr("سفید", "White"), tr("زرد", "Yellow"), tr("آبی", "Cyan")))
    flag(tr("پس‌زمینه", "Background"), "subBack")

    section(tr("باتری", "Battery"))
    flag(tr("صرفه‌جویی حداکثری (۶۰ هرتز، بدون گلس)", "Maximum saver (60 Hz, no glass)"), "powerMax")

    section(tr("عمومی", "General"))
    row(tr("آپدیت برنامه", "Update the app"), tr("نسخه‌ی ${versionName()}", "Version ${versionName()}"), null) { checkUpdate() }
    row(tr("گزارش آخرین خطا", "Last error report"), null, null) { showCrash() }
    choice(tr("زبان", "Language"), listOf("فارسی", "English"), { if (isFa) 0 else 1 }) { prefs.edit().putString("lang", if (it == 0) "fa" else "en").apply(); recreate() }
  }
}
