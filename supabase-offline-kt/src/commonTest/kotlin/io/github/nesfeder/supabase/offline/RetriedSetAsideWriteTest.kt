// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
package io.github.nesfeder.supabase.offline

import io.github.nesfeder.supabase.offline.internal.OfflineClient
import io.github.nesfeder.supabase.offline.testdoubles.FIRST_VERSION
import io.github.nesfeder.supabase.offline.testdoubles.FakeMutationDao
import io.github.nesfeder.supabase.offline.testdoubles.FakeQueryCacheDao
import io.github.nesfeder.supabase.offline.testdoubles.FakeRelationalPostgrestServer
import io.github.nesfeder.supabase.offline.testdoubles.GUARDED_TABLE
import io.github.nesfeder.supabase.offline.testdoubles.MOVED_VERSION
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.postgrestError
import io.github.nesfeder.supabase.offline.testdoubles.VERSION_COLUMN
import io.github.nesfeder.supabase.offline.testdoubles.deleteTask
import io.github.nesfeder.supabase.offline.testdoubles.idleCoroutineScope
import io.github.nesfeder.supabase.offline.testdoubles.newGuardedServer
import io.github.nesfeder.supabase.offline.testdoubles.newTestOfflineClient
import io.github.nesfeder.supabase.offline.testdoubles.taskRow
import io.ktor.http.HttpStatusCode
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A set-aside write is older than anything made since: sent again, it never replaces a later change
 * of this device or another's, and a change to a row whose own write was set aside waits with it
 * rather than being answered as applied.
 */
class RetriedSetAsideWriteTest {

    @Volatile private var now: Duration = Duration.ZERO

    /** Whether the server fails, by the write's own fault, any write that carries [POISON]. */
    @Volatile private var broken = true
    private var resolverCalls = 0
    private val mutationDao = FakeMutationDao()
    private val queryCacheDao = FakeQueryCacheDao()
    private val opened = mutableListOf<OfflineClient>()
    private val server: FakeRelationalPostgrestServer =
        newGuardedServer().also { server ->
            val answer = server.recorder.answer
            server.recorder.answer = { request ->
                val poisoned = request.method != "GET" && POISON in request.body
                if (broken && poisoned && server.failsRequest == null)
                    postgrestError(HttpStatusCode.InternalServerError, code = "XX000")
                else answer(request)
            }
        }

    @AfterTest fun tearDown() = runTest { opened.forEach { client -> client.close() } }

    /** A client whose background work never runs and whose resolver always keeps the local side. */
    private fun client(): OfflineClient =
        newTestOfflineClient(
                supabase = server.supabaseClient(),
                queryCacheDao = queryCacheDao,
                mutationDao = mutationDao,
                coordinatorScope = idleCoroutineScope(),
                closeWait = 100.milliseconds,
                monotonicTick = { now.inWholeNanoseconds },
                config =
                    Offline.createConfig {
                        setAsideFailingWrites = true
                        versionColumn(GUARDED_TABLE, VERSION_COLUMN)
                        conflictResolver = ConflictResolver {
                            resolverCalls++
                            ConflictResolution.KeepLocal
                        }
                    },
            )
            .also { client -> opened += client }

    private suspend fun <T> offline(block: suspend () -> T): T {
        server.failsRequest = { true }
        return try {
            block()
        } finally {
            server.failsRequest = null
        }
    }

    private suspend fun OfflineClient.edit(table: String, vararg values: Pair<String, String>) =
        from(table).update(
            buildJsonObject { values.forEach { (column, value) -> put(column, value) } }
        ) {
            filter { eq("id", 1) }
        }

    /** Fails what is queued until it is set aside. */
    private suspend fun OfflineClient.untilSetAside() {
        repeat(5) {
            syncPendingMutations()
            now += 30.seconds
        }
        assertTrue(rejectedMutationList().isNotEmpty(), "nothing was set aside")
    }

    /** A client whose edit of [table]'s row 1, made of [values], was set aside. */
    private suspend fun clientWithEditSetAside(
        table: String,
        vararg values: Pair<String, String> = arrayOf("title" to POISON),
    ): OfflineClient {
        server.seed(table, taskRow(1, "old"))
        val client = client()
        client.from(table).select()
        offline { client.edit(table, *values) }
        client.untilSetAside()
        return client
    }

    /** Sends the listed writes again, the server mended. */
    private suspend fun OfflineClient.retryMended() {
        broken = false
        retryRejectedMutation(rejectedMutationList().first().id)
        syncPendingMutations()
    }

    private fun value(table: String, column: String): String? =
        (server.rows(table).singleOrNull()?.get(column) as? JsonPrimitive)?.content

    @Test
    fun it_never_replaces_a_newer_edit_made_on_this_device() = runTest {
        for (table in listOf(GUARDED_TABLE, UNVERSIONED)) {
            // Given — an edit set aside, then a newer one of the same row
            broken = true
            val client = clientWithEditSetAside(table)
            client.edit(table, "title" to "newer")

            // When
            client.syncPendingMutations()
            client.retryMended()

            // Then
            assertEquals("newer", value(table, "title"), table)
            assertEquals(emptyList(), client.rejectedMutationList(), table)
            assertEquals(emptyList(), client.conflictedMutationList(), table)
            assertEquals(0, client.pendingMutationCount(), table)
        }
    }

