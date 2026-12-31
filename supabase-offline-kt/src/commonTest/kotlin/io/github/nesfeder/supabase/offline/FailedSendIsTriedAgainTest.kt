// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
@file:OptIn(ExperimentalCoroutinesApi::class, SupabaseExperimental::class)

package io.github.nesfeder.supabase.offline

import io.github.jan.supabase.annotations.SupabaseExperimental
import io.github.jan.supabase.postgrest.Postgrest
import io.github.nesfeder.supabase.offline.internal.OfflineClient
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.connectivityFailure
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.gatewayError
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.okJson
import io.github.nesfeder.supabase.offline.testdoubles.newTestOfflineClient
import io.github.nesfeder.supabase.offline.testdoubles.newTestSupabaseClient
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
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
 * A queued write whose send failed for a reason that may pass is tried again by the library itself,
 * after a wait that grows, until it lands: no other write, no network change and no call of the app
 * is needed. Nothing runs while nothing waits, while the monitor says offline, or once closed.
 */
class FailedSendIsTriedAgainTest {

    private class Rig(
        val server: RecordingPostgrestServer,
        val client: OfflineClient,
        val scope: CoroutineScope,
        val sentAt: MutableList<Long>,
    )

    private fun TestScope.rig(
        autoSync: Boolean = true,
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
                networkAvailability = networkAvailability,
                config = Offline.Config().apply { this.autoSync = autoSync },
            )
        return Rig(server, client, scope, mutableListOf())
    }

    /** Fails the first [failures] requests, each by [failing], and answers the rest. */
    private fun TestScope.failFirst(rig: Rig, failures: Int, page: HttpStatusCode? = null) {
        rig.server.answer = {
            rig.sentAt += testScheduler.currentTime
            when {
                rig.sentAt.size > failures -> okJson("[]")
                page != null -> gatewayError(page)
                else -> connectivityFailure()
            }
        }
    }

    private fun TestScope.pass(duration: kotlin.time.Duration) {
        advanceTimeBy(duration)
        runCurrent()
    }

    @Test
    fun a_write_whose_first_sends_failed_lands_by_itself() = runTest {
        for (strategy in listOf(MutationStrategy.QueueFirst, MutationStrategy.QueueIfOffline)) {
            for (page in
                listOf(null, HttpStatusCode.ServiceUnavailable, HttpStatusCode.Forbidden)) {
                // Given — three failures
                val rig = rig()
                failFirst(rig, failures = 3, page = page)

                // When
                rig.client.from(TABLE).insert(row(1), strategy)
                pass(30.seconds)

                // Then — sent four times, each wait longer than the last, and nothing after
                assertEquals(0, rig.client.pendingMutationCount(), "$strategy $page")
                assertEquals(4, rig.sentAt.size, "$strategy $page")
                val waits = rig.sentAt.zipWithNext { earlier, later -> later - earlier }
                assertTrue(waits[0] in 1_000L..1_250L, "$waits")
                assertTrue(waits[1] in 2_000L..2_500L, "$waits")
                assertTrue(waits[2] in 4_000L..5_000L, "$waits")
                pass(1.hours)
                assertEquals(4, rig.sentAt.size, "$strategy $page")
                rig.scope.cancel()
            }
        }
    }

    @Test
    fun the_wait_is_capped_and_ends_with_the_client() = runTest {
        // Given — a server that never recovers
        val rig = rig()
        failFirst(rig, failures = Int.MAX_VALUE)
        rig.client.from(TABLE).insert(row(1), MutationStrategy.QueueFirst)

        // When
        pass(20.minutes)

        // Then — about once a minute
        val waits = rig.sentAt.zipWithNext { earlier, later -> later - earlier }
        assertTrue(waits.size > 10, "$waits")
        assertTrue(waits.drop(6).all { it in 60_000L..75_000L }, "$waits")

        // And nothing once the scope is gone
        val sent = rig.sentAt.size
        rig.scope.cancel()
        pass(1.hours)
        assertEquals(sent, rig.sentAt.size)
    }

    @Test
    fun it_waits_as_long_as_the_server_asked() = runTest {
        for (strategy in listOf(MutationStrategy.QueueFirst, MutationStrategy.QueueIfOffline)) {
            // Given
            val rig = rig()
            rig.server.answer = {
                rig.sentAt += testScheduler.currentTime
                if (rig.sentAt.size > 1) okJson("[]")
                else
                    respond(
                        "",
                        HttpStatusCode.TooManyRequests,
                        headersOf(HttpHeaders.RetryAfter, "90"),
                    )
            }

            // When / Then
            rig.client.from(TABLE).insert(row(1), strategy)
            pass(89.seconds)
            assertEquals(1, rig.sentAt.size, "$strategy")
            pass(3.seconds)
            assertEquals(2, rig.sentAt.size, "$strategy")
            assertEquals(0, rig.client.pendingMutationCount(), "$strategy")
            rig.scope.cancel()
        }
    }

    @Test
    fun a_failed_sync_of_the_apps_own_is_followed_up() = runTest {
        // Given
        val rig = rig()
        failFirst(rig, failures = 2)
        rig.client.from(TABLE).insert(row(1))

        // When — the app syncs at once, before the library's own turn
        rig.client.syncPendingMutations()
        pass(5.seconds)

        // Then
        assertEquals(0, rig.client.pendingMutationCount())
        rig.scope.cancel()
    }

    @Test
    fun nothing_is_tried_while_the_monitor_says_offline_or_the_app_syncs_itself() = runTest {
        val offline = rig(networkAvailability = MutableStateFlow(false))
        for (rig in listOf(offline, rig(autoSync = false))) {
            // Given — a client that has opened with nothing queued
            pass(1.seconds)
            failFirst(rig, failures = 1)
            rig.client.from(TABLE).insert(row(1))
            val sent = rig.sentAt.size

            // When
            pass(1.hours)

            // Then
            assertEquals(sent, rig.sentAt.size)
            assertEquals(1, rig.client.pendingMutationCount())
            rig.scope.cancel()
        }
    }

    private companion object {
        const val TABLE = "items"

        fun row(id: Int): JsonObject = buildJsonObject { put("id", id) }
    }
}
