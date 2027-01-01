# Contributing

1. Use JDK 17 and the Android SDK matching `compileSdk`.
2. Run `./gradlew testDebugUnitTest lintDebug assembleDebug`.
3. Keep the core APK generic. Device-specific workflows belong in modules.
4. Do not commit ADB private keys, signing keystores or device secrets.

