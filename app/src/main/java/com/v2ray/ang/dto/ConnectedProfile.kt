package com.v2ray.ang.dto

import java.io.Serializable

/** Identity of the profile that the daemon has brought online. */
data class ConnectedProfile(
    val guid: String,
    val name: String,
    val groupId: String,
    val supportsRouteRefresh: Boolean,
    val managedProWebSocket: Boolean = false,
) : Serializable
