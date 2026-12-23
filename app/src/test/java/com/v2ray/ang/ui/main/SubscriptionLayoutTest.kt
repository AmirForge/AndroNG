package com.v2ray.ang.ui.main

import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.GroupMapItem
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SubscriptionLayoutTest {
    @Test fun groupedPages() {
        val free = AppConfig.ANDROMEDA_SUBSCRIPTION_ID
        val pro = AppConfig.PRO_SUBSCRIPTION_ID
        val second = "${pro}_2"
        val input = listOf(
            GroupMapItem("", "Default"),
            GroupMapItem("${free}~public~all", "free | all"),
            GroupMapItem(free, "Andromeda"),
            GroupMapItem(pro, "Account"),
            GroupMapItem(second, "Account"),
            GroupMapItem("$second~mobile", "Hamrah"),
            GroupMapItem("$pro~mobile", "Hamrah"),
        )
        val layout = subscriptionLayout(input)
        assertEquals(listOf("", free, pro, second), layout.parents.map { it.id })
        assertEquals(listOf("", free, "${free}~public~all", pro, "$pro~mobile", second, "$second~mobile"),
            layout.pages.map { it.id })
        assertEquals(second, layout.owner["$second~mobile"])
        assertEquals(input.size, layout.pages.size)
        assertEquals(listOf(free, "${free}~public~all"), layout.updateTargets(free))
        assertEquals(listOf(pro, "$pro~mobile"), layout.updateTargets(pro))
        assertEquals(listOf(second, "$second~mobile"), layout.updateTargets(second))
        assertEquals(listOf("$pro~mobile"), layout.updateTargets("$pro~mobile"))
    }

    @Test fun importedPages() {
        val root = GroupMapItem("root", "Free")
        val child = GroupMapItem("child", " free | Hamrah")
        val orphan = GroupMapItem("_andromeda_pro_3~mobile", "free | Hamrah")
        assertEquals(emptyList<GroupMapItem>(), subscriptionLayout(emptyList()).pages)
        assertEquals(listOf(child, orphan), subscriptionLayout(listOf(child, orphan)).parents)
        assertEquals(listOf(root, child), subscriptionLayout(listOf(child, root)).pages)
        assertEquals("root", subscriptionLayout(listOf(child, root)).owner[child.id])
        assertEquals(listOf("root", "child"), subscriptionLayout(listOf(child, root)).updateTargets("root"))
        assertEquals(listOf("root"), subscriptionLayout(listOf(root, root.copy(id = "other"), child)).updateTargets("root"))
        assertEquals(3, subscriptionLayout(listOf(root, root.copy(id = "other"), child)).parents.size)
        assertEquals(2, subscriptionLayout(listOf(root, child.copy(remarks = "Free | "))).parents.size)
        assertEquals(2, subscriptionLayout(listOf(root, orphan)).parents.size)
    }
}
