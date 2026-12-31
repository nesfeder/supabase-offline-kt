// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
@file:OptIn(ExperimentalCoroutinesApi::class, SupabaseExperimental::class)

package io.github.nesfeder.supabase.offline

import io.github.jan.supabase.annotations.SupabaseExperimental
import io.github.jan.supabase.postgrest.Postgrest
import io.github.nesfeder.supabase.offline.internal.OfflineClient
import io.github.nesfeder.supabase.offline.internal.db.MutationDao
import io.github.nesfeder.supabase.offline.testdoubles.FakeMutationDao
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.connectivityFailure
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.okJson
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.postgrestError
import io.github.nesfeder.supabase.offline.testdoubles.newTestOfflineClient
import io.github.nesfeder.supabase.offline.testdoubles.newTestSupabaseClient
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A row sent without its primary key gets a new one each time it arrives, so the library never
 * sends one again by its own timer once it may have arrived: it waits for another write, the
 * network, the session or the app's sync. One that certainly never arrived is tried again.
 */
class InsertWithoutItsKeyTest {

    private class Rig(
        val server: RecordingPostgrestServer,
        val client: OfflineClient,
        val scope: CoroutineScope,
    ) {
        /** How many times the row titled [title] was sent. */
        fun sends(title: String): Int =
            server.requests.count { request -> "\"$title\"" in request.body }

        /**
         * How many times the row titled `a` was sent, and how many writes wait, with the client
         * stopped: a failed check would otherwise leave an endless timer on the test's clock.
         */
        suspend fun endedWith(): Pair<Int, Int> {
            val waiting = client.pendingMutationCount()
            scope.cancel()
            return sends("a") to waiting
        }
    }

    private fun TestScope.rig(
        mutationDao: MutationDao = FakeMutationDao(),
        networkAvailability: Flow<Boolean>? = null,
    ): Rig {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val server = RecordingPostgrestServer(engineDispatcher = dispatcher)
        val client =
            newTestOfflineClient(
                supabase =
                    newTestSupabaseClient(engine = server.engine) {
                        install(Postgrest) { maxRetries = 0 }
                    },
                coordinatorScope = scope,
                mutationDao = mutationDao,
                networkAvailability = networkAvailability,
            )
        return Rig(server, client, scope)
    }

    private fun TestScope.pass(duration: Duration) {
        advanceTimeBy(duration)
        runCurrent()
    }

    @Test
    fun one_whose_answer_was_lost_is_not_sent_again_by_the_timer() = runTest {
        for (strategy in listOf(MutationStrategy.QueueFirst, MutationStrategy.QueueIfOffline)) {
            for (upsert in listOf(false, true)) {
                // Given — a server whose answers are lost, though it may have taken the row
                val rig = rig()
                rig.server.answer = { connectivityFailure() }

                // When
                if (upsert) rig.client.from(TABLE).upsert(titled("a"), strategy)
                else rig.client.from(TABLE).insert(titled("a"), strategy)
                pass(1.hours)

                // Then — sent once, and still queued
                assertEquals(1 to 1, rig.endedWith(), "$strategy upsert=$upsert")
            }
        }
    }

    @Test
    fun another_write_the_network_and_the_apps_sync_still_send_it() = runTest {
        // Given
        val online = MutableStateFlow(true)
        val rig = rig(networkAvailability = online)
        rig.server.answer = { connectivityFailure() }
        rig.client.from(TABLE).insert(titled("a"))
        pass(10.minutes)
        val sends = mutableListOf(rig.sends("a"))

        // When — another write is queued behind it, the network comes back, then the app syncs
        rig.client.from(TABLE).insert(titled("b"))
        pass(10.minutes)
        sends += rig.sends("a")
        online.value = false
        pass(1.seconds)
        online.value = true
        pass(10.minutes)
        sends += rig.sends("a")
        rig.client.syncPendingMutations()
        pass(10.minutes)
        sends += rig.sends("a")
        rig.server.answer = { okJson("[]") }
        rig.client.syncPendingMutations()

        // Then — each sent it once more, never ahead of its turn
        val ended = rig.endedWith()
        assertEquals(listOf(1, 2, 3, 4), sends)
        assertEquals(5 to 0, ended)
        assertEquals(1, rig.sends("b"))
    }

    @Test
    fun writes_queued_behind_it_do_not_send_it_faster_than_a_growing_wait() = runTest {
        // Given
        val rig = rig()
        rig.server.answer = { connectivityFailure() }
        rig.client.from(TABLE).insert(titled("a"), MutationStrategy.QueueFirst)

        // When — a write every second for a minute
        repeat(60) { index ->
            pass(1.seconds)
            rig.client.from(TABLE).insert(titled("later $index"), MutationStrategy.QueueFirst)
        }

        // Then — 1, 2, 4, 8, 16, 32 s apart
        val (sends, _) = rig.endedWith()
        assertTrue(sends <= 7, "$sends")
    }

