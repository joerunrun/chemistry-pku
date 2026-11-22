package com.example.zrgfirstapp

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.util.UUID

internal data class TimerRequest(val seconds: Long, val durationText: String, val task: String) {
    val message get() = if (task.isBlank()) "时间到了" else "时间到了，该${task}了"

    companion object {
        private val command = Regex("""^(?:小北助手|小北小北|小北)[，,。\s]*(?:请|帮我|给我|麻烦你|设置|设|记|一个|个|定时器|定时|计时器|倒计时|提醒|[，,。\s])*([0-9一二两三四五六七八九十百零〇]+)\s*(分钟|小时|秒钟|秒)\s*(?:以后|之后|后)?[，,。\s]*(?:请)?(?:提醒我|提醒|叫我|通知我)?(.*?)\s*[。！!，,]?$""")

        fun parse(text: String): TimerRequest? {
            if (!listOf("提醒","定时","计时","叫我","通知我").any(text::contains)) return null
            val match = command.matchEntire(text.trim()) ?: return null
            val (value, unit, task) = match.destructured
            val number = value.toLongOrNull() ?: chineseNumber(value) ?: return null
            if (number !in 1..86_400L) return null
            val seconds = number * when (unit) { "小时" -> 3600; "分钟" -> 60; else -> 1 }
            if (seconds > 86_400) return null
            return TimerRequest(seconds, "${number}$unit", task.trim().take(100))
        }

        private fun chineseNumber(text: String): Long? {
            var sum = 0L
            var digit = 0
            for (c in text.replace('两','二').replace('〇','零')) {
                when (c) {
                    '十','百' -> { sum += maxOf(1,digit) * (if (c == '十') 10 else 100); digit = 0 }
                    else -> { digit = "零一二三四五六七八九".indexOf(c); if (digit < 0) return null }
                }
            }
            return sum + digit
        }
    }
}

class StudentTimer : BroadcastReceiver() {
    companion object {
        var onDue: ((String) -> Unit)? = null
        private fun prefs(context: Context) = context.getSharedPreferences("student_timer", 0)
        fun isSet(context: Context) = prefs(context).contains("id")
        fun voiceFile(context: Context, id: String) = File(context.filesDir, "timer-$id.wav")
        fun current(context: Context, id: String) = prefs(context).getString("id", null) == id

        internal fun schedule(context: Context, timer: TimerRequest): String {
            val alarms = context.getSystemService(AlarmManager::class.java)
            val id = UUID.randomUUID().toString()
            val intent = Intent(context, StudentTimer::class.java).putExtra("id", id).putExtra("text", timer.message)
            val pending = PendingIntent.getBroadcast(context, 1, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val deadline = SystemClock.elapsedRealtime() + timer.seconds * 1000
            alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, deadline, pending)
            val store = prefs(context)
            store.getString("id", null)?.let { voiceFile(context,it).delete() }
            store.edit().putString("id",id).apply()
            return id
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra("id") ?: return
        if (!current(context,id)) return
        prefs(context).edit().remove("id").apply()
        val message = intent.getStringExtra("text") ?: "时间到了"
        val visible = onDue
        if (visible != null) visible(message) else {
            val manager = context.getSystemService(NotificationManager::class.java)
            val builder = if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(NotificationChannel("timer", "实验提醒", NotificationManager.IMPORTANCE_DEFAULT))
                Notification.Builder(context, "timer")
            } else Notification.Builder(context)
            manager.notify(1, builder.setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("小北助手").setContentText(message).setAutoCancel(true).build())
        }
        val voice = voiceFile(context,id)
        val player = if (voice.isFile) runCatching {
            MediaPlayer().apply { setAudioAttributes(AssistantAudio.speechAttributes); setDataSource(voice.absolutePath); prepare() }
        }.getOrNull() else null
        val sound = player ?: AssistantAudio.createPrompt(context,R.raw.student_timer_done) ?: return
        val pending = goAsync()
        val handler = Handler(Looper.getMainLooper())
        val finish = Runnable { sound.release(); voice.delete(); pending.finish() }
        sound.setOnCompletionListener { handler.removeCallbacks(finish); finish.run() }
        sound.setOnErrorListener { _,_,_ -> handler.removeCallbacks(finish); finish.run(); true }
        handler.postDelayed(finish, 8500)
        sound.start()
    }
}
