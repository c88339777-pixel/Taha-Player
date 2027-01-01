package ir.myplayer

import android.content.Context
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer

// sound processing for VLC and MPV: Android's own effects on the engine's audio session
class Effects(private val context: Context, val session: Int) {
  private val prefs = context.getSharedPreferences("p", 0)
  private var dynamics: DynamicsProcessing? = null
  private var equalizerOrNull: Equalizer? = null
  private var booster: LoudnessEnhancer? = null
  var boost = 0.0
    private set

  var auto = prefs.getBoolean("enAlt", prefs.getBoolean("enAi", false) || prefs.getBoolean("enSmart", false))
  var manual = prefs.getBoolean("enAudio", false)
  var bass = prefs.getInt("enBass", 120)
  var voice = prefs.getInt("enVoice", 5)
  var hiss = prefs.getInt("enHiss", 10000)
  var gain = prefs.getInt("enGain", 3)

  val equalizer: Equalizer get() = equalizerOrNull ?: Equalizer(0, session).also { equalizerOrNull = it }
  val equalizerOn get() = equalizerOrNull?.enabled == true

  fun setBoost(db: Double) {
    runCatching {
      val l = booster ?: LoudnessEnhancer(session).also { booster = it }
      l.setTargetGain(Math.round(db * 100).toInt()); l.setEnabled(db > 0); boost = db
    }
  }

  // false when the phone has no such effect
  fun apply(): Boolean {
    prefs.edit().putBoolean("enAlt", auto).putBoolean("enAudio", manual).putInt("enBass", bass).putInt("enVoice", voice).putInt("enHiss", hiss).putInt("enGain", gain).apply()
    return runCatching {
      if (!auto && !manual) { dynamics?.setEnabled(false); return true }
      val d = dynamics ?: DynamicsProcessing(1, session, DynamicsProcessing.Config.Builder(
        DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2, true, 4, true, 1, false, 0, true).build()).also { dynamics = it }
      val eq = DynamicsProcessing.Eq(true, true, 4)
      val rumble = if (manual) bass.toFloat() else 90f
      val clarity = if (manual) voice.toFloat() else 4f
      val top = if (manual) hiss.toFloat() else 11000f
      eq.setBand(0, DynamicsProcessing.EqBand(true, rumble, -12f))
      eq.setBand(1, DynamicsProcessing.EqBand(true, 1500f, 0f))
      eq.setBand(2, DynamicsProcessing.EqBand(true, maxOf(top, 4000f).coerceAtMost(5000f), clarity))
      eq.setBand(3, DynamicsProcessing.EqBand(true, 20000f, if (top < 14000f) -6f else 0f))
      d.setPreEqAllChannelsTo(eq)
      val mbc = DynamicsProcessing.Mbc(true, true, 1)
      // automatic level: squeeze the distance between quiet talk and loud effects, then lift everything
      mbc.setBand(0, if (auto) DynamicsProcessing.MbcBand(true, 20000f, 10f, 400f, 3.5f, -28f, 8f, -70f, 1f, 0f, 11f)
        else DynamicsProcessing.MbcBand(true, 20000f, 10f, 200f, 1f, 0f, 0f, -90f, 1f, 0f, 0f))
      d.setMbcAllChannelsTo(mbc)
      d.setLimiterAllChannelsTo(DynamicsProcessing.Limiter(true, true, 0, 1f, 60f, 10f, -1f, 0f))
      d.setInputGainAllChannelsTo(if (manual) gain.toFloat() else 0f)
      d.setEnabled(true)
      true
    }.getOrDefault(false)
  }

  fun release() { dynamics?.release(); equalizerOrNull?.release(); booster?.release(); dynamics = null; equalizerOrNull = null; booster = null }
}
