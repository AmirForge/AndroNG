package com.v2ray.ang.ui.main

internal data class LabRow(val name: String, val samples: List<LabSample>, val attempts: Int, val error: String) {
    val rate = samples.map { it.rate }.sorted().let {
        if (it.isEmpty()) 0.0 else (it[it.lastIndex / 2] + it[it.size / 2]) / 2
    }
    val quality = rate * samples.size / attempts
}
