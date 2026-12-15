package dev.tsdroid.viewmodel

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.tsdroid.bridge.MAX_NICKNAME_COLLISION_ATTEMPTS
import dev.tsdroid.bridge.hasNicknameCollision
import dev.tsdroid.bridge.nicknameWithCollisionSuffix
import dev.tsdroid.han.R
import dev.tsdroid.data.BookmarkStore
import dev.tsdroid.data.ServerBookmark
import dev.tsdroid.data.ServerErrorText
import dev.tsdroid.data.SessionSnapshotStore
import dev.tsdroid.data.SettingsStore
import dev.tsdroid.service.TsConnectionService
import dev.tslib.Channel
import dev.tslib.ChannelTree
import dev.tslib.Client
import dev.tslib.ConnectionState
import dev.tslib.Identity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

class ConnectionViewModel(application: Application) : AndroidViewModel(application) {
    companion object {
        private const val TAG = "ConnectionViewModel"
        private const val MIN_NICKNAME_LENGTH = 3
        /** Survit aux recréations du ViewModel dans le même processus. */
        private var autoReconnectAttempted = false

        /** How long the home screen follows a session being rebuilt before it leaves the user to their own devices. */
        private const val RESTORE_FOLLOW_TIMEOUT_MS = 30_000L
        private const val RESTORE_POLL_MS = 250L
    }

    private val bookmarkStore = BookmarkStore(application)
    private val settingsStore = SettingsStore(application)

    val bookmarks: StateFlow<List<ServerBookmark>> = bookmarkStore.bookmarks
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val autoReconnect: StateFlow<Boolean> = bookmarkStore.autoReconnect
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Read by MainActivity.onStop without blocking the main thread. */
    val enableFloatingWindow: StateFlow<Boolean> = settingsStore.enableFloatingWindow
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val address = MutableStateFlow("")
    val nickname = MutableStateFlow("")
    val password = MutableStateFlow("")
    val channel = MutableStateFlow("")

    /** Global nickname default — seeded from settings (imported identity). */
    val defaultNickname: StateFlow<String> = settingsStore.defaultNickname
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /** Index du favori en cours d'édition, ou -1 si ajout. */
    private val _editingIndex = MutableStateFlow(-1)
    val editingIndex: StateFlow<Int> = _editingIndex.asStateFlow()

    val browsedChannels = MutableStateFlow<List<Channel>>(emptyList())
    val isBrowsing = MutableStateFlow(false)
    val showChannelPicker = MutableStateFlow(false)

    private val _bookmarkIcons = MutableStateFlow<Map<Long, ImageBitmap>>(emptyMap())
    val bookmarkIcons: StateFlow<Map<Long, ImageBitmap>> = _bookmarkIcons.asStateFlow()

    init {
        // Load bookmark icons from disk cache
        viewModelScope.launch {
            bookmarkStore.bookmarks.collect { list ->
                loadBookmarkIcons(list)
            }
        }
    }

    private fun loadBookmarkIcons(bookmarks: List<ServerBookmark>) {
        val iconsDir = File(getApplication<Application>().cacheDir, "icons")
        if (!iconsDir.exists()) return
        val newIcons = mutableMapOf<Long, ImageBitmap>()
        for (b in bookmarks) {
            if (b.iconId == 0L) continue
            if (_bookmarkIcons.value.containsKey(b.iconId)) continue
            val file = File(iconsDir, b.iconId.toString())
            if (file.exists() && file.length() > 0) {
                val bitmap = BitmapFactory.decodeFile(file.absolutePath)
                if (bitmap != null) {
                    newIcons[b.iconId] = bitmap.asImageBitmap()
                }
            }
        }
        if (newIcons.isNotEmpty()) {
            _bookmarkIcons.value = _bookmarkIcons.value + newIcons
        }
    }

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<Int> = _connectionState.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** Dialogue « Se connecter directement / Accorder l'autorisation » (décision ⑨). */
    private val _overlayDialogVisible = MutableStateFlow(false)
    val overlayDialogVisible: StateFlow<Boolean> = _overlayDialogVisible.asStateFlow()

