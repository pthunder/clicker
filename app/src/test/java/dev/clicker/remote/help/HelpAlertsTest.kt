package dev.clicker.remote.help

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HelpAlertsTest {
    @Test fun urgentRequestsAreMarkedWithABang() {
        assertTrue(HelpAlerts.isUrgent("!Air machine"))
        assertTrue(HelpAlerts.isUrgent("  ! Air machine"))
        assertFalse(HelpAlerts.isUrgent("Water please"))
        assertEquals("Air machine", HelpAlerts.label(" ! Air machine"))
        assertEquals("Water please", HelpAlerts.label("Water please"))
    }

    private fun alert(request: String, stage: HelpAlerts.Stage) = HelpAlerts.Alert(request, stage)

    @Test fun aNewRequestKeepsOthersThatAreStillOpen() {
        val air = alert("!Air machine", HelpAlerts.Stage.WAITING)
        val failed = alert("Coffee please", HelpAlerts.Stage.FAILED)
        val seen = alert("Food", HelpAlerts.Stage.SEEN)
        val water = alert("Water please", HelpAlerts.Stage.SENDING)
        assertEquals(listOf(water, air, failed), HelpAlerts.afterAdding(listOf(air, failed, seen), water))
    }

    @Test fun repeatingARequestReplacesItsOlderCopy() {
        val first = alert("Water please", HelpAlerts.Stage.WAITING)
        val again = alert("Water please", HelpAlerts.Stage.SENDING)
        assertEquals(listOf(again), HelpAlerts.afterAdding(listOf(first), again))
    }

    @Test fun messagesNameTheRemote() {
        assertEquals("Water please (from the Den remote)", HelpAlerts.messageText("Water please", "Den"))
        assertEquals("Water please (from the Bedroom remote)", HelpAlerts.messageText("Water please", "Bedroom remote"))
        assertEquals("Water please", HelpAlerts.messageText("Water please", " "))
    }

    @Test fun retriesQuicklyThenSteadily() {
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 10_000L, 10_000L), (0..4).map(HelpAlerts::retryDelay))
    }
}
