# USB ADB 临时 Root 模块化进度记录

- 更新时间：2027-01-01
- 仓库：`D:\AI_Workspace\adb-automatic`
- 分支：`main`
- 当前状态：USB ADB 首包缺失问题已定位并修复；主机 App 握手、控制台命令、无害 `.adbmod` 模块的 `get-state`/`wait-for-device`/`shell`(stdout/stderr/exit code)/`push`/`pull` 已在真机全部验证通过，临时调试文件已清理，单元测试/构建/Lint 全部通过。

## 任务目标

修复并封装 App 的 USB ADB 链路，使 App 可以导入并运行独立模块：

- `D:\AI_Workspace\oxf-an10-temp-root-adbmod\dist\oxf-an10-temp-root-1.0.0.adbmod`
- SHA-256 前缀：`27aad344...`

在 USB ADB 基础链路稳定前，不执行临时 Root 模块；应先用无害 `.adbmod` 验证 shell、stdout、stderr、exit code、push、pull。

## 测试环境

| 角色 | 信息 |
| --- | --- |
| 主机 | `192.168.1.183:39365`，Xiaomi Android 17 |
| 主机 App | `io.github.wutaoll.adbautomatic.debug`，Debug 包 |
| 目标设备 | `192.168.1.182:5555`，OXF-AN10 / V30 Pro，Android 12 / SDK 31 |
| USB 设备 | `12D1:107E`，序列号 `PKT0220521005442` |
| ADB 接口 | 接口 2，IN `0x84`（maxPacket 512），OUT `0x03` |
| 目标端权限 | 可通过主机的 TCP ADB 执行 `adb shell su -c ...` |
| 主机端权限 | 无 root，shell uid 2000 |

## 已完成工作

### App 与模块运行基础

- 已实现模块导入、列表、运行、日志、取消和删除确认。
- 已实现前台会话服务与运行状态恢复。
- 已补齐中英文资源。
- 已处理无 USB 权限时的设备重枚举匹配、USB 授权流程与 ADB 服务重连状态。
- 已实现 ADB 命令解析/分发、命令服务端、Dadb 客户端、重连包装器与模块运行目录。
- native `adb` 兼容 shim 已改为标准 PIE ELF 并打包进 APK。
- 已新增并运行相关单元测试。

### 认证密钥排查

- 主机 App 的 `/data/user/0/io.github.wutaoll.adbautomatic.debug/files/adb-keys/adbkey` 与 `adbkey.pub` 已成对。
- App 公钥 modulus 的 SHA-256：`B0866A1CF60315CE7A1EA8EF8EF1F3EDCD7729CBD9E78B671A8C84A778A2BB46`。
- 目标 `/data/misc/adb/adb_keys` 最后一行与 App `adbkey.pub` 完全一致。
- Dadb 私钥/公钥生成、RSA 2048 和公钥编码均正常，已排除密钥不匹配问题。

### 已通过的构建验证

此前已通过以下任务：

- `testDebugUnitTest`
- `assembleDebug`
- `lintDebug`

本轮修复 `UsbAdbRelay.kt` 编译问题后再次执行 `assembleDebug`，构建成功。

## 根因定位与修复结果（已解决）

### 根因

USB Bulk IN 端点（`0x84`）在主机 xHCI 与目标端 DWC3 FunctionFS gadget 之间出现 **DATA0/DATA1 数据翻转位（data toggle）失步**：

- 目标 `adbd` 发出 24 字节 `AUTH` header + 20 字节 token payload；
- 主机控制器因 toggle 不匹配静默 ACK 并丢弃了第 1 个 24 字节 header 包，随后接收第 2 个 20 字节 token 包；
- 由于 `UsbAdbRelay` 打开接口时在 `alternateSetting == 0` 下未重置接口，且 `LoopbackBulkRelay` 未校验首个入站 ADB 包头，导致 `dadb` 一直阻塞直到 30 秒超时。
- 此外，默认 `socketTimeoutMillis = 30_000` 会导致空闲 30 秒后的 loopback 会话被读超时关闭。

### 修复改动

- `LoopbackBulkRelay.kt`：移除临时 `onDebug` 日志；新增 `validateInitialInboundHeader` 校验，首个 USB 入站包若不是合法 24 字节 ADB 包头则立即抛出 `UsbProtocolSyncException` 快速失败。
- `UsbAdbRelay.kt`：恢复稳定的 `bulkTransfer` 同步读取并清理临时实验代码；新增 `start(resetInterface = true)` 恢复路径，通过 `setInterface` + 探测包 + 1s 等待 + `setInterface` 确定性重同步主机与目标端 toggle。
- `DadbAdbClient.kt` / `ReconnectingAdbClient.kt`：跨重试传递 `needsInterfaceReset`，并将 `DEFAULT_SOCKET_TIMEOUT_MILLIS` 调整为 `0`（由 `LoopbackBulkRelay` 负责 USB 断开检测）。
- `LoopbackBulkRelayTest.kt`：新增首个入站包失步拒绝与合法 `AUTH` 包头放行单元测试。

