package com.suhareb.rustyexplorer.core.network

import com.suhareb.rustyexplorer.core.filesystem.EngineCodec

enum class Protocol(
    val wire: String,
    val label: String,
    val defaultPort: Int,
    /** True if the connection is encrypted. */
    val encrypted: Boolean,
    /** What the "share / base path" field means, or null if the protocol does not use it. */
    val shareLabel: String?,
) {
    SFTP("sftp", "SFTP (SSH)", 22, true, null),
    SMB("smb", "SMB (Windows share)", 445, true, "Share name"),
    WEBDAVS("davs", "WebDAV (HTTPS)", 443, true, "Base path (optional)"),
    WEBDAV("dav", "WebDAV (HTTP)", 80, false, "Base path (optional)"),
    FTP("ftp", "FTP", 21, false, null);

    companion object {
        fun fromWire(w: String): Protocol = entries.firstOrNull { it.wire == w } ?: SFTP
    }
}

data class ConnectionProfile(
    val id: String,
    val name: String,
    val protocol: Protocol,
    val host: String,
    val port: Int,
    val user: String,
    /** SMB share name, or the WebDAV base path. */
    val share: String = "",
    val startPath: String = "/",
    /** Trusted SFTP host key fingerprint ("SHA256:..."); empty until the user accepted it. */
    val hostKey: String = "",
    /** Password encrypted with the Android Keystore; never stored in plain text. */
    val passwordCipher: String = "",
) {
    /** Problems that make the profile unusable, or null. */
    fun validationError(): String? = when {
        name.isBlank() -> "Enter a name"
        host.isBlank() -> "Enter the server address"
        port !in 1..65535 -> "Enter a valid port"
        protocol == Protocol.SMB && share.isBlank() -> "Enter the share name"
        else -> null
    }
}

/** Ids of remote items look like `net://<profileId>/<path>` so they can't be mistaken for local paths. */
object NetId {
    const val PREFIX = "net://"

    fun isNet(id: String): Boolean = id.startsWith(PREFIX)

    fun make(profileId: String, path: String): String = PREFIX + profileId + "/" + path.trim('/')

    fun profileOf(id: String): String? =
        if (isNet(id)) id.removePrefix(PREFIX).substringBefore('/') else null

    /** Absolute server path, always starting with `/`. */
    fun pathOf(id: String): String = "/" + id.removePrefix(PREFIX).substringAfter('/', "").trim('/')

    fun parentOf(id: String): String {
        val profile = profileOf(id) ?: return id
        val path = pathOf(id).trimEnd('/')
        val parent = path.substringBeforeLast('/', "")
        return make(profile, parent)
    }

    fun child(dirId: String, name: String): String = make(profileOf(dirId).orEmpty(), pathOf(dirId).trimEnd('/') + "/" + name)
}

/** The escaped tab-separated string the Rust engine reads: scheme, host, port, user, password, share, host key. */
fun profileWire(p: ConnectionProfile, password: String): String =
    listOf(p.protocol.wire, p.host.trim(), p.port.toString(), p.user, password, p.share, p.hostKey)
        .joinToString("\t") { EngineCodec.escape(it) }

/** Server messages the app reacts to by asking the user. */
sealed interface HostKeyIssue {
    val fingerprint: String

    data class Unknown(override val fingerprint: String) : HostKeyIssue

    data class Changed(override val fingerprint: String) : HostKeyIssue
}

fun parseHostKeyIssue(message: String?): HostKeyIssue? = when {
    message == null -> null
    message.startsWith("HOSTKEY_UNKNOWN:") -> HostKeyIssue.Unknown(message.removePrefix("HOSTKEY_UNKNOWN:").trim())
    message.startsWith("HOSTKEY_CHANGED:") -> HostKeyIssue.Changed(message.removePrefix("HOSTKEY_CHANGED:").trim())
    else -> null
}
