# Module: DeX Web (`:dexweb`)

## Features
- Stream Samsung Wireless DeX or an H.264 virtual display over LAN to Chrome (HTTP + WebSocket, MSE fMP4).
- Receive browser mouse/keyboard input and send it to the target display using `InputManager` through the Shizuku UserService (`ShellDisplay`).
- Transfer files both ways between Chrome and the phone, pairing with a code on the phone.

## Core & Bridge Contracts
- Implement `com.dexadvanced.bridge.ModularFeature` in `com.dexadvanced.lab.dexweb.DexWebFeatureEntry`.
- Register `BridgeRegistry.virtualDisplay` (`VirtualDisplayBridge`) so Display Control can apply resolution/DPI settings to the DeX Web virtual display without direct imports between splits.
- The DeX Web page selects the session mode. Adjust the virtual display in the browser or in Display Control if installed.
- Exclusive resource: `display.virtual.dexweb`.

## Limitations
- Requires Android 14+ (`DexWeb.isSupported`).
- HTTP is unencrypted: use only on a trusted LAN/hotspot.
- Do not use the Wireless Display session concurrently with Multi Monitor.

## Build & Test
- `./gradlew :dexweb:assembleDebug :app:lintDebug`
- Real-device testing requires a Galaxy S24 Ultra + Shizuku; it was not performed during the original port.
