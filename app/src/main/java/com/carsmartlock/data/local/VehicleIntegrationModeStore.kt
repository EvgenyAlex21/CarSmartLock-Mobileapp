package com.carsmartlock.data.local

import android.content.Context
import com.carsmartlock.data.model.VehicleIntegrationMode
import java.security.MessageDigest

class VehicleIntegrationModeStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun read(): VehicleIntegrationMode = readMode(KEY_MODE) ?: DEFAULT_MODE

    fun read(vehicleId: String?, fallback: VehicleIntegrationMode = read()): VehicleIntegrationMode {
        if (vehicleId.isNullOrBlank()) return read()
        val vehicleMode = readMode(vehicleModeKey(vehicleId))
        if (vehicleMode != null) return vehicleMode
        val legacyMode = readMode(KEY_MODE)
        return legacyMode?.takeIf { it == fallback } ?: fallback
    }

    fun save(mode: VehicleIntegrationMode) {
        preferences.edit().putString(KEY_MODE, mode.name).apply()
    }

    fun save(vehicleId: String?, mode: VehicleIntegrationMode) {
        if (vehicleId.isNullOrBlank()) {
            save(mode)
        } else {
            preferences.edit().putString(vehicleModeKey(vehicleId), mode.name).apply()
        }
    }

    private fun readMode(key: String): VehicleIntegrationMode? = runCatching {
        preferences.getString(key, null)?.let(VehicleIntegrationMode::valueOf)
    }.getOrNull()

    private fun vehicleModeKey(vehicleId: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(vehicleId.toByteArray(Charsets.UTF_8))
        val suffix = digest.take(12).joinToString("") { "%02x".format(it) }
        return "provider_mode_vehicle_$suffix"
    }

    private companion object {
        const val PREFERENCES = "carsmartlock.vehicle.integration"
        const val KEY_MODE = "provider_mode"
        val DEFAULT_MODE = VehicleIntegrationMode.STARLINE
    }
}
