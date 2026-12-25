package io.duckpanel.android

import android.app.Activity
import android.app.Application
import android.graphics.Rect
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.widget.TextView
import io.duckpanel.DuckpanelClient
import io.duckpanel.DuckpanelInternal
import kotlin.math.hypot

@OptIn(DuckpanelInternal::class)
internal class Taps(
    private val app: Application,
    private val client: DuckpanelClient,
) : Application.ActivityLifecycleCallbacks {
    private val callbacks = mutableMapOf<Window, Callback>()

    init {
        app.registerActivityLifecycleCallbacks(this)
    }

    override fun onActivityResumed(activity: Activity) {
        val window = activity.window
        if (window in callbacks || activity.isDestroyed) return
        val callback = Callback(window, window.callback ?: return)
        callbacks[window] = callback
        window.callback = callback
    }

    override fun onActivityDestroyed(activity: Activity) {
        callbacks.remove(activity.window)?.detach()
    }

    fun close() {
        app.unregisterActivityLifecycleCallbacks(this)
        callbacks.values.forEach { it.detach() }
        callbacks.clear()
    }

    private inner class Callback(
        val window: Window,
        val delegate: Window.Callback,
    ) : Window.Callback by delegate {
        private val slop = ViewConfiguration.get(window.context).scaledTouchSlop
        private var down = false
        private var x = 0f
        private var y = 0f

        fun detach() {
            if (window.callback === this) window.callback = delegate
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.pointerCount != 1) {
                down = false
            } else {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        x = event.x
                        y = event.y
                        down = true
                    }
                    MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> down = false
                    MotionEvent.ACTION_UP -> {
                        if (down && hypot(event.x - x, event.y - y) <= slop && callbacks[window] === this) {
                            runCatching { tap(window.decorView, event.x, event.y) }.getOrElse { Unit }
                        }
                        down = false
                    }
                }
            }
            return delegate.dispatchTouchEvent(event)
        }
    }

    private fun tap(
        decor: View,
        x: Float,
        y: Float,
    ) {
        val hit = decor.hit(x.toInt(), y.toInt(), Rect()) ?: return
        if (hit.onCheckIsTextEditor() || (hit is TextView && hit.hasSelection())) return
        val path = generateSequence(hit) { it.parent as? View }
        if (path.any { it.getTag(R.id.duckpanel_no_frustration) == true }) return
        val target = path.firstOrNull { it.isClickable } ?: hit
        val id = if (target.id == View.NO_ID) null else runCatching { target.resources.getResourceEntryName(target.id) }.getOrNull()
        val name = target.javaClass.name + (id?.let { "#$it" } ?: "")
        val density =
            decor.resources.displayMetrics.density
                .toDouble()
        client.recordClick(x / density, y / density, decor.width / density, decor.height / density, name)
    }

    private fun View.hit(
        x: Int,
        y: Int,
        bounds: Rect,
    ): View? {
        if (visibility != View.VISIBLE || alpha == 0f || !getGlobalVisibleRect(bounds) || !bounds.contains(x, y)) return null
        if (this is ViewGroup) {
            for (i in childCount - 1 downTo 0) {
                getChildAt(i).hit(x, y, bounds)?.let { return it }
            }
        }
        return this
    }

    override fun onActivityCreated(
        activity: Activity,
        state: Bundle?,
    ) = Unit

    override fun onActivityStarted(activity: Activity) = Unit

    override fun onActivityStopped(activity: Activity) = Unit

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(
        activity: Activity,
        state: Bundle,
    ) = Unit
}
