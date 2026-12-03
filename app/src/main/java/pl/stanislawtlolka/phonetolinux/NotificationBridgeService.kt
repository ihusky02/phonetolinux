package pl.stanislawtlolka.phonetolinux.service

import android.app.Notification
import android.app.Person
import android.os.Build
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import java.util.Collections

/**
 * Notification listener service for Android.
 * Captures incoming SMS messages and voice call alerts from LineageOS 24.0
 * (`com.android.dialer`, `com.android.messaging`) as well as generic Android dialer/SMS apps,
 * and broadcasts them in real-time to the connected Linux desktop client via SSE.
 *
 * @author Stanisław Tlołka
 */
class NotificationBridgeService : NotificationListenerService() {

    companion object {
        private const val TAG = "NotificationBridge"
        private val activeCallNotificationKeys = Collections.synchronizedSet(mutableSetOf<String>())
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        super.onNotificationPosted(sbn)
        val notification = sbn?.notification ?: return
        val packageName = sbn.packageName ?: return
        val extras = notification.extras ?: Bundle.EMPTY

        val isGroupSummary = (notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0
        val isOngoing = (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0
        val hasFullScreenIntent = notification.fullScreenIntent != null
        val channelId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) notification.channelId else null

        val (resolvedSender, resolvedText) = extractSenderAndText(extras)

        val kind = LineageNotificationClassifier.classify(
            packageName = packageName,
            channelId = channelId,
            category = notification.category,
            isGroupSummary = isGroupSummary,
            isOngoing = isOngoing,
            hasFullScreenIntent = hasFullScreenIntent,
            title = resolvedSender,
            text = resolvedText
        )

        Log.d(
            TAG,
            "Posted pkg=$packageName ch=$channelId cat=${notification.category} kind=$kind title=$resolvedSender"
        )

        when (kind) {
            LineageNotificationClassifier.NotificationKind.INCOMING_SMS -> {
                if (resolvedText.isNotBlank()) {
                    val sender = resolvedSender.ifBlank { "SMS" }
                    PhoneServerService.broadcastSms(sender = sender, message = resolvedText)
                }
            }

            LineageNotificationClassifier.NotificationKind.INCOMING_CALL -> {
                activeCallNotificationKeys.add(sbn.key)
                val callerInfo = extractCallPersonName(extras)
                    ?.takeIf { it.isNotBlank() }
                    ?: resolvedSender.ifBlank { "Unknown" }
                PhoneServerService.updateLastKnownCaller(callerInfo)
                PhoneServerService.broadcastCallEvent(event = "incoming_call", number = callerInfo)
            }

            LineageNotificationClassifier.NotificationKind.ONGOING_CALL -> {
                val isNewOngoing = activeCallNotificationKeys.add(sbn.key)
                if (isNewOngoing) {
                    val callerInfo = extractCallPersonName(extras)
                        ?.takeIf { it.isNotBlank() }
                        ?: resolvedSender
                    if (callerInfo.isNotBlank()) {
                        PhoneServerService.updateLastKnownCaller(callerInfo)
                    }
                    PhoneServerService.broadcastCallEvent(event = "call_active", number = callerInfo)
                }
            }

            LineageNotificationClassifier.NotificationKind.NONE -> Unit
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        super.onNotificationRemoved(sbn)
        val key = sbn?.key ?: return
        // Only broadcast call_ended when an actual tracked ringing/ongoing call notification is removed
        if (activeCallNotificationKeys.remove(key)) {
            Log.d(TAG, "Tracked call notification removed: $key")
            PhoneServerService.clearLastKnownCaller()
            PhoneServerService.broadcastCallEvent(event = "call_ended", number = "")
        }
    }

    /**
     * Extracts sender and message body with support for Android MessagingStyle (`EXTRA_MESSAGES`),
     * which is used by LineageOS `com.android.messaging` and Google Messages.
     */
    private fun extractSenderAndText(extras: Bundle): Pair<String, String> {
        val defaultTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
            ?.takeIf { it.isNotBlank() }
            ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            ?: ""

        val defaultText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            ?.takeIf { it.isNotBlank() }
            ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: ""

        try {
            @Suppress("DEPRECATION")
            val rawMessages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
            if (!rawMessages.isNullOrEmpty()) {
                val lastBundle = rawMessages.lastOrNull() as? Bundle
                if (lastBundle != null) {
                    val msgText = lastBundle.getCharSequence("text")?.toString().orEmpty()
                    val personSender = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        @Suppress("DEPRECATION")
                        (lastBundle.getParcelable("sender_person") as? Person)?.name?.toString()
                    } else {
                        null
                    }
                    val msgSender = personSender
                        ?.takeIf { it.isNotBlank() }
                        ?: lastBundle.getCharSequence("sender")?.toString()?.takeIf { it.isNotBlank() }
                        ?: defaultTitle

                    if (msgText.isNotBlank()) {
                        return Pair(msgSender, msgText)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed parsing EXTRA_MESSAGES, falling back to title/text: ${e.message}")
        }

        return Pair(defaultTitle, defaultText)
    }

    /**
     * Extracts caller display name from Android 12+ CallStyle (`Notification.EXTRA_CALL_PERSON`),
     * used by LineageOS 24.0 `com.android.dialer` on Android 17.
     */
    private fun extractCallPersonName(extras: Bundle): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                @Suppress("DEPRECATION")
                val person = extras.getParcelable(Notification.EXTRA_CALL_PERSON) as? Person
                val name = person?.name?.toString()?.trim()
                if (!name.isNullOrEmpty()) return name
            } catch (e: Exception) {
                Log.w(TAG, "Failed extracting EXTRA_CALL_PERSON: ${e.message}")
            }
        }
        return null
    }
}
