package com.appguard.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellParsersTest {

    @Test
    fun parseForeground_prefersTopResumedActivity() {
        val dump = """
            mResumedActivity: ActivityRecord{aaa u0 com.old.app/.MainActivity t1}
            topResumedActivity=ActivityRecord{bbb u0 com.example.target/.HomeActivity t2}
        """.trimIndent()
        assertEquals("com.example.target", ShellParsers.parseForeground(dump))
    }

    @Test
    fun parseForeground_fallsBackToResumedActivity() {
        val dump = """
            ResumedActivity: ActivityRecord{123 u0 com.fallback.app/.EntryActivity t9}
        """.trimIndent()
        assertEquals("com.fallback.app", ShellParsers.parseForeground(dump))
    }

    @Test
    fun parseFocusedWindow_matchesCurrentFocus() {
        val dump = """
            mCurrentFocus=Window{987 u0 com.win.app/com.win.app.MainActivity}
        """.trimIndent()
        assertEquals("com.win.app", ShellParsers.parseFocusedWindow(dump))
    }

    @Test
    fun parseRecents_supportsAndroid14AndLegacyFormats() {
        val dump = """
            * Recent #0: Task{e45594d #33990 type=standard A=10552:com.appguard.app}
            * Recent #1: Task{1234567 #33991 type=standard A=com.wechat.chat U=0 visible=false}
            Recent #2: Task{890abcd #33992 type=home I=ginlemon.flowerfree/ginlemon.flower.HomeScreen}
            not a recent line A=99999:com.should.ignore
        """.trimIndent()
        val parsed = ShellParsers.parseRecents(dump)
        assertEquals(
            setOf("com.appguard.app", "com.wechat.chat", "ginlemon.flowerfree"),
            parsed
        )
    }

    @Test
    fun parseProcessStates_skipsRecordsWithoutProcState() {
        val dump = """
            ProcessRecord{4a2b1c 1234:com.foo.bar/u0a123}
              curAdj=200
              curProcState=19 CACHED_EMPTY
            ProcessRecord{5b3c2d 2345:com.no.state/u0a124}
              curAdj=900
            ProcessRecord{6c4d3e 3456:com.bg.app:push/u0a125}
              curAdj=500
              curProcState=5 FOREGROUND_SERVICE
        """.trimIndent()
        val list = ShellParsers.parseProcessStates(dump)
        assertEquals(2, list.size)
        assertEquals("com.foo.bar", list[0].packageName)
        assertEquals(19, list[0].procState)
        assertEquals("CACHED_EMPTY", list[0].procStateLabel)
        assertEquals(200, list[0].adj)
        assertEquals("com.bg.app", list[1].packageName)
        assertEquals("com.bg.app:push", list[1].processName)
        assertEquals(5, list[1].procState)
    }

    @Test
    fun parsePsElapsed_handlesMmSsHhMmSsAndDays() {
        val out = """
              PID ELAPSED NAME
             1001   12:34 com.short.app
             1002 03:02:01 com.hour.app
             1003 1-02:03:04 com.day.app:service
             badline
        """.trimIndent()
        val list = ShellParsers.parsePsElapsed(out)
        assertEquals(3, list.size)
        assertEquals((12L * 60 + 34) * 1000, list[0].elapsedMs)
        assertEquals((3L * 3600 + 2 * 60 + 1) * 1000, list[1].elapsedMs)
        assertEquals((86_400L + 2 * 3600 + 3 * 60 + 4) * 1000, list[2].elapsedMs)
    }

    @Test
    fun classifyProcState_mapsExpectedBuckets() {
        assertEquals(RunState.UNKNOWN, ShellParsers.classifyProcState(-1))
        assertEquals(RunState.FOREGROUND, ShellParsers.classifyProcState(0))
        assertEquals(RunState.FOREGROUND, ShellParsers.classifyProcState(3))
        assertEquals(RunState.BACKGROUND, ShellParsers.classifyProcState(4))
        assertEquals(RunState.BACKGROUND, ShellParsers.classifyProcState(15))
        assertEquals(RunState.CACHED, ShellParsers.classifyProcState(16))
        assertEquals(RunState.CACHED, ShellParsers.classifyProcState(19))
        assertTrue(ShellParsers.classifyProcState(20) == RunState.UNKNOWN)
    }
}
