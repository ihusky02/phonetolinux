package pl.stanislawtlolka.phonetolinux

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import pl.stanislawtlolka.phonetolinux.service.PhoneServerService
import pl.stanislawtlolka.phonetolinux.ui.theme.PairingScreen
import pl.stanislawtlolka.phonetolinux.ui.theme.PhonetolinuxTheme

/**
 * Main entry point activity for PhoneToLinux Android client.
 * Enforces runtime permission initialization prior to desktop pairing to guarantee
 * background service stability across Android 10 to 16+ (API 29-36).
 *
 * @author Stanisław Tlołka
 */
class MainActivity : ComponentActivity() {

    // Status message state localized based on system language
    private var serviceStatusText by mutableStateOf(HttpUtils.getLocalizedText("waiting_status"))

    // State tracking runtime permissions status
    private var hasPermissions by mutableStateOf(false)

    // List of currently missing runtime permissions for clear UI feedback
    private var missingPermissionsState by mutableStateOf<List<String>>(emptyList())

    // State controlling whether the device is authenticated and paired with Linux
    private var isPaired by mutableStateOf(false)

    // Diagnostics for LineageOS / Android 14-17 setup
    private var isNotificationListenerEnabled by mutableStateOf(false)
    private var isBatteryOptimizationExempt by mutableStateOf(false)

    companion object {
        // Android 17 (API 37 / LineageOS 24.0) runtime permission for LAN access
        private const val PERMISSION_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
        private const val ANDROID_17_API_LEVEL = 37
    }

    // Launcher for handling multiple runtime permissions requests
    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        refreshPermissionState()
        if (hasPermissions) {
            if (isPaired) {
                triggerServiceAndSettings()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Read stored pairing state from persistent SharedPreferences
        isPaired = HttpUtils.isPaired(this)

        // Evaluate initial permissions state upon startup
        refreshPermissionState()

        // If device has all permissions and is already paired, ensure background service starts immediately
        if (hasPermissions && isPaired) {
            triggerServiceAndSettings()
        }

        setContent {
            PhonetolinuxTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    when {
                        // STEP 1: Force runtime permissions setup first
                        !hasPermissions -> {
                            PermissionRequestScreen(
                                missingPermissions = missingPermissionsState,
                                onRequestPermissions = { checkAndRequestPermissions() },
                                onOpenAppSettings = { openAppDetailsSettings() }
                            )
                        }

                        // STEP 2: Display PIN pairing screen once permissions are secured (if not already paired)
                        !isPaired -> {
                            PairingScreen(
                                onPairingSuccess = { desktopIp ->
                                    // Save persistent pairing info to SharedPreferences
                                    HttpUtils.savePairing(this@MainActivity, desktopIp)
                                    isPaired = true
                                    triggerServiceAndSettings()
                                }
                            )
                        }

                        // STEP 3: Main server management dashboard
                        else -> {
                            MainScreen(
                                statusMessage = serviceStatusText,
                                isNotificationListenerEnabled = isNotificationListenerEnabled,
                                isBatteryOptimizationExempt = isBatteryOptimizationExempt,
                                onStartClicked = { checkAndRequestPermissions() },
                                onOpenSettingsClicked = { openAppNotificationSettings() },
                                onOpenNotificationListenerClicked = { openNotificationListenerSettings() },
                                onOpenAppDetailsClicked = { openAppDetailsSettings() },
                                onRequestBatteryExemptionClicked = { requestBatteryOptimizationExemption() }
                            )
                        }
                    }
                }
            }
        }

