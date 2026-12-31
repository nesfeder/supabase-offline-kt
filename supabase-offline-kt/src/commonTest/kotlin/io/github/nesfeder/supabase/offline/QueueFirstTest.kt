// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
@file:OptIn(ExperimentalCoroutinesApi::class, SupabaseExperimental::class)

package io.github.nesfeder.supabase.offline

import io.github.jan.supabase.annotations.SupabaseExperimental
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.storage.Storage
import io.github.nesfeder.supabase.offline.internal.OfflineClient
import io.github.nesfeder.supabase.offline.internal.testing.InMemoryFileSystem
import io.github.nesfeder.supabase.offline.testdoubles.FakeResumableCache
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.okJson
import io.github.nesfeder.supabase.offline.testdoubles.RecordingPostgrestServer.Companion.postgrestError
import io.github.nesfeder.supabase.offline.testdoubles.newTestOfflineClient
import io.github.nesfeder.supabase.offline.testdoubles.newTestSupabaseClient
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.Path.Companion.toPath

/**
 * A `QueueFirst` write returns as soon as the device holds it, whatever the network does: a server
 * that takes the connection and never answers does not hold the caller. The library sends it by
 * itself, in order, and puts a refusal on the rejected list.
 */
class QueueFirstTest {

    /** A client whose work and whose server's answers all run on this test's scheduler. */
    private class Rig(
        val server: RecordingPostgrestServer,
        val client: OfflineClient,
        val scope: CoroutineScope,
    )

    private fun TestScope.rig(
        autoSync: Boolean = true,
        dispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
    ): Rig {
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val server = RecordingPostgrestServer(engineDispatcher = dispatcher)
        val client =
            newTestOfflineClient(
                supabase =
                    newTestSupabaseClient(engine = server.engine) {
                        install(Postgrest) { maxRetries = 0 }
                        install(Storage) { resumable { cache = FakeResumableCache() } }
                    },
                coordinatorScope = scope,
                baseDirectoryProvider = { "/data".toPath() },
                fileSystem = InMemoryFileSystem(Clock.System),
                syncFile = {},
                config = Offline.Config().apply { this.autoSync = autoSync },
            )
        return Rig(server, client, scope)
    }

    @Test
    fun a_write_returns_once_stored_while_the_server_never_answers() = runTest {
        // Given — a connection that opens and carries nothing,
        // on real threads, as an app's client runs
        val rig = rig(dispatcher = Dispatchers.Default)
        rig.server.answer = { awaitCancellation() }

        // When — each kind of write, given less than a request's timeout
        val outcomes = soon {
            val items = rig.client.from(TABLE)
            listOf(
                items.insert(row(1), STRATEGY),
                items.upsert(row(2), STRATEGY),
                items.update(row(1), STRATEGY) { filter { eq("id", 1) } },
                items.delete(STRATEGY) { filter { eq("id", 2) } },
            )
        }
        val upload = soon {
            rig.client.storage.from("photos").upload("a.png", byteArrayOf(1), STRATEGY)
        }

        // Then — every one of them is on the device, waiting
        outcomes.forEach { outcome -> assertIs<MutationOutcome.Queued>(outcome) }
        assertIs<UploadOutcome.Queued>(upload)
        assertEquals(5, rig.client.pendingMutationCount())
        rig.scope.cancel()
    }

    /** [block], failed when it takes five seconds: supabase-kt's requests time out at ten. */
    private suspend fun <T> soon(block: suspend () -> T): T =
        withContext(Dispatchers.Default) { withTimeout(5.seconds) { block() } }

    @Test
    fun the_library_sends_the_writes_by_itself_and_in_order() = runTest {
        for (autoSync in listOf(true, false)) {
            // Given
            val rig = rig(autoSync)

            // When — two writes, and no call that syncs
            rig.client.from(TABLE).insert(row(1), STRATEGY)
            rig.client.from(TABLE).insert(row(2), STRATEGY)
            advanceTimeBy(1.seconds)
            runCurrent()

            // Then
            val sent = rig.server.requests.filter { it.method == "POST" }.map { it.body }
            assertEquals(listOf("[${row(1)}]", "[${row(2)}]"), sent, "autoSync $autoSync")
            assertEquals(0, rig.client.pendingMutationCount())
            rig.scope.cancel()
        }
    }

    @Test
    fun a_refusal_goes_to_the_rejected_list_instead_of_being_thrown() = runTest {
        // Given
        val rig = rig()
        rig.server.answer = { postgrestError(HttpStatusCode.Forbidden) }

        // When
        val outcome = rig.client.from(TABLE).insert(row(1), STRATEGY)
        advanceTimeBy(1.seconds)
        runCurrent()

        // Then
        assertIs<MutationOutcome.Queued>(outcome)
        val refused = rig.client.rejectedMutationList().single()
        assertEquals(403, refused.serverError?.status)
        rig.scope.cancel()
    }

    @Test
    fun a_write_the_queue_cannot_hold_is_still_sent_at_once() = runTest {
        // Given / When — a dry run
        val rig = rig()
        rig.server.answer = { okJson("[]") }
        val outcome =
            rig.client.from(TABLE).insert(row(1), STRATEGY) {
                headers["Prefer"] = "tx=rollback"
            }

        // Then — answered by the server, never queued
        assertIs<MutationOutcome.Applied>(outcome)
        assertEquals(0, rig.client.pendingMutationCount())
        rig.scope.cancel()
    }

    private companion object {
        const val TABLE = "items"

        val STRATEGY: MutationStrategy = MutationStrategy.QueueFirst

        fun row(id: Int): JsonObject = buildJsonObject { put("id", id) }
    }
}
