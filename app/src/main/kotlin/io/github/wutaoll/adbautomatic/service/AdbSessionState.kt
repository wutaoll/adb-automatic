package io.github.wutaoll.adbautomatic.service

import io.github.wutaoll.adbautomatic.usb.UsbTargetIdentity

enum class SessionPhase {
    IDLE,
    CONNECTING,
    WAITING_PERMISSION,
    CONNECTED,
    RECONNECTING,
    FAILED,
}

enum class RunPhase {
    IDLE,
    PREPARING,
    RUNNING,
    COMPLETED,
    FAILED,
    CANCELLED,
}

data class ModuleRunSnapshot(
    val phase: RunPhase = RunPhase.IDLE,
    val moduleId: String? = null,
    val moduleName: String? = null,
    val logTail: String = "",
    val logFile: String? = null,
    val exitCode: Int? = null,
    val cancelling: Boolean = false,
    val errorMessage: String? = null,
) {
    val isActive: Boolean
        get() = phase == RunPhase.PREPARING || phase == RunPhase.RUNNING
}

data class AdbSessionSnapshot(
    val phase: SessionPhase = SessionPhase.IDLE,
    val identity: UsbTargetIdentity? = null,
    val targetLabel: String? = null,
    val serial: String? = null,
    val model: String? = null,
    val message: String? = null,
    val run: ModuleRunSnapshot = ModuleRunSnapshot(),
)
