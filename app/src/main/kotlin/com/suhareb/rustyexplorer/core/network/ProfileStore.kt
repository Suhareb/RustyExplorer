package com.suhareb.rustyexplorer.core.network

import android.content.Context
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/** Saved connections, kept in app-private storage. Passwords are stored only in encrypted form. */
object ProfileStore {
    private lateinit var file: File
    private var started = false
    private val _profiles = MutableStateFlow<List<ConnectionProfile>>(emptyList())
    val profiles: StateFlow<List<ConnectionProfile>> = _profiles.asStateFlow()

    fun init(context: Context) {
        if (started) return
        started = true
        file = File(context.filesDir, "connections.json")
        _profiles.value = load()
    }

    fun find(id: String): ConnectionProfile? = _profiles.value.firstOrNull { it.id == id }

    /** The profile as the Rust engine wants it, with the decrypted password. Never log the result. */
    fun wire(p: ConnectionProfile): String = profileWire(p, SecretBox.decrypt(p.passwordCipher))

    /** Adds or replaces a profile. [newPassword] null keeps the stored one. Returns the saved profile. */
    fun save(profile: ConnectionProfile, newPassword: String?): ConnectionProfile {
        val existing = find(profile.id)
        val cipher = when {
            newPassword != null -> SecretBox.encrypt(newPassword)
            existing != null -> existing.passwordCipher
            else -> ""
        }
        // A different server or account means the old host key no longer applies.
        val keepKey = existing != null && existing.host == profile.host && existing.port == profile.port &&
            existing.protocol == profile.protocol
        val saved = profile.copy(passwordCipher = cipher, hostKey = if (keepKey) existing?.hostKey.orEmpty() else "")
        _profiles.update { list -> if (list.any { it.id == saved.id }) list.map { if (it.id == saved.id) saved else it } else list + saved }
        persist()
        return saved
    }

    fun newId(): String = UUID.randomUUID().toString().take(8)

    fun delete(id: String) {
        _profiles.update { list -> list.filterNot { it.id == id } }
        persist()
    }

    fun setHostKey(id: String, fingerprint: String) {
        _profiles.update { list -> list.map { if (it.id == id) it.copy(hostKey = fingerprint) else it } }
        persist()
    }

    private fun persist() {
        val arr = JSONArray()
        for (p in _profiles.value) {
            arr.put(
                JSONObject()
                    .put("id", p.id).put("name", p.name).put("protocol", p.protocol.wire)
                    .put("host", p.host).put("port", p.port).put("user", p.user)
                    .put("share", p.share).put("startPath", p.startPath)
                    .put("hostKey", p.hostKey).put("pw", p.passwordCipher)
            )
        }
        val tmp = File(file.parentFile, "connections.json.tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(file)) {
            file.writeText(arr.toString())
            tmp.delete()
        }
    }

    private fun load(): List<ConnectionProfile> = runCatching {
        if (!file.exists()) return emptyList()
        val arr = JSONArray(file.readText())
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            ConnectionProfile(
                id = o.getString("id"),
                name = o.getString("name"),
                protocol = Protocol.fromWire(o.optString("protocol")),
                host = o.getString("host"),
                port = o.optInt("port", 22),
                user = o.optString("user"),
                share = o.optString("share"),
                startPath = o.optString("startPath", "/").ifBlank { "/" },
                hostKey = o.optString("hostKey"),
                passwordCipher = o.optString("pw"),
            )
        }
    }.getOrDefault(emptyList())
}