    /** Favori en attente de l'autorisation de superposition avant connexion. */
    private var pendingBookmark: ServerBookmark? = null

    /** Réglages système ouverts ; seule la reprise qui suit déclenche la revérification. */
    private var awaitingOverlayGrant = false

    /** Décision ⑧ : Snackbar affiché une seule fois après l'ajout du tout premier favori. */
    private val _firstServerHint = MutableStateFlow<String?>(null)
    val firstServerHint: StateFlow<String?> = _firstServerHint.asStateFlow()

    private var serviceConnection: ServiceConnection? = null
    private var connectJob: kotlinx.coroutines.Job? = null

    private data class ConnectionInput(
        val address: String,
        val nickname: String
    )

    /**
     * Validates and normalizes the server address and nickname before connection.
     *
     * @return Validated connection input, or `null` if validation fails.
     */
    private fun getValidatedConnectionInput(): ConnectionInput? {
        val addr = address.value.trim()
        val nick = nickname.value.trim()

        val errorRes = when {
            addr.isEmpty() || nick.isEmpty() ->
                R.string.error_address_nickname_required

            nick.length < MIN_NICKNAME_LENGTH ->
                R.string.error_nickname_too_short

            else -> null
        }

        if (errorRes != null) {
            _error.value = getApplication<Application>().getString(errorRes)
            return null
        }

        return ConnectionInput(
            address = addr,
            nickname = nick
        )
    }

