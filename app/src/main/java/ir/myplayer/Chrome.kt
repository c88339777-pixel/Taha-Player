package ir.myplayer

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.view.*
import android.widget.*

// what the buttons of the player screen do; each engine fills this in
class Actions(
  val back: () -> Unit, val audio: () -> Unit, val subtitle: () -> Unit, val engine: () -> Unit, val more: () -> Unit,
  val equalizer: () -> Unit, val speed: () -> Unit, val screenshot: () -> Unit, val background: () -> Unit, val rotate: () -> Unit,
  val abRepeat: () -> Unit, val repeat: () -> Unit, val sleep: () -> Unit, val playlist: () -> Unit, val goTo: () -> Unit,
  val previous: () -> Unit, val play: () -> Unit, val next: () -> Unit, val fit: () -> Unit, val fitLong: () -> Unit, val pip: () -> Unit,
  val lock: (Boolean) -> Unit, val touched: () -> Unit
)

// The one player screen shared by Exo, VLC and MPV (MX Player layout):
// title bar, a row of round shortcuts under it, the time line and the transport buttons.
class Chrome(private val a: Activity, root: FrameLayout, private val face: Typeface, private val act: Actions) {
  private fun dp(n: Int) = (n * a.resources.displayMetrics.density).toInt()
  private fun label(t: String, sp: Float) = TextView(a).apply { text = t; textSize = sp; setTextColor(Color.WHITE); gravity = Gravity.CENTER; typeface = face; setShadowLayer(6f, 0f, 0f, Color.BLACK) }
  private fun shade(from: GradientDrawable.Orientation) = GradientDrawable(from, intArrayOf(0xCC000000.toInt(), 0x66000000, 0))
  private fun circle(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

  private fun icon(v: View, d: String, inset: Int, color: Int = Color.WHITE) {
    val filled = d == Icon.PLAY || d == Icon.PAUSE_BOLD || d == Icon.PREV || d == Icon.NEXT
    v.foreground = InsetDrawable(Icon(d, filled).tint(color), dp(inset))
  }

  private fun button(d: String, what: String, size: Int, inset: Int, run: () -> Unit) = View(a).apply {
    layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    contentDescription = what; tooltipText = what
    icon(this, d, inset)
    setOnClickListener { run(); act.touched() }
    pressable()
  }

  val ui = FrameLayout(a)
  val top = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_LTR; background = shade(GradientDrawable.Orientation.TOP_BOTTOM); setPadding(dp(12), dp(8), dp(12), dp(20)) }
  val bottom = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_LTR; background = shade(GradientDrawable.Orientation.BOTTOM_TOP); setPadding(dp(16), dp(20), dp(16), dp(8)) }
  val name: TextView = label("", 16f).apply { setTypeface(face, Typeface.BOLD); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; gravity = Gravity.START; setPadding(dp(12), 0, dp(12), 0) }
  val engineKey: TextView = label("", 14f).apply { setTypeface(face, Typeface.BOLD); minWidth = dp(48); maxLines = 1; setOnClickListener { act.engine() } }
  val speedKey: TextView = label("1×", 14f).apply { setTypeface(face, Typeface.BOLD); background = circle(0x80000000.toInt()); setOnClickListener { act.speed() } }
  val cur: TextView = label("0:00", 12f)
  val dur: TextView = label("0:00", 12f)
  val seek = SeekBar(a).apply {
    max = 1000; progressDrawable = seekTrack(a)
    thumb = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ACCENT); setSize(dp(14), dp(14)) }
    splitTrack = false; setPadding(dp(12), 0, dp(12), 0)
  }
  private val playButton = button(Icon.PLAY, a.tr("پخش و توقف", "Play/Pause"), 64, 14, act.play)
  private val unlock = button(Icon.LOCK, a.tr("باز کردن قفل", "Unlock"), 48, 11) {}
  private val backgroundKey: View
  private val extra = LinearLayout(a)
  var locked = false
    private set

  fun setPlaying(on: Boolean) = icon(playButton, if (on) Icon.PAUSE_BOLD else Icon.PLAY, 14)
  fun setBackgroundPlay(on: Boolean) = icon(backgroundKey, Icon.HEADPHONES, 12, if (on) ACCENT else Color.WHITE)

  init {
    val bar = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL }
    bar.addView(button(Icon.BACK, a.tr("بازگشت", "Back"), 44, 10, act.back))
    bar.addView(name, LinearLayout.LayoutParams(0, -2, 1f))
    bar.addView(button(Icon.AUDIO, a.tr("صدا", "Audio"), 46, 11, act.audio))
    bar.addView(button(Icon.SUB, a.tr("زیرنویس", "Subtitle"), 46, 11, act.subtitle))
    bar.addView(engineKey, LinearLayout.LayoutParams(-2, dp(44)))
    bar.addView(button(Icon.MORE, a.tr("امکانات", "More"), 46, 11, act.more))

    val quick = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL }
    fun place(row: LinearLayout, v: View) = row.addView(v, LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginEnd = dp(12) })
    fun round(d: String, what: String, run: () -> Unit) = button(d, what, 46, 12, run).apply { background = circle(0x80000000.toInt()) }
    place(quick, round(Icon.TUNE, a.tr("اکولایزر", "Equalizer"), act.equalizer))
    place(quick, speedKey)
    place(quick, round(Icon.CAMERA, a.tr("عکس", "Screenshot"), act.screenshot))
    backgroundKey = round(Icon.HEADPHONES, a.tr("پخش در پس‌زمینه", "Background play"), act.background)
    place(quick, backgroundKey)
    place(quick, round(Icon.ROTATE, a.tr("چرخش", "Rotate"), act.rotate))
    extra.visibility = View.GONE
    place(extra, round(Icon.AB, "A-B", act.abRepeat))
    place(extra, round(Icon.REPEAT, a.tr("تکرار", "Repeat"), act.repeat))
    place(extra, round(Icon.TIMER, a.tr("تایمر خواب", "Sleep"), act.sleep))
    place(extra, round(Icon.LIST, a.tr("لیست پخش", "Playlist"), act.playlist))
    place(extra, round(Icon.CLOCK, a.tr("پرش به زمان", "Go to time"), act.goTo))
    lateinit var arrow: View
    arrow = round(Icon.BACK_RTL, a.tr("بیشتر", "More")) {
      val open = extra.visibility != View.VISIBLE
      extra.visibility = if (open) View.VISIBLE else View.GONE
      arrow.rotation = if (open) 180f else 0f
    }
    quick.addView(extra)
    place(quick, arrow)
    top.addView(bar)
    top.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(quick) },
      LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10); marginStart = dp(8) })

    val line = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL }
    line.addView(cur); line.addView(seek, LinearLayout.LayoutParams(0, dp(32), 1f)); line.addView(dur)
    val tools = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL }
    fun gap() = tools.addView(View(a), LinearLayout.LayoutParams(0, 1, 1f))
    tools.addView(button(Icon.UNLOCK, a.tr("قفل صفحه", "Lock"), 48, 11) { setLocked(true) })
    gap()
    tools.addView(button(Icon.PREV, a.tr("قبلی", "Previous"), 56, 15, act.previous))
    tools.addView(playButton, LinearLayout.LayoutParams(dp(64), dp(64)).apply { marginStart = dp(28); marginEnd = dp(28) })
    tools.addView(button(Icon.NEXT, a.tr("بعدی", "Next"), 56, 15, act.next))
    gap()
    val fit = button(Icon.FIT, a.tr("اندازه‌ی تصویر", "Picture size"), 48, 11, act.fit)
    fit.setOnLongClickListener { act.fitLong(); true }
    tools.addView(fit)
    tools.addView(button(Icon.PIP, a.tr("تصویر در تصویر", "Picture in picture"), 48, 11, act.pip))
    bottom.addView(line); bottom.addView(tools)

    unlock.background = circle(0xAA000000.toInt()); unlock.visibility = View.GONE
    unlock.setOnClickListener { setLocked(false) }

    ui.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
    ui.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
    ui.addView(unlock, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER_VERTICAL or Gravity.LEFT).apply { leftMargin = dp(14) })
    // keep the buttons clear of the camera while the video goes under it
    ui.setOnApplyWindowInsetsListener { v, insets ->
      val c = insets.displayCutout
      // a camera halfway down a side never meets the top or bottom rows, so those reach the edge;
      // only a camera near a corner pushes them in
      val height = a.resources.displayMetrics.heightPixels
      val middle = c != null && c.boundingRects.all { it.top > height / 4 && it.bottom < height * 3 / 4 }
      val left = c?.safeInsetLeft ?: 0
      v.setPadding(if (middle) 0 else left, c?.safeInsetTop ?: 0, if (middle) 0 else c?.safeInsetRight ?: 0, c?.safeInsetBottom ?: 0)
      (unlock.layoutParams as FrameLayout.LayoutParams).leftMargin = dp(14) + if (middle) left else 0
      unlock.requestLayout()
      insets
    }
    root.addView(ui)
  }

  private fun setLocked(on: Boolean) {
    locked = on
    top.visibility = if (on) View.GONE else View.VISIBLE
    bottom.visibility = if (on) View.GONE else View.VISIBLE
    unlock.visibility = if (on) View.VISIBLE else View.GONE
    act.lock(on)
    act.touched()
  }
}
