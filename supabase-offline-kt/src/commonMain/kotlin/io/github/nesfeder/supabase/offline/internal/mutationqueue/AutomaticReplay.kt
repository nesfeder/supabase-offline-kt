// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
@file:OptIn(ExperimentalAtomicApi::class)

package io.github.nesfeder.supabase.offline.internal.mutationqueue

import io.github.nesfeder.supabase.offline.NetworkStatus
import io.github.nesfeder.supabase.offline.internal.isNetworkOrConnectivityFailure
import io.github.nesfeder.supabase.offline.internal.logging.EngineLogger
import io.github.nesfeder.supabase.offline.internal.retryAfterOrNull
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs the replay passes the engine starts on its own, coalesced and backed off: after a write is
 * queued behind pending ones, after a write sent, refused or discarded leaves more pending, after a
 * rejected write is retried, when the session settles into an identity with mutations queued, when
 * the network comes back, once when a client without Auth opens with mutations queued, and, with
 * [retriesFailures], after a send that failed for a reason that may pass.
 *
 * - **Coalesced:** requests are conflated. At most one pass runs and at most one more is waiting,
 *   however many requests arrive meanwhile, so a burst of writes queued behind the head starts one
 *   pass, not one per write.
 * - **One attempt:** a pass makes one attempt at the head of the queue, and none runs while network
 *   access is off.
 * - **Tried again:** with [retriesFailures], a pass that stopped on a failure that may pass, and a
 *   write sent at once that such a failure left queued ([sendFailed]), ask for the next pass once
 *   the wait below is over, unless the monitor says offline by then: the network coming back asks
 *   then. A pass that finds nothing queued ends it, so an empty queue starts no timer. Such a pass
 *   is told so, and one that stops at a write that is not the timer's to send again
 *   ([SyncStop.MayAddRowsAgain]) ends it too, leaving the wait as long as it had grown for the next
 *   failure.
 * - **Behind another sender:** a pass that stops because the app's sync, or a write's own send, has
 *   the head of the queue on the wire waits for it to let go and runs again, since that sender may
 *   not send what was queued behind it. When that send failed, no pass runs before the wait below.
 * - **One failed attempt per offline period:** while the monitor says offline a pass still runs,
 *   because a monitor can be wrong; once one fails for want of a connection, no more run, and none
 *   grows the wait, until the network comes back, the session settles or the app syncs (each calls
 *   [allowAnOfflineAttempt], whether or not it asks for a pass), or a pass runs while the monitor
 *   does not say offline. A wrong monitor costs nothing while requests reach the server; after one
 *   fails for want of a connection, queued writes wait for the monitor, the session or the app's
 *   sync.
 * - **Backed off:** after a pass that stopped on a failure that may pass, the next pass waits —
 *   [initialBackoff], doubling up to [maxBackoff] — and a pass that ends any other way resets the
 *   wait. So a write the server keeps failing is not hammered by every write queued behind it. A
 *   `Retry-After` the server sent with the failure makes the wait at least that long, up to
 *   [maxRetryAfter]. Up to a quarter of the backoff is added to each wait, by chance, so the
 *   devices one outage stopped do not come back at once.
 * - **Cut short by an edge:** a reconnection or a settled session ([requestPassOnEdge]) ends the
 *   wait at once and resets it, but never before a server's `Retry-After` has passed.
 *
 * The app's `autoSync` switch stops the session-settle, connectivity and open triggers, never the
 * write-path ones: with write-ahead an online write returns `Queued` whenever anything of its
 * identity is pending ahead of it, and only those passes send it. So the switch is at each trigger,
 * not in this class.
 *
 * @property scope Hosts the worker; canceling it stops the trigger.
 * @property engineLogger Where a pass that throws is logged.
 * @property initialBackoff The wait after the first failed pass.
 * @property maxBackoff The longest wait.
 * @property maxRetryAfter The longest wait a server's `Retry-After` can ask for.
 * @property clock The time a `Retry-After` date is read against.
 * @property networkStatus The network as the client sees it now: no pass runs while it is
 *   [NetworkStatus.DISABLED], and one failed attempt per offline period while it is
 *   [NetworkStatus.OFFLINE].
 * @property retriesFailures Whether a failed send asks for the next pass by itself.
 * @property chance A number from 0 to 1, drawn for each wait: how much of the quarter it adds.
 * @property awaitOtherSenders Waits for the sender a pass stopped at to let go.
 * @property pass Runs one replay pass, told whether only a wait's end asked for it.
 */
