package com.v2ray.ang.dto

import java.io.Serializable

data class AetherRouteDiagnostics(
    val operatorName: String? = null,
    val asn: Long? = null,
    val source: Source = Source.UNKNOWN,
    val outcome: Outcome = Outcome.PENDING,
    val verifiedMillis: Long? = null,
) : Serializable {
    enum class Source { UNKNOWN, STORED, NORMAL, FALLBACK }
    enum class Outcome { PENDING, PASSED, FAILED }
}
