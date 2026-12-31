// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
import Foundation
import SupabaseOfflineCore
import SupabaseOfflineTesting
import Testing
@testable import SupabaseOffline

/// The sync status and the network switch, on the in-memory client.
struct SyncStatusTests {

    /// A row to write.
    private static let tea = TodoRow(id: 3, title: "Tea", done: false)

    /// The project a client built by hand names.
    private static let projectURL = URL(string: "https://project.supabase.co")!

    @Test func turningTheNetworkOffFailsEveryRequestAtOnceAndHoldsSync() async throws {
        // Given a reachable server, and the client's network access turned off
        let server = RecordingFakeServer { _ in .status(201) }
        let client = SupabaseOfflineClient.inMemory(server: server.server)
        try await client.disableNetwork()
        try await client.disableNetwork()

        // When requests that must reach the server are made
        let read = await #expect(throws: OfflineError.self) {
            try await client.from("todos").select(readStrategy: .networkOnly).execute()
        }
        let write = await #expect(throws: OfflineError.self) {
            try await client.from("todos").insert(Self.tea, mutationStrategy: .onlineOnly).execute()
        }
        let call = await #expect(throws: OfflineError.self) {
            try await client.rpc("add_points", params: ["points": 5]).execute()
        }

        // Then each fails at once as a network failure, and nothing is sent
        for error in [read, write, call] {
            #expect(error?.code == .networkDisabled)
            #expect(error?.isNetworkOrConnectivityFailure == true)
        }
        #expect(client.syncStatus.value.network == .disabled)

        // When a write that may queue is made, and a sync asked for
        let outcome = try await client.from("todos").insert(Self.tea).execute()
        let report = try await client.syncPendingMutations()

        // Then it is queued, the sync sends nothing, and nothing goes out by itself either
        #expect(outcome.isQueued)
        #expect(report.syncedCount == 0)
        #expect(report.remainingCount == 1)
        try await Task.sleep(for: .milliseconds(300))
        #expect(server.requests.values.isEmpty)

        // When access is turned back on
        try await client.enableNetwork()

        // Then the queued write is sent by itself
        #expect(client.syncStatus.value.network == .unknown)
        #expect(await eventually { server.requests(withMethod: "POST").count == 1 })
        #expect(await eventually { client.syncStatus.value.pendingMutationCount == 0 })
        try await client.close()
    }

    @Test func aPassThatStopsSaysWhyUntilALaterOneRunsToTheEnd() async throws {
        // Given a queued write and a server that is unavailable
        let clock = ManualClock(now: Date(timeIntervalSince1970: 1_791_115_200))
        let server = RecordingFakeServer { _ in .noConnection }
        let client = SupabaseOfflineClient.inMemory(config: .init(autoSync: false), server: server.server, clock: clock)
        _ = try await client.from("todos").insert(Self.tea).execute()
        server.answer { _ in .json(#"{"code":"PGRST000","message":"unavailable","details":null,"hint":null}"#, status: 503) }

        // When a sync is refused for a while
        let refused = try await client.syncPendingMutations()

        // Then it stops, keeps the write, and the status says why
        #expect(refused.remainingCount == 1)
        #expect(refused.rejected.isEmpty)
        #expect(await eventually { client.syncStatus.value.lastSyncError?.serverError?.status == 503 })
        let serverCause = try #require(client.syncStatus.value.lastSyncError)
        #expect(serverCause.code == .syncFailed)
        #expect(serverCause.serverError?.code == "PGRST000")
        #expect(serverCause.httpStatus == 503)
        #expect(!serverCause.isNetworkOrConnectivityFailure)

        // When a sync cannot reach the server
        server.answer { _ in .noConnection }
        _ = try await client.syncPendingMutations()

        // Then the cause is the network's
        #expect(await eventually { client.syncStatus.value.lastSyncError?.isNetworkOrConnectivityFailure == true })
        #expect(client.syncStatus.value.lastSyncError?.httpStatus == nil)

        // When a sync runs to the end
        server.answer { _ in .status(201) }
        let sent = try await client.syncPendingMutations()

        // Then the cause is cleared and the time recorded
        #expect(sent.syncedCount == 1)
        let settled = SyncStatus(
            network: .unknown,
            pendingMutationCount: 0,
            rejectedMutationCount: 0,
            isSyncing: false,
            lastSyncedAt: clock.now,
            lastSyncError: nil
        )
        #expect(await eventually { client.syncStatus.value == settled })
        try await client.close()
    }

    @Test func aFullListThatHoldsTheQueueShowsUntilThereIsRoom() async throws {
        // Given one write more than the rejected list holds, all queued with no connection
        let server = RecordingFakeServer { _ in .noConnection }
        let client = SupabaseOfflineClient.inMemory(config: .init(autoSync: false), server: server.server)
        for id in 1...101 {
            _ = try await client.from("todos").insert(TodoRow(id: id, title: "Tea", done: false)).execute()
        }
        #expect(!client.syncStatus.value.isHeldByFullList)

        // When the server refuses each for good
        let refusal = #"{"code":"23514","message":"refused","details":null,"hint":null}"#
        server.answer { _ in .json(refusal, status: 422) }
        let report = try await client.syncPendingMutations()

        // Then the last one waits, and the status says so without calling it a failure
        #expect(report.stopReason.kind == .listFull)
        #expect(await eventually { client.syncStatus.value.isHeldByFullList })
        #expect(client.syncStatus.value.lastSyncError == nil)

        // When an entry is dismissed
        server.answer { _ in .status(201) }
        let oldest = try #require(try await client.rejectedMutationList().first)
        try await client.dismissRejectedMutation(id: oldest.id)

        // Then it is sent
        #expect(await eventually { client.syncStatus.value.pendingMutationCount == 0 })
        #expect(await eventually { !client.syncStatus.value.isHeldByFullList })
        try await client.close()
    }

    @Test func theStatusSaysWhenItsCountsHaveBeenRead() async throws {
        // Given a client whose open is held, as a slow disk would hold it, so it has not opened its
        // database yet, and a reader of its status started before the open ends
        let opening = DispatchSemaphore(value: 0)
        let client = SupabaseOfflineClient(supabaseURL: Self.projectURL, supabaseKey: "key", config: .init(autoSync: false)) {
            opening.wait()
            return BridgeTesting.shared.openInMemory(options: $0, server: FakeSilentServer(), clock: nil, realtime: nil, store: nil)
        }
        let seen = RecordingList<SyncStatus>()
        let reader = Task { for try await status in client.syncStatus { seen.append(status) } }
        let starting = client.syncStatus.value

        // When the open is released, the client counts the queue and the reader is handed a
        // counted value, then the client closes
        opening.signal()
        #expect(await eventually { seen.values.last?.isQueueCounted == true })
        let counted = client.syncStatus.value
        try await client.close()
        try await reader.value

        // Then the value it started with said so, with counts of zero for want of a count, and
        // from the first count on it stays counted, in every value the reader was handed and the
        // last value included
        #expect(!starting.isQueueCounted)
        #expect(starting.pendingMutationCount == 0)
        #expect(counted.isQueueCounted)
        #expect(counted.pendingMutationCount == 0)
        #expect(client.syncStatus.value.isQueueCounted)
        let values = seen.values
        #expect(
            zip(values, values.dropFirst()).allSatisfy { earlier, later in !(earlier.isQueueCounted && !later.isQueueCounted) },
            "a counted status was followed by one not counted: \(values)"
        )
    }
}