        intent?.let { handleCallIntent(it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleCallIntent(intent)
    }

    // Handles incoming call dispatch intents from the desktop bridge
    private fun handleCallIntent(intent: Intent) {
        if (intent.action == "ACTION_MAKE_CALL") {
            val number = intent.getStringExtra("EXTRA_PHONE_NUMBER")
            if (!number.isNullOrBlank()) {
                triggerDirectCall(number)
            }
        }
    }

    // Triggers direct telephony call or opens dialer depending on permissions
    private fun triggerDirectCall(number: String) {
        try {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED) {
                val callIntent = Intent(Intent.ACTION_CALL, Uri.parse("tel:$number")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(callIntent)
            } else {
                val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$number")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(dialIntent)
            }
        } catch (e: Exception) {
            Log.e("MainActivity", "Error triggering phone call: ${e.message}", e)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionState()
        refreshSystemIntegrationState()
        isPaired = HttpUtils.isPaired(this)

        if (hasPermissions && isPaired) {
            serviceStatusText = HttpUtils.getLocalizedText("running_status")
        }
    }

    private fun refreshSystemIntegrationState() {
        val enabledListeners = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
        isNotificationListenerEnabled = enabledListeners?.contains(packageName) == true

        val powerManager = getSystemService(POWER_SERVICE) as? PowerManager
        isBatteryOptimizationExempt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && powerManager != null) {
            powerManager.isIgnoringBatteryOptimizations(packageName)
        } else {
            true
        }
    }

    // Recomputes missing runtime permissions and updates Compose state
    private fun refreshPermissionState() {
        val missing = getMissingPermissions()
        missingPermissionsState = missing
        hasPermissions = missing.isEmpty()
    }

    // Returns only runtime permissions that are still not granted
    private fun getMissingPermissions(): List<String> {
        val hasPartialVisualMedia = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            ) == PackageManager.PERMISSION_GRANTED

        return getRequiredPermissionsList().filter { perm ->
            if (hasPartialVisualMedia &&
                (perm == Manifest.permission.READ_MEDIA_IMAGES || perm == Manifest.permission.READ_MEDIA_VIDEO)
            ) {
                false
            } else {
                ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
            }
        }
    }

    // Verifies missing permissions and launches system permission dialogs
    private fun checkAndRequestPermissions() {
        val missingPermissions = getMissingPermissions()

        if (missingPermissions.isNotEmpty()) {
            Log.d("MainActivity", "Requesting missing permissions: $missingPermissions")
            serviceStatusText = HttpUtils.getLocalizedText("requesting_status")
            requestPermissionLauncher.launch(missingPermissions.toTypedArray())
        } else {
            refreshPermissionState()
            if (isPaired) {
                triggerServiceAndSettings()
            }
        }
    }

    // Single source of truth for required dangerous runtime permissions (Android 11 - 16+)
    private fun getRequiredPermissionsList(): List<String> {
        val permissions = mutableListOf(
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_SMS,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.CALL_PHONE
        )

        // Storage and Media permissions based on Android version
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.READ_MEDIA_IMAGES)
            permissions.add(Manifest.permission.READ_MEDIA_VIDEO)
            permissions.add(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            permissions.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            permissions.add(Manifest.permission.ANSWER_PHONE_CALLS)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
            permissions.add(Manifest.permission.BLUETOOTH_SCAN)
            permissions.add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }

        // Android 17 (API 37 / LineageOS 24.0): LAN socket & discovery access
        if (Build.VERSION.SDK_INT >= ANDROID_17_API_LEVEL) {
            permissions.add(PERMISSION_ACCESS_LOCAL_NETWORK)
        }

        return permissions
    }

    // Opens Android App Details settings so the user can manually grant denied or restricted permissions
    private fun openAppDetailsSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:$packageName")
        }
        startActivity(intent)
    }

    // Opens system notification settings page for current application
    private fun openAppNotificationSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            val intentFallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intentFallback)
        }
    }

    // Triggers background server initialization and battery optimization prompt
    private fun triggerServiceAndSettings() {
        startPhoneService()
        checkNotificationListenerPermission()
        requestBatteryOptimizationExemption()
        serviceStatusText = HttpUtils.getLocalizedText("running_status")
    }

    // Safely starts foreground HTTP server service
    private fun startPhoneService() {
        try {
            val serviceIntent = Intent(this, PhoneServerService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
        } catch (e: Exception) {
            Log.e("MainActivity", "Failed to start PhoneServerService: ${e.message}", e)
        }
    }

    // Verifies notification listener service access
    private fun checkNotificationListenerPermission() {
        val enabledListeners = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
        isNotificationListenerEnabled = enabledListeners?.contains(packageName) == true
        if (!isNotificationListenerEnabled) {
            openNotificationListenerSettings()
        }
    }

    private fun openNotificationListenerSettings() {
        try {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            startActivity(intent)
        } catch (e: Exception) {
            Log.e("MainActivity", "Failed to open notification listener settings: ${e.message}", e)
            openAppDetailsSettings()
        }
    }

    // Prompts user to exempt application from battery optimization policies
    private fun requestBatteryOptimizationExemption() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val powerManager = getSystemService(POWER_SERVICE) as PowerManager
            if (!powerManager.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                try {
                    startActivity(intent)
                } catch (e: Exception) {
                    val settingsIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    startActivity(settingsIntent)
                }
            }
        }
    }
}

/**
 * Initial onboarding Composable screen requesting mandatory runtime permissions
 * and displaying any still-missing permissions with a shortcut to Android App Info.
 */
