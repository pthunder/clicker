package dev.clicker.remote

import dev.clicker.remote.lgtv.WebOsClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomsTest {
    private val defaults = Activity::defaultInput

    @Test fun activityFollowsTheReceiversInput() {
        assertEquals(Activity.APPLE_TV, Activity.forInput("hdmi3", Activity.XBOX, defaults))
        assertEquals(Activity.XBOX, Activity.forInput("hdmi1", Activity.XBOX, defaults))
    }

    @Test fun inputsNoActivityUsesAreIgnored() {
        assertNull(Activity.forInput("airplay", Activity.XBOX, defaults))
    }

    @Test fun currentActivityWinsASharedInput() {
        assertEquals(Activity.SWITCH, Activity.forInput("hdmi1", Activity.SWITCH) { "hdmi1" })
    }

    @Test fun standbyCountsAsOff() {
        for (s in listOf("Active Standby", "Suspend", "Power Off")) assertFalse(s, WebOsClient.isOnState(s))
        for (s in listOf("Active", "Screen Saver", "Screen Off", "")) assertTrue(s, WebOsClient.isOnState(s))
    }
}
