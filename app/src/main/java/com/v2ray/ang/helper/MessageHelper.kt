package com.v2ray.ang.helper

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.SubscriptionUpdateMessage
import com.v2ray.ang.dto.TestServiceMessage
import com.v2ray.ang.service.CoreTestService
import com.v2ray.ang.service.SubscriptionUpdateService
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Serializable
import kotlin.coroutines.resume

object MessageHelper {
    const val SOAR_COMMAND = "com.v2ray.ang.SOAR_COMMAND"
    const val SOAR_STATE = "com.v2ray.ang.SOAR_STATE"

    internal const val EXTRA_SOAR_PROFILE_ID = "soarProfileId"

    fun startSoar(context: Context, profileId: String? = null) {
        val intent = Intent(context, com.v2ray.ang.service.SoarVpnService::class.java).setAction("connect")
        if (profileId != null) intent.putExtra(EXTRA_SOAR_PROFILE_ID, profileId)
        ContextCompat.startForegroundService(context, intent)
    }

    fun sendSoarCommand(context: Context, command: String) {
        if (command == "stop") {
            // An explicit queued command also reaches a daemon whose onCreate has not yet
            // registered its query receiver, so a stop during cold start cannot be lost.
            ContextCompat.startForegroundService(context,
                Intent(context, com.v2ray.ang.service.SoarVpnService::class.java).setAction("stop"))
            return
        }
        context.sendBroadcast(Intent(SOAR_COMMAND).setPackage(AppConfig.ANG_PACKAGE).putExtra("command", command))
    }

    fun sendSoarState(context: Context, phase: String, resolver: String = "", attempt: Int = 0, total: Int = 0) {
        context.sendBroadcast(Intent(SOAR_STATE).setPackage(AppConfig.ANG_PACKAGE)
            .putExtra("phase", phase).putExtra("resolver", resolver)
            .putExtra("attempt", attempt).putExtra("total", total))
    }
    const val EXTRA_REQUEST_ID = "requestId"

    /**
     * Sends a message to the service.
     *
     * @param ctx The context.
     * @param what The message identifier.
     * @param content The message content.
     */
    fun sendMsg2Service(ctx: Context, what: Int, content: Serializable) {
        sendMsg(ctx, AppConfig.BROADCAST_ACTION_SERVICE, what, content)
    }

    /**
     * Sends an ordered service message and reports whether a daemon receiver handled it.
     * With no running daemon, the initial canceled result reaches [onResult] unchanged.
     */
    internal fun sendMsg2ServiceForResult(
        ctx: Context,
        what: Int,
        content: Serializable,
        onResult: (handled: Boolean) -> Unit,
    ) = sendOrderedServiceMessage(ctx, what, content) { handled, _ -> onResult(handled) }

    internal suspend fun queryAetherActiveEndpoint(ctx: Context, guid: String, sni: Boolean = false): String? =
        withTimeoutOrNull(1_500L) {
            suspendCancellableCoroutine { continuation ->
                val request = if (sni) AppConfig.MSG_AETHER_ACTIVE_SNI else AppConfig.MSG_AETHER_ACTIVE_ENDPOINT
                sendOrderedServiceMessage(ctx, request, guid) { handled, endpoint ->
                    if (continuation.isActive) continuation.resume(endpoint?.takeIf { handled })
                }
            }
        }

    private fun sendOrderedServiceMessage(
        ctx: Context,
        what: Int,
        content: Serializable,
        onResult: (Boolean, String?) -> Unit,
    ) {
        val resultReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                onResult(resultCode == Activity.RESULT_OK, resultData)
            }
        }
        try {
            ctx.sendOrderedBroadcast(
                messageIntent(AppConfig.BROADCAST_ACTION_SERVICE, what, content),
                null,
                resultReceiver,
                null,
                Activity.RESULT_CANCELED,
                null,
                null,
            )
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to send ordered message to service", e)
            onResult(false, null)
        }
    }

    /**
     * Sends a message to the UI.
     *
     * @param ctx The context.
     * @param what The message identifier.
     * @param content The message content.
     */
    fun sendMsg2UI(ctx: Context, what: Int, content: Serializable, requestId: String? = null) {
        sendMsg(ctx, AppConfig.BROADCAST_ACTION_ACTIVITY, what, content, requestId)
    }

    /**
     * Sends a message to the test service.
     *
     * @param ctx The context.
     * @param message The test service message containing key, subscriptionId, and serverGuids.
     */
    fun sendMsg2TestService(ctx: Context, message: TestServiceMessage, requestId: String? = null) {
        try {
            val intent = Intent()
            intent.component = ComponentName(ctx, CoreTestService::class.java)
            intent.putExtra("content", message)
            requestId?.let { intent.putExtra(EXTRA_REQUEST_ID, it) }
            when (message.key) {
                AppConfig.MSG_MEASURE_CONFIG_START -> {
                    ContextCompat.startForegroundService(ctx, intent)
                }

                AppConfig.MSG_MEASURE_CONFIG_CANCEL -> {
                    // Do not wake up service just to cancel; stop only if it is already running.
                    ctx.stopService(intent)
                }

                else -> {
                    ctx.startService(intent)
                }
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to send message to test service", e)
            if (message.key == AppConfig.MSG_MEASURE_CONFIG_START) {
                sendMsg2UI(ctx, AppConfig.MSG_MEASURE_CONFIG_CANCEL, "", requestId)
            }
        }
    }

    /**
     * Sends a message to the subscription service.
     *
     * @param ctx The context.
     * @param message The subscription service message containing key and subId.
     * @return v2meda: whether the system took the message, which a start in the background it refuses is not; no
     * acknowledgement of the service.
     */
    fun sendMsg2SubscriptionService(ctx: Context, message: SubscriptionUpdateMessage): Boolean {
        return try {
            val intent = Intent()
            intent.component = ComponentName(ctx, SubscriptionUpdateService::class.java)
            intent.putExtra("content", message)
            when (message.key) {
                AppConfig.MSG_SUB_UPDATE_START -> {
                    ContextCompat.startForegroundService(ctx, intent)
                }

                AppConfig.MSG_SUB_UPDATE_CANCEL -> {
                    ctx.stopService(intent)
                }

                AppConfig.MSG_SUB_UPDATE_CANCEL_TEST -> {
                    // A broadcast reaches only a running service; a service intent would start one to cancel nothing.
                    sendMsg(ctx, AppConfig.BROADCAST_ACTION_SUBSCRIPTION, message.key, message)
                }

                else -> {
                    ctx.startService(intent)
                }
            }
            true
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to send message to subscription service", e)
            false
        }
    }

    /**
     * Sends a message with the specified action.
     *
     * @param ctx The context.
     * @param action The action string.
     * @param what The message identifier.
     * @param content The message content.
     */
    private fun sendMsg(ctx: Context, action: String, what: Int, content: Serializable, requestId: String? = null) {
        try {
            ctx.sendBroadcast(messageIntent(action, what, content).apply {
                requestId?.let { putExtra(EXTRA_REQUEST_ID, it) }
            })
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to send message with action: $action", e)
        }
    }

    private fun messageIntent(action: String, what: Int, content: Serializable): Intent =
        Intent(action).apply {
            `package` = AppConfig.ANG_PACKAGE
            putExtra("key", what)
            putExtra("content", content)
        }
}
