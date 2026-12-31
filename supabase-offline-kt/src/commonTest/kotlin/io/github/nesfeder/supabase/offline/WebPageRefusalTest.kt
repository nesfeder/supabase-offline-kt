// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
package io.github.nesfeder.supabase.offline

import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.storage.Storage
import io.github.nesfeder.supabase.offline.internal.testing.InMemoryFileSystem
import io.github.nesfeder.supabase.offline.testdoubles.FakeResumableCache
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.connectivityFailure
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.gatewayError
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.okJson
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.postgrestError
import io.github.nesfeder.supabase.offline.testdoubles.idleCoroutineScope
import io.github.nesfeder.supabase.offline.testdoubles.newTestOfflineClient
import io.github.nesfeder.supabase.offline.testdoubles.newTestSupabaseClient
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headers
import io.ktor.http.headersOf
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Path.Companion.toPath

/**
 * A web page that answers a write with an error is a filter's or a portal's, not the server's
 * refusal: the write stays queued. The server's own refusals keep their meaning, and no pass drops
 * a write to make room for another's refusal.
 */
class WebPageRefusalTest {

    private val server = RecordingPostgrestServer()

    private val client =
        newTestOfflineClient(
            supabase =
                newTestSupabaseClient(engine = server.engine) {
                    install(Postgrest) { maxRetries = 0 }
                    install(Storage) { resumable { cache = FakeResumableCache() } }
                },
            coordinatorScope = idleCoroutineScope(),
            closeWait = 100.milliseconds,
            baseDirectoryProvider = { "/data".toPath() },
            fileSystem = InMemoryFileSystem(Clock.System),
            syncFile = {},
        )

    @AfterTest fun tearDown() = runTest { client.close() }

    private suspend fun queue(count: Int) {
        server.answer = { connectivityFailure() }
        repeat(count) { index -> client.from(TABLE).insert(row(index)) }
    }

    @Test
    fun a_queue_met_by_a_filters_page_stays_whole() = runTest {
        // Given
        queue(130)
        for (status in PAGE_STATUSES) {
            // When
            server.answer = { gatewayError(status) }
            val report = client.syncPendingMutations()

            // Then
            assertEquals(130, report.remainingCount, "$status")
            assertEquals(SyncStopReason.NetworkUnavailable, report.stopReason, "$status")
            assertEquals(emptyList(), client.rejectedMutationList(), "$status")
        }

        // And the server gets every one once it is reached
        server.answer = { okJson("[]") }
        assertEquals(130, client.syncPendingMutations().syncedCount)
    }

    @Test
    fun a_write_sent_at_once_is_queued_or_throws_as_with_no_connection() = runTest {
        for (status in PAGE_STATUSES) {
            // Given
            server.answer = { gatewayError(status) }

            // When / Then
            val outcome = client.from(TABLE).insert(row(1))
            assertIs<MutationOutcome.Queued>(outcome, "$status")
            client.discardPendingMutation(outcome.pendingMutation.id)
            val failure =
                assertFailsWith<Exception>("$status") {
                    client.from(TABLE).insert(row(1), MutationStrategy.OnlineOnly)
                }
            assertTrue(failure.isNetworkOrConnectivityFailure(), "$status")
            val upload =
                client.storage
                    .from("photos")
                    .upload("a.png", byteArrayOf(1), MutationStrategy.QueueIfOffline)
            assertIs<UploadOutcome.Queued>(upload, "$status")
            assertEquals(1, client.syncPendingMutations().remainingCount, "$status")
            client.discardPendingMutation(upload.pendingUpload.id)
        }
    }

    @Test
    fun a_redirect_or_a_proxys_sign_in_with_no_page_is_no_answer_either() = runTest {
        // Given
        queue(1)

        for (status in listOf(HttpStatusCode.Found, HttpStatusCode.ProxyAuthenticationRequired)) {
            server.answer = { respond("", status) }

            // When / Then
            assertEquals(
                SyncStopReason.NetworkUnavailable,
                client.syncPendingMutations().stopReason,
            )
        }
        assertEquals(1, client.pendingMutationCount())
    }

