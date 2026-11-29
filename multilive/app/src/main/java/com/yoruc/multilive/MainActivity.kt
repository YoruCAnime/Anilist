package com.yoruc.multilive

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var favBox: LinearLayout
    private val urlPattern = Regex("""https?://[^\s"'<>]+""")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(24))
        }
        val scroll = ScrollView(this).apply { addView(col) }
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }

        col.addView(TextView(this).apply {
            text = "MultiLive"
            textSize = 28f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(getColor(R.color.text))
        })
        col.addView(TextView(this).apply {
            text = "Streams only. No chat, no gifts, no pop-ups."
            textSize = 14f
            setTextColor(getColor(R.color.dim))
            setPadding(0, dp(2), 0, dp(18))
        })

        for (p in Platforms.all) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.card)
                setPadding(dp(16), 0, dp(16), 0)
                setOnClickListener { BrowserActivity.open(this@MainActivity, p.home) }
            }
            card.addView(TextView(this).apply {
                text = p.name.take(1)
                textSize = 20f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(0xFF101014.toInt())
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(p.color) }
            }, LinearLayout.LayoutParams(dp(44), dp(44)))
            val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), 0, 0, 0) }
            texts.addView(TextView(this).apply {
                text = p.name; textSize = 17f; typeface = Typeface.DEFAULT_BOLD; setTextColor(getColor(R.color.text))
            })
            texts.addView(TextView(this).apply { text = p.about; textSize = 13f; setTextColor(getColor(R.color.dim)) })
            card.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            col.addView(card, LinearLayout.LayoutParams(-1, dp(76)).apply { bottomMargin = dp(10) })
        }

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun tile(icon: Int, label: String, click: () -> Unit) {
            val t = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundResource(R.drawable.card)
                setOnClickListener { click() }
            }
            t.addView(ImageView(this).apply { setImageResource(icon) }, LinearLayout.LayoutParams(dp(26), dp(26)))
            t.addView(TextView(this).apply {
                text = label; textSize = 13f; setTextColor(getColor(R.color.text)); setPadding(0, dp(6), 0, 0); gravity = Gravity.CENTER
            })
            row.addView(t, LinearLayout.LayoutParams(0, dp(84), 1f).apply { marginEnd = dp(8) })
        }
        tile(R.drawable.ic_gallery, "Gallery") { startActivity(Intent(this, GalleryActivity::class.java)) }
        tile(R.drawable.ic_link, "Open link") { askLink() }
        tile(R.drawable.ic_settings, "Settings") { settings() }
        col.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        col.addView(TextView(this).apply {
            text = "Favorites"
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(getColor(R.color.text))
            setPadding(0, dp(24), 0, dp(8))
        })
        favBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(favBox)

        setContentView(scroll)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** A link shared to MultiLive from another app. */
    private fun handleIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        intent.action = null
        urlPattern.find(text)?.value?.let { openUrl(it) }
    }

    private fun openUrl(url: String) {
        if (Platforms.isDirectStream(url)) PlayerActivity.open(this, listOf(url), url.substringBefore('?').substringAfterLast('/'), null, null, "live")
        else BrowserActivity.open(this, url)
    }

    override fun onResume() {
        super.onResume()
        favBox.removeAllViews()
        val favs = prefs.favorites
        if (favs.isEmpty()) {
            favBox.addView(TextView(this).apply {
                text = "Tap the star at the top of a page to keep it here."
                textSize = 13f
                setTextColor(getColor(R.color.dim))
            })
        }
        for (f in favs) {
            favBox.addView(TextView(this).apply {
                text = f.title
                textSize = 15f
                maxLines = 1
                gravity = Gravity.CENTER_VERTICAL
                setTextColor(getColor(R.color.text))
                setBackgroundResource(R.drawable.card)
                setPadding(dp(16), 0, dp(16), 0)
                setOnClickListener { openUrl(f.url) }
                setOnLongClickListener {
                    AlertDialog.Builder(this@MainActivity).setMessage("Remove \"${f.title}\" from favorites?")
                        .setPositiveButton("Remove") { _, _ -> prefs.toggleFavorite(f.title, f.url); onResume() }
                        .setNegativeButton("Cancel", null).show()
                    true
                }
            }, LinearLayout.LayoutParams(-1, dp(52)).apply { bottomMargin = dp(8) })
        }
    }

    private fun askLink() {
        val input = EditText(this).apply {
            hint = "https://…"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            val clip = (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
            val pasted = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString() ?: ""
            urlPattern.find(pasted)?.value?.let { setText(it) }
        }
        val box = FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(input) }
        AlertDialog.Builder(this).setTitle("Open a stream page or stream link").setView(box)
            .setPositiveButton("Open") { _, _ ->
                var u = input.text.toString().trim()
                if (u.isNotEmpty()) {
                    if (!u.startsWith("http")) u = "https://$u"
                    openUrl(u)
                }
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun settings() {
        val names = arrayOf(
            "Open the clean player by itself on stream pages",
            "Also save every recording and snapshot to the phone gallery",
            "Record at 720p (smaller files)",
            "Snapshots as PNG (larger, lossless)"
        )
        val state = booleanArrayOf(prefs.autoOpen, prefs.autoSave, prefs.record720, prefs.png)
        AlertDialog.Builder(this).setTitle("Settings")
            .setMultiChoiceItems(names, state) { _, i, on ->
                when (i) {
                    0 -> prefs.autoOpen = on
                    1 -> prefs.autoSave = on
                    2 -> prefs.record720 = on
                    3 -> prefs.png = on
                }
            }
            .setPositiveButton("Done", null).show()
    }
}
