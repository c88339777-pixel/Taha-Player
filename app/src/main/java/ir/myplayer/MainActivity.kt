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

class FolderIcon : Drawable() {
  private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF133322.toInt() }
  private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = 0x6600E676.toInt()
    style = Paint.Style.STROKE
    strokeWidth = 2f
  }
  override fun draw(c: Canvas) {
    val w = bounds.width().toFloat()
    val h = bounds.height().toFloat()
    c.drawRoundRect(0f, 0f, w * .45f, h * .4f, h * .1f, h * .1f, p)
    c.drawRoundRect(0f, h * .12f, w, h, h * .1f, h * .1f, p)
    c.drawRoundRect(1f, h * .12f + 1f, w - 1f, h - 1f, h * .1f, h * .1f, border)
  }
  override fun setAlpha(a: Int) {}
  override fun setColorFilter(f: ColorFilter?) {}
  @Deprecated("opacity") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

class MainActivity : Activity() {
  private val prefs by lazy { getSharedPreferences("p", 0) }
  private val themes = intArrayOf(R.style.Dark, R.style.Black, R.style.Light, R.style.Purple, R.style.Phone)
  private var all = listOf<Video>()
  private var folder: String? = null
  private var query = ""
  private lateinit var grid: GridView
  private lateinit var title: TextView
  private lateinit var hero: TextView
  private val cache = LruCache<Uri, Bitmap>(80)
  private val pool = Executors.newFixedThreadPool(2)
  private val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE

