# DeX Multi Monitor

Use the dev build with Shizuku started through ADB or wireless debugging. Open **Multi Monitor**, run **Find wireless displays** and select a receiver that accepts Miracast. To try connecting while HDMI or DisplayPort is active, turn on **Experimental Dual DeX**. Accept any prompts on the TV and phone. An active Wireless Display session can also be observed after opening it via Samsung's system UI.

If Samsung leaves Wireless Display off while the cable is connected, turn on **Experimental Dual DeX** and choose **Enable Wireless Display and scan**. The shell service saves the previous `wifi_display_on` setting, writes `1` on explicit request and waits up to eight seconds for feature state 3 before scanning. On failure or after the scan window, it restores the setting only when there is no active or connecting Wi-Fi display and no existing scan. If recovery is deferred, use **Restore previous Wireless Display setting** after all Wi-Fi display sessions have ended. The diagnostics include the flag and the firmware response.

## Connection and ownership

DeX Web's Internal Wireless DeX registers an AP-style receiver at `127.0.0.1` and negotiates RTSP/RTP. Commit `680be14` added its wired-display guard to both session start and the ongoing session check. That commit does not record a firmware requirement for the guard. Both checks remain in place for the existing DeX Web transport.

This module uses `DisplayManagerGlobal.startWifiDisplayScan()`, which handles the framework callback registration required for scanning. It reads `WifiDisplayStatus` and submits the discovered Wi-Fi Direct address to Samsung's `SemWifiDisplayConfig.Builder.setP2pConnection()` with `MODE_WIRELESS_DEX`. The system manages Wi-Fi Direct, transport setup, receiver consent and any PIN exchange. AP/infrastructure has a separate IP/port/identity setup. The module does not try the generic `connectWifiDisplay(address)` path on failure because it does not carry the DeX mode.

When connecting from an active scan, the module keeps its scan request registered until the attempt settles so Samsung can coordinate discovery with P2P negotiation. Samsung callback code 6 can come from P2P connection initiation or a group that does not contain the selected receiver. Recent matching controller logs contribute only a numeric reason or a group-mismatch marker to the diagnostic report.

The reference Samsung framework exposes the config and callback APIs under `IDisplayManager` and checks `CONFIGURE_WIFI_DISPLAY`. The app checks the real caller and shell UID before privileged operations. Runtime diagnostics report API presence and actual failures independently. Runtime presence gives no assurance that firmware accepts the operation or keeps DeX running over both transports. [Samsung framework reference](https://github.com/488315/samsung_framework/blob/main/framework/sources/android/hardware/display/SemWifiDisplayConfig.java)

The app records a baseline report in a private atomic journal before asking Samsung to connect. An attempt verifies a Samsung success callback, the active receiver address and one matching new Wi-Fi display. The attempt stops on timeout or loss of a previously present wired display. A global Wireless Display disconnect is available only with a verified, unchanged logical ID and receiver identity. On timeout or ambiguous identity the app leaves cleanup to the system, with no auto-reconnect. Use the cable or Samsung controls to stop the wired DeX session.

Display tuning remains in the existing module with its own RecoveryJournal. Multi Monitor does not write mode, DPI, pacesetter, charging or input settings. Qualcomm timing inspection can still identify a single wired monitor when a Wi-Fi display is also listed. The existing guards for writing a Qualcomm mode, Samsung High Refresh and SurfaceFlinger pacing remain in place where they require an unambiguous topology.

## Verify on a physical device

1. Inspect wired DeX by itself. Collect a baseline report.
2. Unplug and connect a Miracast receiver by itself. Check that the receiver shows the DeX desktop.
3. Repeat with wired DeX active first and dual mode enabled. Record any firmware rejection or wired disappearance.
4. Start wireless first, then plug in wired DeX. Collect a fresh report.
5. Show a different app on each monitor and compare Display IDs, layer stacks and separate task records in `dumpsys activity activities` and `dumpsys window displays`. Distinct Display IDs or stacks alone are insufficient proof of independent desktop composition.
6. Unplug only the wired monitor and observe wireless. Reconnect wired, then disconnect wireless and observe wired.
7. Lock and unlock the phone and check both sessions.
8. Verify actual wired refresh rate, DPI, pointer/keyboard routing, S Pen, charging automation, PhoneMirror and DeX Web individually before and after topology changes.

**Collect diagnostics** includes the most recent baseline and a fresh report, with physical and logical display IDs, layer stacks, desktop and task state, Wi-Fi Display status and API or permission errors. Long sections are capped and marked. **Copy** and **Export TXT** are explicit actions. Dumps may include receiver addresses, running app details and device information.

App launch on a selected display, moving tasks, and dual-display tuning require separate device validation. `ActivityOptions.setLaunchDisplayId()` requests a target display subject to Android placement policy. ActivityTaskManager and WindowContainerTransaction are privileged paths with independent permission and task-ownership checks.


## Arrange the mouse across displays

Open **Arrange DeX displays** once one wired and one Wi-Fi display with different layer stacks are visible. Choose the side of the wireless monitor, adjust the overlap and apply. The panel reads and writes Android's display topology via Shizuku, checks the display identities and verifies the layout readback. If the TV overlaps the phone in the previewed topology, the phone can be placed on the opposite side to make room. The app does not inject pointer events or send input streams between displays.

Firmware must include both external logical displays in its pointer topology and allow managing it from the shell process. API presence or a readback alone does not prove pointer crossing on a particular device. If the firmware omits either display, the panel reports the limitation. With both displays connected, move a physical mouse through the shared segment in both directions and click an app on each display.

Use **Refresh mouse layout** if the pointer stays on one screen even though the arrangement is already correct. The app re-sends the topology to Android using the current logical display sizes. This action does not change the display mode. The diagnostic report includes the pointer topology so it can be compared with the live display sizes.
