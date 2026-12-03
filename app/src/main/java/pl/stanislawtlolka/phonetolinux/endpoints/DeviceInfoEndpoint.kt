package pl.stanislawtlolka.phonetolinux.endpoints

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import pl.stanislawtlolka.phonetolinux.EndpointHandler
import pl.stanislawtlolka.phonetolinux.EndpointResponse

/**
 * Data transfer object describing the Android device's hardware identity and live battery state.
 */
data class DeviceInfoPayload(
    @SerializedName("deviceName") val deviceName: String,
    @SerializedName("manufacturer") val manufacturer: String,
    @SerializedName("brand") val brand: String,
    @SerializedName("model") val model: String,
    @SerializedName("deviceCode") val deviceCode: String,
    @SerializedName("androidVersion") val androidVersion: String,
    @SerializedName("batteryLevel") val batteryLevel: Int?,
    @SerializedName("isCharging") val isCharging: Boolean
)

/**
 * Endpoint plugin serving GET /device/info so the Linux desktop client can resolve
 * the phone's marketing name, matching device graphic, and live battery indicator.
 */
class DeviceInfoEndpoint : EndpointHandler {
    override val path = "/device/info"
    private val tag = "DeviceInfoEndpoint"
    private val gson = Gson()

    override fun handle(requestLine: String, context: Context): EndpointResponse {
        return try {
            val payload = collectDeviceInfo(context)
            val json = gson.toJson(payload)
            Log.d(tag, "Serving /device/info: $json")
            EndpointResponse(statusCode = "200 OK", body = json)
        } catch (e: Exception) {
            Log.e(tag, "Failed to collect device info: ${e.message}", e)
            EndpointResponse(
                statusCode = "500 Internal Server Error",
                body = "{\"error\":\"Failed to collect device info\"}"
            )
        }
    }

    companion object {
        /**
         * Collects device identity (Build + user-configured device name) and battery status.
         */
        fun collectDeviceInfo(context: Context): DeviceInfoPayload {
            val userDeviceName = try {
                Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
            } catch (_: Exception) {
                null
            }?.trim().orEmpty()

            val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
            val brand = Build.BRAND?.trim().orEmpty()
            val model = Build.MODEL?.trim().orEmpty()
            val deviceCode = Build.DEVICE?.trim().orEmpty()
            val androidVersion = Build.VERSION.RELEASE?.trim().orEmpty()

            val resolvedName = if (userDeviceName.isNotEmpty()) userDeviceName else model

            val (batteryLevel, isCharging) = readBatteryState(context)

            return DeviceInfoPayload(
                deviceName = resolvedName,
                manufacturer = manufacturer,
                brand = brand,
                model = model,
                deviceCode = deviceCode,
                androidVersion = androidVersion,
                batteryLevel = batteryLevel,
                isCharging = isCharging
            )
        }

        private fun readBatteryState(context: Context): Pair<Int?, Boolean> {
            var levelPercent: Int? = null
            var charging = false

            try {
                val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
                if (batteryManager != null) {
                    val capacity = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                    if (capacity in 0..100) {
                        levelPercent = capacity
                    }
                    charging = batteryManager.isCharging
                }
            } catch (_: Exception) {
            }

            try {
                val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                if (intent != null) {
                    if (levelPercent == null) {
                        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                        if (level >= 0 && scale > 0) {
                            levelPercent = ((level * 100f) / scale).toInt().coerceIn(0, 100)
                        }
                    }
                    val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    if (status == BatteryManager.BATTERY_STATUS_CHARGING ||
                        status == BatteryManager.BATTERY_STATUS_FULL
                    ) {
                        charging = true
                    }
                }
            } catch (_: Exception) {
            }

            return Pair(levelPercent, charging)
        }
    }
}
