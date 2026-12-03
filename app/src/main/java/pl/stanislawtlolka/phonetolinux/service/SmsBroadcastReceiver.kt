package pl.stanislawtlolka.phonetolinux.service

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.Telephony
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * BroadcastReceiver for incoming SMS messages (`SMS_RECEIVED`).
 * Complements NotificationBridgeService on LineageOS 24.0 (`com.android.messaging`) so messages
 * are still relayed to Linux Desktop immediately when Messaging is open in the foreground
 * or notification previews are hidden. Deduplication is handled by PhoneServerService.
 */
class SmsBroadcastReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "SmsBroadcastReceiver"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        try {
            val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
            if (messages.isNullOrEmpty()) return

            // Group multipart SMS segments by originating address
            val grouped = LinkedHashMap<String, StringBuilder>()
            for (sms in messages) {
                val address = sms.displayOriginatingAddress ?: sms.originatingAddress ?: continue
                val body = sms.displayMessageBody ?: sms.messageBody ?: ""
                grouped.getOrPut(address) { StringBuilder() }.append(body)
            }

            for ((address, bodyBuilder) in grouped) {
                val fullBody = bodyBuilder.toString()
                if (fullBody.isBlank()) continue

                val displaySender = resolveContactName(context, address) ?: address
                Log.d(TAG, "Received SMS broadcast from $displaySender (addr=$address)")
                PhoneServerService.broadcastSms(sender = displaySender, message = fullBody)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error processing incoming SMS broadcast: ${e.message}", e)
        }
    }

    private fun resolveContactName(context: Context, phoneNumber: String): String? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }

        return try {
            val lookupUri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(phoneNumber)
            )
            context.contentResolver.query(
                lookupUri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Contact lookup failed for $phoneNumber: ${e.message}")
            null
        }
    }
}
