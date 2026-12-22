package com.carsmartlock.data.local

import android.content.Context
import com.carsmartlock.data.model.VehicleIntegrationMode
import com.carsmartlock.data.source.starline.StarLineDevice
import com.carsmartlock.data.source.tenet.TenetGarageCar
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

data class VehicleGarageItem(
    val id: String,
    val displayName: String,
    val vin: String? = null,
    val registrationPlate: String? = null,
    val starLineDeviceId: String? = null,
    val starLineDeviceName: String? = null,
    val starLineVin: String? = null,
    val tenetVin: String? = null,
    val tenetDescription: String? = null,
    val updatedAtEpochMillis: Long = System.currentTimeMillis()
) {
    val defaultIntegrationMode: VehicleIntegrationMode
        get() = when {
            !starLineDeviceId.isNullOrBlank() && !tenetVin.isNullOrBlank() &&
                !starLineVin.isNullOrBlank() && starLineVin.equals(tenetVin, ignoreCase = true) &&
                !vin.isNullOrBlank() && vin.equals(tenetVin, ignoreCase = true) -> VehicleIntegrationMode.TENET_AND_STARLINE
            !starLineDeviceId.isNullOrBlank() -> VehicleIntegrationMode.STARLINE
            !tenetVin.isNullOrBlank() -> VehicleIntegrationMode.TENET
            else -> VehicleIntegrationMode.STARLINE
        }

    val providerLabel: String
        get() = when (defaultIntegrationMode) {
            VehicleIntegrationMode.STARLINE -> "StarLine"
            VehicleIntegrationMode.TENET -> "TENET"
            VehicleIntegrationMode.TENET_AND_STARLINE -> "StarLine + TENET"
        }

    fun supports(mode: VehicleIntegrationMode): Boolean = when (mode) {
        VehicleIntegrationMode.STARLINE -> !starLineDeviceId.isNullOrBlank()
        VehicleIntegrationMode.TENET -> !tenetVin.isNullOrBlank()
        VehicleIntegrationMode.TENET_AND_STARLINE ->
            !starLineDeviceId.isNullOrBlank() && !tenetVin.isNullOrBlank() &&
                !starLineVin.isNullOrBlank() && starLineVin.equals(tenetVin, ignoreCase = true) &&
                !vin.isNullOrBlank() && vin.equals(tenetVin, ignoreCase = true)
    }
}

class VehicleGarageStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    @Synchronized
    fun readAll(): List<VehicleGarageItem> = readItems()
        .sortedWith(compareByDescending<VehicleGarageItem> { it.updatedAtEpochMillis }.thenBy { it.displayName.lowercase() })

    @Synchronized
    fun selectedVehicleId(): String? = preferences.getString(KEY_SELECTED_ID, null)
        ?.takeIf { id -> readItems().any { it.id == id } }

    @Synchronized
    fun selectVehicle(id: String) {
        require(readItems().any { it.id == id }) { "Автомобиль больше не найден в локальном гараже." }
        preferences.edit().putString(KEY_SELECTED_ID, id).apply()
    }

    @Synchronized
    fun findById(id: String?): VehicleGarageItem? = id?.let { target -> readItems().firstOrNull { it.id == target } }

    @Synchronized
    fun upsertStarLineDevices(devices: List<StarLineDevice>): List<VehicleGarageItem> {
        val current = readItems().toMutableList()
        devices.forEach { device ->
            val normalizedVin = normalizeVin(device.vin)
            var bySourceIndex = current.indexOfFirst { it.starLineDeviceId == device.id }
            if (bySourceIndex >= 0 && normalizedVin != null) {
                val sourceRecord = current[bySourceIndex]
                val knownVin = sourceRecord.starLineVin
                if (!knownVin.isNullOrBlank() && !knownVin.equals(normalizedVin, ignoreCase = true)) {
                    if (!sourceRecord.tenetVin.isNullOrBlank()) {
                        current[bySourceIndex] = sourceRecord.copy(
                            vin = sourceRecord.tenetVin,
                            starLineDeviceId = null,
                            starLineDeviceName = null,
                            starLineVin = null,
                            updatedAtEpochMillis = System.currentTimeMillis()
                        )
                    } else {
                        current.removeAt(bySourceIndex)
                    }
                    bySourceIndex = -1
                }
            }
            val byVinIndex = normalizedVin?.let { vin -> current.indexOfFirst { it.vin.equals(vin, ignoreCase = true) || it.tenetVin.equals(vin, ignoreCase = true) } } ?: -1
            var targetIndex = when {
                bySourceIndex >= 0 -> bySourceIndex
                byVinIndex >= 0 -> byVinIndex
                else -> -1
            }

            if (bySourceIndex >= 0 && byVinIndex >= 0 && bySourceIndex != byVinIndex) {
                val knownStarLineVin = current[bySourceIndex].starLineVin
                val canSafelyJoinByVin = knownStarLineVin.isNullOrBlank() || knownStarLineVin.equals(normalizedVin, ignoreCase = true)
                if (canSafelyJoinByVin) {
                    val keepIndex = chooseMergeTarget(current, bySourceIndex, byVinIndex)
                    val dropIndex = if (keepIndex == bySourceIndex) byVinIndex else bySourceIndex
                    val merged = merge(current[keepIndex], current[dropIndex])
                    val dropId = current[dropIndex].id
                    current[keepIndex] = merged
                    current.removeAt(dropIndex)
                    if (preferences.getString(KEY_SELECTED_ID, null) == dropId) {
                        preferences.edit().putString(KEY_SELECTED_ID, merged.id).apply()
                    }
                    targetIndex = current.indexOfFirst { it.id == merged.id }
                } else {
                    targetIndex = bySourceIndex
                }
            }

            val existing = current.getOrNull(targetIndex)
            val updated = if (existing != null) {
                existing.copy(
                    displayName = existing.displayName.takeIf { it.isNotBlank() } ?: device.name,
                    vin = normalizedVin ?: existing.vin,
                    registrationPlate = device.registrationPlate?.takeIf { it.isNotBlank() } ?: existing.registrationPlate,
                    starLineDeviceId = device.id,
                    starLineDeviceName = device.name,
                    starLineVin = normalizedVin ?: existing.starLineVin,
                    updatedAtEpochMillis = System.currentTimeMillis()
                )
            } else {
                VehicleGarageItem(
                    id = stableId(normalizedVin?.let { "vin:$it" } ?: "starline:${device.id}"),
                    displayName = device.name.ifBlank { "Автомобиль StarLine" },
                    vin = normalizedVin,
                    registrationPlate = device.registrationPlate?.takeIf { it.isNotBlank() },
                    starLineDeviceId = device.id,
                    starLineDeviceName = device.name,
                    starLineVin = normalizedVin
                )
            }
            if (targetIndex >= 0) current[targetIndex] = updated else current += updated
        }
        persist(current)
        ensureSelection(current)
        return readAll()
    }

    @Synchronized
    fun upsertTenetCars(cars: List<TenetGarageCar>): List<VehicleGarageItem> {
        val current = readItems().toMutableList()
        cars.forEach { car ->
            val vin = normalizeVin(car.vin) ?: return@forEach
            val byTenetIndex = current.indexOfFirst { it.tenetVin.equals(vin, ignoreCase = true) }
            val byVinIndex = current.indexOfFirst { it.vin.equals(vin, ignoreCase = true) }
            var targetIndex = if (byTenetIndex >= 0) byTenetIndex else byVinIndex

            if (byTenetIndex >= 0 && byVinIndex >= 0 && byTenetIndex != byVinIndex) {
                val keepIndex = chooseMergeTarget(current, byTenetIndex, byVinIndex)
                val dropIndex = if (keepIndex == byTenetIndex) byVinIndex else byTenetIndex
                val merged = merge(current[keepIndex], current[dropIndex])
                val dropId = current[dropIndex].id
                current[keepIndex] = merged
                current.removeAt(dropIndex)
                if (preferences.getString(KEY_SELECTED_ID, null) == dropId) {
                    preferences.edit().putString(KEY_SELECTED_ID, merged.id).apply()
                }
                targetIndex = current.indexOfFirst { it.id == merged.id }
            }

            val existing = current.getOrNull(targetIndex)
            val updated = if (existing != null) {
                existing.copy(
                    displayName = existing.displayName.takeIf { it.isNotBlank() && !it.equals(existing.starLineDeviceName, true) }
                        ?: car.description.takeIf { it.isNotBlank() }
                        ?: existing.displayName,
                    vin = vin,
                    tenetVin = vin,
                    tenetDescription = car.description,
                    updatedAtEpochMillis = System.currentTimeMillis()
                )
            } else {
                VehicleGarageItem(
                    id = stableId("vin:$vin"),
                    displayName = car.description.ifBlank { "Автомобиль TENET" },
                    vin = vin,
                    tenetVin = vin,
                    tenetDescription = car.description
                )
            }
            if (targetIndex >= 0) current[targetIndex] = updated else current += updated
        }
        persist(current)
        ensureSelection(current)
        return readAll()
    }

    @Synchronized
    fun renameVehicle(id: String, name: String): List<VehicleGarageItem> {
        val normalized = name.trim().take(60)
        require(normalized.isNotBlank()) { "Название автомобиля не может быть пустым." }
        val updated = readItems().map { item ->
            if (item.id == id) item.copy(displayName = normalized, updatedAtEpochMillis = System.currentTimeMillis()) else item
        }
        require(updated.any { it.id == id }) { "Автомобиль не найден." }
        persist(updated)
        return readAll()
    }

    private fun chooseMergeTarget(items: List<VehicleGarageItem>, first: Int, second: Int): Int {
        val selected = preferences.getString(KEY_SELECTED_ID, null)
        val firstItem = items[first]
        val secondItem = items[second]
        return when {
            firstItem.id == selected -> first
            secondItem.id == selected -> second
            !firstItem.starLineDeviceId.isNullOrBlank() && !secondItem.starLineDeviceId.isNullOrBlank() -> first
            !firstItem.tenetVin.isNullOrBlank() -> first
            else -> second
        }
    }

    private fun merge(first: VehicleGarageItem, second: VehicleGarageItem): VehicleGarageItem {
        val preferred = if (first.displayName.isNotBlank()) first else second
        return preferred.copy(
            displayName = preferred.displayName,
            vin = first.vin ?: second.vin,
            registrationPlate = first.registrationPlate ?: second.registrationPlate,
            starLineDeviceId = first.starLineDeviceId ?: second.starLineDeviceId,
            starLineDeviceName = first.starLineDeviceName ?: second.starLineDeviceName,
            starLineVin = first.starLineVin ?: second.starLineVin,
            tenetVin = first.tenetVin ?: second.tenetVin,
            tenetDescription = first.tenetDescription ?: second.tenetDescription,
            updatedAtEpochMillis = maxOf(first.updatedAtEpochMillis, second.updatedAtEpochMillis)
        )
    }

    private fun ensureSelection(items: List<VehicleGarageItem>) {
        val selected = preferences.getString(KEY_SELECTED_ID, null)
        if (selected == null || items.none { it.id == selected }) {
            items.maxByOrNull { it.updatedAtEpochMillis }?.let { preferences.edit().putString(KEY_SELECTED_ID, it.id).apply() }
        }
    }

    private fun readItems(): List<VehicleGarageItem> = runCatching {
        val array = JSONArray(preferences.getString(KEY_ITEMS, "[]") ?: "[]")
        buildList {
            for (index in 0 until array.length()) {
                val json = array.optJSONObject(index) ?: continue
                val id = json.optString("id").takeIf { it.isNotBlank() } ?: continue
                add(
                    VehicleGarageItem(
                        id = id,
                        displayName = json.optString("name", "Автомобиль").ifBlank { "Автомобиль" },
                        vin = json.optString("vin").takeIf { it.isNotBlank() },
                        registrationPlate = json.optString("plate").takeIf { it.isNotBlank() },
                        starLineDeviceId = json.optString("starline_id").takeIf { it.isNotBlank() },
                        starLineDeviceName = json.optString("starline_name").takeIf { it.isNotBlank() },
                        starLineVin = json.optString("starline_vin").takeIf { it.isNotBlank() }
                            ?: json.optString("vin").takeIf { it.isNotBlank() && json.optString("starline_id").isNotBlank() },
                        tenetVin = json.optString("tenet_vin").takeIf { it.isNotBlank() },
                        tenetDescription = json.optString("tenet_description").takeIf { it.isNotBlank() },
                        updatedAtEpochMillis = json.optLong("updated", 0L)
                    )
                )
            }
        }.distinctBy { it.id }
    }.getOrDefault(emptyList())

    private fun persist(items: List<VehicleGarageItem>) {
        val array = JSONArray()
        items.distinctBy { it.id }.forEach { item ->
            array.put(
                JSONObject()
                    .put("id", item.id)
                    .put("name", item.displayName)
                    .put("vin", item.vin)
                    .put("plate", item.registrationPlate)
                    .put("starline_id", item.starLineDeviceId)
                    .put("starline_name", item.starLineDeviceName)
                    .put("starline_vin", item.starLineVin)
                    .put("tenet_vin", item.tenetVin)
                    .put("tenet_description", item.tenetDescription)
                    .put("updated", item.updatedAtEpochMillis)
            )
        }
        preferences.edit().putString(KEY_ITEMS, array.toString()).apply()
    }

    private fun stableId(identity: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        return "vehicle_" + digest.take(12).joinToString("") { "%02x".format(it) }
    }

    private fun normalizeVin(value: String?): String? = value?.trim()?.uppercase()
        ?.takeIf { it.length == 17 && it.all { char -> char in 'A'..'Z' || char in '0'..'9' } && it.none { char -> char in "IOQ" } }

    private companion object {
        const val PREFERENCES = "carsmartlock_vehicle_garage_v1"
        const val KEY_ITEMS = "vehicles"
        const val KEY_SELECTED_ID = "selected_vehicle_id"
    }
}