    @Test
    fun one_that_certainly_never_arrived_is_tried_again() = runTest {
        for (reachesServer in listOf(false, true)) {
            // Given — two sends that did nothing, then a server that takes it
            val rig = rig()
            rig.server.answer = {
                when {
                    rig.sends("a") > 2 -> okJson("[]")
                    // The database failed the statement, so it wrote nothing
                    reachesServer ->
                        postgrestError(HttpStatusCode.InternalServerError, code = "XX000")
                    else -> throw ConnectTimeoutException("connect timed out", null)
                }
            }

            // When
            rig.client.from(TABLE).insert(titled("a"), MutationStrategy.QueueFirst)
            pass(30.seconds)

            // Then
            assertEquals(3 to 0, rig.endedWith(), "reaches the server: $reachesServer")
        }

        // Given — a server that turns the first send away, asking for a wait
        val rig = rig()
        rig.server.answer = {
            if (rig.sends("a") > 1) okJson("[]")
            else
                respond(
                    "slow down",
                    HttpStatusCode.TooManyRequests,
                    headersOf(HttpHeaders.RetryAfter, "90"),
                )
        }

        // When
        rig.client.from(TABLE).insert(titled("a"), MutationStrategy.QueueFirst)
        pass(89.seconds)
        val sendsWithinTheWait = rig.sends("a")
        pass(30.seconds)

        // Then — sent again once the wait is over
        val ended = rig.endedWith()
        assertEquals(1, sendsWithinTheWait)
        assertEquals(2 to 0, ended)
    }

    @Test
    fun one_whose_token_was_refused_is_tried_again() = runTest {
        for (code in listOf("PGRST301", "PGRST303")) {
            assertEquals(
                3 to 0,
                sentAfterTwo { postgrestError(HttpStatusCode.Unauthorized, code = code) },
                code,
            )
        }
    }

    @Test
    fun one_that_got_no_pooled_connection_is_tried_again() = runTest {
        assertEquals(
            3 to 0,
            sentAfterTwo { postgrestError(HttpStatusCode.GatewayTimeout, code = "PGRST003") },
        )
    }

    @Test
    fun one_a_read_only_database_refused_is_tried_again() = runTest {
        assertEquals(
            3 to 0,
            sentAfterTwo { postgrestError(HttpStatusCode.MethodNotAllowed, code = "25006") },
        )
    }

    @Test
    fun one_whose_answer_does_not_say_whether_it_ran_is_not_sent_again_by_the_timer() = runTest {
        val unavailable = HttpStatusCode.ServiceUnavailable
        for (code in listOf("PGRST001", "08006", "57P01")) {
            assertEquals(1 to 1, sentAfterTwo { postgrestError(unavailable, code = code) }, code)
        }
        for (status in listOf(408, 502, 503, 504)) {
            assertEquals(
                1 to 1,
                sentAfterTwo { respond("", HttpStatusCode.fromValue(status)) },
                "$status",
            )
        }
        val page = headersOf(HttpHeaders.ContentType, "text/html")
        assertEquals(
            1 to 1,
            sentAfterTwo { respond("<html></html>", HttpStatusCode.Forbidden, page) },
        )
    }

    /**
     * How many times an insert was sent in a minute, and how many writes wait, when [answer] meets
     * its first two sends and the server takes the next.
     */
    private suspend fun TestScope.sentAfterTwo(
        answer: MockRequestHandleScope.() -> HttpResponseData
    ): Pair<Int, Int> {
        val rig = rig()
        rig.server.answer = { if (rig.sends("a") > 2) okJson("[]") else answer() }
        rig.client.from(TABLE).insert(titled("a"), MutationStrategy.QueueFirst)
        pass(1.minutes)
        return rig.endedWith()
    }

    @Test
    fun a_lost_answer_is_remembered_past_a_later_failure_and_a_new_client() = runTest {
        // Given — an answer lost, then the app closed and opened again with no connection
        val mutationDao = FakeMutationDao()
        val first = rig(mutationDao)
        first.server.answer = { connectivityFailure() }
        first.client.from(TABLE).insert(titled("a"))
        pass(1.minutes)
        first.scope.cancel()
        val second = rig(mutationDao)
        second.server.answer = { throw ConnectTimeoutException("connect timed out", null) }

        // When
        pass(1.hours)

        // Then — opening tried it once, and the timer not at all
        assertEquals(1 to 1, second.endedWith())
    }

    private companion object {
        const val TABLE = "items"

        fun titled(title: String): JsonObject = buildJsonObject { put("title", title) }
    }
}
