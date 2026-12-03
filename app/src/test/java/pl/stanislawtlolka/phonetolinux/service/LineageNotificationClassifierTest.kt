package pl.stanislawtlolka.phonetolinux.service

import org.junit.Assert.assertEquals
import org.junit.Test

class LineageNotificationClassifierTest {

    @Test
    fun lineageDialerIncomingCallChannel_isIncomingCall() {
        val result = LineageNotificationClassifier.classify(
            packageName = "com.android.dialer",
            channelId = "phone_incoming_call",
            category = "call",
            isGroupSummary = false,
            isOngoing = true,
            hasFullScreenIntent = true,
            title = "Jan Kowalski",
            text = "Przychodzące połączenie"
        )
        assertEquals(LineageNotificationClassifier.NotificationKind.INCOMING_CALL, result)
    }

    @Test
    fun lineageDialerOngoingCallChannel_isOngoingCallNotIncoming() {
        val result = LineageNotificationClassifier.classify(
            packageName = "com.android.dialer",
            channelId = "phone_ongoing_call",
            category = "call",
            isGroupSummary = false,
            isOngoing = true,
            hasFullScreenIntent = false,
            title = "Jan Kowalski",
            text = "00:15"
        )
        assertEquals(LineageNotificationClassifier.NotificationKind.ONGOING_CALL, result)
    }

    @Test
    fun lineageDialerMissedCallChannel_isIgnored() {
        val result = LineageNotificationClassifier.classify(
            packageName = "com.android.dialer",
            channelId = "phone_missed_call",
            category = "missed_call",
            isGroupSummary = false,
            isOngoing = false,
            hasFullScreenIntent = false,
            title = "Nieodebrane połączenie",
            text = "+48 500 600 700"
        )
        assertEquals(LineageNotificationClassifier.NotificationKind.NONE, result)
    }

    @Test
    fun lineageMessagingNotification_isIncomingSms() {
        val result = LineageNotificationClassifier.classify(
            packageName = "com.android.messaging",
            channelId = "messaging_channel",
            category = "msg",
            isGroupSummary = false,
            isOngoing = false,
            hasFullScreenIntent = false,
            title = "Anna",
            text = "Hej, jesteś przy komputerze?"
        )
        assertEquals(LineageNotificationClassifier.NotificationKind.INCOMING_SMS, result)
    }

    @Test
    fun lineageMessagingGroupSummary_isIgnored() {
        val result = LineageNotificationClassifier.classify(
            packageName = "com.android.messaging",
            channelId = "messaging_channel",
            category = "msg",
            isGroupSummary = true,
            isOngoing = false,
            hasFullScreenIntent = false,
            title = "3 nowe wiadomości",
            text = "Anna, Marek"
        )
        assertEquals(LineageNotificationClassifier.NotificationKind.NONE, result)
    }
}
