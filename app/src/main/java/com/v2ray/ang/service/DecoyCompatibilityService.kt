package com.v2ray.ang.service

import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.os.SharedMemory
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.v2ray.ang.core.DecoyCompatibility
import com.v2ray.ang.core.DecoyCompatibility.Result
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.FileDescriptor

/** Checks local kernel primitives in a separate process without opening a network connection. */
class DecoyCompatibilityService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val requests = Messenger(Handler(Looper.getMainLooper()) { message ->
        val reply = message.replyTo
        if (message.what != DecoyCompatibility.CHECK || reply == null) return@Handler false
        scope.launch {
            try {
                reply.send(Message.obtain(null, DecoyCompatibility.STARTED))
                val result = try {
                    checkKernel()
                } catch (error: LinkageError) {
                    LogUtil.w("DecoyCompatibility", "Local compatibility API unavailable", error)
                    Result.Unknown
                } catch (error: RuntimeException) {
                    LogUtil.w("DecoyCompatibility", "Local compatibility probe failed", error)
                    Result.Unknown
                }
                LogUtil.i("DecoyCompatibility", "Local compatibility result: " + result.name)
                reply.send(Message.obtain(null, DecoyCompatibility.CHECK, result.ordinal, 0))
            } catch (error: RemoteException) {
                LogUtil.w("DecoyCompatibility", "Could not return local check result", error)
            }
        }
        true
    })

    override fun onBind(intent: Intent?): IBinder = requests.binder

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun checkKernel(): Result {
        // Android 9 and 10 expose SharedMemory but not the public memfd API.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return checkLegacyMemory()
        val primaryError: Int
        var memory: FileDescriptor? = null
        try {
            memory = Os.memfd_create("androng-compatibility", 0)
            Os.ftruncate(memory, PAGE_BYTES)
            val mapping = Os.mmap(0L, PAGE_BYTES, protection, OsConstants.MAP_SHARED, memory, 0L)
            Os.munmap(mapping, PAGE_BYTES)
            return Result.KernelCheckPassed
        } catch (error: ErrnoException) {
            LogUtil.w("DecoyCompatibility", "Local memfd check failed errno=${error.errno}")
            primaryError = error.errno
            // The core can still use an anonymous shared mapping and a pipe.
        } finally {
            memory?.let(::close)
        }

        return try {
            val mapping = Os.mmap(
                0L, PAGE_BYTES, protection, OsConstants.MAP_SHARED or OsConstants.MAP_ANONYMOUS, null, 0L,
            )
            Os.munmap(mapping, PAGE_BYTES)
            Os.pipe().forEach(::close)
            // Java cannot verify the native fallback end to end using public Android APIs.
            Result.Unknown
        } catch (error: ErrnoException) {
            LogUtil.w("DecoyCompatibility", "Local fallback check failed errno=${error.errno}")
            if (permanentlyUnavailable(primaryError) && permanentlyUnavailable(error.errno)) Result.Unsupported else Result.Unknown
        }
    }

    private fun checkLegacyMemory(): Result {
        try {
            SharedMemory.create("androng-compatibility", PAGE_BYTES.toInt()).use { memory ->
                val mapping = memory.mapReadWrite()
                try {
                    mapping.putInt(0, 0x12345678)
                    check(mapping.getInt(0) == 0x12345678)
                } finally {
                    SharedMemory.unmap(mapping)
                }
            }
            Os.pipe().forEach(::close)
        } catch (error: ErrnoException) {
            LogUtil.w("DecoyCompatibility", "Legacy shared memory probe failed errno=" + error.errno)
        }
        // SharedMemory may use ashmem; a pass does not establish support for the native transport.
        return Result.Unknown
    }

    private fun permanentlyUnavailable(errno: Int): Boolean =
        errno == OsConstants.ENOSYS || errno == OsConstants.EOPNOTSUPP ||
            errno == OsConstants.EACCES || errno == OsConstants.EPERM

    private fun close(fd: FileDescriptor) {
        try {
            Os.close(fd)
        } catch (error: ErrnoException) {
            LogUtil.w("DecoyCompatibility", "Could not close local compatibility descriptor", error)
        }
    }

    private companion object {
        const val PAGE_BYTES = 4096L
        val protection: Int get() = OsConstants.PROT_READ or OsConstants.PROT_WRITE
    }
}
