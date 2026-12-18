package com.example.carplaybridge

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

/** Reports where Android is currently sending media audio (phone speaker vs 7090P Bluetooth). */
object AudioRouteHelper {

    const val HEAD_UNIT_BT_MAC = "41:42:00:00:03:33"

    enum class Route { HEAD_UNIT_BT, OTHER_BT, PHONE }

    data class Status(val route: Route, val label: String)

    fun current(context: Context): Status {
        if (CarPlayAudioStreamer.isLiveCaptureActive) {
            return Status(Route.HEAD_UNIT_BT, "Audio: 7090P speakers (CarPlay Wi-Fi LIVE)")
        }
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val a2dp = outputs.filter {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
        }
        val headUnit = a2dp.firstOrNull { it.address.equals(HEAD_UNIT_BT_MAC, ignoreCase = true) }
        return when {
            headUnit != null -> Status(Route.HEAD_UNIT_BT, "Audio: 7090P speakers (Bluetooth)")
            CarPlayAudioStreamer.isAudioPortOpen -> Status(
                Route.OTHER_BT,
                "Audio: CarPlay chime OK — tap Start Bridge & allow capture for music"
            )
            a2dp.isNotEmpty() -> Status(
                Route.OTHER_BT,
                "Audio: ${a2dp.first().productName} (not the 7090P)"
            )
            else -> Status(Route.PHONE, "Audio: phone speaker — tap Start Bridge & allow capture")
        }
    }
}
