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
    private var ready = false
    private var activeSeek: Int? = null
    private var queuedSeek: Int? = null
    private val waitingEyes = mutableSetOf<Int>()
    private val hide = Runnable { overlays.forEach { it.first.visibility = View.GONE } }
    private val tick = object : Runnable {
        override fun run() {
            if (overlays.first().first.visibility == View.VISIBLE && target == null && activeSeek == null) {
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
    fun ready() { ready = true; reveal() }
    private fun reveal() {
        draw(videos.first().currentPosition)
        handler.removeCallbacks(hide); handler.postDelayed(hide, 3000)
        handler.removeCallbacks(tick); handler.postDelayed(tick, 300)
    }
    fun drag(delta: Float, width: Int) {
        val video = videos.first()
        if (!ready || video.duration <= 0) return
        if (target == null) start = queuedSeek ?: activeSeek ?: video.currentPosition
        target = (start + delta / width.coerceAtLeast(1) * video.duration).toInt().coerceIn(0,video.duration)
        handler.removeCallbacks(hide)
        draw(target!!)
    }
    fun cancelDrag() {
        if (target == null) return
        target = null
        val pending = queuedSeek ?: activeSeek
        if (pending != null) draw(pending) else reveal()
    }
    fun release(): Boolean {
        val position = target ?: return false
        target = null
        seek(position)
        return true
    }
    fun step(direction: Int) {
        if (!ready || videos.first().duration <= 0) return
        val base = queuedSeek ?: activeSeek ?: videos.first().currentPosition
        seek(base + direction * 10000)
    }
    private fun seek(position: Int) {
        val duration = videos.first().duration
        if (duration <= 0) return
        val next = position.coerceIn(0, duration)
        handler.removeCallbacks(hide)
        handler.removeCallbacks(tick)
        draw(next)
        if (activeSeek != null) { queuedSeek = next; return }
        activeSeek = next
        waitingEyes.addAll(videos.indices)
        videos.forEach { it.seekTo(next) }
    }
    fun onSeekComplete(eye: Int) {
        if (!waitingEyes.remove(eye) || waitingEyes.isNotEmpty()) return
        activeSeek = null
        val next = queuedSeek
        queuedSeek = null
        if (next != null) seek(next) else if (target == null) reveal()
    }
    fun clear() {
        ready = false; target = null; activeSeek = null; queuedSeek = null
        waitingEyes.clear(); handler.removeCallbacksAndMessages(null); hide.run()
    }
}
