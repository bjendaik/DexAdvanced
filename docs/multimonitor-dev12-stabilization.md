# Multi Monitor DEV12 Stabilization (`1.2.1-dev.13`) — Display 0-Only & Mutual Exclusion

## Baselines and Version Note

- **DEV11 protected baseline commit:** `4550e9b57cb7deabcde101b79f8194f6f6befe75` (preserved in local branch `backup/dev11-baseline`).
- **Pre-rework superseded DEV12 tag:** `dev12-pre-rework` (`ecc5ea948fbf76e08c4366829662eebd0a4acd93`).
- **Published OTA version:** `1.2.1-dev.13` (`releaseState: "dev"`). Because the earlier superseded independent-display prototype at `ecc5ea9` had already published logical version `1.2.1-dev.12` to `ota-catalog`, `scripts/lab-catalog.py` requires a strictly newer logical version (`1.2.1-dev.13`) to publish directly to Module Center OTA without tampering with catalog history.

## Verified Mechanism Preserved from DEV11

Cross-display window drag assistance runs **exclusively** on the user-verified SM-S928B DEV11 mechanism:

- Backend: `uinput` (`DexAdvanced Drag Reset`, `vid=6353`, `pid=57005`, `port=dexadvanced-window-drag-reset`)
- Reset payload:
  ```json
  {"id":1,"command":"updateTimeBase"}
  {"id":1,"command":"inject","events":[2,0,1,0,0,0]}
  ```
- Trigger: `edge_triggered` (`EdgeTriggerGeometry`: 2dp threshold, 0.5dp minimum approach, 4dp edge-touch tolerance, 24dp rearm hysteresis, 20ms poll, 0ms delay, at most once per gesture)
- Destination: physical `Display 0` (`display0_legacy_phone`, verified `local:` unique ID, outside pointer topology, independent of phone screen power state)

## Mutual Exclusion Policy

| Phone Pointer (`flow_pointer_to_device_screen`) | Cross-display Window Drag Assistance |
| --- | --- |
| `OFF (0)` + Display 0 outside pointer topology | Available (user enables manually; Display 0 edge-triggered reset) |
| `ON (1)` | Automatically disabled & persisted OFF, toggle locked, zero resets |
| `UNKNOWN (-1)` / Display 0 in topology / Display 0 unverified | Suspended (zero resets, no fallback to external or virtual displays) |

- Enabling Phone Pointer disables window drag assistance, persists `enabled: false` in `window-drag-pref.json`, stops new resets immediately, and defers destructive teardown / pointer topology sync if a native WM Shell drag is currently active.
- Disabling Phone Pointer unlocks the toggle in `MultiMonitorPage.kt` and keeps window drag assistance OFF until manually re-enabled.
- Startup migration gives Phone Pointer priority if older config had both enabled, and cleans up obsolete `window-drag-legacy-experiment.json` and `window-drag-reset-policy.json` files.

## Retired Experiments Removed

- DEV2 external-display runtime routing and fallback
- Immediate drag-start reset (`notifyWindowDragStarted` reset path)
- Independent Reset Display Phase A (`IndependentResetDisplayResolver.java`) and Phase B dedicated virtual display (`IsolatedResetDisplay.java`)
- `LegacyResetExperiment.java` and Legacy Reset Experiment UI panel / developer DEV2 override switch
- Experimental reset delays and manual task-transfer execution endpoints
