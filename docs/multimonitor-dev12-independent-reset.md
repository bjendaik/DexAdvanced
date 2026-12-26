# Multi Monitor 1.2.1-dev.12 — Independent Reset Display, Automatic Routing & Cleanup

## 1. Baseline & Confirmed Real-Device Finding
- **DEV11 Baseline Commit**: `4550e9b57cb7deabcde101b79f8194f6f6befe75` (`dev/multimonitor-1.2.1`)
- **Device**: Samsung Galaxy S24 Ultra (`SM-S928B`), Android 17 (API 37), One UI platform `180000`, Shizuku UID 2000 (non-root), wired + wireless 1920x1080 DeX + physical USB mouse.
- **Confirmed working in DEV11**: Edge-triggered reset to physical Display 0 while **Phone Pointer is OFF** (Display 0 outside physical pointer topology). Immediate reset at drag start is no longer necessary.
- **Problem addressed in DEV12**: When **Phone Pointer is ON**, Display 0 participates in the physical pointer topology so DEV11 fell back to an external display target, bringing back cursor jitter and boundary instability.

## 2. Protected Baselines (Unchanged)
1. **Original DEV2 Baseline**:
   - Backend: `uinput` (`DexAdvanced Drag Reset`, `vid=6353`, `pid=57005`, `port=dexadvanced-window-drag-reset`)
   - Payload: `{"id":1,"command":"updateTimeBase"}` + `{"id":1,"command":"inject","events":[2,0,1,0,0,0]}`
   - Edge trigger: `2dp` threshold, `0.5dp` minimum approach, `20ms` polling, `0ms` default delay, `100ms` debounce
   - Routing: `ResetTarget.EXTERNAL` (wired preferred, else wireless external; never Display 0 or virtual)
   - Developer/test-only **Force original DEV2 baseline** switch (`setForceDev2Baseline`, stored in `window-drag-reset-policy.json`, default `false`) preserves pure DEV2 regression testing without exposing experimental panels to normal users.
2. **Confirmed DEV11 Display 0 Route**:
   - When Phone Pointer is confirmed OFF and Display 0 is verified outside pointer topology (`local:` uniqueId, independent of Display 0 power state), DEV12 automatically executes the exact DEV11 edge-triggered Display 0 mechanism without creating a virtual display.

## 3. Independent Reset Display Architecture (Phone Pointer ON)
- **Phase A (`IndependentResetDisplayResolver`)**:
  - Dynamically inspects `dumpsys display`, `dumpsys input`, `dumpsys window displays`, and `dumpsys activity displays` at runtime without hardcoding any display IDs (such as 21 or 23).
  - Strictly rejects Display 0, real external wired/wireless displays, foreign/Samsung/system-owned displays, OFF/invalid displays, displays in or unknown to pointer topology, desktop/task displays, and displays lacking an active `DisplayViewport` in `dumpsys input`.
  - Records all discovered candidates and rejection reasons in `PhaseADiscoveredCandidates` inside the diagnostic report.
- **Phase B (`IsolatedResetDisplay` — `"DexAdvanced Reset Display"`)**:
  - Used only when Phone Pointer is ON and Phase A yields no eligible existing display.
  - Creates a minimal `64x64 @ 160dpi` private, non-public, non-mirroring, non-trusted `VirtualDisplay` via `ShellVirtualDisplays.create(...)` backed by a passive `ImageReader` (zero continuous rendering).
  - Independently verifies via `dumpsys input` that:
    1. An active `DisplayViewport` exists for the virtual display ID & uniqueId.
    2. `DexAdvanced Drag Reset` is actually bound to that display (`MouseBindingCheck.matchesDisplay`).
    3. The display is strictly outside the physical pointer topology (`Boolean.FALSE.equals(inTopology)`).
  - Excluded from `MiracastPlatform.screens()`, `MultiMonitorService.pointerDisplays`, `PointerLayout`, and user monitor UI.
  - On any creation or verification failure: releases the virtual display and port association cleanly and falls back safely to the protected DEV2 external route without altering Phone Pointer or disabling Window Drag Assist.

## 4. Lifecycle Safety & Cleanup
- Route selection, virtual display creation/destruction, and `IInputManager` port reassociation are **strictly deferred** whenever a native WM Shell drag is active (`EdgeSnapDiagnostics.hasActiveNativeDrag()`).
- Obsolete DEV3–DEV11 UI clutter removed from `MultiMonitorPage`: visible Legacy Reset Experiment panel, immediate-reset toggle, manual trigger/target chips, experimental delay chips, DEV9 First-Edge Stabilization mode panel, `SamsungDragApiProbe` (deleted), and manual `moveTaskToDesk` transfer tool.
- Published Android string resource IDs are preserved byte-for-byte for module-only OTA compatibility.

## 5. Physical-Device Acceptance Still Required (SM-S928B)
- **Test A (DEV2 Baseline)**: Enable developer-only **Force original DEV2 baseline** -> verify DEV2 behavior unchanged.
- **Test B (DEV11 Preservation)**: Phone Pointer OFF -> confirm `Reset route: Display 0`, slow/fast crossings, repeated crossings, native transfer both directions, resize, snap, zero regressions.
- **Test C (Independent Reset Display)**: Phone Pointer ON -> confirm `Reset route: Independent Display` + `Independent display: Available`, normal pointer movement onto phone, physical pointer cannot enter reset display, at least 20 slow-crossing trials in each direction, 10+ consecutive crossings, return-to-source drop, native transfer both directions, no cursor jitter, no premature `ACTION_CANCEL`.
- **Test D (Lifecycle & Recovery)**: Toggle Phone Pointer ON/OFF, disconnect/reconnect wired & wireless DeX, lock/unlock phone, restart Shizuku/app -> verify clean resource cleanup and DEV2 fallback on any failure.
