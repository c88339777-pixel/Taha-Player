package ir.myplayer

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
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
  val lock: (Boolean) -> Unit, val touched: () -> Unit,
  // the view the film is drawn on (for the glass), and how far subtitles must rise to stay visible
  val video: () -> View?, val lift: (Int) -> Unit
)

// The one player screen shared by Exo, VLC and MPV: title bar, a capsule of shortcuts under it,
// and a floating panel with the time line and transport, all carrying the chosen player color.
class Chrome(private val a: Activity, root: FrameLayout, private val face: Typeface, private val act: Actions) {
  private fun dp(n: Int) = (n * a.resources.displayMetrics.density).toInt()
  private fun label(t: String, sp: Float) = TextView(a).apply { text = t; textSize = sp; setTextColor(Color.WHITE); gravity = Gravity.CENTER; typeface = face; setShadowLayer(6f, 0f, 0f, Color.BLACK) }
  private fun shade(from: GradientDrawable.Orientation) = GradientDrawable(from, intArrayOf(skin.tint(0xD0), skin.tint(0x60), 0))
  private fun alpha(c: Int, al: Int) = (c and 0xFFFFFF) or (al shl 24)
  // a dark rounded surface tinted and outlined with the player color
  private fun panel(radius: Int): Drawable = GlassDrawable(backdrop, dp(radius).toFloat(),
    GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(blend(0xE0, 0.20f), blend(0xD0, 0.06f))).apply {
      cornerRadius = dp(radius).toFloat(); setStroke(dp(1), alpha(ACCENT, 0x80))
    })
  private fun blend(al: Int, amount: Float): Int {
    fun mix(shift: Int) = (12 + (((ACCENT shr shift) and 0xFF) - 12) * amount).toInt()
    return (al shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
  }
  private fun circle(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

  private fun icon(v: View, d: String, inset: Int, color: Int = Color.WHITE) {
    val filled = d == Icon.PLAY || d == Icon.PAUSE_BOLD || d == Icon.PREV || d == Icon.NEXT
    v.foreground = InsetDrawable(Icon(d, filled).tint(color), dp(inset))
  }

  private fun button(d: String, what: String, size: Int, inset: Int, color: Int = Color.WHITE, run: () -> Unit) = View(a).apply {
    layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    contentDescription = what; tooltipText = what
    icon(this, d, inset, color)
    setOnClickListener { run(); act.touched() }
    pressable()
  }

  val ui = FrameLayout(a)
  private val backdrop = Backdrop(ui, act.video)
  private var lifted = 0
  // a few times a second: refresh the picture behind the glass and keep subtitles above the panel
  private val pulse = object : Runnable {
    override fun run() {
      backdrop.tick()
      val px = if (ui.isShown && ui.alpha > 0.5f && bottom.isShown && bottom.alpha > 0.5f) bottom.height - bottom.paddingTop else 0
      if (px != lifted) { lifted = px; act.lift(px) }
      // nearly idle while the controls are away
      ui.postDelayed(this, if (!ui.isShown) 400L else if (backdrop.on) 33L else 200L)
    }
  }

  fun applyGlass() {
    backdrop.read(a)
    // the shade behind the panels steps back so the glass has something to show
    top.background?.alpha = if (backdrop.on) 70 else 255
    bottom.background?.alpha = if (backdrop.on) 70 else 255
  }
  val top = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_LTR; background = shade(GradientDrawable.Orientation.TOP_BOTTOM); setPadding(dp(12), dp(8), dp(12), dp(20)) }
  val bottom = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; layoutDirection = View.LAYOUT_DIRECTION_LTR; background = shade(GradientDrawable.Orientation.BOTTOM_TOP); setPadding(dp(16), dp(24), dp(16), dp(10)) }
  val name: TextView = label("", 16f).apply { setTypeface(face, Typeface.BOLD); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; gravity = Gravity.START; setPadding(dp(12), 0, dp(12), 0) }
  val engineKey: TextView = label("", 13f).apply {
    setTypeface(face, Typeface.BOLD); minWidth = dp(48); maxLines = 1; setOnClickListener { act.engine() }
    setTextColor(0xFF0B0F14.toInt()); setShadowLayer(0f, 0f, 0f, 0)
    setPadding(dp(12), 0, dp(12), 0)
    background = GradientDrawable().apply { setColor(ACCENT); cornerRadius = dp(10).toFloat() }
  }
  val speedKey: TextView = label("1×", 14f).apply { setTypeface(face, Typeface.BOLD); setTextColor(ACCENT); setOnClickListener { act.speed() } }
  val cur: TextView = label("0:00", 12f).apply { setTextColor(ACCENT); setTypeface(face, Typeface.BOLD) }
  val dur: TextView = label("0:00", 12f)
  val seek = SeekBar(a).apply {
    max = 1000; progressDrawable = seekTrack(a)
    thumb = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE); setStroke(dp(3), ACCENT); setSize(dp(16), dp(16)) }
    splitTrack = false; setPadding(dp(12), 0, dp(12), 0)
  }
  private val playButton = button(Icon.PLAY, a.tr("پخش و توقف", "Play/Pause"), 54, 13, 0xFF0B0F14.toInt(), act.play).apply { background = circle(ACCENT) }
  private val unlock = button(Icon.LOCK, a.tr("باز کردن قفل", "Unlock"), 48, 11) {}
  private val backgroundKey: View
  private val extra = LinearLayout(a)
  var locked = false
    private set

  fun setPlaying(on: Boolean) {
    backdrop.playing = on
    icon(playButton, if (on) Icon.PAUSE_BOLD else Icon.PLAY, 13, 0xFF0B0F14.toInt())
  }
  // switched on: the icon sits on a disc of the player color
  fun setBackgroundPlay(on: Boolean) {
    backgroundKey.background = if (on) circle(ACCENT) else null
    icon(backgroundKey, Icon.HEADPHONES, 11, if (on) 0xFF0B0F14.toInt() else ACCENT)
  }

  init {
    val bar = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL }
    val back = button(Icon.BACK, a.tr("بازگشت", "Back"), 42, 10, ACCENT, act.back).apply { background = panel(14) }
    bar.addView(back)
    bar.addView(name, LinearLayout.LayoutParams(0, -2, 1f))
    val tracks = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL; background = panel(14); setPadding(dp(4), 0, dp(4), 0) }
    tracks.addView(button(Icon.AUDIO, a.tr("صدا", "Audio"), 42, 10, run = act.audio))
    tracks.addView(button(Icon.SUB, a.tr("زیرنویس", "Subtitle"), 42, 10, run = act.subtitle))
    tracks.addView(engineKey, LinearLayout.LayoutParams(-2, dp(30)).apply { marginStart = dp(4); marginEnd = dp(2) })
    tracks.addView(button(Icon.MORE, a.tr("امکانات", "More"), 42, 10, run = act.more))
    bar.addView(tracks, LinearLayout.LayoutParams(-2, dp(42)))

    val quick = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(6), 0, dp(6), 0); background = panel(22) }
    fun place(row: LinearLayout, v: View) = row.addView(v, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginStart = dp(3); marginEnd = dp(3) })
    fun round(d: String, what: String, run: () -> Unit) = button(d, what, 40, 9, ACCENT, run)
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
    top.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(quick, FrameLayout.LayoutParams(-2, dp(44))) },
      LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(10) })

    val line = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL }
    line.addView(cur); line.addView(seek, LinearLayout.LayoutParams(0, dp(30), 1f)); line.addView(dur)
    val tools = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL }
    fun gap() = tools.addView(View(a), LinearLayout.LayoutParams(0, 1, 1f))
    tools.addView(button(Icon.UNLOCK, a.tr("قفل صفحه", "Lock"), 44, 10, ACCENT) { setLocked(true) })
    gap()
    tools.addView(button(Icon.PREV, a.tr("قبلی", "Previous"), 48, 13, run = act.previous))
    tools.addView(playButton, LinearLayout.LayoutParams(dp(54), dp(54)).apply { marginStart = dp(20); marginEnd = dp(20) })
    tools.addView(button(Icon.NEXT, a.tr("بعدی", "Next"), 48, 13, run = act.next))
    gap()
    val fit = button(Icon.FIT, a.tr("اندازه‌ی تصویر", "Picture size"), 44, 10, ACCENT, act.fit)
    fit.setOnLongClickListener { act.fitLong(); true }
    tools.addView(fit)
    tools.addView(button(Icon.PIP, a.tr("تصویر در تصویر", "Picture in picture"), 44, 10, ACCENT, act.pip))
    val deck = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; background = panel(24); setPadding(dp(14), dp(8), dp(14), dp(6)) }
    deck.addView(line); deck.addView(tools)
    bottom.addView(deck, LinearLayout.LayoutParams(-1, -2))

    unlock.background = panel(24); unlock.visibility = View.GONE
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
    backdrop.panels.addAll(listOf(back, tracks, quick, deck, unlock))
    applyGlass()
    ui.viewTreeObserver.addOnPreDrawListener { backdrop.follow(); true }
    ui.post(pulse)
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
