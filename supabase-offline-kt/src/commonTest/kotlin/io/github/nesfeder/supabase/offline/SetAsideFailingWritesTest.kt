// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
package io.github.nesfeder.supabase.offline

import io.github.nesfeder.supabase.offline.internal.OfflineClient
import io.github.nesfeder.supabase.offline.testdoubles.FakeMutationDao
import io.github.nesfeder.supabase.offline.testdoubles.FakeQueryCacheDao
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.connectivityFailure
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.gatewayError
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.okJson
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.postgrestError
import io.github.nesfeder.supabase.offline.testdoubles.idleCoroutineScope
import io.github.nesfeder.supabase.offline.testdoubles.newTestOfflineClient
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpStatusCode
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * With `setAsideFailingWrites`, a queued write the database keeps failing by the write's own fault
 * leaves the queue for the rejected list after five spaced tries, with the later writes that need
 * it, so the rest go; nothing is lost and a retry queues them all again, in order. A failure that
 * may be anyone's never sets a write aside, and without the option the write holds the queue.
 */
class SetAsideFailingWritesTest {

    @Volatile private var now: Duration = Duration.ZERO
    @Volatile private var online = false
    private val mutationDao = FakeMutationDao()
    private val queryCacheDao = FakeQueryCacheDao()
    private val opened = mutableListOf<OfflineClient>()

    /** What the server answers a write whose body or query names the poisoned row. */
    @Volatile
    private var poison: MockRequestHandleScope.() -> HttpResponseData = {
        postgrestError(HttpStatusCode.InternalServerError, code = "XX000", message = "broken")
    }

    private val server =
        RecordingPostgrestServer(
            answer = { request ->
                if (!online) connectivityFailure()
                if (POISON in request.body || POISON in request.query.values.joinToString())
                    poison()
                else okJson("[]")
            }
        )

    @AfterTest fun tearDown() = runTest { opened.forEach { client -> client.close() } }

    /** A client whose background work never runs, so only the test's own passes send. */
    private fun client(setsAside: Boolean = true): OfflineClient =
        newTestOfflineClient(
                supabase = server.supabaseClient(),
                queryCacheDao = queryCacheDao,
                mutationDao = mutationDao,
                coordinatorScope = idleCoroutineScope(),
                closeWait = 100.milliseconds,
                monotonicTick = { now.inWholeNanoseconds },
                config = Offline.createConfig { setAsideFailingWrites = setsAside },
            )
            .also { client -> opened += client }

    private suspend fun OfflineClient.passes(count: Int): SyncReport {
        lateinit var report: SyncReport
        repeat(count) {
            report = syncPendingMutations()
            now += 30.seconds
        }
        return report
    }

    /** The bodies the server took, in order, once [online]. */
    private fun sentAfter(mark: Int): List<String> =
        server.requests.drop(mark).map { request -> "${request.method} ${request.table}" }

    @Test
    fun a_write_the_database_keeps_failing_is_set_aside_and_the_rest_go() = runTest {
        // Given — a poisoned insert, then an unrelated one
        val client = client()
        client.from(LISTS).insert(row(POISON))
        client.from(LISTS).insert(row(OTHER))
        online = true

        // When — four spaced passes, each repeated too soon to count
        repeat(4) {
            client.syncPendingMutations()
            client.syncPendingMutations()
            now += 30.seconds
        }

        // Then — still queued, holding the other
        assertEquals(2, client.pendingMutationCount())
        assertEquals(emptyList(), client.rejectedMutationList())

        // When — the fifth
        val report = client.syncPendingMutations()

        // Then — set aside with the server's words, whole; the other was sent
        assertEquals(1, report.syncedCount)
        assertEquals(0, report.remainingCount)
        val entry = client.rejectedMutationList().single()
        assertEquals("broken", entry.message)
        assertEquals(500, entry.serverError?.status)
        assertEquals(entry.id, entry.setAsideWith)
        assertTrue(entry.isRetryable)
        assertEquals(listOf(entry.id), report.rejected.map { it.id })
    }

    @Test
    fun without_the_option_it_holds_the_queue_as_before() = runTest {
        // Given
        val client = client(setsAside = false)
        client.from(LISTS).insert(row(POISON))
        client.from(LISTS).insert(row(OTHER))
        online = true

        // When
        val report = client.passes(12)

        // Then
        assertEquals(2, report.remainingCount)
        assertIs<SyncStopReason.ServerFailure>(report.stopReason)
        assertEquals(emptyList(), client.rejectedMutationList())
    }

