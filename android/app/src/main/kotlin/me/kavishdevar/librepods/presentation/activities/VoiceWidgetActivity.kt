/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.presentation.activities

import android.app.Activity
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.util.SizeF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import androidx.core.view.allViews
import androidx.core.view.ancestors
import me.kavishdevar.librepods.R

class VoiceWidgetActivity : Activity() {
    private val host by lazy { AppWidgetHost(this, 34) }
    private val manager by lazy { AppWidgetManager.getInstance(this) }
    private val provider = ComponentName(
        "com.google.android.apps.bard",
        "com.google.android.apps.bard.widget.RobinToolBarAppWidgetReceiver"
    )
    private var id = 0

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        bind(state?.getInt("id"), state == null)
    }

    // Only one activity may listen on this host ID at a time.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (id != 0 && manager.getAppWidgetInfo(id) == null) return
        pending = null
        setIntent(intent)
        bind(null, true)
        if (hasWindowFocus()) launchIfReady()
    }

    private fun bind(savedId: Int?, fromGesture: Boolean) {
        id = savedId ?: host.appWidgetIds.firstOrNull {
            manager.getAppWidgetInfo(it)?.provider == provider
        } ?: 0
        if (id != 0) {
            if (manager.getAppWidgetInfo(id) != null) display(fromGesture) else if (fromGesture) finish()
            return
        }
        if (manager.installedProviders.none { it.provider == provider }) {
            Toast.makeText(this, R.string.live_unavailable, Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        id = host.allocateAppWidgetId()
        if (manager.bindAppWidgetIdIfAllowed(id, provider)) display()
        else startActivityForResult(Intent(AppWidgetManager.ACTION_APPWIDGET_BIND).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, provider)
        }, 1)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("id", id)
        super.onSaveInstanceState(outState)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 1) return
        if (resultCode == RESULT_OK) display() else {
            host.deleteAppWidgetId(id)
            finish()
        }
    }

    private fun display(fromGesture: Boolean = false) {
        val info = manager.getAppWidgetInfo(id)
        if (info?.provider != provider) return finish()
        val widget = host.createView(this, id, info)
        val height = 120
        val width = resources.configuration.screenWidthDp
        widget.updateAppWidgetSize(Bundle(), listOf(SizeF(width.toFloat(), height.toFloat())))
        setContentView(FrameLayout(this).apply {
            setOnClickListener { finish() }
            addView(widget, FrameLayout.LayoutParams(-1, (height * resources.displayMetrics.density).toInt(), Gravity.CENTER))
            addView(android.widget.Button(context).apply {
                setText(android.R.string.cancel)
                setOnClickListener { finish() }
            }, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = (64 * resources.displayMetrics.density).toInt()
            })
        })
        pending = if (fromGesture) widget else null
    }

    // Only a fresh stem gesture may start audio. Never replay it after a dialog or on return.
    private var pending: View? = null

    override fun onResume() {
        super.onResume()
        launchIfReady()
    }

    private fun launchIfReady() {
        val widget = pending ?: return
        widget.postDelayed({
            if (pending !== widget) return@postDelayed
            pending = null
            if (!widget.isShown || !hasWindowFocus() || isFinishing) return@postDelayed
            val clicked = widget.liveButton()?.performClick() == true
            if (clicked) finish()
        }, 300L)
    }

    override fun onPause() {
        pending = null
        super.onPause()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        pending = null
        return super.dispatchTouchEvent(event)
    }

    override fun onStart() {
        super.onStart()
        host.startListening()
    }

    override fun onStop() {
        host.stopListening()
        super.onStop()
    }
}

// Never match by position or by "Live" alone. Adjacent actions share video and screen.
private fun View.liveButton(): View? {
    val label = allViews.singleOrNull {
        it.isShown && it.contentDescription?.toString() in setOf("Parla con Gemini Live", "Talk to Gemini Live")
    } ?: return null
    return (sequenceOf(label) + label.ancestors.filterIsInstance<View>())
        .takeWhile { it !== this }
        .firstOrNull { it.isClickable }
        ?.takeIf { it.isEnabled && it.hasOnClickListeners() }
}
