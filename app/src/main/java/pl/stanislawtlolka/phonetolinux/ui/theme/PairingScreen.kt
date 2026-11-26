package pl.stanislawtlolka.phonetolinux.ui.theme

import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import pl.stanislawtlolka.phonetolinux.HttpUtils
import pl.stanislawtlolka.phonetolinux.data.PairingRequest
import pl.stanislawtlolka.phonetolinux.endpoints.DeviceInfoEndpoint
import pl.stanislawtlolka.phonetolinux.network.PairingApiService
import pl.stanislawtlolka.phonetolinux.service.PhoneServerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * Composable screen allowing the user to input the Linux desktop IP address
 * and the 6-digit PIN to establish a secure pairing session.
 * Delegates background service initialization and IP persistence to MainActivity.
 *
 * @author Stanisław Tlołka
 */
@Composable
fun PairingScreen(onPairingSuccess: (String) -> Unit) {
    var ipAddress by remember { mutableStateOf("") }
    var pinCode by remember { mutableStateOf("") }
    var isLoading by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf(HttpUtils.getLocalizedText("enter_ip_pin_hint")) }

    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = HttpUtils.getLocalizedText("pairing_title"),
            fontSize = 24.sp,
            style = MaterialTheme.typography.titleLarge
        )

        Spacer(modifier = Modifier.height(24.dp))

        OutlinedTextField(
            value = ipAddress,
            onValueChange = { ipAddress = it },
            label = { Text(HttpUtils.getLocalizedText("ip_label")) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
        )

        Spacer(modifier = Modifier.height(16.dp))

        OutlinedTextField(
            value = pinCode,
            onValueChange = { if (it.length <= 6) pinCode = it.filter { char -> char.isDigit() } },
            label = { Text(HttpUtils.getLocalizedText("pin_label")) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
        )

        Spacer(modifier = Modifier.height(24.dp))

        Button(
            onClick = {
                val targetIp = ipAddress.trim()
                if (targetIp.isBlank() || pinCode.length != 6) {
                    Toast.makeText(context, HttpUtils.getLocalizedText("toast_invalid_input"), Toast.LENGTH_SHORT).show()
                    return@Button
                }

                isLoading = true
                statusMessage = HttpUtils.getLocalizedText("connecting")

                coroutineScope.launch(Dispatchers.IO) {
                    try {
                        val retrofit = Retrofit.Builder()
                            .baseUrl("http://$targetIp:5000/")
                            .addConverterFactory(GsonConverterFactory.create())
                            .build()

                        val api = retrofit.create(PairingApiService::class.java)

                        val androidMac = "02:00:00:00:00:01"
                        val deviceInfo = DeviceInfoEndpoint.collectDeviceInfo(context)
                        val requestPayload = PairingRequest(
                            androidMacAddress = androidMac,
                            pairingPin = pinCode,
                            serverPort = PhoneServerService.PORT,
                            deviceName = deviceInfo.deviceName,
                            manufacturer = deviceInfo.manufacturer,
                            brand = deviceInfo.brand,
                            model = deviceInfo.model,
                            deviceCode = deviceInfo.deviceCode,
                            androidVersion = deviceInfo.androidVersion
                        )

                        val response = api.sendPairingRequest("http://$targetIp:5000/pair/", requestPayload)
                        val rawBody = response.body()?.string() ?: ""
                        Log.d("PairingScreen", "HTTP Response Code: ${response.code()}, Body: $rawBody")

                        val isPairedOk = response.isSuccessful || response.code() in 200..299

                        if (isPairedOk) {
                            launch(Dispatchers.Main) {
                                Toast.makeText(context, HttpUtils.getLocalizedText("toast_success"), Toast.LENGTH_LONG).show()
                                // Delegate server startup, IP storage and view transition to MainActivity
                                onPairingSuccess(targetIp)
                            }
                        } else {
                            launch(Dispatchers.Main) {
                                statusMessage = HttpUtils.getLocalizedText("pairing_failed")
                                isLoading = false
                            }
                        }
                    } catch (e: Exception) {
                        Log.e("PairingScreen", "Pairing Exception: ${e.javaClass.simpleName} - ${e.message}", e)
                        launch(Dispatchers.Main) {
                            statusMessage = "${HttpUtils.getLocalizedText("connection_error")} ${e.localizedMessage}"
                            isLoading = false
                        }
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = !isLoading
        ) {
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    color = MaterialTheme.colorScheme.onPrimary
                )
            } else {
                Text(HttpUtils.getLocalizedText("pair_button"))
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        Text(
            text = statusMessage,
            style = MaterialTheme.typography.bodyMedium
        )
    }
}