### 真机与构建验证结果

- 主机 App 连接 OXF-AN10：约 100ms 完成 `CNXN` -> `AUTH` -> 授权，界面显示 **已连接**、设备型号 `OXF-AN10`。
- ADB 控制台执行 `adb shell getprop ro.product.model`：退出码 `0`，输出 `OXF-AN10`。
- 导入并运行无害测试模块 `harmless-smoke-test-1.0.0.adbmod`：
  - `adb get-state` -> `device`
  - `adb wait-for-device` -> 通过（含自动重同步恢复）
  - `adb shell` stdout -> `MODEL=OXF-AN10`
  - `adb shell` stderr + exit code -> `smoke_stderr_line`，`EXIT_CODE=7`
  - `adb push` / `adb pull` -> 内容校验一致（`adb-automatic-smoke-ok-12345`），日志输出 `=== SMOKE_TEST_PASSED ===`。
- 已清理根目录临时调试产物（`tap_connect.txt`、`host-screen.png`、`target-screen.png`、`stable.pub`、`debug.pub`、`$null`、`dadb/`、`META-INF/`）。
- 全量校验 `.\gradlew.bat testDebugUnitTest assembleRelease lintDebug` 全部通过。
- 版本已迭代至 `0.27.4`（`versionCode = 27004`，tag `v0.27.4`）：
  - 移除 `UsbAdbRelay` 重同步时发送 1 字节探测包触发目标端 `UsbFfs` 销毁重枚举的逻辑（此前该逻辑会在运行中造成 `/dev/bus/usb/001/003` 被移除重枚举，直接触发系统反复弹出 USB 授权框并中断模块执行）；改为利用入站首包校验快速失败自然翻转主机 IN toggle 并在 15ms 内无损重试，不再引起 USB 断链重枚举。
  - 在 `DadbAdbClient.withConnection()` 中允许 `UsbProtocolSyncException` 最多无损重试 2 次。
- 版本 `0.27.3`（`versionCode = 27003`，tag `v0.27.3`）：
  - 在 `AdbSessionService` 与 `ReconnectingAdbClient` 中增加 3 秒 USB 自动授权宽限期，不再在 `USB_DEVICE_ATTACHED` 瞬间抢跑调用 `usbManager.requestPermission()` 截胡系统 `device_preferences` 静默授权。
  - 在 `MainActivity` 中覆写 `onNewIntent(ACTION_USB_DEVICE_ATTACHED)` 承接系统自动授权并立即唤醒重连，同时在连接/重连/模块运行期间保持屏幕常亮（`FLAG_KEEP_SCREEN_ON`），防止熄屏导致系统拦截自动授权。
  - 在 `DadbAdbClient.reboot()` 中将目标收到 `reboot:` 后立即断链视为重启成功，避免 `adb reboot` 报 `Connection lost`。
  - 修复首次安装空闲状态下授予 USB 权限后将 `sessionSnapshot.phase` 误置为 `CONNECTING` 导致“连接 ADB”按钮禁用的问题（`AdbSessionService.kt`）。
  - 修复 `ReconnectingAdbClient.invalidate()` 未清除 `pendingInterfaceReset` 导致的重复重置问题，并在缓存连接失效与 `AdbStreamOpenException`（命令未执行前被拒绝）时增加单次安全重试。
  - 已卸载主机手机上的旧版 Debug/Release 双包，仅保留合并后的单一正式版 `io.github.wutaoll.adbautomatic` (`v0.27.2`)，并完成 V30 Pro 重启后的自动 USB 重连与模块运行实机验证。

### 目标端 USB gadget 状态

已确认：

- UDC：`f8400000.dwc3`
- UDC 状态：`configured`
- 当前速率：`high-speed`
- 配置：`g1`，包含 `mtp.gs0`、`mass_storage.gs6`、`ffs.adb`、`ffs.hdb`
- FunctionFS 节点：`/dev/usb-ffs/adb/{ep0,ep1,ep2}`
- `adbd` 进程正在运行（uid `shell`）
- 目标内核日志中未发现明确的 `dwc3`、`ffs`、`bulk` 或端点错误
- `/sys/kernel/debug` 当前基本为空，未提供可用的 USB debugfs 信息

## 当前代码与部署状态

### 仓库状态

- 分支 `main`，HEAD `9d8cec1`。
- 工作区存在大量未提交改动，不能回退或覆盖。
- 本轮未执行 `git commit`，未创建新分支。
- 未修改 `D:\AI_Workspace\adb-automatic-modules`。
- 已完成的模块运行、ADB 服务、USB 识别、native shim 和测试代码大多处于未提交状态。

### 临时调试改动

