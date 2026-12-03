package pl.stanislawtlolka.phonetolinux.endpoints

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import org.json.JSONObject
import pl.stanislawtlolka.phonetolinux.EndpointHandler
import pl.stanislawtlolka.phonetolinux.EndpointResponse
import pl.stanislawtlolka.phonetolinux.HttpUtils

/**
 * Plugin responsible for managing audio routing (Hands-Free / LE Audio profile).
 * Uses the modern Android 12–17 (API 31+) AudioManager communication device API
 * (`availableCommunicationDevices` + `setCommunicationDevice` / `clearCommunicationDevice`)
 * with legacy Bluetooth SCO fallback for Android 11 and below.
 */
class BluetoothAudioEndpoint : EndpointHandler {
    override val path = "/bluetooth_audio"
    private val tag = "BluetoothEndpoint"

    override fun handle(requestLine: String, context: Context): EndpointResponse {
        val state = HttpUtils.extractQueryParam(requestLine, "state")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return EndpointResponse(
                statusCode = "403 Forbidden",
                body = jsonResponse("error", "BLUETOOTH_CONNECT permission missing")
            )
        }

        return try {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

            if (state.equals("off", ignoreCase = true)) {
                disableBluetoothAudio(audioManager)
                Log.d(tag, "Bluetooth communication audio disabled")
                EndpointResponse(body = jsonResponse("success", "Bluetooth audio disabled"))
            } else {
                val enabled = enableBluetoothAudio(audioManager)
                if (enabled) {
                    Log.d(tag, "Bluetooth communication audio enabled")
                    EndpointResponse(body = jsonResponse("success", "Bluetooth audio enabled"))
                } else {
                    Log.w(tag, "No Bluetooth SCO or LE Audio communication device available")
                    EndpointResponse(
                        statusCode = "404 Not Found",
                        body = jsonResponse("error", "No Bluetooth communication device available")
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(tag, "Bluetooth audio routing error: ${e.message}", e)
            EndpointResponse(
                statusCode = "500 Internal Server Error",
                body = jsonResponse("error", e.message ?: "Unknown audio routing error")
            )
        }
    }

    private fun enableBluetoothAudio(audioManager: AudioManager): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val btDevice = audioManager.availableCommunicationDevices.firstOrNull { device ->
                device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
            if (btDevice != null) {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                val result = audioManager.setCommunicationDevice(btDevice)
                if (result) return true
                Log.w(tag, "setCommunicationDevice returned false for ${btDevice.productName}; trying legacy SCO.")
            }
        }

        @Suppress("DEPRECATION")
        return try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            audioManager.startBluetoothSco()
            audioManager.isBluetoothScoOn = true
            true
        } catch (e: Exception) {
            Log.w(tag, "Legacy Bluetooth SCO failed: ${e.message}")
            false
        }
    }

    private fun disableBluetoothAudio(audioManager: AudioManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                audioManager.clearCommunicationDevice()
            } catch (e: Exception) {
                Log.w(tag, "clearCommunicationDevice failed: ${e.message}")
            }
        }
        @Suppress("DEPRECATION")
        try {
            audioManager.stopBluetoothSco()
            audioManager.isBluetoothScoOn = false
        } catch (e: Exception) {
            Log.w(tag, "stopBluetoothSco failed: ${e.message}")
        }
        try {
            if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                audioManager.mode = AudioManager.MODE_NORMAL
            }
        } catch (_: Exception) {
        }
    }

    private fun jsonResponse(status: String, message: String): String {
        return JSONObject().apply {
            put("status", status)
            put("message", message)
        }.toString()
    }
}
