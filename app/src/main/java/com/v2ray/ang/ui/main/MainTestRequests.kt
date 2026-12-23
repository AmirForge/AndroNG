package com.v2ray.ang.ui.main

import java.util.UUID

/** Main-thread request ownership; a late reply must not complete a newer test. */
internal class MainTestRequests {
    data class Bulk(val id: String, val groupId: String, val healthOnly: Boolean = false)

    private var current: String? = null

    // The current request whose delay arrived while its IP lookup can still answer.
    private var answered: String? = null
    var bulk: Bulk? = null
        private set
    val isCurrentTestPending: Boolean get() = current != null
    val isTesting: Boolean get() = current != null || bulk != null

    fun beginCurrent(id: String = UUID.randomUUID().toString()): String = id.also {
        current = it
        answered = null
    }

    fun completeCurrent(id: String): Boolean {
        if (id != current) return false
        current = null
        return true
    }

    /**
     * An IP-only reply can arrive before the delay. Only the delay ends the testing state.
     * The IP can also enrich the answered request until it is superseded.
     */
    fun answerCurrent(id: String, delayPending: Boolean = false): Boolean {
        if (delayPending) return id == current
        if (completeCurrent(id)) {
            answered = id
            return true
        }
        return id == answered
    }

    fun invalidateCurrent() {
        current = null
        answered = null
    }

    fun beginBulk(groupId: String, healthOnly: Boolean = false): Bulk = Bulk(UUID.randomUUID().toString(), groupId, healthOnly).also { bulk = it }

    fun completeBulk(id: String): Bulk? {
        val request = bulk?.takeIf { it.id == id } ?: return null
        bulk = null
        return request
    }

    fun cancelBulk() {
        bulk = null
    }
}
