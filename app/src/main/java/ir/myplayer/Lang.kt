package ir.myplayer

import android.content.Context
import java.util.Locale

val Context.isFa: Boolean
  get() = getSharedPreferences("p", 0).getString("lang", Locale.getDefault().language) == "fa"

fun Context.tr(fa: String, en: String) = if (isFa) fa else en
