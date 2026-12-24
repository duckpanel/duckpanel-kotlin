@file:OptIn(DuckpanelInternal::class)

package io.duckpanel.android

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.view.WindowManager
import android.view.animation.Transformation
import android.view.animation.TranslateAnimation
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.compose.ui.platform.AndroidComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import io.duckpanel.DuckpanelInternal
import io.duckpanel.DuckpanelOptions
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = ScreenshotsTest.App::class, qualifiers = "w480dp-h800dp-mdpi")
class ScreenshotsTest {
    class App : Application() {
        var registrations = 0
        internal val sources = mutableListOf<Screenshots>()

        override fun registerActivityLifecycleCallbacks(callback: ActivityLifecycleCallbacks) {
            super.registerActivityLifecycleCallbacks(callback)
            if (callback is Screenshots) {
                registrations++
                sources.add(callback)
            }
        }

        override fun unregisterActivityLifecycleCallbacks(callback: ActivityLifecycleCallbacks) {
            super.unregisterActivityLifecycleCallbacks(callback)
            if (callback is Screenshots) sources.remove(callback)
        }
    }

    private val app = RuntimeEnvironment.getApplication() as App
    private val source by lazy { Screenshots(app) }

    @After
    fun close() {
        app.sources.toList().forEach { it.close() }
    }

    private fun show(vararg views: View): Activity {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val layout = LinearLayout(activity)
        layout.orientation = LinearLayout.VERTICAL
        layout.setBackgroundColor(Color.WHITE)
        views.forEach { layout.addView(it, 240, 80) }
        activity.setContentView(layout)
        shadowOf(Looper.getMainLooper()).idle()
        return activity
    }

    private fun Bitmap.colors(view: View): Set<Int> {
        val rect = Rect()
        assertTrue(view.getGlobalVisibleRect(rect))
        val pixels = IntArray(rect.width() * rect.height())
        getPixels(pixels, 0, rect.width(), rect.left, rect.top, rect.width(), rect.height())
        return pixels.toSet()
    }

    @Test
    fun masksPrivatePixelsBeforeEncoding() {
        assertNull(source.bitmap(true))
        val text =
            TextView(app).apply {
                text = "Private"
                setTextColor(Color.RED)
            }
        val field =
            EditText(app).apply {
                setText("Secret")
                setTextColor(Color.BLUE)
            }
        val image =
            ImageView(app).apply {
                setImageDrawable(ColorDrawable(Color.GREEN))
                setPadding(12, 12, 12, 12)
            }
        val safe =
            TextView(app).apply {
                setText("Public")
                setTextColor(Color.BLUE)
            }
        Duckpanel.unmask(safe)
        val compose = AndroidComposeView(app).apply { setBackgroundColor(Color.GREEN) }
        val marked = View(app).apply { setBackgroundColor(Color.RED) }
        Duckpanel.mask(marked)
        show(text, field, image, safe, compose, marked)
        val masked = source.bitmap(true)!!
        for (view in listOf(text, field, image, compose, marked)) assertEquals(setOf(Color.BLACK), masked.colors(view))
        assertTrue(masked.colors(safe).size > 1)
        assertTrue(source.bitmap(false)!!.colors(text).size > 1)
        val shot = source.screenshot(false)!!
        assertEquals("image/jpeg", shot.contentType)
        assertTrue(shot.encode(true)!!.size < shot.encode(false)!!.size)
    }

    @Test
    fun masksPannedTextInWindowCoordinates() {
        val label =
            TextView(app).apply {
                text = "Secret"
                setTextColor(Color.RED)
            }
        val location = IntArray(2)
        val capture =
            Screenshots(app) { _, bitmap, listener, _ ->
                // Model the window surface at its panned position.
                bitmap.eraseColor(Color.WHITE)
                val canvas = Canvas(bitmap)
                canvas.translate(location[0].toFloat(), location[1].toFloat())
                label.draw(canvas)
                listener.onPixelCopyFinished(PixelCopy.SUCCESS)
            }
        val root = show(View(app), label).window.decorView
        val parent = root.parent
        val scroll = parent.javaClass.getDeclaredField("mCurScrollY").apply { isAccessible = true }
        val original = scroll.getInt(parent)
        try {
            label.getLocationInWindow(location)
            val top = location[1]
            scroll.setInt(parent, 60)
            label.getLocationInWindow(location)
            assertEquals(top - 60, location[1])
            val bitmap = capture.bitmap(true)!!
            val pixels = IntArray(label.width * label.height)
            bitmap.getPixels(pixels, 0, label.width, location[0], location[1], label.width, label.height)
            assertEquals(setOf(Color.BLACK), pixels.toSet())
        } finally {
            scroll.setInt(parent, original)
        }
    }

