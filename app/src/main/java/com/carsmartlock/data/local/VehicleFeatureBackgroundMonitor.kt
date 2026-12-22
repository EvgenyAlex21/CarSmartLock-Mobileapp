package com.carsmartlock.data.local

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.carsmartlock.data.history.StarLineHistoryDiff
import com.carsmartlock.data.history.TenetIovHistoryDiff
import com.carsmartlock.data.history.VehicleHistoryEvent
import com.carsmartlock.data.history.VehicleHistoryStore
import com.carsmartlock.data.model.VehicleIntegrationMode
import com.carsmartlock.data.model.VehicleSource
import com.carsmartlock.data.source.starline.StarLineHttpApiClient
import com.carsmartlock.data.source.starline.StarLineState
import com.carsmartlock.data.source.tenet.TenetIovSdkProviderLoader
import com.carsmartlock.data.source.tenet.TenetIovVehicleState
import com.carsmartlock.security.AndroidSecretVault
import java.time.Instant
import java.util.concurrent.TimeUnit
import org.json.JSONObject

object VehicleFeatureBackgroundMonitor {
    private const val UNIQUE_WORK_NAME = "carsmartlock_vehicle_feature_monitor"
    private const val TELEMETRY_INTERVAL_MINUTES = 15L
    private const val DATE_ONLY_INTERVAL_HOURS = 12L

    private fun legacyFallbackVehicles(context: Context): List<VehicleGarageItem> {
        val integrationMode = VehicleIntegrationModeStore(context).read()
        val deviceId = StarLineHttpApiClient(AndroidSecretVault(context)).savedDeviceId()
        return if (!deviceId.isNullOrBlank() && integrationMode.includes(VehicleSource.STARLINE)) {
            listOf(VehicleGarageItem(id = "legacy_$deviceId", displayName = "Автомобиль StarLine", starLineDeviceId = deviceId))
        } else emptyList()
    }

    private fun vehicleFeatureStore(context: Context, vehicle: VehicleGarageItem): LocalVehicleFeaturesStore =
        if (vehicle.id.startsWith("legacy_")) LocalVehicleFeaturesStore(context)
        else LocalVehicleFeaturesStore(context, vehicle.id)

    fun schedule(
        context: Context,
        vehicles: List<VehicleGarageItem>,
        currentVehicleReminders: List<VehicleReminder> = emptyList()
    ) {
        val modeStore = VehicleIntegrationModeStore(context)
        val monitoredVehicles = vehicles.ifEmpty { legacyFallbackVehicles(context) }
        val hasVehicleTelemetry = monitoredVehicles.any { vehicle ->
            val mode = modeStore.read(vehicle.id, vehicle.defaultIntegrationMode)
                .takeIf(vehicle::supports) ?: vehicle.defaultIntegrationMode
            (mode.includes(VehicleSource.STARLINE) && !vehicle.starLineDeviceId.isNullOrBlank()) ||
                (mode.includes(VehicleSource.TENET) && !vehicle.tenetVin.isNullOrBlank())
        }
        val hasDateReminders = currentVehicleReminders.any { !it.archived && !it.notified } ||
            monitoredVehicles.any { vehicle ->
                vehicleFeatureStore(context, vehicle).reminders().any { !it.archived && !it.notified }
            }
        if (!hasVehicleTelemetry && !hasDateReminders) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
            return
        }

        val interval = if (hasVehicleTelemetry) TELEMETRY_INTERVAL_MINUTES else TimeUnit.HOURS.toMinutes(DATE_ONLY_INTERVAL_HOURS)
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (hasVehicleTelemetry) NetworkType.CONNECTED else NetworkType.NOT_REQUIRED)
            .build()
        val request = PeriodicWorkRequestBuilder<VehicleFeatureMonitorWorker>(interval, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .addTag(UNIQUE_WORK_NAME)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            UNIQUE_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
    }
}

class VehicleFeatureMonitorWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        val historyStore = VehicleHistoryStore(context)
        val garageStore = VehicleGarageStore(context)
        val modeStore = VehicleIntegrationModeStore(context)
        val vehicles = garageStore.readAll().ifEmpty { legacyFallbackVehicles(context) }

        if (vehicles.isEmpty()) {
            processReminders(LocalVehicleFeaturesStore(context), historyStore, null, null, "Автомобиль")
            return Result.success()
        }

        val vault = AndroidSecretVault(context)
        val starLineApi = StarLineHttpApiClient(vault)
        val starLineReady = runCatching { starLineApi.restoreSession() }.getOrDefault(false)
        val tenetConsentGranted = runCatching {
            vault.get("tenet_iov_data_consent_v1")?.startsWith("accepted_v1:") == true
        }.getOrDefault(false)
        val tenetPort = if (tenetConsentGranted) {
            runCatching { TenetIovSdkProviderLoader.discover(context).port }
                .getOrNull()
                ?.takeIf { port -> runCatching { port.restoreSession() }.getOrDefault(false) }
        } else null

        for (vehicle in vehicles) {
            if (isStopped) return Result.success()
            val mode = modeStore.read(vehicle.id, vehicle.defaultIntegrationMode)
                .takeIf(vehicle::supports) ?: vehicle.defaultIntegrationMode
            val featureStore = vehicleFeatureStore(context, vehicle)

            processReminders(featureStore, historyStore, null, null, vehicle.displayName)

            if (mode.includes(VehicleSource.STARLINE) && starLineReady && !vehicle.starLineDeviceId.isNullOrBlank()) {
                try {
                    monitorStarLineEvents(context, starLineApi, vehicle, featureStore, historyStore)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
                try {
                    monitorStarLineVehicle(
                        context = context,
                        api = starLineApi,
                        vehicle = vehicle,
                        featureStore = featureStore,
                        historyStore = historyStore
                    )
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
            }

            if (mode.includes(VehicleSource.TENET) && tenetPort != null && !vehicle.tenetVin.isNullOrBlank()) {
                try {
                    monitorTenetVehicle(
                        context = context,
                        port = tenetPort,
                        vehicle = vehicle,
                        featureStore = featureStore,
                        historyStore = historyStore
                    )
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
            }
        }

        runCatching { tenetPort?.removeAllStateListeners() }
        return Result.success()
    }

    private suspend fun monitorStarLineEvents(
        context: Context,
        api: StarLineHttpApiClient,
        vehicle: VehicleGarageItem,
        featureStore: LocalVehicleFeaturesStore,
        historyStore: VehicleHistoryStore
    ) {
        val deviceId = vehicle.starLineDeviceId ?: return
        val preferences = context.getSharedPreferences("carsmartlock_bg_state_v2", Context.MODE_PRIVATE)
        val now = Instant.now().epochSecond
        val progressKey = "last_event_sync_$deviceId"
        val lastProcessedAt = preferences.getLong(progressKey, 0L)
        val from = if (lastProcessedAt > 0L) (lastProcessedAt - 90L).coerceAtLeast(1L) else (now - 600L).coerceAtLeast(1L)
        val events = api.loadEvents(deviceId, from, now)
        val newEvents = events
            .filter { it.occurredAtEpochSeconds > lastProcessedAt }
            .sortedBy { it.occurredAtEpochSeconds }
        if (newEvents.isNotEmpty()) {
            val mapped = newEvents.map { event ->
                val group = event.groupId?.toString() ?: "?"
                val type = event.type?.toString() ?: "?"
                VehicleHistoryEvent(
                    id = "starline-cloud-$deviceId-${event.occurredAtEpochSeconds}-$group-$type",
                    occurredAtEpochSeconds = event.occurredAtEpochSeconds,
                    source = "CarSmartLock · StarLine",
                    title = "${vehicle.displayName} · ${event.description ?: "Событие StarLine"}",
                    detail = "Код события: группа $group · тип $type"
                )
            }
            historyStore.append(mapped)
            mapped.forEach { event ->
                val category = notificationCategory(event) ?: return@forEach
                LocalVehicleNotificationManager.notify(
                    context,
                    featureStore,
                    category,
                    (event.id + event.occurredAtEpochSeconds).hashCode(),
                    event.title,
                    event.detail
                )
            }
        }
        val highWaterMark = events.maxOfOrNull { it.occurredAtEpochSeconds } ?: now
        preferences.edit().putLong(progressKey, maxOf(lastProcessedAt, highWaterMark)).apply()
    }

    private suspend fun monitorStarLineVehicle(
        context: Context,
        api: StarLineHttpApiClient,
        vehicle: VehicleGarageItem,
        featureStore: LocalVehicleFeaturesStore,
        historyStore: VehicleHistoryStore
    ) {
        val deviceId = vehicle.starLineDeviceId ?: return
        val state = api.loadState(deviceId, forceFresh = true)
        val statePreferences = context.getSharedPreferences("carsmartlock_bg_state_v2", Context.MODE_PRIVATE)
        val previous = statePreferences.getString("last_state_$deviceId", null)?.let(::decodeStarLineState)
        val events = StarLineHistoryDiff.between(
            previous = previous,
            current = state,
            sourceLabel = "CarSmartLock · StarLine"
        )
        if (events.isNotEmpty()) {
            historyStore.append(events.map { it.copy(title = "${vehicle.displayName} · ${it.title}") })
            events.forEach { event ->
                val category = notificationCategory(event) ?: return@forEach
                LocalVehicleNotificationManager.notify(
                    context,
                    featureStore,
                    category,
                    "${vehicle.id}:${event.id}:${event.occurredAtEpochSeconds}".hashCode(),
                    "${vehicle.displayName} · ${event.title}",
                    event.detail.ifBlank { event.source }
                )
            }
        }
        statePreferences.edit().putString("last_state_$deviceId", encodeStarLineState(state)).apply()

        processReminders(featureStore, historyStore, state.mileageKm, state.motorHours, vehicle.displayName)
        val latitude = state.latitude
        val longitude = state.longitude
        val positionAt = state.positionUpdatedAtEpochSeconds
        if (latitude != null && longitude != null && positionAt != null) {
            val transitions = featureStore.evaluateGeofences(latitude, longitude, positionAt)
            transitions.forEach { transition ->
                val action = if (transition.entered) "Вход" else "Выход"
                val title = "$action: ${transition.geofenceName}"
                historyStore.append(
                    listOf(
                        VehicleHistoryEvent(
                            id = "geofence-${vehicle.id}-${transition.geofenceId}-${transition.positionAtEpochSeconds}-${transition.entered}",
                            occurredAtEpochSeconds = transition.positionAtEpochSeconds,
                            source = "CarSmartLock",
                            title = "${vehicle.displayName} · $title",
                            detail = "Переход определён по новой GPS-точке StarLine."
                        )
                    )
                )
                if (transition.shouldNotify) {
                    LocalVehicleNotificationManager.notify(
                        context,
                        featureStore,
                        LocalNotificationCategory.GEOFENCES,
                        "${vehicle.id}:${transition.geofenceId}:${transition.positionAtEpochSeconds}:${transition.entered}".hashCode(),
                        "${vehicle.displayName} · Геозона",
                        title
                    )
                }
            }
        }
    }

    private suspend fun monitorTenetVehicle(
        context: Context,
        port: com.carsmartlock.data.source.tenet.TenetIovSdkPort,
        vehicle: VehicleGarageItem,
        featureStore: LocalVehicleFeaturesStore,
        historyStore: VehicleHistoryStore
    ) {
        val vin = vehicle.tenetVin ?: return
        if (!port.isInitialized) return
        val alreadyActive = port.activeVin?.equals(vin, ignoreCase = true) == true
        val activated = alreadyActive || runCatching { port.activateVehicle(vin) }.getOrDefault(false)
        if (!activated || !port.isInitialized || port.activeVin?.equals(vin, ignoreCase = true) != true) return

        val current = port.getVehicleState()
        if (current.vin?.equals(vin, ignoreCase = true) != true) return
        val preferences = context.getSharedPreferences("carsmartlock_bg_state_v2", Context.MODE_PRIVATE)
        val previous = preferences.getString("last_tenet_state_$vin", null)?.let { decodeTenetState(it, vin) }
        val events = TenetIovHistoryDiff.between(previous, current, "CarSmartLock · TENET")
        if (events.isNotEmpty()) {
            historyStore.append(events.map { it.copy(title = "${vehicle.displayName} · ${it.title}") })
            events.forEach { event ->
                val category = notificationCategory(event) ?: return@forEach
                LocalVehicleNotificationManager.notify(
                    context,
                    featureStore,
                    category,
                    "${vehicle.id}:${event.id}:${event.occurredAtEpochSeconds}".hashCode(),
                    "${vehicle.displayName} · ${event.title}",
                    event.detail
                )
            }
        }
        preferences.edit().putString("last_tenet_state_$vin", encodeTenetState(current)).apply()
        processReminders(featureStore, historyStore, current.mileageRaw, null, vehicle.displayName)
        val latitude = current.lat
        val longitude = current.lon
        if (latitude != null && longitude != null) {
            featureStore.evaluateGeofences(latitude, longitude, current.observedAt.epochSecond).forEach { transition ->
                val action = if (transition.entered) "Вход" else "Выход"
                historyStore.append(
                    listOf(
                        VehicleHistoryEvent(
                            id = "geofence-${vehicle.id}-${transition.geofenceId}-${transition.positionAtEpochSeconds}-${transition.entered}",
                            occurredAtEpochSeconds = transition.positionAtEpochSeconds,
                            source = "CarSmartLock",
                            title = "${vehicle.displayName} · $action: ${transition.geofenceName}",
                            detail = "Переход определён по новой GPS-точке TENET IOV."
                        )
                    )
                )
                if (transition.shouldNotify) {
                    LocalVehicleNotificationManager.notify(
                        context,
                        featureStore,
                        LocalNotificationCategory.GEOFENCES,
                        "${vehicle.id}:${transition.geofenceId}:${transition.positionAtEpochSeconds}:${transition.entered}".hashCode(),
                        "${vehicle.displayName} · Геозона",
                        "$action: ${transition.geofenceName}"
                    )
                }
            }
        }
    }

    private fun processReminders(
        store: LocalVehicleFeaturesStore,
        historyStore: VehicleHistoryStore,
        mileageKm: Double?,
        motorHours: Double?,
        vehicleName: String
    ) {
        val now = Instant.now().epochSecond
        val active = store.reminders().filterNot { it.archived }
        active.forEach { reminder ->
            val category = if (reminder.metric == ReminderMetric.DATE) {
                LocalNotificationCategory.REMINDERS
            } else {
                LocalNotificationCategory.SMART_REMINDERS
            }
            if (!reminder.notified && !reminder.earlyNotified &&
                !store.isReminderDue(reminder, mileageKm, motorHours) &&
                store.isReminderEarly(reminder, mileageKm, motorHours)
            ) {
                historyStore.append(
                    listOf(
                        VehicleHistoryEvent(
                            id = "local-reminder-early-${reminder.id}",
                            occurredAtEpochSeconds = now,
                            source = "CarSmartLock",
                            title = "$vehicleName · Скоро срок: ${reminder.title}",
                            detail = "Досрочное предупреждение для порога ${reminder.target}."
                        )
                    )
                )
                val delivered = LocalVehicleNotificationManager.notify(
                    applicationContext,
                    store,
                    category,
                    "early-${reminder.id}".hashCode(),
                    "$vehicleName · Скоро срок обслуживания",
                    reminder.title
                )
                if (!store.notificationEnabled(category) || delivered) store.markReminderEarlyNotified(reminder.id)
            }

            if (!reminder.notified && store.isReminderDue(reminder, mileageKm, motorHours)) {
                val detail = when (reminder.metric) {
                    ReminderMetric.DATE -> "Наступила дата ${reminder.target}."
                    ReminderMetric.MILEAGE -> "Достигнут порог пробега ${reminder.target} км."
                    ReminderMetric.MOTOR_HOURS -> "Достигнут порог моточасов ${reminder.target}."
                }
                historyStore.append(
                    listOf(
                        VehicleHistoryEvent(
                            id = "local-reminder-${reminder.id}",
                            occurredAtEpochSeconds = now,
                            source = "CarSmartLock",
                            title = "$vehicleName · Срок напоминания: ${reminder.title}",
                            detail = detail
                        )
                    )
                )
                val delivered = LocalVehicleNotificationManager.notify(
                    applicationContext,
                    store,
                    category,
                    reminder.id.hashCode(),
                    "$vehicleName · Напоминание автомобиля",
                    reminder.title
                )
                if (!store.notificationEnabled(category) || delivered) store.markReminderNotified(reminder.id)
            }
        }
    }

    private fun notificationCategory(event: VehicleHistoryEvent): LocalNotificationCategory? {
        val text = "${event.title} ${event.detail}".lowercase()
        return when {
            listOf("тревог", "удар", "наклон", "паник", "взлом", "проник", "tpms", "давлен", "антиограб", "low battery", "alarm", "предупрежден", "сирен").any(text::contains) -> LocalNotificationCategory.ALARM
            "охран" in text && listOf("включ", "постав").any(text::contains) -> LocalNotificationCategory.ARM
            ("охран" in text || "disarm" in text || "снят" in text) && listOf("выключ", "снят").any(text::contains) -> LocalNotificationCategory.DISARM
            "двигател" in text || "автозапуск" in text -> if (listOf("не работа", "останов", "выключ", "не актив").any(text::contains)) LocalNotificationCategory.ENGINE_OFF else LocalNotificationCategory.ENGINE_START
            listOf("двер", "капот", "багаж", "замок", "кузов", "зажиган").any(text::contains) -> LocalNotificationCategory.GENERAL
            else -> null
        }
    }

    private fun vehicleFeatureStore(context: Context, vehicle: VehicleGarageItem): LocalVehicleFeaturesStore =
        if (vehicle.id.startsWith("legacy_")) LocalVehicleFeaturesStore(context)
        else LocalVehicleFeaturesStore(context, vehicle.id)

    private fun legacyFallbackVehicles(context: Context): List<VehicleGarageItem> {
        val integrationMode = VehicleIntegrationModeStore(context).read()
        val deviceId = AndroidSecretVault(context).let { StarLineHttpApiClient(it).savedDeviceId() }
        return if (!deviceId.isNullOrBlank() && integrationMode.includes(VehicleSource.STARLINE)) {
            listOf(
                VehicleGarageItem(
                    id = "legacy_$deviceId",
                    displayName = "Автомобиль StarLine",
                    starLineDeviceId = deviceId
                )
            )
        } else emptyList()
    }

    private fun encodeStarLineState(state: StarLineState): String = listOf(
        state.isArmed, state.alarmTriggered, state.engineRunning, state.ignitionOn,
        state.remoteStartActive, state.anyDoorOpen, state.driverDoorOpen,
        state.frontPassengerDoorOpen, state.rearLeftDoorOpen, state.rearRightDoorOpen,
        state.hoodOpen, state.trunkOpen, state.hijackMode,
        state.systemExtraState?.lowVoltageWarning
    ).joinToString("|") { it?.toString() ?: "null" }

    private fun decodeStarLineState(raw: String): StarLineState? {
        val parts = raw.split("|")
        if (parts.size < 14) return null
        fun bool(index: Int): Boolean? = when (parts.getOrNull(index)) {
            "true" -> true
            "false" -> false
            else -> null
        }
        return StarLineState(
            isArmed = bool(0), alarmTriggered = bool(1), engineRunning = bool(2), ignitionOn = bool(3),
            remoteStartActive = bool(4), anyDoorOpen = bool(5), driverDoorOpen = bool(6),
            frontPassengerDoorOpen = bool(7), rearLeftDoorOpen = bool(8), rearRightDoorOpen = bool(9),
            hoodOpen = bool(10), trunkOpen = bool(11), hijackMode = bool(12),
            systemExtraState = bool(13)?.let { com.carsmartlock.data.source.starline.StarLineSystemExtraState(lowVoltageWarning = it) },
            isCachedResponse = false
        )
    }

    private fun encodeTenetState(state: TenetIovVehicleState): String = JSONObject()
        .put("observed", state.observedAt.epochSecond)
        .put("engine", state.engineState ?: JSONObject.NULL)
        .put("anti_theft", state.antiTheftMode ?: JSONObject.NULL)
        .put("alarm", state.alarm ?: JSONObject.NULL)
        .put("doors_unlocked", state.doorsUnlocked ?: JSONObject.NULL)
        .put("front_left", state.frontLeftDoorOpen ?: JSONObject.NULL)
        .put("front_right", state.frontRightDoorOpen ?: JSONObject.NULL)
        .put("rear_left", state.rearLeftDoorOpen ?: JSONObject.NULL)
        .put("rear_right", state.rearRightDoorOpen ?: JSONObject.NULL)
        .put("hood", state.hoodOpen ?: JSONObject.NULL)
        .put("trunk", state.trunkDoorOpen ?: JSONObject.NULL)
        .put("tpms_fl", state.leftFrontTireAlarm ?: JSONObject.NULL)
        .put("tpms_fr", state.rightFrontTireAlarm ?: JSONObject.NULL)
        .put("tpms_rl", state.leftRearTireAlarm ?: JSONObject.NULL)
        .put("tpms_rr", state.rightRearTireAlarm ?: JSONObject.NULL)
        .toString()

    private fun decodeTenetState(raw: String, vin: String): TenetIovVehicleState? = runCatching {
        val json = JSONObject(raw)
        fun bool(key: String): Boolean? = if (json.isNull(key) || !json.has(key)) null else json.optBoolean(key)
        TenetIovVehicleState(
            vin = vin,
            observedAt = Instant.ofEpochSecond(json.optLong("observed", 0L)),
            engineState = bool("engine"),
            antiTheftMode = bool("anti_theft"),
            alarm = bool("alarm"),
            doorsUnlocked = bool("doors_unlocked"),
            frontLeftDoorOpen = bool("front_left"),
            frontRightDoorOpen = bool("front_right"),
            rearLeftDoorOpen = bool("rear_left"),
            rearRightDoorOpen = bool("rear_right"),
            hoodOpen = bool("hood"),
            trunkDoorOpen = bool("trunk"),
            leftFrontTireAlarm = bool("tpms_fl"),
            rightFrontTireAlarm = bool("tpms_fr"),
            leftRearTireAlarm = bool("tpms_rl"),
            rightRearTireAlarm = bool("tpms_rr")
        )
    }.getOrNull()
}
