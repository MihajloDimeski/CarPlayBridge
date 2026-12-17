package com.example.carplaybridge

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class BridgeStage {
    IDLE,
    CONNECTING_BT,
    BT_READY,
    CONNECTING_WIFI,
    WIFI_BOUND,
    CONNECTING_RTSP,
    RTSP_READY,
    STREAMING,
    ERROR
}

data class BridgeStatus(
    val stage: BridgeStage = BridgeStage.IDLE,
    val detail: String = "Ready to connect to 41:42:00:00:03:33",
    val isRunning: Boolean = false,
    val ssid: String? = null,
    val headUnitIp: String = "192.168.43.1",
    val rtspPort: Int = 7000,
    val videoPort: Int? = null,
    val hidPort: Int? = null,
    val fps: Float = 0f,
    val bitrateKbps: Int = 0
)

object BridgeStateBus {
    private val _status = MutableStateFlow(BridgeStatus())
    val status: StateFlow<BridgeStatus> = _status.asStateFlow()

    fun update(transform: (BridgeStatus) -> BridgeStatus) {
        _status.value = transform(_status.value)
    }

    fun reset() {
        _status.value = BridgeStatus()
    }
}

object BridgeLog {
    private const val MAX_ENTRIES = 600
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val lock = Any()
    private val buffer = ArrayDeque<String>(MAX_ENTRIES)

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    fun d(component: String, message: String) {
        val tag = "CarPlayBridge.$component"
        Log.d(tag, message)
        append("D", component, message)
    }

    fun i(component: String, message: String) {
        val tag = "CarPlayBridge.$component"
        Log.i(tag, message)
        append("I", component, message)
    }

    fun w(component: String, message: String) {
        val tag = "CarPlayBridge.$component"
        Log.w(tag, message)
        append("W", component, message)
    }

    fun e(component: String, message: String, throwable: Throwable? = null) {
        val tag = "CarPlayBridge.$component"
        if (throwable != null) {
            Log.e(tag, message, throwable)
            append("E", component, "$message: ${throwable.javaClass.simpleName}: ${throwable.message}")
        } else {
            Log.e(tag, message)
            append("E", component, message)
        }
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _logs.value = emptyList()
        }
    }

    private fun append(level: String, component: String, message: String) {
        val timestamp = synchronized(timeFormat) { timeFormat.format(Date()) }
        val line = "$timestamp [$level/$component] $message"
        synchronized(lock) {
            if (buffer.size >= MAX_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(line)
            _logs.value = buffer.toList()
        }
    }
}

fun ByteArray.toHexString(offset: Int = 0, length: Int = this.size - offset): String {
    if (length <= 0 || offset >= this.size) return ""
    val end = (offset + length).coerceAtMost(this.size)
    val sb = StringBuilder((end - offset) * 3)
    for (i in offset until end) {
        if (i > offset) sb.append(' ')
        sb.append(String.format(Locale.US, "%02X", this[i].toInt() and 0xFF))
    }
    return sb.toString()
}

fun ByteArray.toPrintableAscii(offset: Int = 0, length: Int = this.size - offset): String {
    if (length <= 0 || offset >= this.size) return ""
    val end = (offset + length).coerceAtMost(this.size)
    val sb = StringBuilder(end - offset)
    for (i in offset until end) {
        val b = this[i].toInt() and 0xFF
        sb.append(if (b in 0x20..0x7E) b.toChar() else '.')
    }
    return sb.toString()
}
