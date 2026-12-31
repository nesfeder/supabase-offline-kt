// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
package io.github.nesfeder.supabase.offline.internal.mutationqueue

import io.github.nesfeder.supabase.offline.MutationOperation
import kotlin.time.Instant
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * What the server said when it refused a write, as data rather than an exception so it survives a
 * restart. The fields are PostgREST's error fields.
 *
 * @property status The HTTP status.
 * @property code The Postgres SQLSTATE or PostgREST error code, when the server sent one.
 * @property message The server's message.
 * @property details The server's details, when it sent any.
 * @property hint The server's hint, when it sent one.
 */
internal data class ServerError(
    val status: Int,
    val code: String?,
    val message: String,
    val details: String?,
    val hint: String?,
)

/**
 * A write the server refused for good (or the engine refused to send), kept until the app dismisses
 * or retries it.
 *
 * @property id The id the write had in the queue.
 * @property table The table the write targeted.
 * @property operation What the write did.
 * @property createdAt When the write was queued.
 * @property rowKeys As for [PendingMutation.rowKeys].
 * @property body The write's body, or `null` for a DELETE, a body that no longer parses, or a body
 *   too large to keep on the rejected list (see [bodyOmittedChars]).
 * @property serverError The server's refusal, or `null` when the engine refused it locally (a body
 *   that no longer parses, or a filter that cannot be replayed faithfully).
 * @property message A human-readable reason.
 * @property rejectedAt When the write was refused.
 * @property bodyOmittedChars The size of the body when it was too large to keep on the rejected
 *   list and was dropped from it, or `null` when it was kept. Such a write cannot be retried.
 * @property setAsideWith [StoredRejection.setAsideWith].
 */
internal data class RejectedMutation(
    val id: Long,
    val table: String,
    val operation: MutationOperation,
    val createdAt: Instant,
    val rowKeys: List<JsonObject>,
    val body: JsonElement?,
    val serverError: ServerError?,
    val message: String,
    val rejectedAt: Instant,
    val bodyOmittedChars: Int? = null,
    val setAsideWith: Long? = null,
)

/**
 * The result of one replay pass. Every count is the current identity's: another identity's writes
 * are neither sent nor counted.
 *
 * @property syncedCount Writes the server accepted in this pass.
 * @property rejected Writes refused in this pass, now on the rejected list.
 * @property remainingCount The current identity's writes still pending once the pass ended, within
 *   its scope (one table or every table). When the identity could not be told, every pending write.
 * @property stop Why the pass ended before the queue was empty, or `null` when it ran to the end.
 * @property alreadyOnServerCount Of [syncedCount], the writes the server already held: an earlier
 *   send whose answer was lost had arrived.
 * @property conflictsResolvedCount Of [syncedCount], the guarded writes whose row moved on the
 *   server, settled by the conflict policy and sent again.
 * @property conflictsKeptServerCount Guarded writes dropped because the policy let the server's row
 *   stand.
 * @property conflicted Guarded writes parked in this pass, now on the conflicted list.
 * @property rejectedUploads Queued uploads refused in this pass, now on the rejected list, as
 *   stored; [rejected] holds the row writes only.
 */
internal data class SyncReport(
    val syncedCount: Int,
    val rejected: List<RejectedMutation>,
    val remainingCount: Int,
    val stop: SyncStop?,
    val alreadyOnServerCount: Int = 0,
    val conflictsResolvedCount: Int = 0,
    val conflictsKeptServerCount: Int = 0,
    val conflicted: List<StoredConflict> = emptyList(),
    val rejectedUploads: List<StoredRejection> = emptyList(),
) {
    /** This report and [later]'s, as one: counts summed, what remains and why from [later]. */
    fun followedBy(later: SyncReport): SyncReport =
        SyncReport(
            syncedCount = syncedCount + later.syncedCount,
            rejected = rejected + later.rejected,
            remainingCount = later.remainingCount,
            stop = later.stop,
            alreadyOnServerCount = alreadyOnServerCount + later.alreadyOnServerCount,
            conflictsResolvedCount = conflictsResolvedCount + later.conflictsResolvedCount,
            conflictsKeptServerCount = conflictsKeptServerCount + later.conflictsKeptServerCount,
            conflicted = conflicted + later.conflicted,
            rejectedUploads = rejectedUploads + later.rejectedUploads,
        )
}

/** Why a replay pass ended with writes still pending. */
internal sealed interface SyncStop {

    /**
     * The session did not settle (signed in, or signed out) within the bounded wait, so nothing was
     * sent: a replay now could go out as the wrong identity.
     */
    data object SessionNotReady : SyncStop

    /**
     * The identity a request would go out as could not be told (the session restoring or
     * refreshing), at the start of the pass or before a request, so nothing more was sent.
     */
    data object IdentityUnknown : SyncStop

    /**
     * The session changed identity during the pass — a sign-out, a sign-in, or another account — so
     * the pass stopped before its next request. The new identity's writes go in the next pass.
     */
    data object SessionChanged : SyncStop

    /**
     * The next write is being sent right now by the call that made it or by another pass, so the
     * pass stopped rather than send it twice or overtake it. Whoever ran it waits for that sender
     * to let go, and runs another.
     */
    data object HeadInFlight : SyncStop

    /**
     * A pass for one table stopped at a write with an earlier one of the same identity still queued
     * in another table: a write is never sent ahead of an earlier one.
     *
     * @property mutationId The first write held back.
     */
    data class HeldBehindOtherTables(val mutationId: Long) : SyncStop

    /** Local data was cleared while the pass was running; nothing was sent after that. */
    data object LocalDataCleared : SyncStop

    /** The app turned the client's network access off; nothing was sent. */
    data object NetworkDisabled : SyncStop

    /**
     * A write could not go through for a reason that may pass — no connectivity, a `401`, `408`,
     * `429` or `5xx`, or an unexpected error — so the pass stopped to keep later writes behind it.
     *
     * @property cause The failure.
     */
    data class TransientFailure(val cause: Throwable) : SyncStop

    /**
     * The server refused a write with `403` or `409` while an earlier write of the same identity —
     * in any table — was still pending. The earlier write may be the parent row or the row a policy
     * checks, so the refusal is not taken as final: the write is kept and the pass stops.
     *
     * @property mutationId The held write.
     * @property cause The refusal.
     */
    data class HeldBehindEarlierMutations(val mutationId: Long, val cause: Throwable) : SyncStop

    /**
     * The next write has to leave the queue for the rejected or the conflicted list, and that list
     * has no room, so it stays queued and holds the writes behind it: no write is dropped to make
     * room for another.
     */
    data object ListFull : SyncStop

    /**
     * A pass of the library's own timer stopped at a write that would add its rows a second time if
     * an earlier send of it arrived ([MutationQueue.mayAddRowsAgain]). It waits, with the writes
     * behind it, for a pass something else asks for.
     */
    data object MayAddRowsAgain : SyncStop
}

/** The failure that stopped a pass for a reason that may pass, or `null` when none did. */
internal fun SyncStop.failureOrNull(): Throwable? =
    when (this) {
        is SyncStop.TransientFailure -> cause
        is SyncStop.HeldBehindEarlierMutations -> cause
        else -> null
    }
