package com.suhareb.rustyexplorer.core.network

import com.suhareb.rustyexplorer.core.filesystem.EngineCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NetModelsTest {
    @Test
    fun netIdsAreNeverMistakenForLocalPaths() {
        val id = NetId.make("ab12", "/docs/My File.txt")
        assertEquals("net://ab12/docs/My File.txt", id)
        assertTrue(NetId.isNet(id))
        assertFalse(NetId.isNet("/storage/emulated/0/docs"))
        assertEquals("ab12", NetId.profileOf(id))
        assertEquals("/docs/My File.txt", NetId.pathOf(id))
        assertNull(NetId.profileOf("/sdcard"))
    }

    @Test
    fun rootsParentsAndChildren() {
        val root = NetId.make("p1", "/")
        assertEquals("/", NetId.pathOf(root))
        assertEquals("net://p1/a", NetId.child(root, "a"))
        val deep = NetId.child(NetId.child(root, "a"), "b.txt")
        assertEquals("/a/b.txt", NetId.pathOf(deep))
        assertEquals("net://p1/a", NetId.parentOf(deep))
        assertEquals("/", NetId.pathOf(NetId.parentOf(NetId.child(root, "top"))))
    }

    @Test
    fun profileWireIsEscapedAndComplete() {
        val p = ConnectionProfile("id", "Home", Protocol.SMB, " nas.local ", 445, "bob", share = "media", hostKey = "")
        val fields = profileWire(p, "pa\tss\\word").split('\t')
        assertEquals(listOf("smb", "nas.local", "445", "bob"), fields.take(4))
        assertEquals("pa\tss\\word", EngineCodec.unescape(fields[4]))
        assertEquals("media", fields[5])
        assertEquals(7, fields.size)
    }

    @Test
    fun hostKeyMessages() {
        assertEquals(HostKeyIssue.Unknown("SHA256:abc"), parseHostKeyIssue("HOSTKEY_UNKNOWN:SHA256:abc"))
        assertEquals(HostKeyIssue.Changed("SHA256:xyz"), parseHostKeyIssue("HOSTKEY_CHANGED:SHA256:xyz"))
        assertNull(parseHostKeyIssue("login failed"))
        assertNull(parseHostKeyIssue(null))
    }

    @Test
    fun validation() {
        val ok = ConnectionProfile("i", "n", Protocol.SFTP, "h", 22, "u")
        assertNull(ok.validationError())
        assertEquals("Enter the share name", ok.copy(protocol = Protocol.SMB).validationError())
        assertEquals("Enter a valid port", ok.copy(port = 0).validationError())
        assertEquals("Enter the server address", ok.copy(host = " ").validationError())
        assertEquals("Enter a name", ok.copy(name = "").validationError())
        assertTrue(Protocol.SFTP.encrypted && !Protocol.FTP.encrypted && !Protocol.WEBDAV.encrypted)
        assertEquals(Protocol.SFTP, Protocol.fromWire("nonsense"))
    }

    @Test
    fun transferFormatting() {
        assertEquals("", formatSpeed(0))
        assertEquals("512 B/s", formatSpeed(512))
        assertEquals("1.5 MB/s", formatSpeed(1_572_864))
        assertEquals("", formatEta(-1))
        assertEquals("42s left", formatEta(42))
        assertEquals("2m 5s left", formatEta(125))
        assertEquals("1h 1m left", formatEta(3700))
    }

    @Test
    fun transferItemProgress() {
        val t = TransferItem(
            1, TransferKind.UPLOAD, "p", "P", listOf("/a"), "/", "x",
            com.suhareb.rustyexplorer.core.filesystem.ConflictPolicy.SKIP, bytesDone = 25, bytesTotal = 100,
        )
        assertEquals(0.25f, t.fraction!!, 0.001f)
        assertTrue(t.isActive)
        assertFalse(t.isFinished)
        assertNull(t.copy(bytesTotal = 0).fraction)
        assertTrue(t.copy(state = TransferState.FAILED).isFinished)
    }
}
