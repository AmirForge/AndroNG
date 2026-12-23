package com.v2ray.ang.core

import android.content.Context
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.ServersCache

// The application installs the same scheduled upload policy for debug and release.
internal interface UploadPolicy {
    suspend fun queuePanelTest(context: Context, selectedGroup: String): Int
    fun automaticUploadsEnabled(): Boolean
    fun setAutomaticUploads(context: Context, enabled: Boolean): Boolean
    fun reconcileAutomaticUploads(context: Context): Boolean
    fun supports(group: String): Boolean
    fun preview(group: String, entries: List<ServersCache>): ServersCache?
    fun resolve(guid: String, original: ProfileItem): ProfileItem
    suspend fun prepare(context: Context, group: String): Boolean
    companion object { @Volatile var current: UploadPolicy? = null }
}
