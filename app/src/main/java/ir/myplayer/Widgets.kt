package ir.myplayer

import android.content.Context
import android.graphics.*
import android.graphics.drawable.*
import android.view.Gravity
import android.view.View

// thin 4dp seek track: background, buffered part, played part
fun seekTrack(c: Context): Drawable {
  val d = c.resources.displayMetrics.density
  fun bar(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = 2 * d }
  val track = LayerDrawable(arrayOf<Drawable>(
    bar(0x40FFFFFF),
    ClipDrawable(bar(0x55FFFFFF), Gravity.LEFT, ClipDrawable.HORIZONTAL),
    ClipDrawable(bar(ACCENT), Gravity.LEFT, ClipDrawable.HORIZONTAL)
  ))
  track.setId(0, android.R.id.background)
  track.setId(1, android.R.id.secondaryProgress)
  track.setId(2, android.R.id.progress)
  for (i in 0 until 3) { track.setLayerHeight(i, (4 * d).toInt()); track.setLayerGravity(i, Gravity.CENTER_VERTICAL or Gravity.FILL_HORIZONTAL) }
  return track
}

// vertical volume / brightness indicator
class LevelBar(context: Context) : View(context) {
  private val d = resources.displayMetrics.density
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
  private var label = ""
  private var value = 0f

  fun set(label: String, value: Float) { this.label = label; this.value = value.coerceIn(0f, 1f); invalidate() }

  override fun onDraw(c: Canvas) {
    val w = width.toFloat(); val h = height.toFloat()
    paint.color = 0xB0000000.toInt()
    c.drawRoundRect(0f, 0f, w, h, 24 * d, 24 * d, paint)
    paint.color = Color.WHITE; paint.textSize = 12 * d; paint.textAlign = Paint.Align.CENTER
    label.split("\n").forEachIndexed { i, t -> c.drawText(t, w / 2, (22 + i * 16) * d, paint) }
    val top = 52 * d; val bottom = h - 18 * d; val half = 3 * d
    paint.color = 0x40FFFFFF
    c.drawRoundRect(w / 2 - half, top, w / 2 + half, bottom, half, half, paint)
    paint.color = ACCENT
    c.drawRoundRect(w / 2 - half, bottom - (bottom - top) * value, w / 2 + half, bottom, half, half, paint)
  }
}
