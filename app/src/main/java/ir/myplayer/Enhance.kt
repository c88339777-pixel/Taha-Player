package ir.myplayer

import android.app.AlertDialog
import android.content.Context
import android.graphics.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.TextureView
import android.widget.*
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import kotlin.math.*

private class Biquad {
  private var b0 = 1.0; private var b1 = 0.0; private var b2 = 0.0; private var a1 = 0.0; private var a2 = 0.0
  private val x1 = DoubleArray(8); private val x2 = DoubleArray(8); private val y1 = DoubleArray(8); private val y2 = DoubleArray(8)

  private fun set(n0: Double, n1: Double, n2: Double, d0: Double, d1: Double, d2: Double) {
    b0 = n0 / d0; b1 = n1 / d0; b2 = n2 / d0; a1 = d1 / d0; a2 = d2 / d0
  }
  private fun w(f: Double, rate: Int) = 2 * PI * min(f, rate * 0.45) / rate
  fun highPass(f: Double, rate: Int) {
    val c = cos(w(f, rate)); val al = sin(w(f, rate)) / 1.414
    set((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al)
  }
  fun lowPass(f: Double, rate: Int) {
    val c = cos(w(f, rate)); val al = sin(w(f, rate)) / 1.414
    set((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + al, -2 * c, 1 - al)
  }
  fun peak(f: Double, db: Double, rate: Int) {
    val c = cos(w(f, rate)); val al = sin(w(f, rate)) / 1.6; val a = 10.0.pow(db / 40)
    set(1 + al * a, -2 * c, 1 - al * a, 1 + al / a, -2 * c, 1 - al / a)
  }
  fun run(x: Double, ch: Int): Double {
    val y = b0 * x + b1 * x1[ch] + b2 * x2[ch] - a1 * y1[ch] - a2 * y2[ch]
    x2[ch] = x1[ch]; x1[ch] = x; y2[ch] = y1[ch]; y1[ch] = y
    return y
  }
  fun clear() { x1.fill(0.0); x2.fill(0.0); y1.fill(0.0); y2.fill(0.0) }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class VoiceProcessor : BaseAudioProcessor() {
  @Volatile var on = false
  @Volatile var bass = 120   // high-pass Hz
  @Volatile var voice = 5    // dB
  @Volatile var hiss = 10000 // low-pass Hz
  @Volatile var gain = 3     // dB
  @Volatile var dirty = true

  private val hp = Biquad(); private val pk = Biquad(); private val lp = Biquad()
  // analysis bands: low, mid, clarity, hiss
  private val bands = Array(4) { Biquad() to Biquad() }
  private val energy = DoubleArray(4)
  @Volatile var measuring = false
  private var samples = 0L

  fun startMeasure() { energy.fill(0.0); samples = 0; measuring = true }

  // returns false when too little sound was heard
  fun finishMeasure(): Boolean {
    measuring = false
    if (samples == 0L || energy[1] / samples < 1e-6) return false
    fun db(a: Int, b: Int) = 10 * log10((energy[a] + 1e-12) / (energy[b] + 1e-12))
    bass = (120 + db(0, 1) * 8).toInt().coerceIn(60, 220)
    voice = (-db(2, 1) / 2).toInt().coerceIn(2, 9)
    hiss = (10000 - (db(3, 1) + 22) * 250).toInt().coerceIn(5000, 14000)
    dirty = true
    return true
  }

  override fun onConfigure(f: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
    if (f.encoding != C.ENCODING_PCM_16BIT || f.channelCount > 8) throw AudioProcessor.UnhandledAudioFormatException(f)
    dirty = true
    return f
  }

  private fun update() {
    dirty = false
    val r = inputAudioFormat.sampleRate
    hp.highPass(bass.toDouble(), r); pk.peak(2500.0, voice.toDouble(), r); lp.lowPass(hiss.toDouble(), r)
    val edges = arrayOf(40.0 to 200.0, 300.0 to 1500.0, 1800.0 to 4000.0, 6000.0 to 12000.0)
    for (i in 0 until 4) { bands[i].first.highPass(edges[i].first, r); bands[i].second.lowPass(edges[i].second, r) }
  }

  override fun queueInput(input: ByteBuffer) {
    if (dirty) update()
    val channels = inputAudioFormat.channelCount
    val out = replaceOutputBuffer(input.remaining())
    val g = 10.0.pow(gain / 20.0)
    var ch = 0
    while (input.remaining() >= 2) {
      var x = input.short / 32768.0
      if (measuring && ch == 0) {
        for (i in 0 until 4) { val y = bands[i].second.run(bands[i].first.run(x, 0), 0); energy[i] += y * y }
        samples++
      }
      if (on) {
        x = lp.run(pk.run(hp.run(x, ch), ch), ch) * g
        // soft limit to avoid clipping
        val a = abs(x)
        if (a > 0.8) x = sign(x) * (0.8 + 0.2 * tanh((a - 0.8) / 0.2))
      }
      out.putShort((x * 32767).toInt().coerceIn(-32768, 32767).toShort())
      ch = (ch + 1) % channels
    }
    out.flip()
  }

  override fun onFlush() { hp.clear(); pk.clear(); lp.clear(); bands.forEach { it.first.clear(); it.second.clear() } }
}

private const val SHARPEN = """
uniform shader image;
uniform float k;
half4 main(float2 p) {
  half4 c = image.eval(p);
  half3 n = image.eval(p + float2(1.5, 0)).rgb + image.eval(p - float2(1.5, 0)).rgb
          + image.eval(p + float2(0, 1.5)).rgb + image.eval(p - float2(0, 1.5)).rgb;
  return half4(clamp(c.rgb + k * (4.0 * c.rgb - n), 0.0, 1.0), c.a);
}
"""

class Enhancer(private val context: Context, val audio: VoiceProcessor, private val surface: () -> TextureView?) {
  private val prefs = context.getSharedPreferences("p", 0)
  private var picture = prefs.getBoolean("enPic", false)
  private var bright = prefs.getInt("enBr", 110)
  private var contrast = prefs.getInt("enCt", 110)
  private var color = prefs.getInt("enSa", 110)
  private var sharp = prefs.getInt("enSh", 30)
  private val handler = Handler(Looper.getMainLooper())

  init {
    audio.on = prefs.getBoolean("enAudio", false)
    audio.bass = prefs.getInt("enBass", 120); audio.voice = prefs.getInt("enVoice", 5)
    audio.hiss = prefs.getInt("enHiss", 10000); audio.gain = prefs.getInt("enGain", 3)
  }

  private fun save() {
    prefs.edit().putBoolean("enPic", picture).putInt("enBr", bright).putInt("enCt", contrast).putInt("enSa", color).putInt("enSh", sharp)
      .putBoolean("enAudio", audio.on).putInt("enBass", audio.bass).putInt("enVoice", audio.voice).putInt("enHiss", audio.hiss).putInt("enGain", audio.gain).apply()
  }

  fun applyPicture() {
    val v = surface() ?: return
    val paint = Paint()
    if (picture) {
      val m = ColorMatrix().apply { setSaturation(color / 100f) }
      val c = contrast / 100f
      val s = c * bright / 100f
      val t = 128f * (1 - c)
      m.postConcat(ColorMatrix(floatArrayOf(s, 0f, 0f, 0f, t, 0f, s, 0f, 0f, t, 0f, 0f, s, 0f, t, 0f, 0f, 0f, 1f, 0f)))
      paint.colorFilter = ColorMatrixColorFilter(m)
    }
    v.setLayerPaint(paint)
    if (Build.VERSION.SDK_INT >= 33) {
      v.setRenderEffect(if (picture && sharp > 0) {
        val shader = RuntimeShader(SHARPEN).apply { setFloatUniform("k", sharp / 200f) }
        RenderEffect.createRuntimeShaderEffect(shader, "image")
      } else null)
    }
  }

  private fun autoPicture() {
    val frame = surface()?.getBitmap(160, 90) ?: return toast(context.tr("فیلم را پخش کن", "Play the video first"))
    val px = IntArray(160 * 90)
    frame.getPixels(px, 0, 160, 0, 0, 160, 90)
    var mean = 0.0; var sq = 0.0; var sat = 0.0
    for (p in px) {
      val r = Color.red(p); val g = Color.green(p); val b = Color.blue(p)
      val y = (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255
      mean += y; sq += y * y; sat += (maxOf(r, g, b) - minOf(r, g, b)) / 255.0
    }
    mean /= px.size; sat /= px.size
    if (mean < 0.04) return toast(context.tr("صحنه خیلی تاریک است؛ صحنه‌ی دیگری را امتحان کن", "Scene too dark, try another"))
    val spread = sqrt(max(0.0, sq / px.size - mean * mean))
    bright = (100 + (0.42 - mean) * 120).toInt().coerceIn(90, 150)
    contrast = (100 + (0.22 - spread) * 180).toInt().coerceIn(100, 140)
    color = (100 + (0.22 - sat) * 100).toInt().coerceIn(100, 140)
    sharp = 30; picture = true
    applyPicture(); save(); show()
  }

  private fun autoAudio() {
    toast(context.tr("۵ ثانیه گوش می‌دهم…", "Listening for 5 seconds…"))
    audio.startMeasure()
    handler.postDelayed({
      if (audio.finishMeasure()) { audio.on = true; save(); toast(context.tr("صدا تنظیم شد", "Audio adjusted")) }
      else toast(context.tr("صدایی شنیده نشد؛ در صحنه‌ی گفتگو امتحان کن", "No sound heard, try a dialogue scene"))
    }, 5000)
  }

  private fun toast(s: String) = Toast.makeText(context, s, Toast.LENGTH_SHORT).show()

  fun show() {
    val d = context.resources.displayMetrics.density
    val pad = (20 * d).toInt()
    val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
    var dialog: AlertDialog? = null
    fun switch(t: String, on: Boolean, f: (Boolean) -> Unit) = box.addView(Switch(context).apply {
      text = t; textSize = 18f; isChecked = on
      setOnCheckedChangeListener { _, c -> f(c); save() }
    })
    fun button(t: String, f: () -> Unit) = box.addView(Button(context).apply { text = t; setOnClickListener { dialog?.dismiss(); f() } })
    fun slider(t: String, lo: Int, hi: Int, value: Int, f: (Int) -> Unit) {
      val title = TextView(context).apply { text = "$t: $value" }
      box.addView(title)
      box.addView(SeekBar(context).apply {
        max = hi - lo; progress = value - lo
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
          override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { if (user) { title.text = "$t: ${lo + p}"; f(lo + p); save() } }
          override fun onStartTrackingTouch(s: SeekBar) {}
          override fun onStopTrackingTouch(s: SeekBar) {}
        })
      })
    }
    switch(context.tr("بهبود صدا", "Enhance audio"), audio.on) { audio.on = it }
    button(context.tr("تنظیم خودکار صدا", "Auto audio")) { autoAudio() }
    slider(context.tr("حذف بم و همهمه", "Rumble cut (Hz)"), 40, 300, audio.bass) { audio.bass = it; audio.dirty = true }
    slider(context.tr("وضوح گفتگو", "Dialogue (dB)"), 0, 12, audio.voice) { audio.voice = it; audio.dirty = true }
    slider(context.tr("مرز حذف خش (کمتر = خش کمتر)", "Hiss cut (lower = less hiss)"), 3000, 16000, audio.hiss) { audio.hiss = it; audio.dirty = true }
    slider(context.tr("بلندی", "Gain (dB)"), 0, 12, audio.gain) { audio.gain = it }
    switch(context.tr("بهبود تصویر", "Enhance picture"), picture) { picture = it; applyPicture() }
    button(context.tr("تنظیم خودکار تصویر", "Auto picture")) { autoPicture() }
    slider(context.tr("روشنایی", "Brightness"), 70, 180, bright) { bright = it; applyPicture() }
    slider(context.tr("کنتراست", "Contrast"), 70, 180, contrast) { contrast = it; applyPicture() }
    slider(context.tr("رنگ", "Color"), 0, 200, color) { color = it; applyPicture() }
    if (Build.VERSION.SDK_INT >= 33) slider(context.tr("وضوح تصویر", "Sharpness"), 0, 100, sharp) { sharp = it; applyPicture() }
    dialog = AlertDialog.Builder(context).setView(ScrollView(context).apply { addView(box) }).show()
    dialog.window?.setDimAmount(0f)
  }
}
