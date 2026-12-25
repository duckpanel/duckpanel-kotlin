package io.duckpanel.android

import android.app.Activity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import io.duckpanel.DuckpanelInternal
import io.duckpanel.DuckpanelOptions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper

@OptIn(DuckpanelInternal::class)
@RunWith(RobolectricTestRunner::class)
@LooperMode(LooperMode.Mode.PAUSED)
class TapsTest {
    private fun burst(
        drag: Boolean = false,
        multi: Boolean = false,
        enabled: Boolean = true,
        content: (Activity) -> View = { Button(it) },
    ) = run {
        val app = RuntimeEnvironment.getApplication()
        val client = Duckpanel.init(app, "key", DuckpanelOptions("http://127.0.0.1:0", captureErrors = false, frustration = enabled))
        val controller = Robolectric.buildActivity(Activity::class.java).create()
        val activity = controller.get()
        val window = activity.window
        try {
            activity.setContentView(content(activity))
            controller.start().resume().visible()
            val decor = window.decorView
            if (!enabled) assertSame(activity, window.callback)

            fun send(
                action: Int,
                x: Float = decor.width / 2f,
            ) {
                val event =
                    if (action == MotionEvent.ACTION_POINTER_DOWN || action == MotionEvent.ACTION_POINTER_UP) {
                        val pointers = Array(2) { index -> MotionEvent.PointerProperties().apply { id = index } }
                        val points =
                            Array(2) { index ->
                                MotionEvent.PointerCoords().apply {
                                    this.x = x + index * 10
                                    y = decor.height / 2f
                                }
                            }
                        val indexed = action or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                        MotionEvent.obtain(0, 1, indexed, 2, pointers, points, 0, 0, 1f, 1f, 0, 0, 0, 0)
                    } else {
                        MotionEvent.obtain(0, 1, action, x, decor.height / 2f, 0)
                    }
                window.callback.dispatchTouchEvent(event)
                event.recycle()
            }
            repeat(3) {
                send(MotionEvent.ACTION_DOWN)
                if (multi) {
                    send(MotionEvent.ACTION_POINTER_DOWN)
                    send(MotionEvent.ACTION_POINTER_UP)
                }
                send(MotionEvent.ACTION_UP, if (drag) decor.width / 4f else decor.width / 2f)
            }
            // A distant click closes the burst without waiting for a timer.
            client.recordClick(0.0, 0.0, 1.0, 1.0, "other").join()
            client.register(JsonObject(emptyMap())).join() // Persist the append journal in state.json.
            val state = app.filesDir.walk().single { it.name == "state.json" }
            Json
                .parseToJsonElement(state.readText())
                .jsonObject
                .getValue("events")
                .jsonArray
                .map { it.jsonObject.getValue("props").jsonObject }
                .filter { it["\$kind"]?.jsonPrimitive?.content == "rage_click" }
        } finally {
            client.close().join()
            ShadowLooper.idleMainLooper()
            assertSame(activity, window.callback)
            controller.pause().stop().destroy()
        }
    }

    @Test fun button() {
        val props = burst { Button(it).apply { id = android.R.id.button1 } }.single()
        assertEquals("android.widget.Button#button1", props.getValue("\$target").jsonPrimitive.content)
        assertEquals("500", props.getValue("\$x").toString())
        assertEquals("500", props.getValue("\$y").toString())
        assertEquals("3", props.getValue("\$count").toString())
    }

    @Test fun clickableParent() {
        val props =
            burst {
                FrameLayout(it).apply {
                    isClickable = true
                    addView(View(it))
                }
            }.single()
        assertEquals("android.widget.FrameLayout", props.getValue("\$target").jsonPrimitive.content)
    }

    @Test fun markedParent() {
        val events =
            burst {
                FrameLayout(it).apply {
                    Duckpanel.noFrustration(this)
                    addView(Button(it))
                }
            }
        assertEquals(0, events.size)
    }

    @Test fun marked() = assertEquals(0, burst { Button(it).apply { Duckpanel.noFrustration(this) } }.size)

    @Test fun editor() = assertEquals(0, burst { EditText(it) }.size)

    @Test fun drag() = assertEquals(0, burst(drag = true).size)

    @Test fun multiTouch() = assertEquals(0, burst(multi = true).size)

    @Test fun disabled() = assertEquals(0, burst(enabled = false).size)
}
