package com.yoruc.multilive

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File

/** Old recordings and snapshots. Tap to open, hold to select several. */
class GalleryActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var grid: GridView
    private lateinit var empty: TextView
    private lateinit var heading: TextView
    private lateinit var actions: LinearLayout
    private val tabs = ArrayList<TextView>()
    private var filter = 0 // 0 all, 1 videos, 2 pictures
    private var files: List<File> = emptyList()
    private val selected = LinkedHashSet<File>()
    private val durations = HashMap<String, Long>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }

        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), 0, dp(8), 0) }
        fun icon(parent: LinearLayout, res: Int, desc: String, click: () -> Unit) = ImageView(this).apply {
            setImageResource(res)
            contentDescription = desc
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener { click() }
            parent.addView(this, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        icon(bar, R.drawable.ic_back, "Back") { onBackPressed() }
        heading = TextView(this).apply {
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(getColor(R.color.text))
            setPadding(dp(6), 0, 0, 0)
        }
        bar.addView(heading, LinearLayout.LayoutParams(0, -2, 1f))
        actions = LinearLayout(this).apply { visibility = View.GONE }
        icon(actions, R.drawable.ic_download, "Save to phone gallery") { saveSelected() }
        icon(actions, R.drawable.ic_share, "Share") { Gallery.share(this, selected.toList()) }
        icon(actions, R.drawable.ic_delete, "Delete") { deleteSelected() }
        bar.addView(actions)
        root.addView(bar, LinearLayout.LayoutParams(-1, dp(52)))

        val tabRow = LinearLayout(this).apply { setPadding(dp(12), dp(4), dp(12), dp(8)) }
        listOf("All", "Recordings", "Snapshots").forEachIndexed { i, name ->
            val t = TextView(this).apply {
                text = name
                textSize = 14f
                gravity = Gravity.CENTER
                setPadding(dp(16), 0, dp(16), 0)
                setBackgroundResource(R.drawable.card)
                setOnClickListener { filter = i; selected.clear(); reload() }
            }
            tabs.add(t)
            tabRow.addView(t, LinearLayout.LayoutParams(-2, dp(36)).apply { marginEnd = dp(8) })
        }
        root.addView(tabRow)

        val frame = FrameLayout(this)
        grid = GridView(this).apply {
            numColumns = 3
            horizontalSpacing = dp(3)
            verticalSpacing = dp(3)
            setPadding(dp(3), 0, dp(3), dp(3))
            clipToPadding = false
        }
        frame.addView(grid, FrameLayout.LayoutParams(-1, -1))
        empty = TextView(this).apply {
            text = "Nothing here yet.\nRecordings and snapshots you take in the player show up here."
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(getColor(R.color.dim))
            setPadding(dp(32), 0, dp(32), 0)
        }
        frame.addView(empty, FrameLayout.LayoutParams(-1, -1))
        root.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)

        grid.adapter = adapter
        grid.setOnItemClickListener { _, _, pos, _ ->
            val f = files[pos]
            if (selected.isNotEmpty()) toggle(f)
            else if (Gallery.isVideo(f)) PlayerActivity.openFile(this, f)
            else ImageActivity.open(this, f)
        }
        grid.setOnItemLongClickListener { _, _, pos, _ -> toggle(files[pos]); true }
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun reload() {
        files = Gallery.list(this).filter {
            when (filter) { 1 -> Gallery.isVideo(it); 2 -> !Gallery.isVideo(it); else -> true }
        }
        selected.retainAll(files.toSet())
        empty.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
        tabs.forEachIndexed { i, t -> t.setTextColor(getColor(if (i == filter) R.color.accent else R.color.text)) }
        refresh()
    }

    private fun refresh() {
        heading.text = if (selected.isEmpty()) "Gallery" else "${selected.size} selected"
        actions.visibility = if (selected.isEmpty()) View.GONE else View.VISIBLE
        adapter.notifyDataSetChanged()
    }

    private fun toggle(f: File) {
        if (!selected.remove(f)) selected.add(f)
        refresh()
    }

    private fun saveSelected() {
        val list = selected.toList()
        val app = applicationContext
        Toast.makeText(this, "Saving…", Toast.LENGTH_SHORT).show()
        App.io.execute {
            val ok = list.count { Gallery.saveToPhone(app, it) }
            ui.post {
                Toast.makeText(app, if (ok == list.size) "Saved $ok to the phone gallery" else "Saved $ok of ${list.size}", Toast.LENGTH_SHORT).show()
                if (!isDestroyed) { selected.clear(); refresh() }
            }
        }
    }

    private fun deleteSelected() {
        val list = selected.toList()
        AlertDialog.Builder(this)
            .setMessage("Delete ${list.size} item${if (list.size == 1) "" else "s"} from MultiLive?\nCopies already saved to the phone gallery stay there.")
            .setPositiveButton("Delete") { _, _ ->
                list.forEach { Gallery.delete(this, it) }
                selected.clear()
                reload()
            }
            .setNegativeButton("Cancel", null).show()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (selected.isNotEmpty()) { selected.clear(); refresh() } else super.onBackPressed()
    }

    private class Cell(context: Context) : FrameLayout(context) {
        val image = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(0xFF1A1C23.toInt()) }
        val badge = TextView(context).apply {
            textSize = 11f
            setTextColor(0xFFFFFFFF.toInt())
            setShadowLayer(4f, 0f, 1f, 0xFF000000.toInt())
            setPadding(context.dp(6), context.dp(4), context.dp(6), context.dp(4))
        }
        val tick = TextView(context).apply {
            text = "✓"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(context.getColor(R.color.accent))
            }
        }
        var path: String? = null

        init {
            addView(image, LayoutParams(-1, -1))
            addView(badge, LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START))
            addView(tick, LayoutParams(context.dp(24), context.dp(24), Gravity.TOP or Gravity.END).apply {
                topMargin = context.dp(6); marginEnd = context.dp(6)
            })
        }

        override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, w) // square
    }

    private val adapter = object : BaseAdapter() {
        override fun getCount() = files.size
        override fun getItem(position: Int) = files[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val cell = (convertView as? Cell) ?: Cell(this@GalleryActivity)
            val f = files[position]
            val video = Gallery.isVideo(f)
            cell.tick.visibility = if (f in selected) View.VISIBLE else View.GONE
            cell.image.alpha = if (f in selected) 0.55f else 1f
            val saved = if (f.name in prefs.saved) "  ⤓" else ""
            cell.badge.text = (if (video) "▶ " + (durations[f.path]?.let { clock(it) } ?: "") else "") + saved
            if (cell.path != f.path) {
                cell.path = f.path
                cell.image.setImageBitmap(Gallery.thumbs.get(f.path))
                if (Gallery.thumbs.get(f.path) == null || (video && f.path !in durations)) {
                    App.io.execute {
                        val bmp = Gallery.thumbnail(f, 360)
                        val d = if (video) Gallery.durationMs(f) else 0L
                        ui.post {
                            if (video) durations[f.path] = d
                            if (cell.path == f.path) {
                                cell.image.setImageBitmap(bmp)
                                if (video) cell.badge.text = "▶ " + clock(d) + saved
                            }
                        }
                    }
                }
            }
            return cell
        }
    }
}

