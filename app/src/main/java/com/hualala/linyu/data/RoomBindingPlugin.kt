package com.hualala.linyu.data

import com.hualala.linyu.model.DeviceInfo
import com.hualala.linyu.utils.PrefsHelper

internal object RoomBindingPlugin {
    @get:Synchronized
    val installed: PluginManifest?
        get() {
            val stored = PrefsHelper.roomBindingManifest
            if (stored == null) {
                val bundled = PluginRepository.bundledCatalog.firstOrNull { it.manifest.id == InstalledPlugins.ROOM_BINDING }
                return bundled?.manifest ?: PrefsHelper.boundRoom.takeIf { it.isNotBlank() }
                    ?.let { PluginRepository.legacyRoomBinding() }
            }
            return stored.takeIf { it.isNotEmpty() }?.let(PluginRepository::readInstalled)
                ?.takeIf { it.id == InstalledPlugins.ROOM_BINDING }
        }

    val isInstalled: Boolean
        get() = installed != null

    @get:Synchronized
    val effectiveRoom: String
        get() = PrefsHelper.boundRoom.takeIf { it.isNotBlank() && isInstalled }.orEmpty()

    fun allows(deviceName: String): Boolean = DeviceInfo.inSameRoom(effectiveRoom, deviceName)

    @Synchronized
    fun setRoom(value: String) {
        if (isInstalled) PrefsHelper.boundRoom = value.trim()
    }

    @Synchronized
    fun install(manifest: PluginManifest): Boolean {
        if (manifest.id != InstalledPlugins.ROOM_BINDING) return false
        val serialized = PluginRepository.serialize(manifest)
        if (PluginRepository.readInstalled(serialized) != manifest) return false
        if (installed?.let { !PluginRepository.isUpdate(it, manifest) } == true) return false
        PrefsHelper.updateRoomBindingManifest(serialized)
        return true
    }

    @Synchronized
    fun syncMetadata(available: PluginManifest): Boolean {
        val current = installed ?: return false
        if (!PluginRepository.canSyncMetadata(current, available)) return false
        val merged = PluginRepository.mergeMetadata(current, available)
        val serialized = PluginRepository.serialize(merged)
        if (PluginRepository.readInstalled(serialized) != merged) return false
        PrefsHelper.updateRoomBindingManifest(serialized)
        return true
    }

    @Synchronized
    fun uninstall(): Boolean {
        PrefsHelper.updateRoomBindingManifest("")
        return true
    }
}
