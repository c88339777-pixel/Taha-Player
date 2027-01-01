package ir.myplayer

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.*
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.LruCache
import android.util.Size
import android.view.*
import android.widget.*
import java.util.concurrent.Executors

class Video(val uri: Uri, val name: String, val folder: String, val dur: Long, val size: Long, val added: Long)

// a folder in the player color with the number of videos on its front
class FolderIcon(private val accent: Int, private val count: Int, private val face: Typeface?) : Drawable() {
  private val p = Paint(Paint.ANTI_ALIAS_FLAG)
  override fun draw(c: Canvas) {
    val w = bounds.width().toFloat()
    val h = bounds.height().toFloat()
    val r = h * .18f
    p.shader = null; p.color = (accent and 0xFFFFFF) or (0x70 shl 24)
    c.drawRoundRect(w * .06f, 0f, w * .52f, h * .5f, r * .6f, r * .6f, p)
    c.drawRoundRect(w * .06f, h * .1f, w * .94f, h * .8f, r, r, p)
    p.color = -0x1
    p.shader = LinearGradient(0f, h * .24f, w, h, accent, (accent and 0xFFFFFF) or (0x99 shl 24), Shader.TileMode.CLAMP)
    c.drawRoundRect(0f, h * .24f, w, h, r, r, p)
    p.shader = null
  }
  override fun setAlpha(a: Int) {}
  override fun setColorFilter(f: ColorFilter?) {}
  @Deprecated("opacity") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

class MainActivity : Activity() {
  private val prefs by lazy { getSharedPreferences("p", 0) }
  private var all = listOf<Video>()
  private var folder: String? = null
  private val chosen = linkedMapOf<Uri, Video>()
  private lateinit var picks: LinearLayout
  private lateinit var buttons: LinearLayout
  private var visible = listOf<Video>()
  private var query = ""
  private var shown = ""
  private lateinit var plus: ImageView
  private lateinit var screen: FrameLayout
  private lateinit var grid: GridView
  private lateinit var title: TextView
  private lateinit var resume: TextView
  private val cache = LruCache<Uri, Bitmap>(80)
  private val pool = Executors.newFixedThreadPool(2)
  private val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE

  private fun round(color: Int, r: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }
  private fun text(s: String, sp: Float) = TextView(this).apply { text = s; textSize = sp }

  override fun onCreate(b: Bundle?) {
    applyLook()
    shown = lookKey()
    super.onCreate(b)
    folder = b?.getString("folder")

    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(20), dp(14), dp(8), dp(12)) }
    title = text("", 26f).apply { setTypeface(null, Typeface.BOLD); maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    top.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
    val search = field("", tr("نام فیلم…", "Name of a video…")).apply { background = null; setPadding(dp(12), dp(12), dp(12), dp(12)) }
    val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE; setPaddingRelative(dp(16), 0, dp(4), 0)
      background = round((ACCENT and 0xFFFFFF) or (0x1F shl 24), 24) }
    bar.addView(ImageView(this).apply { setImageDrawable(Icon(Icon.SEARCH).tint(ACCENT)) }, dp(20), dp(20))
    bar.addView(search, LinearLayout.LayoutParams(0, -2, 1f))
    bar.addView(ImageView(this).apply { setImageDrawable(Icon("M 7 7 L 17 17 M 17 7 L 7 17").tint(ACCENT)); setPadding(dp(14), dp(14), dp(14), dp(14))
      contentDescription = tr("بستن", "Close"); setOnClickListener { search.setText(""); bar.visibility = View.GONE
        getSystemService(android.view.inputmethod.InputMethodManager::class.java).hideSoftInputFromWindow(search.windowToken, 0) } }, dp(48), dp(48))
    fun icon(s: String, label: String, f: () -> Unit) = top.addView(ImageView(this).apply {
      setImageDrawable(Icon(s).tint(ACCENT)); setPadding(dp(12), dp(12), dp(12), dp(12)); contentDescription = label; setOnClickListener { f() } }, dp(48), dp(48))
    icon(Icon.SEARCH, tr("جست‌وجو", "Search")) {
      if (bar.visibility == View.GONE) { bar.visibility = View.VISIBLE; search.requestFocus()
        getSystemService(android.view.inputmethod.InputMethodManager::class.java).showSoftInput(search, 0) }
      else { search.setText(""); bar.visibility = View.GONE }
    }
    // folders and files each remember their own layout
    icon(Icon.GRID, tr("نما", "View")) { val key = if (folder == null && query.isEmpty()) "folderGrid" else "grid"; prefs.edit().putBoolean(key, !prefs.getBoolean(key, folder != null)).apply(); show() }
    icon(Icon.TUNE, tr("تنظیمات", "Settings")) {
      startActivity(Intent(this, SettingsActivity::class.java))
      @Suppress("DEPRECATION") overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }
    search.addTextChangedListener(object : TextWatcher {
      override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
      override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
      override fun afterTextChanged(s: Editable?) { query = s.toString(); show() }
    })

