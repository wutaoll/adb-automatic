# Roadmap

## 0.27.1 - Public scaffold

- Repository, documentation, icon resources and CI pipeline
- Android application shell and USB device scanner
- Module specification v1 and sample module repository

## Next milestone - USB ADB proof

- USB permission and ADB interface claim
- Loopback USB relay with attach/detach handling
- `dadb` connection, RSA authorization and basic shell command
- Push/pull and reboot/reconnect test module

## Core client

- Streaming shell output and exit codes
- Host commands: push, pull, install, uninstall, reboot, wait-for-device
- Foreground service, wake lock and structured logs
- Command console and reusable command snippets

## Module system

- `.adbmod` import, validation and payload checksum verification
- POSIX sh runtime and `adb` command shim
- Declarative step runner
- Result summary, export and retry policy

## Later

- Multiple USB targets
- `forward` / `reverse`, streaming logcat and screenshots
- Optional full terminal/PTY mode

