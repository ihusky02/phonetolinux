package pl.stanislawtlolka.phonetolinux.service

/**
 * Pure classification logic for status-bar notifications, tuned specifically for
 * LineageOS 24.0 (Android 17) preinstalled packages (`com.android.dialer` with channels
 * `phone_incoming_call` / `phone_ongoing_call` / `phone_missed_call` and
 * `com.android.messaging` with `messaging_channel`), while preserving compatibility
 * with other AOSP/third-party dialers and SMS apps.
 */
object LineageNotificationClassifier {

    enum class NotificationKind {
        NONE,
        INCOMING_SMS,
        INCOMING_CALL,
        ONGOING_CALL
    }

    private val KNOWN_SMS_PACKAGES = setOf(
        "com.android.messaging",              // LineageOS / AOSP Messaging
        "com.google.android.apps.messaging",  // Google Messages
        "com.android.mms",                    // Legacy AOSP MMS
        "org.fossify.messages",               // Fossify Messages
        "com.simplemobiletools.smsmessenger", // Simple SMS
        "com.moez.QKSMS",                     // QKSMS
        "dev.octoshrimpy.quik"                // QUIK SMS
    )

    private val KNOWN_DIALER_PACKAGES = setOf(
        "com.android.dialer",                 // LineageOS / AOSP Dialer
        "com.google.android.dialer",          // Google Phone
        "com.android.server.telecom",         // Android Telecom
        "com.android.incallui",               // Stock InCallUI
        "org.fossify.phone",                  // Fossify Phone
        "com.simplemobiletools.dialer"        // Simple Dialer
    )

    private val MISSED_OR_NON_CALL_KEYWORDS = listOf(
        "missed", "nieodebrane", "nieodebr", "verpasst", "manqué", "пропущ",
        "voicemail", "poczta głosowa", "recording", "nagrywanie", "blocked", "zablokow"
    )

    private val ONGOING_CALL_KEYWORDS = listOf(
        "ongoing", "trwające", "trwa", "active call", "aktywne połączenie",
        "dialing", "wybieranie", "calling", "łączenie", "on hold", "wstrzymane"
    )

    private val INCOMING_CALL_KEYWORDS = listOf(
        "incoming", "przychodzące", "połączenie przychodzące", "eingehend", "appel entrant", "входящий"
    )

    fun isSmsPackage(packageName: String): Boolean {
        val lower = packageName.lowercase()
        return packageName in KNOWN_SMS_PACKAGES ||
            lower.contains("messaging") ||
            lower.contains("sms") ||
            lower.endsWith(".mms")
    }

    fun isDialerPackage(packageName: String): Boolean {
        val lower = packageName.lowercase()
        return packageName in KNOWN_DIALER_PACKAGES ||
            lower.contains("dialer") ||
            lower.contains("telecom") ||
            lower.contains("incallui") ||
            lower.endsWith(".phone")
    }

    fun classify(
        packageName: String,
        channelId: String?,
        category: String?,
        isGroupSummary: Boolean,
        isOngoing: Boolean,
        hasFullScreenIntent: Boolean,
        title: String,
        text: String
    ): NotificationKind {
        // Ignore Android group summary notifications ("3 new messages", etc.) and progress notifications
        if (isGroupSummary || category == "progress") {
            return NotificationKind.NONE
        }

        val channel = channelId?.lowercase().orEmpty()
        val combinedText = "$title $text".lowercase()

        // 1. Call notifications (check dialer packages before SMS)
        if (isDialerPackage(packageName)) {
            // Explicitly ignore LineageOS missed call, voicemail, and call recording channels
            if (channel.contains("missed") ||
                channel.contains("voicemail") ||
                channel.contains("record") ||
                channel.contains("spam") ||
                category == "missed_call"
            ) {
                return NotificationKind.NONE
            }

            // LineageOS com.android.dialer exact channels
            if (channel == "phone_incoming_call" || channel.contains("incoming_call")) {
                return NotificationKind.INCOMING_CALL
            }
            if (channel == "phone_ongoing_call" || channel.contains("ongoing_call")) {
                return NotificationKind.ONGOING_CALL
            }

            // Filter out missed call / voicemail / recording notifications on other dialers
            if (MISSED_OR_NON_CALL_KEYWORDS.any { combinedText.contains(it) }) {
                return NotificationKind.NONE
            }

            // Explicit incoming call cues
            if (hasFullScreenIntent || INCOMING_CALL_KEYWORDS.any { combinedText.contains(it) }) {
                return NotificationKind.INCOMING_CALL
            }

            // Explicit ongoing call cues
            if (ONGOING_CALL_KEYWORDS.any { combinedText.contains(it) }) {
                return NotificationKind.ONGOING_CALL
            }

            // Generic CATEGORY_CALL fallback: ongoing without full-screen intent is active, otherwise incoming
            if (category == "call") {
                return if (isOngoing) NotificationKind.ONGOING_CALL else NotificationKind.INCOMING_CALL
            }

            return NotificationKind.NONE
        }

        // 2. SMS notifications
        if (isSmsPackage(packageName)) {
            if (isOngoing || text.isBlank()) {
                return NotificationKind.NONE
            }
            // Ignore LineageOS Messaging delivery/sending status or error notifications without real body
            if (channel.contains("status") || channel.contains("background")) {
                return NotificationKind.NONE
            }
            return NotificationKind.INCOMING_SMS
        }

        return NotificationKind.NONE
    }
}