    @Test
    fun preservesInterruptWhileWaitingForMain() {
        val capture = source
        val result =
            FutureTask {
                Thread.currentThread().interrupt()
                assertNull(capture.bitmap(true))
                Thread.currentThread().isInterrupted
            }
        Thread(result).start()
        assertTrue(result.get(2, TimeUnit.SECONDS))
    }

    @Test
    fun preservesInterruptWhileWaitingForCopy() {
        val capture = Screenshots(app) { _, _, _, _ -> Thread.currentThread().interrupt() }
        show()
        try {
            assertNull(capture.bitmap(true))
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun failedOrMissingCopyCallbackDropsPicture() {
        var attempts = 0
        val capture =
            Screenshots(app) { _, _, listener, _ ->
                if (++attempts == 1) listener.onPixelCopyFinished(PixelCopy.ERROR_SOURCE_NO_DATA)
            }
        show()
        assertNull(capture.bitmap(true))
        assertNull(capture.bitmap(true))
        assertEquals(2, attempts)
    }

    @Test
    fun secureWindowNeverRequestsCopy() {
        var requested = false
        val capture = Screenshots(app) { _, _, _, _ -> requested = true }
        show().window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        assertNull(capture.bitmap(false))
        assertFalse(requested)
    }

    @Test
    fun scrollKeepsOldMask() = movedText { group, _ -> group.scrollTo(0, 35) }

    @Test
    fun translationKeepsOldMask() = movedText { _, text -> text.translationY = 35f }

    private fun movedText(move: (LinearLayout, TextView) -> Unit) {
        val text = TextView(app).apply { setText("Private") }
        // Keep the decor clean to exercise the union even when translation invalidates its parent.
        val group =
            object : LinearLayout(app) {
                override fun onDescendantInvalidated(
                    child: View,
                    target: View,
                ) = Unit

                @Deprecated("Software invalidation")
                override fun invalidateChildInParent(
                    location: IntArray,
                    dirty: Rect,
                ) = null
            }
        group.addView(text, 200, 70)
        val capture =
            Screenshots(app) { _, image, listener, _ ->
                image.eraseColor(Color.WHITE)
                listener.onPixelCopyFinished(PixelCopy.SUCCESS)
            }
        show(group)
        val old = Rect()
        assertTrue(text.getGlobalVisibleRect(old))
        move(group, text)
        val image = capture.bitmap(true)!!
        assertEquals(setOf(Color.BLACK), image.colors(text))
        val pixels = IntArray(old.width() * old.height())
        image.getPixels(pixels, 0, old.width(), old.left, old.top, old.width(), old.height())
        assertEquals(setOf(Color.BLACK), pixels.toSet())
    }

    @Test
    fun requiresDrawAfterResume() {
        val activity = show()
        source.onActivityResumed(activity)
        assertNull(source.bitmap(true))
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(source.bitmap(true))
    }

    @Test
    fun lastDrawCanVetoCapture() {
        val view = View(app)
        Duckpanel.noCapture(view)
        assertNull(source.bitmap(false))
        show(view)
        Duckpanel.noCapture(view, false)
        assertNull(source.bitmap(false))
    }

    @Test
    fun stopsWalkingAfterPauseAndClose() {
        var walks = 0
        val view =
            object : TextView(app) {
                override fun getGlobalVisibleRect(
                    rect: Rect,
                    globalOffset: Point?,
                ): Boolean {
                    walks++
                    return super.getGlobalVisibleRect(rect, globalOffset)
                }
            }
        assertNull(source.bitmap(true))
        val activity = show(view)
        val observer = activity.window.decorView.viewTreeObserver
        walks = 0
        observer.dispatchOnDraw()
        assertEquals(1, walks)
        source.onActivityPaused(activity)
        observer.dispatchOnDraw()
        assertEquals(1, walks)
        source.onActivityResumed(activity)
        observer.dispatchOnDraw()
        assertEquals(2, walks)
        source.close()
        observer.dispatchOnDraw()
        assertEquals(2, walks)
    }

    @Test
    fun initDuringResumeRechecksOwner() {
        val activity = Robolectric.buildActivity(ConsentActivity::class.java).setup().get()
        activity.lifecycle.currentState = Lifecycle.State.STARTED
        val client = Duckpanel.init(activity, "test-key", DuckpanelOptions(attachScreenshot = true))
        try {
            activity.lifecycle.currentState = Lifecycle.State.RESUMED
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(app.sources.single().bitmap(true))
        } finally {
            client.close().get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun rejectsUndrawnChanges() {
        val text = TextView(app).apply { text = "Private" }
        val group = LinearLayout(app).apply { addView(text) }
        assertNull(source.bitmap(true))
        show(group)
        val main = shadowOf(Looper.getMainLooper())
        assertNotNull(source.bitmap(true))
        for (hidden in listOf(View.INVISIBLE, View.GONE)) {
            text.visibility = hidden
            assertNull(source.bitmap(true))
            main.idle()
            assertNotNull(source.bitmap(true))
            text.visibility = View.VISIBLE
            main.idle()
        }
        group.removeView(text)
        assertNull(source.bitmap(true))
        main.idle()
        assertNotNull(source.bitmap(true))
    }

    @Test
    fun rejectsRunningAnimation() {
        val text = TextView(app)
        assertNull(source.bitmap(true))
        show(text)
        assertNotNull(source.bitmap(true))
        text.animation =
            TranslateAnimation(0f, 120f, 0f, 0f).apply {
                duration = 5000
                startNow()
            }
        assertFalse(text.animation.hasEnded())
        assertNull(source.bitmap(true))
    }

    @Test
    fun rejectsFinishedAnimationWithFillAfter() {
        val text = TextView(app)
        assertNull(source.bitmap(true))
        show(text)
        assertNotNull(source.bitmap(true))
        text.animation =
            TranslateAnimation(0f, 120f, 0f, 0f).apply {
                duration = 100
                fillAfter = true
            }
        text.animation.startTime = 0
        text.animation.getTransformation(100, Transformation())
        assertTrue(text.animation.hasEnded())
        assertNull(source.bitmap(true))
    }

    class ConsentActivity :
        Activity(),
        LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }

    @Test
    fun initWithAlreadyResumedOwner() {
        val activity = Robolectric.buildActivity(ConsentActivity::class.java).setup().get()
        activity.lifecycle.currentState = Lifecycle.State.RESUMED
        shadowOf(Looper.getMainLooper()).idle()
        val client = Duckpanel.init(activity, "test-key", DuckpanelOptions(attachScreenshot = true))
        try {
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(app.sources.single().bitmap(true))
        } finally {
            client.close().get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun noCaptureEvenInsideUnmaskedGroup() {
        val child = View(app)
        val group = LinearLayout(app).apply { addView(child) }
        Duckpanel.unmask(group)
        Duckpanel.noCapture(child)
        assertNull(source.bitmap(true))
        show(group)
        assertNull(source.bitmap(true))
        assertNull(source.bitmap(false))
        child.visibility = View.INVISIBLE
        assertNull(source.bitmap(false))
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(source.bitmap(true))
        child.visibility = View.VISIBLE
        shadowOf(Looper.getMainLooper()).idle()
        child.setTag(R.id.duckpanel_no_capture, "false")
        child.invalidate()
        shadowOf(Looper.getMainLooper()).idle()
        assertNotNull(source.bitmap(true))
    }

    @Test
    fun brokenRectangleDropsCapture() {
        val view =
            object : View(app) {
                override fun getGlobalVisibleRect(
                    rect: Rect,
                    globalOffset: Point?,
                ): Boolean = error("broken")
            }
        Duckpanel.mask(view)
        assertNull(source.bitmap(true))
        show(view)
        assertNull(source.bitmap(true))
        assertNull(source.bitmap(false))
    }

    @Test
    @Config(qualifiers = "w800dp-h1600dp-mdpi")
    fun backgroundCallerGetsScaledBitmap() {
        assertNull(source.bitmap(true))
        show()
        val task = FutureTask { source.bitmap(true) }
        Thread(task).start()
        val main = shadowOf(Looper.getMainLooper())
        while (!task.isDone && main.isIdle) Thread.yield()
        main.idle()
        val bitmap = task.get(1, TimeUnit.SECONDS)!!
        assertEquals(1280, maxOf(bitmap.width, bitmap.height))
    }

    @Test
    fun onlyEnabledClientRegistersAndCloseStopsCapture() {
        Duckpanel.init(app, "test-key").close().get(5, TimeUnit.SECONDS)
        assertEquals(0, app.registrations)
        val client = Duckpanel.init(app, "test-key", DuckpanelOptions(attachScreenshot = true))
        val thread = app.sources.single().thread
        assertTrue(thread.isAlive)
        client.close().get(5, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(app.sources.isEmpty())
        thread.join(1000)
        assertFalse(thread.isAlive)
    }
}
