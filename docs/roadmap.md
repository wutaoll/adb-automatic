# Roadmap

## 0.27.1 - Public scaffold

- Repository, documentation, icon resources and CI pipeline
- Android application shell and USB device scanner
- Module specification v1 and sample module repository

## 0.27.2 - USB ADB relay & module runtime

- [x] USB permission and ADB interface claim
- [x] Loopback USB relay with detach and transfer-failure handling
- [x] Persistent ADB key pair, `dadb` RSA authorization and shell commands
- [x] Host commands: push, pull, install, uninstall, reboot and wait-for-device
- [x] Basic adb-compatible command console
- [x] Foreground service and automatic reconnect after USB re-enumeration
- [x] USB bulk data-toggle desync detection and automatic interface reset recovery
- [x] Push/pull, stderr, exit code, and shell smoke test `.adbmod` verification

## Core client

- Streaming shell output with cancellation
- [x] Foreground service, wake lock and structured logs
- Reusable command snippets, history and export

## Module system

- [x] `.adbmod` import, validation and payload checksum verification
- [x] POSIX sh runtime and native `adb` command shim
- Declarative step runner
- Result summary, export and retry policy

## Later

- Multiple USB targets
- `forward` / `reverse`, streaming logcat and screenshots
- Optional full terminal/PTY mode

