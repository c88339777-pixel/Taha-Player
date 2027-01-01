package ir.myplayer

import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator

// short, quiet motion: fade with a small slide, and a slight press on buttons
private const val HIDING = "hiding"
private val ease = DecelerateInterpolator(1.6f)

val View.isShowing get() = visibility == View.VISIBLE && tag != HIDING

fun View.fadeIn(fromY: Float = 0f) {
  animate().cancel()
  if (visibility != View.VISIBLE) { alpha = 0f; translationY = fromY; visibility = View.VISIBLE }
  tag = null
  animate().alpha(1f).translationY(0f).setDuration(200).setInterpolator(ease)
}

fun View.fadeOut(toY: Float = 0f) {
  if (!isShowing) return
  tag = HIDING
  animate().cancel()
  animate().alpha(0f).translationY(toY).setDuration(170).setInterpolator(ease).withEndAction { visibility = View.GONE; tag = null }
}

fun View.pressable() = setOnTouchListener { v, e ->
  if (e.actionMasked == MotionEvent.ACTION_DOWN) v.animate().scaleX(0.9f).scaleY(0.9f).setDuration(90)
  else if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) v.animate().scaleX(1f).scaleY(1f).setDuration(140)
  false
}
