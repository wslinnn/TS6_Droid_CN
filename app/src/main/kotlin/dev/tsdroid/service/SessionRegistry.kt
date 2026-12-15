package dev.tsdroid.service

/**
 * A part of the session that the server has to be told about again whenever
 * the connection is new.
 */
fun interface SessionComponent {
    /**
     * The connection is up and knows nothing about us — a fresh connect, a
     * reconnect of ours, a reconnect the native layer did on its own, a
     * restore. Bring the server up to date with the state this component
     * owns.
     */
    fun onSessionReady()
}

/**
 * The one place the session's state is replayed from.
 *
 * A new connection starts without anything the server was told during the
 * session: that we are muted, who we whisper to, later whether we are away.
 * Each of those registers here as a [SessionComponent], and the service
 * calls [replay] whenever the connection is new. Adding a piece of state is
 * a registration; the service itself does not change.
 *
 * Not thread-safe by design: every method is called from the main thread.
 */
class SessionRegistry(
    private val onFailure: (component: SessionComponent, error: Throwable) -> Unit = { _, _ -> },
) {
    // Registration order is replay order: a later part may build on an
    // earlier one
    private val components = LinkedHashSet<SessionComponent>()

    fun register(component: SessionComponent) {
        components.add(component)
    }

    fun unregister(component: SessionComponent) {
        components.remove(component)
    }

    /** Tells every component, in registration order, that the connection is new. */
    fun replay() {
        // A snapshot: a component may register or unregister while it runs
        for (component in components.toList()) {
            try {
                component.onSessionReady()
            } catch (e: Exception) {
                // One part's failure must not keep the others from being told
                onFailure(component, e)
            }
        }
    }
}
