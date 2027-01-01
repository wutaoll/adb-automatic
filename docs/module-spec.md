# Module Specification

Module API version: **1**

A module is a ZIP file ending in `.adbmod`:

```text
sample-device-info.adbmod
|-- manifest.json
|-- scripts/main.sh
|-- payload/             # optional
|-- README.md            # optional
`-- SHA256SUMS           # required when payloads are shipped
```

`manifest.json` and `scripts/main.sh` are required.

## Manifest

```json
{
  "moduleApi": 1,
  "id": "sample-device-info",
  "name": "Sample Device Info",
  "version": "1.0.0",
  "description": "Read basic properties from the target.",
  "entry": "scripts/main.sh",
  "targets": {
    "model": [],
    "buildContains": []
  },
  "runtime": {
    "shell": "posix-sh",
    "autoReconnect": true
  },
  "payload": []
}
```

- `moduleApi`: must be `1`.
- `id`: lowercase letters, digits and hyphens.
- `name`, `version`, `entry`: required.
- `targets.model`: exact `ro.product.model` values; empty means any.
- `targets.buildContains`: substrings for `ro.build.display.id`; empty means any.
- `runtime.autoReconnect`: defaults to `true`.
- `payload`: relative files that must match `SHA256SUMS`.

## Runtime variables

| Variable | Meaning |
| --- | --- |
| `ADB_SERIAL` | Active target ID |
| `MODULE_DIR` | Extracted module directory |
| `PAYLOAD_DIR` | `$MODULE_DIR/payload` |
| `WORK_DIR` | Writable per-run directory |
| `LOG_FILE` | Append-only log path |

## ADB command subset

```sh
adb get-state
adb wait-for-device
adb shell <command...>
adb push <local> <remote>
adb pull <remote> <local>
adb install [-r] [-g] <apk>
adb uninstall <package>
adb reboot
```

`adb shell` returns stdout, stderr and exit code. With `autoReconnect`, the
command layer waits for the target to return before dispatching the next
command. Commands that may already have executed are not blindly retried.

## Minimal entry script

```sh
#!/system/bin/sh
set -eu
adb shell getprop ro.product.model
adb shell getprop ro.build.display.id
```

Use POSIX `sh`/mksh syntax. Avoid bash-only features and GNU-only flags unless a
future module API version explicitly adds another runtime.

