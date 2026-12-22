package ir.myplayer

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.util.Size
import android.view.*
import android.widget.*

class Video(val uri: Uri, val name: String, val folder: String)

class MainActivity : Activity() {
  private val prefs by lazy { getSharedPreferences("p", 0) }
  private val themes = intArrayOf(R.style.Dark, R.style.Black, R.style.Light, R.style.Purple, R.style.Phone)
  private var all = listOf<Video>()
  private var folder: String? = null
  private lateinit var list: ListView
  private val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE

  override fun onCreate(b: Bundle?) {
    setTheme(themes[prefs.getInt("theme", 0)])
    super.onCreate(b)
    list = ListView(this); setContentView(list)
    folder = b?.getString("folder")
    if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(perm), 1)
  }
  override fun onSaveInstanceState(b: Bundle) { super.onSaveInstanceState(b); b.putString("folder", folder) }
  override fun onResume() { super.onResume(); scan(); show() }
  override fun onRequestPermissionsResult(c: Int, p: Array<out String>, r: IntArray) { scan(); show() }

  private fun scan() {
    val out = mutableListOf<Video>()
    val base = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
    contentResolver.query(base, arrayOf("_id", "_display_name", "bucket_display_name"), null, null, "date_added DESC")?.use {
      while (it.moveToNext()) out += Video(ContentUris.withAppendedId(base, it.getLong(0)), it.getString(1) ?: "ویدیو", it.getString(2) ?: "حافظه")
    }
    all = out
  }

  private fun show() {
    title = folder ?: "پلیر من"
    val files = all.filter { it.folder == folder }
    val rows = if (folder == null) all.groupBy { it.folder }.map { "📁  ${it.key}  (${it.value.size})" } else files.map { it.name }
    list.adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, rows) {
      override fun getView(i: Int, v: View?, g: ViewGroup): View {
        val t = super.getView(i, v, g) as TextView
        t.setPadding(32, 24, 32, 24); t.compoundDrawablePadding = 24
        val thumb = if (folder == null) null else runCatching { contentResolver.loadThumbnail(files[i].uri, Size(240, 160), null) }.getOrNull()
        t.setCompoundDrawablesRelativeWithIntrinsicBounds(thumb?.let { android.graphics.drawable.BitmapDrawable(resources, it) }, null, null, null)
        return t
      }
    }
    list.setOnItemClickListener { _, _, i, _ ->
      if (folder == null) { folder = all.map { it.folder }.distinct()[i]; show() }
      else play(ArrayList(files.map { it.uri }), i)
    }
  }

  private fun play(uris: ArrayList<Uri>, i: Int) =
    startActivity(Intent(this, PlayerActivity::class.java).putParcelableArrayListExtra("uris", uris).putExtra("i", i))

  override fun onCreateOptionsMenu(m: Menu): Boolean {
    m.add(0, 1, 0, "انتخاب فایل"); m.add(0, 2, 0, "تم"); m.add(0, 3, 0, "ادامه آخرین فیلم"); return true
  }
  override fun onOptionsItemSelected(item: MenuItem): Boolean {
    when (item.itemId) {
      1 -> startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("video/*").addCategory(Intent.CATEGORY_OPENABLE), 2)
      2 -> AlertDialog.Builder(this).setSingleChoiceItems(arrayOf("تیره", "مشکی", "روشن", "بنفش", "گوشی"), prefs.getInt("theme", 0)) { d, w ->
        prefs.edit().putInt("theme", w).apply(); d.dismiss(); recreate() }.show()
      3 -> prefs.getString("last", null)?.let { play(arrayListOf(Uri.parse(it)), 0) }
    }
    return true
  }
  override fun onActivityResult(c: Int, r: Int, d: Intent?) {
    val u = d?.data ?: return
    runCatching { contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    play(arrayListOf(u), 0)
  }
  @Deprecated("back") override fun onBackPressed() { if (folder != null) { folder = null; show() } else super.onBackPressed() }
}
