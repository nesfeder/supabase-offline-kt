// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
package io.github.nesfeder.supabase.offline.internal.mutationqueue

import io.github.nesfeder.supabase.offline.internal.db.MutationRow

/*
 * What a queued write's earlier replays left on it, all in its `schema_cache_misses` column: its
 * schema-cache misses in the last three digits, its failures by its own fault in the three before,
 * and one million when it came back from being set aside. A column of its own for each would change
 * the database's version, which no released version of the library could open again. Such a version
 * reads the whole number as misses past its bound, and only a write PostgREST's schema cache then does
 * not know would go to its rejected list at the first miss.
 */

private const val MOST_COUNTED = 999
private const val ONE_OWN_FAULT = 1_000
private const val WAS_SET_ASIDE = 1_000_000

/** How many replays of this write PostgREST's schema cache refused. */
internal val MutationRow.schemaMisses: Int
    get() = schemaCacheMisses % ONE_OWN_FAULT

/** How many replays of this write the database failed for what it is. */
internal val MutationRow.ownFaults: Int
    get() = schemaCacheMisses % WAS_SET_ASIDE / ONE_OWN_FAULT

/**
 * Whether this write was set aside and is queued again: it is older than what was written to its
 * row since, so it never replaces a change it has not seen.
 */
internal val MutationRow.wasSetAside: Boolean
    get() = schemaCacheMisses >= WAS_SET_ASIDE

/** This write's stored tally with one more schema-cache miss. */
internal fun MutationRow.tallyWithSchemaMiss(): Int =
    if (schemaMisses < MOST_COUNTED) schemaCacheMisses + 1 else schemaCacheMisses

/** This write's stored tally with one more failure by its own fault. */
internal fun MutationRow.tallyWithOwnFault(): Int =
    if (ownFaults < MOST_COUNTED) schemaCacheMisses + ONE_OWN_FAULT else schemaCacheMisses

/** The stored tally of a write queued again after being set aside with [ownFaults] counted. */
internal fun tallyAfterSetAside(ownFaults: Int): Int = WAS_SET_ASIDE + ownFaults * ONE_OWN_FAULT
