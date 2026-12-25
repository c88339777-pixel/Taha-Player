package ir.myplayer

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.*
import android.widget.*

const val ACCENT = 0xFF00E676.toInt()
private const val DOOM_GLOW = 0xFF69F0AE.toInt()
private const val DOOM_DARK = 0xFF050806.toInt()
private const val DOOM_SURFACE = 0xF208120C.toInt()
private const val DOOM_BORDER = 0x4400E676.toInt()

// MX style panel on the right side of the video
class SidePanel(private val a: Activity, root: FrameLayout) {
  private fun dp(n: Int) = (n * a.resources.displayMetrics.density).toInt()
  private val list = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(24), dp(20)) }
  private val scroll = ScrollView(a).apply {
    addView(list); isClickable = true; visibility = View.GONE
    background = GradientDrawable(
      GradientDrawable.Orientation.LEFT_RIGHT,
      intArrayOf(0xA6050806.toInt(), DOOM_SURFACE, DOOM_SURFACE)
    )
  }
  val isOpen get() = scroll.visibility == View.VISIBLE

  init { root.addView(scroll, FrameLayout.LayoutParams(dp(360), -1, Gravity.END)) }

  fun open(title: String) {
    list.removeAllViews()
    val screen = a.resources.displayMetrics.widthPixels
    scroll.layoutParams = (scroll.layoutParams as FrameLayout.LayoutParams).apply { width = minOf(dp(360), screen * 85 / 100) }
    scroll.visibility = View.VISIBLE; scroll.scrollTo(0, 0)
    if (title.isNotEmpty()) list.addView(text(title, 22f).apply {
      typeface = android.graphics.Typeface.DEFAULT_BOLD
      setTextColor(DOOM_GLOW)
    })
  }
  fun close() { scroll.visibility = View.GONE }

  private fun text(t: String, sp: Float = 16f) = TextView(a).apply {
    text = t; textSize = sp; setTextColor(0xFFF0FDF4.toInt()); setPadding(0, dp(12), 0, dp(12))
  }
  fun item(t: String, f: () -> Unit) = list.addView(text(t).apply { setOnClickListener { f() } })
  fun divider() = list.addView(View(a).apply { setBackgroundColor(DOOM_BORDER) }, LinearLayout.LayoutParams(-1, dp(1)).apply { setMargins(0, dp(8), 0, dp(8)) })

  private fun choice(b: CompoundButton, t: String, checked: Boolean, f: (Boolean) -> Unit) {
    b.text = t; b.textSize = 16f; b.setTextColor(0xFFF0FDF4.toInt()); b.isChecked = checked
    b.buttonTintList = ColorStateList.valueOf(ACCENT); b.setPadding(dp(10), dp(12), 0, dp(12))
    b.setOnClickListener { f(b.isChecked) }
    list.addView(b, LinearLayout.LayoutParams(-1, -2))
  }
  fun radio(t: String, checked: Boolean, f: () -> Unit) = choice(RadioButton(a), t, checked) { f() }
  fun check(t: String, checked: Boolean, f: (Boolean) -> Unit) = choice(CheckBox(a), t, checked, f)

  private fun pill(on: Boolean) = GradientDrawable().apply {
    setColor(if (on) ACCENT else 0x2600E676)
    cornerRadius = dp(14).toFloat()
    setStroke(dp(1), if (on) DOOM_GLOW else DOOM_BORDER)
  }

  // rounded choice buttons, a few per row
  fun chips(labels: List<String>, selected: Int, columns: Int = 3, f: (Int) -> Unit) {
    labels.chunked(columns).forEachIndexed { r, part ->
      val row = LinearLayout(a)
      for (c in 0 until columns) {
        val i = r * columns + c
        val v = text(part.getOrElse(c) { "" }, 14f).apply { gravity = Gravity.CENTER; maxLines = 1 }
        if (c < part.size) {
          v.background = pill(i == selected)
          if (i == selected) v.setTextColor(DOOM_DARK)
          v.setOnClickListener { f(i) }
        }
        row.addView(v, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
      }
      list.addView(row)
    }
  }

  // icon tiles for the main menu
  fun grid(tiles: List<Tile>, columns: Int = 3) {
    tiles.chunked(columns).forEach { part ->
      val row = LinearLayout(a)
      for (c in 0 until columns) {
        val t = part.getOrNull(c)
        val cell = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(2), dp(10), dp(2), dp(6)) }
        if (t != null) {
          val icon = View(a).apply {
            background = pill(t.on)
            foreground = android.graphics.drawable.InsetDrawable(
              Icon(t.icon).tint(if (t.on) DOOM_DARK else 0xFFF0FDF4.toInt()),
              dp(13)
            )
          }
          cell.addView(icon, LinearLayout.LayoutParams(dp(52), dp(52)))
          cell.addView(text(t.label, 12f).apply { gravity = Gravity.CENTER; setPadding(0, dp(6), 0, 0) })
          cell.setOnClickListener { t.run() }
        }
        row.addView(cell, LinearLayout.LayoutParams(0, -2, 1f))
      }
      list.addView(row)
    }
  }

  private fun tinted(s: SeekBar) = s.apply {
    progressTintList = ColorStateList.valueOf(ACCENT)
    progressBackgroundTintList = ColorStateList.valueOf(0x3300E676)
    thumbTintList = ColorStateList.valueOf(DOOM_GLOW)
  }
  private fun listener(f: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
    override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { if (user) f(p) }
    override fun onStartTrackingTouch(s: SeekBar) {}
    override fun onStopTrackingTouch(s: SeekBar) {}
  }

  fun slider(t: String, lo: Int, hi: Int, value: Int, f: (Int) -> Unit) =
    number(t, value.toDouble(), lo.toDouble(), hi.toDouble(), 1.0, "") { f(Math.round(it).toInt()) }

  private fun show(v: Double) = if (v == Math.rint(v)) "${v.toLong()}" else "${Math.round(v * 100) / 100.0}"

  fun number(t: String, value: Double, lo: Double, hi: Double, step: Double, unit: String, f: (Double) -> Unit) {
    var now = value
    val row = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8), 0, 0) }
    val shown = text("", 15f).apply { gravity = Gravity.CENTER; setTextColor(DOOM_GLOW) }
    val bar = tinted(SeekBar(a)).apply { max = Math.round((hi - lo) / step).toInt() }
    fun paint() { shown.text = show(now) + unit; bar.progress = Math.round((now - lo) / step).toInt() }
    fun change(v: Double) { now = v.coerceIn(lo, hi); paint(); f(now) }
    fun round(sign: String, d: Int) = text(sign, 20f).apply {
      gravity = Gravity.CENTER; setPadding(0, 0, 0, 0)
      background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(0x2600E676)
        setStroke(dp(1), DOOM_BORDER)
      }
      setTextColor(DOOM_GLOW)
      setOnClickListener { change(Math.round((now + d * step) * 1000) / 1000.0) }
    }
    shown.setOnClickListener { ask("$t ($lo … $hi)", show(now)) { change(it) } }
    row.addView(text(t, 14f), LinearLayout.LayoutParams(0, -2, 1f))
    row.addView(round("−", -1), LinearLayout.LayoutParams(dp(36), dp(36)))
    row.addView(shown, LinearLayout.LayoutParams(dp(84), -2))
    row.addView(round("+", 1), LinearLayout.LayoutParams(dp(36), dp(36)))
    list.addView(row)
    paint()
    bar.setOnSeekBarChangeListener(listener { change(Math.round((lo + it * step) * 1000) / 1000.0) })
    list.addView(bar, LinearLayout.LayoutParams(-1, dp(32)))
  }

  // type an exact value
  fun ask(title: String, current: String, f: (Double) -> Unit) {
    val input = EditText(a).apply {
      setText(current); selectAll()
      inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
    }
    android.app.AlertDialog.Builder(a).setTitle(title).setView(input)
      .setPositiveButton("OK") { _, _ -> input.text.toString().replace('٫', '.').toDoubleOrNull()?.let(f) }
      .setNegativeButton(android.R.string.cancel, null).show()
  }

  fun toggle(t: String, on: Boolean, f: (Boolean) -> Unit) = list.addView(Switch(a).apply {
    text = t; textSize = 17f; setTextColor(0xFFF0FDF4.toInt()); isChecked = on; setPadding(0, dp(10), 0, dp(10))
    thumbTintList = ColorStateList.valueOf(ACCENT)
    trackTintList = ColorStateList.valueOf(0x5500E676)
    setOnCheckedChangeListener { _, c -> f(c) }
  }, LinearLayout.LayoutParams(-1, -2))

  // vertical sliders side by side (equalizer bands)
  fun bands(labels: List<String>, lo: Int, hi: Int, values: List<Int>, f: (Int, Int) -> Unit) {
    val row = LinearLayout(a)
    labels.forEachIndexed { i, label ->
      val column = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; clipChildren = false }
      val shown = text("${values[i] / 100}", 12f).apply { gravity = Gravity.CENTER; setTextColor(DOOM_GLOW) }
      val bar = tinted(SeekBar(a)).apply {
        max = hi - lo; progress = values[i] - lo; rotation = 270f
        setOnSeekBarChangeListener(listener { shown.text = "${(lo + it) / 100}"; f(i, lo + it) })
        // stop the panel from scrolling while dragging
        setOnTouchListener { v, _ -> v.parent.requestDisallowInterceptTouchEvent(true); false }
      }
      shown.setOnClickListener {
        ask("$label (dB)", "${(lo + bar.progress) / 100}") { db ->
          val level = Math.round(db * 100).toInt().coerceIn(lo, hi)
          bar.progress = level - lo; shown.text = "${level / 100}"; f(i, level)
        }
      }
      val holder = FrameLayout(a).apply { clipChildren = false; addView(bar, FrameLayout.LayoutParams(dp(150), dp(40), Gravity.CENTER)) }
      column.addView(shown); column.addView(holder, LinearLayout.LayoutParams(-1, dp(160)))
      column.addView(text(label, 11f).apply { gravity = Gravity.CENTER })
      row.addView(column, LinearLayout.LayoutParams(0, -2, 1f))
    }
    list.addView(row)
  }

  fun note(t: String) = list.addView(text(t, 14f))
}

class Tile(val icon: String, val label: String, val on: Boolean = false, val run: () -> Unit)
