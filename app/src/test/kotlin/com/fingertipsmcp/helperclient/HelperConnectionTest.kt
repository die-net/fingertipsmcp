package com.fingertipsmcp.helperclient

import android.os.IBinder
import com.fingertipsmcp.core.EventBus
import com.fingertipsmcp.helper.IHelper
import com.fingertipsmcp.helper.Registration
import com.fingertipsmcp.model.HelperStatus
import java.lang.reflect.Proxy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HelperConnectionTest {
    private val connection = HelperConnection(EventBus(), HelperStatus.NEEDS_PAIRING)

    @Test
    fun `late old death keeps new`() {
        // The old helper dies as a new one registers: unlinking finds it dead, and its death
        // notice arrives after the new binder is in place.
        val old = FakeHelper(alive = false)
        val new = FakeHelper(alive = true)
        assertTrue(connection.register(old.binder))
        assertTrue(connection.register(new.binder))
        old.die()
        assertTrue(connection.isRunning)
        assertSame(new.proxy, connection.getOrNull())
        assertEquals(HelperStatus.RUNNING, connection.status.value)
    }

    @Test
    fun `current helper death is seen`() {
        val helper = FakeHelper(alive = true)
        assertTrue(connection.register(helper.binder))
        helper.die()
        assertFalse(connection.isRunning)
        assertEquals(HelperStatus.NEEDS_PAIRING, connection.status.value)
    }

    /**
     * A helper's binder, as Binder treats death links: one that has died answers an unlink with
     * false and still sends its death notice.
     */
    private class FakeHelper(private val alive: Boolean) {
        private val links = mutableListOf<IBinder.DeathRecipient>()

        val proxy: IHelper =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(IHelper::class.java)) {
                _,
                method,
                _ ->
                when (method.name) {
                    "protocolVersion" -> Registration.PROTOCOL_VERSION
                    "pid" -> 1
                    "shutdown" -> null
                    else -> error("Registration does not call ${method.name}")
                }
            } as IHelper

        val binder: IBinder =
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(IBinder::class.java)) {
                self,
                method,
                args ->
                when (method.name) {
                    "queryLocalInterface" -> proxy
                    "linkToDeath" -> {
                        links += args[0] as IBinder.DeathRecipient
                        null
                    }
                    "unlinkToDeath" -> {
                        if (alive) links.remove(args[0])
                        alive
                    }
                    "hashCode" -> System.identityHashCode(self)
                    "equals" -> self === args[0]
                    else -> error("Registration does not call ${method.name}")
                }
            } as IBinder

        fun die() {
            links.toList().forEach { it.binderDied() }
        }
    }
}