    private fun connect(onConnected: () -> Unit) {
        val input = getValidatedConnectionInput() ?: return
        val addr = input.address
        val nick = input.nickname

        val existingService = TsConnectionService.instance
        if (existingService?.hasActiveConnection(addr) == true) {
            _connectionState.value = ConnectionState.CONNECTED
            _error.value = null
            onConnected()
            return
        }

        _connectionState.value = ConnectionState.CONNECTING
        _error.value = null

        val context = getApplication<Application>()

        try {
            val intent = Intent(context, TsConnectionService::class.java)
            ContextCompat.startForegroundService(context, intent)
        } catch (e: Exception) {
            _connectionState.value = ConnectionState.DISCONNECTED
            _error.value = ServerErrorText.localized(getApplication(), e.message)
                .ifEmpty { getApplication<Application>().getString(R.string.connection_failed) }
            return
        }

        // Cancel any previous connection attempt to avoid stale collectors
        connectJob?.cancel()

        // Wait for the service instance to be available
        connectJob = viewModelScope.launch {
            var attempts = 0
            while (TsConnectionService.instance == null && attempts < 50) {
                kotlinx.coroutines.delay(100)
                attempts++
            }

            val service = TsConnectionService.instance
            if (service == null) {
                _connectionState.value = ConnectionState.DISCONNECTED
                _error.value = getApplication<Application>().getString(R.string.error_service_start_failed)
                return@launch
            }

            try {
                val identity = getOrCreateIdentity()
                try {
                    val pw = password.value.trim().takeIf { it.isNotEmpty() }
                    val channelPath = channel.value.trim().takeIf { it.isNotEmpty() }
                    var connectionFailure = service.connect(addr, identity, nick, pw, channelPath)
                    if (connectionFailure?.isTooManyClonesFailure() == true) {
                        Log.w(TAG, "Too many clones for saved identity; retrying with a temporary identity")
                        // retainIdentity: the service keeps this identity for
                        // reconnect(), which otherwise reloads the persisted
                        // one the server just rejected as a clone. Ownership
                        // is transferred, so it must not be closed here.
                        connectionFailure = service.connect(
                            addr, Identity(), nick, pw, channelPath, retainIdentity = true,
                        )
                    }

                    if (connectionFailure == null) {
                        _connectionState.value = ConnectionState.CONNECTED
                        onConnected()
                    } else {
                        _connectionState.value = ConnectionState.DISCONNECTED
                        _error.value = ServerErrorText.localized(getApplication(), connectionFailure.message)
                            .ifEmpty { getApplication<Application>().getString(R.string.connection_failed) }
                    }
                } finally {
                    // reconnect() reloads the identity from disk (or reuses the
                    // service-retained clone-bypass one), so this native
                    // instance isn't needed once the connect attempts are done
                    identity.close()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _connectionState.value = ConnectionState.DISCONNECTED
                _error.value = ServerErrorText.localized(getApplication(), e.message)
                    .ifEmpty { getApplication<Application>().getString(R.string.connection_failed) }
            }
        }
    }

    fun resumeExistingConnection(onConnected: () -> Unit): Boolean {
        val service = TsConnectionService.instance ?: return false
        if (!service.hasActiveConnection()) return false

        _connectionState.value = ConnectionState.CONNECTED
        _error.value = null
        onConnected()
        return true
    }

    /**
     * The home screen appears and the service holds no session: one may
     * still be on its way back — being rebuilt from the snapshot, or retrying
     * after a drop. If nothing is bringing it back yet and the keep-alive
     * left a snapshot, that is asked for now — the app being on screen is
     * the moment the platform puts the fewest limits on it — and the call
     * screen opens once the session is up.
     */
    fun resumeInterruptedSession(onConnected: () -> Unit) {
        viewModelScope.launch {
            val context = getApplication<Application>()
            if (!TsConnectionService.isRebuilding) {
                // One small file: is there a session to bring back at all
                val waiting = withContext(Dispatchers.IO) { SessionSnapshotStore(context).exists() }
                if (!waiting || !TsConnectionService.requestResume(context)) return@launch
            }
            val ended = withTimeoutOrNull(RESTORE_FOLLOW_TIMEOUT_MS) {
                while (TsConnectionService.isRebuilding) delay(RESTORE_POLL_MS)
            } != null
            // A connect of the user's own may have taken over while the
            // restore was under way; the screen is then that connect's to fill
            if (!ended || _connectionState.value != ConnectionState.DISCONNECTED) return@launch
            resumeExistingConnection(onConnected)
        }
    }

    fun connectBookmark(bookmark: ServerBookmark, onConnected: () -> Unit) {
        address.value = bookmark.address
        nickname.value = bookmark.nickname
        password.value = bookmark.password ?: ""
        channel.value = bookmark.channel ?: ""
        viewModelScope.launch {
            try {
                bookmarkStore.saveLastBookmarkAddress(bookmark.address)
            } catch (_: Exception) {
                // Ignore address save failure; connection may still proceed.
            }
        }
        connect(onConnected)
    }

    private fun hasOverlayPermission(): Boolean {
        return Settings.canDrawOverlays(getApplication())
    }

    /**
     * Point d'entrée unique du bouton « Connecter » de l'accueil : n'affiche le
     * dialogue d'explication que si la fenêtre flottante est activée et que
     * l'autorisation manque (décision ⑨) ; sinon connecte directement. Une
     * connexion déjà active sur la même adresse court-circuite le dialogue.
     */
    fun onHomeConnectClicked(bookmark: ServerBookmark, onConnected: () -> Unit) {
        val alreadyActive = TsConnectionService.instance?.hasActiveConnection(bookmark.address) == true
        if (alreadyActive || hasOverlayPermission() || !enableFloatingWindow.value) {
            connectBookmark(bookmark, onConnected)
            return
        }
        pendingBookmark = bookmark
        _overlayDialogVisible.value = true
    }

    /**
     * Choix « Se connecter directement » du dialogue : désactive la fenêtre
     * flottante (choix mémorisé, les connexions suivantes ne demandent plus) puis
     * connecte immédiatement.
     */
    fun onConnectWithoutOverlay(onConnected: () -> Unit) {
        viewModelScope.launch {
            try {
                settingsStore.setEnableFloatingWindow(false)
            } catch (_: Exception) {
            }
        }
        _overlayDialogVisible.value = false
        val bookmark = pendingBookmark
        pendingBookmark = null
        if (bookmark != null) connectBookmark(bookmark, onConnected) else connect(onConnected)
    }

    /**
     * Choix « Accorder l'autorisation » du dialogue : ouvre la page système de
     * l'autorisation de superposition ; la suite est gérée par
     * [recheckOverlayAndContinue] au retour.
     */
    fun onOverlayDialogNext() {
        val context = getApplication<Application>()
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            awaitingOverlayGrant = true
            context.startActivity(intent)
        } catch (e: Exception) {
            awaitingOverlayGrant = false
            dismissOverlayDialog()
            _error.value = getApplication<Application>().getString(R.string.error_overlay_permission_required)
            Log.w(TAG, "Unable to open the overlay permission settings", e)
        }
    }

