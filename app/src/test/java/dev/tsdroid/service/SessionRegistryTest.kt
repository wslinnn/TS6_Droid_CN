package dev.tsdroid.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class SessionRegistryTest {

    private class Refused : Exception("refused")

    /** Notes its own name whenever the connection is new. */
    private class Part(private val name: String, private val calls: MutableList<String>) : SessionComponent {
        override fun onSessionReady() {
            calls.add(name)
        }
    }

    @Test
    fun `every component is told, in the order it was registered`() {
        val calls = ArrayList<String>()
        val registry = SessionRegistry()
        registry.register(Part("mute", calls))
        registry.register(Part("whisper", calls))

        registry.replay()
        registry.replay()

        assertEquals(listOf("mute", "whisper", "mute", "whisper"), calls)
    }

    @Test
    fun `registering the same component twice does not tell it twice`() {
        val calls = ArrayList<String>()
        val registry = SessionRegistry()
        val part = Part("mute", calls)
        registry.register(part)
        registry.register(part)

        registry.replay()

        assertEquals(listOf("mute"), calls)
    }

    @Test
    fun `an unregistered component is not told anymore`() {
        val calls = ArrayList<String>()
        val registry = SessionRegistry()
        val mute = Part("mute", calls)
        val whisper = Part("whisper", calls)
        registry.register(mute)
        registry.register(whisper)

        registry.unregister(mute)
        registry.replay()

        assertEquals(listOf("whisper"), calls)
    }

    @Test
    fun `a failing component does not keep the others from being told`() {
        val calls = ArrayList<String>()
        val failures = ArrayList<SessionComponent>()
        val registry = SessionRegistry { component, error -> calls.add("failed: ${(error as Refused).message}"); failures.add(component) }
        val broken = SessionComponent { throw Refused() }
        registry.register(Part("mute", calls))
        registry.register(broken)
        registry.register(Part("whisper", calls))

        registry.replay()
        registry.replay()

        assertEquals(
            listOf("mute", "failed: refused", "whisper", "mute", "failed: refused", "whisper"),
            calls,
        )
        assertEquals(2, failures.size)
        assertSame(broken, failures[0])
    }

    @Test
    fun `a component that joins during a replay waits for the next one`() {
        val calls = ArrayList<String>()
        val registry = SessionRegistry()
        val late = Part("late", calls)
        registry.register(SessionComponent {
            calls.add("first")
            registry.register(late)
        })

        registry.replay()

        assertEquals(listOf("first"), calls)
    }

    @Test
    fun `replaying an empty registry is fine`() {
        SessionRegistry().replay()
    }
}
