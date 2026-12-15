package dev.tsdroid.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The snapshot is what a restarted process dials with, so the codec is
 * pinned here: a value that comes back wrong means the user is dropped onto
 * the connection screen after a kill, and a value that comes back empty
 * means silently connecting to nothing.
 */
class SessionSnapshotCodecTest {

    private val snapshot = SessionSnapshot(
        address = "ts.example.com:9987",
        nickname = "小明",
        password = "p@ss=word",
        channelId = 42L,
        savedAtMillis = 1_700_000_000_000L,
    )

    @Test
    fun `round trip keeps every field`() {
        assertEquals(snapshot, SessionSnapshotCodec.decode(SessionSnapshotCodec.encode(snapshot)))
    }

    @Test
    fun `a server password may contain separators, newlines and backslashes`() {
        val awkward = snapshot.copy(password = "a=b\nc\r\nd\\e")
        assertEquals(awkward, SessionSnapshotCodec.decode(SessionSnapshotCodec.encode(awkward)))
    }

    @Test
    fun `a nickname may contain separators and newlines`() {
        val awkward = snapshot.copy(nickname = "a=b\n\\c")
        assertEquals(awkward, SessionSnapshotCodec.decode(SessionSnapshotCodec.encode(awkward)))
    }

    @Test
    fun `no password and no channel survive the round trip`() {
        val minimal = snapshot.copy(password = null, channelId = null)
        assertEquals(minimal, SessionSnapshotCodec.decode(SessionSnapshotCodec.encode(minimal)))
    }

    @Test
    fun `a stored empty password is read back as no password`() {
        assertNull(SessionSnapshotCodec.decode("version=1\naddress=a\nnickname=b\npassword=\n")?.password)
    }

    @Test
    fun `a missing address or nickname makes the record unusable`() {
        assertNull(SessionSnapshotCodec.decode("version=1\nnickname=小明\n"))
        assertNull(SessionSnapshotCodec.decode("version=1\naddress=ts.example.com:9987\n"))
    }

    @Test
    fun `a truncated file without a version is rejected`() {
        // Half a write must not become a session: better to stay on the connection screen
        assertNull(SessionSnapshotCodec.decode("address=ts.example.com:9987\nnickname=小明\n"))
        assertNull(SessionSnapshotCodec.decode(""))
    }

    @Test
    fun `a file from a newer version is ignored instead of guessed at`() {
        assertNull(SessionSnapshotCodec.decode("version=99\naddress=a\nnickname=b\n"))
    }

    @Test
    fun `unknown lines and trailing junk do not cost the user the session`() {
        val text = SessionSnapshotCodec.encode(snapshot) + "garbage-without-separator\nfrom=elsewhere\n"
        assertEquals(snapshot, SessionSnapshotCodec.decode(text))
    }

    @Test
    fun `an empty channel id is read back as absent`() {
        val decoded = SessionSnapshotCodec.decode("version=1\naddress=a\nnickname=b\nchannelId=0\n")
        assertNull(decoded?.channelId)
    }
}