    @Test
    fun a_failure_that_may_be_anyones_never_sets_a_write_aside() = runTest {
        val answers: Map<String, MockRequestHandleScope.() -> HttpResponseData> =
            mapOf(
                "no network" to { connectivityFailure() },
                "gateway 500" to { gatewayError(HttpStatusCode.InternalServerError) },
                "gateway 503" to { gatewayError(HttpStatusCode.ServiceUnavailable) },
                "statement timeout" to
                    {
                        postgrestError(HttpStatusCode.InternalServerError, code = "57014")
                    },
                "deadlock" to
                    {
                        postgrestError(HttpStatusCode.InternalServerError, code = "40P01")
                    },
                "out of connections" to
                    {
                        postgrestError(HttpStatusCode.ServiceUnavailable, code = "53300")
                    },
                "PostgREST's own" to
                    {
                        postgrestError(HttpStatusCode.InternalServerError, code = "PGRST500")
                    },
                "expired token" to
                    {
                        postgrestError(HttpStatusCode.Unauthorized, code = "PGRST303")
                    },
            )
        val client = client()
        client.from(LISTS).insert(row(POISON))
        online = true
        for ((name, answer) in answers) {
            poison = answer
            assertEquals(1, client.passes(6).remainingCount, name)
            assertEquals(emptyList(), client.rejectedMutationList(), name)
        }
    }

    @Test
    fun later_writes_to_its_rows_and_the_rows_that_name_them_wait_with_it() = runTest {
        // Given — a poisoned list, its rename, an item in it, a note on that item, and writes to
        // another list in between
        val client = client()
        client.from(LISTS).insert(row(POISON))
        client.from(LISTS).insert(row(OTHER))
        client.from(LISTS).update(title("mine")) { filter { eq("id", POISON) } }
        client.from(ITEMS).insert(row(ITEM, "list_id" to POISON))
        client.from(ITEMS).insert(row("item-of-other", "list_id" to OTHER))
        client.from(NOTES).insert(row("note", "item_id" to ITEM))
        client.from(LISTS).update(title("theirs")) { filter { eq("id", OTHER) } }
        online = true

        // When
        val mark = server.requests.size
        val report = client.passes(5)

        // Then — only the other list's writes went, each in order
        assertEquals(0, report.remainingCount)
        assertEquals(
            listOf("POST lists", "POST items", "PATCH lists"),
            sentAfter(mark).drop(5),
        )
        val entries = client.rejectedMutationList()
        assertEquals(listOf(LISTS, LISTS, ITEMS, NOTES), entries.map { it.table })
        val root = entries.first().id
        assertTrue(entries.all { it.setAsideWith == root && it.isRetryable })
        entries.drop(1).forEach { waiting -> assertNull(waiting.serverError) }

        // When — the server is mended and a waiting one is retried
        poison = { okJson("[]") }
        val retried = server.requests.size
        client.retryRejectedMutation(entries[2].id)
        val after = client.syncPendingMutations()

        // Then — all four go, in the order they were made
        assertEquals(4, after.syncedCount)
        assertEquals(emptyList(), client.rejectedMutationList())
        assertEquals(
            listOf("POST lists", "PATCH lists", "POST items", "POST notes"),
            sentAfter(retried),
        )
    }

    @Test
    fun a_retried_write_that_still_fails_is_set_aside_again_at_once() = runTest {
        // Given — one set aside
        val client = client()
        client.from(LISTS).insert(row(POISON))
        online = true
        client.passes(5)

        // When — retried, with another write behind it
        client.retryRejectedMutation(client.rejectedMutationList().single().id)
        online = false
        client.from(LISTS).insert(row(OTHER))
        online = true
        val report = client.syncPendingMutations()

        // Then — it held the queue for one try
        assertEquals(1, report.syncedCount)
        assertEquals(0, report.remainingCount)
        assertEquals(1, client.rejectedMutationList().size)
    }

