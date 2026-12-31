// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
package io.github.nesfeder.supabase.offline

import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.storage.BucketApi
import io.github.jan.supabase.storage.Storage
import io.github.nesfeder.supabase.offline.internal.testing.InMemoryFileSystem
import io.github.nesfeder.supabase.offline.testdoubles.FakeResumableCache
import io.github.nesfeder.supabase.offline.testdoubles.idleCoroutineScope
import io.github.nesfeder.supabase.offline.testdoubles.newTestOfflineClient
import io.github.nesfeder.supabase.offline.testdoubles.newTestSupabaseClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.concurrent.Volatile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath

/**
 * A Storage write answered `200` with a web page (a captive portal's, a filter's) has not reached
 * Storage: a queued upload stays queued, and any other write throws a connectivity failure.
 */
class StorageAnsweredByAPageTest {

    @Volatile private var portal = true

    /** Whether answers name their type. */
    @Volatile private var typed = true

    private val engine = MockEngine {
        if (portal)
            respond(
                "<!doctype html><html><body>Sign in</body></html>",
                HttpStatusCode.OK,
                if (typed) headersOf(HttpHeaders.ContentType, "text/html") else headersOf(),
            )
        else
            respond(
                """{"Key":"photos/a.png","Id":"id-1","message":"Successfully done"}""",
                HttpStatusCode.OK,
                if (typed) headersOf(HttpHeaders.ContentType, "application/json; charset=utf-8")
                else headersOf(),
            )
    }

    private val client =
        newTestOfflineClient(
            supabase =
                newTestSupabaseClient(engine = engine) {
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

    @Test
    fun an_upload_that_may_be_queued_stays_queued_until_storage_takes_it() = runTest {
        // When — sent at once, then by a pass, a page answering both
        val outcome =
            client.storage.from(BUCKET).upload(PATH, BYTES, MutationStrategy.QueueIfOffline)
        val report = client.syncPendingMutations()

        // Then
        assertIs<UploadOutcome.Queued>(outcome)
        assertEquals(1, report.remainingCount)
        assertEquals(SyncStopReason.NetworkUnavailable, report.stopReason)

        // And Storage gets it once it is reached
        portal = false
        assertEquals(0, client.syncPendingMutations().remainingCount)
        assertEquals(emptyList(), client.storage.rejectedUploadList())
    }

    @Test
    fun any_other_write_throws_a_connectivity_failure() = runTest {
        val writes: Map<String, suspend (BucketApi) -> Unit> =
            mapOf(
                "upload" to { it.upload(PATH, BYTES) },
                "update" to { it.update(PATH, BYTES) },
                "signed" to { it.uploadToSignedUrl(PATH, "token", BYTES) },
                "delete" to { it.delete(PATH) },
                "move" to { it.move(PATH, "b.png") },
                "copy" to { it.copy(PATH, "b.png") },
                "public" to { it.changePublicStatusTo(true) },
            )
        for ((name, write) in writes) for (named in listOf(true, false)) {
            // Given / When / Then — a page is a failure, Storage's own answer is not, whether or
            // not either says what it is
            typed = named
            portal = true
            val failure =
                assertFailsWith<UnrecognizedResponseException>(name) {
                    write(client.storage.from(BUCKET))
                }
            assertTrue(failure.isNetworkOrConnectivityFailure(), name)
            portal = false
            write(client.storage.from(BUCKET))
        }
    }

    private companion object {
        const val BUCKET = "photos"
        const val PATH = "a.png"
        val BYTES = byteArrayOf(1, 2, 3)
    }
}
