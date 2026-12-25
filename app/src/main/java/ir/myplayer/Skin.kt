package ir.myplayer

import android.app.AlertDialog
import android.content.Context

// player color themes: accent for controls, base for the tint of bars and panels (RGB only)
class Skin(val fa: String, val en: String, val accent: Int, private val base: Int) {
  fun tint(alpha: Int) = (alpha shl 24) or base
  val bar get() = tint(0xB0)
}

val SKINS = listOf(
  Skin("آبی (MX)", "Blue (MX)", 0xFF3B9EFF.toInt(), 0x000000),
  Skin("سبز دومزدی", "Doomsday green", 0xFF00E676.toInt(), 0x04120A),
  Skin("بنفش", "Purple", 0xFFB07CFF.toInt(), 0x12081F),
  Skin("قرمز", "Red", 0xFFFF4D5E.toInt(), 0x17060A),
  Skin("نارنجی", "Orange", 0xFFFF9422.toInt(), 0x140B02),
  Skin("طلایی", "Gold", 0xFFF2C14E.toInt(), 0x120E04),
  Skin("صورتی", "Pink", 0xFFFF6FAE.toInt(), 0x170711),
  Skin("فیروزه‌ای", "Teal", 0xFF2DD4BF.toInt(), 0x03110F)
)

var skin = SKINS[0]
  private set

val ACCENT: Int get() = skin.accent

fun Context.loadSkin() {
  skin = SKINS[getSharedPreferences("p", 0).getInt("skin", 0).coerceIn(0, SKINS.lastIndex)]
}

fun Context.pickSkin(done: () -> Unit) {
  val prefs = getSharedPreferences("p", 0)
  AlertDialog.Builder(this).setTitle(tr("رنگ پلیر", "Player color"))
    .setSingleChoiceItems(SKINS.map { tr(it.fa, it.en) }.toTypedArray(), SKINS.indexOf(skin)) { dialog, i ->
      prefs.edit().putInt("skin", i).apply(); dialog.dismiss(); done()
    }.show()
}
