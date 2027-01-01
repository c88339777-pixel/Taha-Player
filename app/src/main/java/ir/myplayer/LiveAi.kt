package ir.myplayer

import android.content.Context
import java.nio.ByteBuffer
import kotlin.math.*

// Watches the sound while it plays. The Silero network says when somebody is talking:
// speech is brought to an even, clear level and loud effects are held back.
class LiveAi(context: Context) {
  private val voice = Voice(context)
  private val frame = FloatArray(512)
  private var filled = 0
  private var sum = 0f
  private var count = 0
  private var clock = 0.0

  private var speech = 0f       // how sure we are that this is dialogue
  private var spoken = 0.08     // typical loudness of the dialogue in this film
  private var level = 0.0       // loudness right now
  private var gain = 1.0
  private var mix = 0.0         // how much clarity filtering is applied
  private var rate = 0
  private var down = 0.0; private var up = 0.0; private var meter = 0.0; private var fade = 0.0
  private var bq = DoubleArray(5)
  private val x1 = DoubleArray(8); private val x2 = DoubleArray(8); private val y1 = DoubleArray(8); private val y2 = DoubleArray(8)
  private var low = DoubleArray(8)
  private var lowCoef = 0.0
  private val samples = DoubleArray(8)

  fun close() { runCatching { voice.close() } }

  private fun coef(seconds: Double) = 1 - exp(-1.0 / (seconds * rate))

  fun reset() {
    voice.reset(); filled = 0; sum = 0f; count = 0; clock = 0.0; speech = 0f; level = 0.0; mix = 0.0
    x1.fill(0.0); x2.fill(0.0); y1.fill(0.0); y2.fill(0.0); low.fill(0.0)
  }

  private fun setup(r: Int) {
    rate = r
    down = coef(0.04); up = coef(0.7); meter = coef(0.1); fade = coef(0.15)
    lowCoef = 1 - exp(-2 * PI * 110 / r)
    // presence boost: 2.8 kHz, +5 dB
    val w = 2 * PI * min(2800.0, r * 0.45) / r
    val alpha = sin(w) / 1.6
    val a = 10.0.pow(5.0 / 40)
    val a0 = 1 + alpha / a
    bq = doubleArrayOf((1 + alpha * a) / a0, -2 * cos(w) / a0, (1 - alpha * a) / a0, -2 * cos(w) / a0, (1 - alpha / a) / a0)
  }

  private fun listen(mono: Float) {
    // down to 16 kHz by averaging, whatever the film's rate is
    sum += mono; count++
    clock += 16000.0
    if (clock < rate) return
    val value = sum / count
    sum = 0f; count = 0
    while (clock >= rate) {
      clock -= rate
      frame[filled++] = value
      if (filled == frame.size) {
        filled = 0
        val p = runCatching { voice.next(frame) }.getOrDefault(0f)
        // react quickly to the first word, let go slowly between words
        speech = if (p > speech) p else max(p, speech * 0.94f)
        var energy = 0.0
        for (s in frame) energy += s * s.toDouble()
        val loud = sqrt(energy / frame.size)
        if (p > 0.6f && loud > 0.004) spoken += 0.02 * (loud - spoken)
      }
    }
  }

  fun process(input: ByteBuffer, out: ByteBuffer, channels: Int, sampleRate: Int) {
    if (sampleRate != rate) setup(sampleRate)
    while (input.remaining() >= channels * 2) {
      var mono = 0.0
      for (c in 0 until channels) { samples[c] = input.short / 32768.0; mono += samples[c] }
      mono /= channels
      listen(mono.toFloat())
      var power = 0.0
      for (c in 0 until channels) power = max(power, samples[c] * samples[c])
      level += meter * (power - level)
      val now = sqrt(level)

      val talking = speech > 0.5f
      var target = (0.16 / spoken).coerceIn(0.8, 4.0)
      // explosions and loud music must not jump out above the dialogue
      val ceiling = if (talking) 0.35 else 0.22
      if (now * target > ceiling) target = max(0.35, ceiling / now)
      gain += (if (target < gain) down else up) * (target - gain)
      mix += fade * ((if (talking) 1.0 else 0.0) - mix)

      for (c in 0 until channels) {
        val x = samples[c]
        low[c] += lowCoef * (x - low[c])
        val y = bq[0] * x + bq[1] * x1[c] + bq[2] * x2[c] - bq[3] * y1[c] - bq[4] * y2[c]
        x2[c] = x1[c]; x1[c] = x; y2[c] = y1[c]; y1[c] = y
        // during speech: clearer consonants and less rumble
        var v = (x + mix * (y - x - low[c] * 0.7)) * gain
        val a = abs(v)
        if (a > 0.8) v = sign(v) * (0.8 + 0.2 * tanh((a - 0.8) / 0.2))
        out.putShort((v * 32767).toInt().coerceIn(-32768, 32767).toShort())
      }
    }
    while (input.hasRemaining()) out.put(input.get())
  }
}
