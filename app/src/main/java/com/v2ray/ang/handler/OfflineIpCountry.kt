package com.v2ray.ang.handler

import android.content.Context
import com.maxmind.db.Reader
import com.v2ray.ang.AppConfig
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import java.io.IOException
import java.net.InetAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Resolves exit IPs locally from the bundled DB-IP Lite country database. */
internal object OfflineIpCountry {
    // Android's asset merger unpacks the source .mmdb.gz into this path.
    private const val DATABASE_ASSET = "dbip-country-lite.mmdb"
    private var database: Reader? = null

    suspend fun find(context: Context, ip: String): String? = withContext(Dispatchers.IO) {
        if (!Utils.isPureIpAddress(ip)) return@withContext null
        try {
            val reader = synchronized(OfflineIpCountry) {
                database ?: context.assets.open(DATABASE_ASSET).use { Reader(it) }
                    .also { database = it }
            }
            val record = reader.get(InetAddress.getByName(ip), Map::class.java)
            val country = record?.get("country") as? Map<*, *>
            (country?.get("iso_code") as? String)?.takeIf { it.length == 2 && it.all { c -> c in 'A'..'Z' } }
        } catch (error: IOException) {
            LogUtil.w(AppConfig.TAG, "Offline connection country lookup failed", error)
            null
        }
    }
}
