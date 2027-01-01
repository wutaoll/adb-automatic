# Architecture

ADB Automatic separates the generic ADB engine from device-specific workflows.

## Layers

1. UI: device status, module list, run progress, result and logs.
2. Module manager: imports and validates `.adbmod` packages.
3. Script runtime: executes declarative steps or a POSIX `sh` entry script.
4. ADB command layer: exposes an adb-compatible subset to scripts and console.
5. ADB client: Kotlin `dadb` implementation for auth, shell, sync and reboot.
6. USB relay: owns `UsbDeviceConnection` and exposes a loopback TCP stream.

## Flow

```text
adb shell getprop ro.product.model
        |
        v
AdbCommandDispatcher
        |
        v
DadbAdbClient --loopback TCP--> UsbAdbRelay --USB bulk--> target adbd
```

The interactive console and module scripts share the same dispatcher.

## Reconnect behavior

Target reboot and Magisk live setup can stop `adbd` and re-enumerate USB. The
relay detects detach or transfer failure, closes the loopback session, waits
for the ADB interface and reopens the USB connection.

The script layer exposes `adb wait-for-device`. Commands are not blindly retried
after they may have executed; non-idempotent operations stay under module
control.

## Security boundary

Modules run with the app UID in the Android sandbox and do not gain host root.
Their only elevated capability is sending ADB commands to an authorized target.