    grid = GridView(this).apply { verticalSpacing = dp(6); horizontalSpacing = dp(10); setPadding(dp(16), 0, dp(16), dp(96)); clipToPadding = false }
    root.addView(top)
    root.addView(bar, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), 0, dp(16), dp(10)) })
    root.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
    // the floating button that picks up the last video where it was left
    resume = text(tr("ادامه", "Resume"), 16f).apply {
      setTypeface(null, Typeface.BOLD); setTextColor(0xFF0B0F14.toInt()); gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(20), dp(16), dp(24), dp(16)); compoundDrawablePadding = dp(10); elevation = dp(6).toFloat()
      background = round(ACCENT, 20)
      val mark = Icon(Icon.PLAY, true).tint(0xFF0B0F14.toInt()).apply { setBounds(0, 0, dp(22), dp(22)) }
      setCompoundDrawablesRelative(mark, null, null, null)
      setOnClickListener { prefs.getString("last", null)?.let { play(arrayListOf(Uri.parse(it)), 0) } }
    }
    screen = FrameLayout(this)
    screen.addView(root, FrameLayout.LayoutParams(-1, -1))
    // opening a file or a link stays one tap away, next to Resume
    plus = ImageView(this).apply {
      setImageDrawable(Icon("M 12 5 L 12 19 M 5 12 L 19 12").tint(ACCENT)); setPadding(dp(15), dp(15), dp(15), dp(15)); elevation = dp(6).toFloat()
      background = round(mix(0xFF1B212B.toInt(), ACCENT, .18f), 20); contentDescription = tr("باز کردن", "Open")
      setOnClickListener {
        options(tr("باز کردن", "Open"), listOf(tr("انتخاب فایل", "Open file"), tr("پخش لینک", "Play a link"), tr("دانلودها", "Downloads"), tr("سینما", "Cinema"), tr("سرعت انیمیشن", "Animation speed")), listOf(Icon.OPEN, Icon.LINK, "M 12 4 L 12 16 M 7 11 L 12 16 L 17 11 M 5 20 L 19 20",
          "M 4 10 L 20 10 L 20 20 L 4 20 Z M 4 10 L 3 6 L 18 3 L 19 7 Z M 8 5 L 10 9 M 13 4 L 15 8", "M 13 3 L 5 14 L 11 14 L 10 21 L 19 10 L 13 10 Z")) { w ->
          if (w == 2) startActivity(Intent(this@MainActivity, DownloadsActivity::class.java))
          else if (w == 3) startActivity(Intent(this@MainActivity, CinemaActivity::class.java))
          else if (w == 4) chooseSpeed()
          else if (w == 0) startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("video/*").addCategory(Intent.CATEGORY_OPENABLE), 2) else openLink()
        }
      }
    }
    buttons = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false }
    buttons.addView(plus, dp(54), dp(54))
    buttons.addView(resume, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
    screen.addView(buttons, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { marginEnd = dp(20); bottomMargin = dp(24) })
    // shown while several videos are being picked
    picks = LinearLayout(this).apply { setPadding(dp(8), dp(8), dp(8), dp(8)); elevation = dp(8).toFloat(); visibility = View.GONE
      background = round(mix(0xFF1B212B.toInt(), ACCENT, .18f), 24) }
    fun act(d: String, s: String, f: () -> Unit) = picks.addView(text(s, 12f).apply {
      gravity = Gravity.CENTER; setTextColor(Color.WHITE); setPadding(dp(4), dp(6), dp(4), dp(6))
      setCompoundDrawables(null, Icon(d).tint(ACCENT).apply { setBounds(0, 0, dp(22), dp(22)) }, null, null)
      setOnClickListener { f() }
    }, LinearLayout.LayoutParams(0, -2, 1f))
    act("M 5 12 L 10 17 L 19 7", tr("همه", "All")) { visible.forEach { chosen[it.uri] = it }; show() }
    act("M 12 15 L 12 4 M 8 8 L 12 4 L 16 8 M 5 13 L 5 20 L 19 20 L 19 13", tr("اشتراک", "Share")) { shareAll() }
    act("M 5 7 L 19 7 M 9 7 L 9 4 L 15 4 L 15 7 M 7 7 L 8 20 L 16 20 L 17 7", tr("حذف", "Delete")) { deleteAll() }
    act("M 7 7 L 17 17 M 17 7 L 7 17", tr("لغو", "Cancel")) { chosen.clear(); show() }
    screen.addView(picks, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(dp(16), 0, dp(16), dp(20)) })
    setContentView(screen)
    if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(perm), 1)
    if (b == null) offerCrash()
  }

  override fun onSaveInstanceState(b: Bundle) { super.onSaveInstanceState(b); b.putString("folder", folder) }
  private fun mix(a: Int, b: Int, t: Float) = Color.rgb(
    (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(), (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(),
    (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt())
  override fun onResume() {
    super.onResume()
    // the color may have been changed from inside the player
    loadSkin()
    if (shown != lookKey()) { recreate(); return }
    show(); refreshList()
  }
  override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) { refreshList() }

  private fun refreshList() {
    pool.execute {
      val found = runCatching { scan() }.getOrDefault(emptyList())
      runOnUiThread { if (!isDestroyed) { all = found; show() } }
    }
  }

  private fun scan(): List<Video> {
    val out = mutableListOf<Video>()
    val base = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    contentResolver.query(base, arrayOf("_id", "_display_name", "bucket_display_name", "duration", "_size", "date_added"), null, null, "date_added DESC")?.use {
      while (it.moveToNext()) out += Video(ContentUris.withAppendedId(base, it.getLong(0)), it.getString(1) ?: tr("ویدیو", "Video"),
        it.getString(2) ?: tr("حافظه", "Storage"), it.getLong(3), it.getLong(4), it.getLong(5))
    }
    return out
  }

  // thumbnails are kept on disk, so the next start does not decode every film again
  private fun load(v: Video): Bitmap? {
    val file = java.io.File(java.io.File(cacheDir, "thumbs").apply { mkdirs() }, "${v.uri.lastPathSegment}_${v.size}.jpg")
    if (file.exists()) BitmapFactory.decodeFile(file.path)?.let { return it }
    val bmp = runCatching { contentResolver.loadThumbnail(v.uri, Size(320, 200), null) }.getOrNull() ?: return null
    runCatching { file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) } }
    return bmp
  }

  private fun thumb(img: ImageView, v: Video) {
    img.tag = v.uri
    val hit = cache.get(v.uri)
    img.setImageBitmap(hit)
    if (hit == null) pool.execute {
      // the row may already show another film by now
      if (img.tag != v.uri) return@execute
      val bmp = load(v) ?: return@execute
      cache.put(v.uri, bmp)
      runOnUiThread { if (img.tag == v.uri) img.setImageBitmap(bmp) }
    }
  }

  // the views of one row, built once and filled again while scrolling
  private inner class Cell(isGrid: Boolean, inside: Boolean) {
    val centered = isGrid && !inside
    val align = if (centered) View.TEXT_ALIGNMENT_CENTER else View.TEXT_ALIGNMENT_VIEW_START
    val row = LinearLayout(this@MainActivity).apply {
      orientation = if (isGrid) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
      gravity = if (isGrid) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL
      setPadding(dp(10), dp(10), dp(10), dp(10))
      // folders sit on the page itself, videos on cards
      if (inside) background = round(0x1A808C99, 16)
      tag = this@Cell
    }
    val img = ImageView(this@MainActivity)
    val dot = View(this@MainActivity).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE); setStroke(dp(2), ACCENT) } }
    val name = text("", 16f).apply { textAlignment = align; maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
    val plain = name.textColors
    val info = text("", 13f).apply { alpha = .75f; textAlignment = align }
    val bar = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal)
    init {
      val pic = FrameLayout(this@MainActivity)
      if (inside) {
        img.scaleType = ImageView.ScaleType.CENTER_CROP
        img.background = round(0xFF46525F.toInt(), 14)
        img.clipToOutline = true
        pic.addView(img, FrameLayout.LayoutParams(-1, -1))
        pic.layoutParams = LinearLayout.LayoutParams(if (isGrid) -1 else dp(112), dp(if (isGrid) 100 else 66))
      } else {
        img.scaleType = ImageView.ScaleType.FIT_XY
        pic.addView(img, FrameLayout.LayoutParams(dp(64), dp(52), Gravity.CENTER))
        pic.addView(dot, FrameLayout.LayoutParams(dp(12), dp(12), Gravity.TOP or Gravity.END))
        pic.layoutParams = LinearLayout.LayoutParams(if (isGrid) -1 else dp(76), dp(64))
      }
      val col = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; setPaddingRelative(dp(14), dp(4), 0, 0); if (centered) gravity = Gravity.CENTER_HORIZONTAL }
      col.addView(name)
      col.addView(info)
      col.addView(bar, -1, dp(6))
      row.addView(pic)
      row.addView(col, LinearLayout.LayoutParams(-1, -2))
    }
  }

  private fun show() {
    val inside = folder
    // a search from the first page looks through the films of every folder
    val folders = inside == null && query.isEmpty()
    val isGrid = if (folders) prefs.getBoolean("folderGrid", false) else prefs.getBoolean("grid", true)
    val byName = prefs.getBoolean("byName", false)
    val last = prefs.getString("last", null)
    title.text = inside ?: "Xylen Player"
    val cont = all.firstOrNull { it.uri.toString() == last }
    resume.visibility = if (inside == null && query.isEmpty() && cont != null) View.VISIBLE else View.GONE
    plus.visibility = if (inside == null && query.isEmpty()) View.VISIBLE else View.GONE
    var files = all.filter { (inside == null || it.folder == inside) && it.name.contains(query, true) }
    if (byName) files = files.sortedBy { it.name.lowercase() }
    val groups = all.groupBy { it.folder }
    val names = groups.keys.filter { it.contains(query, true) }.sortedBy { it.lowercase() }
    val recent = System.currentTimeMillis() / 1000 - 7 * 86400
    val count = if (folders) names.size else files.size
    visible = if (folders) emptyList() else files
    if (folders) chosen.clear()
    picks.visibility = if (chosen.isEmpty()) View.GONE else View.VISIBLE
    buttons.visibility = if (chosen.isEmpty()) View.VISIBLE else View.GONE
    if (chosen.isNotEmpty()) title.text = "${chosen.size} " + tr("انتخاب شده", "selected")
    val state = grid.onSaveInstanceState()
    grid.numColumns = if (!isGrid) 1 else if (folders) 3 else 2
    if (packageManager.hasSystemFeature("android.software.leanback")) { grid.setDrawSelectorOnTop(true); if (isGrid) grid.numColumns = if (folders) 6 else 4 }

    grid.adapter = object : BaseAdapter() {
      override fun getCount() = count
      override fun getItem(i: Int) = i
      override fun getItemId(i: Int) = i.toLong()
      override fun getView(i: Int, old: View?, g: ViewGroup): View {
        val c = old?.tag as? Cell ?: Cell(isGrid, !folders)
        val highlight: Boolean
        var progress: Int? = null
        if (folders) {
          val folderName = names[i]
          val vids = groups.getValue(folderName)
          c.name.text = folderName
          c.info.text = "${vids.size} " + tr("ویدیو", if (vids.size == 1) "video" else "videos")
          highlight = vids.any { it.uri.toString() == last }
          c.img.setImageDrawable(FolderIcon(ACCENT, vids.size, title.typeface))
          c.dot.visibility = if (vids.any { it.added > recent && !prefs.contains(it.uri.toString()) }) View.VISIBLE else View.GONE
        } else {
          val v = files[i]
          c.name.text = v.name
          val s = v.dur / 1000
          c.info.text = "%d:%02d  •  %d MB".format(s / 60, s % 60, v.size / 1048576)
          highlight = v.uri.toString() == last
          val pos = prefs.getLong(v.uri.toString(), 0)
          if (pos > 0 && v.dur > 0) progress = (pos * 100 / v.dur).toInt()
          thumb(c.img, v)
          val picked = v.uri in chosen
          c.row.background = round(if (picked) (ACCENT and 0xFFFFFF) or (0x55 shl 24) else 0x1A808C99, 16)
        }
        if (highlight) c.name.setTextColor(ACCENT) else c.name.setTextColor(c.plain)
        c.bar.visibility = if (progress == null) View.GONE else View.VISIBLE
        c.bar.progress = progress ?: 0
        return c.row
      }
    }
    state?.let { grid.onRestoreInstanceState(it) }
    // with a remote the list must hold the focus, or the arrows never reach it
    if (query.isEmpty() && packageManager.hasSystemFeature("android.software.leanback")) grid.post { grid.isFocusableInTouchMode = true; grid.requestFocus() }
    grid.setOnItemClickListener { _, _, i, _ ->
      if (folders) slide(1) { folder = names[i]; query = ""; show(); grid.setSelection(0) }
      else if (chosen.isNotEmpty()) toggle(files[i])
      else play(ArrayList(files.map { it.uri }), i)
    }
    grid.setOnItemLongClickListener { _, _, i, _ -> if (folders) false else { if (chosen.isEmpty()) menu(files[i]) else toggle(files[i]); true } }
  }

  // 0 relaxed, 1 balanced, 2 fast
  private fun duration() = longArrayOf(700, 500, 320)[prefs.getInt("anim", 1).coerceIn(0, 2)]

  private fun chooseSpeed() {
    val names = listOf(tr("آرام", "Relax"), tr("متعادل", "Balance"), tr("سریع", "Fast"))
    val now = prefs.getInt("anim", 1)
    val done = "M 5 12 L 10 17 L 19 7"
    options(tr("سرعت انیمیشن", "Animation speed"), names, names.indices.map { if (it == now) done else "M 11 12 L 13 12" }) { w ->
      prefs.edit().putInt("anim", w).apply()
    }
  }

  // both pages move together, like switching folders in Telegram; a picture stands in for the old page
  private fun slide(way: Int, change: () -> Unit) {
    val w = grid.width
    if (w <= 0 || grid.height <= 0) { change(); return }
    grid.animate().cancel()
    val from = grid.translationX
    val picture = Bitmap.createBitmap(w, grid.height, Bitmap.Config.ARGB_8888)
    grid.draw(Canvas(picture))
    val at = IntArray(2).also { grid.getLocationInWindow(it) }
    val base = IntArray(2).also { screen.getLocationInWindow(it) }
    val old = ImageView(this).apply { setImageBitmap(picture) }
    screen.addView(old, 1, FrameLayout.LayoutParams(w, grid.height, Gravity.TOP or Gravity.LEFT))
    old.x = (at[0] - base[0]).toFloat()
    old.y = (at[1] - base[1]).toFloat()
    val side = way * (if (isFa) -1 else 1)
    change()
    grid.translationX = from + side * w
    // eases in and out, so the start is not a jump
    val curve = android.view.animation.PathInterpolator(.3f, 0f, .2f, 1f)
    grid.animate().translationX(0f).setDuration(duration()).setInterpolator(curve)
    old.animate().translationX(old.translationX - from - side * w).setDuration(duration()).setInterpolator(curve).withEndAction { screen.removeView(old) }
  }

  private var downX = 0f
  private var downY = 0f
  private var dragging = false

  // inside a folder the page follows the finger and goes back when pulled far enough
  override fun dispatchTouchEvent(e: MotionEvent): Boolean {
    val back = if (isFa) -1f else 1f
    if (e.actionMasked == MotionEvent.ACTION_DOWN) { downX = e.rawX; downY = e.rawY; dragging = false }
    if (folder != null && chosen.isEmpty()) {
      val dx = e.rawX - downX
      if (!dragging && e.actionMasked == MotionEvent.ACTION_MOVE && dx * back > ViewConfiguration.get(this).scaledTouchSlop * 2 &&
        Math.abs(dx) > 1.5f * Math.abs(e.rawY - downY)) {
        dragging = true
        val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
        super.dispatchTouchEvent(cancel); cancel.recycle()
      }
      if (dragging) {
        if (e.actionMasked == MotionEvent.ACTION_MOVE) grid.translationX = back * Math.max(0f, dx * back)
        else if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
          dragging = false
          if (e.actionMasked == MotionEvent.ACTION_UP && dx * back > grid.width / 4) slide(-1) { folder = null; show() }
          else grid.animate().translationX(0f).setDuration(duration() / 2)
        }
        return true
      }
    }
    return super.dispatchTouchEvent(e)
  }

  private fun menu(v: Video) {
    options(v.name, listOf(tr("اشتراک‌گذاری", "Share"), tr("تغییر نام", "Rename"), tr("مشخصات", "Details"), tr("حذف", "Delete"), tr("انتخاب چندتایی", "Select several")), listOf(
      "M 12 15 L 12 4 M 8 8 L 12 4 L 16 8 M 5 13 L 5 20 L 19 20 L 19 13", "M 4 20 L 8 19 L 19 8 L 16 5 L 5 16 Z",
      "M 12 11 L 12 17 M 12 7 L 12 8 M 4 4 L 20 4 L 20 20 L 4 20 Z", "M 5 7 L 19 7 M 9 7 L 9 4 L 15 4 L 15 7 M 7 7 L 8 20 L 16 20 L 17 7", "M 5 12 L 10 17 L 19 7")) { w ->
      when (w) {
        0 -> startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("video/*").putExtra(Intent.EXTRA_STREAM, v.uri)
          .apply { clipData = ClipData.newRawUri(v.name, v.uri) }.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
        1 -> rename(v)
        2 -> details(v)
        3 -> delete(v)
        else -> toggle(v)
      }
    }
  }

  private fun toggle(v: Video) { if (chosen.remove(v.uri) == null) chosen[v.uri] = v; show() }

  private fun shareAll() {
    val uris = ArrayList(chosen.keys)
    val clip = ClipData.newRawUri("", uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND_MULTIPLE).setType("video/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
      .apply { clipData = clip }.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
  }

  private fun deleteAll() {
    val list = chosen.values.toList()
    fun finished() { chosen.clear(); show(); refreshList() }
    if (Build.VERSION.SDK_INT >= 30) {
      ask(MediaStore.createDeleteRequest(contentResolver, list.map { it.uri }).intentSender) { finished() }
      return
    }
    sheet(tr("این فیلم‌ها حذف شوند؟", "Delete these videos?") + " (${list.size})") { box, d ->
      actions(box, d, tr("حذف", "Delete") to { chosen.clear(); list.forEach { delete29(it) }; show() }, tr("انصراف", "Cancel") to {})
    }
  }

  private fun details(v: Video) {
    var path = ""; var width = 0; var height = 0
    runCatching { contentResolver.query(v.uri, arrayOf("_data", "width", "height"), null, null, null)?.use {
      if (it.moveToFirst()) { path = it.getString(0) ?: ""; width = it.getInt(1); height = it.getInt(2) } } }
    val s = v.dur / 1000
    val lines = listOf(v.name,
      tr("مدت", "Length") + ": %d:%02d".format(s / 60, s % 60),
      tr("حجم", "Size") + ": %.1f MB".format(v.size / 1048576.0),
      tr("ابعاد", "Resolution") + ": $width×$height",
      tr("مسیر", "Path") + ": \u200E$path").joinToString("\n\n")
    sheet(tr("مشخصات", "Details")) { box, d ->
      box.addView(label(lines, 14f).apply { setPadding(dp(16), 0, dp(16), 0); setTextIsSelectable(true) })
      actions(box, d, tr("بستن", "Close") to {})
    }
  }

  // the system asks the user before another app's file is changed
  private var pending: (() -> Unit)? = null
  private fun ask(sender: IntentSender, then: () -> Unit) { pending = then; startIntentSenderForResult(sender, 3, null, 0, 0, 0) }
  private fun failed() = Toast.makeText(this, tr("انجام نشد", "That did not work"), Toast.LENGTH_LONG).show()

  private fun delete(v: Video) {
    if (Build.VERSION.SDK_INT >= 30) {
      ask(MediaStore.createDeleteRequest(contentResolver, listOf(v.uri)).intentSender) { refreshList() }
      return
    }
    sheet(tr("این فیلم حذف شود؟", "Delete this video?")) { box, d ->
      box.addView(label(v.name, 14f).apply { setPadding(dp(16), 0, dp(16), 0) })
      actions(box, d, tr("حذف", "Delete") to { delete29(v) }, tr("انصراف", "Cancel") to {})
    }
  }

  private fun delete29(v: Video) {
    try { contentResolver.delete(v.uri, null, null); refreshList() }
    catch (e: SecurityException) {
      if (Build.VERSION.SDK_INT >= 29 && e is RecoverableSecurityException) ask(e.userAction.actionIntent.intentSender) { delete29(v) } else failed()
    }
  }

  private fun rename(v: Video) {
    val dot = v.name.lastIndexOf('.')
    val end = if (dot > 0) v.name.substring(dot) else ""
    val input = field(v.name.removeSuffix(end))
    fun save() {
        val name = input.text.toString().trim()
        if (name.isEmpty() || name.contains('/') || name + end == v.name) return
        fun apply() {
          try {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name + end) }
            if (contentResolver.update(v.uri, values, null, null) > 0) refreshList() else failed()
          } catch (e: Exception) {
            if (Build.VERSION.SDK_INT == 29 && e is RecoverableSecurityException) ask(e.userAction.actionIntent.intentSender) { apply() } else failed()
          }
        }
        if (Build.VERSION.SDK_INT >= 30) ask(MediaStore.createWriteRequest(contentResolver, listOf(v.uri)).intentSender) { apply() } else apply()
    }
    sheet(tr("تغییر نام", "Rename")) { box, d ->
      box.addView(input, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(8), 0, dp(8), 0) })
      actions(box, d, tr("ذخیره", "Save") to { save() }, tr("انصراف", "Cancel") to {})
    }
  }

  // a direct address of a video or stream (mp4, mkv, m3u8, rtsp ...)
  private fun openLink() {
    val input = field(prefs.getString("lastUrl", "") ?: "", "https://…/film.mp4").apply {
      textDirection = View.TEXT_DIRECTION_LTR
      inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
      selectAll()
    }
    sheet(tr("پخش لینک", "Play a link")) { box, d ->
      box.addView(input, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(8), 0, dp(8), 0) })
      actions(box, d, tr("پخش", "Play") to {
        val address = input.text.toString().trim()
        val uri = Uri.parse(address)
        if (uri.scheme?.lowercase() in listOf("http", "https", "rtsp", "rtmp")) {
          prefs.edit().putString("lastUrl", address).apply()
          play(arrayListOf(uri), 0)
        } else Toast.makeText(this, tr("آدرس باید با http یا https شروع شود", "The address must start with http or https"), Toast.LENGTH_LONG).show()
      }, tr("دانلود", "Download") to {
        val address = input.text.toString().trim()
        if (Uri.parse(address).scheme?.lowercase() in listOf("http", "https")) {
          prefs.edit().putString("lastUrl", address).apply()
          startActivity(Intent(this, DownloadsActivity::class.java).putExtra("add", address))
        } else Toast.makeText(this, tr("دانلود فقط برای لینک http و https است", "Only http and https can be downloaded"), Toast.LENGTH_LONG).show()
      }, tr("انصراف", "Cancel") to {})
    }
  }

  private fun play(uris: ArrayList<Uri>, i: Int) =
    startActivity(Intent(this, PlayerActivity::class.java).putParcelableArrayListExtra("uris", uris).putExtra("i", i))

  override fun onActivityResult(c: Int, r: Int, d: Intent?) {
    if (c == 3) { val next = pending; pending = null; if (r == RESULT_OK) next?.invoke(); return }
    val u = d?.data ?: return
    runCatching { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    play(arrayListOf(u), 0)
  }
  override fun onDestroy() { super.onDestroy(); pool.shutdownNow() }
  @Deprecated("back") override fun onBackPressed() { if (chosen.isNotEmpty()) { chosen.clear(); show() } else if (folder != null) slide(-1) { folder = null; show() } else super.onBackPressed() }
}
