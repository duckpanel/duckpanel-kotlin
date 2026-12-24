@file:OptIn(DuckpanelInternal::class)

package io.duckpanel.android

import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import android.webkit.WebView
import android.widget.ImageView
import android.widget.TextView
import io.duckpanel.AttachmentSource
import io.duckpanel.DuckpanelInternal
import io.duckpanel.Screenshot
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

internal class Screenshots(
    private val app: Application,
    private val request: (Window, Bitmap, PixelCopy.OnPixelCopyFinishedListener, Handler) -> Unit = { window, bitmap, listener, handler ->
        if (Build.VERSION.SDK_INT >= 26) PixelCopy.request(window, bitmap, listener, handler)
    },
) : AttachmentSource,
    Application.ActivityLifecycleCallbacks {
    val thread = HandlerThread("duckpanel-capture").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile private var closed = false
    private var resumed: Activity? = null
    private var decor: View? = null
    private var drawn: List<Rect>? = null
    private val listener =
        ViewTreeObserver.OnDrawListener {
            drawn = runCatching { decor?.rectangles(true) }.getOrNull()
        }

    init {
        app.registerActivityLifecycleCallbacks(this)
    }

    fun close() {
        closed = true
        app.unregisterActivityLifecycleCallbacks(this)
        thread.quit()
        val main = Looper.getMainLooper()
        if (Looper.myLooper() == main) detach() else Handler(main).post { detach() }
    }

    private fun detach() {
        val root = decor
        resumed = null
        decor = null
        drawn = null
        if (root == null) return
        runCatching { root.viewTreeObserver.removeOnDrawListener(listener) }.onFailure {
            // Android forbids removing a draw listener during draw dispatch.
            root.post { runCatching { root.viewTreeObserver.removeOnDrawListener(listener) }.getOrDefault(Unit) }
        }
    }

    override fun onActivityResumed(activity: Activity) {
        if (closed || resumed === activity) return
        detach()
        runCatching {
            val root = activity.window?.decorView ?: return
            root.viewTreeObserver.addOnDrawListener(listener)
            decor = root
            resumed = activity
            root.invalidate()
        }.onFailure { detach() }
    }

    override fun onActivityPaused(activity: Activity) {
        if (resumed === activity) detach()
    }

    override fun onActivityCreated(
        activity: Activity,
        state: Bundle?,
    ) = Unit

    override fun onActivityStarted(activity: Activity) = Unit

    override fun onActivityStopped(activity: Activity) = Unit

    override fun onActivityDestroyed(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(
        activity: Activity,
        state: Bundle,
    ) = Unit

    override fun log(): List<String>? = null

    override fun screenshot(mask: Boolean): Screenshot? {
        val image = bitmap(mask) ?: return null
        return Screenshot("image/jpeg") { retry ->
            val bytes = ByteArrayOutputStream()
            if (image.compress(Bitmap.CompressFormat.JPEG, if (retry) 40 else 70, bytes)) bytes.toByteArray() else null
        }
    }

    fun bitmap(mask: Boolean): Bitmap? {
        if (Build.VERSION.SDK_INT < 26) return null
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
        val task = FutureTask { capture(mask, deadline) }
        return try {
            val main = Looper.getMainLooper()
            if (Looper.myLooper() == main) task.run() else Handler(main).post(task)
            task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)?.takeIf { System.nanoTime() < deadline }
        } catch (_: InterruptedException) {
            task.cancel(false)
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            task.cancel(false)
            null
        }
    }

    private fun capture(
        mask: Boolean,
        deadline: Long,
    ): Bitmap? {
        val window = resumed?.window ?: return null
        if (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0) return null
        val root = window.peekDecorView() ?: return null
        if (root.width == 0 || root.height == 0) return null
        if (root.isLayoutRequested || root.isDirty) return null
        if (root !== decor) return null
        val previous = drawn ?: return null
        val rectangles = root.rectangles(mask) ?: return null
        if (System.nanoTime() >= deadline) return null
        val image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        val done = CountDownLatch(1)
        var success = false
        request(window, image, {
            success = it == PixelCopy.SUCCESS
            done.countDown()
        }, handler)
        try {
            if (!done.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) || !success) return null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        }
        val canvas = Canvas(image)
        val black = Paint().apply { color = Color.BLACK }
        if (mask) previous.forEach { canvas.drawRect(it, black) }
        rectangles.forEach { canvas.drawRect(it, black) }
        val longest = maxOf(image.width, image.height)
        if (longest <= 1280) return image
        val scale = 1280.0 / longest
        return Bitmap.createScaledBitmap(image, (image.width * scale).roundToInt(), (image.height * scale).roundToInt(), true)
    }

    private fun View.rectangles(mask: Boolean): List<Rect>? {
        val rectangles = mutableListOf<Rect>()
        if (!collect(mask, rectangles)) return null
        // Global visible rectangles are relative to the decor, which can pan with the keyboard.
        if (rectangles.isNotEmpty()) {
            val location = IntArray(2)
            getLocationInWindow(location)
            rectangles.forEach { it.offset(location[0], location[1]) }
        }
        return rectangles
    }

    private fun View.marked(id: Int): Boolean =
        when (getTag(id)) {
            null, false, "false" -> false
            else -> true
        }

    private fun View.collect(
        mask: Boolean,
        rectangles: MutableList<Rect>,
    ): Boolean {
        if (visibility != View.VISIBLE || alpha <= 0) return true
        if (animation?.hasEnded() == false) return false
        if (marked(R.id.duckpanel_no_capture)) return false
        val checkMask = mask && !marked(R.id.duckpanel_unmask)
        val cover = checkMask && (marked(R.id.duckpanel_mask) || sensitive())
        if (cover) {
            val rect = Rect()
            if (getGlobalVisibleRect(rect)) {
                rect.inset(-1, -1)
                rectangles.add(rect)
            }
        }
        // Even inside covered or unmasked groups, a no-capture tag vetoes the whole picture.
        if (this is ViewGroup) {
            for (i in 0 until childCount) {
                if (!getChildAt(i).collect(checkMask && !cover, rectangles)) return false
            }
        }
        return true
    }

    private fun View.sensitive(): Boolean {
        if (this is TextView || this is ImageView || this is WebView || this is SurfaceView || this is TextureView) return true
        var type: Class<*>? = javaClass
        while (type != null) {
            if (type.name == "androidx.compose.ui.platform.AndroidComposeView") return true
            type = type.superclass
        }
        return false
    }
}