以下文件当前包含用于定位握手的临时调试逻辑，链稳定后需要清理或调整：

- `app/src/main/kotlin/io/github/wutaoll/adbautomatic/relay/LoopbackBulkRelay.kt`
  - 新增 `onDebug` 回调。
  - 打印 loopback 连接、host->usb command/length、usb->host 字节样本与读取返回值。
- `app/src/main/kotlin/io/github/wutaoll/adbautomatic/relay/UsbAdbRelay.kt`
  - 打印 USB 端点与 Relay 端口。
  - 当前实现临时使用 `UsbRequest`，初始化已修正为 `readRequest.initialize(connection, inputEndpoint)`，可正常编译。

### 当前已安装 APK

- 主机已安装包含最新 `UsbRequest` 实验和调试日志的 Debug APK。
- APK 路径：`app/build/outputs/apk/debug/app-debug.apk`
- 包名：`io.github.wutaoll.adbautomatic.debug`
- 当前 App 界面可正常识别 OXF-AN10、显示 USB 权限已授予，但点击“连接 ADB”后握手仍失败。

### 待清理的临时根目录文件

- `tap_connect.txt`
- `host-screen.png`
- `target-screen.png`
- `stable.pub`
- `debug.pub`

注意：`$null`、`META-INF/` 及其他未跟踪目录中也存在项目工作产物或待整理内容，清理前需先确认用途，不能直接批量删除。

## 复现与日志采集步骤

### 构建与安装

```powershell
.\gradlew.bat assembleDebug
adb -s 192.168.1.183:39365 install -r app\build\outputs\apk\debug\app-debug.apk
```

### 启动 App 并触发连接

主机 `input tap` 被拒绝，`uiautomator dump` 不可用；可通过截图确认坐标，再用 monkey 脚本点击。连接按钮坐标约 `(640, 1702)`。

```powershell
$hostSerial = '192.168.1.183:39365'
adb -s $hostSerial shell am force-stop io.github.wutaoll.adbautomatic.debug
adb -s $hostSerial shell am start -n io.github.wutaoll.adbautomatic.debug/io.github.wutaoll.adbautomatic.MainActivity
```

monkey 脚本中的事件时间需使用当前 `/proc/uptime` 毫秒值，坐标需为浮点数。

### 日志采集

```powershell
$hostSerial = '192.168.1.183:39365'
$targetSerial = '192.168.1.182:5555'

adb -s $hostSerial logcat -c
adb -s $targetSerial shell "su -c 'logcat -c'"

adb -s $hostSerial logcat -d -v time -s AdbAutomaticRelay:D
adb -s $targetSerial shell "su -c 'logcat -d -v time -s adbd:D UsbFfs:D UsbDeviceManager:D'"
```

## 下一步建议

1. **继续定位首包缺失**
   - 使用 `UsbRequest` 或回退到 `bulkTransfer` 都需保持对比，重点确认目标端 AUTH 包为何只呈现 20 字节 payload。
   - 在目标端继续查看 `adbd`、FunctionFS、UDC 相关状态，必要时抓取 USB 协议/端点传输信息。
   - 评估是否需要在 Relay 侧处理目标端拆包/重排，或修复 USB 读取策略。

2. **先验证无害模块链路**
   - 握手成功后，先用控制台验证 `adb shell getprop ro.product.model`。
   - 再用无害 `.adbmod` 验证 native `adb` shim 的 shell、stdout、stderr、exit code、push、pull。

3. **最后运行临时 Root 模块**
   - 仅在基础链路和无害模块验证全部通过后，再导入并运行 `oxf-an10-temp-root-1.0.0.adbmod`。
   - 运行前复核 hash：`27aad344...`。

4. **清理调试代码**
   - 根据最终 fix 保留必要的错误处理与合理的日志级别。
   - 移除临时 `onDebug` 日志、实验性 `UsbRequest` 逻辑（如果最终不采用）和根目录临时文件。

5. **最终验证与文档**
   - 运行 `.\gradlew.bat testDebugUnitTest assembleDebug lintDebug`。
   - 复核并更新 `README.md`、`docs/architecture.md`、`docs/roadmap.md`。

## 操作注意事项

- 不要回退现有未提交改动。
- 不要执行 `git commit` 或创建新分支，除非用户明确要求。
- 不要修改 `D:\AI_Workspace\adb-automatic-modules`。
- 在 shell/push/pull/exit code 验证通过前，不要执行临时 Root `.adbmod`。
- 当前 PowerShell 下使用 `apply_patch` 需通过 UTF-8 辅助脚本，避免中英文内容被参数拆分：
  - 辅助脚本：`$env:TEMP\run_apply_patch.py`
  - codex 可执行文件：`C:\Users\wutao\AppData\Roaming\npm\node_modules\@openai\codex-win32-x64\vendor\x86_64-pc-windows-msvc\bin\codex.exe`