  private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
  private fun round(color: Int, r: Int, stroke: Int = 0x3300E676) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = dp(r).toFloat()
    setStroke(dp(1), stroke)
  }
  private fun text(s: String, sp: Float) = TextView(this).apply { text = s; textSize = sp }

  override fun onCreate(b: Bundle?) {
    val theme = prefs.getInt("theme", 0).coerceIn(0, themes.lastIndex)
    runCatching { setTheme(themes[theme]) }
    super.onCreate(b)
    actionBar?.hide()
    if (theme == 0 || theme == 1) {
      window.setBackgroundDrawable(ColorDrawable(0xFF050806.toInt()))
      window.statusBarColor = 0xFF050806.toInt()
      window.navigationBarColor = 0xFF050806.toInt()
    }
    window.decorView.layoutDirection = if (isFa) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
    folder = b?.getString("folder")

    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(10), dp(8), dp(10)) }
    title = text("", 22f).apply { setTypeface(null, Typeface.BOLD); maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    top.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
    val search = EditText(this).apply { hint = tr("جست‌وجو", "Search"); isSingleLine = true; visibility = View.GONE }
    fun icon(s: String, label: String, f: () -> Unit) = top.addView(ImageView(this).apply {
      setImageDrawable(Icon(s).tint(0xFF00E676.toInt())); setPadding(dp(12), dp(12), dp(12), dp(12)); contentDescription = label; setOnClickListener { f() } }, dp(48), dp(48))
    icon(Icon.SEARCH, tr("جست‌وجو", "Search")) {
      if (search.visibility == View.GONE) { search.visibility = View.VISIBLE; search.requestFocus() }
      else { search.setText(""); search.visibility = View.GONE }
    }
    icon(Icon.GRID, tr("نما", "View")) { prefs.edit().putBoolean("grid", !prefs.getBoolean("grid", true)).apply(); show() }
    icon(Icon.PALETTE, tr("تم", "Theme")) {
      AlertDialog.Builder(this).setSingleChoiceItems(arrayOf(tr("تیره", "Dark"), tr("مشکی", "Black"), tr("روشن", "Light"), tr("بنفش", "Purple"), tr("گوشی", "System")), theme) { d, w ->
        prefs.edit().putInt("theme", w).apply(); d.dismiss(); recreate() }.show()
    }
    search.addTextChangedListener(object : TextWatcher {
      override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
      override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
      override fun afterTextChanged(s: Editable?) { query = s.toString(); show() }
    })

    val chips = LinearLayout(this).apply { setPadding(dp(12), 0, dp(12), dp(8)) }
    fun chip(s: String, f: () -> Unit) = chips.addView(text(s, 14f).apply {
      background = round(0x2600E676, 24, 0x5500E676); setTextColor(0xFF69F0AE.toInt()); setPadding(dp(18), dp(10), dp(18), dp(10)); setOnClickListener { f() }
    }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
    chip(tr("انتخاب فایل", "Open file")) { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("video/*").addCategory(Intent.CATEGORY_OPENABLE), 2) }
    chip(tr("مرتب‌سازی", "Sort")) { prefs.edit().putBoolean("byName", !prefs.getBoolean("byName", false)).apply(); show() }

    chip(if (isFa) "English" else "فارسی") { prefs.edit().putString("lang", if (isFa) "en" else "fa").apply(); recreate() }

    grid = GridView(this).apply { verticalSpacing = dp(10); horizontalSpacing = dp(10); setPadding(dp(16), 0, dp(16), dp(16)); clipToPadding = false }
    root.addView(top)
    root.addView(search)
    root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) })
    hero = text("", 17f).apply {
      setPadding(dp(20), dp(22), dp(20), dp(22)); setTextColor(0xFF050806.toInt()); setTypeface(null, Typeface.BOLD); maxLines = 3
      background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF00E676.toInt(), 0xFF0A4F33.toInt())).apply {
        cornerRadius = dp(22).toFloat()
        setStroke(dp(1), 0xFF69F0AE.toInt())
      }
      setOnClickListener { prefs.getString("last", null)?.let { play(arrayListOf(Uri.parse(it)), 0) } }
    }
    root.addView(hero, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), 0, dp(16), dp(10)) })
    root.addView(grid, LinearLayout.LayoutParams(-1, 0, 1f))
    setContentView(root)
    if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(perm), 1)
  }

  override fun onSaveInstanceState(b: Bundle) { super.onSaveInstanceState(b); b.putString("folder", folder) }
  override fun onResume() { super.onResume(); scan(); show() }
  override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) { scan(); show() }

  private fun scan() {
    val out = mutableListOf<Video>()
    val base = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    contentResolver.query(base, arrayOf("_id", "_display_name", "bucket_display_name", "duration", "_size", "date_added"), null, null, "date_added DESC")?.use {
      while (it.moveToNext()) out += Video(ContentUris.withAppendedId(base, it.getLong(0)), it.getString(1) ?: tr("ویدیو", "Video"),
        it.getString(2) ?: tr("حافظه", "Storage"), it.getLong(3), it.getLong(4), it.getLong(5))
    }
    all = out
  }

  private fun thumb(img: ImageView, v: Video) {
    img.scaleType = ImageView.ScaleType.CENTER_CROP
    img.background = round(0xFF0B1C13.toInt(), 14)
    img.clipToOutline = true
    img.tag = v.uri
    val hit = cache.get(v.uri)
    if (hit != null) img.setImageBitmap(hit) else pool.execute {
      val bmp = runCatching { contentResolver.loadThumbnail(v.uri, Size(320, 200), null) }.getOrNull() ?: return@execute
      cache.put(v.uri, bmp)
      runOnUiThread { if (img.tag == v.uri) img.setImageBitmap(bmp) }
    }
  }

  private fun show() {
    val inside = folder
    val isGrid = prefs.getBoolean("grid", true)
    val byName = prefs.getBoolean("byName", false)
    val last = prefs.getString("last", null)
    title.text = inside ?: "Xylen Player"
    val cont = all.firstOrNull { it.uri.toString() == last }
    hero.visibility = if (inside == null && query.isEmpty() && cont != null) View.VISIBLE else View.GONE
    hero.text = tr("ادامه‌ی تماشا", "Continue watching") + "\n${cont?.name ?: ""}"
    var files = all.filter { it.folder == inside && it.name.contains(query, true) }
    if (byName) files = files.sortedBy { it.name.lowercase() }
    val groups = all.groupBy { it.folder }
    val names = groups.keys.filter { it.contains(query, true) }.sortedBy { it.lowercase() }
    val recent = System.currentTimeMillis() / 1000 - 7 * 86400
    val count = if (inside == null) names.size else files.size
    val state = grid.onSaveInstanceState()
    grid.numColumns = if (isGrid) 2 else 1

    grid.adapter = object : BaseAdapter() {
      override fun getCount() = count
      override fun getItem(i: Int) = i
      override fun getItemId(i: Int) = i.toLong()
      override fun getView(i: Int, old: View?, g: ViewGroup): View {
        val row = LinearLayout(this@MainActivity).apply {
          orientation = if (isGrid) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
          gravity = if (isGrid) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL
          setPadding(dp(10), dp(10), dp(10), dp(10)); background = round(0x2208120C, 18)
        }
        val pic = FrameLayout(this@MainActivity)
        val img = ImageView(this@MainActivity)
        val name: String
        val info: String
        var progress: Int? = null
        var highlight = false
        if (inside == null) {
          name = names[i]
          val vids = groups.getValue(name)
          info = "${vids.size} " + tr("ویدیو", if (vids.size == 1) "video" else "videos")
          highlight = vids.any { it.uri.toString() == last }
          thumb(img, vids[0])
          pic.addView(img, FrameLayout.LayoutParams(-1, -1))
          val fresh = vids.count { it.added > recent && !prefs.contains(it.uri.toString()) }
          if (fresh > 0) pic.addView(text("$fresh", 11f).apply {
            gravity = Gravity.CENTER; setTextColor(0xFF050806.toInt()); background = round(0xFF00E676.toInt(), 12, 0xFF69F0AE.toInt()); setPadding(dp(5), 0, dp(5), 0); minWidth = dp(22)
          }, FrameLayout.LayoutParams(-2, dp(22), Gravity.TOP or Gravity.END))
          pic.layoutParams = LinearLayout.LayoutParams(if (isGrid) -1 else dp(112), dp(if (isGrid) 100 else 66))
        } else {
          val v = files[i]
          name = v.name
          val s = v.dur / 1000
          info = "%d:%02d  •  %d MB".format(s / 60, s % 60, v.size / 1048576)
          highlight = v.uri.toString() == last
          val pos = prefs.getLong(v.uri.toString(), 0)
          if (pos > 0 && v.dur > 0) progress = (pos * 100 / v.dur).toInt()
          thumb(img, v)
          pic.addView(img, FrameLayout.LayoutParams(-1, -1))
          pic.layoutParams = LinearLayout.LayoutParams(if (isGrid) -1 else dp(112), dp(if (isGrid) 100 else 66))
        }
        val col = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), 0, 0) }
        col.addView(text(name, 16f).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END; if (highlight) setTextColor(0xFF69F0AE.toInt()) })
        col.addView(text(info, 13f).apply { alpha = .65f })
        progress?.let { p ->
          col.addView(ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
            this.progress = p
            progressTintList = android.content.res.ColorStateList.valueOf(0xFF00E676.toInt())
          }, -1, dp(6))
        }
        row.addView(pic)
        row.addView(col, LinearLayout.LayoutParams(-1, -2))
        return row
      }
    }
    state?.let { grid.onRestoreInstanceState(it) }
    grid.setOnItemClickListener { _, _, i, _ ->
      if (inside == null) { folder = names[i]; query = ""; show(); grid.setSelection(0) }
      else play(ArrayList(files.map { it.uri }), i)
    }
  }

  private fun play(uris: ArrayList<Uri>, i: Int) =
    startActivity(Intent(this, PlayerActivity::class.java).putParcelableArrayListExtra("uris", uris).putExtra("i", i))

  override fun onActivityResult(c: Int, r: Int, d: Intent?) {
    val u = d?.data ?: return
    runCatching { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    play(arrayListOf(u), 0)
  }
  override fun onDestroy() { super.onDestroy(); pool.shutdownNow() }
  @Deprecated("back") override fun onBackPressed() { if (folder != null) { folder = null; show() } else super.onBackPressed() }
}rams(-1, -1))
          val fresh = vids.count { it.added > recent && !prefs.contains(it.uri.toString()) }
          if (fresh > 0) pic.addView(text("$fresh", 11f).apply {
            gravity = Gravity.CENTER; setTextColor(0xFF050806.toInt()); background = round(0xFF00E676.toInt(), 12, 0xFF69F0AE); setPadding(dp(5), 0, dp(5), 0); minWidth = dp(22)
          }, FrameLayout.LayoutParams(-2, dp(22), Gravity.TOP or Gravity.END))
          pic.layoutParams = LinearLayout.LayoutParams(if (isGrid) -1 else dp(112), dp(if (isGrid) 100 else 66))
        } else {
          val v = files[i]
          name = v.name
          val s = v.dur / 1000
          info = "%d:%02d  •  %d MB".format(s / 60, s % 60, v.size / 1048576)
          highlight = v.uri.toString() == last
          val pos = prefs.getLong(v.uri.toString(), 0)
          if (pos > 0 && v.dur > 0) progress = (pos * 100 / v.dur).toInt()
          thumb(img, v)
          pic.addView(img, FrameLayout.LayoutParams(-1, -1))
          pic.layoutParams = LinearLayout.LayoutParams(if (isGrid) -1 else dp(112), dp(if (isGrid) 100 else 66))
        }
        val col = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(4), 0, 0) }
        col.addView(text(name, 16f).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END; if (highlight) setTextColor(0xFF69F0AE.toInt()) })
        col.addView(text(info, 13f).apply { alpha = .65f })
        progress?.let { p ->
          col.addView(ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
            this.progress = p
            progressTintList = android.content.res.ColorStateList.valueOf(0xFF00E676.toInt())
          }, -1, dp(6))
        }
        row.addView(pic)
        row.addView(col, LinearLayout.LayoutParams(-1, -2))
        return row
      }
    }
    state?.let { grid.onRestoreInstanceState(it) }
    grid.setOnItemClickListener { _, _, i, _ ->
      if (inside == null) { folder = names[i]; query = ""; show(); grid.setSelection(0) }
      else play(ArrayList(files.map { it.uri }), i)
    }
  }

  private fun play(uris: ArrayList<Uri>, i: Int) =
    startActivity(Intent(this, PlayerActivity::class.java).putParcelableArrayListExtra("uris", uris).putExtra("i", i))

  override fun onActivityResult(c: Int, r: Int, d: Intent?) {
    val u = d?.data ?: return
    runCatching { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    play(arrayListOf(u), 0)
  }
  override fun onDestroy() { super.onDestroy(); pool.shutdownNow() }
  @Deprecated("back") override fun onBackPressed() { if (folder != null) { folder = null; show() } else super.onBackPressed() }
}