    @Test
    fun the_servers_own_refusals_keep_their_meaning() = runTest {
        for ((name, refusal) in REFUSALS) {
            // Given
            queue(1)

            // When
            server.answer = refusal
            val report = client.syncPendingMutations()

            // Then
            assertEquals(0, report.remainingCount, name)
            assertEquals(1, report.rejected.size, name)
            client.dismissRejectedMutation(client.rejectedMutationList().single().id)
            val thrown = assertFailsWith<Exception>(name) { client.from(TABLE).insert(row(1)) }
            assertEquals(false, thrown.isNetworkOrConnectivityFailure(), name)
        }

        // And Storage's
        server.answer = {
            respond(
                """{"statusCode":"403","error":"Unauthorized","message":"row-level security"}""",
                HttpStatusCode.BadRequest,
                headersOf(HttpHeaders.ContentType, "application/json; charset=utf-8"),
            )
        }
        assertFailsWith<Exception> {
            client.storage
                .from("photos")
                .upload("a.png", byteArrayOf(1), MutationStrategy.QueueIfOffline)
        }
        assertEquals(0, client.pendingMutationCount())
    }

    @Test
    fun a_page_about_this_one_requests_size_is_a_refusal() = runTest {
        for (status in listOf(HttpStatusCode.PayloadTooLarge, HttpStatusCode.RequestURITooLong)) {
            // Given — a write a gateway always turns away for its size, and one behind it
            queue(2)
            server.answer = {
                if ("\"id\":0" in server.requests.last().body) gatewayError(status)
                else okJson("[]")
            }

            // When
            val report = client.syncPendingMutations()

            // Then — it holds nothing, and says what it was refused with
            assertEquals(1 to 0, report.syncedCount to report.remainingCount, "$status")
            assertEquals(status.value, report.rejected.single().serverError?.status, "$status")
            client.dismissRejectedMutation(report.rejected.single().id)
            server.answer = { gatewayError(status) }
            val thrown = assertFailsWith<Exception> { client.from(TABLE).insert(row(0)) }
            assertEquals(status.value, thrown.httpStatusOrNull())
        }
    }

    @Test
    fun a_full_rejected_list_stops_the_pass_and_loses_nothing() = runTest {
        // Given — more refusals than the list holds
        queue(130)
        server.answer = { postgrestError(HttpStatusCode.Forbidden) }

        // When
        val report = client.syncPendingMutations()

        // Then
        assertEquals(100, client.rejectedMutationList().size)
        assertEquals(30, report.remainingCount)
        assertEquals(30, client.pendingMutationCount())
        assertNotEquals<Any>(SyncStopReason.Completed, report.stopReason)
        assertEquals("[${row(0)}]", client.rejectedMutationList().first().body.toString())

        // When — room is made, and the server takes the rest
        client.dismissRejectedMutation(client.rejectedMutationList().first().id)
        server.answer = { okJson("[]") }

        // Then
        assertEquals(30, client.syncPendingMutations().syncedCount)
    }

    @Test
    fun a_database_gone_read_only_keeps_every_write_queued() = runTest {
        // Given — a full disk, as PostgREST answers it
        queue(3)
        server.answer = { postgrestError(HttpStatusCode.MethodNotAllowed, code = "25006") }

        // When / Then
        assertEquals(3, client.syncPendingMutations().remainingCount)
        assertEquals(emptyList(), client.rejectedMutationList())
        server.answer = { okJson("[]") }
        client.syncPendingMutations()

        // And one sent at once is queued
        server.answer = { postgrestError(HttpStatusCode.MethodNotAllowed, code = "25006") }
        assertIs<MutationOutcome.Queued>(client.from(TABLE).insert(row(9)))
    }

    private companion object {
        const val TABLE = "items"

        val PAGE_STATUSES =
            listOf(302, 307, 401, 403, 404, 407, 451, 500, 511).map(HttpStatusCode::fromValue)

        /** The shapes an answer of the project's own takes, none of them a page. */
        val REFUSALS: Map<String, suspend MockRequestHandleScope.(Any) -> HttpResponseData> =
            mapOf(
                "PostgREST" to { postgrestError(HttpStatusCode.Forbidden) },
                "the gateway, JSON" to
                    {
                        respond(
                            """{"message":"You cannot consume this service"}""",
                            HttpStatusCode.Forbidden,
                            headersOf(HttpHeaders.ContentType, "application/json; charset=utf-8"),
                        )
                    },
                "the gateway, plain text" to
                    {
                        respond(
                            "RBAC: access denied",
                            HttpStatusCode.Forbidden,
                            headersOf(HttpHeaders.ContentType, "text/plain"),
                        )
                    },
                "no body and no type" to { respond("", HttpStatusCode.Forbidden, headers {}) },
            )

        fun row(id: Int): JsonObject = buildJsonObject { put("id", id) }
    }
}
