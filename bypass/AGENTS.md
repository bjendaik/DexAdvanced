# Bypass Charging Module (`bypass`)

- Dynamic feature split (`com.android.dynamic-feature`), on-demand, no launcher icon.
- Ports Classic `feature-bypass` (commit `4d8746107f163fc431af7ddc2b6485b7839d454d`).
- Shared Shizuku shell service (`BypassShellService`, `IBypassShell`), `BatteryProtectionLease`, and `BypassRecoveryProvider` reside in Base `:core-shizuku` so recovery survives split removal or process death.
- Shared battery telemetry readers reside in Base `:charging-data` (`DeviceChargingSource`).
- `WiredDisplayState` from Base `:core-shizuku` monitors the wired display independently of Display Control.
- Exclusive resource claim: `power.battery.protection`.
- Functional boundary: controls Samsung Maximum Battery Protection (20-100% threshold) via Shizuku ADB shell; does NOT claim true hardware bypass without device evidence.
