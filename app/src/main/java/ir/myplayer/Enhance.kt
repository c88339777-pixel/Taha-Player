package ir.myplayer

import android.content.Context
import android.graphics.*
import android.os.Handler
import android.os.Looper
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

  @Volatile var smart = false
  // neural network mode: follows speech through the whole film
  @Volatile var ai = false
  @Volatile var live: LiveAi? = null
  private val low = Biquad(); private val presence = Biquad(); private val high = Biquad()
  private var eLow = 0.0; private var ePres = 0.0; private var eHigh = 0.0
  private var level = 0.0; private var auto = 1.0; private var tick = 0

  private fun coef(seconds: Double) = 1 - exp(-1.0 / (seconds * inputAudioFormat.sampleRate))

  // follows the film: tone changes slowly, loudness drops fast and rises slowly
  private fun adapt(mono: Double) {
    val r = inputAudioFormat.sampleRate
    val l = low.run(mono, 0); val p = presence.run(mono, 0); val h = high.run(mono, 0)
    val slow = coef(1.0)
    eLow += slow * (l * l - eLow); ePres += slow * (p * p - ePres); eHigh += slow * (h * h - eHigh)
    level += coef(0.2) * (mono * mono - level)
    val rms = sqrt(level)
    val target = if (rms < 0.01) 1.0 else (0.12 / rms).coerceIn(0.5, 2.8)
    auto += coef(if (target < auto) 0.03 else 1.5) * (target - auto)
    if (++tick < r / 10) return
    tick = 0
    if (eLow < 1e-6) return
    val muffled = -10 * log10((ePres + 1e-12) / eLow)
    val hissy = 10 * log10((eHigh + 1e-12) / (ePres + 1e-12))
    pk.peak(2500.0, ((muffled - 8) * 0.5).coerceIn(0.0, 7.0), r)
    lp.lowPass((11000 - (hissy + 6) * 400).coerceIn(6000.0, 13000.0), r)
  }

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
    low.lowPass(500.0, r); presence.peak(3000.0, 0.0, r); presence.highPass(2000.0, r); high.highPass(6000.0, r)
    if (smart) { hp.highPass(90.0, r); pk.peak(2500.0, 2.0, r); lp.lowPass(11000.0, r) }
    val edges = arrayOf(40.0 to 200.0, 300.0 to 1500.0, 1800.0 to 4000.0, 6000.0 to 12000.0)
    for (i in 0 until 4) { bands[i].first.highPass(edges[i].first, r); bands[i].second.lowPass(edges[i].second, r) }
  }

  override fun queueInput(input: ByteBuffer) {
    // the sink also hands over the shared empty buffer, which must not be copied into itself
    if (!input.hasRemaining()) return
    if (dirty) update()
    val channels = inputAudioFormat.channelCount
    val out = replaceOutputBuffer(input.remaining())
    // nothing to change: copy the block as is and leave the CPU to the video
    val neural = if (ai) live else null
    if (neural != null) { neural.process(input, out, channels, inputAudioFormat.sampleRate); out.flip(); return }
    if (!on && !smart && !measuring) { out.put(input); out.flip(); return }
    val g = 10.0.pow(gain / 20.0)
    var ch = 0
    while (input.remaining() >= 2) {
      var x = input.short / 32768.0
      if (measuring && ch == 0) {
        for (i in 0 until 4) { val y = bands[i].second.run(bands[i].first.run(x, 0), 0); energy[i] += y * y }
        samples++
      }
      if (smart) {
        if (ch == 0) adapt(x)
        x = lp.run(pk.run(hp.run(x, ch), ch), ch) * auto * g
        val a = abs(x)
        if (a > 0.8) x = sign(x) * (0.8 + 0.2 * tanh((a - 0.8) / 0.2))
      } else if (on) {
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

  override fun onFlush() { live?.reset(); low.clear(); presence.clear(); high.clear(); eLow = 0.0; ePres = 0.0; eHigh = 0.0; level = 0.0; auto = 1.0; hp.clear(); pk.clear(); lp.clear(); bands.forEach { it.first.clear(); it.second.clear() } }
}

class Enhancer(private val context: Context, val audio: VoiceProcessor, private val panel: SidePanel,
  private val grab: (Int, Int, (Bitmap?) -> Unit) -> Unit, private val switchSurface: () -> Unit) {
  private val prefs = context.getSharedPreferences("p", 0)
  private var picture = prefs.getBoolean("enPic", false)
  private var bright = prefs.getInt("enBr", 110)
  private var contrast = prefs.getInt("enCt", 110)
  private var color = prefs.getInt("enSa", 110)
  private var sharp = prefs.getInt("enSh", 30)
  private val handler = Handler(Looper.getMainLooper())

  init {
    audio.on = prefs.getBoolean("enAudio", false)
    audio.smart = prefs.getBoolean("enSmart", false)
    if (prefs.getBoolean("enAi", false)) startAi()
    audio.bass = prefs.getInt("enBass", 120); audio.voice = prefs.getInt("enVoice", 5)
    audio.hiss = prefs.getInt("enHiss", 10000); audio.gain = prefs.getInt("enGain", 3)
  }

  private fun startAi() {
    if (audio.live == null) audio.live = runCatching { LiveAi(context) }.getOrNull()
    audio.ai = audio.live != null
    if (!audio.ai) toast(context.tr("هوش مصنوعی روی این گوشی اجرا نشد", "The AI could not start on this phone"))
  }

  private fun save() {
    prefs.edit().putBoolean("enPic", picture).putInt("enBr", bright).putInt("enCt", contrast).putInt("enSa", color).putInt("enSh", sharp)
      .putBoolean("enAudio", audio.on).putBoolean("enSmart", audio.smart).putInt("enBass", audio.bass).putInt("enVoice", audio.voice).putInt("enHiss", audio.hiss).putInt("enGain", audio.gain).apply()
  }

  fun applyPicture() {
    Fx.on = picture
    Fx.bright = bright / 100f; Fx.contrast = contrast / 100f; Fx.sat = color / 100f; Fx.sharp = sharp / 200f
  }

  private fun autoPicture() {
    Fx.on = false // measure the original picture, not the enhanced one
    handler.postDelayed({ grab(160, 90) { if (it == null) toast(context.tr("فیلم را پخش کن", "Play the video first")) else tune(it); applyPicture() } }, 200)
  }

  private fun tune(frame: Bitmap) {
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
    applyPicture(); save(); show(); switchSurface()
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
    panel.open(context.tr("بهبود صدا و تصویر", "Enhance"))
    fun slider(t: String, lo: Int, hi: Int, value: Int, set: (Int) -> Unit) = panel.slider(t, lo, hi, value) { set(it); save() }
    panel.toggle(context.tr("تنظیم صدا با هوش مصنوعی (کل فیلم)", "AI sound (whole film)"), audio.ai) {
      if (it) startAi() else audio.ai = false
      prefs.edit().putBoolean("enAi", audio.ai).apply()
    }
    panel.toggle(context.tr("صدای هوشمند (خودکار برای همه‌ی صحنه‌ها)", "Smart audio"), audio.smart) { audio.smart = it; audio.dirty = true; save() }
    panel.toggle(context.tr("بهبود صدا", "Enhance audio"), audio.on) { audio.on = it; save() }
    panel.chips(listOf(context.tr("تنظیم خودکار صدا", "Auto audio")), -1, 1) { panel.close(); autoAudio() }
    slider(context.tr("حذف همهمه", "Rumble cut"), 20, 1000, audio.bass) { audio.bass = it; audio.dirty = true }
    slider(context.tr("وضوح گفتگو", "Dialogue"), -12, 24, audio.voice) { audio.voice = it; audio.dirty = true }
    slider(context.tr("مرز خش", "Hiss limit"), 1000, 20000, audio.hiss) { audio.hiss = it; audio.dirty = true }
    slider(context.tr("بلندی", "Gain"), -12, 24, audio.gain) { audio.gain = it }
    panel.divider()
    panel.chips(context.lookNames(), context.colorLook(), 3) { i ->
      context.setColorLook(i)
      picture = i != 0; bright = LOOKS[i][0]; contrast = LOOKS[i][1]; color = LOOKS[i][2]; sharp = LOOKS[i][3]
      applyPicture(); show(); switchSurface()
    }
    panel.toggle(context.tr("بهبود تصویر", "Enhance picture"), picture) { picture = it; applyPicture(); save(); switchSurface() }
    panel.chips(listOf(context.tr("تنظیم خودکار تصویر", "Auto picture")), -1, 1) { autoPicture() }
    slider(context.tr("روشنایی", "Brightness"), 0, 300, bright) { bright = it; applyPicture() }
    slider(context.tr("کنتراست", "Contrast"), 0, 300, contrast) { contrast = it; applyPicture() }
    slider(context.tr("رنگ", "Color"), 0, 300, color) { color = it; applyPicture() }
    slider(context.tr("وضوح تصویر", "Sharpness"), 0, 100, sharp) { sharp = it; applyPicture() }
  }
}
