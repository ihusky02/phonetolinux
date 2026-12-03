package pl.stanislawtlolka.phonetolinux.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.provider.ContactsContract
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import org.json.JSONObject
import pl.stanislawtlolka.phonetolinux.ContactsEndpoint
import pl.stanislawtlolka.phonetolinux.PingEndpoint
import pl.stanislawtlolka.phonetolinux.endpoints.BluetoothAudioEndpoint
import pl.stanislawtlolka.phonetolinux.endpoints.CallEndpoint
import pl.stanislawtlolka.phonetolinux.endpoints.ChatHistoryEndpoint
import pl.stanislawtlolka.phonetolinux.endpoints.ConversationsEndpoint
import pl.stanislawtlolka.phonetolinux.endpoints.DeleteConversationEndpoint
import pl.stanislawtlolka.phonetolinux.endpoints.DeviceInfoEndpoint
import pl.stanislawtlolka.phonetolinux.endpoints.MessagesEndpoint
import pl.stanislawtlolka.phonetolinux.endpoints.SendSmsEndpoint
import pl.stanislawtlolka.phonetolinux.security.UdpDiscoveryServer
import pl.stanislawtlolka.phonetolinux.server.WebDavServer
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections

/**
 * Main HTTP server background service running on Android.
 * Manages the network socket, SSE stream (/sms_stream),
 * monitors telephony states (incoming calls) universally across Android 11–17+ (including LineageOS 24.0),
 * UDP discovery listener for auto-IP detection with Wi-Fi MulticastLock,
 * embedded WebDAV file server, and delegates standard HTTP requests to appropriate endpoint handlers.
 *
 * @author Stanisław Tlołka
 */
class PhoneServerService : Service() {

    private var serverSocket: ServerSocket? = null
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @Volatile
    private var isRunning = false
    private var isCallListenerRegistered = false
    private var telephonyManager: TelephonyManager? = null
    private var telephonyCallback: Any? = null
    private var legacyPhoneStateListener: Any? = null
    private var phoneStateReceiver: BroadcastReceiver? = null
    private var udpDiscoveryServer: UdpDiscoveryServer? = null
    private var webDavServer: WebDavServer? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    // Registry of all available server endpoint plugins (StorageEndpoint removed in favor of WebDAV)
    private val endpoints = listOf(
        PingEndpoint(),
        DeviceInfoEndpoint(),
        ContactsEndpoint(),
        ConversationsEndpoint(),
        ChatHistoryEndpoint(),
        MessagesEndpoint(),
        DeleteConversationEndpoint(),
        CallEndpoint(),
        SendSmsEndpoint(),
        BluetoothAudioEndpoint()
    )

