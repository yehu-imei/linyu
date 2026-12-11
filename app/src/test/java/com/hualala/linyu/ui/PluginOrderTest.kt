package com.hualala.linyu.ui

import com.hualala.linyu.data.PluginListing
import com.hualala.linyu.data.PluginManifest
import com.hualala.linyu.data.PluginRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginOrderTest {
    @Test
    fun preservesSavedOrderAndAppendsNewPlugins() {
        val first = plugin("first")
        val second = plugin("second")
        val added = plugin("added")
        assertEquals(
            listOf(second, first, added),
            restorePluginOrder(listOf(first, second, added), listOf("second", "removed", "second", "first"))
        )
    }

    @Test
    fun movesByIdentityAndRejectsAnOutdatedPosition() {
        val original = listOf("first", "second", "third")
        val reordered = movePlugin(original, "first", 2)
        assertEquals(listOf("second", "third", "first"), reordered)
        assertEquals(reordered, movePlugin(reordered, "third", -1))
        assertEquals(reordered, movePlugin(reordered, "removed", 1))
    }

    @Test
    fun sortsCatalogUninstalledBeforeInstalledStably() {
        val entries = listOf("a", "b", "c", "d").map { id ->
            PluginListing(plugin(id), "packages/$id-1.0.0.zip", "0".repeat(64))
        }
        val sorted = sortCatalogUninstalledFirst(entries, setOf("a", "c"))
        assertEquals(listOf("b", "d", "a", "c"), sorted.map { it.manifest.id })
    }

    @Test
    fun metadataSyncAllowsSameVersionRenameWithoutPermissionEscalation() {
        val old = PluginManifest(
            id = "ble-ignore-occupied",
            name = "忽略蓝牙占用",
            author = "yehu-imei",
            version = "1.0.0",
            description = "旧说明",
            details = "旧详情",
            versionEpoch = 1,
            apiVersion = 2,
            permissions = listOf("device.ble-ignore-occupied"),
            formatVersion = 2
        )
        val renamed = old.copy(name = "抢占开阀（开发中）", description = "新说明", details = "新详情")
        assertTrue(PluginRepository.canSyncMetadata(old, renamed))
        val merged = PluginRepository.mergeMetadata(old, renamed)
        assertEquals("抢占开阀（开发中）", merged.name)
        assertEquals("新说明", merged.description)
        assertEquals("新详情", merged.details)
        assertEquals(old.version, merged.version)
        assertEquals(old.permissions, merged.permissions)

        assertFalse(PluginRepository.canSyncMetadata(old, old))
        assertFalse(PluginRepository.canSyncMetadata(old, renamed.copy(version = "1.0.1")))
        assertFalse(PluginRepository.canSyncMetadata(old, renamed.copy(permissions = listOf("device.ble-ignore-occupied", "bill.auto-deduct"))))
    }

    private fun plugin(id: String) = PluginManifest(id, id, "LinYu", "1.0.0", "说明")
}
