package org.tgbackup.desktop.server

import org.tgbackup.app.tg.AuthUi
import kotlin.test.Test
import kotlin.test.assertEquals

class AccountStateRefreshTest {
    @Test
    fun refreshStepReplacesLabel() {
        val dto = accountState("a", AuthUi.Closed, null, "סוגר")
        assertEquals("🔄 מתרענן — סוגר", dto.auth.label)
        assertEquals("Closed", dto.auth.type)
    }

    @Test
    fun noStepKeepsLabel() {
        assertEquals("נסגר", accountState("a", AuthUi.Closed, null).auth.label)
    }

    @Test
    fun refreshingFlagFollowsStep() {
        val with = accountState("a", AuthUi.Ready("x"), null, "סוגר")
        assertEquals(true, with.refreshing)
        assertEquals("🔄 מתרענן — סוגר", with.auth.label)
        assertEquals("Ready", with.auth.type)
        assertEquals(false, accountState("a", AuthUi.Ready("x"), null).refreshing)
    }
}