internal class AutomaticReplay(
    private val scope: CoroutineScope,
    private val engineLogger: EngineLogger,
    private val initialBackoff: Duration = 1.seconds,
    private val maxBackoff: Duration = 60.seconds,
    private val maxRetryAfter: Duration = 1.hours,
    private val clock: Clock = Clock.System,
    private val networkStatus: () -> NetworkStatus = { NetworkStatus.UNKNOWN },
    private val retriesFailures: Boolean = false,
    private val chance: () -> Double = { 0.0 },
    private val awaitOtherSenders: suspend () -> Unit = {},
    private val pass: suspend (isTimed: Boolean) -> SyncReport,
) {

    private val requests = Channel<Unit>(Channel.CONFLATED)

    /** A reconnection or a settled session since the last pass began: it cuts a wait short. */
    private val edges = Channel<Unit>(Channel.CONFLATED)

    /** The failure of the last write sent outside [pass], until a wait answers it. */
    private val failures = Channel<Throwable>(Channel.CONFLATED)

    /** Whether a write sent outside [pass] failed since the last pass began. */
    private val otherSendFailed = AtomicBoolean(false)

    /**
     * Set when a pass made while the monitor said offline failed for want of a connection: no more
     * run in this offline period.
     */
    private val offlineAttemptFailed = AtomicBoolean(false)

    /** Whether anything but a wait's end asked for a pass since the last one was taken up. */
    private val asked = AtomicBoolean(false)

    private val worker = scope.launch(start = CoroutineStart.LAZY) { runPasses() }

    /** Asks for a pass. Returns at once; the pass runs in [scope]. */
    fun requestPass() {
        asked.store(true)
        requests.trySend(Unit)
        worker.start()
    }

    /**
     * Asks for a pass as the network comes back or the session settles. It ends at once the wait a
     * failed pass left, never one a server's `Retry-After` asked for. Returns at once.
     */
    fun requestPassOnEdge() {
        edges.trySend(Unit)
        requestPass()
    }

    /**
     * Tells of a send made outside [pass], a write's own or the app's sync, that [cause] left
     * queued: with [retriesFailures] a pass follows after the wait a failed pass is given. Returns
     * at once.
     */
    fun sendFailed(cause: Throwable) {
        otherSendFailed.store(true)
        if (!retriesFailures || isKnownOffline()) return
        failures.trySend(cause)
        worker.start()
    }

    /** Whether a send now would fail: the monitor says offline, or network access is off. */
    private fun isKnownOffline(): Boolean =
        when (networkStatus()) {
            NetworkStatus.OFFLINE,
            NetworkStatus.DISABLED -> true
            NetworkStatus.ONLINE,
            NetworkStatus.UNKNOWN -> false
        }

    /**
     * Starts a new offline period: the next pass asked for while the monitor says offline runs. The
     * app's sync, a reconnection and a settled session call it, whether or not a pass follows.
     */
    fun allowAnOfflineAttempt() {
        offlineAttemptFailed.store(false)
    }

    private suspend fun runPasses() {
        var backoff = Duration.ZERO
        while (true) {
            val failedSend =
                select<Throwable?> {
                    // First, so that a request made meanwhile does not go before its wait
                    failures.onReceive { cause -> cause }
                    requests.onReceive { null }
                }
            if (failedSend != null) {
                backoff = waitOut(grown(backoff), retryAfterOf(failedSend))
                if (!isKnownOffline()) requests.trySend(Unit)
                continue
            }
            val isTimed = !asked.exchange(false)
            // The pass about to run answers any edge so far, and the wait starts over after it
            if (edges.tryReceive().isSuccess) {
                backoff = Duration.ZERO
                offlineAttemptFailed.store(false)
            }
            val monitorSaysOffline =
                when (networkStatus()) {
                    NetworkStatus.DISABLED -> continue
                    NetworkStatus.OFFLINE -> if (offlineAttemptFailed.load()) continue else true
                    NetworkStatus.ONLINE,
                    NetworkStatus.UNKNOWN -> {
                        offlineAttemptFailed.store(false)
                        false
                    }
                }
            otherSendFailed.store(false)
            val report = passOrNull(isTimed)
            if (report?.stop == SyncStop.HeadInFlight) {
                awaitOtherSenders()
                // A failure asked for its own wait above, or, with nothing to retry it, for none
                if (!otherSendFailed.load()) {
                    if (!isTimed) asked.store(true)
                    requests.trySend(Unit)
                }
                continue
            }
            // Only another request sends that write: the next failure's wait goes on growing
            if (report?.stop == SyncStop.MayAddRowsAgain) continue
            // The monitor was right: wait for it, an edge or the app, and grow no wait meanwhile
            if (monitorSaysOffline && report?.failedForWantOfAConnection() == true) {
                offlineAttemptFailed.store(true)
                continue
            }
            val failed = report == null || report.stop.isWorthWaitingOut()
            val cause = (report?.stop as? SyncStop.TransientFailure)?.cause
            backoff = waitOut(if (failed) grown(backoff) else Duration.ZERO, retryAfterOf(cause))
            if (failed && retriesFailures && !isKnownOffline()) requests.trySend(Unit)
        }
    }

    /** The backoff after one more failure than [backoff] follows. */
    private fun grown(backoff: Duration): Duration =
        if (backoff == Duration.ZERO) initialBackoff else minOf(backoff * 2, maxBackoff)

    /**
     * Waits for [backoff] and a chance part of it, and at least for [serverAskedFor], which an edge
     * does not cut short as it does the rest. A send that fails meanwhile with a `Retry-After` of
     * its own starts the server's part again with it.
     *
     * @return the backoff the next failure grows: none after an edge.
     */
    private suspend fun waitOut(backoff: Duration, serverAskedFor: Duration?): Duration {
        val chancePart = backoff * CHANCE_SHARE * chance()
        var asked = serverAskedFor
        while (true) {
            val askedAgain = asked?.let { wait -> withTimeoutOrNull(wait) { nextRetryAfter() } }
            if (askedAgain != null) {
                asked = askedAgain
                continue
            }
            val rest = maxOf(backoff - (asked ?: Duration.ZERO), Duration.ZERO) + chancePart
            if (rest == Duration.ZERO) return backoff
            when (val end = withTimeoutOrNull(rest) { edgeOrRetryAfter() }) {
                null -> return backoff
                WaitEnd.Edge -> return Duration.ZERO
                is WaitEnd.AskedFor -> asked = end.wait
            }
        }
    }

    /** What ends the part of a wait that is not the server's. */
    private sealed interface WaitEnd {
        /** The network came back or the session settled. */
        data object Edge : WaitEnd

        /** The server asked another send to wait for [wait]. */
        data class AskedFor(val wait: Duration) : WaitEnd
    }

    private suspend fun edgeOrRetryAfter(): WaitEnd {
        while (true) {
            select<WaitEnd?> {
                    edges.onReceive { WaitEnd.Edge }
                    failures.onReceive { cause -> retryAfterOf(cause)?.let(WaitEnd::AskedFor) }
                }
                ?.let { end ->
                    return end
                }
        }
    }

    /** The wait the server asks for with the next send outside [pass] that fails with one. */
    private suspend fun nextRetryAfter(): Duration {
        while (true) retryAfterOf(failures.receive())?.let { asked ->
            return asked
        }
    }

    /** One pass's report, or `null` when it threw: logged, and waited out as a failure. */
    private suspend fun passOrNull(isTimed: Boolean): SyncReport? =
        try {
            pass(isTimed)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            engineLogger.warning {
                "Background mutation replay failed: ${failure::class.simpleName}"
            }
            null
        }

    /** The wait the server asked for with [failure], if any, up to [maxRetryAfter]. */
    private fun retryAfterOf(failure: Throwable?): Duration? =
        failure
            ?.retryAfterOrNull { clock.now().toEpochMilliseconds() }
            ?.let { asked -> minOf(asked, maxRetryAfter) }

    /** Whether the pass stopped because the network could not be reached. */
    private fun SyncReport.failedForWantOfAConnection(): Boolean =
        (stop as? SyncStop.TransientFailure)?.cause?.isNetworkOrConnectivityFailure() == true

    /** Whether a pass that stopped this way stopped on a failure worth waiting out. */
    private fun SyncStop?.isWorthWaitingOut(): Boolean =
        this is SyncStop.TransientFailure || this is SyncStop.HeldBehindEarlierMutations

    private companion object {
        /** How much of a backoff chance may add to it. */
        const val CHANCE_SHARE = 0.25
    }
}
