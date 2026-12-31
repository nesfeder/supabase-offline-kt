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
| `UnrecognizedResponseException` | An `OnlineOnly` write, an `rpc` or a Storage write that is not queued was answered with a success that is not the server's, such as a captive portal's page. (An error status with a page throws supabase-kt's own exception, also a connectivity failure.) It counts as a connectivity failure, and carries the answer's `contentType` only |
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

### Answers that are not the server's

A captive portal, a content filter or a firewall can answer in the server's place, with any status.
The library tells the two apart by their shape, for a write sent at once, a replay, an upload and a
read alike:

| The answer | Taken as |
| --- | --- |
| A web page (`text/html`, XHTML) with a status that is not a success: `401`, `403`, `404`, `407`, `451`, `500`, `511` and any other but those in the last two rows | No answer: the write stays queued, `isNetworkOrConnectivityFailure()` is `true` and `httpStatusOrNull()` is `null` |
| A redirect (`3xx` but `304`), or a proxy asking for its own sign-in (`407`), that is not JSON | The same: neither PostgREST nor Storage sends one for a write |
| JSON with an error status, whether PostgREST's, Auth's, Storage's or the gateway's in front of them | The server's: a `4xx` is a refusal |
| Plain text, or no type, with an error status | The server's: a gateway refuses so |
| `413` or `414`, a page or not | A refusal, whoever sent it: it is about the size of this one request, which meets it every time |
| `408`, `429`, `502`, `503`, `504`, `520`, `522` or `524`, a page or not | The server's, for its status and `Retry-After`; the write stays queued |

A firewall that answers one write with a page every time, for something in its text, say, therefore
holds that write, and the later ones of its user, until it is gone from the way or the app discards
the write with `discardPendingMutation(id)`. The other choice, taking the page for a refusal, let
one filter move a whole queue to the rejected list. A page never counts toward
`setAsideFailingWrites`, since it may be the answer to every write.

A success counts only when the server gave it. PostgREST answers in the media type a request
accepts, so a `200` holding a web page, text nobody asked for, or JSON that is not rows is another's:
a captive portal, a content filter, a proxy's fallback page. The write is taken as unanswered and
stays queued. An empty body, a `204` and every type the request itself asks for (`single()`,
`csv()`, an `Accept` header of your own) count as they are. Storage answers a write in JSON: any
other type is another's, and so is an answer that names no type and does not start as JSON.

## The rejected list

**Upgrading from 0.4.0 or earlier: an app that never dismisses refused writes stops sending once a
user has 100 of them.** Up to 0.4.0 a full list silently dropped its oldest entry for each new one,
so the write was lost and the queue went on. Now nothing is dropped: while the list is full, the next
write it would take stays queued with every later one of that user, on this device, until an entry
leaves the list. `syncStatus` says so in `isHeldByFullList`, which is no failure, so `lastSyncError`
stays `null`. To clear it, show the lists and let the user decide, or decide yourself:

- `dismissRejectedMutation(id)` drops a refused write or upload for good, and
  `retryRejectedMutation(id)` queues it again; `rejectedMutationList()` and
  `storage.rejectedUploadList()` give the ids.
- `resolveConflictedMutation(id, resolution)` settles a write on the conflicted list, which holds the
  queue the same way, and `dismissConflictedMutation(id)` drops it; `conflictedMutationList()` gives
  the ids.

An app that shows neither list goes on as with 0.4.0, losing the same writes, by dismissing the oldest
entry whenever `isHeldByFullList` is `true`. The library sends what waited as soon as there is room.

The list is kept on the device across restarts until each entry is dismissed or retried.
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
asking ([Conflicts](#conflicts)). With no resolver of your own the default, `KeepLocal`, settles that
conflict: the retry **overwrites** what another device wrote to those columns since. Answer `Hold`
to have both sides shown first. A write that was not guarded overwrites them too, asking nobody.
Postgres puts the offending values in
`details` (a duplicate key's value, for one), so show your own words rather than the raw fields.

**Its bounds.** At most 100 entries of each user, within 512 K characters, so one user's entries
never hold another's queue. A body
longer than 16 K characters is not kept, so that entry cannot be retried (`isRetryable` is
`false`); the server's message, details and hint are kept to 4 K characters each. A guarded
write's base row (the columns it sets, as the device saw them) longer than 16 K characters is not
kept either, logged at `WARNING`: the retry is guarded by its version alone, so any move of the
row is a conflict for your resolver, with a base that holds only the version. No entry leaves the list
to make room. While it is full, the next write it would take stays queued and holds the writes
behind it, a sync returns `ListFull` and `syncStatus.isHeldByFullList` is `true`; a dismissal or a
retry makes room, and the queue goes on.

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

A set-aside write is older than anything made since, and a retry does not let it win:

- A write made while it is on the list that touches its rows, or names a row it creates, returns
  `Queued` and joins it on the list, so a retry sends both in order and the newest stands. One
  still queued at the retry moves behind it, under a new id. A sync counts it in `rejected`.
- On a table with a [version column](conflicts.md), a retried write whose row changed on the server
  meanwhile, in a column it sets, is parked on `conflictedMutations()` with both sides, and so is
  one whose row is gone and a delete whose row changed at all. Your resolver is not asked, and
  neither is the default, which would keep the older write. A row that changed in other columns
  only takes the write.

Set-aside entries take at most half of a user's room (50 entries, 256 K characters), and none is stored
without its body. When a write and those that need it do not fit, all of them stay queued, and the
write holds the queue as it does with the option off; so does a later write that would join them.

What a retry can still write over, since the library cannot see it:

- another device's change to the row, on a table without a version column, or for an insert, an
  upsert, a write whose filter names no single row, or an update of a row that was not cached when
  it was made: nothing tells the retry that the row moved. Name a version column for any table
  several people edit;
- what this device wrote around the queue: with `OnlineOnly`, through an `rpc`, to another schema or
  as a write the queue cannot hold;
- a change a trigger made because of another write, which the library cannot see to be related.

Queued uploads are never set aside, nor do they wait for a row that was. And a write the server
refused outright (`setAsideWith` is `null`) is checked on its retry as its first send was, so there
your resolver, or the default `KeepLocal`, does decide.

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
