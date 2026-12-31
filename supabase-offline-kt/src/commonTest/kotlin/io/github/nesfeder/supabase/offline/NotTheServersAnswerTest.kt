// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
@file:OptIn(SupabaseExperimental::class)

package io.github.nesfeder.supabase.offline

import io.github.jan.supabase.annotations.SupabaseExperimental
import io.github.nesfeder.supabase.offline.internal.OfflineClient
import io.github.nesfeder.supabase.offline.testdoubles.FakeMutationDao
import io.github.nesfeder.supabase.offline.testdoubles.FakeQueryCacheDao
import io.github.nesfeder.supabase.offline.testdoubles.GUARDED_TABLE
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.connectivityFailure
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.okJson
import io.github.nesfeder.supabase.offline.testdoubles.VERSION_COLUMN
import io.github.nesfeder.supabase.offline.testdoubles.idleCoroutineScope
import io.github.nesfeder.supabase.offline.testdoubles.newTestOfflineClient
import io.github.nesfeder.supabase.offline.testdoubles.taskRow
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A write answered `200` by something that is not the server (a captive portal's sign-in page, a
 * filter's block page) has not been saved: it stays queued, is thrown as a connectivity failure
 * where nothing is queued, and is sent again. The answers PostgREST does give a write, the empty
 * ones among them, count as they always have.
 */
class NotTheServersAnswerTest {

    private val server = RecordingPostgrestServer()
    private val opened = mutableListOf<OfflineClient>()

    @AfterTest fun tearDown() = runTest { opened.forEach { client -> client.close() } }

    /** A client whose background work never runs, so only the test's own calls send. */
    private fun client(guarded: Boolean = false): OfflineClient =
        newTestOfflineClient(
                supabase = server.supabaseClient(),
                queryCacheDao = FakeQueryCacheDao(),
                mutationDao = FakeMutationDao(),
                coordinatorScope = idleCoroutineScope(),
                closeWait = 100.milliseconds,
                config =
                    Offline.createConfig {
                        if (guarded) versionColumn(GUARDED_TABLE, VERSION_COLUMN)
                    },
            )
            .also { client -> opened += client }

    private fun MockRequestHandleScope.answer(
        body: String,
        contentType: String?,
        status: HttpStatusCode = HttpStatusCode.OK,
    ): HttpResponseData =
        respond(
            content = body,
            status = status,
            headers =
                if (contentType == null) headersOf()
                else headersOf(HttpHeaders.ContentType, contentType),
        )

    private fun MockRequestHandleScope.portalPage(): HttpResponseData =
        answer(PAGE, "text/html; charset=utf-8")

    /** The four verbs, each queued when it cannot be sent. */
    private val writes: Map<String, suspend (OfflineClient) -> MutationOutcome> =
        mapOf(
            "insert" to { it.from(TABLE).insert(row(1)) },
            "upsert" to { it.from(TABLE).upsert(row(1)) },
            "update" to { it.from(TABLE).update(row(1)) { filter { eq("id", 1) } } },
            "delete" to { it.from(TABLE).delete { filter { eq("id", 1) } } },
        )

    @Test
    fun a_write_sent_at_once_and_answered_with_a_page_stays_queued() = runTest {
        for ((verb, write) in writes) {
            // Given — a portal answers everything
            val client = client()
            server.answer = { portalPage() }

            // When
            val outcome = write(client)

            // Then — queued, not applied, and the server gets it once it is reached
            assertIs<MutationOutcome.Queued>(outcome, verb)
            assertEquals(1, client.pendingMutationCount(), verb)
            server.answer = { okJson("[]") }
            assertEquals(0, client.syncPendingMutations().remainingCount, verb)
        }
    }

    @Test
    fun a_replay_answered_with_a_page_keeps_the_write_and_stops_as_for_no_network() = runTest {
        for ((verb, write) in writes) {
            // Given — a write queued offline
            val client = client()
            server.answer = { connectivityFailure() }
            write(client)

            // When — a pass meets a portal
            server.answer = { portalPage() }
            val report = client.syncPendingMutations()

            // Then
            assertEquals(0, report.syncedCount, verb)
            assertEquals(1, report.remainingCount, verb)
            assertEquals(SyncStopReason.NetworkUnavailable, report.stopReason, verb)
            assertEquals(emptyList(), client.rejectedMutationList(), verb)
        }
    }

    @Test
    fun a_page_with_no_type_or_a_json_type_is_not_the_servers_answer_either() = runTest {
        val foreign =
            listOf(
                PAGE to null,
                PAGE to "application/json",
                "blocked" to "text/plain",
                "" to "text/html",
                """{"login":"required"}""" to "application/json",
                "[]" to "not a type",
            )
        for ((body, type) in foreign) {
            val client = client()
            server.answer = { answer(body, type) }

            assertIs<MutationOutcome.Queued>(
                client.from(TABLE).insert(row(1)),
                "$type: $body",
            )
        }
    }

    @Test
    fun the_answers_postgrest_gives_a_write_count_as_applied() = runTest {
        val genuine =
            listOf(
                Triple("", null, HttpStatusCode.Created),
                Triple("", null, HttpStatusCode.NoContent),
                Triple("", null, HttpStatusCode.OK),
                Triple("", "application/json", HttpStatusCode.OK),
                Triple("[]", "application/json; charset=utf-8", HttpStatusCode.OK),
                Triple("""[{"id":1}]""", "application/json", HttpStatusCode.Created),
                Triple("[]", null, HttpStatusCode.OK),
            )
        for ((body, type, status) in genuine) {
            val client = client()
            server.answer = { answer(body, type, status) }

            assertIs<MutationOutcome.Applied>(
                client.from(TABLE).insert(row(1)),
                "$status $type: $body",
            )
            assertEquals(0, client.pendingMutationCount())
        }
    }

    @Test
    fun a_write_that_asks_for_another_type_gets_it() = runTest {
        // Given / When / Then — one object, and CSV, as the request asked
        val client = client()
        server.answer = {
            answer("""{"id":1}""", "application/vnd.pgrst.object+json; charset=utf-8")
        }
        assertIs<MutationOutcome.Applied>(
            client.from(TABLE).insert(row(1)) {
                select()
                single()
            }
        )
        server.answer = { answer("id\n1", "text/csv; charset=utf-8") }
        assertIs<MutationOutcome.Applied>(
            client.from(TABLE).insert(row(1)) {
                select()
                csv()
            }
        )

        // And a page is a page whatever the request asked for
        server.answer = { portalPage() }
        val outcome =
            try {
                client.from(TABLE).insert(row(1)) {
                    select()
                    csv()
                }
            } catch (failure: OfflineException) {
                assertTrue(failure.isNetworkOrConnectivityFailure())
                null
            }
        if (outcome != null) assertIs<MutationOutcome.Queued>(outcome)
    }

    @Test
    fun a_write_that_is_never_queued_throws_a_connectivity_failure() = runTest {
        // Given
        val client = client()
        server.answer = { portalPage() }

        // When
        val failure =
            assertFailsWith<UnrecognizedResponseException> {
                client.from(TABLE).insert(row(1), MutationStrategy.OnlineOnly)
            }

        // Then — an expected offline failure, that repeats nothing of the page
        assertTrue(failure.isNetworkOrConnectivityFailure())
        assertNull(failure.httpStatusOrNull())
        assertEquals("text/html", failure.contentType)
        assertFalse("Sign in" in failure.message.orEmpty())
    }

    @Test
    fun an_rpc_answered_with_a_page_throws_a_connectivity_failure() = runTest {
        // Given
        val client = client()
        server.answer = { portalPage() }

        // When / Then
        assertFailsWith<UnrecognizedResponseException> { client.rpc("leave") }
        assertFailsWith<UnrecognizedResponseException> {
            client.rpc("leave", buildJsonObject { put("id", 1) })
        }
        server.answer = { answer(PAGE, null) }
        assertFailsWith<UnrecognizedResponseException> { client.rpc("leave") }
    }

    @Test
    fun an_rpc_may_answer_with_any_json_or_nothing_or_the_type_it_was_asked_for() = runTest {
        val client = client()
        val genuine =
            listOf(
                "" to null,
                "null" to "application/json",
                "true" to "application/json; charset=utf-8",
                "\"text\"" to "application/json",
                """{"id":1}""" to "application/json",
                """{"id":1}""" to "application/vnd.pgrst.object+json",
                "3" to null,
            )
        for ((body, type) in genuine) {
            server.answer = { answer(body, type) }
            assertEquals(body, client.rpc("count").data, "$type")
        }
        server.answer = { answer(PAGE, "text/html") }
        assertEquals(PAGE, client.rpc("page") { headers["Accept"] = "text/html" }.data)
    }

    @Test
    fun a_guarded_write_and_its_read_by_key_take_a_page_for_no_answer() = runTest {
        val guardedWrites: Map<String, suspend (OfflineClient) -> MutationOutcome> =
            mapOf(
                "update" to
                    {
                        it.from(GUARDED_TABLE).update(title("mine")) { filter { eq("id", 1) } }
                    },
                "delete" to { it.from(GUARDED_TABLE).delete { filter { eq("id", 1) } } },
            )
        for ((verb, write) in guardedWrites) {
            // Given — a write to a cached row, queued offline with its version
            val client = client(guarded = true)
            server.answer = { okJson(JsonArray(listOf(taskRow(1, "theirs"))).toString()) }
            client.from(GUARDED_TABLE).select()
            server.answer = { connectivityFailure() }
            write(client)

            // When / Then — a page for the write itself
            server.answer = { portalPage() }
            assertEquals(1, client.syncPendingMutations().remainingCount, verb)

            // When / Then — no row matched, and a page, or nothing at all, for the read of it
            for (type in listOf("text/html", null)) {
                server.answer = { request ->
                    if (request.method == "GET") answer(if (type == null) "" else PAGE, type)
                    else okJson("[]")
                }
                val report = client.syncPendingMutations()
                assertEquals(1, report.remainingCount, "$verb $type")
                assertEquals(SyncStopReason.NetworkUnavailable, report.stopReason, "$verb $type")
                assertEquals(emptyList(), client.conflictedMutationList(), "$verb $type")
            }
        }
    }

    private companion object {
        const val TABLE = "items"
        const val PAGE = "<!doctype html><html><body>Sign in</body></html>"

        fun row(id: Int): JsonObject = buildJsonObject { put("id", id) }

        fun title(title: String): JsonObject = buildJsonObject { put("title", title) }
    }
}
