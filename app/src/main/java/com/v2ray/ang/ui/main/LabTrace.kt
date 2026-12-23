package com.v2ray.ang.ui.main

import java.util.concurrent.atomic.AtomicLong

// One clock for DNS, native setup, HTTP callbacks and teardown. No profile or URL text.
internal class LabTrace(
    private val emit: (String) -> Unit = { android.util.Log.i("UploadLab", it) },
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private companion object { val ids = AtomicLong() }
    private val start = clock()
    private val id = "${start}-${ids.incrementAndGet()}"

    fun event(message: String) = emit("run=$id elapsed_ms=${clock() - start} $message")

    fun route(index: Int, round: Int): (String) -> Unit {
        val since = clock()
        return { message ->
            event("route=$index repeat=$round route_ms=${clock() - since} $message")
        }
    }
}
