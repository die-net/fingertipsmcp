package com.fingertipsmcp.mcp

import com.fingertipsmcp.model.Scope
import com.fingertipsmcp.server.Product
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class McpInstructionsTest {
    @Test
    fun `android text with every scope`() {
        assertEquals(
            "FingertipsMCP drives one Android phone that other agents, scripts, and people use " +
                "at the same time. Browser work runs in the background, side by side. Only the " +
                "screen is taken in turns: tools that use it wait up to 60 s, then fail with " +
                "screen_busy, so call screen_release when you are done.\n" +
                "Give each subagent or parallel task its own session with session_start.\n" +
                "Each call re-reads your whole context, so the number of calls costs more than " +
                "the size of each result. Act by selector, then make one wait_for call to see " +
                "the result.",
            mcpInstructions(Scope.entries.toSet(), Product.ANDROID),
        )
    }

    @Test
    fun `chrome names its screen`() {
        val text = mcpInstructions(Scope.entries.toSet(), Product.CHROME)
        assertTrue(text.startsWith("FingertipsMCP drives one Chrome browser that"), text)
        assertTrue(
            text.contains(
                "Reading and scripts run in the background, side by side. Clicks, scrolls, and " +
                    "typing use the screen, which here is the browser's one mouse and keyboard. " +
                    "It is taken in turns: tools that use it wait up to 60 s, then fail with " +
                    "screen_busy, so call screen_release when you are done."
            ),
            text,
        )
        assertFalse(text.contains("phone"), text)
    }

    @Test
    fun `no browser lines without scope`() {
        val text = phone(setOf(Scope.OBSERVE, Scope.CONTROL))
        assertFalse(text.contains("browser_"), text)
        assertFalse(text.contains("Browser work"), text)
        assertTrue(text.contains("The screen is taken in turns: tools that use it wait"), text)
        assertTrue(text.contains("screen_release"), text)
        assertTrue(text.contains("session_start"), text)
    }

    @Test
    fun `wait_for needs a scope`() {
        assertTrue(phone(setOf(Scope.OBSERVE)).contains("one wait_for call"))
        assertTrue(phone(setOf(Scope.BROWSER)).contains("one wait_for call"))
        val control = phone(setOf(Scope.CONTROL))
        assertFalse(control.contains("wait_for"), control)
        assertTrue(control.endsWith("Act by selector."), control)
    }

    private fun phone(scopes: Set<Scope>) = mcpInstructions(scopes, Product.ANDROID)
}
