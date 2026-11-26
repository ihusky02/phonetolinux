package pl.stanislawtlolka.phonetolinux.data

import com.google.gson.annotations.SerializedName

/**
 * Data model representing the payload sent from Android to the Linux desktop during pairing.
 * Includes the active server port and optional device identity metadata for desktop UI matching.
 */
data class PairingRequest(
    @SerializedName("androidMacAddress")
    val androidMacAddress: String,

    @SerializedName("pairingPin")
    val pairingPin: String,

    @SerializedName("serverPort")
    val serverPort: Int,

    @SerializedName("deviceName")
    val deviceName: String = "",

    @SerializedName("manufacturer")
    val manufacturer: String = "",

    @SerializedName("brand")
    val brand: String = "",

    @SerializedName("model")
    val model: String = "",

    @SerializedName("deviceCode")
    val deviceCode: String = "",

    @SerializedName("androidVersion")
    val androidVersion: String = ""
)
