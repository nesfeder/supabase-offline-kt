// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
package io.github.nesfeder.supabase.offline.internal.mutationqueue

import io.github.nesfeder.supabase.offline.MutationOperation
import io.github.nesfeder.supabase.offline.internal.EngineJson
import io.github.nesfeder.supabase.offline.internal.db.MutationRow
import io.github.nesfeder.supabase.offline.internal.db.storedName
import io.github.nesfeder.supabase.offline.internal.postgrest.decodeFilterOrNull
import io.github.nesfeder.supabase.offline.internal.storage.isQueuedUpload
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The writes among [later] that must leave the queue with [group] and come back with it, in their
 * order: those to a row one of [group] or of them touches, and those that name a row one creates,
 * as a child row names its parent. Sent without it, they would reach the server out of order, or be
 * refused for a row that is not there.
 *
 * A write whose rows cannot be told (a filter that pins no key) is taken to touch every row of its
 * table. A created row is named by its key's values: text anywhere in the other write, a number or
 * a boolean only under a column whose name ends with the key column's (`list_id` for `id`), since a
 * small number means nothing by itself. It errs toward keeping writes together. Queued uploads are
 * never among them.
 *
 * @param later the same user's writes made after [group], oldest first.
 */
internal fun writesThatWaitFor(
    group: List<MutationRow>,
    later: List<MutationRow>,
    primaryKeys: PrimaryKeys,
): List<MutationRow> {
    if (later.isEmpty()) return emptyList()
    val members = group.mapTo(mutableListOf()) { member -> touchedBy(member, primaryKeys) }
    val waiting = mutableListOf<MutationRow>()
    for (candidate in later) {
        if (candidate.isQueuedUpload) continue
        val touched = touchedBy(candidate, primaryKeys)
        if (members.none { member -> member.isTouchedAgainBy(touched) || touched.names(member) })
            continue
        members += touched
        waiting += candidate
    }
    return waiting
}

/** Why a write that did not fail itself is on the rejected list. */
internal const val WAITS_FOR_SET_ASIDE_REASON: String =
    "This write waits for an earlier one the server keeps failing; both are sent again on a retry"

/**
 * The rows of one queued write.
 *
 * @property keys the keys of the rows it touches; `null` when it may touch any row of its table.
 * @property created the keys of the rows it may create.
 * @property values every value it carries, in its body and its filter, with the column it is under.
 */
private class TouchedRows(
    val table: String,
    val keys: Set<JsonObject>?,
    val created: Set<JsonObject>,
    val values: List<Pair<String, String>>,
) {

    /** Whether [other] may touch a row this write touches. */
    fun isTouchedAgainBy(other: TouchedRows): Boolean {
        if (table != other.table) return false
        val mine = keys ?: return true
        val theirs = other.keys ?: return true
        return mine.any { key -> key in theirs }
    }

    /** Whether this write carries the whole key of a row [other] creates. */
    fun names(other: TouchedRows): Boolean =
        other.created.any { key ->
            key.all { (column, value) -> carries(column, value as JsonPrimitive) }
        }

    private fun carries(keyColumn: String, key: JsonPrimitive): Boolean =
        if (key.isString) values.any { (_, text) -> key.content in text }
        else
            values.any { (column, text) ->
                column.endsWith(keyColumn) && key.content in text.split(NOT_A_NUMBER)
            }

    private companion object {
        /** What parts the numbers of a filter's list, such as `(1,2)`. */
        val NOT_A_NUMBER = Regex("[^0-9A-Za-z.+-]+")
    }
}

private fun touchedBy(mutation: MutationRow, primaryKeys: PrimaryKeys): TouchedRows {
    val keyColumns = primaryKeys.of(mutation.table)
    val body = parsedOrNull(mutation.bodyJson)
    val filter = mutation.filterJson?.let { stored -> decodeFilterOrNull(stored, EngineJson) }
    val values = mutableListOf<Pair<String, String>>()
    body?.let { element -> collectValues("", element, values) }
    filter?.conditions?.forEach { condition -> values += condition.column to condition.value }
    val inserts =
        mutation.operation == MutationOperation.INSERT.storedName ||
            mutation.operation == MutationOperation.UPSERT.storedName
    if (!inserts) {
        val pinned = filter?.let { pinnedRowKeyOf(it, keyColumns) }
        return TouchedRows(mutation.table, pinned?.let { setOf(it.asText()) }, emptySet(), values)
    }
    val rows = (body as? JsonArray) ?: listOfNotNull(body)
    val keys = rows.mapNotNull { row -> primaryKeyOf(row, keyColumns) }
    // A row matched on other columns may be any of the table's
    val matchesOnKey =
        mutation.onConflict == null ||
            mutation.onConflict.split(',').map(String::trim).toSet() == keyColumns.toSet()
    val isPlainInsert = mutation.operation == MutationOperation.INSERT.storedName
    val rowsAreKnown = isPlainInsert || matchesOnKey && keys.size == rows.size
    return TouchedRows(
        table = mutation.table,
        keys = if (rowsAreKnown) keys.mapTo(HashSet()) { it.asText() } else null,
        created = keys.toSet(),
        values = values,
    )
}

/** This key with every value as text: a filter pins a number as a string, a body as a number. */
private fun JsonObject.asText(): JsonObject =
    JsonObject(mapValues { (_, value) -> JsonPrimitive((value as JsonPrimitive).content) })

private fun collectValues(
    column: String,
    element: JsonElement,
    into: MutableList<Pair<String, String>>,
) {
    when (element) {
        is JsonNull -> Unit
        is JsonPrimitive -> into += column to element.content
        is JsonArray -> element.forEach { item -> collectValues(column, item, into) }
        is JsonObject -> element.forEach { (name, value) -> collectValues(name, value, into) }
    }
}

private fun parsedOrNull(text: String): JsonElement? =
    try {
        EngineJson.parseToJsonElement(text)
    } catch (_: IllegalArgumentException) {
        null
    }
