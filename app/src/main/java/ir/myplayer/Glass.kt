package ir.myplayer

import android.content.Context
import android.graphics.*
import android.graphics.drawable.Drawable
import android.os.*
import android.view.*

// "Liquid glass": the panels of the player show the film behind them, frosted and bent at the rim.
// The film is drawn on its own surface, which views cannot blur, so a tiny copy of it is taken
// a few times a second while the controls are on screen.
class Backdrop(private val ui: View, private val video: () -> View?) {
  var on = false
    private set
  var amount = 0.6f
    private set
  var shader: BitmapShader? = null
    private set
  private var back: Bitmap? = null
  private var scratch: Bitmap? = null
  private var wasShown = false
  private val places = HashMap<View, Long>()
  private val spot = IntArray(2)
  private var frame: Bitmap? = null
  private var pixels = IntArray(0)
  private var line = IntArray(0)
  private var busy = false
  private val handler = Handler(Looper.getMainLooper())
  val panels = mutableListOf<View>()
  val uiView get() = ui

  fun read(c: Context) {
    val prefs = c.getSharedPreferences("p", 0)
    // the battery saver wins: glass needs a copy of the picture many times a second
    on = prefs.getBoolean("glass", false) && !prefs.getBoolean("powerMax", false)
    amount = prefs.getInt("glassAmount", 70).coerceIn(0, 100) / 100f
    panels.forEach { it.invalidate() }
  }

  private var last = 0L
  var playing = true

  // before each frame: a panel that moved, scrolled or was resized is drawn again at once, so the
  // picture inside it never lags behind; controls that just appeared get a fresh picture right away
  fun follow() {
    val shown = ui.isShown
    val appeared = shown && !wasShown
    wasShown = shown
    if (!on || !shown) return
    if (appeared) tick(true)
    for (panel in panels) {
      if (!panel.isShown) continue
      panel.getLocationInWindow(spot)
      val place = (spot[0].toLong() shl 32) or (spot[1].toLong() and 0xFFFFFFFFL)
      if (places.put(panel, place) != place) panel.invalidate()
    }
  }

  fun tick(force: Boolean = false) {
    val now = SystemClock.uptimeMillis()
    // a still picture does not need copying as often
    if (!force && now - last < if (playing || shader == null) 60 else 500) return
    last = now
    if (on && !busy && ui.isShown && (force || ui.alpha > 0f) && ui.width > 0 && ui.height > 0) capture()
  }

