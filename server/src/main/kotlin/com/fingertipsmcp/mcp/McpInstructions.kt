package com.fingertipsmcp.mcp

import com.fingertipsmcp.model.Scope
import com.fingertipsmcp.server.Product

/**
 * The overview a client gets at `initialize`: that the device is shared, how the screen is taken in
 * turns, that parallel tasks get their own session, and how to work in few calls. Some clients, and
 * some clients' subagents, never see it, so the tool descriptions carry what a call needs. Lines
 * about tools [scopes] leave out are left out.
 */
internal fun mcpInstructions(scopes: Set<Scope>, product: Product): String =
    listOf(
            "FingertipsMCP drives ${product.drives} that other agents, scripts, and people use " +
                "at the same time. " +
                // Without the browser scope there is no background work to tell apart from the
                // screen.
                (if (Scope.BROWSER in scopes) product.backgroundWork
                else "The screen is taken in turns") +
                ": tools that use it wait up to 60 s, then fail with screen_busy, so call " +
                "screen_release when you are done.",
            "Give each subagent or parallel task its own session with session_start.",
            "Each call re-reads your whole context, so the number of calls costs more than the size " +
                "of each result. Act by selector" +
                // wait_for needs observe or browser, as in the catalog.
                if (Scope.OBSERVE in scopes || Scope.BROWSER in scopes) {
                    ", then make one wait_for call to see the result."
                } else {
                    "."
                },
        )
        .joinToString("\n")
