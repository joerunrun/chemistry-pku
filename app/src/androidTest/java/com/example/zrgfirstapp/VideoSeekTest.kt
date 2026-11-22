package com.example.zrgfirstapp

import android.content.Intent
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.VideoView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VideoSeekTest {
    @Test fun swipeSeeksBothPlayingEyes() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val movie = File(ctx.cacheDir, "seek-test.mp4")
        inst.context.assets.open("seek.mp4").use { input -> movie.outputStream().use(input::copyTo) }
        val intent = Intent(ctx, MainActivity::class.java).putExtra("skip_update_check", true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ActivityScenario.launch<MainActivity>(intent).use { scenario ->
                scenario.onActivity { a ->
                    val type = MainActivity::class.java.declaredClasses.single { it.simpleName == "DemoVideo" }
                    val ctor = type.declaredConstructors.single().apply { isAccessible = true }
                    val play = MainActivity::class.java.getDeclaredMethod("playDemoVideo", type).apply { isAccessible = true }
                    play.invoke(a, ctor.newInstance("fixture", "fixture", movie.toURI().toString()))
                }
                fun positions(): List<Int> {
                    var values = emptyList<Int>()
                    scenario.onActivity { a ->
                        values = listOf(R.id.left_eye_panel, R.id.right_eye_panel).map { eye ->
                            a.findViewById<android.view.View>(eye).findViewById<VideoView>(R.id.demo_video_view).currentPosition
                        }
                    }
                    return values
                }
                val deadline = SystemClock.elapsedRealtime() + 12_000
                while (positions().any { it < 100 } && SystemClock.elapsedRealtime() < deadline) Thread.sleep(100)
                assertTrue("both eyes playing", positions().all { it in 100..10000 })
                scenario.onActivity { a ->
                    val time = SystemClock.uptimeMillis()
                    for ((action, x) in listOf(MotionEvent.ACTION_DOWN to 260f, MotionEvent.ACTION_MOVE to 550f, MotionEvent.ACTION_UP to 550f)) {
                        val event = MotionEvent.obtain(time, SystemClock.uptimeMillis(), action, x, 140f, 0)
                        a.dispatchTouchEvent(event)
                        event.recycle()
                    }
                }
                Thread.sleep(800)
                assertTrue("both eyes seek forward", positions().all { it > 10000 })
                scenario.onActivity { it.onBackPressed() }
                Thread.sleep(1100)
                assertTrue("both players stopped", positions().all { it == 0 })
            }
        } finally { movie.delete() }
    }
}