@Composable
fun PermissionRequestScreen(
    missingPermissions: List<String>,
    onRequestPermissions: () -> Unit,
    onOpenAppSettings: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "Wymagane uprawnienia",
            style = MaterialTheme.typography.headlineMedium
        )
        Spacer(modifier = Modifier.height(14.dp))
        Text(
            text = "Aby synchronizować SMS-y, kontakty, połączenia i pliki z komputerem, przyznaj brakujące uprawnienia poniżej:",
            style = MaterialTheme.typography.bodyMedium
        )
        if (missingPermissions.isNotEmpty()) {
            Spacer(modifier = Modifier.height(14.dp))
            val friendlyNames = missingPermissions
                .map { formatPermissionLabel(it) }
                .distinct()
                .joinToString(separator = "\n• ", prefix = "• ")
            Text(
                text = friendlyNames,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.fillMaxWidth()
            )
        }
        Spacer(modifier = Modifier.height(24.dp))
        Button(
            onClick = onRequestPermissions,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(text = "Przyznaj uprawnienia")
        }
        Spacer(modifier = Modifier.height(10.dp))
        OutlinedButton(
            onClick = onOpenAppSettings,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(text = "Otwórz ustawienia aplikacji")
        }
    }
}

private fun formatPermissionLabel(permission: String): String {
    return when (permission) {
        Manifest.permission.READ_CONTACTS -> "Kontakty"
        Manifest.permission.READ_SMS,
        Manifest.permission.RECEIVE_SMS,
        Manifest.permission.SEND_SMS -> "Wiadomości SMS"
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.CALL_PHONE,
        Manifest.permission.ANSWER_PHONE_CALLS -> "Telefon (połączenia)"
        Manifest.permission.READ_CALL_LOG -> "Rejestr połączeń"
        Manifest.permission.POST_NOTIFICATIONS -> "Powiadomienia"
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_AUDIO,
        Manifest.permission.READ_EXTERNAL_STORAGE -> "Zdjęcia, filmy i muzyka"
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_ADVERTISE -> "Urządzenia w pobliżu (Bluetooth)"
        "android.permission.ACCESS_LOCAL_NETWORK" -> "Sieć lokalna (LAN)"
        else -> permission.substringAfterLast('.')
    }
}

/**
 * Main dashboard Composable screen displayed after authentication and setup completion.
 */
@Composable
fun MainScreen(
    statusMessage: String,
    isNotificationListenerEnabled: Boolean,
    isBatteryOptimizationExempt: Boolean,
    onStartClicked: () -> Unit,
    onOpenSettingsClicked: () -> Unit,
    onOpenNotificationListenerClicked: () -> Unit,
    onOpenAppDetailsClicked: () -> Unit,
    onRequestBatteryExemptionClicked: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "PhonetoLinux Server",
            style = MaterialTheme.typography.headlineMedium
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = statusMessage,
            style = MaterialTheme.typography.bodyMedium
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text = if (isNotificationListenerEnabled) {
                "Dostęp do powiadomień (Dialer/SMS): aktywny"
            } else {
                "Dostęp do powiadomień: wyłączony (na LineageOS w razie blokady użyj opcji 'Zezwól na ograniczone ustawienia' w Informacjach o aplikacji)"
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (isNotificationListenerEnabled) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.error
            }
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = if (isBatteryOptimizationExempt) {
                "Optymalizacja baterii: wyłączona (serwer działa w tle)"
            } else {
                "Optymalizacja baterii: aktywna (może usypiać połączenie w tle)"
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (isBatteryOptimizationExempt) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.error
            }
        )
        Spacer(modifier = Modifier.height(24.dp))
        Button(
            onClick = onStartClicked,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(text = HttpUtils.getLocalizedText("start_service_btn"))
        }
        Spacer(modifier = Modifier.height(10.dp))
        if (!isNotificationListenerEnabled) {
            OutlinedButton(
                onClick = onOpenNotificationListenerClicked,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(text = "Włącz dostęp do powiadomień")
            }
            Spacer(modifier = Modifier.height(10.dp))
            OutlinedButton(
                onClick = onOpenAppDetailsClicked,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(text = "Informacje o aplikacji (ograniczone ustawienia)")
            }
            Spacer(modifier = Modifier.height(10.dp))
        }
        if (!isBatteryOptimizationExempt) {
            OutlinedButton(
                onClick = onRequestBatteryExemptionClicked,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(text = "Wyłącz optymalizację baterii")
            }
            Spacer(modifier = Modifier.height(10.dp))
        }
        OutlinedButton(
            onClick = onOpenSettingsClicked,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(text = HttpUtils.getLocalizedText("open_settings_btn"))
        }
    }
}