    fun dismissOverlayDialog() {
        _overlayDialogVisible.value = false
        pendingBookmark = null
    }

    /**
     * Revérification au ON_RESUME après le passage dans les réglages : autorisé →
     * poursuit automatiquement la connexion (décision ②) ; toujours refusé →
     * ferme le dialogue et affiche le rappel (décision ③).
     */
    fun recheckOverlayAndContinue(onConnected: () -> Unit) {
        if (!awaitingOverlayGrant) return
        awaitingOverlayGrant = false
        val bookmark = pendingBookmark
        dismissOverlayDialog()
        if (hasOverlayPermission()) {
            bookmark?.let { connectBookmark(it, onConnected) } ?: connect(onConnected)
        } else {
            _error.value = getApplication<Application>().getString(R.string.error_overlay_permission_required)
        }
    }

    fun tryAutoReconnect(onConnected: () -> Unit) {
        if (autoReconnectAttempted) return
        if (resumeExistingConnection(onConnected)) return
        autoReconnectAttempted = true
        viewModelScope.launch {
            val lastAddr = bookmarkStore.lastBookmarkAddress.first()
            if (lastAddr.isEmpty()) return@launch
            val list = bookmarkStore.bookmarks.first()
            val bookmark = list.find { it.address == lastAddr } ?: return@launch
            connectBookmark(bookmark, onConnected)
        }
    }

    fun setAutoReconnect(enabled: Boolean) {
        viewModelScope.launch { bookmarkStore.setAutoReconnect(enabled) }
    }

    fun saveBookmark() {
        val addr = address.value.trim()
        val nick = nickname.value.trim()
        if (addr.isEmpty()) return
        val adding = _editingIndex.value < 0
        val bookmark = ServerBookmark(
            name = addr.substringBefore(":"),
            address = addr,
            nickname = nick,
            password = password.value.trim().takeIf { it.isNotEmpty() },
            channel = channel.value.trim().takeIf { it.isNotEmpty() },
        )
        viewModelScope.launch {
            val idx = _editingIndex.value
            if (idx >= 0) {
                bookmarkStore.replace(idx, bookmark)
            } else {
                bookmarkStore.add(bookmark)
                if (bookmarks.value.isEmpty()) {
                    _firstServerHint.value =
                        getApplication<Application>().getString(R.string.first_server_hint)
                }
            }
            clearFields()
        }
    }

    fun consumeFirstServerHint() {
        _firstServerHint.value = null
    }

    fun removeBookmark(index: Int) {
        viewModelScope.launch { bookmarkStore.remove(index) }
    }

    fun editBookmark(bookmark: ServerBookmark, index: Int) {
        address.value = bookmark.address
        nickname.value = bookmark.nickname
        password.value = bookmark.password ?: ""
        channel.value = bookmark.channel ?: ""
        _editingIndex.value = index
    }

    fun cancelEdit() {
        _editingIndex.value = -1
        clearFields()
    }

    private fun clearFields() {
        _editingIndex.value = -1
        address.value = ""
        nickname.value = ""
        password.value = ""
        channel.value = ""
    }

