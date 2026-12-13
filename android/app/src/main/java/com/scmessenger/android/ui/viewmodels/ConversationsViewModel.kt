package com.scmessenger.android.ui.viewmodels

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.scmessenger.android.data.MeshRepository
import com.scmessenger.android.service.MeshEventBus
import com.scmessenger.android.service.MessageEvent
import com.scmessenger.android.ui.chat.DeliveryStateMapper
import com.scmessenger.android.ui.chat.DeliveryStatePresentation
import com.scmessenger.android.ui.chat.PendingDeliverySnapshot
import com.scmessenger.android.utils.PeerIdValidator
import com.scmessenger.android.utils.newestFirst
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * ViewModel for the conversations/chat list screen.
 *
 * Manages message history and conversation threads.
 */
@HiltViewModel
class ConversationsViewModel @Inject constructor(
    private val meshRepository: MeshRepository
) : ViewModel() {

    // Recent messages
    private val _messages = MutableStateFlow<List<uniffi.api.MessageRecord>>(emptyList())
    val messages: StateFlow<List<uniffi.api.MessageRecord>> = _messages.asStateFlow()

    // Grouped conversations (by peer)
    val conversations = messages.map { messageList ->
        messageList
            // FIELD-CURE E2: our own identity never appears as a conversation
            // thread, whatever flavor a record was stored under.
            .filter { record -> !meshRepository.isOwnIdentity(record.peerId) }
            .groupBy { record ->
                // One identity, one thread: fold public-key / identity_id /
                // libp2p spellings of the same peer into a single group.
                PeerIdValidator.threadKey(record.peerId) { meshRepository.canonicalContactIdPublic(it) }
            }
            // MSG-ORDER-002: locally-assigned timestamps only (see ChatViewModel);
            // senderTimestamp is provenance and must never drive ordering.
            .mapValues { (_, msgs) -> msgs.newestFirst() }
            .toList()
            .sortedByDescending { (_, msgs) -> msgs.firstOrNull()?.timestamp ?: 0u }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    // Loading state
    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    // Error state
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    // Stats — FIELD-CURE E3: DERIVED from the same messages flow that feeds
    // the conversation list (one home). The old implementation loaded core
    // HistoryStats once at init and never refreshed it, so the header sat at
    // 0/0/0/0 while the list below showed live conversations.
    val stats: StateFlow<com.scmessenger.android.utils.ConversationStats> =
        messages.map { com.scmessenger.android.utils.ConversationStats.fromMessages(it) }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = com.scmessenger.android.utils.ConversationStats.fromMessages(emptyList())
            )

    // Inbox count for badge display
    private val _inboxCount = MutableStateFlow(0u)
    val inboxCount: StateFlow<UInt> = _inboxCount.asStateFlow()

    // Blocked peers
    private val _blockedPeers = MutableStateFlow<List<uniffi.api.BlockedIdentity>>(emptyList())
    val blockedPeers: StateFlow<List<uniffi.api.BlockedIdentity>> = _blockedPeers.asStateFlow()

    init {
        loadMessages()
        loadBlockedPeers()
        loadInboxCount()

        // FIELD-CURE E2: when a peer/contact event lands (discovery, contact
        // add/accept), reload so thread keys re-resolve and two flavors of
        // the same human fold into one conversation.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            MeshEventBus.peerEvents.collect {
                loadMessages()
            }
        }

        // Listen for message updates (sent or received) to refresh the list
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            meshRepository.messageUpdates.collect {
                loadMessages()
            }
        }

        // Receipt/transport events can change delivery state without a new message
        // body; refresh to keep conversation badges and previews accurate.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            MeshEventBus.messageEvents.collect { event ->
                when (event) {
                    is MessageEvent.Delivered,
                    is MessageEvent.Failed -> loadMessages()
                    else -> Unit
                }
            }
        }
    }

    /**
     * Load recent messages.
     * FIX(Compose-crash): guard StateFlow emits with viewModelScope.isActive to prevent
     * SlotTable crash during onDestroy. Updating StateFlow after ViewModel is cleared
     * triggers recomposition while LayoutNodeSubcompositionsState is releasing, causing
     * ArrayIndexOutOfBounds via PrefetchHandleProvider.
     */
    fun loadMessages(limit: UInt = 100u) {
        if (!viewModelScope.isActive) {
            Timber.d("loadMessages skipped — ViewModelScope not active (destroyed)")
            return
        }
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                if (!viewModelScope.isActive) return@launch
                _isLoading.value = true
                _error.value = null

                val messageList = meshRepository.getRecentMessages(limit = limit)
                if (!viewModelScope.isActive) return@launch
                _messages.value = messageList
                _inboxCount.value = meshRepository.getInboxCount()

                Timber.d("Loaded ${messageList.size} messages")
            } catch (e: Exception) {
                if (!viewModelScope.isActive) return@launch
                _error.value = "Failed to load messages: ${e.message}"
                Timber.e(e, "Failed to load messages")
            } finally {
                if (viewModelScope.isActive) _isLoading.value = false
            }
        }
    }

    /**
     * Load conversation with specific peer.
     */
    fun loadConversation(peerId: String, limit: UInt = 100u): Flow<List<uniffi.api.MessageRecord>> {
        return flow {
            try {
                val messages = meshRepository.getConversation(peerId, limit)
                emit(messages)
                Timber.d("Loaded ${messages.size} messages for $peerId")
            } catch (e: Exception) {
                Timber.e(e, "Failed to load conversation")
                emit(emptyList())
            }
        }
    }

    /**
     * FIELD-LOG CURE L3 (#831): UI entry point for sending. The send runs in
     * [viewModelScope], which outlives the chat composition.
     *
     * The field failure (2026-12-10 12:00:32, traceId=3ce96b85): ChatScreen
     * launched the suspend [sendMessage] in rememberCoroutineScope(); when
     * the composition left mid-send, the whole repository send chain was
     * cancelled with LeftCompositionCancellationException and the message
     * only survived because the core outbox caught it. A send, once
     * initiated, must complete or fail on its own merits — the composition
     * lifecycle must never be able to cancel it. The outbox remains a
     * safety net for genuine transport failure, not the normal path.
     *
     * [onResult] is invoked on the main dispatcher (viewModelScope) with the
     * send outcome, so callers may update UI state from it directly.
     */
    fun sendMessageFromUi(peerId: String, content: String, onResult: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val success = sendMessage(peerId, content)
            onResult(success)
        }
    }

    /**
     * Send a message to a peer.
     */
    suspend fun sendMessage(peerId: String, content: String): Boolean {
        Timber.d("VIEWMODEL_SEND: Entered sendMessage method")
        return withContext(Dispatchers.IO) {
            try {
                Timber.d("VIEWMODEL_SEND: peerId='$peerId', contentLen=${content.length}")
                val normalizedPeerId = PeerIdValidator.normalize(peerId)
                Timber.d("VIEWMODEL_SEND: normalized='$normalizedPeerId'")

                // Call repository to handle encryption and transmission
                Timber.d("VIEWMODEL_SEND: Calling meshRepository.sendMessage")
                meshRepository.sendMessage(normalizedPeerId, content)
                Timber.d("VIEWMODEL_SEND: meshRepository.sendMessage completed")

                // Reload messages to show the sent message
                Timber.d("VIEWMODEL_SEND: Reloading messages")
                loadMessages()

                Timber.i("Message sent to $normalizedPeerId")
                true
            } catch (e: kotlinx.coroutines.CancellationException) {
                // FIELD-RCA3 CURE D2 (#830 c.7635824026): a cancelled send
                // (this ViewModel's scope died mid-flight) is not a send
                // failure and must not surface as a user-facing error;
                // the repository has already retained the message in the
                // pending outbox for retry. Propagate the cancellation.
                throw e
            } catch (e: Exception) {
                _error.value = "Failed to send message: ${e.message}"
                Timber.e(e, "Failed to send message")
                false
            } finally {
                Timber.d("VIEWMODEL_SEND: Exiting sendMessage method")
            }
        }
    }

    /**
     * Mark a message as delivered.
     */
    fun markDelivered(messageId: String) {
        viewModelScope.launch {
            try {
                meshRepository.markMessageDelivered(messageId)
                loadMessages()

                Timber.d("Message marked as delivered: $messageId")
            } catch (e: Exception) {
                Timber.e(e, "Failed to mark message as delivered")
            }
        }
    }

    /**
     * Clear conversation with a peer.
     */
    fun clearConversation(peerId: String) {
        viewModelScope.launch {
            try {
                meshRepository.clearConversation(peerId)
                loadMessages()

                Timber.i("Conversation cleared: $peerId")
            } catch (e: Exception) {
                _error.value = "Failed to clear conversation: ${e.message}"
                Timber.e(e, "Failed to clear conversation")
            }
        }
    }

    /**
     * Clear all message history.
     */
    fun clearAllHistory() {
        viewModelScope.launch {
            try {
                meshRepository.clearHistory()
                loadMessages()

                Timber.i("All history cleared")
            } catch (e: Exception) {
                _error.value = "Failed to clear history: ${e.message}"
                Timber.e(e, "Failed to clear history")
            }
        }
    }

    /**
     * Check if a peer can be messaged (exists in contacts or discovered peers).
     * AND-SEND-BTN-001: Benefiting from in-memory ID resolution cache.
     */
    fun isPeerAvailable(peerId: String): Boolean {
        val contact = getContactForPeer(peerId)
        if (contact != null) return true

        // Check discovered peers
        val discoveredPeers = meshRepository.discoveredPeers.value
        return discoveredPeers[peerId]?.publicKey != null
    }

    /**
     * Get peer info for adding to contacts quickly.
     */
    fun getPeerInfo(peerId: String): Pair<String, String>? {
        // Check discovered peers for public key (case-insensitive)
        val discovered = meshRepository.discoveredPeers.value.entries.firstOrNull {
            it.key.equals(peerId, ignoreCase = true)
        }?.value
        return discovered?.publicKey?.let { pubKey ->
            val nickname = discovered.nickname ?: peerId.take(8)
            pubKey to nickname
        }
    }

    /**
     * Block a peer by ID
     */
    fun blockPeer(peerId: String, reason: String? = null) {
        viewModelScope.launch {
            try {
                meshRepository.blockPeer(peerId, reason)
                loadBlockedPeers()
                Timber.i("Blocked peer: $peerId")
            } catch (e: Exception) {
                Timber.e(e, "Failed to block peer: $peerId")
            }
        }
    }

    /**
     * WS14: Mute notifications for a peer (blocks the peer).
     */
    fun mutePeer(peerId: String, reason: String? = null) {
        viewModelScope.launch {
            try {
                meshRepository.mutePeer(peerId, reason)
                loadBlockedPeers()
                Timber.i("Muted peer: $peerId")
            } catch (e: Exception) {
                Timber.e(e, "Failed to mute peer: $peerId")
            }
        }
    }

    /**
     * Unblock a peer by ID
     */
    fun unblockPeer(peerId: String) {
        viewModelScope.launch {
            try {
                meshRepository.unblockPeer(peerId)
                loadBlockedPeers()
                Timber.i("Unblocked peer: $peerId")
            } catch (e: Exception) {
                Timber.e(e, "Failed to unblock peer: $peerId")
            }
        }
    }

    /**
     * Block a peer AND delete all their stored messages (cascade purge).
     */
    fun blockAndDeletePeer(peerId: String, reason: String? = null) {
        viewModelScope.launch {
            try {
                meshRepository.blockAndDeletePeer(peerId, reason)
                loadBlockedPeers()
                loadMessages()
                Timber.i("Blocked and deleted peer: $peerId")
            } catch (e: Exception) {
                Timber.e(e, "Failed to block and delete peer: $peerId")
            }
        }
    }

    /**
     * Check if a peer is blocked
     */
    fun isBlocked(peerId: String): Boolean {
        // First check our reactive state if possible, fallback to repository
        val inList = _blockedPeers.value.any { it.peerId == peerId }
        if (inList) return true
        
        return try {
            meshRepository.isBlocked(peerId)
        } catch (e: Exception) {
            Timber.e(e, "Failed to check if peer is blocked: $peerId")
            false
        }
    }

    /**
     * Load blocked peers from repository.
     * FIX: isActive guard to prevent SlotTable crash on destroy (see loadMessages).
     */
    fun loadBlockedPeers() {
        if (!viewModelScope.isActive) {
            Timber.d("loadBlockedPeers skipped — ViewModelScope not active")
            return
        }
        viewModelScope.launch {
            try {
                if (!viewModelScope.isActive) return@launch
                val blocked = meshRepository.listBlockedPeers()
                if (!viewModelScope.isActive) return@launch
                _blockedPeers.value = blocked
                Timber.d("Loaded ${blocked.size} blocked peers")
            } catch (e: Exception) {
                if (!viewModelScope.isActive) return@launch
                Timber.e(e, "Failed to load blocked peers")
            }
        }
    }

    /**
     * Load inbox count for badge display.
     */
    private fun loadInboxCount() {
        viewModelScope.launch {
            try {
                _inboxCount.value = meshRepository.getInboxCount()
            } catch (e: Exception) {
                Timber.e(e, "Failed to load inbox count")
            }
        }
    }

    /**
     * Search messages.
     */
    fun searchMessages(query: String, limit: UInt = 50u): Flow<List<uniffi.api.MessageRecord>> {
        return flow {
            try {
                val results = meshRepository.searchMessages(query, limit)
                emit(results)
                Timber.d("Found ${results.size} messages matching '$query'")
            } catch (e: Exception) {
                Timber.e(e, "Failed to search messages")
                emit(emptyList())
            }
        }
    }

    /**
     * Get contact info for a peer (for displaying nickname).
     * Tries multiple lookup strategies to handle ID format mismatches:
     * 1. Direct lookup by peerId (canonicalized)
     * 2. Lookup by libp2p peer ID from discovered peers
     *
     * AND-SEND-BTN-001: The underlying canonicalContactId() now uses an in-memory
     * cache, so repeated calls for the same peer ID are fast and avoid FFI.
     */
    fun getContactForPeer(peerId: String): uniffi.api.Contact? {
        return try {
            // Strategy 1: Direct lookup (handles canonical ID resolution)
            val directLookup = meshRepository.getContact(peerId)
            if (directLookup != null) return directLookup

            // Strategy 2: Try looking up by libp2p peer ID from discovered peers
            val discoveredPeers = meshRepository.discoveredPeers.value
            val discovered = discoveredPeers.entries.firstOrNull { (key, info) ->
                PeerIdValidator.isSame(key, peerId) ||
                    info.peerId.equals(peerId, ignoreCase = true)
            }?.value

            // Try libp2p peer ID if available
            discovered?.libp2pPeerId?.let { libp2pId ->
                meshRepository.getContact(libp2pId)
            }
        } catch (e: Exception) {
            Timber.d("Failed to get contact for peer $peerId: ${e.message}")
            null
        }
    }

    /**
     * Clear error state.
     */
    fun clearError() {
        _error.value = null
    }

    fun resolveDeliveryState(
        message: uniffi.api.MessageRecord,
        nowEpochSec: Long = System.currentTimeMillis() / 1000
    ): DeliveryStatePresentation {
        // One outbox read per pending row: getPendingDeliverySnapshot carries
        // attemptCount, nextAttemptAtEpochSec AND the exhausted flag together,
        // so composition never pays a second (or third) synchronous file read.
        val info = meshRepository.getPendingDeliverySnapshot(message.id)
        val terminalFailureCode = meshRepository.getPendingTerminalFailureCode(message.id)
        val pending = info?.let {
            PendingDeliverySnapshot(
                attemptCount = it.attemptCount,
                nextAttemptAtEpochSec = it.nextAttemptAtEpochSec,
                terminalFailureCode = terminalFailureCode,
                exhausted = it.exhausted
            )
        }
        return DeliveryStateMapper.resolve(
            delivered = message.delivered,
            pending = pending,
            nowEpochSec = nowEpochSec
        )
    }
}