    companion object {
        const val CHANNEL_ID = "PhoneToLinuxChannel"
        const val PORT = 5000
        const val WEBDAV_PORT = 5001
        private const val TAG = "PhoneToLinuxServer"
        private const val SMS_DEDUP_WINDOW_MS = 4_000L
        private const val CALL_EVENT_DEDUP_WINDOW_MS = 1_500L
        private const val PERMISSION_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
        private const val ANDROID_17_API_LEVEL = 37

        private val clients = Collections.synchronizedList(mutableListOf<PrintWriter>())

        private val smsDedupLock = Any()
        private var lastSmsBodyNormalized: String = ""
        private var lastSmsTimestampMs: Long = 0L

        private val callStateLock = Any()
        @Volatile
        private var lastKnownCaller: String = ""
        private var lastCallEvent: String = ""
        private var lastCallNumber: String = ""
        private var lastCallEventTimestampMs: Long = 0L

        fun updateLastKnownCaller(caller: String) {
            val cleaned = caller.trim()
            if (cleaned.isNotEmpty() && !cleaned.equals("Unknown", ignoreCase = true)) {
                synchronized(callStateLock) {
                    lastKnownCaller = cleaned
                }
            }
        }

        fun clearLastKnownCaller() {
            synchronized(callStateLock) {
                lastKnownCaller = ""
            }
        }

        fun buildSmsEventJson(sender: String, message: String): String {
            return JSONObject().apply {
                put("event", "incoming_sms")
                put("sender", sender)
                put("message", message)
            }.toString()
        }

        fun buildCallEventJson(event: String, number: String): String {
            return JSONObject().apply {
                put("event", event)
                put("number", number)
            }.toString()
        }

        /**
         * Broadcasts a new SMS notification over the open SSE stream to the computer safely in IO scope,
         * deduplicating duplicate deliveries from SmsBroadcastReceiver + NotificationBridgeService.
         */
        fun broadcastSms(sender: String, message: String) {
            val normalizedBody = message.trim()
            if (normalizedBody.isEmpty()) return

            val now = System.currentTimeMillis()
            synchronized(smsDedupLock) {
                if (normalizedBody == lastSmsBodyNormalized && (now - lastSmsTimestampMs) < SMS_DEDUP_WINDOW_MS) {
                    Log.d(TAG, "Skipping duplicate SMS broadcast within dedup window.")
                    return
                }
                lastSmsBodyNormalized = normalizedBody
                lastSmsTimestampMs = now
            }

            val jsonPayload = buildSmsEventJson(sender, message)
            sendSsePayload(jsonPayload, "SMS")
        }

        /**
         * Broadcasts a voice call state event over the SSE stream to the connected Linux desktop safely in IO scope.
         */
        fun broadcastCallEvent(event: String, number: String) {
            val resolvedNumber: String
            val now = System.currentTimeMillis()
            synchronized(callStateLock) {
                val cleanIncoming = number.trim()
                if (cleanIncoming.isNotEmpty() && !cleanIncoming.equals("Unknown", ignoreCase = true)) {
                    lastKnownCaller = cleanIncoming
                }

                resolvedNumber = when (event) {
                    "incoming_call" -> when {
                        cleanIncoming.isNotEmpty() && !cleanIncoming.equals("Unknown", ignoreCase = true) -> cleanIncoming
                        lastKnownCaller.isNotEmpty() -> lastKnownCaller
                        else -> "Unknown"
                    }
                    "call_active" -> cleanIncoming.ifEmpty { lastKnownCaller }
                    else -> cleanIncoming
                }

                // Avoid downgrading a known caller back to "Unknown" or spamming duplicate events
                val isDuplicateWindow = (now - lastCallEventTimestampMs) < CALL_EVENT_DEDUP_WINDOW_MS
                if (isDuplicateWindow && event == lastCallEvent) {
                    val samePayload = resolvedNumber == lastCallNumber
                    val downgradingToUnknown =
                        resolvedNumber.equals("Unknown", ignoreCase = true) &&
                            lastCallNumber.isNotEmpty() &&
                            !lastCallNumber.equals("Unknown", ignoreCase = true)
                    if (samePayload || downgradingToUnknown) {
                        Log.d(TAG, "Skipping duplicate/downgraded call event: $event ($resolvedNumber)")
                        return
                    }
                }

                lastCallEvent = event
                lastCallNumber = resolvedNumber
                lastCallEventTimestampMs = now
                if (event == "call_ended") {
                    lastKnownCaller = ""
                }
            }

            val jsonPayload = buildCallEventJson(event, resolvedNumber)
            sendSsePayload(jsonPayload, "Call($event)")
        }

        private fun sendSsePayload(jsonPayload: String, label: String) {
            CoroutineScope(Dispatchers.IO).launch {
                Log.d(TAG, "Broadcasting $label event. Active SSE clients: ${clients.size}")
                synchronized(clients) {
                    val deadClients = mutableListOf<PrintWriter>()
                    for (writer in clients) {
                        try {
                            writer.write("data: $jsonPayload\n\n")
                            writer.flush()
                            if (writer.checkError()) {
                                deadClients.add(writer)
                                Log.w(TAG, "Detected broken SSE client stream during $label broadcast.")
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error sending $label SSE packet: ${e.javaClass.simpleName} - ${e.message}")
                            deadClients.add(writer)
                        }
                    }
                    clients.removeAll(deadClients)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createNotificationChannel()
        val notification = createNotification("PhonetoLinux Server running in background")

        if (!hasRequiredPermissions()) {
            Log.e(TAG, "Missing required FGS permissions for connectedDevice. Stopping service to prevent crash.")
            stopSelf()
            return START_NOT_STICKY
        }

        if (Build.VERSION.SDK_INT >= ANDROID_17_API_LEVEL) {
            val hasLocalNetwork = ContextCompat.checkSelfPermission(
                this,
                PERMISSION_ACCESS_LOCAL_NETWORK
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasLocalNetwork) {
                Log.w(TAG, "Android 17+ ACCESS_LOCAL_NETWORK permission not granted; LAN traffic may be blocked.")
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(1, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start foreground service: ${e.message}", e)
            stopSelf()
            return START_NOT_STICKY
        }

        acquireMulticastLock()
        registerCallStateListener()
        startHttpServer()
        startWebDavServer()
        startUdpDiscoveryServer()

        return START_STICKY
    }

    private fun acquireMulticastLock() {
        try {
            if (multicastLock == null) {
                val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                multicastLock = wifiManager?.createMulticastLock("PhoneToLinuxUdpLock")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
                Log.d(TAG, "Wi-Fi MulticastLock acquired for UDP discovery.")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to acquire Wi-Fi MulticastLock: ${e.message}")
        }
    }

    private fun startWebDavServer() {
        try {
            if (webDavServer == null) {
                webDavServer = WebDavServer(WEBDAV_PORT)
                webDavServer?.start()
                Log.d(TAG, "WebDAV Server started successfully on port $WEBDAV_PORT.")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start WebDAV Server: ${e.message}", e)
        }
    }

    private fun startUdpDiscoveryServer() {
        if (udpDiscoveryServer != null) return

        val prefs = getSharedPreferences("phonetolinux_prefs", Context.MODE_PRIVATE)
        val pairingSecret = prefs.getString("pairing_secret", null)

        if (!pairingSecret.isNullOrEmpty()) {
            udpDiscoveryServer = UdpDiscoveryServer(pairingSecret)
            udpDiscoveryServer?.start(port = 8889)
            Log.d(TAG, "UDP Discovery Server initialized on port 8889.")
        } else {
            Log.w(TAG, "Pairing secret not found. UDP Discovery Server skipped.")
        }
    }

    private fun registerCallStateListener() {
        if (isCallListenerRegistered) return

        telephonyManager = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "READ_PHONE_STATE permission missing, incoming call events will not be captured.")
            return
        }

        // Dynamic receiver for ACTION_PHONE_STATE_CHANGED to resolve EXTRA_INCOMING_NUMBER on AOSP/LineageOS
        registerPhoneStateBroadcastReceiver()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val callback = CallStateCallback()
                telephonyCallback = callback
                telephonyManager?.registerTelephonyCallback(mainExecutor, callback)
                isCallListenerRegistered = true
                Log.d(TAG, "TelephonyCallback registered successfully (Android 12+).")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to register TelephonyCallback: ${e.message}")
            }
        } else {
            try {
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        super.onCallStateChanged(state, phoneNumber)
                        if (!phoneNumber.isNullOrBlank()) {
                            updateLastKnownCaller(resolveCallerDisplay(phoneNumber))
                        }
                        handleCallStateChange(state)
                    }
                }
                legacyPhoneStateListener = listener
                @Suppress("DEPRECATION")
                telephonyManager?.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                isCallListenerRegistered = true
                Log.d(TAG, "PhoneStateListener registered successfully (Legacy Android).")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to register PhoneStateListener: ${e.message}")
            }
        }
    }

    private fun registerPhoneStateBroadcastReceiver() {
        if (phoneStateReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                if (intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
                val stateStr = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
                @Suppress("DEPRECATION")
                val incomingNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)

                if (stateStr == TelephonyManager.EXTRA_STATE_RINGING && !incomingNumber.isNullOrBlank()) {
                    val callerDisplay = resolveCallerDisplay(incomingNumber)
                    updateLastKnownCaller(callerDisplay)
                    Log.d(TAG, "Resolved incoming call number from PHONE_STATE broadcast: $callerDisplay")
                    broadcastCallEvent("incoming_call", callerDisplay)
                }
            }
        }
        try {
            val filter = IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
            ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            phoneStateReceiver = receiver
        } catch (e: Exception) {
            Log.w(TAG, "Could not register PHONE_STATE receiver: ${e.message}")
        }
    }

    private fun resolveCallerDisplay(phoneNumber: String): String {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return phoneNumber
        }
        return try {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(phoneNumber)
            )
            contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.takeIf { it.isNotBlank() } ?: phoneNumber
                } else {
                    phoneNumber
                }
            } ?: phoneNumber
        } catch (e: Exception) {
            phoneNumber
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private inner class CallStateCallback : TelephonyCallback(), TelephonyCallback.CallStateListener {
        override fun onCallStateChanged(state: Int) {
            handleCallStateChange(state)
        }
    }

    private fun handleCallStateChange(state: Int) {
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                Log.d(TAG, "Call state changed: RINGING")
                val caller = lastKnownCaller.ifBlank { "Unknown" }
                broadcastCallEvent("incoming_call", caller)
            }
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                Log.d(TAG, "Call state changed: OFFHOOK (Active Call)")
                broadcastCallEvent("call_active", lastKnownCaller)
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                Log.d(TAG, "Call state changed: IDLE (Call Ended)")
                broadcastCallEvent("call_ended", "")
            }
        }
    }

    private fun hasRequiredPermissions(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val hasFgsPermission = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasFgsPermission) return false
        }
        return true
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "PhonetoLinux Background Server",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun createNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("PhonetoLinux Bridge")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .build()
    }

    private fun startHttpServer() {
        if (isRunning) return
        isRunning = true

        serviceScope.launch {
            try {
                val socket = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PORT))
                }
                serverSocket = socket
                Log.d(TAG, "HTTP Server listening on port $PORT")
                while (isRunning) {
                    try {
                        val clientSocket = socket.accept()
                        launch(Dispatchers.IO) { handleClient(clientSocket) }
                    } catch (e: Exception) {
                        if (!isRunning) break
                        Log.e(TAG, "HTTP accept error: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                isRunning = false
                Log.e(TAG, "Failed to bind HTTP server on port $PORT: ${e.message}", e)
            }
        }
    }

    private fun handleClient(socket: Socket) {
        val clientIp = socket.inetAddress?.hostAddress ?: "Unknown"
        try {
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            val writer = PrintWriter(socket.getOutputStream(), true)

            val requestLine = reader.readLine() ?: return
            Log.d(TAG, "Received request from $clientIp: $requestLine")

            var headerLine = reader.readLine()
            while (!headerLine.isNullOrEmpty()) {
                headerLine = reader.readLine()
            }

            val rawTarget = requestLine.split(" ").getOrNull(1).orEmpty()
            val requestPath = rawTarget.substringBefore("?")

            // SSE stream handler with strict connection tracking
            if (requestPath == "/sms_stream" || requestLine.startsWith("GET /sms_stream")) {
                Log.d(TAG, ">>> SSE Client Connected from IP: $clientIp")
                writer.println("HTTP/1.1 200 OK")
                writer.println("Content-Type: text/event-stream; charset=UTF-8")
                writer.println("Cache-Control: no-cache")
                writer.println("Connection: keep-alive")
                writer.println()
                writer.flush()

                synchronized(clients) { clients.add(writer) }
                Log.d(TAG, "Total active SSE clients now: ${clients.size}")

                var pingCounter = 0
                try {
                    while (isRunning && !socket.isClosed) {
                        Thread.sleep(5000)
                        pingCounter++
                        if (pingCounter >= 3) {
                            writer.write(": ping\n\n")
                            writer.flush()
                            if (writer.checkError()) {
                                Log.w(TAG, "SSE ping failed, client $clientIp disconnected.")
                                break
                            }
                            pingCounter = 0
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "SSE stream loop exception for $clientIp: ${e.message}")
                } finally {
                    synchronized(clients) { clients.remove(writer) }
                    Log.d(TAG, "<<< SSE Client Disconnected: $clientIp. Remaining clients: ${clients.size}")
                }
                return
            }

            // --- PLUGIN SYSTEM ---
            val handler = endpoints.find { requestPath == it.path || requestPath.startsWith("${it.path}/") }
                ?: endpoints.find { requestLine.contains(it.path) }

            val statusCode: String
            val responseBody: String

            if (handler != null) {
                val response = handler.handle(requestLine, this)
                statusCode = response.statusCode
                responseBody = response.body
            } else {
                statusCode = "404 Not Found"
                responseBody = "Not Found"
            }

            val bodyBytes = responseBody.toByteArray(Charsets.UTF_8)

            writer.println("HTTP/1.1 $statusCode")
            writer.println("Content-Type: application/json; charset=UTF-8")
            writer.println("Content-Length: ${bodyBytes.size}")
            writer.println("Connection: close")
            writer.println()
            writer.print(responseBody)
            writer.flush()

            socket.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error handling client $clientIp: ${e.message}")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        isCallListenerRegistered = false

        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
            multicastLock = null
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing MulticastLock: ${e.message}")
        }

        phoneStateReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (e: Exception) {
                Log.w(TAG, "Error unregistering PHONE_STATE receiver: ${e.message}")
            }
            phoneStateReceiver = null
        }

        udpDiscoveryServer?.stop()
        udpDiscoveryServer = null

        try {
            webDavServer?.stop()
            webDavServer = null
            Log.d(TAG, "WebDAV Server stopped.")
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping WebDAV Server: ${e.message}")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && telephonyCallback != null) {
            try {
                telephonyManager?.unregisterTelephonyCallback(telephonyCallback as TelephonyCallback)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            telephonyCallback = null
        } else if (legacyPhoneStateListener != null) {
            try {
                @Suppress("DEPRECATION")
                telephonyManager?.listen(legacyPhoneStateListener as PhoneStateListener, PhoneStateListener.LISTEN_NONE)
            } catch (e: Exception) {
                e.printStackTrace()
            }
            legacyPhoneStateListener = null
        }

        try {
            serverSocket?.close()
            serverSocket = null
        } catch (e: Exception) {
            e.printStackTrace()
        }
        serviceScope.cancel()
    }
}