    fun browseChannels() {
        val input = getValidatedConnectionInput() ?: return
        val addr = input.address
        val nick = input.nickname

        isBrowsing.value = true
        _error.value = null

        viewModelScope.launch {
            try {
                val channels = withContext(Dispatchers.IO) {
                    // Probe with a throwaway identity: browsing must not sign
                    // in with the user's persistent identity — the server log
                    // records the quick joins, and an active session with the
                    // same identity risks a toomanyclones kick
                    val identity = Identity()
                    try {
                        val pw = password.value.trim().takeIf { it.isNotEmpty() }
                        var lastFailure: Throwable? = null

                        for (attempt in 0 until MAX_NICKNAME_COLLISION_ATTEMPTS) {
                            val candidateNick = nicknameWithCollisionSuffix(nick, attempt)
                            var client: Client? = null
                            try {
                                try {
                                    identity.setNickname(candidateNick)
                                } catch (e: Throwable) {
                                    if (e is CancellationException) throw e
                                    Log.w(TAG, "Failed to update identity nickname before browsing", e)
                                }
                                val c = Client(addr, identity, candidateNick, pw, null)
                                client = c
                                c.waitConnected()
                                // Pump events until channels are available (or timeout)
                                val deadline = System.currentTimeMillis() + 5000
                                while (System.currentTimeMillis() < deadline) {
                                    c.processEvents()
                                    val raw = c.channels
                                    if (raw != null && raw.isNotEmpty()) break
                                    Thread.sleep(20)
                                }

                                if (hasNicknameCollision(c.users, c.clientId, candidateNick)) {
                                    lastFailure = IllegalStateException("Nickname already in use: $candidateNick")
                                    disconnectAndClose(c)
                                    client = null
                                    continue
                                }

                                val ch = c.channels?.filterNotNull() ?: emptyList()
                                disconnectAndClose(c)
                                client = null
                                return@withContext ch
                            } catch (e: Throwable) {
                                if (e is CancellationException) throw e
                                lastFailure = e
                            } finally {
                                client?.let { closeQuietly(it) }
                            }
                        }

                        throw Exception(
                            "Browse failed after trying unique nicknames",
                            lastFailure,
                        )
                    } finally {
                        identity.close()
                    }
                }
                browsedChannels.value = channels
                showChannelPicker.value = true
            } catch (e: Exception) {
                _error.value = ServerErrorText.localized(getApplication(), e.message)
                    .ifEmpty { getApplication<Application>().getString(R.string.browse_failed) }
            } finally {
                isBrowsing.value = false
            }
        }
    }

    fun selectChannel(channelId: Long) {
        val channels = browsedChannels.value
        val tree = ChannelTree.fromChannels(channels.toTypedArray())
        val path = tree.pathTo(channelId)
        tree.close()
        channel.value = path.joinToString("/") { it.name }
        showChannelPicker.value = false
    }

    fun clearError() {
        _error.value = null
    }

    private fun disconnectAndClose(client: Client) {
        try {
            client.disconnect()
            val flushEnd = System.currentTimeMillis() + 500
            while (System.currentTimeMillis() < flushEnd) {
                client.processEvents()
                Thread.sleep(20)
            }
        } catch (_: Throwable) {
        } finally {
            closeQuietly(client)
        }
    }

    private fun closeQuietly(client: Client) {
        try {
            client.close()
        } catch (_: Throwable) {
        }
    }

    private fun getOrCreateIdentity(): Identity {
        val context = getApplication<Application>()
        val identityFile = File(context.filesDir, "identity.ini")
        return if (identityFile.exists()) {
            Identity.load(identityFile.absolutePath)
        } else {
            val identity = Identity()
            identity.save(identityFile.absolutePath)
            identity
        }
    }

    private fun Throwable.isTooManyClonesFailure(): Boolean {
        var current: Throwable? = this
        while (current != null) {
            val message = current.message?.lowercase().orEmpty()
            if ("toomanyclones" in message || "too many clones" in message) {
                return true
            }
            current = current.cause
        }
        return false
    }

    fun showFloatingWindow() {
        if (_connectionState.value != ConnectionState.CONNECTED) {
            Log.d(TAG, "showFloatingWindow skipped: not connected (state=${_connectionState.value})")
            return
        }
        Log.d(TAG, "showFloatingWindow: connected, invoking overlay")
        TsConnectionService.instance?.showFloatingWindow() ?: run {
            Log.d(TAG, "showFloatingWindow: no instance, cannot show overlay")
        }
    }

    fun hideFloatingWindow() {
        Log.d(TAG, "hideFloatingWindow")
        TsConnectionService.instance?.hideFloatingWindow() ?: run {
            Log.d(TAG, "hideFloatingWindow: no instance, cannot hide overlay")
        }
    }

    override fun onCleared() {
        serviceConnection?.let {
            try {
                getApplication<Application>().unbindService(it)
            } catch (_: Exception) {}
        }
        super.onCleared()
    }
}
