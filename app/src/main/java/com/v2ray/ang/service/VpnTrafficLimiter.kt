package com.v2ray.ang.service

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.FileDescriptor
import java.io.IOException

/** Bridges raw IP packets to the selected tunnel engine while preserving packet boundaries. */
internal class VpnTrafficLimiter private constructor(
    val coreInterface: ParcelFileDescriptor,
    private val packetSocket: ParcelFileDescriptor,
    private val vpnInterface: ParcelFileDescriptor,
) : Closeable {
    // The VPN service owns the limiter and cancels this job when the interface is replaced or stopped.
    private lateinit var forwarding: kotlinx.coroutines.Job

    private fun start(downloadMbps: Int, uploadMbps: Int, onFailure: (VpnTrafficLimiter, Exception) -> Unit) {
        forwarding = CoroutineScope(Dispatchers.IO).launch {
            try {
                coroutineScope {
                    launch { forward(vpnInterface.fileDescriptor, packetSocket.fileDescriptor, uploadMbps) }
                    launch { forward(packetSocket.fileDescriptor, vpnInterface.fileDescriptor, downloadMbps) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                onFailure(this@VpnTrafficLimiter, error)
            }
        }
        forwarding.invokeOnCompletion {
            runCatching { packetSocket.close() }
            runCatching { vpnInterface.close() }
            runCatching { coreInterface.close() }
        }
    }

    override fun close() {
        forwarding.cancel()
    }

    private suspend fun forward(source: FileDescriptor, destination: FileDescriptor, limitMbps: Int) {
        val buffer = ByteArray(65_536)
        val pacing = VpnTrafficPacer(limitMbps, System.nanoTime())
        val readable = pollDescriptor(source, OsConstants.POLLIN)
        val writable = pollDescriptor(destination, OsConstants.POLLOUT)
        while (true) {
            waitFor(readable)
            val length = retryable { Os.read(source, buffer, 0, buffer.size) } ?: continue
            if (length == 0) throw IOException("VPN packet interface closed")
            var wait = pacing.waitNanos(length, System.nanoTime())
            while (wait > 0) {
                delay((wait + 999_999) / 1_000_000)
                wait = pacing.waitNanos(length, System.nanoTime())
            }
            while (true) {
                waitFor(writable)
                val written = retryable { Os.write(destination, buffer, 0, length) } ?: continue
                if (written != length) throw IOException("Incomplete VPN packet write")
                break
            }
        }
    }

    private fun pollDescriptor(fd: FileDescriptor, events: Int) = arrayOf(StructPollfd().apply {
        this.fd = fd
        this.events = events.toShort()
    })

    private suspend fun waitFor(descriptors: Array<StructPollfd>) {
        while (true) {
            currentCoroutineContext().ensureActive()
            val ready = retryable { Os.poll(descriptors, 100) } ?: continue
            if (ready == 0) continue
            val descriptor = descriptors.single()
            val errors = OsConstants.POLLERR or OsConstants.POLLHUP or OsConstants.POLLNVAL
            if (descriptor.revents.toInt() and errors != 0) throw IOException("VPN packet interface unavailable")
            if (descriptor.revents.toInt() and descriptor.events.toInt() != 0) return
        }
    }

    private inline fun retryable(operation: () -> Int): Int? = try {
        operation()
    } catch (error: ErrnoException) {
        if (error.errno != OsConstants.EAGAIN && error.errno != OsConstants.EINTR) throw error
        null
    }

    companion object {
        fun open(
            vpn: ParcelFileDescriptor,
            downloadMbps: Int,
            uploadMbps: Int,
            onFailure: (VpnTrafficLimiter, Exception) -> Unit,
        ): VpnTrafficLimiter {
            val bridge = FileDescriptor()
            val core = FileDescriptor()
            var bridgeCopy: ParcelFileDescriptor? = null
            var coreCopy: ParcelFileDescriptor? = null
            var vpnCopy: ParcelFileDescriptor? = null
            try {
                Os.socketpair(OsConstants.AF_UNIX, OsConstants.SOCK_DGRAM or OsConstants.SOCK_CLOEXEC, 0, bridge, core)
                Os.fcntlInt(bridge, OsConstants.F_SETFL, OsConstants.O_NONBLOCK)
                Os.fcntlInt(vpn.fileDescriptor, OsConstants.F_SETFL, OsConstants.O_NONBLOCK)
                bridgeCopy = ParcelFileDescriptor.dup(bridge)
                coreCopy = ParcelFileDescriptor.dup(core)
                vpnCopy = vpn.dup()
                return VpnTrafficLimiter(coreCopy, bridgeCopy, vpnCopy).also { it.start(downloadMbps, uploadMbps, onFailure) }
            } catch (error: Exception) {
                listOfNotNull(bridgeCopy, coreCopy, vpnCopy).forEach { runCatching { it.close() } }
                throw error
            } finally {
                for (fd in listOf(bridge, core)) {
                    if (fd.valid()) runCatching { Os.close(fd) }
                }
            }
        }
    }
}
