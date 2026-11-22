package com.example.zrgfirstapp

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class StudentTimerTest {
    @Test fun spokenTimerAndReplacementAlarm() {
        val task = requireNotNull(TimerRequest.parse("小北助手，五十分钟后提醒我做蒸馏。"))
        assertEquals(3000L, task.seconds)
        assertEquals("做蒸馏", task.task)
        val plain = requireNotNull(TimerRequest.parse("小北助手记一个定时器，50分钟提醒"))
        assertEquals("", plain.task)
        assertNull(TimerRequest.parse("老师说五十分钟后提醒我"))
        val inst = InstrumentationRegistry.getInstrumentation()
        val received = LinkedBlockingQueue<String>()
        try {
            inst.runOnMainSync {
                StudentTimer.onDue = { received.offer(it) }
                StudentTimer.schedule(inst.targetContext, task)
                StudentTimer.schedule(inst.targetContext, plain.copy(seconds = 2))
            }
            assertEquals("时间到了", received.poll(12, TimeUnit.SECONDS))
        } finally { inst.runOnMainSync { StudentTimer.onDue = null } }
    }
}
