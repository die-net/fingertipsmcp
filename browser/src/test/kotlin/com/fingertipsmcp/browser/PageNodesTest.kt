package com.fingertipsmcp.browser

import com.fingertipsmcp.model.ApiException
import com.fingertipsmcp.model.PAGE_NODES_OFF
import com.fingertipsmcp.model.Rect
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Chrome 133 to 157 turn a page's nodes off and bring them back when started. Chrome 158 builds
 * none while UiAutomation is the only accessibility client, and a start changes nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class) // Times are read from the virtual clock.
class PageNodesTest {
    private val starts = ArrayList<String>()
    private var nodesOn = false
    private var nodesReturn = true
    private var windowUp = true
    private var version: String? = "133.0.6943.137"

    private fun off() = ApiException(409, PAGE_NODES_OFF, "off")

    /** Like the helper: the window has a page without nodes, which the bounds still find. */
    private val nodes =
        PageNodes(
            start = { pkg ->
                starts += pkg
                nodesOn = nodesReturn
            },
            bounds = {
                if (!windowUp) throw ApiException(409, "content_unavailable", "not up")
                Rect(0, 231, 1080, 2028)
            },
            nodesOff = { pkg -> pkg == CHROME && !nodesOn },
            version = { version },
        )

    private fun find(): String = if (nodesOn) "field" else throw off()

    @Test
    fun `a start brings them back`() = runTest {
        assertEquals("field", nodes.restoring(CHROME) { find() })
        assertEquals(listOf(CHROME), starts)
    }

    @Test
    fun `the window comes up first`() = runTest {
        // A start takes a moment to bring Chrome's window back, and the call waits for it.
        windowUp = false
        backgroundScope.launch {
            delay(UP_AT_MS)
            windowUp = true
        }
        val ran = ArrayList<Long>()
        val result =
            nodes.restoring(CHROME) {
                ran += currentTime
                find()
            }
        assertEquals("field", result)
        assertEquals(2, ran.size)
        assertTrue(ran[1] >= UP_AT_MS)
    }

    @Test
    fun `nodes on starts nothing`() = runTest {
        nodesOn = true
        assertEquals("field", nodes.restoring(CHROME) { find() })
        assertEquals(emptyList<String>(), starts)
    }

    @Test
    fun `nodes that stay off fail once`() = runTest {
        nodesReturn = false
        val failed = failure { nodes.restoring(CHROME) { find() } }
        assertEquals(PAGE_NODES_OFF, failed.error)
        assertEquals(409, failed.status)
        assertEquals(PageNodes.STAYED_OFF_MESSAGE, failed.message)
        assertEquals(listOf(CHROME), starts)
    }

    @Test
    fun `chrome 158 is not started`() = runTest {
        // On the Android 12 test phone every touch tap started Chrome for 5 s and still failed.
        nodesReturn = false
        for (never in listOf("158.0.8127.107", "159.0.8154.112")) {
            version = never
            val failed = failure { nodes.restoring(CHROME) { find() } }
            assertEquals(PAGE_NODES_OFF, failed.error)
            assertEquals("off", failed.message)
        }
        assertEquals(emptyList<String>(), starts)
        assertEquals(0, currentTime)
    }

    @Test
    fun `older or unknown is started`() = runTest {
        for (older in listOf("157.0.8103.81", "133.0.6943.137", "beta", null)) {
            version = older
            nodesOn = false
            assertEquals("field", nodes.restoring(CHROME) { find() })
        }
        assertEquals(List(4) { CHROME }, starts)
    }

    @Test
    fun `a failed start is tried again`() = runTest {
        // Typing can turn the nodes off again before the second run ends, so one call that fails
        // says nothing about the next.
        val _ = failure {
            nodes.restoring(CHROME) {
                nodesOn = false
                find()
            }
        }
        assertEquals("field", nodes.restoring(CHROME) { find() })
        assertEquals(listOf(CHROME, CHROME), starts)
    }

    @Test
    fun `no package keeps its message`() = runTest {
        val failed = failure { nodes.restoring(null) { find() } }
        assertEquals("off", failed.message)
        assertEquals(emptyList<String>(), starts)
    }

    @Test
    fun `other failures are final`() = runTest {
        var runs = 0
        val failed = failure {
            nodes.restoring<Unit>(CHROME) {
                runs++
                throw ApiException.notFound("No node matches the selector")
            }
        }
        assertEquals("not_found", failed.error)
        assertEquals(1, runs)
        assertEquals(emptyList<String>(), starts)
    }

    private suspend fun failure(block: suspend () -> Unit): ApiException {
        try {
            block()
        } catch (e: ApiException) {
            return e
        }
        error("The call did not fail")
    }

    private companion object {
        const val CHROME = "com.android.chrome"
        const val UP_AT_MS = 600L
    }
}