  private fun capture() {
    val view = video() ?: return
    if (view.width <= 0 || view.height <= 0) return
    // where the picture really is on screen, zoom included
    var sx = 1f; var sy = 1f
    var v: View? = view
    while (v != null) { sx *= v.scaleX; sy *= v.scaleY; v = v.parent as? View }
    val at = IntArray(2); view.getLocationInWindow(at)
    val origin = IntArray(2); ui.getLocationInWindow(origin)
    val k = WIDTH.toFloat() / ui.width
    val height = Math.max(1, Math.round(ui.height * k))
    val place = RectF((at[0] - origin[0]) * k, (at[1] - origin[1]) * k, 0f, 0f)
    place.right = place.left + view.width * sx * k
    place.bottom = place.top + view.height * sy * k
    val fw = Math.round(place.width()).coerceIn(1, WIDTH * 3)
    val fh = Math.round(place.height()).coerceIn(1, WIDTH * 3)
    val target = frame?.takeIf { it.width == fw && it.height == fh } ?: Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888).also { frame = it }
    if (view is TextureView) {
      if (view.isAvailable) { view.getBitmap(target); show(target, place, height) }
    } else if (view is SurfaceView && view.holder.surface.isValid) {
      busy = true
      runCatching {
        PixelCopy.request(view, target, { result -> busy = false; if (result == PixelCopy.SUCCESS) show(target, place, height) }, handler)
      }.onFailure { busy = false }
    }
  }

  private fun show(picture: Bitmap, place: RectF, height: Int) {
    var out = back
    if (out == null || out.height != height) {
      out = Bitmap.createBitmap(WIDTH, height, Bitmap.Config.ARGB_8888)
      back = out
      pixels = IntArray(WIDTH * height); line = IntArray(Math.max(WIDTH, height))
      shader = BitmapShader(out, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
        // without smoothing, the enlarged copy shows as squares
        if (Build.VERSION.SDK_INT >= 33) filterMode = BitmapShader.FILTER_MODE_LINEAR
      }
    }
    // prepared off to the side: the bitmap on screen only ever receives the finished, blurred picture
    val work = scratch?.takeIf { it.height == height } ?: Bitmap.createBitmap(WIDTH, height, Bitmap.Config.ARGB_8888).also { scratch = it }
    val canvas = Canvas(work)
    canvas.drawColor(Color.BLACK)
    // colours are pushed up a little so the frosted picture stays lively
    canvas.drawBitmap(picture, null, place, Paint(Paint.FILTER_BITMAP_FLAG).apply {
      colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(1.5f) })
    })
    val radius = 2 + Math.round(amount * 6)
    work.getPixels(pixels, 0, WIDTH, 0, 0, WIDTH, height)
    repeat(3) {
      for (y in 0 until height) blur(y * WIDTH, 1, WIDTH, radius)
      for (x in 0 until WIDTH) blur(x, WIDTH, height, radius)
    }
    out.setPixels(pixels, 0, WIDTH, 0, 0, WIDTH, height)
    panels.forEach { if (it.isShown) it.invalidate() }
  }

  // running average along one row or column
  private fun blur(start: Int, step: Int, count: Int, radius: Int) {
    for (i in 0 until count) line[i] = pixels[start + i * step]
    var r = 0; var g = 0; var b = 0
    fun add(i: Int, sign: Int) {
      val c = line[i.coerceIn(0, count - 1)]
      r += sign * (c shr 16 and 255); g += sign * (c shr 8 and 255); b += sign * (c and 255)
    }
    for (i in -radius..radius) add(i, 1)
    val n = radius * 2 + 1
    for (i in 0 until count) {
      pixels[start + i * step] = -0x1000000 or (r / n shl 16) or (g / n shl 8) or (b / n)
      add(i + radius + 1, 1); add(i - radius, -1)
    }
  }

  companion object { private const val WIDTH = 160 }
}

// the background of one panel: the usual solid look, or glass when switched on
class GlassDrawable(private val backdrop: Backdrop, private val corner: Float, private val solid: Drawable) : Drawable() {
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
  private val matrix = Matrix()
  private val rect = RectF()
  private var lens: RuntimeShader? = null

  override fun onBoundsChange(b: Rect) { solid.bounds = b }

