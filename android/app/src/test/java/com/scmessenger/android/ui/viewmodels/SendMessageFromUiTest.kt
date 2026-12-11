package com.scmessenger.android.ui.viewmodels

import com.scmessenger.android.data.MeshRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * FIELD-LOG CURE L3 (#831): send-path cancellation pins.
 *
 * Field trace (2026-12-10 12:00:32): a message to the farm peer failed at
 * SmartTransportRouter with LeftCompositionCancellationException and sat
 * undelivered in the core outbox. Cause: ChatScreen launched the suspend
 * send in rememberCoroutineScope() — the composition scope — so leaving
 * the screen cancelled the repository send mid-flight.
 *
 * The cure routes UI sends through ConversationsViewModel.sendMessageFromUi,
 * which launches in viewModelScope. This test pins the property: cancelling
 * the caller's (composition) scope after the send starts does NOT cancel
 * the send — it completes on its own merits and reports through onResult.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SendMessageFromUiTest {

    private lateinit var repository: MeshRepository

    @Before
    fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        repository = mockk(relaxed = true)
        every { repository.messageUpdates } returns MutableSharedFlow()
        every { repository.getRecentMessages(any(), any()) } returns emptyList()
        every { repository.getInboxCount() } returns 0u
        every { repository.listBlockedPeers() } returns emptyList()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `send completes even when the calling composition scope is cancelled mid-flight`() = runBlocking {
        val sendStarted = CompletableDeferred<Unit>()
        val sendRelease = CompletableDeferred<Unit>()
        val sendFinished = CompletableDeferred<Unit>()
        coEvery { repository.sendMessage(any(), any()) } coAnswers {
            sendStarted.complete(Unit)
            sendRelease.await() // in flight until the test releases it
            sendFinished.complete(Unit)
        }

        val viewModel = ConversationsViewModel(repository)

        // The caller-side scope stands in for the composition scope the old
        // code launched the send in. The new API is invoked from it, then
        // it is cancelled — the user leaving the chat screen mid-send.
        val compositionScope = CoroutineScope(Job() + Dispatchers.Unconfined)
        val result = CompletableDeferred<Boolean>()
        compositionScope.launch {
            viewModel.sendMessageFromUi("peer-farm", "Xander?") { success ->
                result.complete(success)
            }
        }
        compositionScope.cancel()

        withTimeout(5_000) { sendStarted.await() }
        // The send is in flight in the repository. Release it: it must
        // finish normally and report success — never a cancellation.
        sendRelease.complete(Unit)

        assertTrue(
            "repository send must run to completion, not be cancelled with the composition",
            withTimeout(5_000) { sendFinished.await(); true }
        )
        assertEquals(
            "onResult must report the send's own outcome (success)",
            true,
            withTimeout(5_000) { result.await() }
        )
    }

    @Test
    fun `send failure is reported through onResult not thrown into the caller scope`() = runBlocking {
        coEvery { repository.sendMessage(any(), any()) } throws
            IllegalStateException("no route to peer")

        val viewModel = ConversationsViewModel(repository)
        val result = CompletableDeferred<Boolean>()
        viewModel.sendMessageFromUi("peer-farm", "hello") { success ->
            result.complete(success)
        }
        assertEquals(false, withTimeout(5_000) { result.await() })
    }
}