    @Test
    fun a_newer_edit_still_queued_when_it_is_retried_is_sent_after_it() = runTest {
        for (table in listOf(GUARDED_TABLE, UNVERSIONED)) {
            // Given — the newer edit made offline, and no pass since
            broken = true
            val client = clientWithEditSetAside(table)
            offline { client.edit(table, "title" to "newer") }

            // When
            client.retryMended()
            client.syncPendingMutations()

            // Then
            assertEquals("newer", value(table, "title"), table)
            assertEquals(0, client.pendingMutationCount(), table)
            assertEquals(emptyList(), client.rejectedMutationList(), table)
        }
    }

    @Test
    fun it_is_parked_unasked_when_another_device_changed_its_columns() = runTest {
        // Given
        val client = clientWithEditSetAside(GUARDED_TABLE)
        server.replaceRow(GUARDED_TABLE, taskRow(1, "theirs", version = MOVED_VERSION))

        // When — retried, and the process restarted before a pass
        broken = false
        client.retryRejectedMutation(client.rejectedMutationList().single().id)
        val restarted = client()
        restarted.syncPendingMutations()

        // Then — both sides kept, for the person to settle
        assertEquals("theirs", value(GUARDED_TABLE, "title"))
        val parked = restarted.conflictedMutationList().single()
        assertEquals(listOf("title"), parked.conflictingColumns.toList())
        assertEquals(0, resolverCalls)

        // When — settled for the device's side
        restarted.resolveConflictedMutation(parked.id, ConflictResolution.KeepLocal)
        restarted.syncPendingMutations()

        // Then
        assertEquals(POISON, value(GUARDED_TABLE, "title"))
    }

    @Test
    fun it_is_sent_when_only_other_columns_changed() = runTest {
        // Given
        val client = clientWithEditSetAside(GUARDED_TABLE)
        server.replaceRow(GUARDED_TABLE, taskRow(1, "old", done = true, version = MOVED_VERSION))

        // When
        client.retryMended()

        // Then
        assertEquals(POISON, value(GUARDED_TABLE, "title"))
        assertEquals("true", value(GUARDED_TABLE, "done"))
        assertEquals(emptyList(), client.conflictedMutationList())
    }

    @Test
    fun a_row_gone_or_moved_under_a_retried_write_parks_it() = runTest {
        // Given — an edit whose row is then deleted elsewhere
        val client = clientWithEditSetAside(GUARDED_TABLE)
        server.deleteRow(GUARDED_TABLE, "1")

        // When
        client.retryMended()

        // Then — not dropped
        assertEquals(1, client.conflictedMutationList().size)
        assertEquals(0, resolverCalls)

        // Given — a deletion that waited for a set-aside edit, of a row then changed elsewhere
        broken = true
        val other = clientWithEditSetAside(GUARDED_TABLE)
        other.deleteTask(1)
        other.syncPendingMutations()
        server.replaceRow(GUARDED_TABLE, taskRow(1, "theirs", version = MOVED_VERSION))

        // When
        other.retryMended()

        // Then
        assertEquals("theirs", value(GUARDED_TABLE, "title"))
        assertEquals(3, other.conflictedMutationList().size)
        assertEquals(0, resolverCalls)
    }

    @Test
    fun a_group_does_not_hide_another_devices_change_from_its_later_writes() = runTest {
        // Given — a title set aside with a later write of title and note, and note changed
        // elsewhere
        val client = clientWithEditSetAside(GUARDED_TABLE)
        client.edit(GUARDED_TABLE, "title" to "newer", "note" to "mine")
        client.syncPendingMutations()
        server.replaceRow(
            GUARDED_TABLE,
            JsonObject(
                taskRow(1, "old", version = MOVED_VERSION) + ("note" to JsonPrimitive("theirs"))
            ),
        )

        // When
        client.retryMended()

        // Then — the first went, since its column had not moved; the later one waits for a person
        assertEquals(POISON, value(GUARDED_TABLE, "title"))
        assertEquals("theirs", value(GUARDED_TABLE, "note"))
        assertEquals(1, client.conflictedMutationList().size)
    }

    @Test
    fun a_change_to_a_row_whose_insert_was_set_aside_joins_it() = runTest {
        // Given — an insert set aside
        val client = client()
        val lists = client.from(UNVERSIONED)
        offline { lists.insert(taskRow(1, POISON, version = FIRST_VERSION)) }
        client.untilSetAside()
        val root = client.rejectedMutationList().single().id

        // When — online: an edit of the row, a row that names it, and an unrelated insert
        val edit = client.edit(UNVERSIONED, "title" to "newer")
        val child =
            client
                .from("items")
                .insert(
                    buildJsonObject {
                        put("list_id", 1)
                        put("id", 7)
                    }
                )
        client.from("notes").insert(buildJsonObject { put("id", 9) })
        val report = client.syncPendingMutations()

        // Then — kept, not applied; the unrelated one went, and nothing holds the queue
        assertIs<MutationOutcome.Queued>(edit)
        assertIs<MutationOutcome.Queued>(child)
        assertEquals(0, report.remainingCount)
        assertEquals(1, server.rows("notes").size)
        assertEquals(emptyList(), server.rows("items"))
        val entries = client.rejectedMutationList()
        assertEquals(listOf(root, root, root), entries.map { it.setAsideWith })

        // When
        client.retryMended()

        // Then — all of it, in order
        assertEquals("newer", value(UNVERSIONED, "title"))
        assertEquals(1, server.rows("items").size)
        assertEquals(emptyList(), client.rejectedMutationList())
    }

    private companion object {
        const val UNVERSIONED = "lists"
        const val POISON = "poison"
    }
}
