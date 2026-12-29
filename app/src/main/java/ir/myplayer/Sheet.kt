package ir.myplayer

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.*

// the app's own panel rising from the bottom, used instead of the system dialogs
fun Activity.dp(n: Int) = (n * resources.displayMetrics.density).toInt()

fun Activity.sheetColor(): Int {
  val out = TypedValue()
  theme.resolveAttribute(android.R.attr.colorBackground, out, true)
  fun mix(a: Int, b: Int) = (a + (b - a) * .09f).toInt()
  return Color.rgb(mix(Color.red(out.data), Color.red(ACCENT)), mix(Color.green(out.data), Color.green(ACCENT)), mix(Color.blue(out.data), Color.blue(ACCENT)))
}

fun Activity.label(s: String, sp: Float) = TextView(this).apply { text = s; textSize = sp; textAlignment = View.TEXT_ALIGNMENT_VIEW_START }

fun Activity.sheet(title: String, fill: (LinearLayout, Dialog) -> Unit): Dialog {
  val d = Dialog(this)
  d.requestWindowFeature(Window.FEATURE_NO_TITLE)
  val box = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL; setPadding(dp(8), dp(10), dp(8), dp(16))
    layoutDirection = if (isFa) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
  }
  box.addView(View(this).apply { background = GradientDrawable().apply { setColor((ACCENT and 0xFFFFFF) or (0x77 shl 24)); cornerRadius = dp(2).toFloat() } },
    LinearLayout.LayoutParams(dp(40), dp(4)).apply { gravity = Gravity.CENTER_HORIZONTAL })
  box.addView(label(title, 18f).apply { setTypeface(null, Typeface.BOLD); maxLines = 2; setPadding(dp(16), dp(14), dp(16), dp(10)) })
  fill(box, d)
  val scroll = ScrollView(this).apply {
    addView(box)
    background = GradientDrawable().apply { setColor(sheetColor()); val r = dp(28).toFloat(); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) }
    clipToOutline = true
  }
  d.setContentView(scroll)
  d.window!!.apply {
    setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    setGravity(Gravity.BOTTOM)
    setLayout(minOf(resources.displayMetrics.widthPixels, dp(520)), -2)
    setWindowAnimations(android.R.style.Animation_InputMethod)
    setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
  }
  d.show()
  return d
}

fun Activity.press(v: View) {
  val out = TypedValue()
  theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
  v.setBackgroundResource(out.resourceId)
}

// a list of actions with icons, or of choices where the current one is marked
fun Activity.options(title: String, names: List<String>, icons: List<String>? = null, checked: Int = -1, pick: (Int) -> Unit) = sheet(title) { box, d ->
  names.forEachIndexed { i, name ->
    val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(14)); setOnClickListener { d.dismiss(); pick(i) } }
    press(row)
    icons?.let { row.addView(ImageView(this).apply { setImageDrawable(Icon(it[i]).tint(ACCENT)) }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(16) }) }
    row.addView(label(name, 16f).apply { if (i == checked) setTextColor(ACCENT) }, LinearLayout.LayoutParams(0, -2, 1f))
    if (i == checked) row.addView(ImageView(this).apply { setImageDrawable(Icon("M 5 12 L 10 17 L 19 7").tint(ACCENT)) }, dp(22), dp(22))
    box.addView(row, -1, -2)
  }
}