  override fun draw(canvas: Canvas) {
    val picture = backdrop.shader
    val view = callback as? View
    if (!backdrop.on || picture == null || view == null) return solid.draw(canvas)
    val ui = backdrop.uiView
    val at = IntArray(2); view.getLocationInWindow(at)
    val origin = IntArray(2); ui.getLocationInWindow(origin)
    val d = view.resources.displayMetrics.density
    val w = bounds.width().toFloat(); val h = bounds.height().toFloat()
    val radius = minOf(corner, w / 2, h / 2)
    val amount = backdrop.amount
    rect.set(0f, 0f, w, h)
    matrix.setScale(ui.width / 160f, ui.width / 160f)
    matrix.postTranslate((origin[0] - at[0]).toFloat(), (origin[1] - at[1]).toFloat())
    picture.setLocalMatrix(matrix)
    // more glass means less paint over the picture
    val tint = ACCENT and 0xFFFFFF
    val veil = (0x90 - amount * 0x60).toInt()
    paint.style = Paint.Style.FILL
    paint.color = -0x1
    if (Build.VERSION.SDK_INT >= 33) {
      val shader = lens ?: RuntimeShader(LENS).also { lens = it }
      shader.setInputShader("picture", picture)
      shader.setFloatUniform("size", w, h)
      shader.setFloatUniform("radius", radius)
      shader.setFloatUniform("bend", (8 + amount * 24) * d)
      shader.setFloatUniform("shine", 0.35f + amount * 0.55f)
      paint.shader = null
      paint.shader = shader
      canvas.drawRect(rect, paint)
    } else {
      paint.shader = picture
      canvas.drawRoundRect(rect, radius, radius, paint)
    }
    paint.shader = null
    // a dark veil keeps white icons readable over a bright scene, with a breath of the player color
    paint.color = (veil shl 24) or (blendDark(tint))
    canvas.drawRoundRect(rect, radius, radius, paint)
    // a thin bright edge that catches the light at two opposite corners
    paint.style = Paint.Style.STROKE; paint.strokeWidth = d * 1.2f
    paint.shader = LinearGradient(0f, 0f, minOf(w, h * 3), h,
      intArrayOf(0xF0FFFFFF.toInt(), 0x30FFFFFF, 0x18FFFFFF, (0xD0 shl 24) or tint), floatArrayOf(0f, .3f, .7f, 1f), Shader.TileMode.CLAMP)
    rect.inset(d * .6f, d * .6f)
    canvas.drawRoundRect(rect, radius, radius, paint)
    paint.shader = null
  }

  private fun blendDark(c: Int): Int {
    fun part(shift: Int) = 8 + (c shr shift and 255) / 6
    return (part(16) shl 16) or (part(8) shl 8) or part(0)
  }

  override fun setAlpha(a: Int) {}
  override fun setColorFilter(f: ColorFilter?) {}
  @Deprecated("opacity") override fun getOpacity() = PixelFormat.TRANSLUCENT

  companion object {
    // near the rim the picture is pulled from further inside, like light through a thick edge
    private const val LENS = """
      uniform shader picture;
      uniform float2 size;
      uniform float radius;
      uniform float bend;
      uniform float shine;
      float shape(float2 p) {
        float2 q = abs(p - size * 0.5) - size * 0.5 + radius;
        return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
      }
      half4 main(float2 p) {
        float d = shape(p);
        float2 n = float2(shape(p + float2(1.0, 0.0)) - shape(p - float2(1.0, 0.0)),
                          shape(p + float2(0.0, 1.0)) - shape(p - float2(0.0, 1.0)));
        n = n / max(length(n), 0.001);
        float edge = clamp(1.0 + d / (bend * 1.5), 0.0, 1.0);
        float2 from = p - n * edge * edge * bend;
        half3 color = picture.eval(from).rgb * 0.92 + half3(0.04);
        float rim = smoothstep(-bend * 0.5, 0.0, d);
        color += half3(rim * rim * abs(dot(n, float2(-0.45, -0.89))) * shine);
        float inside = clamp(0.5 - d, 0.0, 1.0);
        return half4(color * inside, inside);
      }
    """
  }
}

// the switch and strength of the glass, shown in the player's menu
fun SidePanel.glass(c: Context, changed: () -> Unit) {
  val prefs = c.getSharedPreferences("p", 0)
  divider()
  toggle(c.tr("صرفه‌جویی حداکثری باتری", "Maximum battery saver"), prefs.getBoolean("powerMax", false)) { prefs.edit().putBoolean("powerMax", it).apply(); changed() }
  note(c.tr("صفحه روی ۶۰ هرتز می‌ماند و گلس خاموش می‌شود", "Holds the screen at 60 Hz and turns glass off"))
  toggle(c.tr("لیکویید گلس", "Liquid glass"), prefs.getBoolean("glass", false)) { prefs.edit().putBoolean("glass", it).apply(); changed() }
  slider(c.tr("میزان شیشه‌ای بودن", "Glass strength"), 0, 100, prefs.getInt("glassAmount", 70)) { prefs.edit().putInt("glassAmount", it).apply(); changed() }
}
