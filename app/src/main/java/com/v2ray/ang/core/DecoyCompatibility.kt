package com.v2ray.ang.core

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.service.DecoyCompatibilityService
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

internal object DecoyCompatibility {
    enum class Result { Unknown, KernelCheckPassed, Unsupported, ProbeFailed }

    private const val KEY = "decoy_compatibility_v2"
    private val deviceVersion get() = "${android.os.Build.FINGERPRINT}|${android.system.Os.uname().release}|${com.v2ray.ang.BuildConfig.VERSION_CODE}"
    internal const val CHECK = 1
    internal const val STARTED = 2

    fun blocksProfile(profile: ProfileItem): Boolean =
        isDecoyMode(profile.dialMode) && cached() == Result.Unsupported

    fun isDecoyMode(mode: String?): Boolean =
        mode?.trim()?.startsWith("Decoy222.", ignoreCase = true) == true

    // This stock Android 9 device and kernel were confirmed incompatible on hardware.
    private fun knownUnsupportedDevice(): Boolean =
        android.os.Build.VERSION.SDK_INT == android.os.Build.VERSION_CODES.P &&
            android.os.Build.DEVICE == "jackpotlte" &&
            android.os.Build.MODEL == "SM-A530F" &&
            android.system.Os.uname().release.substringBefore('+') == "4.4.111-22928167"

    fun cached(): Result {
        if (knownUnsupportedDevice()) return Result.Unsupported
        val saved = MmkvManager.decodeSettingsString(KEY) ?: return Result.Unknown
        if (saved.substringBeforeLast('|') != deviceVersion) return Result.Unknown
        return Result.entries.firstOrNull { it.name == saved.substringAfterLast('|') } ?: Result.Unknown
    }

    suspend fun check(context: Context): Result {
        val saved = withContext(Dispatchers.IO) { cached() }
        if (saved != Result.Unknown) return saved
        val result = withContext(Dispatchers.Main.immediate) {
            withTimeoutOrNull(4_000L) { request(context.applicationContext) } ?: Result.Unknown
        }
        if (result == Result.KernelCheckPassed || result == Result.Unsupported) withContext(Dispatchers.IO) {
            if (!MmkvManager.encodeSettings(KEY, "$deviceVersion|${result.name}")) {
                LogUtil.w("DecoyCompatibility", "Could not save local kernel check")
            }
        }
        return result
    }

    private suspend fun request(context: Context): Result {
        var connection: ServiceConnection? = null
        var bound = false
        try {
            return suspendCancellableCoroutine { continuation ->
                var probeStarted = false
                val reply = Messenger(Handler(Looper.getMainLooper()) { message ->
                    if (message.what == STARTED) {
                        probeStarted = true
                        return@Handler true
                    }
                    if (message.what != CHECK) return@Handler false
                    if (continuation.isActive) {
                        continuation.resume(Result.entries.getOrNull(message.arg1) ?: Result.Unknown)
                    }
                    true
                })
                val callback = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                        if (!continuation.isActive) return
                        try {
                            Messenger(binder).send(Message.obtain(null, CHECK).apply { replyTo = reply })
                        } catch (error: RemoteException) {
                            LogUtil.w("DecoyCompatibility", "Local check process disconnected", error)
                            unknown()
                        }
                    }

                    override fun onServiceDisconnected(name: ComponentName) = disconnected()
                    override fun onBindingDied(name: ComponentName) = disconnected()

                    private fun disconnected() {
                        if (probeStarted) {
                            LogUtil.w("DecoyCompatibility", "Isolated compatibility probe ended without a result")
                            if (continuation.isActive) continuation.resume(Result.ProbeFailed)
                        } else {
                            unknown()
                        }
                    }
                    override fun onNullBinding(name: ComponentName) = unknown()

                    private fun unknown() {
                        if (continuation.isActive) continuation.resume(Result.Unknown)
                    }
                }
                connection = callback
                bound = context.bindService(
                    Intent(context, DecoyCompatibilityService::class.java), callback, Context.BIND_AUTO_CREATE,
                )
                if (!bound && continuation.isActive) continuation.resume(Result.Unknown)
            }
        } catch (error: RuntimeException) {
            LogUtil.w("DecoyCompatibility", "Local check process unavailable", error)
            return Result.Unknown
        } finally {
            if (bound) {
                try {
                    connection?.let(context::unbindService)
                } catch (error: IllegalArgumentException) {
                    LogUtil.w("DecoyCompatibility", "Local check service already unbound", error)
                }
            }
        }
    }
}