// the row of buttons under a sheet; the first one is the main action
fun Activity.actions(box: LinearLayout, d: Dialog, vararg list: Pair<String, () -> Unit>) {
  val row = LinearLayout(this).apply { setPadding(dp(4), dp(14), dp(4), 0) }
  list.forEachIndexed { i, (name, act) ->
    row.addView(label(name, 15f).apply {
      gravity = Gravity.CENTER; textAlignment = View.TEXT_ALIGNMENT_GRAVITY; setTypeface(null, Typeface.BOLD); setPadding(0, dp(14), 0, dp(14))
      setTextColor(if (i == 0) 0xFF0B0F14.toInt() else ACCENT)
      background = GradientDrawable().apply { setColor(if (i == 0) ACCENT else (ACCENT and 0xFFFFFF) or (0x1F shl 24)); cornerRadius = dp(18).toFloat() }
      setOnClickListener { d.dismiss(); act() }
    }, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
  }
  box.addView(row, -1, -2)
}

fun Activity.field(value: String, tip: String = "") = EditText(this).apply {
  setText(value); hint = tip; isSingleLine = true; textSize = 16f; setPadding(dp(16), dp(14), dp(16), dp(14))
  background = GradientDrawable().apply { setColor((ACCENT and 0xFFFFFF) or (0x1F shl 24)); cornerRadius = dp(16).toFloat() }
  textCursorDrawable = GradientDrawable().apply { setColor(ACCENT); setSize(dp(2), 0) }
  highlightColor = (ACCENT and 0xFFFFFF) or (0x55 shl 24)
  selectAll()
}

// three looks for the picture; natural means no processing at all
val LOOKS = listOf(intArrayOf(100, 100, 100, 0), intArrayOf(92, 114, 94, 0), intArrayOf(120, 104, 112, 0))
fun android.content.Context.lookNames() = listOf(tr("طبیعی", "Natural"), tr("سینمایی", "Cinematic"), tr("روشن", "Bright"))

fun android.content.Context.colorLook(): Int {
  val p = getSharedPreferences("p", 0)
  if (!p.getBoolean("enPic", false)) return 0
  val now = intArrayOf(p.getInt("enBr", 110), p.getInt("enCt", 110), p.getInt("enSa", 110))
  return (1 until LOOKS.size).firstOrNull { LOOKS[it].take(3) == now.toList() } ?: -1
}

fun android.content.Context.setColorLook(i: Int) {
  val l = LOOKS[i]
  getSharedPreferences("p", 0).edit().putBoolean("enPic", i != 0).putInt("enBr", l[0]).putInt("enCt", l[1]).putInt("enSa", l[2]).putInt("enSh", l[3]).apply()
}

// volume and brightness both move in 15 equal steps; volume has 15 more of boost above full (1 dB each)
const val STEPS = 15

fun Activity.stepVolume(audio: android.media.AudioManager, up: Boolean, boost: Double, setBoost: (Double) -> Unit): Int {
  val stream = android.media.AudioManager.STREAM_MUSIC
  val max = audio.getStreamMaxVolume(stream)
  val extra = Math.round(boost).toInt()
  val now = if (extra > 0) STEPS + extra else Math.round(audio.getStreamVolume(stream) * STEPS / max.toFloat())
  val next = (now + if (up) 1 else -1).coerceIn(0, STEPS * 2)
  audio.setStreamVolume(stream, Math.round(minOf(next, STEPS) * max / STEPS.toFloat()), 0)
  if (next > STEPS || extra > 0) setBoost(maxOf(0, next - STEPS).toDouble())
  return next
}

// the player keeps its own brightness and never touches the phone's setting
fun Activity.ownBrightness() {
  val step = getSharedPreferences("p", 0).getInt("bright", -1)
  if (step >= 0) window.attributes = window.attributes.also { it.screenBrightness = maxOf(step / STEPS.toFloat(), 0.01f) }
}

fun Activity.stepBrightness(up: Boolean): Int {
  val prefs = getSharedPreferences("p", 0)
  var now = prefs.getInt("bright", -1)
  if (now < 0) now = Math.round(android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS, 128).coerceAtMost(255) * STEPS / 255f)
  val next = (now + if (up) 1 else -1).coerceIn(0, STEPS)
  prefs.edit().putInt("bright", next).apply()
  ownBrightness()
  return next
}

// shows which button a remote is on; a touch screen never sees it
fun Activity.ringFocus(v: android.view.View) {
  if (v.isClickable && v.foreground == null) v.foreground = android.graphics.drawable.StateListDrawable().apply {
    addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
      setColor((ACCENT and 0xFFFFFF) or (0x55 shl 24)); setStroke(dp(3), Color.WHITE); cornerRadius = dp(14).toFloat() })
  }
  if (v is android.view.ViewGroup) for (i in 0 until v.childCount) ringFocus(v.getChildAt(i))
}