/** One snapshot, full screen. */
class ImageActivity : Activity() {
    companion object {
        fun open(context: Context, f: File) =
            context.startActivity(Intent(context, ImageActivity::class.java).putExtra("path", f.path))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val f = File(intent.getStringExtra("path") ?: "")
        if (!f.exists()) { finish(); return }
        val root = FrameLayout(this)
        val image = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        root.addView(image, FrameLayout.LayoutParams(-1, -1))
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.scrim_bottom)
            setPadding(0, dp(24), 0, dp(20))
        }
        fun icon(res: Int, desc: String, click: () -> Unit) = bar.addView(ImageView(this).apply {
            setImageResource(res)
            contentDescription = desc
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener { click() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(14); marginEnd = dp(14) })
        icon(R.drawable.ic_back, "Back") { finish() }
        icon(R.drawable.ic_download, "Save to phone gallery") {
            val app = applicationContext
            App.io.execute {
                val ok = Gallery.saveToPhone(app, f)
                runOnUiThread { Toast.makeText(app, if (ok) "Saved to the phone gallery" else "Could not save", Toast.LENGTH_SHORT).show() }
            }
        }
        icon(R.drawable.ic_share, "Share") { Gallery.share(this, listOf(f)) }
        icon(R.drawable.ic_delete, "Delete") {
            AlertDialog.Builder(this).setMessage("Delete this snapshot from MultiLive?")
                .setPositiveButton("Delete") { _, _ -> Gallery.delete(this, f); finish() }
                .setNegativeButton("Cancel", null).show()
        }
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        image.setOnClickListener { bar.visibility = if (bar.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        setContentView(root)
        App.io.execute {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.path, o)
            var s = 1
            while (o.outWidth / s > 4096 || o.outHeight / s > 4096) s *= 2
            val bmp = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s })
            runOnUiThread { if (!isDestroyed) image.setImageBitmap(bmp) }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.insetsController?.let {
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            it.hide(WindowInsets.Type.systemBars())
        }
    }
}
