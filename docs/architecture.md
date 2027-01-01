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

The interactive console and module scripts share the same dispatcher. The
dispatcher maps parsed adb commands to one `AdbClient` session; `DadbAdbClient`
owns the persistent RSA key pair, loopback relay and lazy `dadb` connection.

## Reconnect behavior

Target reboot or FunctionFS resets can stop `adbd`, desynchronize USB bulk data
toggles, or re-enumerate USB. `LoopbackBulkRelay` validates the initial inbound
ADB packet header and fails fast on a desynchronized toggle so `UsbAdbRelay` can
issue `setInterface` and resynchronize cleanly on retry. On detach or transfer
failure, the relay closes the loopback session, `ReconnectingAdbClient` drops its
`dadb` transport, and `AdbSessionService` tracks re-enumerated `UsbDevice`
instances while `wait-for-device` retries until ready.

The script layer exposes `adb wait-for-device` through a packaged PIE ELF `adb`
shim backed by `AdbCommandServer`. Commands are not blindly retried after they
may have executed; non-idempotent operations stay under module control.

## Security boundary

Modules run with the app UID in the Android sandbox and do not gain host root.
Their only elevated capability is sending ADB commands to an authorized target.

