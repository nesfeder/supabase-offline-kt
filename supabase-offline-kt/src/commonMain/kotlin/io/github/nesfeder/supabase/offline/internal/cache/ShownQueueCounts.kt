// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
package io.github.nesfeder.supabase.offline.internal.cache

import io.github.nesfeder.supabase.offline.internal.mutationqueue.MutationQueue

/**
 * The app's pending mutations, rejected and conflicted entries, counted together; see
 * [MutationQueue.shownQueueCounts].
 *
 * @property pending the pending mutations the app is shown.
 * @property rejected the rejected entries the app is shown.
 * @property conflicted the conflicted entries the app is shown.
 * @property isHeldByFullList whether a pending mutation the app is shown found no room on the
 *   rejected or the conflicted list, and none has been made since.
 */
internal data class ShownQueueCounts(
    val pending: Int,
    val rejected: Int,
    val conflicted: Int = 0,
    val isHeldByFullList: Boolean = false,
)
