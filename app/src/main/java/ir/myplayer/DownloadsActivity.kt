package ir.myplayer

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.*
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.*

class DownloadsActivity : Activity() {
  private lateinit var page: LinearLayout
  private val handler = Handler(Looper.getMainLooper())
  private var shape = ""
  private val live = mutableListOf<() -> Unit>()
  private val tick = object : Runnable { override fun run() { refresh(); handler.postDelayed(this, 700) } }

  override fun onCreate(b: Bundle?) {
    applyLook()
    super.onCreate(b)
    Downloads.load(this)
    PrismDownloads.load(this)
    PrismDownloads.recover(this)
    page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(10), dp(16), dp(28)) }
    setContentView(ScrollView(this).apply { addView(page) })
    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
      requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    if (b == null) intent.getStringExtra("add")?.let { Downloads.add(this, it) }
  }

  override fun onResume() { super.onResume(); shape = ""; handler.post(tick) }
  override fun onPause() { super.onPause(); handler.removeCallbacks(tick) }

  // a row of rounded buttons in the app's own style; the chosen one is filled with the player color
  private fun segments(names: List<String>, pick: (Int) -> Unit): LinearLayout {
    val row = LinearLayout(this)
    val items = names.map { label(it, 14f) }
    fun paint(chosen: Int) = items.forEachIndexed { i, v ->
      v.setTextColor(if (i == chosen) 0xFF050806.toInt() else ACCENT)
      v.background = GradientDrawable().apply {
        setColor(if (i == chosen) ACCENT else (ACCENT and 0xFFFFFF) or (0x22 shl 24))
        cornerRadius = dp(16).toFloat()
      }
    }
    items.forEachIndexed { i, v ->
      v.gravity = Gravity.CENTER
      v.textAlignment = View.TEXT_ALIGNMENT_GRAVITY
      v.setTypeface(null, Typeface.BOLD)
      v.setOnClickListener { paint(i); pick(i) }
      row.addView(v, LinearLayout.LayoutParams(0, dp(48), 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
    }
    paint(0)
    return row
  }

  private fun ask() {
    val input = field("", "https://…/film.mp4").apply {
      textDirection = View.TEXT_DIRECTION_LTR
      inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
    }
    sheet(tr("دانلود از لینک", "Download a link")) { box, d ->
      box.addView(input, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(8), 0, dp(8), dp(8)) })
      var engine = 0
      var connections = 8
      val counts = listOf(8, 16, 32)
      val countRow = segments(counts.map { "$it " + tr("اتصال", "conn") }) { connections = counts[it] }
      countRow.visibility = View.GONE
      val engineRow = segments(listOf(tr("دانلودر Xylen", "Xylen"), "Prism")) {
        engine = it
        countRow.visibility = if (it == 1) View.VISIBLE else View.GONE
      }
      box.addView(engineRow, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(4), 0, dp(4), dp(8)) })
      box.addView(countRow, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(4), 0, dp(4), dp(8)) })
      actions(box, d, tr("دانلود", "Download") to {
        val address = input.text.toString().trim()
        if (Uri.parse(address).scheme?.lowercase() in listOf("http", "https")) {
          runCatching {
            if (engine == 1) PrismDownloads.add(this, address, connections)
            else Downloads.add(this, address)
            refresh()
          }.onFailure { Toast.makeText(this, it.message ?: "Download error", Toast.LENGTH_LONG).show() }
        } else Toast.makeText(this, tr("آدرس باید با http یا https شروع شود", "The address must start with http or https"), Toast.LENGTH_LONG).show()
      }, tr("انصراف", "Cancel") to {})
    }
  }

  private fun button(path: String, about: String, f: () -> Unit) = ImageView(this).apply {
    setImageDrawable(Icon(path).tint(ACCENT)); setPadding(dp(12), dp(12), dp(12), dp(12)); contentDescription = about; setOnClickListener { f() }
  }

  private fun refresh() {
    PrismDownloads.updateSnapshots(this)
    val now = Downloads.list.joinToString { "${System.identityHashCode(it)}${it.state}" } +
      PrismDownloads.list.joinToString { "${it.id}${it.state}${it.uri}" } + "."
    if (now != shape) { shape = now; build() }
    live.forEach { it() }
  }

  private fun build() {
    live.clear()
    page.removeAllViews()
    val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    head.addView(button(if (isFa) "M 9 5 L 16 12 L 9 19" else "M 15 5 L 8 12 L 15 19", tr("بازگشت", "Back")) { finish() }, dp(48), dp(48))
    head.addView(label(tr("دانلودها", "Downloads"), 26f).apply { setTypeface(null, Typeface.BOLD); setPaddingRelative(dp(8), 0, 0, 0) }, LinearLayout.LayoutParams(0, -2, 1f))
    head.addView(button("M 12 5 L 12 19 M 5 12 L 19 12", tr("لینک تازه", "New link")) { ask() }, dp(48), dp(48))
    page.addView(head)
    if (Downloads.list.isEmpty() && PrismDownloads.list.isEmpty()) page.addView(label(tr("با دکمه‌ی + لینک فایل را وارد کن", "Press + and enter the address of a file"), 14f).apply { alpha = .6f; setPadding(dp(8), dp(24), dp(8), 0) })
    Downloads.list.forEach { t ->
      val card = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL; setPaddingRelative(dp(16), dp(12), dp(4), dp(12))
        background = GradientDrawable().apply { setColor((ACCENT and 0xFFFFFF) or (0x14 shl 24)); cornerRadius = dp(20).toFloat() }
      }
      val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
      val name = label("", 15f).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
      val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { progressTintList = android.content.res.ColorStateList.valueOf(ACCENT) }
      val info = label("", 12f).apply { alpha = .75f }
      col.addView(name); col.addView(bar, -1, dp(12)); col.addView(info)
      card.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
      when (t.state) {
        "running" -> card.addView(button("M 9 6 L 9 18 M 15 6 L 15 18", tr("توقف", "Pause")) { Downloads.pause(t); refresh() }, dp(48), dp(48))
        "done" -> card.addView(button("M 8 5 L 19 12 L 8 19 Z", tr("پخش", "Play")) { play(t) }, dp(48), dp(48))
        else -> card.addView(button("M 12 4 L 12 16 M 7 11 L 12 16 L 17 11 M 5 20 L 19 20", tr("ادامه", "Resume")) { Downloads.start(this, t); refresh() }, dp(48), dp(48))
      }
      card.addView(button("M 7 7 L 17 17 M 17 7 L 7 17", tr("برداشتن", "Remove")) {
        sheet(if (t.state == "done") tr("از فهرست برداشته شود؟ فایل می‌ماند", "Remove from the list? The file stays") else tr("دانلود لغو شود؟", "Cancel this download?")) { box, d ->
          actions(box, d, tr("بله", "Yes") to { Downloads.remove(t); refresh() }, tr("خیر", "No") to {})
        }
      }, dp(48), dp(48))
      page.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
      live += {
        name.text = t.name
        val done = t.done
        val percent = if (t.total > 0) (done * 100 / t.total).toInt() else 0
        bar.isIndeterminate = t.state == "running" && t.total <= 0
        bar.progress = if (t.state == "done") 100 else percent
        info.text = when (t.state) {
          "done" -> Downloads.size(t.total) + "  •  " + tr("تمام شد", "Finished")
          "error" -> t.error
          else -> Downloads.size(done) + (if (t.total > 0) " / " + Downloads.size(t.total) + "  •  $percent٪" else "") + "  •  " +
            (if (t.state == "running") Downloads.size(t.speed) + "/s" else tr("متوقف", "Paused"))
        }
      }
    }
    PrismDownloads.list.forEach { t ->
      val card = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL; setPaddingRelative(dp(16), dp(12), dp(4), dp(12))
        background = GradientDrawable().apply { setColor((ACCENT and 0xFFFFFF) or (0x14 shl 24)); cornerRadius = dp(20).toFloat() }
      }
      val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
      val name = label("", 15f).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
      val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { progressTintList = android.content.res.ColorStateList.valueOf(ACCENT) }
      val info = label("", 12f).apply { alpha = .75f }
      col.addView(name); col.addView(bar, -1, dp(12)); col.addView(info)
      card.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
      when (t.state) {
        "importing" -> { }
        "probing", "downloading", "finalizing", "merging", "running" -> card.addView(button("M 9 6 L 9 18 M 15 6 L 15 18", tr("توقف", "Pause")) {
          runCatching { PrismDownloads.pause(t); refresh() }.onFailure { Toast.makeText(this, it.message ?: "Prism error", Toast.LENGTH_LONG).show() }
        }, dp(48), dp(48))
        "done" -> card.addView(button("M 8 5 L 19 12 L 8 19 Z", tr("پخش", "Play")) { play(t) }, dp(48), dp(48))
        else -> card.addView(button("M 12 4 L 12 16 M 7 11 L 12 16 L 17 11 M 5 20 L 19 20", tr("ادامه", "Resume")) {
          runCatching { PrismDownloads.start(this, t); refresh() }.onFailure { Toast.makeText(this, it.message, Toast.LENGTH_LONG).show() }
        }, dp(48), dp(48))
      }
      card.addView(button("M 7 7 L 17 17 M 17 7 L 7 17", tr("برداشتن", "Remove")) {
        sheet(tr("این دانلود از فهرست برداشته شود؟", "Remove this download?")) { box, d ->
          actions(box, d, tr("بله", "Yes") to { PrismDownloads.remove(t); refresh() }, tr("خیر", "No") to {})
        }
      }, dp(48), dp(48))
      page.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
      live += {
        name.text = "PRISM  •  " + t.name
        val percent = if (t.total > 0) (t.downloaded * 100 / t.total).toInt().coerceIn(0, 100) else 0
        bar.isIndeterminate = t.state in listOf("probing", "downloading", "finalizing", "merging") && t.total <= 0
        bar.progress = if (t.state == "done") 100 else percent
        info.text = when (t.state) {
          "done" -> Downloads.size(t.total.coerceAtLeast(t.downloaded)) + "  •  " + tr("تمام شد", "Finished")
          "importing" -> tr("در حال انتقال به پوشهٔ دانلودها…", "Saving to Downloads…")
          "merging" -> tr("در حال نهایی‌سازی فایل…", "Finalizing file…")
          "error", "failed" -> t.error
          else -> Downloads.size(t.downloaded) + (if (t.total > 0) " / " + Downloads.size(t.total) + "  •  $percent٪" else "") +
            "  •  " + (if (t.speed > 0) Downloads.size(t.speed) + "/s" else tr("متوقف", "Paused")) +
            (if (t.targetConnections > 0) "  •  ${t.activeConnections}/${t.targetConnections} conn" else "")
        }
      }
    }
  }

  private fun play(t: PrismTask) {
    val uri = Uri.parse(t.uri)
    if (t.mime.startsWith("video/") || t.mime.startsWith("audio/"))
      startActivity(Intent(this, PlayerActivity::class.java).putParcelableArrayListExtra("uris", arrayListOf(uri)).putExtra("i", 0))
    else runCatching { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, t.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
  }

  private fun play(t: Task) {
    val uri = Uri.parse(t.uri)
    if (t.mime.startsWith("video/") || t.mime.startsWith("audio/"))
      startActivity(Intent(this, PlayerActivity::class.java).putParcelableArrayListExtra("uris", arrayListOf(uri)).putExtra("i", 0))
    else runCatching { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, t.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
  }
}
