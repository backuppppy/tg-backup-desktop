package org.tgbackup.app.tg

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.tgbackup.app.engine.LogBus
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class AccountManagerRefreshTest {
    private fun manager(): AccountManager {
        val dir: File = Files.createTempDirectory("refresh").toFile()
        return AccountManager(dir, LogBus(dir))
    }

    @Test
    fun runRefreshOfUnknownAccountFinishesSkipped() = runBlocking {
        val m = manager()
        assertEquals(listOf("zz"), m.beginRefresh(listOf("zz")))
        withTimeout(5_000) { m.runRefresh(listOf("zz"), "בדיקה") }
        assertFalse(m.gate.inProgress("zz"))
        assertFalse(m.gate.isStuck("zz"))
    }

    @Test
    fun awaitIdleWithoutRefreshReturnsAtOnce() = runBlocking {
        val m = manager()
        withTimeout(200) { m.awaitIdle(listOf("a")) }
    }

    @Test
    fun secondBeginWhileOpenIsRefused() {
        val m = manager()
        assertEquals(listOf("a"), m.beginRefresh(listOf("a")))
        assertEquals(listOf("b"), m.beginRefresh(listOf("a", "b")))
    }
}