    @Test
    fun an_update_whose_rows_cannot_be_told_takes_later_writes_to_its_table_with_it() = runTest {
        // Given — an update by another column, a write to the same table, one to another
        val client = client()
        client.from(LISTS).update(title("x")) { filter { eq("owner", POISON) } }
        client.from(LISTS).insert(row(OTHER))
        client.from(NOTES).insert(row("note"))
        online = true

        // When / Then
        assertEquals(0, client.passes(5).remainingCount)
        assertEquals(listOf(LISTS, LISTS), client.rejectedMutationList().map { it.table })
    }

    @Test
    fun a_write_the_list_cannot_keep_whole_stays_queued() = runTest {
        // Given — a poisoned write, and one that waits for it whose body is too long for the list
        val client = client()
        client.from(LISTS).insert(row(POISON))
        client.from(ITEMS).insert(row(ITEM, "list_id" to POISON, "text" to "x".repeat(20_000)))
        online = true

        // When
        val report = client.passes(8)

        // Then — neither moved, and neither is lost
        assertEquals(2, report.remainingCount)
        assertEquals(emptyList(), client.rejectedMutationList())
    }

    @Test
    fun neither_a_set_aside_write_nor_a_refused_one_makes_room_for_the_other() = runTest {
        // Given — one set aside, the oldest entry
        val client = client()
        client.from(LISTS).insert(row(POISON))
        online = true
        client.passes(5)
        val setAside = client.rejectedMutationList().single().id

        // When — more refusals than the list holds
        online = false
        repeat(110) { index -> client.from(LISTS).insert(row("refused-$index")) }
        online = true
        val mended = server.answer
        server.answer = { postgrestError(HttpStatusCode.Forbidden) }
        val report = client.syncPendingMutations()

        // Then — what does not fit stays queued
        val full = client.rejectedMutationList()
        assertEquals(100, full.size)
        assertEquals(setAside, full.first().id)
        assertEquals(11, report.remainingCount)

        // When — a write keeps failing by its own fault while the list is full
        server.answer = mended
        client.passes(1)
        online = false
        client.from(NOTES).insert(row(POISON))
        online = true

        // Then — it stays queued too
        assertEquals(1, client.passes(6).remainingCount)
        assertEquals(full, client.rejectedMutationList())
    }

    @Test
    fun a_schema_cache_miss_does_not_count_toward_setting_aside() = runTest {
        // Given — four misses while a migration's cache reloads
        val client = client()
        client.from(LISTS).insert(row(POISON))
        online = true
        val broken = poison
        poison = { postgrestError(HttpStatusCode.NotFound, code = "PGRST205") }
        client.passes(4)

        // When — then four failures of its own
        poison = broken
        client.passes(4)

        // Then — the fifth decides
        assertEquals(emptyList(), client.rejectedMutationList())
        client.passes(1)
        assertEquals(1, client.rejectedMutationList().size)
    }

    @Test
    fun more_than_the_list_may_keep_for_good_stays_queued() = runTest {
        // Given — a poisoned list and sixty items in it
        val client = client()
        client.from(LISTS).insert(row(POISON))
        repeat(60) { index -> client.from(ITEMS).insert(row("i$index", "list_id" to POISON)) }
        online = true

        // When / Then
        assertEquals(61, client.passes(6).remainingCount)
        assertEquals(emptyList(), client.rejectedMutationList())
    }

    @Test
    fun a_set_aside_write_survives_a_restart_and_the_tries_before_one_count() = runTest {
        // Given — three tries, then a new process
        val before = client()
        before.from(LISTS).insert(row(POISON))
        online = true
        before.passes(3)
        val after = client()

        // When — two more, then another process
        assertEquals(0, after.passes(2).remainingCount)
        val last = client()

        // Then
        val entry = last.rejectedMutationList().single()
        assertEquals(entry.id, entry.setAsideWith)
    }

    private companion object {
        const val LISTS = "lists"
        const val ITEMS = "items"
        const val NOTES = "notes"
        const val POISON = "5b0c7f0e-poison"
        const val OTHER = "77aa01c2-other"
        const val ITEM = "c0ffee00-item"

        fun row(id: String, vararg values: Pair<String, String>): JsonObject = buildJsonObject {
            put("id", id)
            values.forEach { (column, value) -> put(column, value) }
        }

        fun title(title: String): JsonObject = buildJsonObject { put("title", title) }
    }
}
