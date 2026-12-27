package ir.myplayer

import android.graphics.*
import android.graphics.drawable.Drawable

// 24x24 grid: M move, L line, Z close, O circle(x y r)
class Icon(private val d: String, private val fill: Boolean = false) : Drawable() {
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = Color.WHITE; strokeWidth = 2f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    style = if (fill) Paint.Style.FILL_AND_STROKE else Paint.Style.STROKE
  }
  private val path = Path().apply {
    val t = d.split(" ")
    var i = 0
    fun n() = t[++i].toFloat()
    while (i < t.size) {
      when (t[i]) {
        "M" -> moveTo(n(), n())
        "L" -> lineTo(n(), n())
        "O" -> addCircle(n(), n(), n(), Path.Direction.CW)
        "Z" -> close()
      }
      i++
    }
  }
  fun tint(c: Int) = apply { paint.color = c }
  override fun draw(canvas: Canvas) {
    val s = minOf(bounds.width(), bounds.height()) / 24f
    canvas.save()
    canvas.translate(bounds.exactCenterX() - 12 * s, bounds.exactCenterY() - 12 * s)
    canvas.scale(s, s)
    canvas.drawPath(path, paint)
    canvas.restore()
  }
  override fun setAlpha(a: Int) { paint.alpha = a }
  override fun setColorFilter(f: ColorFilter?) { paint.colorFilter = f }
  @Deprecated("opacity") override fun getOpacity() = PixelFormat.TRANSLUCENT

  companion object {
    const val PLAY = "M 8 5 L 19 12 L 8 19 Z"
    const val PAUSE = "M 8 5 L 8 19 M 16 5 L 16 19"
    const val PAUSE_BOLD = "M 7 5 L 10 5 L 10 19 L 7 19 Z M 14 5 L 17 5 L 17 19 L 14 19 Z"
    const val BACK_RTL = "M 9 5 L 16 12 L 9 19"
    const val STAR = "M 12 3 L 14 10 L 21 12 L 14 14 L 12 21 L 10 14 L 3 12 L 10 10 Z"
    const val AB = "M 3 18 L 6 6 L 9 18 M 4 14 L 8 14 M 14 6 L 14 18 L 19 18 L 21 16 L 19 12 L 14 12 M 14 6 L 19 6 L 20 9 L 19 12"
    const val CHIP = "M 7 7 L 17 7 L 17 17 L 7 17 Z M 10 3 L 10 7 M 14 3 L 14 7 M 10 17 L 10 21 M 14 17 L 14 21 M 3 10 L 7 10 M 3 14 L 7 14 M 17 10 L 21 10 M 17 14 L 21 14"
    const val SKIP = "M 4 6 L 11 12 L 4 18 Z M 12 6 L 19 12 L 12 18 Z M 21 6 L 21 18"
    const val LIST = "M 9 6 L 20 6 M 9 12 L 20 12 M 9 18 L 20 18 O 4 6 1 O 4 12 1 O 4 18 1"
    const val CLOCK = "O 12 12 9 M 12 7 L 12 12 L 16 14"
    const val FRAME = "M 4 5 L 20 5 L 20 19 L 4 19 Z M 8 5 L 8 19 M 16 5 L 16 19"
    const val DOUBLE = "M 5 6 L 11 12 L 5 18 M 13 6 L 19 12 L 13 18"
    const val STATS = "M 4 20 L 20 20 M 7 16 L 7 11 M 12 16 L 12 5 M 17 16 L 17 9"
    const val PREV = "M 6 5 L 6 19 M 19 5 L 9 12 L 19 19 Z"
    const val NEXT = "M 18 5 L 18 19 M 5 5 L 15 12 L 5 19 Z"
    const val MORE = "O 12 5 1 O 12 12 1 O 12 19 1"
    const val BACK = "M 15 5 L 8 12 L 15 19"
    const val SUB = "M 3 5 L 21 5 L 21 19 L 3 19 Z M 6 15 L 12 15 M 15 15 L 18 15"
    const val AUDIO = "O 7 17 3 M 10 17 L 10 4 L 19 6"
    const val LOCK = "M 6 11 L 18 11 L 18 20 L 6 20 Z M 8 11 L 8 6 L 10 4 L 14 4 L 16 6 L 16 11"
    const val UNLOCK = "M 6 11 L 18 11 L 18 20 L 6 20 Z M 8 11 L 8 6 L 10 4 L 14 4 L 16 6"
    const val FIT = "M 4 9 L 4 4 L 9 4 M 15 4 L 20 4 L 20 9 M 20 15 L 20 20 L 15 20 M 9 20 L 4 20 L 4 15"
    const val ROTATE = "M 8 3 L 16 3 L 16 21 L 8 21 Z M 3 9 L 3 15 M 21 9 L 21 15"
    const val PIP = "M 3 5 L 21 5 L 21 19 L 3 19 Z M 12 12 L 18 12 L 18 16 L 12 16 Z"
    const val TUNE = "M 6 4 L 6 20 M 12 4 L 12 20 M 18 4 L 18 20 M 4 15 L 8 15 M 10 8 L 14 8 M 16 13 L 20 13"
    const val CAMERA = "M 4 8 L 8 8 L 10 5 L 14 5 L 16 8 L 20 8 L 20 19 L 4 19 Z O 12 13 3"
    const val HEADPHONES = "M 4 18 L 4 11 L 7 6 L 12 4 L 17 6 L 20 11 L 20 18 M 7 14 L 7 20 M 17 14 L 17 20"
    const val REPEAT = "M 4 11 L 4 7 L 18 7 M 15 4 L 18 7 L 15 10 M 20 13 L 20 17 L 6 17 M 9 14 L 6 17 L 9 20"
    const val SHUFFLE = "M 4 6 L 8 6 L 16 18 L 20 18 M 4 18 L 8 18 L 16 6 L 20 6"
    const val TIMER = "O 12 13 8 M 12 9 L 12 13 L 15 15 M 9 2 L 15 2"
    const val SPEAKER = "M 4 9 L 8 9 L 13 5 L 13 19 L 8 15 L 4 15 Z M 17 9 L 19 12 L 17 15"
    const val INFO = "O 12 12 9 M 12 11 L 12 17 M 12 7 L 12 8"
    const val SEARCH = "O 10 10 6 M 15 15 L 20 20"
    const val GRID = "M 4 4 L 10 4 L 10 10 L 4 10 Z M 14 4 L 20 4 L 20 10 L 14 10 Z M 4 14 L 10 14 L 10 20 L 4 20 Z M 14 14 L 20 14 L 20 20 L 14 20 Z"
    const val OPEN = "M 3 6 L 9 6 L 11 8 L 21 8 L 21 19 L 3 19 Z"
    const val LINK = "M 10 7 L 7 7 L 3 12 L 7 17 L 10 17 M 14 7 L 17 7 L 21 12 L 17 17 L 14 17 M 8 12 L 16 12"
    const val SORT = "M 4 7 L 20 7 M 4 12 L 15 12 M 4 17 L 10 17"
    const val GLOBE = "O 12 12 9 M 3 12 L 21 12 M 12 3 L 8 8 L 8 16 L 12 21 L 16 16 L 16 8 Z"
    const val PALETTE = "O 12 12 9 O 8 10 1 O 12 7 1 O 16 10 1"
  }
}
