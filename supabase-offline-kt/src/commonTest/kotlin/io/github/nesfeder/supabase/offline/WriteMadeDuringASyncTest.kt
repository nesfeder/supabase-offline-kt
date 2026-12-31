// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
@file:OptIn(ExperimentalCoroutinesApi::class, SupabaseExperimental::class)

package io.github.nesfeder.supabase.offline

import io.github.jan.supabase.annotations.SupabaseExperimental
import io.github.jan.supabase.postgrest.Postgrest
import io.github.nesfeder.supabase.offline.internal.OfflineClient
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.connectivityFailure
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.okJson
import io.github.nesfeder.supabase.offline.testdoubles.newTestOfflineClient
import io.github.nesfeder.supabase.offline.testdoubles.newTestSupabaseClient
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A write made while the app's sync has an earlier one on the wire goes right after it, in order
 * and once, with nothing else to ask for it; and when the earlier one fails, it does not send that
 * one again before its wait is over.
 */
class WriteMadeDuringASyncTest {

    private class Rig(
        val server: RecordingPostgrestServer,
        val client: OfflineClient,
        val scope: CoroutineScope,
        val held: CompletableDeferred<Unit> = CompletableDeferred(),
    ) {
        /** What reached the server since it was mended, by table and row, in order. */
        val sent = mutableListOf<String>()
    }

    /** A client with write 1 queued, whose server holds the first request once it is reached. */
    private suspend fun TestScope.rig(autoSync: Boolean, firstFails: Boolean = false): Rig {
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
                config = Offline.Config().apply { this.autoSync = autoSync },
            )
        val rig = Rig(server, client, scope)
        // With autoSync the library's own next try is most of a minute away by then
        server.answer = { connectivityFailure() }
        client.from(TABLE).insert(row(1))
        advanceTimeBy(10.minutes)
        runCurrent()
        server.answer = { request ->
            rig.sent += "${request.table} ${request.body}"
            if (rig.sent.size > 1) okJson("[]")
            else {
                rig.held.await()
                if (firstFails)
                    respond(
                        "",
                        HttpStatusCode.TooManyRequests,
                        headersOf(HttpHeaders.RetryAfter, "90"),
                    )
                else okJson("[]")
            }
        }
        return rig
    }

    @Test
    fun it_goes_right_after_the_one_on_the_wire() = runTest {
        for (autoSync in listOf(true, false)) {
            for (strategy in listOf(MutationStrategy.QueueIfOffline, MutationStrategy.QueueFirst)) {
                // Given — the app's sync, with write 1 on the wire
                val rig = rig(autoSync)
                val sync = async { rig.client.syncPendingMutations() }
                runCurrent()
                assertEquals(listOf(sentRow(1)), rig.sent)

                // When — two more are made, and then the first lands
                rig.client.from(TABLE).insert(row(2), strategy)
                rig.client.from(TABLE).insert(row(3), strategy)
                runCurrent()
                rig.held.complete(Unit)
                runCurrent()

                // Then — no time has passed, and the sync the app waits for sent them all
                val case = "autoSync $autoSync, $strategy"
                assertEquals(listOf(sentRow(1), sentRow(2), sentRow(3)), rig.sent, case)
                assertEquals(0, rig.client.pendingMutationCount(), case)
                val report = sync.await()
                assertEquals(3 to 0, report.syncedCount to report.remainingCount, case)
                advanceTimeBy(1.hours)
                assertEquals(3, rig.sent.size, case)
                rig.scope.cancel()
            }
        }
    }

    @Test
    fun one_to_another_table_than_the_sync_was_for_goes_too() = runTest {
        // Given
        val rig = rig(autoSync = false)
        val sync = async { rig.client.syncPendingMutations(TABLE) }
        runCurrent()

        // When
        rig.client.from(OTHER_TABLE).insert(row(2))
        runCurrent()
        rig.held.complete(Unit)
        runCurrent()

        // Then — not by that sync, which was for one table
        assertEquals(listOf(sentRow(1), sentRow(2, OTHER_TABLE)), rig.sent)
        assertEquals(1, sync.await().syncedCount)
        rig.scope.cancel()
    }

    @Test
    fun it_goes_though_the_sync_was_canceled() = runTest {
        // Given
        val rig = rig(autoSync = false)
        val sync = async { rig.client.syncPendingMutations() }
        runCurrent()

        // When — the screen that asked for the sync goes away
        rig.client.from(TABLE).insert(row(2))
        runCurrent()
        sync.cancel()
        runCurrent()
        rig.held.complete(Unit)
        runCurrent()

        // Then
        assertEquals(listOf(sentRow(1), sentRow(2)), rig.sent)
        sync.cancelAndJoin()
        rig.scope.cancel()
    }

    @Test
    fun it_does_not_send_a_failed_one_again_before_its_wait_is_over() = runTest {
        for (autoSync in listOf(true, false)) {
            for (canceled in listOf(false, true)) {
                // Given
                val rig = rig(autoSync, firstFails = true)
                val sync = async { rig.client.syncPendingMutations() }
                runCurrent()
                rig.client.from(TABLE).insert(row(2))
                runCurrent()
                if (canceled) sync.cancel()

                // When — the server asks for 90 seconds
                rig.held.complete(Unit)
                advanceTimeBy(89.seconds)

                // Then
                val case = "autoSync $autoSync, canceled $canceled"
                assertEquals(listOf(sentRow(1)), rig.sent, case)
                advanceTimeBy(80.seconds)
                val all = listOf(sentRow(1), sentRow(1), sentRow(2))
                assertEquals(if (autoSync) all else all.take(1), rig.sent, case)
                sync.cancelAndJoin()
                rig.scope.cancel()
            }
        }
    }

    private companion object {
        const val TABLE = "items"
        const val OTHER_TABLE = "notes"

        fun row(id: Int): JsonObject = buildJsonObject { put("id", id) }

        fun sentRow(id: Int, table: String = TABLE): String = "$table [${row(id)}]"
    }
}
