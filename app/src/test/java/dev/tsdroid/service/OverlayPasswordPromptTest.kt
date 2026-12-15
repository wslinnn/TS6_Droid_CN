package dev.tsdroid.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which password refusals open the floating window's inline field: only the
 * ones the window itself asked for, while its channel list is on screen.
 */
class OverlayPasswordPromptTest {

    @Test
    fun `a refusal of the move the window asked for is its own`() {
        assertTrue(passwordPromptIsOwn(pendingChannelId = 7L, refusedChannelId = 7L, windowShown = true, channelsShown = true))
    }

    @Test
    fun `a refusal of another channel is not answered`() {
        assertFalse(passwordPromptIsOwn(pendingChannelId = 7L, refusedChannelId = 8L, windowShown = true, channelsShown = true))
    }

    @Test
    fun `a refusal nobody here asked for is not answered`() {
        // The main screen's move, or the service's way back into a protected channel
        assertFalse(passwordPromptIsOwn(pendingChannelId = null, refusedChannelId = 7L, windowShown = true, channelsShown = true))
    }

    @Test
    fun `a hidden window does not take a prompt along`() {
        // It would sit in the window until it next shows, and take the focus then
        assertFalse(passwordPromptIsOwn(pendingChannelId = 7L, refusedChannelId = 7L, windowShown = false, channelsShown = false))
        assertFalse(passwordPromptIsOwn(pendingChannelId = 7L, refusedChannelId = 7L, windowShown = false, channelsShown = true))
    }

    @Test
    fun `another list on screen means the prompt has nothing to attach to`() {
        // The member list, the chat, or the bubble in place of the panel
        assertFalse(passwordPromptIsOwn(pendingChannelId = 7L, refusedChannelId = 7L, windowShown = true, channelsShown = false))
    }
}
