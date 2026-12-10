package com.scmessenger.android.utils

/**
 * FIELD-CURE 2026-12-09 (E3): conversation header counters with ONE home.
 *
 * The header used to read core HistoryStats from a separate FFI store call
 * that was loaded once at ViewModel init and never refreshed, so it sat at
 * 0/0/0/0 while the conversation list below it (fed by the messages flow)
 * showed live conversations. The counters are now DERIVED from the exact
 * same message list the UI renders: one source, so the header can never
 * disagree with the list again.
 */
data class ConversationStats(
    val total: Int,
    val sent: Int,
    val received: Int,
    val delivered: Int,
    val undelivered: Int
) {
    companion object {
        fun fromMessages(messages: List<uniffi.api.MessageRecord>): ConversationStats {
            var sent = 0
            var received = 0
            var delivered = 0
            var undelivered = 0
            for (m in messages) {
                when (m.direction) {
                    uniffi.api.MessageDirection.SENT -> {
                        sent++
                        if (m.delivered) delivered++ else undelivered++
                    }
                    uniffi.api.MessageDirection.RECEIVED -> received++
                }
            }
            return ConversationStats(
                total = messages.size,
                sent = sent,
                received = received,
                delivered = delivered,
                undelivered = undelivered
            )
        }
    }
}
