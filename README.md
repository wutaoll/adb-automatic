# ADB Automatic

> Modular ADB client and script runner for Android.

Android 上的模块化 ADB 客户端与脚本运行器。

## Status

`0.27.4` includes the USB bulk relay (with non-destructive data-toggle resynchronization),
silent USB permission auto-grant handling across target reboots, persistent RSA key
store, `dadb` session, adb-compatible command dispatcher, foreground session service,
`.adbmod` module manager, and native `adb` shim runtime.

## Design goals

- General-purpose ADB command client
- Device workflows distributed as `.adbmod` modules
- No Termux or host-root dependency
- Recover after target reboot and `adbd` restart
- Structured progress, logs and results

## Documentation

- [`docs/architecture.md`](docs/architecture.md)
- [`docs/module-spec.md`](docs/module-spec.md)
- [`docs/icon-design.md`](docs/icon-design.md)
- [`docs/roadmap.md`](docs/roadmap.md)

Modules: [`wutaoll/adb-automatic-modules`](https://github.com/wutaoll/adb-automatic-modules)

## Build

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
```

## Version

- `versionName`: `0.27.4`
- `versionCode`: `27004`
- Git tag: `v0.27.4`

## License

Apache-2.0. See [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE).

