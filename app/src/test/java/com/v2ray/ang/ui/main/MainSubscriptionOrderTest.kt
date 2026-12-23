package com.v2ray.ang.ui.main

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.dto.entities.SubscriptionItem
import com.v2ray.ang.handler.publicGlobalGroupId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MainSubscriptionOrderTest {
    @Test
    fun `Default precedes the Free family and Pro subscriptions`() {
        val default = AppConfig.DEFAULT_SUBSCRIPTION_ID
        val free = AppConfig.ANDROMEDA_SUBSCRIPTION_ID
        val all = publicGlobalGroupId("shared-decoy222")
        val hamrah = publicGlobalGroupId("shared-hamrah")
        val irancell = publicGlobalGroupId("shared-irancell")
        val pro = AppConfig.PRO_SUBSCRIPTION_ID
        val star = "starred"
        val input = listOf(pro, hamrah, default, irancell, star, all, free)
            .map { SubscriptionCache(it, SubscriptionItem()) }

        assertEquals(listOf(default, free, all, hamrah, irancell, pro, star), orderMainSubscriptions(input, star).map { it.guid })
        assertEquals(emptyList<SubscriptionCache>(), orderMainSubscriptions(emptyList(), star))
    }
}
