package com.oversample.x8remote

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** The connection's events, newest last, for working out what happened in the field:
    each try to connect, each drop, the unlock, and each change of state. */
class LogActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LinkHub.init(this)
        val pad = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 16f, resources.displayMetrics).toInt()
        val pageCommit = try {
            assets.open("page/page-commit.txt").bufferedReader().use { it.readText().trim() }
        } catch (error: java.io.IOException) {
            "unknown"
        }
        val header = getString(R.string.log_app_version, BuildConfig.VERSION_NAME) + "\n" +
            getString(R.string.log_page_version, pageCommit)
        val lines = LinkHub.log

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.page_background))
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left + pad, bars.top + pad, bars.right + pad, bars.bottom + pad)
                WindowInsets.CONSUMED
            }
        }
        column.addView(TextView(this).apply {
            setText(R.string.log_title)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(getColor(R.color.page_text))
        })
        column.addView(TextView(this).apply {
            text = header
            setTextColor(getColor(R.color.page_muted))
            setPadding(0, pad / 2, 0, pad / 2)
        })
        column.addView(Button(this).apply {
            setText(R.string.log_copy)
            isAllCaps = false
            isEnabled = lines.isNotEmpty()
            setOnClickListener {
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText(getString(R.string.log_title), header + "\n\n" + lines.joinToString("\n")))
                /* Android 13 and later show their own note for a copy. */
                if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(this@LogActivity, R.string.log_copied, Toast.LENGTH_SHORT).show()
            }
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { gravity = Gravity.START })
        val scroll = ScrollView(this)
        scroll.addView(TextView(this).apply {
            text = if (lines.isEmpty()) getString(R.string.log_empty) else lines.joinToString("\n")
            typeface = if (lines.isEmpty()) Typeface.DEFAULT else Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(getColor(if (lines.isEmpty()) R.color.page_muted else R.color.page_text))
            setTextIsSelectable(true)
            setPadding(0, pad / 2, 0, 0)
        })
        column.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(column)
        /* The newest lines are at the end. */
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }
}
