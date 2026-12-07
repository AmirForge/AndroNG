package com.v2ray.ang.core

import android.content.Context
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.dto.AetherEndpoint
import com.v2ray.ang.enums.AetherTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Base64

internal enum class AetherRegistrationMode(val value: String) {
    WARP_PLUS("warp_plus"),
    ZERO_TRUST("zero_trust"),
}

internal data class AetherRegistrationReport(
    val accountType: String,
    val ipv4: String,
    val ipv6: String,
)

internal enum class AetherRegistrationFailure {
    TOKEN_FORMAT, TOKEN_EXPIRED, TOKEN_WRONG_TEAM, CORE_START, CORE_OUTDATED,
    TEAM_REGISTRATION, LICENSE_ACTIVATION, MASQUE_ENROLLMENT, WARP_ENABLE, PEER_LOOKUP,
    TIMEOUT, REPORT_MISSING,
}

internal class AetherRegistrationException(val reason: AetherRegistrationFailure) : IOException(reason.name)

internal object AetherRegistrationExperiment {
    private val teamPattern = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

    fun teamName(input: String): String? =
        input.trim().lowercase().takeIf(teamPattern::matches)

    private fun directory(context: Context, mode: AetherRegistrationMode) =
        File(context.noBackupFilesDir, "aether-registration-experiments/${mode.value}")

    private fun testSlot(context: Context, mode: AetherRegistrationMode) =
        File(directory(context, mode), "speed-test")

    fun isTestSlot(context: Context, slot: File?): Boolean =
        BuildConfig.DEBUG && AetherRegistrationMode.entries.any { slot == testSlot(context, it) }

    fun prepareTest(
        context: Context, mode: AetherRegistrationMode, transport: AetherTransport,
    ): Pair<File, List<AetherScanResult>>? {
        check(BuildConfig.DEBUG)
        val directory = directory(context, mode)
        val report = File(directory, "masque.json")
        val key = File(directory, "masque.toml")
        if (!report.isFile || !key.isFile) return null
        val json = JSONObject(report.readText())
        val routes = listOf("ipv4", "ipv6").flatMap { field ->
            json.optString(field).split(',').mapNotNull { address ->
                AetherEndpoint.of(address.trim(), "443")?.let { AetherScanResult(it, transport = transport) }
            }
        }.distinct()
        val slot = testSlot(context, mode)
        check(slot.isDirectory || slot.mkdirs())
        key.copyTo(File(slot, AetherIdentityManager.MASQUE_FILE), overwrite = true)
        return slot to routes
    }

    private fun enrollmentToken(team: String, credential: String): String {
        val token = credential.trim().substringAfter("token=").takeWhile { it != '"' && it != '&' && !it.isWhitespace() }
        val parts = token.split('.')
        val payload = if (parts.size == 3 && parts.all { it.isNotBlank() }) runCatching {
            JSONObject(Base64.getUrlDecoder().decode(parts[1]).toString(Charsets.UTF_8))
        }.getOrNull() else null
        val claims = payload ?: throw AetherRegistrationException(AetherRegistrationFailure.TOKEN_FORMAT)
        val expiration = claims.optLong("exp").takeIf { it > 0 }
            ?: throw AetherRegistrationException(AetherRegistrationFailure.TOKEN_FORMAT)
        if (claims.optString("iss").trimEnd('/') != "https://$team.cloudflareaccess.com") {
            throw AetherRegistrationException(AetherRegistrationFailure.TOKEN_WRONG_TEAM)
        }
        if (expiration <= System.currentTimeMillis() / 1_000L) {
            throw AetherRegistrationException(AetherRegistrationFailure.TOKEN_EXPIRED)
        }
        return token
    }

    private fun failureFrom(line: String): AetherRegistrationFailure? = when {
        line.contains("unknown option") && line.contains("--registration-experiment") -> AetherRegistrationFailure.CORE_OUTDATED
        line.contains("access token has expired") -> AetherRegistrationFailure.TOKEN_EXPIRED
        line.contains("access token is not a jwt") -> AetherRegistrationFailure.TOKEN_FORMAT
        line.contains("team registration:") || line.contains("team registration decode:") ||
            line.contains("no peers in registration response") -> AetherRegistrationFailure.TEAM_REGISTRATION
        line.contains("applying WARP+ license") || line.contains("WARP+ was not enabled") -> AetherRegistrationFailure.LICENSE_ACTIVATION
        line.contains("key enrollment") && line.startsWith("Error:") -> AetherRegistrationFailure.MASQUE_ENROLLMENT
        line.contains("enabling warp") -> AetherRegistrationFailure.WARP_ENABLE
        line.contains("device refresh") -> AetherRegistrationFailure.PEER_LOOKUP
        else -> null
    }

    suspend fun register(
        context: Context,
        mode: AetherRegistrationMode,
        team: String,
        credential: String,
    ): AetherRegistrationReport? = withContext(Dispatchers.IO) {
        check(BuildConfig.DEBUG)
        val token = if (mode == AetherRegistrationMode.ZERO_TRUST) enrollmentToken(team, credential) else credential
        val directory = directory(context, mode)
        check(directory.isDirectory || directory.mkdirs())
        val report = File(directory, "masque.json")
        if (report.exists()) check(report.delete())
        val nativeCore = File(context.applicationInfo.nativeLibraryDir, "libaether.so")
        val builder = ProcessBuilder(nativeCore.absolutePath, "--registration-experiment", mode.value)
            .directory(directory)
            .redirectErrorStream(true)
            .apply {
                environment()["HOME"] = directory.absolutePath
                environment()["TMPDIR"] = context.cacheDir.absolutePath
                environment()["AETHER_CONFIG"] = File(directory, "masque.toml").absolutePath
                environment()[AetherCoreManager.OWNER_ENV] = android.os.Process.myPid().toString()
                AetherCoreManager.certificateDirectories(File::isDirectory)?.let {
                    environment()[AetherCoreManager.CERT_DIR_ENV] = it
                }
                when (mode) {
                    AetherRegistrationMode.WARP_PLUS -> environment()["AETHER_EXPERIMENT_LICENSE"] = credential
                    AetherRegistrationMode.ZERO_TRUST -> {
                        environment()["AETHER_TEAM"] = team
                        environment()["AETHER_ACCESS_TOKEN"] = token
                    }
                }
            }
        val process = try {
            builder.start()
        } catch (_: IOException) {
            throw AetherRegistrationException(AetherRegistrationFailure.CORE_START)
        }
        coroutineScope {
            // Only keep known reason codes. Output may include server-provided text.
            val failure = async(Dispatchers.IO) {
                var reason: AetherRegistrationFailure? = null
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line -> failureFrom(line)?.let { reason = it } }
                }
                reason
            }
            try {
                withTimeoutOrNull(120_000L) {
                    while (process.isAlive) delay(100)
                    if (process.exitValue() != 0 || !report.isFile) {
                        throw AetherRegistrationException(
                            failure.await() ?: AetherRegistrationFailure.REPORT_MISSING,
                        )
                    }
                    val json = JSONObject(report.readText())
                    AetherRegistrationReport(
                        accountType = json.optString("account_type"),
                        ipv4 = if (json.isNull("ipv4")) "" else json.optString("ipv4"),
                        ipv6 = if (json.isNull("ipv6")) "" else json.optString("ipv6"),
                    )
                } ?: throw AetherRegistrationException(AetherRegistrationFailure.TIMEOUT)
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }
    }
}
