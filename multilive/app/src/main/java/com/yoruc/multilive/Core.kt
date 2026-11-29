package com.yoruc.multilive

import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.os.Environment
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.util.TypedValue
import android.webkit.CookieManager
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.CookieHandler
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // The player then sends the same login cookies as the built-in browser.
        CookieHandler.setDefault(WebCookies)
    }

    companion object {
        val io: ExecutorService = Executors.newFixedThreadPool(3)
    }
}

object WebCookies : CookieHandler() {
    override fun get(uri: URI, requestHeaders: Map<String, List<String>>): Map<String, List<String>> {
        val c = try { CookieManager.getInstance().getCookie(uri.toString()) } catch (_: Throwable) { null }
        return if (c.isNullOrEmpty()) emptyMap() else mapOf("Cookie" to listOf(c))
    }

    override fun put(uri: URI, responseHeaders: Map<String, List<String>>) {
        try {
            val cm = CookieManager.getInstance()
            for ((k, v) in responseHeaders) {
                if (k != null && k.equals("Set-Cookie", true)) for (c in v) cm.setCookie(uri.toString(), c)
            }
        } catch (_: Throwable) {}
    }
}

class Platform(val id: String, val name: String, val home: String, val color: Int, val about: String, streamPage: String) {
    /** Addresses on which a detected stream is opened in the clean player straight away. */
    val streamPage = Regex(streamPage, RegexOption.IGNORE_CASE)
}

object Platforms {
    val all = listOf(
        Platform(
            "bigo", "Bigo Live", "https://www.bigo.tv/", 0xFF00C8E0.toInt(), "bigo.tv",
            """bigo\.tv/(?:[a-z]{2}/)?(?!show\b|games?\b|search|user\b|blog|about|download|privacy|terms)[\w.\-]{3,}/?(?:[?#].*)?$"""
        ),
        Platform("tango", "Tango Live", "https://tango.me/", 0xFFFF3D71.toInt(), "tango.me", """tango\.me/stream/"""),
        Platform(
            "panda", "Panda Live", "https://www.pandalive.co.kr/", 0xFFFFB020.toInt(), "pandalive.co.kr",
            """pandalive\.co\.kr/(?:live/)?play/"""
        )
    )

    fun forUrl(url: String): Platform? {
        val host = try { URI(url).host ?: "" } catch (_: Throwable) { "" }
        return all.firstOrNull { host.endsWith(it.about) }
    }

    fun isDirectStream(url: String) = STREAM.containsMatchIn(url)

    val STREAM = Regex("""\.(m3u8|flv|mpd)(\?|#|$)""", RegexOption.IGNORE_CASE)
}

class Favorite(val title: String, val url: String)

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("multilive", Context.MODE_PRIVATE)

    var autoOpen: Boolean
        get() = sp.getBoolean("autoOpen", true)
        set(v) = sp.edit().putBoolean("autoOpen", v).apply()

    var autoSave: Boolean
        get() = sp.getBoolean("autoSave", false)
        set(v) = sp.edit().putBoolean("autoSave", v).apply()

    var record720: Boolean
        get() = sp.getBoolean("record720", false)
        set(v) = sp.edit().putBoolean("record720", v).apply()

    var png: Boolean
        get() = sp.getBoolean("png", false)
        set(v) = sp.edit().putBoolean("png", v).apply()

    var favorites: List<Favorite>
        get() = try {
            val a = JSONArray(sp.getString("favorites", "[]"))
            (0 until a.length()).map { a.getJSONObject(it) }.map { Favorite(it.getString("t"), it.getString("u")) }
        } catch (_: Throwable) { emptyList() }
        set(v) {
            val a = JSONArray()
            for (f in v) a.put(JSONObject().put("t", f.title).put("u", f.url))
            sp.edit().putString("favorites", a.toString()).apply()
        }

    fun isFavorite(url: String) = favorites.any { it.url == url }

    fun toggleFavorite(title: String, url: String): Boolean {
        val list = favorites.toMutableList()
        val had = list.removeAll { it.url == url }
        if (!had) list.add(0, Favorite(title.ifBlank { url }, url))
        favorites = list
        return !had
    }

    var saved: Set<String>
        get() = sp.getStringSet("saved", emptySet()) ?: emptySet()
        set(v) = sp.edit().putStringSet("saved", v).apply()
}

/** The app's own gallery: recordings and snapshots kept in the app's private folder. */
object Gallery {
    fun dir(context: Context): File = File(context.getExternalFilesDir(null) ?: context.filesDir, "gallery").apply { mkdirs() }

    fun isVideo(f: File) = f.name.endsWith(".mp4", true)

    fun list(context: Context): List<File> =
        (dir(context).listFiles() ?: emptyArray())
            .filter { it.isFile && it.length() > 0 && (isVideo(it) || it.name.endsWith(".jpg", true) || it.name.endsWith(".png", true)) }
            .sortedByDescending { it.lastModified() }

    fun newFile(context: Context, prefix: String, label: String, ext: String): File {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val clean = label.replace(Regex("[^A-Za-z0-9]+"), "-").trim('-').take(24)
        var f = File(dir(context), "${prefix}_${if (clean.isEmpty()) "" else "${clean}_"}$stamp.$ext")
        var n = 2
        while (f.exists()) f = File(dir(context), "${f.nameWithoutExtension}_${n++}.$ext")
        return f
    }

    fun mime(f: File) = when {
        isVideo(f) -> "video/mp4"
        f.name.endsWith(".png", true) -> "image/png"
        else -> "image/jpeg"
    }

    /** Copies a file into the phone's own gallery (Movies/MultiLive or Pictures/MultiLive). */
    fun saveToPhone(context: Context, f: File): Boolean = try {
        val video = isVideo(f)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime(f))
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                (if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) + "/MultiLive"
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val resolver = context.contentResolver
        val uri = resolver.insert(collection, values)!!
        try {
            resolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out, 1 shl 16) } }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            val p = Prefs(context)
            p.saved = p.saved + f.name
            true
        } catch (e: Throwable) {
            resolver.delete(uri, null, null)
            throw e
        }
    } catch (e: Throwable) {
        e.printStackTrace()
        false
    }

    fun delete(context: Context, f: File) {
        f.delete()
        thumbs.remove(f.path)
        val p = Prefs(context)
        if (f.name in p.saved) p.saved = p.saved - f.name
    }

    fun share(context: Context, files: List<File>) {
        if (files.isEmpty()) return
        val uris = ArrayList(files.map { FileProvider.getUriForFile(context, context.packageName + ".files", it) })
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).setType(mime(files[0])).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, "Share"))
    }

    val thumbs = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    fun thumbnail(f: File, size: Int): Bitmap? {
        thumbs.get(f.path)?.let { return it }
        val bmp = try {
            if (isVideo(f)) ThumbnailUtils.createVideoThumbnail(f, Size(size, size), null)
            else {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(f.path, o)
                var s = 1
                while (o.outWidth / (s * 2) >= size && o.outHeight / (s * 2) >= size) s *= 2
                BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s })
            }
        } catch (_: Throwable) { null }
        if (bmp != null) thumbs.put(f.path, bmp)
        return bmp
    }

    fun durationMs(f: File): Long = try {
        val r = MediaMetadataRetriever()
        r.setDataSource(f.path)
        val d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        r.release()
        d
    } catch (_: Throwable) { 0L }
}

fun Context.dp(v: Int): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

fun clock(ms: Long): String {
    val s = (if (ms < 0) 0 else ms) / 1000
    return if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, s % 3600 / 60, s % 60)
    else String.format(Locale.US, "%d:%02d", s / 60, s % 60)
}
