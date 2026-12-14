# DeX Multi Monitor

Use the dev build with Shizuku started through ADB or wireless debugging. Open **Multi Monitor** and select **Search** under **Miracast receivers**. Select **Connect** on the receiver you want to use. Accept any prompts on the TV and phone. You can keep HDMI or DisplayPort connected while starting Miracast.

If Wi-Fi is off, **Search** first turns it on through Shizuku and waits for it to become ready. Wi-Fi stays on after the scan so you can connect to a receiver. If Samsung leaves Wireless Display off, the shell service saves the previous `wifi_display_on` setting, writes `1` when needed and waits up to eight seconds for feature state 3 before scanning. It automatically restores that setting when discovery has ended and Wireless Display is idle. **Restore previous Wireless Display setting** appears if automatic recovery fails and the backup is still available.

## Connection and ownership

DeX Web's Internal Wireless DeX registers an AP-style receiver at `127.0.0.1` and negotiates RTSP/RTP. A wired monitor can stay connected while DeX Web requests a Wireless DeX session. Samsung firmware decides whether the two displays can run together.

This module uses `DisplayManagerGlobal.startWifiDisplayScan()`, which handles the framework callback registration required for scanning. It reads `WifiDisplayStatus` and submits the discovered Wi-Fi Direct address to Samsung's `SemWifiDisplayConfig.Builder.setP2pConnection()` with `MODE_WIRELESS_DEX`. The system manages Wi-Fi Direct, transport setup, receiver consent and any PIN exchange. AP/infrastructure has a separate IP/port/identity setup. The module does not try the generic `connectWifiDisplay(address)` path on failure because it does not carry the DeX mode.

When connecting from an active scan, the module keeps its scan request registered until the attempt settles so Samsung can coordinate discovery with P2P negotiation. Samsung callback code 6 can come from P2P connection initiation or a group that does not contain the selected receiver.

The reference Samsung framework exposes the config and callback APIs under `IDisplayManager` and checks `CONFIGURE_WIFI_DISPLAY`. The app checks the real caller and shell UID before privileged operations. Runtime presence gives no assurance that firmware accepts the operation or keeps DeX running over both transports. [Samsung framework reference](https://github.com/488315/samsung_framework/blob/main/framework/sources/android/hardware/display/SemWifiDisplayConfig.java)

An attempt verifies a Samsung success callback, the active receiver address and one matching new Wi-Fi display. It can report that a previously present wired display disappeared if the connection times out. A global Wireless Display disconnect is available only with a verified, unchanged logical ID and receiver identity. On timeout or ambiguous identity the app leaves cleanup to the system, with no auto-reconnect. Use the cable or Samsung controls to stop the wired DeX session.

Display tuning remains in the existing module with its own RecoveryJournal. Multi Monitor does not write mode, DPI, pacesetter, charging or input settings. Qualcomm timing inspection can still identify a single wired monitor when a Wi-Fi display is also listed. The existing guards for writing a Qualcomm mode, Samsung High Refresh and SurfaceFlinger pacing remain in place where they require an unambiguous topology.

## Verify on a physical device

1. Check that wired DeX works by itself.
2. Unplug and connect a Miracast receiver by itself. Check that the receiver shows the DeX desktop.
3. Repeat with wired DeX active first. Record any firmware rejection or wired disappearance.
4. Start wireless first, then plug in wired DeX. Check whether both displays stay active.
5. Show a different app on each monitor and compare Display IDs, layer stacks and separate task records in `dumpsys activity activities` and `dumpsys window displays`. Distinct Display IDs or stacks alone are insufficient proof of independent desktop composition.
6. Unplug only the wired monitor and observe wireless. Reconnect wired, then disconnect wireless and observe wired.
7. Lock and unlock the phone and check both sessions.
8. Verify actual wired refresh rate, DPI, pointer/keyboard routing, S Pen, charging automation, PhoneMirror and DeX Web individually before and after topology changes.

App launch on a selected display, moving tasks, and dual-display tuning require separate device validation. `ActivityOptions.setLaunchDisplayId()` requests a target display subject to Android placement policy. ActivityTaskManager and WindowContainerTransaction are privileged paths with independent permission and task-ownership checks.


## Arrange the mouse across displays

In **Multi Monitor**, drag any available display tile with the mouse or touch. The layout includes every display Android exposes in its mouse topology. Drop a tile close to a neighboring edge. The app submits the arrangement and refreshes mouse routing on drop, then renders the positions Android reports.

The editor keeps the same primary display and all existing topology members. Android can move other tiles when normalizing the layout to keep displays connected. Displays that share a layer stack or are no longer available are shown as fixed. Connected displays left outside the firmware topology are listed by ID.

Test by dragging one screen to another edge, then crossing the shared edge with a physical mouse. Repeat for a third display if available. The app changes display topology through Shizuku and leaves the physical display mode unchanged.

Multi Monitor refreshes mouse routing after Miracast or Local Wireless DeX connects. It waits briefly for Android to publish the connected display in the mouse topology and verifies the resulting layout.

When Shizuku is ready, the app also updates the mouse layout after displays connect, disconnect or change size. Android manages the phone screen's membership in the mouse layout.

Use **Disconnect** on the receiver's row to end a session started and verified by the app. Once both the verified Miracast session and a wired display are active, the app also disconnects Miracast when it can confirm physical removal of the last wired display. A temporary loss of the logical wired display or an unavailable physical display status leaves the session active. The app confirms the current receiver identity before disconnecting.
