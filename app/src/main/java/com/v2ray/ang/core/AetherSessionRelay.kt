package com.v2ray.ang.core

import java.io.Closeable
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Stable SOCKS listener. Each TCP connection owns its selected backend until both directions end. */
internal class AetherSessionRelay(port: Int, backend: Int, onDrained: () -> Unit) : Closeable {
    private class Route(val port: Int, val onDrained: () -> Unit, var connections: Int = 0) {
        val sockets = mutableSetOf<Socket>()
        val flows = mutableMapOf<Socket, Pair<Socket, RouteSafety.Flow>>()
        var retired = false
        var failed = false
        @Volatile var received = false
    }
    private val lock = Any()
    private var active = Route(backend, onDrained)
    private var previous: Route? = null
    private val slots = java.util.concurrent.Semaphore(128)
    @Volatile private var lastUpload = 0L
    @Volatile private var lastDownload = 0L

    fun stalledFlows(now: Long, close: Boolean): Int {
        val stalled = synchronized(lock) {
            if (closed || previous != null) return 0
            active.flows.filterValues { (_, flow) ->
                if (close) flow.unanswered(now) else flow.stalled(now)
            }
        }
        if (!close) return stalled.size
        var closedCount = 0
        for ((client, pair) in stalled) {
            val (peer, flow) = pair
            if (flow.unanswered(now)) closedCount += closeSockets(listOf(client, peer))
        }
        return closedCount
    }

    fun activity(now: Long): Long {
        if (stalledFlows(now, false) > 0) return 2_000L
        val tx = lastUpload
        val rx = lastDownload
        return RouteSafety.interval(now, tx, rx)
    }

    // Only new connections enter the trial. The previous backend remains owned until commit.
    fun begin(port: Int, retire: () -> Unit): Boolean = synchronized(lock) {
        if (closed || previous != null || active.port == port) return false
        previous = active
        active = Route(port, retire)
        true
    }

    fun receivedOnTrial(port: Int): Boolean = synchronized(lock) {
        !closed && previous != null && active.port == port && active.received
    }

    fun rollback(port: Int): Boolean {
        val rejected = synchronized(lock) {
            val old = previous ?: return false
            if (closed || active.port != port) return false
            active.also { active = old; previous = null; it.failed = true }
        }
        closeRouteSockets(rejected)
        if (synchronized(lock) { rejected.connections == 0 && !rejected.retired }) retireOnce(rejected)
        return true
    }

