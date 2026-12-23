package com.v2ray.ang.core

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.TimeUnit

internal object AetherMasqueSniRace {
    const val BUDGET_MS = 3_000L
    const val RANKING_BUDGET_MS = 8_000L
    private const val MAX_CONCURRENT = 3

    fun argumentsWithSni(arguments: List<String>, name: String): List<String> =
        AetherCoreManager.withoutOption(arguments, "--masque-sni") + listOf("--masque-sni", name)

    suspend fun select(
        context: Context, core: AetherCore, keys: File, names: List<String>, budgetMs: Long,
        maxBudgetMs: Long = BUDGET_MS,
    ): String? = probeNames(context, core, keys, names, minOf(budgetMs, maxBudgetMs), exhaustive = false).firstOrNull()?.first

    suspend fun scanAll(context: Context, core: AetherCore, keys: File, names: List<String>): List<Pair<String, Long>> =
        probeNames(context, core, keys, names, 15_000L, exhaustive = true).sortedBy { it.second }

    suspend fun selectFastest(context: Context, core: AetherCore, keys: File, names: List<String>, budgetMs: Long): String? =
        probeNames(context, core, keys, names, minOf(budgetMs, RANKING_BUDGET_MS), exhaustive = false, rank = true)
            .minByOrNull { it.second }?.first

    suspend fun rankWithinBudget(context: Context, core: AetherCore, keys: File, names: List<String>, budgetMs: Long): List<String> =
        probeNames(context, core, keys, names, budgetMs, exhaustive = false, rank = true)
            .sortedBy { it.second }.map { it.first }

    private suspend fun probeNames(
        context: Context, core: AetherCore, keys: File, names: List<String>, budgetMs: Long, exhaustive: Boolean,
        rank: Boolean = false,
    ): List<Pair<String, Long>> {
        val passed = mutableListOf<Pair<String, Long>>()
        val run: suspend () -> String? = {
            val scanDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs)
            val ports = mutableSetOf<Int>()
            val race: suspend (Int?) -> String? = { exitPort ->
                firstPassing(names) { name ->
                    val deadline = if (exhaustive) System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs) else scanDeadline
                    val port = withContext(Dispatchers.IO) {
                        synchronized(ports) {
                            generateSequence { AetherDelayTester.allocateTestPort(core.port) }.first(ports::add)
                        }
                    }
                    suspend fun probe(): Long? = try {
                        val args = argumentsWithSni(AetherCoreManager.withoutFragment(core.arguments), name)
                        val pinned = args.filterNot { it == "--quick-reconnect" || it == "--no-quick-reconnect" }
                        val command = AetherCoreManager.withListener(pinned, AetherCoreManager.listenerFlagOf(pinned), port) +
                            "--no-quick-reconnect"
                        AetherCoreManager.withLocalTestProcess(
                            context, core.copy(arguments = command, alternatives = emptyList()), exitPort, port, keys,
                        ) { output ->
                            val ready = AetherDelayTester.awaitListening(port, output, deadline) {
                                it.contains("tunnel ended") || it.contains("rescanning")
                            }
                            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                            if (!ready || remainingMs <= 0L) null
                            else AetherEndpointSpeedTest.candidateHealth(port, remainingMs)
                        }
                    } finally {
                        synchronized(ports) { ports.remove(port) }
                    }
                    val ping = if (exhaustive) withTimeoutOrNull(budgetMs) { probe() } else probe()
                    if (ping != null) synchronized(passed) { passed.add(name to ping) }
                    ping != null && !exhaustive && !rank
                }
            }
            if (core.exit == AetherExit.PLAIN) race(null)
            else AetherCoreManager.withProbeExit(context, core.exit, "masque-sni-race") { race(it) }
        }
        if (exhaustive) {
            run()
            return passed
        }
        val winner = withTimeoutOrNull(budgetMs) { run() }
        return if (rank) passed.toList() else passed.filter { it.first == winner }
    }

    internal suspend fun <T : Any> firstPassing(candidates: List<T>, test: suspend (T) -> Boolean): T? = coroutineScope {
        val queue = candidates.iterator()
        val count = minOf(MAX_CONCURRENT, candidates.size)
        val results = Channel<T?>(count)
        val probes = List(count) {
            launch {
                while (true) {
                    val candidate = synchronized(queue) { if (queue.hasNext()) queue.next() else null } ?: break
                    val passed = try {
                        test(candidate)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                    if (passed) {
                        results.send(candidate)
                        return@launch
                    }
                }
                results.send(null)
            }
        }
        try {
            repeat(count) { results.receive()?.let { return@coroutineScope it } }
            null
        } finally {
            probes.forEach { it.cancel() }
            results.cancel()
        }
    }
}
