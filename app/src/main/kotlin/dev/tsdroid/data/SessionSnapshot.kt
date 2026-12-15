package dev.tsdroid.data

import android.content.Context
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * What a restarted process needs to put the user back into the call.
 *
 * A session lives in the foreground service, and the service lives in the
 * app process: a system that reclaims the process takes the credentials of
 * the call with it. The address, the nickname and the server password are
 * therefore kept on disk too, so the keep-alive watchdog can rebuild the
 * very same session instead of leaving the user on the connection screen.
 *
 * The identity is deliberately not part of this record. It already lives in
 * `filesDir/identity.ini`, and a second copy of a private key would only be
 * one more copy to keep safe.
 */
data class SessionSnapshot(
    val address: String,
    val nickname: String,
    val password: String?,
    /** The channel the session was last seen in; null while it never got that far. */
    val channelId: Long?,
    val savedAtMillis: Long,
)

/**
 * Line oriented `key=value` codec for [SessionSnapshot].
 *
 * Text rather than JSON on purpose. The file is read back in a process that
 * has just been restarted, and a hand-rolled parser over a handful of
 * escaped lines cannot be broken by the JSON library the platform happens to
 * ship. Every value is escaped, so a password containing a newline or an `=`
 * survives a round trip.
 */
object SessionSnapshotCodec {

    /** Bumped only when the meaning of a field changes; newer files are ignored instead of guessed at. */
    const val VERSION = 1

    fun encode(snapshot: SessionSnapshot): String = buildString {
        append("version=").append(VERSION).append('\n')
        append("address=").append(escape(snapshot.address)).append('\n')
        append("nickname=").append(escape(snapshot.nickname)).append('\n')
        append("password=").append(escape(snapshot.password ?: "")).append('\n')
        append("channelId=").append(snapshot.channelId ?: 0L).append('\n')
        append("savedAt=").append(snapshot.savedAtMillis).append('\n')
    }

    /** The snapshot in [text], or null when the text is not one this version understands. */
    fun decode(text: String): SessionSnapshot? {
        val fields = HashMap<String, String>()
        for (line in text.split('\n')) {
            val trimmed = line.trimEnd('\r')
            if (trimmed.isBlank()) continue
            val separator = trimmed.indexOf('=')
            // A line without a separator is not ours. It is skipped rather
            // than held against the file: a half-written tail must not cost
            // the user the server they were connected to
            if (separator <= 0) continue
            fields[trimmed.substring(0, separator)] = unescape(trimmed.substring(separator + 1))
        }

        val version = fields["version"]?.toIntOrNull() ?: return null
        // A file from a newer version means something this one does not know
        if (version > VERSION) return null

        val address = fields["address"].orEmpty().trim()
        val nickname = fields["nickname"].orEmpty().trim()
        if (address.isEmpty() || nickname.isEmpty()) return null

        return SessionSnapshot(
            address = address,
            nickname = nickname,
            password = fields["password"]?.takeIf { it.isNotEmpty() },
            channelId = fields["channelId"]?.toLongOrNull()?.takeIf { it > 0L },
            savedAtMillis = fields["savedAt"]?.toLongOrNull() ?: 0L,
        )
    }

    private fun escape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

    private fun unescape(value: String): String {
        if (!value.contains('\\')) return value
        val out = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (char != '\\' || index + 1 >= value.length) {
                out.append(char)
                index++
                continue
            }
            when (val next = value[index + 1]) {
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                // Covers "\\\\" as well as an escape this version does not
                // know: the character is kept rather than dropped, so an
                // unrelated change to the writer cannot corrupt a name
                else -> out.append(next)
            }
            index += 2
        }
        return out.toString()
    }
}

/**
 * Keeps the snapshot in app-private storage.
 *
 * The directory is [Context.getNoBackupFilesDir]: the snapshot holds the
 * server password, like the bookmarks do, and must stay out of cloud backups
 * and device transfers. Writes go through a temporary file and a rename, so
 * a process dying mid-write leaves either the previous snapshot or the new
 * one, never a half of either. Blocking on IO: call from a background
 * dispatcher.
 *
 * @param onWarn receives what went wrong with the disk; the snapshot is a
 *        background facility, so there is nobody to tell but the log
 */
class SessionSnapshotStore internal constructor(
    directory: File,
    private val onWarn: (message: String, error: Throwable?) -> Unit,
) {
    constructor(
        context: Context,
        onWarn: (message: String, error: Throwable?) -> Unit = { _, _ -> },
    ) : this(context.applicationContext.noBackupFilesDir, onWarn)

    private val file = File(directory, FILE_NAME)
    private val tmp = File(directory, "$FILE_NAME.tmp")

    fun exists(): Boolean = file.exists()

    /**
     * Writes [snapshot] over whatever was there.
     *
     * [stillActive] is checked before the write and again before the rename.
     * A write that takes its time must not undo a disconnect, or overwrite
     * the channel the user moved to in the meantime. Returns whether the
     * snapshot is on disk now.
     */
    fun save(snapshot: SessionSnapshot, stillActive: () -> Boolean = { true }): Boolean = synchronized(lock) {
        if (!stillActive()) return false
        try {
            tmp.writeText(SessionSnapshotCodec.encode(snapshot), Charsets.UTF_8)
            if (!stillActive()) return false
            // Both files share a directory. The previous valid snapshot is
            // never deleted before its replacement is complete
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            true
        } catch (e: Exception) {
            onWarn("Could not store the session snapshot", e)
            false
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    /** The stored snapshot, or null when there is none, or when the file is not one we can read. */
    fun load(): SessionSnapshot? = synchronized(lock) {
        if (!file.exists()) return null
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            onWarn("Could not read the session snapshot", e)
            return null
        }
        val snapshot = SessionSnapshotCodec.decode(text)
        if (snapshot == null) {
            // An unreadable file must not keep waking the app to restore nothing
            onWarn("Discarding an unreadable session snapshot", null)
            clear()
        }
        snapshot
    }

    fun clear() = synchronized(lock) {
        for (item in listOf(file, tmp)) {
            if (item.exists() && !item.delete()) onWarn("Could not clear ${item.name}", null)
        }
    }

    private companion object {
        // The service, the watchdog and the home screen each hold their own
        // store: the lock is what makes their save and clear wait for another
        val lock = Any()
        const val FILE_NAME = "session_snapshot.txt"
    }
}
