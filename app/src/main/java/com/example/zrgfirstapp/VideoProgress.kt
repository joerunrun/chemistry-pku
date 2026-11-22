package com.example.zrgfirstapp

import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.VideoView
import java.util.Locale

internal class VideoProgress(private val videos: List<VideoView>) {
    private val handler = Handler(Looper.getMainLooper())
    private val overlays = videos.map { video ->
        val row = LinearLayout(video.context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16, 2, 16, 2)
            setBackgroundColor(0xBD101820.toInt())
            visibility = View.GONE
        }
        val bar = ProgressBar(video.context, null, android.R.attr.progressBarStyleHorizontal)
        val label = TextView(video.context).apply { textSize = 16f; setTextColor(-1) }
        row.addView(bar, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(label)
        (video.parent as FrameLayout).addView(row, FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
        Triple(row,bar,label)
    }
    private var start = 0
    private var target: Int? = null
    private var lastSeek = -1
    private var seekTime = 0L
    private val hide = Runnable { overlays.forEach { it.first.visibility = View.GONE } }
    private val tick = object : Runnable {
        override fun run() {
            if (overlays.first().first.visibility == View.VISIBLE && target == null) {
                draw(videos.first().currentPosition)
                handler.postDelayed(this, 300)
            }
        }
    }
    private fun format(ms: Int) = String.format(Locale.ROOT, "%d:%02d", ms / 60000, ms / 1000 % 60)
    private fun draw(position: Int) {
        val duration = videos.first().duration
        if (duration <= 0) return
        overlays.forEach { (row,bar,label) ->
            row.visibility = View.VISIBLE
            bar.max = duration; bar.progress = position
            label.text = "  ${format(position)} / ${format(duration)}"
        }
    }
    fun reveal() {
        draw(videos.first().currentPosition)
        handler.removeCallbacks(hide); handler.postDelayed(hide, 3000)
        handler.removeCallbacks(tick); handler.postDelayed(tick, 300)
    }
    fun drag(delta: Float, width: Int) {
        val video = videos.first()
        if (video.duration <= 0) return
        if (target == null) start = video.currentPosition
        target = (start + delta / width.coerceAtLeast(1) * video.duration).toInt().coerceIn(0,video.duration)
        handler.removeCallbacks(hide)
        draw(target!!)
    }
    fun release(): Boolean {
        val position = target ?: return false
        target = null
        seek(position)
        return true
    }
    fun step(direction: Int) {
        if (videos.first().duration <= 0) return
        val base = if (android.os.SystemClock.uptimeMillis() - seekTime < 700 && lastSeek >= 0) lastSeek else videos.first().currentPosition
        seek(base + direction * 10000)
    }
    private fun seek(position: Int) {
        val duration = videos.first().duration
        if (duration <= 0) return
        lastSeek = position.coerceIn(0, duration)
        seekTime = android.os.SystemClock.uptimeMillis()
        videos.forEach { it.seekTo(lastSeek) }
        reveal()
        draw(lastSeek)
    }
    fun clear() { target = null; lastSeek = -1; handler.removeCallbacksAndMessages(null); hide.run() }
}
