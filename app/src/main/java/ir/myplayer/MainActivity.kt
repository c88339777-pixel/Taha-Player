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
    p.shader = null; p.color = 0xE60B0F14.toInt()
    p.textAlign = Paint.Align.CENTER; p.typeface = Typeface.create(face, Typeface.BOLD); p.textSize = h * .3f
    c.drawText("$count", w / 2, h * .72f, p)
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
  private lateinit var shown: Skin
  private lateinit var grid: GridView
  private lateinit var title: TextView
  private lateinit var resume: TextView
  private val cache = LruCache<Uri, Bitmap>(80)
  private val pool = Executors.newFixedThreadPool(2)
  private val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE

  private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
  private fun round(color: Int, r: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }
  private fun text(s: String, sp: Float) = TextView(this).apply { text = s; textSize = sp }

  override fun onCreate(b: Bundle?) {
    loadSkin()
    shown = skin
    val theme = prefs.getInt("theme", 0)
    setTheme(themes[theme])
    super.onCreate(b)
    actionBar?.hide()
    if (theme == 0) {
      // the dark theme leans toward the player color
      val back = mix(0xFF11151C.toInt(), ACCENT, 0.07f)
      window.setBackgroundDrawable(ColorDrawable(back))
      window.statusBarColor = back
      window.navigationBarColor = back
    }
    window.decorView.layoutDirection = if (isFa) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
    folder = b?.getString("folder")

    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(20), dp(14), dp(8), dp(12)) }
    title = text("", 26f).apply { setTypeface(null, Typeface.BOLD); maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    top.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
    val search = EditText(this).apply { hint = tr("جست‌وجو", "Search"); isSingleLine = true; visibility = View.GONE }
    fun icon(s: String, label: String, f: () -> Unit) = top.addView(ImageView(this).apply {
      setImageDrawable(Icon(s).tint(ACCENT)); setPadding(dp(12), dp(12), dp(12), dp(12)); contentDescription = label; setOnClickListener { f() } }, dp(48), dp(48))
    icon(Icon.SEARCH, tr("جست‌وجو", "Search")) {
      if (search.visibility == View.GONE) { search.visibility = View.VISIBLE; search.requestFocus() }
      else { search.setText(""); search.visibility = View.GONE }
    }
    // folders and files each remember their own layout
    icon(Icon.GRID, tr("نما", "View")) { val key = if (folder == null) "folderGrid" else "grid"; prefs.edit().putBoolean(key, !prefs.getBoolean(key, folder != null)).apply(); show() }
    icon(Icon.PALETTE, tr("تم", "Theme")) {
      AlertDialog.Builder(this).setSingleChoiceItems(arrayOf(tr("تیره", "Dark"), tr("مشکی", "Black"), tr("روشن", "Light"), tr("بنفش", "Purple"), tr("گوشی", "System")), theme) { d, w ->
        prefs.edit().putInt("theme", w).apply(); d.dismiss(); recreate() }.show()
    }
    search.addTextChangedListener(object : TextWatcher {
      override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
      override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
      override fun afterTextChanged(s: Editable?) { query = s.toString(); show() }
    })

    val chips = LinearLayout(this).apply { setPadding(dp(16), 0, dp(16), dp(12)) }
    fun chip(d: String, s: String, f: () -> Unit) = chips.addView(text(s, 14f).apply {
      background = round((ACCENT and 0xFFFFFF) or (0x1F shl 24), 14).apply { setStroke(dp(1), (ACCENT and 0xFFFFFF) or (0x55 shl 24)) }
      setPadding(dp(14), dp(10), dp(16), dp(10)); gravity = Gravity.CENTER_VERTICAL; compoundDrawablePadding = dp(8)
      val mark = Icon(d).tint(ACCENT).apply { setBounds(0, 0, dp(18), dp(18)) }
      setCompoundDrawablesRelative(mark, null, null, null)
      setOnClickListener { f() }
    }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
    chip(Icon.OPEN, tr("انتخاب فایل", "Open file")) { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("video/*").addCategory(Intent.CATEGORY_OPENABLE), 2) }
    chip(Icon.LINK, tr("پخش لینک", "Play a link")) { openLink() }
    chip(Icon.SORT, tr("مرتب‌سازی", "Sort")) { prefs.edit().putBoolean("byName", !prefs.getBoolean("byName", false)).apply(); show() }
    chip(Icon.PALETTE, tr("رنگ پلیر", "Player color")) { pickSkin { recreate() } }
    chip(Icon.TUNE, tr("تنظیمات", "Settings")) { settings() }
    chip(Icon.GLOBE, if (isFa) "English" else "فارسی") { prefs.edit().putString("lang", if (isFa) "en" else "fa").apply(); recreate() }

    grid = GridView(this).apply { verticalSpacing = dp(6); horizontalSpacing = dp(10); setPadding(dp(16), 0, dp(16), dp(96)); clipToPadding = false }
    root.addView(top)
    root.addView(search)
    root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) })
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
    val screen = FrameLayout(this)
    screen.addView(root, FrameLayout.LayoutParams(-1, -1))
    screen.addView(resume, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { marginEnd = dp(20); bottomMargin = dp(24) })
    setContentView(screen)
    if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(perm), 1)
  }

  override fun onSaveInstanceState(b: Bundle) { super.onSaveInstanceState(b); b.putString("folder", folder) }
  private fun mix(a: Int, b: Int, t: Float) = Color.rgb(
    (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(), (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(),
    (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt())
  override fun onResume() {
    super.onResume()
    // the color may have been changed from inside the player
    loadSkin()
    if (shown != skin) { recreate(); return }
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

  private fun thumb(img: ImageView, v: Video) {
    img.scaleType = ImageView.ScaleType.CENTER_CROP
    img.background = round(0xFF46525F.toInt(), 14)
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
    val isGrid = if (inside == null) prefs.getBoolean("folderGrid", false) else prefs.getBoolean("grid", true)
    val byName = prefs.getBoolean("byName", false)
    val last = prefs.getString("last", null)
    title.text = inside ?: "Xylen Player"
    val cont = all.firstOrNull { it.uri.toString() == last }
    resume.visibility = if (inside == null && query.isEmpty() && cont != null) View.VISIBLE else View.GONE
    var files = all.filter { it.folder == inside && it.name.contains(query, true) }
    if (byName) files = files.sortedBy { it.name.lowercase() }
    val groups = all.groupBy { it.folder }
    val names = groups.keys.filter { it.contains(query, true) }.sortedBy { it.lowercase() }
    val recent = System.currentTimeMillis() / 1000 - 7 * 86400
    val count = if (inside == null) names.size else files.size
    val state = grid.onSaveInstanceState()
    grid.numColumns = if (!isGrid) 1 else if (inside == null) 3 else 2

    grid.adapter = object : BaseAdapter() {
      override fun getCount() = count
      override fun getItem(i: Int) = i
      override fun getItemId(i: Int) = i.toLong()
      override fun getView(i: Int, old: View?, g: ViewGroup): View {
        val row = LinearLayout(this@MainActivity).apply {
          orientation = if (isGrid) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
          gravity = if (isGrid) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL
          setPadding(dp(10), dp(10), dp(10), dp(10))
          // folders sit on the page itself, videos on cards
          if (inside != null) background = round(0x1A808C99, 16)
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
          img.setImageDrawable(FolderIcon(ACCENT, vids.size, title.typeface))
          img.scaleType = ImageView.ScaleType.FIT_XY
          pic.addView(img, FrameLayout.LayoutParams(dp(64), dp(52), Gravity.CENTER))
          val fresh = vids.count { it.added > recent && !prefs.contains(it.uri.toString()) }
          if (fresh > 0) pic.addView(text("$fresh", 11f).apply {
            gravity = Gravity.CENTER; setTextColor(Color.WHITE); background = round(0xFFF23F5D.toInt(), 12); setPadding(dp(5), 0, dp(5), 0); minWidth = dp(22)
          }, FrameLayout.LayoutParams(-2, dp(22), Gravity.TOP or Gravity.END))
          pic.layoutParams = LinearLayout.LayoutParams(if (isGrid) -1 else dp(76), dp(64))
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
        val centered = isGrid && inside == null
        val col = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; setPaddingRelative(dp(14), dp(4), 0, 0); if (centered) gravity = Gravity.CENTER_HORIZONTAL }
        col.addView(text(name, 16f).apply { textAlignment = if (centered) View.TEXT_ALIGNMENT_CENTER else View.TEXT_ALIGNMENT_VIEW_START; maxLines = 2; ellipsize = TextUtils.TruncateAt.END; if (highlight) setTextColor(ACCENT) })
        col.addView(text(info, 13f).apply { alpha = .6f; textAlignment = if (centered) View.TEXT_ALIGNMENT_CENTER else View.TEXT_ALIGNMENT_VIEW_START })
        progress?.let { p ->
          col.addView(ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply { this.progress = p }, -1, dp(6))
        }
        row.addView(pic)
        row.addView(col, LinearLayout.LayoutParams(-1, -2))
        return row
      }
    }
    state?.let { grid.onRestoreInstanceState(it) }
    grid.setOnItemClickListener { _, _, i, _ ->
      if (inside == null) { folder = names[i]; query = ""; show(); grid.setSelection(0); enter() }
      else play(ArrayList(files.map { it.uri }), i)
    }
  }

  private fun enter() {
    grid.visibility = View.INVISIBLE; grid.alpha = 0f; grid.translationY = dp(16).toFloat(); grid.visibility = View.VISIBLE
    grid.animate().alpha(1f).translationY(0f).setDuration(220).setInterpolator(android.view.animation.DecelerateInterpolator(1.6f))
  }

  private fun settings() {
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(12), dp(24), dp(8)) }
    val on = Switch(this).apply {
      text = tr("لیکویید گلس", "Liquid glass"); textSize = 17f; isChecked = prefs.getBoolean("glass", false)
      thumbTintList = android.content.res.ColorStateList.valueOf(ACCENT); setPadding(0, dp(10), 0, dp(10))
      setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("glass", c).apply() }
    }
    val start = prefs.getInt("glassAmount", 70)
    val value = text("", 14f)
    fun paint(n: Int) { value.text = tr("میزان شیشه‌ای بودن", "Glass strength") + "  " + n + "٪" }
    paint(start)
    val bar = SeekBar(this).apply {
      max = 100; progress = start
      progressTintList = android.content.res.ColorStateList.valueOf(ACCENT); thumbTintList = progressTintList
      setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { paint(p); if (user) prefs.edit().putInt("glassAmount", p).apply() }
        override fun onStartTrackingTouch(s: SeekBar) {}
        override fun onStopTrackingTouch(s: SeekBar) {}
      })
    }
    val saver = Switch(this).apply {
      text = tr("صرفه‌جویی حداکثری باتری", "Maximum battery saver"); textSize = 17f; isChecked = prefs.getBoolean("powerMax", false)
      thumbTintList = android.content.res.ColorStateList.valueOf(ACCENT); setPadding(0, dp(10), 0, 0)
      setOnCheckedChangeListener { _, c -> prefs.edit().putBoolean("powerMax", c).apply() }
    }
    box.addView(saver, -1, -2)
    box.addView(text(tr("صفحه روی ۶۰ هرتز می‌ماند و گلس خاموش می‌شود", "Holds the screen at 60 Hz and turns glass off"), 12f).apply { alpha = .6f })
    box.addView(on, -1, -2); box.addView(value); box.addView(bar, -1, dp(40))
    box.addView(text(tr("روی دکمه‌ها و پنل‌های صفحه‌ی پخش اعمال می‌شود", "Applies to the buttons and panels of the player"), 12f).apply { alpha = .6f })
    AlertDialog.Builder(this).setTitle(tr("تنظیمات", "Settings")).setView(box).setPositiveButton(android.R.string.ok, null).show()
  }

  // a direct address of a video or stream (mp4, mkv, m3u8, rtsp ...)
  private fun openLink() {
    val input = EditText(this).apply {
      hint = "https://…/film.mp4"; isSingleLine = true; textDirection = View.TEXT_DIRECTION_LTR
      inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
      setText(prefs.getString("lastUrl", "")); selectAll()
    }
    AlertDialog.Builder(this).setTitle(tr("پخش لینک", "Play a link")).setView(input)
      .setPositiveButton(tr("پخش", "Play")) { _, _ ->
        val address = input.text.toString().trim()
        val uri = Uri.parse(address)
        if (uri.scheme?.lowercase() in listOf("http", "https", "rtsp", "rtmp")) {
          prefs.edit().putString("lastUrl", address).apply()
          play(arrayListOf(uri), 0)
        } else Toast.makeText(this, tr("آدرس باید با http یا https شروع شود", "The address must start with http or https"), Toast.LENGTH_LONG).show()
      }
      .setNegativeButton(android.R.string.cancel, null).show()
  }

  private fun play(uris: ArrayList<Uri>, i: Int) =
    startActivity(Intent(this, PlayerActivity::class.java).putParcelableArrayListExtra("uris", uris).putExtra("i", i))

  override fun onActivityResult(c: Int, r: Int, d: Intent?) {
    val u = d?.data ?: return
    runCatching { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    play(arrayListOf(u), 0)
  }
  override fun onDestroy() { super.onDestroy(); pool.shutdownNow() }
  @Deprecated("back") override fun onBackPressed() { if (folder != null) { folder = null; show(); enter() } else super.onBackPressed() }
}
