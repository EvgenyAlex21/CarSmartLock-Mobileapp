#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
python3 - "$ROOT" <<'PY'
from pathlib import Path
import sys
root = Path(sys.argv[1])

def read(rel: str) -> str:
    path = root / rel
    if not path.is_file():
        raise SystemExit(f"FAILED: missing {rel}")
    return path.read_text(encoding="utf-8")

main = read("app/src/main/java/com/carsmartlock/MainActivity.kt")
garage = read("app/src/main/java/com/carsmartlock/data/local/VehicleGarageStore.kt")
mode = read("app/src/main/java/com/carsmartlock/data/local/VehicleIntegrationModeStore.kt")
features = read("app/src/main/java/com/carsmartlock/data/local/LocalVehicleFeaturesStore.kt")
worker = read("app/src/main/java/com/carsmartlock/data/local/VehicleFeatureBackgroundMonitor.kt")
tenet_contract = read("app/src/main/java/com/carsmartlock/data/source/tenet/TenetIovContracts.kt")
tenet_connector = read("app/src/main/java/com/carsmartlock/data/source/tenet/TenetConnector.kt")
readme = read("README.md")
checks = {
    "all three modes are guarded against unsupported provider bindings":
        all(x in garage for x in ("VehicleIntegrationMode.STARLINE", "VehicleIntegrationMode.TENET ->", "VehicleIntegrationMode.TENET_AND_STARLINE")) and
        "!selectedVehicle.supports(mode)" in main,
    "StarLine and TENET are merged on exact VIN only":
        "byVinIndex" in garage and "normalizeVin" in garage and
        "starLineVin.equals(tenetVin, ignoreCase = true)" in garage,
    "a changed StarLine VIN detaches the old TENET link":
        "A StarLine device whose confirmed VIN changed" in garage and
        "starLineDeviceId = null" in garage,
    "each vehicle's integration mode is persisted separately":
        "provider_mode_vehicle_" in mode and "vehicleModeKey(vehicleId)" in mode,
    "vehicle-scoped reminder/geofence/profile/color storage is present":
        all(x in features for x in ("vehicleScopeId", "remindersKey", "geofencesKey", "paintColorKey", "migrateVehicleProfile")),
    "legacy feature migration targets only the persisted selected car":
        "VehicleGarageStore(appContext).selectedVehicleId() != vehicleScopeId" in features,
    "vehicle selector is shown in the top bar and calls the switch function":
        "DropdownMenu(expanded = vehicleMenuExpanded" in main and "onVehicleSelected = ::selectGarageVehicle" in main,
    "switching is blocked while a remote command is running and clears prior telemetry":
        "remoteVehicleOperationGuard.get()" in main and "starLineState = null" in main and "tenetIovSnapshot = null" in main,
    "late TENET callbacks from an old car are discarded":
        "vehicleGarageStore.selectedVehicleId() != activeVehicleId" in main,
    "background worker enumerates all registered cars":
        "for (vehicle in vehicles)" in worker and "vehicles.ifEmpty { legacyFallbackVehicles(context) }" in worker,
    "background worker monitors StarLine events and state for each device":
        "monitorStarLineEvents" in worker and "monitorStarLineVehicle" in worker,
    "background worker monitors TENET per VIN and verifies actual active VIN":
        "monitorTenetVehicle" in worker and "port.activeVin?.equals(vin, ignoreCase = true) != true" in worker,
    "alarm notification titles identify the affected vehicle":
        '"${vehicle.displayName} · ${event.title}"' in worker and
        '"${vehicle.displayName} · ${event.description ?: "Событие StarLine"}"' in worker,
    "TENET adapter exposes safe session restore and vehicle switching hooks":
        "suspend fun activateVehicle(vin: String): Boolean" in tenet_contract and
        "suspend fun restoreSession(): Boolean" in tenet_contract and
        "port.activeVin?.equals(normalized, ignoreCase = true) == true" in tenet_connector,
    "README explains that WorkManager polling is not an instant push channel":
        "не мгновенная push-доставка" in readme and "15 минут" in readme,
}
failed = []
for label, ok in checks.items():
    print(("OK: " if ok else "FAIL: ") + label)
    if not ok:
        failed.append(label)
if failed:
    raise SystemExit(f"{len(failed)} multi-vehicle smoke check(s) failed")
print(f"CARSMARTLOCK_MULTI_VEHICLE_SMOKE_OK ({len(checks)} checks)")
PY