    private var closed = false
    private var draining: Route? = null
    private var drainTimer: ScheduledFuture<*>? = null
    private val drainScheduler = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "aether-relay-drain").apply { isDaemon = true }
    }
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val workers = Executors.newCachedThreadPool { task ->
        Thread(task, "aether-session-relay").apply { isDaemon = true }
    }
    private val listener = ServerSocket().also {
        try {
            it.reuseAddress = true
            it.bind(InetSocketAddress("127.0.0.1", port))
        } catch (error: Exception) {
            it.close()
            workers.shutdown()
            throw error
        }
    }

    init {
        workers.execute {
            while (true) {
                val client = runCatching { listener.accept() }.getOrNull() ?: break
                synchronized(lock) {
                    if (closed || !slots.tryAcquire()) runCatching { client.close() }
                    else {
                        val route = active
                        route.connections++
                        route.sockets.add(client)
                        sockets.add(client)
                        workers.execute { relay(client, route) }
                    }
                }
            }
        }
    }

    fun switchTo(
        port: Int, closeFailedConnections: Boolean = false, reason: String,
        manageDrain: Boolean = false, previousSuspicious: Boolean = closeFailedConnections,
        report: (String) -> Unit = {}, retire: () -> Unit,
    ): String? {
        val (previous, previousConnections, older) = synchronized(lock) {
            if (closed) return null
            val trialOwner = this.previous
            if (trialOwner != null && active.port != port) return null
            val previous = trialOwner ?: active
            if (trialOwner == null) active = Route(port, retire)
            this.previous = null
            if (closeFailedConnections) previous.failed = true
            val older = draining
            drainTimer?.cancel(false)
            drainTimer = null
            draining = null
            if (manageDrain && !closeFailedConnections && previous.connections > 0) {
                draining = previous
                drainTimer = runCatching { drainScheduler.schedule({
                    val expired = synchronized(lock) {
                        if (closed || draining !== previous) false else {
                            draining = null
                            drainTimer = null
                            true
                        }
                    }
                    if (expired) {
                        val count = closeRouteSockets(previous).second
                        report("aether_relay_drain_expired previous_port=${previous.port} sockets_closed=$count")
                    }
                }, 120, TimeUnit.SECONDS) }.getOrNull()
                if (drainTimer == null) draining = null
            }
            Triple(previous, previous.connections, older)
        }
        if (older != null) {
            val count = closeRouteSockets(older).second
            runCatching { report("aether_relay_drain_superseded previous_port=${older.port} sockets_closed=$count") }
        }
        val (attempts, closedSockets) = if (closeFailedConnections) closeRouteSockets(previous)
            else 0 to 0
        val drainArmed = synchronized(lock) { draining === previous }
        if (manageDrain && !closeFailedConnections && previousConnections > 0 && !drainArmed &&
            synchronized(lock) { !closed && previous.connections > 0 }
        ) runCatching { report("aether_relay_drain_unavailable previous_port=${previous.port}") }
        val mode = when {
            closeFailedConnections -> "immediate"
            drainArmed -> "drain"
            else -> "none"
        }
        val details = "previous_port=${previous.port} new_port=$port previous_connections=$previousConnections " +
            "reason=$reason close_requested=$closeFailedConnections close_executed=${attempts > 0} " +
            "socket_close_attempts=$attempts socket_close_succeeded=$closedSockets " +
            "previous_suspicious=$previousSuspicious close_mode=$mode drain_cap_s=${if (mode == "drain") 120 else 0} sockets_closed=$closedSockets"
        runCatching { report("aether_relay_switched $details") }
        if (previousConnections == 0) retireOnce(previous)
        return details
    }

    private fun retireOnce(route: Route) {
        synchronized(lock) {
            if (route.retired) return
            route.retired = true
        }
        runCatching { route.onDrained() }
    }

    fun closeActiveSockets(): Int {
        val snapshot = synchronized(lock) { if (closed) emptyList() else active.sockets.toList() }
        return closeSockets(snapshot)
    }

    private fun closeRouteSockets(route: Route): Pair<Int, Int> {
        val snapshot = synchronized(lock) {
            route.failed = true
            route.sockets.toList()
        }
        return snapshot.size to closeSockets(snapshot)
    }

    private fun closeSockets(snapshot: List<Socket>): Int = snapshot.count { runCatching { it.close() }.isSuccess }

    private fun transfer(source: Socket, destination: Socket, upload: Boolean, route: Route, flow: RouteSafety.Flow) {
        val input = source.getInputStream()
        val output = destination.getOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var receivedBytes = 0
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return
            if (!upload && receivedBytes <= 32) {
                receivedBytes += n
                // A SOCKS greeting and connection acknowledgement are not application data.
                if (receivedBytes > 32) route.received = true
            }
            output.write(buffer, 0, n)
            val now = System.nanoTime() / 1_000_000L
            if (upload && n > 32) flow.sent(now)
            // Ignore the greeting and connect acknowledgement when classifying unanswered requests.
            if (!upload && receivedBytes > 32) flow.received(now)
            // Small monitoring requests must not keep an idle device in the busy tier.
            if (n >= 1024) {
                if (upload) lastUpload = now else lastDownload = now
            }
        }
    }

    private fun relay(client: Socket, route: Route) {
        val upstream = Socket()
        val flow = RouteSafety.Flow()
        try {
            synchronized(lock) {
                if (closed || client.isClosed || route !== active && route.failed) return
                route.flows[client] = upstream to flow
                route.sockets.add(upstream)
                sockets.add(upstream)
            }
            client.tcpNoDelay = true
            upstream.tcpNoDelay = true
            upstream.connect(InetSocketAddress("127.0.0.1", route.port), 1_000)
            val upload = workers.submit {
                try {
                    transfer(client, upstream, true, route, flow)
                    upstream.shutdownOutput()
                } catch (_: Exception) {
                    runCatching { upstream.close() }
                }
            }
            transfer(upstream, client, false, route, flow)
            client.shutdownOutput()
            upload.get()
        } catch (_: Exception) {
            // Either peer can close during a transfer or during service shutdown.
        } finally {
            runCatching { client.close() }
            runCatching { upstream.close() }
            sockets.remove(client)
            sockets.remove(upstream)
            val drained = synchronized(lock) {
                route.flows.remove(client)
                route.sockets.remove(client)
                route.sockets.remove(upstream)
                slots.release()
                route.connections--
                if (route.connections == 0 && draining === route) {
                    drainTimer?.cancel(false)
                    drainTimer = null
                    draining = null
                }
                route !== active && route !== previous && route.connections == 0
            }
            if (drained) retireOnce(route)
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            drainTimer?.cancel(false)
            drainScheduler.shutdownNow()
            runCatching { listener.close() }
            sockets.forEach { runCatching { it.close() } }
            workers.shutdown()
        }
    }
}
