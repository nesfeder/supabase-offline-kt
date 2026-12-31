# Failures and the rejected list

A failure is either the network's or the server's. On the network's, the library serves the cache
or keeps the write queued; on the server's, it hands you supabase-kt's own exception, unchanged. A
queued write the server refuses later, on replay, is thrown at no one: it goes to the rejected
list, which your app shows; one whose row moved on the server meanwhile is a conflict
([Conflicts](#conflicts)). The samples turn every failure a call can throw into their own words in
one place, a branch per kind:

From the samples: [LibraryFailures.kt](https://github.com/nesfeder/supabase-offline-kt/blob/main/samples/android/src/main/kotlin/io/github/nesfeder/offlinetasks/data/supabase/LibraryFailures.kt) · [SampleFailure.swift](https://github.com/nesfeder/supabase-offline-kt/blob/main/samples/ios/OfflineTasks/Data/SampleFailure.swift)

=== "Android"

    ```kotlin
    --8<-- "data/supabase/LibraryFailures.kt:failure-codes"
    ```

=== "iOS"

    ```swift
    --8<-- "Data/SampleFailure.swift:write-failure"

    --8<-- "Data/SampleFailure.swift:failure-codes"
    ```

## How a failure is classified

- `isNetworkOrConnectivityFailure()`, which the library uses itself, is `true` for a timeout or an
  I/O failure, here or in a cause, such as supabase-kt's `HttpRequestException`; never for a
  cancellation, and never for anything carrying an HTTP status. A read falls back to the cache on
  such a failure only, and a reactive read reports a failing refresh in its snapshot instead of
  throwing ([Refresh lifecycle](refresh-lifecycle.md)).
- `httpStatusOrNull()` is the HTTP status the server answered with, read from supabase-kt's
  `RestException` (PostgREST's and Storage's errors), a Ktor `ResponseException` or a
  `SyncFailedException`, here or in a cause.

The library's own failures subclass `OfflineException`, all but the closed client's (below). The
hierarchy is open, so match the ones you handle and keep a branch for the rest; everything else is
supabase-kt's or the server's (`PostgrestRestException`, `RestException`, `HttpRequestException`,
`TokenExpiredException`, …):

| Exception | When |
| --- | --- |
| `CacheMissException` | A one-shot `CacheOnly` read found nothing it may serve, or any `CacheOnly` read asked for a shape the cache never holds. Nothing was sent. A live `CacheOnly` read of a query that is not cached emits `null` rows, or only the queued writes it admits, instead |
| `MutationNotQueueableException` | A write the queue cannot hold could not be sent for want of a connection. Its `cause` is that failure, so it counts as a connectivity failure |
| `NetworkDisabledException` | A request that must reach the server was made after `disableNetwork()`. It counts as a connectivity failure |
| `UnrecognizedResponseException` | An `OnlineOnly` write, an `rpc` or a Storage write that is not queued was answered with a success that is not the server's, such as a captive portal's page. It counts as a connectivity failure, and carries the answer's `contentType` only |
| `SyncFailedException` | Why a sync pass stopped with writes still queued, as `syncStatus.value.lastSyncError` says. It is never thrown; it carries `httpStatus` and `code` only |

Every call on a closed client throws `OfflineClientClosedException`, and so does a call the
closing stopped. It is an `IllegalStateException`, not an `OfflineException`, so a
`catch (e: IllegalStateException)` catches it, and its message is "This offline client is closed".
Match the type, not the message: another `IllegalStateException` can say nothing about the client.

## Writes

| Failure | When |
| --- | --- |
| supabase-kt's `PostgrestRestException` | The write was sent at once and the server refused it, with any answer but those that keep it queued (below). It does not stay queued |
| `MutationNotQueueableException` | A write the queue cannot hold (a dry run, a filter it cannot record, another schema, an unknown user) could not be sent for want of a connection. Nothing was queued |
| The connectivity failure itself | An `OnlineOnly` write could not be sent |
| `UnrecognizedResponseException` | An `OnlineOnly` write was answered with a page, or anything else PostgREST does not answer a write with. A write the queue holds stays queued instead |
| `NetworkDisabledException` | An `OnlineOnly` write was made while network access is off |
| `IllegalArgumentException` | An UPDATE or DELETE named an empty pattern list, or an `in` element or group value holding `"` or `\` the server would read with its escapes; nothing was sent or queued |

A `QueueIfOffline` write that may not have run, or may pass when sent again, is not thrown: no
connection or no answer, a `408`, `429`, `502`, `503`, `504`, `520`, `522` or `524`, or a `401` for
a token PostgREST holds expired or cannot read (`PGRST301`, `PGRST303`). It returns `Queued`, and a
later pass sends it ([What a write returns](mutations.md#what-a-write-returns)); a replay keeps a
write queued on each of these answers too. Another `5xx`, such as a `500` from the database, is
thrown. When you show a refusal, show
PostgREST's own `error` and `code`, or your own words keyed on the code: the exception's `message`
carries the request's URL with its filter values, so keep it out of the screen and out of crash
reports ([Security and privacy](../help/security.md)).

## Replay failures

Which replay failures stop the pass and which move a write to the rejected list is on
[What happens to each write](sync.md#what-happens-to-each-write). A write the server keeps failing
with a `5xx` holds every later write of its user behind it: when it will never go through,
`discardPendingMutation(id)` removes it, unsent, and the writes behind it go. With
[`setAsideFailingWrites`](../reference/configuration.md#setasidefailingwrites) on, the library sets
such a write aside by itself when the failure is the write's own.

A success counts only when the server gave it. PostgREST answers in the media type a request
accepts, so a `200` holding a web page, text nobody asked for, or JSON that is not rows is another's:
a captive portal, a content filter, a proxy's fallback page. The write is taken as unanswered and
stays queued. An empty body, a `204` and every type the request itself asks for (`single()`,
`csv()`, an `Accept` header of your own) count as they are.

## The rejected list

It is kept on the device across restarts until each entry is dismissed or retried.
`rejectedMutations()` follows it as it changes, and `rejectedMutationList()` reads it once, as the
flow's first list. Each entry is a `RejectedMutation`: the table, the operation, the rows' keys, the
body, the server's answer as a `ServerError` (`status`, `code`, `message`, `details`, `hint`), and
whether it can be retried.

From the samples: [OfflineTaskRepository.kt](https://github.com/nesfeder/supabase-offline-kt/blob/main/samples/android/src/main/kotlin/io/github/nesfeder/offlinetasks/data/supabase/OfflineTaskRepository.kt) · [LibraryMappings.kt](https://github.com/nesfeder/supabase-offline-kt/blob/main/samples/android/src/main/kotlin/io/github/nesfeder/offlinetasks/data/supabase/LibraryMappings.kt) · [TaskRepository.swift](https://github.com/nesfeder/supabase-offline-kt/blob/main/samples/ios/OfflineTasks/Data/TaskRepository.swift) · [QueueWording.swift](https://github.com/nesfeder/supabase-offline-kt/blob/main/samples/ios/OfflineTasks/Sync/QueueWording.swift)

=== "Android"

    ```kotlin
    --8<-- "data/supabase/OfflineTaskRepository.kt:rejected-list"

    --8<-- "data/supabase/LibraryMappings.kt:rejected-row"

    --8<-- "data/supabase/OfflineTaskRepository.kt:rejected-actions"
    ```

=== "iOS"

    ```swift
    --8<-- "Data/TaskRepository.swift:rejected-list"

    --8<-- "Sync/QueueWording.swift:rejected-row"

    --8<-- "Data/TaskRepository.swift:rejected-actions"
    ```

Retry a write once its cause is fixed (a missing parent row, a policy): it rejoins the queue at the
end under a new id. A write that was guarded by a version column keeps its base, so its retry is
checked against the server's row as its first send was: a row whose columns the write sets moved
meanwhile is a conflict for your resolver, and one moved on other columns only is resent without
asking ([Conflicts](#conflicts)); neither is an overwrite. Postgres puts the offending values in
`details` (a duplicate key's value, for one), so show your own words rather than the raw fields.

**Its bounds.** The newest 100 entries of every user together, within 512 K characters. A body
longer than 16 K characters is not kept, so that entry cannot be retried (`isRetryable` is
`false`); the server's message, details and hint are kept to 4 K characters each. A guarded
write's base row (the columns it sets, as the device saw them) longer than 16 K characters is not
kept either, logged at `WARNING`: the retry is guarded by its version alone, so any move of the
row is a conflict for your resolver, with a base that holds only the version. When the list is full
the oldest entries go, and their writes are lost: nothing reports the loss yet. Entries that were set
aside never go to make room.

### Writes set aside

With `setAsideFailingWrites` on, an entry whose `setAsideWith` is not `null` was not refused for
good: the database kept failing it with an error of the write's own, such as a trigger that raises
an internal error, and it left the queue so the rest could go. `setAsideWith` is the id of the write
that failed. The user's later writes that need it are set aside with it, in order, each with
`serverError` `null`:

- writes to the same rows, and, when a filter does not say which rows, to the same table;
- writes that name a row it creates, as a child row names its parent: a text key anywhere in the
  write, a number only in a column whose name ends with the key's (`list_id` for `id`);
- and the writes that need one of those.

`retryRejectedMutation` on any of them queues them all again, in the order they were made. The one
that failed gets one try: if it fails the same way, they are set aside again at once, so a retry
never holds the queue for long. Dismissing one removes that one alone.

Set-aside entries take at most half of the list (50 entries, 256 K characters), and none is stored
without its body. When a write and those that need it do not fit, all of them stay queued, and the
write holds the queue as it does with the option off. Three things to know: a write to the same row
made after it was set aside does not wait, so a retry puts the older values over it unless the table
has a version column; queued uploads are never set aside, nor do they wait for a row that was; and a
write the library cannot see to be related, such as one a trigger ties to the row, is sent.

## Conflicts

A table whose version column you name
([Configuration](../reference/configuration.md#versioncolumns)) has its queued updates and deletes
of one cached row checked when they replay: each is sent only while the server's row still has the
version the device saw, and a row that moved meanwhile is a conflict your resolver settles.
[Conflicts and merging](conflicts.md) walks through it, with a running example.

| The replay finds | An UPDATE | A DELETE |
| --- | --- | --- |
| The row at the version the device saw | Applied; the server's row is cached | Applied |
| No row | Gone: the resolver is asked with `server = null`; by default the write is dropped (`conflictsKeptServerCount`) | Already gone: synced (`alreadyOnServerCount`) |
| A row the rest of the write's filter no longer reaches | Synced, as the unguarded replay's empty answer was | The same |
| The row at that version, still meeting the filter, unchanged | A policy denies it: the rejected list | The same |
| The row moved, already holding the write's values | An earlier send landed: synced (`alreadyOnServerCount`) | — |
| The row moved on other columns only | Resent at the new version, without asking | Any move: a conflict, by default `KeepLocal` (deleted) |
| The row moved, otherwise | A conflict: the resolver, by default `KeepLocal` (resent at the new version) | The same as any move |
| No connection | The pass stops; the write stays queued | The same |

A resolver that answers `Hold`, throws or takes 30 seconds parks the write on
`conflictedMutations()`, for the app to resolve or dismiss; so does a third send that still finds
the row moved. While the write waits there, the cached row shows the server's values for the
columns the replay read, when it read one, under the version the device saw.

Everything else keeps the last write wins:

- **A replayed UPSERT**, any write to a table without a version column, a write sent at once, and
  an UPDATE or DELETE that pins no single cached row send what they were given; if a first send
  reached the server but the answer was lost, the replay overwrites what another writer changed in
  between, and an upsert recreates a row deleted elsewhere.
- **A value several devices change** (a counter, a running total) belongs in a server-side
  computation: a queued write replays exactly the value it set, so write the facts that feed it.
- **A policy change** under row-level security can turn writes already queued into refusals.
- **A parent row deleted elsewhere** makes a queued child's insert fail on its foreign key
  (`23503`), and it lands on the rejected list. Your own child queued after its parent is sent
  after it.
- **The same id twice.** A genuine duplicate id is refused (`23505`) and lands on the rejected list
  ([Upserts and ids](mutations.md#upserts-and-ids)).
- **On iOS**, a request that fails as the network path drops can read as never sent, and its
  replay may be refused as a duplicate of itself: a false rejection, never a lost write.

## A missing Storage object

Storage answers a request for a missing object with HTTP 400 and a 404 in its body. supabase-kt
raises every Storage failure as a `StorageRestException` that carries the body's status, so
`httpStatusOrNull()` reads 404: test the status, not the type. A Storage refusal on the rejected
list carries the same status, and its `code` is Storage's own error code, such as `NoSuchKey`.
The offline bucket drops its cached copy when the server says so ([Storage caching](storage.md)).
