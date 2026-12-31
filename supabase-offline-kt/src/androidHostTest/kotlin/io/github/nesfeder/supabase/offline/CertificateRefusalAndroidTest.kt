// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
package io.github.nesfeder.supabase.offline

import io.github.nesfeder.supabase.offline.testdoubles.idleCoroutineScope
import io.github.nesfeder.supabase.offline.testdoubles.newTestOfflineClient
import io.github.nesfeder.supabase.offline.testdoubles.newTestSupabaseClient
import io.ktor.client.engine.mock.MockEngine
import java.security.cert.CertPathValidatorException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A server certificate the device refuses, as a captive portal or a filter that intercepts TLS
 * causes, is a connectivity failure: nothing reached the server, so a write is queued, not thrown.
 */
class CertificateRefusalAndroidTest {

    private val refusals =
        listOf(
            SSLHandshakeException("Trust anchor for certification path not found").apply {
                initCause(CertPathValidatorException("no trust anchor"))
            },
            SSLPeerUnverifiedException("Hostname not verified"),
            SSLException("Unable to parse TLS packet header"),
        )

    @Test
    fun a_refused_certificate_is_a_connectivity_failure() {
        refusals.forEach { refusal ->
            assertTrue(refusal.isNetworkOrConnectivityFailure(), "$refusal")
        }
    }

    @Test
    fun a_write_meeting_one_is_queued_and_a_replay_keeps_it() = runTest {
        refusals.forEach { refusal ->
            // Given
            val client =
                newTestOfflineClient(
                    supabase = newTestSupabaseClient(engine = MockEngine { throw refusal }),
                    coordinatorScope = idleCoroutineScope(),
                    closeWait = 100.milliseconds,
                )

            // When
            val outcome = client.from("items").insert(buildJsonObject { put("id", 1) })
            val report = client.syncPendingMutations()

            // Then
            assertIs<MutationOutcome.Queued>(outcome, "$refusal")
            assertEquals(1, report.remainingCount, "$refusal")
            assertEquals(SyncStopReason.NetworkUnavailable, report.stopReason, "$refusal")
            client.close()
        }
    }
}
