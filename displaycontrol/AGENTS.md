# Display Control Module (`displaycontrol`)

- Dynamic feature split (`com.android.dynamic-feature`), on-demand, no launcher icon.
- Ports Classic `feature-display` (commit `4d8746107f163fc431af7ddc2b6485b7839d454d`), including `DisplayUserService`, Qualcomm IDisplayConfig, SurfaceFlinger pacesetter, Samsung High Refresh, Phone/DeX scale & refresh, DDC/CI native `libdexddc.so`, `DisplaySafetyManager`, and `RecoveryJournal`.
- No `BOOT_COMPLETED` receiver: privileged display actions only start on explicit user interaction or active recovery.
- Exclusive resources: `display.external.mode`, `display.external.pacing`, `display.external.brightness`, `display.phone.refresh`, `display.phone.scale`.
- Publishes `CoreServices.DisplayStateSnapshot`. Uses the Base screen-power service directly. `VirtualDisplayBridge` in `:core-bridge` is optional DeX Web integration.
