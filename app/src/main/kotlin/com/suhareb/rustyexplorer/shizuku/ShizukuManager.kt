package com.suhareb.rustyexplorer.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.IBinder
import com.suhareb.rustyexplorer.BuildConfig
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import rikka.shizuku.Shizuku

const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
const val SHIZUKU_NEEDED = "Android/data and Android/obb need Shizuku. Set it up in Settings."

data class ShizukuState(
    val installed: Boolean = false,
    val running: Boolean = false,
    /** False when the running Shizuku is too old (before v11) to grant permission. */
    val supported: Boolean = true,
    val authorized: Boolean = false,
    /** True when the user chose "deny and don't ask again". */
    val permanentlyDenied: Boolean = false,
    /** 0 = root, 2000 = adb shell, -1 = unknown. */
    val uid: Int = -1,
    val connected: Boolean = false,
) {
    val ready: Boolean get() = running && supported && authorized && connected
    val modeLabel: String
        get() = when (uid) {
            0 -> "root"
            2000 -> "adb (shell)"
            -1 -> "unknown"
            else -> "uid $uid"
        }
}

/** Strips the "OK\t" prefix from a service answer or throws the "ERR\t" message. */
fun unwrapShizuku(answer: String?): String {
    if (answer == null) throw IOException("The Shizuku service did not answer")
    return when {
        answer.startsWith("ERR\t") -> throw IOException(answer.removePrefix("ERR\t"))
        answer.startsWith("OK\t") -> answer.removePrefix("OK\t")
        else -> answer
    }
}

/**
 * Tracks Shizuku (installed? running? authorized?) and keeps a bound [IFileService] while it is usable.
 * Only the official Shizuku API is used; nothing here claims access Shizuku does not grant.
 */
object ShizukuManager {
    private const val REQUEST_CODE = 4242

    private lateinit var appContext: Context
    private var started = false
    private var binding = false
    @Volatile private var service: IFileService? = null

    private val _state = MutableStateFlow(ShizukuState())
    val state: StateFlow<ShizukuState> = _state.asStateFlow()

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(appContext.packageName, FileService::class.java.name))
            .processNameSuffix("files")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
            .daemon(false)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            binding = false
            service = if (binder != null && binder.pingBinder()) IFileService.Stub.asInterface(binder) else null
            refresh()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            binding = false
            service = null
            refresh()
        }
    }

    private val binderReceived = Shizuku.OnBinderReceivedListener { refresh() }
    private val binderDead = Shizuku.OnBinderDeadListener {
        service = null
        binding = false
        refresh()
    }
    private val permissionResult = Shizuku.OnRequestPermissionResultListener { _, _ -> refresh() }

    fun init(context: Context) {
        if (started) return
        started = true
        appContext = context.applicationContext
        Shizuku.addBinderReceivedListenerSticky(binderReceived)
        Shizuku.addBinderDeadListener(binderDead)
        Shizuku.addRequestPermissionResultListener(permissionResult)
        refresh()
    }

    /** The bound service, or null if Shizuku is unavailable right now. */
    fun service(): IFileService? = service?.takeIf { it.asBinder().pingBinder() }

    fun isInstalled(): Boolean = runCatching {
        appContext.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    }.getOrDefault(false)

    /** Re-reads Shizuku's state (call when the app returns to the foreground). */
    fun refresh() {
        if (!started) return
        val installed = isInstalled()
        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        var supported = true
        var authorized = false
        var denied = false
        var uid = -1
        if (running) {
            runCatching {
                supported = !Shizuku.isPreV11()
                if (supported) {
                    authorized = Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
                    denied = !authorized && Shizuku.shouldShowRequestPermissionRationale()
                    uid = Shizuku.getUid()
                }
            }
        }
        if (!(running && supported && authorized)) {
            // Permission revoked or Shizuku stopped: drop the connection.
            if (service != null || binding) {
                runCatching { Shizuku.unbindUserService(userServiceArgs, connection, true) }
            }
            service = null
            binding = false
        } else if (service == null && !binding) {
            binding = true
            runCatching { Shizuku.bindUserService(userServiceArgs, connection) }.onFailure { binding = false }
        }
        _state.update {
            ShizukuState(installed, running, supported, authorized, denied, uid, service != null)
        }
    }

    /** Shows Shizuku's permission dialog. */
    fun requestPermission() {
        if (!started) return
        runCatching {
            if (Shizuku.isPreV11()) return
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                refresh()
            } else {
                Shizuku.requestPermission(REQUEST_CODE)
            }
        }
    }

    fun launchShizukuApp(context: Context): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE) ?: return false
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }

    fun openShizukuWebsite(context: Context) {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
