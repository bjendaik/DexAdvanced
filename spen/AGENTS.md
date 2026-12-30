# S Pen Air Mouse (`:spen`)

- Ports Classic `feature-spen` to the Lab dynamic feature. The Samsung SDK is external to the repository (`LAB_SPEN_SDK_DIR`, or `SPEN_SDK_BASE64` in Lab CI).
- The module owns the S Pen and mouse sessions. Claim `bluetooth.spen` and `input.virtual.mouse` only during a session. Pen-slot monitoring is enabled only through saved configuration or when the user enables it.
- The control page is displayed in the Lab host. The background connection Activity uses the `DUMP` permission and a session token. The UserService verifies the app UID and Shizuku shell before controlling the mouse.
- Run necessary unit tests and build checks through CI. Do not use an emulator/AVD; publish a DEV build for the owner to test connectivity, pointer behavior and automatic session switching on a real Galaxy S24 Ultra according to [AGENTS.md](../AGENTS.md). Do not require USB or ADB from a computer.
