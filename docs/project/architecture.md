# Architecture

This page describes supabase-offline-kt as its newest release ships it: the public API in full, how
the engine behind it works, the decisions that shaped both, and what the library promises. The
[Behaviors](../behaviors/index.md) pages hold the case-by-case tables; this page is the map.

## What it is

supabase-offline-kt is a plugin for
[supabase-kt](https://github.com/supabase-community/supabase-kt), for Kotlin Multiplatform apps on
Android and iOS. An app installs it with `install(Offline) { … }` beside PostgREST and reaches it as
`supabase.offline`, and `supabase.offline.from("todos")` takes supabase-kt's own verbs, overloads
and request DSL. A read is answered from a cache on the device or from the server, as its read
strategy says, and the server's answers to list reads refresh the cache. A write is saved to a
mutation queue on the device first, sent at once when nothing of the same user waits ahead of it,
and otherwise sent, in the order it was made, by a later replay pass, which the library starts by
itself when the network comes back. Storage downloads are kept on disk and served from there
offline. A write returns a `MutationOutcome` rather than the server's result, because a queued write
has none yet: that is the one difference in what a call returns, and a few call shapes need an edit
(see [Moving a call from supabase-kt](#moving-a-call-from-supabase-kt)). Each minor release is built
and tested against exactly one supabase-kt minor: today 3.9, the first release that carries the two
Realtime fixes 3.7.0 and 3.8.0 lack (see [Decisions](#decisions)).

```kotlin
val supabase = createSupabaseClient(url, key) {
    install(Auth)
    install(Postgrest)
    install(Storage)
    install(Offline) // settings go here
}

val todos = supabase.offline.from("todos").select { filter { eq("done", false) } }

when (val outcome = supabase.offline.from("todos").insert(todo)) {
    is MutationOutcome.Applied -> outcome.result
    is MutationOutcome.Queued -> outcome.pendingMutation
}
```

## The public API

Two artifacts ship from this repository:

| Artifact | Package | What it holds |
| --- | --- | --- |
| `io.github.nesfeder.supabase-offline:supabase-offline-kt` | `io.github.nesfeder.supabase.offline` | The plugin, and every type on this page outside its testing section |
| `io.github.nesfeder.supabase-offline:supabase-offline-kt-testing` | `io.github.nesfeder.supabase.offline.testing` | The in-memory client and the factories for tests |

Everything else lives under `io.github.nesfeder.supabase.offline.internal` and is not API. Four
rules hold across every table below and are not repeated in them:

- **The closed error.** Once the plugin is closed, `from` and every suspending call on it, or on a
  builder or bucket obtained from it, throws `OfflineClientClosedException`, and a flow obtained
  from it fails with it when collected; a flow being collected at that moment completes instead.
  What does no work still answers: `syncStatus` (it holds its last value), the getters (`storage`,
  `config`, the builder's `postgrest`, `table` and `schema`), a bucket's `setHeader` and its URL
  builders (`publicUrl`, `authenticatedUrl` and the rest), and `close()` itself.
- **supabase-kt's failures pass through.** When the server refuses a request, or a request cannot
  be sent and the library does not answer it from the cache or the queue, the caller gets
  supabase-kt's own exception (`PostgrestRestException`, `RestException`, `HttpRequestException`)
  unchanged. The "Throws" columns list only what the library adds.
- **`@Throws(Throwable::class)`.** Every `suspend` function the library declares carries it, so a
  framework that exports the library to Swift hands a failure over as an error instead of ending
  the process. An override cannot declare its own: `close()`, which overrides supabase-kt's, has
  none, and neither have the `BucketApi` members an `OfflineBucketApi` inherits
  (`downloadAuthenticated`, `downloadPublic`, `upload`, `list` and the rest), which keep
  supabase-kt's declarations. Through such a framework, an offline bucket's download that throws
  (offline with nothing cached, or with network access off) ends the app unless the caller's own
  bridge catches around it.
- **Value types have internal constructors.** `QuerySnapshot`, `PendingMutation`,
  `RejectedMutation`, `ServerError`, `SyncReport`, `SyncStatus`, `CachedFile`, the two
  `MutationOutcome` cases, `RefreshState.Stalled`, the two `SyncStopReason` failures and the
  exceptions are built by the library, so it can add a field without breaking a caller. A test
  builds them with the [testing artifact](#the-testing-artifact)'s factories.

"The current user" means the identity the session speaks for: the signed-in user, or the
anonymous identity when nobody is signed in or the client has no Auth plugin (see
[Identity](#identity)).

### Installing and configuring

| Member | What it does | Rule | Throws |
| --- | --- | --- | --- |
| `interface Offline : SupabasePlugin<Offline.Config>` | The plugin: every member on this page that is not a type of its own. | Only the library implements it: `@SubclassOptInRequired(OfflineInternal::class)`. | — |
| `Offline.Companion` | The provider `install(Offline) { … }` takes, under the key `"offline"`. | `createConfig` checks the settings; `create` builds the plugin, which opens its database in supabase-kt's `init`, once every plugin exists. | `IllegalArgumentException` when a table's primary key names no column; through `createSupabaseClient`, `IllegalStateException` when another client holds the database or its directory, or, on Android, when the app removed androidx.startup's provider |
| `val SupabaseClient.offline: Offline` | The installed plugin, reached as `supabase.postgrest` is. | Import `io.github.nesfeder.supabase.offline.offline`. | `IllegalStateException` when the client has no `install(Offline)` |
| `Offline.CACHE_SIZE_UNLIMITED` | `-1L`, the size that turns eviction off, for either cache. | — | — |
| `class Offline.Config` | The settings, written in `install(Offline) { … }`. | **Read once**, when the client is created: changing `supabase.offline.config` afterward has no effect. | — |

The settings:

| Setting | Default | What it sets |
| --- | --- | --- |
| `cacheSizeBytes: Long` | 100 MiB | The most the cached query results may hold, counted as the summed length of the cached responses, not the database file. Past it, the results fetched longest ago are evicted, never one of up to 500 queries a live reader shows. Any other value below 4 KiB counts as 4 KiB; `CACHE_SIZE_UNLIMITED` turns eviction off. |
| `fileCacheSizeBytes: Long` | 256 MiB | The most the Storage file cache may hold. Past it, the least recently used files are deleted, never one being read or used in the last 30 seconds. Any other value below zero counts as zero; `CACHE_SIZE_UNLIMITED` turns eviction off. |
| `dataDirectory: String?` | `null` | Where the database, `supabase_offline.db`, and the file cache live. `null` is the platform's place: the app's database directory and `<filesDir>/supabase_offline` on Android, `Library/Application Support` on iOS, where a database found in `Documents`, an earlier default, is first moved with its files. When this directory has no database and the default place has one no client holds, the first client moves it here, unsent writes included, and then its file cache; when it cannot, it opens the one it can without leaving queued writes behind, and logs a warning. |
| `networkAvailability: Flow<Boolean>?` | `null` | The app's own connectivity signal, `true` while online, in place of the platform's monitor. `null` uses the monitor. |
| `autoSync: Boolean` | `true` | Whether the library sends queued writes by itself when the session settles and when the network comes back. |
| `primaryKeys`, `primaryKey(table, vararg columns)` | `id` | Each table's key columns, by its name in the default schema and as `schema.table` in another: how the cache recognizes a row. `primaryKey` throws `IllegalArgumentException` for no column. |
| `versionColumns: MutableMap<String, String>`, `versionColumn(table, column)` | none | Each table's version column, keyed as `primaryKeys` is: a column a server-side trigger changes on every update. A queued UPDATE or DELETE that pins one cached row of such a table records the version the device saw, and replays only while the server's row still has it. `versionColumn` throws `IllegalArgumentException` for a blank column; `createConfig` throws it for a column among the table's key columns. |
| `conflictResolver: ConflictResolver?` | `null` | Settles a conflict a guarded replay finds; `null` settles a moved row with `KeepLocal` and an UPDATE of a gone row with `KeepServer`. |
| `realtime { table(name, schema, filter) }`, `realtimeTables: List<RealtimeTable>` | none | The tables the plugin keeps current through supabase-kt's Realtime plugin: a channel for each, joined while a user is signed in (or Auth is absent) and the network is not known down, each change applied as `applyServerRecord` and `applyServerDelete` do, the named tables read again on every join. A blank table, one named twice for one schema, or a `RealtimeFilter` with an operator Realtime does not evaluate, with anything but a non-empty list for `in`, or with a collection for another operator, throws `IllegalArgumentException` when named; a table named without `install(Realtime)` fails `createSupabaseClient` with `IllegalStateException`. |
| `responseTrust: ResponseTrust` | `SettledSession` | Which server responses may replace what the cache holds. |
| `logLevel: LogLevel?` | `null` | The least severe level the plugin logs at; `null` takes the client's `defaultLogLevel`. |

`ResponseTrust` is a sealed interface of two cases:

| Case | Rule |
| --- | --- |
| `SettledSession` (default) | A response replaces the cache when its request went out under a settled session (signed in, signed out, or a client without Auth) that had not changed when it answered. A session that is restoring, or whose refresh failed, never writes to the cache: supabase-kt then sends the anon key, and row-level security can answer with fewer rows, or none. |
| `AuthenticatedSessionOnly` | An empty response is written only when the same user was signed in before and after the request; a response with rows is written signed out too, under the same exclusions. For an app that reads public rows signed out and must never see an empty signed-out answer replace them. Signed out, a live read of an empty table stays `Refreshing` ([Refresh lifecycle](../behaviors/refresh-lifecycle.md#cold-start-and-session-restore)). |

**Installing.** PostgREST is required: `from` throws `IllegalStateException` without it. Storage is
needed only for `storage`. Auth is optional. With it, the cache belongs to one user at a time and
the mutation queue keeps each user's writes apart; without it, or with the app's own token provider,
there is one identity for the life of the install, and an app whose own provider serves several
users must clear local data itself when the user changes, unless `identityFromAccessToken` tells
users apart by the `sub` of the provider's token, as with Auth (`AccessTokenIdentity`). On Android the plugin takes the
application context from androidx.startup, so it needs no `Context`. Opening claims the database and
creates its directory on the thread that calls `createSupabaseClient`, and on iOS first moves a
database an earlier default left in `Documents`. A second client over the same database or data
directory throws `IllegalStateException` until the first is closed, and a failure while opening
fails `createSupabaseClient`. Install the plugin last: when a plugin installed after it fails to set
up, the client is never returned and the database stays claimed until the process ends.

**Logging** goes through supabase-kt's own. The plugin logs to the logging processor the client
was built with (`defaultLoggingFactory`), tagged `Supabase-Offline`, at `logLevel` or the client's
`defaultLogLevel`; there is no second logging setup. Messages at `INFO` and above never carry rows,
filter values or object paths; `DEBUG` may.

### Reading

| Member | What it does | Rule | Throws |
| --- | --- | --- | --- |
| `from(table)`, `from(schema, table)`, `get(table)`, `get(schema, table)` | A table's `OfflinePostgrestQueryBuilder`; `offline["todos"]` is `offline.from("todos")`. | A table of another schema is cached apart from the default schema's table of the same name. | `IllegalStateException` without PostgREST |
| `class OfflinePostgrestQueryBuilder` | The offline counterpart of supabase-kt's `PostgrestQueryBuilder`, with its `postgrest`, `table` and `schema`. | Final, with an internal constructor. Each verb takes its offline choice as a named parameter with a default, before the trailing request lambda. | — |
| `select(columns, readStrategy = ReadStrategy.NetworkFirst(), request): PostgrestResult` | Reads rows once, from the server or the cache. | Each request is cached on its own. Only a list of rows is cached: `single()` and `maybeSingle()` as their list, one row long, under its key, answered offline when it holds exactly one row. `head`, a count (with rows or without), `csv()`, `geojson()`, `stripNulls()` and `explain()` go to the server under every strategy but `CacheOnly`, are never stored, and fail offline as `NetworkOnly` does. | `CacheMissException` under `CacheOnly`; `NetworkDisabledException` while network access is off and the cache cannot answer; `IllegalArgumentException` for an empty pattern list, or an `in` element or group value holding `"` or `\` the server would read with its escapes |
| `selectAsFlow(columns, readStrategy = FlowReadStrategy.CacheFirstThenNetwork, request): Flow<QuerySnapshot>` | Reads rows as they change: emits again whenever a write, a refresh or a server record changes them. | A failing refresh is reported in the snapshot, not thrown. A failure the read cannot recover from ends the flow after the values before it. A shape the cache never holds emits the server's answer once and completes. Needs no channel of its own: it follows the cache, which the tables `realtime { }` names keep current through the plugin's channel. | Through the flow: `CacheMissException` under `CacheOnly` for a shape the cache never holds; `NetworkDisabledException` while network access is off, for such a shape or for `NetworkFirstThenCache` with nothing cached; `IllegalArgumentException` for an empty pattern list, or an `in` element or group value holding `"` or `\` the server would read with its escapes |

A verb may run its `request` lambda more than once: a read once to learn its shape and once per
request sent, a queueable write up to three times. The lambda must build the same request every
time: no side effects, and no clock or counter read.

**Each request is cached on its own**, under its columns, filters, order and range. Offline, a
request never answered online has nothing cached, even when another cached request of the table
holds the rows it asks for: a read is never answered from another query's rows. A detail screen
reads the list a list screen already reads, with the same request, and picks its row from it.

**Two top-level filters on one column are sent whole.** supabase-kt sends every value of a top-level
query parameter, so `filter { gte("age", 1); lte("age", 10) }` sends `age=gte.1&age=lte.10`, and
PostgREST joins the two as AND. The query shape reads every value, the queue captures one condition
per value and replays them all, and a cached query with both conditions admits a queued row only
when it meets both. What the library cannot see is a call that replaces an earlier value: a second
top-level `or` group replaces the first, and only the last is sent. A test pins what supabase-kt
itself sends, so the day it sends only one value again, this is revisited before the pin moves.

**An empty pattern list is refused.** supabase-kt quotes a pattern of `likeAll`, `likeAny`,
`ilikeAll` or `ilikeAny` that Postgres would otherwise read as something else (empty, `NULL`, edged
with white space, or holding one of `, { } " \`), and sends `.`, `:` and parentheses bare, so each
pattern is read as written. An empty list still goes out as `like(all).{}`, and `LIKE ALL` over no
pattern matches every row. A read, an update or a delete carrying an empty list, at the top level or
in a group, throws `IllegalArgumentException`, naming the column, before anything is sent, queued
or read from the cache. `likeAny` and `ilikeAny` over no pattern match nothing, and are refused too,
so that one rule covers all four. A test pins what supabase-kt sends.

**A value the server would read with its escapes is refused.** supabase-kt puts a backslash before
each `"` and `\` of an `in` element, and of a value inside an `or { }` or `and { }` group, and
quotes it only when it also holds one of `,.:()`; PostgREST reads an unquoted element or group value
as written, so `isIn("title", listOf("Say \"hi\""))` sends `title=in.(Say \"hi\")` and matches
nothing, while the same `eq` at the top level, sent as written, matches. A read, an update or a
delete carrying such a value throws `IllegalArgumentException`, naming the column and the operator
and never the value, before anything is sent, queued or read from the cache; a write queued by
0.2.0 with such an `in` element is moved to the rejected list when it comes up for sending, since
its send would match nothing. A value beside one of `,.:()` goes out quoted, and a pattern list is
read as an array literal whose backslashes are escapes, so those are sent. Not read, and sent as
written: a text search query, which `textSearch` sends unescaped and the request cannot tell from
a `filter` with the same operator, and a string given to `cs`, `cd` or `ov` in a group. A test
pins what supabase-kt sends.

`ReadStrategy`, for `select`:

| Case | What it does | Rule |
| --- | --- | --- |
| `NetworkOnly` | Asks the server, and fails as supabase-kt does when it cannot be reached. | Its answer is written to the cache. |
| `NetworkFirst(maxAge: Duration? = null)` | Asks the server, and serves the cached rows when it cannot be reached. | Only a connectivity failure falls back: an expired token that cannot be refreshed, or a server answering `503` until the retries run out, is thrown even with the query cached. With the query cached, a transport failure falls back at once (supabase-kt's retries of it are skipped; a `503` or `520` is still retried). Rows older than `maxAge` count as none, and the transport failure is thrown. |
| `CacheFirst(maxAge: Duration? = null)` | Serves the cached rows, and asks the server when there are none. | Rows a write marked stale are fetched again, and served after all when the server cannot be reached. |
| `CacheOnly(maxAge: Duration? = null)` | Serves the cached rows and never sends a request. | With nothing it may serve, it throws `CacheMissException`. |

`FlowReadStrategy`, for `selectAsFlow`:

| Case | What it does | Rule |
| --- | --- | --- |
| `CacheFirstThenNetwork` | Emits the cached rows at once and refreshes them from the server in parallel. | A failing refresh leaves the rows on screen and is retried for as long as the flow is collected, at most a minute apart, and at once when the session settles or the network comes back. |
| `NetworkFirstThenCache` | Asks the server first, then emits the cached rows as they change. | Offline with the query cached, it emits the cached rows at once, `Stalled` (`Paused` when the network is known down), and keeps asking until the server answers. Then it fetches again only after a write the cache could not follow, a change of the cache's owner, or `clearLocalData()`. With nothing cached, or on a server error, the flow fails. |
| `CacheOnly` | Emits the cached rows and never sends a request. | A query not cached emits `null` rows, or only the queued writes it admits; it has no `maxAge`. A shape the cache never holds fails with `CacheMissException`. |

`QuerySnapshot` is one emission:

| Field | Meaning |
| --- | --- |
| `result: PostgrestResult?` | The rows, with the user's queued writes applied; `null` while nothing is known for the query; a body of `[]` when the server returned no rows. |
| `isFromCache: Boolean` | Whether the rows are the device's copy rather than an answer this read had from the server: `true` until the read's refresh succeeds, always under `CacheOnly`, and again once the cache marks them stale. |
| `fetchedAt: Instant?` | When the rows were fetched from the server, by the device's clock; never the time of a later local change applied to them. For rows the library built from written rows alone, when it built them. |
| `hasPendingMutations: Boolean` | Whether a queued write added, changed or removed a row shown. |
| `refresh: RefreshState` | How the refresh behind the read stands. |
| `pendingRowKeys: Set<JsonObject>` | The primary key of each row a queued write added, changed or removed, from the pass that built `result`. A removed row keeps its key; a row without its whole key adds none, so the set is empty whenever `hasPendingMutations` is `false`. |

Each emission is read as one view of the cache, the queue and the refresh, so its fields are true
together, and a change to any of them emits.

`RefreshState` is a closed set:

| Case | Meaning |
| --- | --- |
| `Idle` | No refresh is running or waiting: the last one succeeded, or the read does not refresh. |
| `Refreshing` | A refresh is running, or is about to be tried again soon after a failure, or waits for a session that is still settling, which is not a failure. Under `AuthenticatedSessionOnly`, a live read of an empty table made signed out stays here, retried at most a minute apart, until the table has rows or a user signs in; without Auth, only rows end it. |
| `Paused` | The refresh waits for the network, which the library knows to be unavailable. Nothing is failing. |
| `Stalled(cause)` | The refresh keeps failing; `cause` is the failure that stalled it, and a later, different failure does not replace it. It is still tried, at most a minute apart. |

A one-shot read carries the same provenance as four extension properties on `PostgrestResult`:
`isFromCache`, `fetchedAt: Instant?`, `hasPendingMutations` and `pendingRowKeys: Set<JsonObject>`.
The library stamps them in response headers PostgREST never sends (`X-Supabase-Offline-…`); a
result from supabase-kt itself reads `false`, `null`, `false` and an empty set.

`CacheMissException`: a read that may use only the cache found nothing there it may serve, or
asked for a shape the cache never holds. No request was sent.

### Writing

| Member | What it does | Rule | Throws |
| --- | --- | --- | --- |
| `insert(body: JsonArray, mutationStrategy, request)`; reified `insert(value: T, …)`, `insert(values: List<T>, …)` | Inserts rows. | A typed value is encoded by `postgrest.serializer`, as supabase-kt encodes it. | `MutationNotQueueableException` |
| `upsert(body: JsonArray, …)`; reified `upsert(value: T, …)`, `upsert(values: List<T>, …)` | Inserts rows, or merges them into the rows they conflict with. | Shown merged by `onConflict`'s columns, or by the table's key. | `MutationNotQueueableException` |
| `update(update: PostgrestUpdate.() -> Unit, …)`, `update(body: JsonElement, …)`; reified `update(value: T, …)` | Sets columns on the rows `request` filters. | A queued update replays exactly the values it sets. Queueing needs a filter the queue can record exactly. | `MutationNotQueueableException`; `IllegalArgumentException` for an empty pattern list, or an `in` element or group value holding `"` or `\` the server would read with its escapes |
| `delete(mutationStrategy, request)` | Deletes the rows `request` filters. | Queueing needs a filter the queue can record exactly. | `MutationNotQueueableException`; `IllegalArgumentException` for an empty pattern list, or an `in` element or group value holding `"` or `\` the server would read with its escapes |

Each returns a `MutationOutcome`, and `mutationStrategy` defaults to `QueueIfOffline`. An
`OnlineOnly` write made while network access is off throws `NetworkDisabledException`.

`MutationStrategy`:

| Case | What it does | Rule |
| --- | --- | --- |
| `QueueIfOffline` (default) | Saves the write to the mutation queue, sends it at once when nothing of the user waits ahead of it, and otherwise leaves it for a later pass. | It keeps its place among the user's writes in every table, and cached reads show it at once. |
| `QueueFirst` | Saves the write to the mutation queue, asks for a pass and returns `Queued`. | The caller never waits for the server; a refusal goes to the rejected list. |
| `OnlineOnly` | Sends the write now, and throws when it cannot. | Never queued and never patched into the cache; it can reach the server before writes still queued, to the same rows or to a parent row. |

`MutationOutcome` is a closed set of two:

| Member | Meaning |
| --- | --- |
| `Applied(result: PostgrestResult)` | The server applied the write; `result` is its response. |
| `Queued(pendingMutation: PendingMutation)` | The write waits in the mutation queue; `pendingMutation.id` identifies it from now on. |
| `isQueued` | Whether it is `Queued`. |
| `resultOrNull()` | The `Applied` result, or `null` when `Queued`. |

What a `QueueIfOffline` write returns:

| When it is made | Outcome |
| --- | --- |
| Nothing of the user waits ahead of it, the session is settled, and the server accepts it | `Applied`, and the cache is patched with the rows the server returned, or with the rows sent when it returned none |
| Something of the user waits ahead of it, in any table, or the session is still restoring | `Queued`, and a pass is requested |
| Network access is off | `Queued`: nothing is sent and no pass is requested; a later trigger sends it |
| Sent at once, and it may not have run or may pass when sent again: no connection or no answer, a `408`, `429`, `502`, `503`, `504`, `520`, `522` or `524`, a `401` for a token PostgREST holds expired or cannot read (`PGRST301`, `PGRST303`), an expired token that could not be refreshed, or PostgREST's schema cache not knowing the table or a column yet (`PGRST204`, `PGRST205`) before its tenth such refusal, counted at least 30 seconds apart | `Queued`, with no pass requested; a later trigger sends it |
| Sent at once, and the server answered with any other status: a refusal, another `401`, another `5xx` (a `500` from the database among them), or the tenth schema-cache refusal | The server's exception is thrown, and the write leaves the queue |
| Local data was cleared while it was on the wire | `Applied` without a cache patch, or its failure |
| The queue cannot hold it faithfully (below) | Sent directly: `Applied`, or its failure; for want of a connection, `MutationNotQueueableException` |
| The caller is canceled while it is on the wire | It stays queued, since the server may have it, and a pass sends it |

**The immediate refusal.** A write sent at once that the server refuses throws supabase-kt's
exception to its caller, as `supabase.from(…)` would. It is deleted from the queue, never reaches
the rejected list, and leaves the cached reads that showed it. Writes made behind it are then sent
by a pass. Only a refusal found on replay goes to the rejected list.

**Writes the queue cannot hold faithfully** are sent directly, as an `OnlineOnly` write is, except
that a success updates the cache: patched in, or, where it cannot be (a write to another schema, a
filter the queue cannot record), the queries it may reach marked stale. A rolled-back dry run, and a
write that answered after local data was cleared, leave the cache as it was. These writes are:

- a dry run, a write carrying `Prefer: tx=rollback` (supabase-kt's `dryRun()`, or the header
  added by hand), or a write whose request could not be inspected to tell whether it is one. A
  hosted Supabase project ignores the rollback unless its PostgREST lets a request choose
  (`db-tx-end`), so there a dry run commits: it is applied like any write, and a warning is logged;
- an UPDATE or DELETE whose filter the queue cannot record exactly or would not replay in full:
  such as a logical group, an embedded table's column, a negated or unknown operator, a `limit`,
  `order` or `offset`, or no filter at all;
- a write whose user cannot be read from the stored session;
- a write to a schema other than the client's default, since the queue replays to the default
  schema only;
- a write that was on its way into the queue while local data was cleared.

`MutationNotQueueableException`: such a write could not be sent for want of a connection. Nothing
was queued; the message says which kind of write it was, and `cause` is the connectivity failure,
so `isNetworkOrConnectivityFailure()` is `true` for it.

`MutationOperation` is the closed enum `INSERT`, `UPSERT`, `UPDATE` and `DELETE`.

### The mutation queue

| Member | What it does | Rule | Throws |
| --- | --- | --- | --- |
| `pendingMutations(table: String? = null): Flow<List<PendingMutation>>` | The current user's queued writes, of one table or all, in the order they will be sent, as the queue changes. | Empty while the stored session cannot be read. | — |
| `pendingMutationCount(table: String? = null): Int` | How many there are. | The same writes as `pendingMutations`. | — |
| `pendingMutationCountFlow(table: String? = null): Flow<Int>` | The count, as it changes. | Emits only a value that differs from the last. | — |
| `discardPendingMutation(id: Long)` | Removes one queued write without sending it: destructive. Its rows show again as the server last sent them, and what waited behind it is sent. | When the write is on the wire, waits for that send to end, then discards it if it is still queued. Does nothing for an id that is not one of the current user's queued writes. | — |
| `rejectedMutations(): Flow<List<RejectedMutation>>` | The current user's writes the server refused for good on replay, and those the library could no longer replay exactly, oldest first, as the list changes. | Kept on the device across restarts until each entry is dismissed or retried. | — |
| `rejectedMutationList(): List<RejectedMutation>` | The same list, read once. | The list `rejectedMutations` emits first. | — |
| `dismissRejectedMutation(id: Long)` | Removes an entry for good. | Does nothing for an id that is not one of the current user's entries. | — |
| `retryRejectedMutation(id: Long)` | Queues the write again, at the end of the user's queue under a new id, and asks for a pass; the entry leaves the list. | For when the cause has been fixed, such as a missing parent row or a policy. Does nothing for an id that is not the current user's. | `IllegalArgumentException` when the entry `isRetryable` is `false` |
| `conflictedMutations(): Flow<List<ConflictedMutation>>` | The current user's writes parked after a conflict, oldest first, as the list changes. | Kept on the device across restarts, within the rejected list's bounds, until each is resolved or dismissed. Only a write to a table with a version column can reach it. | — |
| `conflictedMutationList(): List<ConflictedMutation>` | The same list, read once. | The list `conflictedMutations` emits first. | — |
| `resolveConflictedMutation(id: Long, resolution: ConflictResolution)` | `KeepLocal` and `Apply` queue the write again at the end of the user's queue, under a new id, preconditioned on the entry's `serverVersion`, and ask for a pass; `KeepServer` drops it. The entry leaves the list. | Does nothing for an id that is not the current user's. | `IllegalArgumentException` for `Hold`, for `Apply` on anything but an UPDATE of a row the server still held, and for `KeepLocal` on a row that was gone or a body too large to keep |
| `dismissConflictedMutation(id: Long)` | Removes an entry for good: the write is dropped. | As for the rejected list. | — |

`PendingMutation`: `id: Long`, `table`, `operation: MutationOperation`, `createdAt: Instant`,
`rowKeys: List<JsonObject>` (the key values of the rows it touches, from body rows that carry the
whole key or from the key's equality conditions in the filter; empty when unknown) and
`body: JsonElement?` (`null` for a DELETE, or a stored body that no longer parses) and
`baseVersion: String?` (the version a guarded write replays against; `null` when it is not
guarded).

`RejectedMutation`: the same six fields, then `serverError: ServerError?` (`null` when the library
refused the write itself, because it could no longer be replayed exactly as it was made),
`message`, `rejectedAt: Instant` and `isRetryable`. `ServerError` is PostgREST's error kept as data
so it survives a restart: `status`, `code` (the SQLSTATE or PostgREST code), `message`, `details`
and `hint`.

**Conflicts.** `ConflictResolver` is a `fun interface` an app may implement:
`suspend fun resolve(conflict: MutationConflict): ConflictResolution`. `MutationConflict` carries
`mutationId`, `table`, `operation`, `rowKey`, `base` (the columns the write sets and the version, as
the device saw them), `local` (`null` for a DELETE), `server` (the key, the version, the write's
and the filter's columns; `null` when gone), `changedOnServer` and `conflictingColumns`.
`ConflictResolution` is a sealed interface the app only passes in, so a case can be added in a
minor release: `KeepLocal`, `KeepServer`, `Apply(columns)` (built with
`ConflictResolution.apply(columns)`, which refuses an empty object) and `Hold`.
`ConflictedMutation` is the list's entry: the write's `id`, `table`, `operation`, `createdAt`,
`rowKeys` and `body`, then `base`, `server`, `serverVersion`, `changedOnServer`,
`conflictingColumns`, `message` and `conflictedAt`. The resolver runs on the client's own
dispatcher, outside every transaction; anything it throws but a cancellation, and 30 seconds
without an answer, read as `Hold`.

**Whose writes these are.** Each queued write records its owner, the user at the time it was made.
The current user's writes are the ones made under that user's session, and those queued with no
owner that the user may take over (see [Identity](#identity)). Another user's writes are never
listed, counted, discarded, dismissed or retried: their ids are inert.

**Ids.** A write's id is its row's autoincrement id in the queue. It survives a restart, it is the
id `MutationOutcome.Queued` carried, and a write the server later refuses keeps it on the rejected
list. Writes are sent in id order, not `createdAt` order.

**The rejected list's bounds.** It holds at most 100 entries of each user, within
512 K characters. A body longer than 16 K characters is not kept (its length is), so that entry has
`isRetryable = false`; the server's message, details and hint are kept to 4 K characters each.
No entry goes to make room: while the list is full, the next write it would take stays queued and the
pass stops with `ListFull`, which `SyncStatus.isHeldByFullList` shows, so an app lets its user dismiss or retry each entry. The conflicted list
is bounded the same way.

### Sync

| Member | What it does | Rule | Throws |
| --- | --- | --- | --- |
| `syncPendingMutations(table: String? = null): SyncReport` | Sends the current user's queued writes now, of one table or all, in the order they were made, and says what happened. | Returns promptly offline, and sends nothing while network access is off. A failure that may pass stops it and is not thrown. Nothing else fires when the app comes to the foreground, so an app calls it then. | `IllegalStateException` without PostgREST |

`SyncReport`: `syncedCount` (the writes this call sent and the server accepted), `rejected` (the
`RejectedMutation`s refused during this call, by the server or by the library itself),
`remainingCount` (the writes still queued when it returned), `alreadyOnServerCount` (of
`syncedCount`, the inserts whose rows the server already held because an earlier send whose answer
was lost had reached it) and `heldBehindOtherTablesCount` (of `remainingCount`, the writes a call
for one table held back behind an earlier write of the user to another table; `0` for a call over
every table), `conflictsResolvedCount` (of `syncedCount`, the conflicts settled with `KeepLocal` or
`Apply` and sent), `conflictsKeptServerCount` (the writes dropped with `KeepServer`),
`conflicted` (the entries parked during the call) and `stopReason` (a `SyncStopReason`: `Completed`,
or what stopped the call short, from the replayer's internal stop; an open set, so a later reason is
additive); `alreadyOnServerCount` also counts a guarded
write whose earlier send had landed and a guarded DELETE whose row was already gone. Its counts are
the call's own: a pass the library ran by itself just before is counted
nowhere in it, and a refusal it made is found on the rejected list.

`SyncFailedException`, with `httpStatus: Int?` and `code: String?`: why a pass stopped with writes
still queued, as `SyncStatus.lastSyncError` reports it. It keeps the status and the PostgREST or
Postgres code and nothing of the original failure's message, which may carry a row, a filter value
or a token.

**What a pass does.** It waits, for at most 10 seconds, for the session to settle (signed in or
signed out), except when the network is known down. It then sends the user's writes one at a time,
in order, across tables. A failure that may pass (no connection, a `401`, `408`, `429`, any
`5xx`, a schema-cache refusal before the tenth, or a local failure) stops the pass with every
remaining write queued, so no write overtakes an earlier one;
`SyncStatus.lastSyncError` says why. A write the server refuses for good (another `4xx`) moves to
the rejected list and the pass goes on. A pass for one table stops, without sending it, at the
first write that has an earlier write of the user still queued in another table, which may be the
parent row it needs, and counts what it held back in `heldBehindOtherTablesCount`: no write
overtakes an earlier one, whichever table it is in. A cleared queue (`clearLocalData()` during the
call) ends the pass with what it sent before still counted.

**When a background pass holds the head.** If the library is already sending the same writes, by
itself or for another call, `syncPendingMutations` waits for it to let go and runs again, so it
returns only once nothing more can be sent now. Its `syncedCount` and `rejected` are its own
passes'; `remainingCount` is what is still queued after both.

**Automatic replay.** The library starts passes by itself, coalesced, so at most one runs and one
waits however many requests arrive:

| Trigger | Stopped by `autoSync = false` |
| --- | --- |
| The session settles into a user with writes queued | Yes |
| The network comes back: the monitor or the app's `networkAvailability` turns `true`, or `enableNetwork()` is called, and then the network is reachable and the session settled into a user with writes queued | Yes |
| A client without Auth opens with writes an earlier run left queued (its session is settled from the start, so no other trigger fires for them): one pass | Yes |
| A send failed for a reason that may pass, a write's own, a pass's or the app's sync, and the wait below is over | Yes |
| A write is queued behind an earlier one; a write sent, refused or discarded leaves writes queued behind it; a rejected write is retried; a rejected or conflicted write is dismissed; a conflicted write is settled with `KeepLocal` or `Apply` | No |

The last row runs whatever `autoSync` says. With write-ahead, an online write returns `Queued`
whenever anything of its user waits ahead of it, and only these passes send it; without them it
would wait for the app with nothing to show for it. After a send that failed for a reason that may
pass, the next pass runs, by itself with `autoSync`, 1 s after it ended, doubling up to 60 s, with up
to a quarter more by chance, and at least as long as a `Retry-After` the server sent, up to an hour. A
pass that finds nothing queued asks for no other. A pass reads the queue again at its end, until
nothing was queued meanwhile, and one that meets another sender's write in flight waits for it and
runs again, unless that send failed: then the wait above comes first. The session settling and the network coming back end that wait at once and start it
again from 1 s, but never before a `Retry-After` has passed. No
automatic pass runs while network access is off. While the monitor says offline, an automatic pass
still runs, since a monitor can be wrong, until one fails for want of a connection: after that, none
runs and none grows the wait until the monitor stops saying offline, the session settles anew, or
the app syncs, each of which starts a new offline period whether or not a pass is asked for then. So
a device that is offline makes one attempt per offline period. A wrong monitor costs nothing while
requests reach the server; after one fails for want of a connection, queued writes wait for the
monitor, the session or the app's sync. A pass the app asks for goes at once and moves no wait. A
trigger's own read of the queue that fails asks for a pass anyway, which reads the queue itself, so
one failed read never turns a trigger off.

### Status and the network switch

| Member | What it does | Rule | Throws |
| --- | --- | --- | --- |
| `syncStatus: StateFlow<SyncStatus>` | One value to draw a sync banner from. | It follows the queue from the moment the client opens, so its counts include what an earlier run left queued before the app first reads it; until the first count they are `0` and `isQueueCounted` is `false`. The same flow whether or not the client is open, and it never throws. At `close()` it takes a last value with `isSyncing` `false`, and changes no more. | — |
| `disableNetwork()` | Turns the library's network access off, as an airplane-mode switch does. | Not kept: a new client starts with access on. Calling it again changes nothing. | — |
| `enableNetwork()` | Turns it back on: a waiting refresh runs, and with `autoSync`, queued writes are sent once the network is reachable and the session settled. | Calling it while access is on changes nothing. | — |

`SyncStatus`:

| Field | Meaning |
| --- | --- |
| `network: NetworkStatus` | Whether the library believes it can reach the network. Current as soon as `disableNetwork()` or `enableNetwork()` returns. |
| `pendingMutationCount`, `rejectedMutationCount`, `conflictedMutationCount` | The current user's queued writes, rejected entries and conflicted entries. They follow each change to the queue shortly after it, read together, so a write moving between the queue and either list is counted in exactly one. A failed read of either is logged, and they follow the queue again after a wait that doubles up to about a minute. |
| `isQueueCounted: Boolean` | Whether the three counts have been read from the queue: `false` in the value a client starts with, where they are `0` for want of a count, and `true` from the first counted value on, the last value at `close()` included. |
| `isHeldByFullList: Boolean` | Whether a queued write of the current user, and those behind it, wait for room on the rejected or the conflicted list. Set by the pass that found none, in memory, so a new client's first pass sets it again; cleared when an entry leaves either list or the write leaves the queue. No failure, so `lastSyncError` does not carry it. |
| `isSyncing` | Whether a pass is sending, started by the app or by the library; `false` while a pass waits for the session to settle. |
| `lastSyncedAt: Instant?` | When a pass, or a write sent at once, last left the current user's queue empty, a pass over an already empty queue included, to the millisecond. Kept on the device with whose queue it was, in the `last_synced_at` reserved row: a new client carries it from its first counted value on; `clearLocalData()` and a drop of the cache for another identity take it back. |
| `lastSyncError: SyncFailedException?` | The failure that last stopped a pass with writes queued: the server's `httpStatus` and `code`, or a failure the network or the device caused. Cleared when a later pass runs to the end or stops because the session changed user, when sending empties the queue, and when local data is cleared; a pass stopped because the session is not ready, access is off or a write waits behind another table leaves it as it was. |

`NetworkStatus` is the closed enum `UNKNOWN` (nothing has said yet; treated as online), `ONLINE`,
`OFFLINE` and `DISABLED` (after `disableNetwork()`).

**What the switch covers.** While access is off nothing is sent. Reads are answered from the cache
as offline, reactive reads report `Paused`, writes that may queue are queued, passes send nothing,
and a Storage download is answered from the file cache, or throws `NetworkDisabledException` when
nothing is cached. A request that must reach the server throws
`NetworkDisabledException`: a `NetworkOnly` read, an `OnlineOnly` write, an `rpc`, and every
Storage call other than a download. A write the queue cannot hold fails with
`MutationNotQueueableException`, whose cause is that exception. A request already on the wire still
answers, and so does a resumable upload created or paused while access was on: supabase-kt's upload
handle cannot be wrapped, so it sends its chunks until it ends. `NetworkDisabledException` counts as
a connectivity failure, so code that handles being offline handles it too.

**The monitor.** By default the library watches the platform: on Android `ConnectivityManager`,
counting a network with internet that Android has validated (the library's manifest declares
`ACCESS_NETWORK_STATE`, which appears in every app's merged manifest); on iOS, Network's path
monitor. `networkAvailability` replaces it with the app's own signal. A signal that fails or ends
stops being watched: a failure is logged, and the status falls back to `UNKNOWN`, which counts as
reachable. Either is a hint, never a gate: a request the app makes is always tried, because a
monitor can be wrong either way. It decides only when the library tries by itself (while it says
offline, one failed attempt per offline period, as above), what a waiting refresh reports, whether
a list read the cache cannot answer goes out once rather than with supabase-kt's transport retries,
whether a sync returns at once rather than wait for an unsettled session, and what
`syncStatus.network` says.

### Realtime

| Member | What it does | Rule | Throws |
| --- | --- | --- | --- |
| `realtimeStatus: StateFlow<RealtimeStatus>` | Where the named tables' channels stand, summed up. | `Off` with no table named and after `close()`; `Paused` while nobody is signed in, the network is known down or access is off; `Subscribing` while a join is in flight; `Subscribed` once every table's channel is joined; `Stalled(cause)` while any table's join was refused or its channel ended, with the first named table's cause, until its next try, a second to a minute later. The same flow whether or not the client is open, and it never throws. | — |
| `realtimeTableStatus: StateFlow<Map<RealtimeTable, RealtimeStatus>>` | Where each named table's channel stands. | One entry per named table, keyed and ordered as named, in `realtimeStatus`'s values; a refused table reads `Stalled` alone while the others stay `Subscribed`. Empty with no table named; every table `Off` after `close()`. It never throws. | — |
| `disableRealtime()` | Leaves the channel at once and joins none until `enableRealtime()`; the status reads `Off` when it returns. | Not kept: a new client starts with the subscription on. Calling it again changes nothing. | The closed error |
| `enableRealtime()` | Joins the channel again as soon as the network allows, which reads the named tables again. | Calling it while the subscription is on changes nothing. | The closed error |

`RealtimeStatus` is a sealed interface: the objects `Off`, `Paused`, `Subscribing` and
`Subscribed`, and `Stalled(cause: Throwable)`, built by the library (the testing artifact's
`stalledRealtime(cause)` builds one). `RealtimeTable` (`table`, `schema`, `filter`) is what
`realtime { }` names, and `RealtimeFilter(column, operator, value)` the one condition the server
evaluates for a table, with `eq`, `neq`, `gt`, `gte`, `lt`, `lte` or `in`; `in` takes a non-empty
list and the others one value, since supabase-kt sends any other shape as text the server refuses
the join for. Without the Auth plugin
and with the client's own token provider, the library reads the `exp` claim of the token the
provider returns and asks Realtime to send a fresh one a minute before it, so the server does not
close the channel when the token expires; a change of user it cannot see, so an app with its own
provider brackets a sign-in or sign-out with the switch.

### Storage

| Member | What it does | Rule | Throws |
| --- | --- | --- | --- |
| `storage: OfflineStorage` | Storage buckets, with downloads kept on the device. | Bucket management (creating, listing, emptying buckets) stays on `supabase.storage`. | — |
| `OfflineStorage.from(bucketId)`, `get(bucketId)` | One bucket, as `OfflineBucketApi`. | — | `IllegalStateException` without Storage |
| `interface OfflineBucketApi : BucketApi` | Every `BucketApi` operation, plus the file cache. | Only the library implements it. `setHeader` returns an offline bucket that still caches. | — |
| `cachedFile(path): CachedFile?` | The cached copy, or `null`; never touches the network. | Only an untransformed download or `ensureCachedFile` caches the copy it returns. | — |
| `ensureCachedFile(path, isPublic = false): CachedFile` | The cached copy, downloading it into the cache first when there is none. | A cached copy is returned however old: compare `fetchedAt` with your own rule. | `IllegalArgumentException` for a path that cannot be cached; `IllegalStateException` when local data was cleared during the download; `IOException` when the file cache could not store the download, or the file left the cache before it could be returned; `NetworkDisabledException` while network access is off and nothing is cached |
| `ensureCachedFile(path, isPublic = false, onProgress): CachedFile` | `ensureCachedFile`, handing `onProgress` a `DownloadProgress` (`bytesReceived`, `totalBytes` or `null`) while it downloads. | Every call waiting for the shared download is handed its progress, in its own coroutine, conflated, the last one before it returns; none for a cached copy. | As `ensureCachedFile`, and what `onProgress` throws |
| Android `OfflineBucketApi.ensureLocalFile(path, isPublic = false): File`, `ensureLocalUri(…): Uri`; iOS `OfflineBucketApi.ensureLocalPath(…): String` | The cached copy as a `File`, a `file:` `Uri` or a path, downloading it first when none is cached. | `ensureCachedFile`'s copy, on the platform's terms. | As `ensureCachedFile` |
| Android `OfflineBucketApi.localFileIfCached(path): File?`, `localUriIfCached(path): Uri?`; iOS `OfflineBucketApi.localPathIfCached(path): String?` | The cached copy as a `File`, a `file:` `Uri` or a path, when one is cached; never touches the network. | `null` when nothing is cached or the path cannot be cached. | — |

`CachedFile(path, fetchedAt, sizeBytes)` is the cache's own copy, at an absolute path. Read it, open
it, hand it to an image loader, but do not move or write it. The cache may delete it when the
object is uploaded, updated, deleted, moved or copied over through the offline bucket, when the
server reports it gone, when the cache passes its bound and the file has not been used for 30
seconds, when the cache is dropped for a new owner, and when local data is cleared.

**What is cached, and what is not.** Downloads (`downloadAuthenticated` and `downloadPublic`, to
bytes or to a channel) go to the network first. A success is written to the cache; a "not found"
from the server drops the copy and is rethrown, unless the session had not settled (restoring, or
after a failed refresh), when the request went out on the anon key and the answer may only mean that
key cannot read the object; any other failure, and that one, is answered from the cached copy when
there is one. A copy is kept with the `ETag` its answer carried, and the next download of it asks
about it with `If-None-Match`: a 304 answers the download from the copy, once the cache confirms it
is still the copy asked about (nothing written or evicted since the download started, the same
`ETag`, the file whole), and moves its `fetchedAt` to now; otherwise the download asks again without
the condition. An error answer is a failure for a channel download too: supabase-kt's own channel
download copies whatever the server answers into the channel, so the offline bucket checks the
status first and throws what the bytes download throws, and nothing of the answer is cached or
handed on. One difference remains: with Ktor's `allowHttpsDowngrade` on, the bytes download follows
a redirect from https to plain http, while `ensureCachedFile` and a channel download refuse it and
throw. A download with an image transform is cached per transform, apart from the original, and a
channel download streams through a file on disk instead of being held in memory. Writes (uploads,
updates, deletes, moves and copies) are online-only and never queued: offline they fail with
supabase-kt's error (with network access off, `NetworkDisabledException`), and one that reaches the
server drops the cached copies it made stale. A resumable upload drops them once it finishes, unless
it finishes after `close()`, which leaves the stale copy. An upload does not put its bytes in the
cache, so the next read downloads them. The exception is `upload(path, data, mutationStrategy)`:
under `QueueIfOffline` it is a row of the mutation queue (`table_name` a reserved name no
Postgres table can have, `operation` `UPLOAD`, the body naming a file under `storage-uploads/`
that holds its bytes), sent at its place among the user's row writes by the head send and the
pass, through the same claim, owner check and send record as a row; once Storage has it, its
bytes become the cached copy and its file goes. While it waits, `cachedFile` and `ensureCachedFile`
answer its file. Signed URLs, listings, `info`, `exists` and the public
status always ask the server. An object path that cannot be mapped safely onto a file (a leading
`/`, an empty, `.` or `..` segment, a `\`, a control character) still downloads and writes,
uncached. A name holding `%`, `?` or `#` is put in the URL percent-encoded and cached like any
other. A name holding a lone UTF-16 surrogate cannot be encoded alike everywhere (the JVM puts a
`?` in its place, which names a third object, and Kotlin/Native throws, which would read as a lost
connection), so every call that sends such a name, in its URL or its body, throws
`IllegalArgumentException` first, and an upload queued under one by an earlier version goes to the
rejected list.

### Local data and lifecycle

| Member | What it does | Rule | Throws |
| --- | --- | --- | --- |
| `clearLocalData()` | Deletes everything the library keeps on the device: cached results, downloaded files, and every queued write, which is never sent, with the rejected list. | A pass in flight is canceled first, and nothing queued is sent once it has begun. Live reads open through it fetch again, as after a change of owner. Keeping the deleted rows out of the database's files is best effort: the database is rewritten without them, and its write-ahead log is emptied once no open read holds it. The clear waits up to a second for such reads; when one outlasts that, the library empties the log in the background within a few seconds of the read ending, and once more at `close()`. It never fails the clear and never waits longer. The client stays usable. On sign-out, clear before `auth.signOut()` or in a `finally` around it: offline, `signOut()` throws and keeps the session. That order is safe with the Auth plugin, which tells the cache whose it is; with the app's own token provider and no Auth plugin, clear while no user's token is live (after the provider stops returning the outgoing user's), since a live read fetches again right after the clear with whatever token the provider returns then. | — |
| `applyServerRecord(table, record: JsonObject, primaryKeys = null, schema = null)`; reified `applyServerRecord(table, record: T, …)` | Applies a row the server reports, such as a Realtime INSERT or UPDATE record, to every cached query of the table. | The cached row with the same key is replaced, and a query that admits the row gains it. A record without its whole key is logged and dropped. `primaryKeys = null` is the table's key as `primaryKeys` gives it (`schema.table` for another schema), `id` when none is configured. | The reified form: `IllegalArgumentException` when `record` does not encode to a JSON object |
| `applyServerDelete(table, oldRecord, primaryKeys = null, schema = null)` | Removes a row the server reports deleted from every cached query of the table. | As `applyServerRecord`. | — |
| `rpc(function, request)`, `rpc(function, parameters: JsonObject, request)`; reified `rpc(function, parameters: T, request)` | Calls a database function, as `supabase.postgrest.rpc` does. | Network only: never cached, never queued, since a function may change data. | `NetworkDisabledException` while access is off; `IllegalStateException` without PostgREST; the reified form, `IllegalArgumentException` when `parameters` does not encode to a JSON object |
| `close()` | Closes the plugin and frees its database for another client. Nothing is deleted. | The close contract, below. | — |

Realtime does not replay what happened while the device was disconnected, so applying records keeps
the cache current between refreshes and never replaces them: the plugin reads the tables
`realtime { }` names again on every join, and a channel of the app's own reads again after a
reconnect.

**The close contract.** `supabase.close()` closes the plugin once supabase-kt has begun closing its
HTTP client. `supabase.offline.close()` closes the plugin alone, and called first lets the calls
not yet sent go out.

| | What happens |
| --- | --- |
| At once | `from` and every new suspending call fail with the closed error, on the plugin and on any builder or bucket obtained from it, and a flow obtained from it fails when collected; what does no work (`syncStatus`, the getters, a bucket's URL builders) still answers. Every flow being collected completes, a channel held through `produceIn` included, failing no scope; a flow collected afterward fails with the closed error. The library's own work stops (refreshes, passes), and so do the syncs and every Storage call in progress but `cachedFile` and a resumable upload, their callers getting the closed error, never a cancellation. |
| Left to finish | A PostgREST write, a clear, a one-shot `select` that goes to the network, an `rpc`, a read of the cache, and the start or continuation of a resumable upload. A clear that has begun completes, and a write whose answer arrives is applied and never sent again. A pass with a queued write on the wire finishes that request and records its answer first. A stopped Storage write may have been applied, so the cached copies it touched are dropped. |
| May still be sent | Through `supabase.close()`, a call made while supabase-kt closes its HTTP client, or one whose request had not gone out, is either still sent (Ktor can send while its client finishes closing) or ends as it would offline: a read the cache can answer is answered from it, a write the queue holds returns `Queued`, and anything else fails with the closed error. Never with a cancellation. |
| The bound | Every `close()` returns once the database is released, or after 10 seconds of real time at most, even under a test's virtual clock, and never throws: a failure closing the database is logged and the claim released. Past that, the database is released when the last call finishes; until then a new client on it fails with an error saying it is still closing. Safe to call more than once, and from inside a collector of one of the plugin's flows. |

### Errors

| Member | What it is |
| --- | --- |
| `abstract class OfflineException : Exception` | A failure the library itself reports. The hierarchy is open: a release may add a subclass, so match the ones you handle and keep a branch for the rest. No public constructor. |
| `CacheMissException` | A cache-only read found nothing it may serve; a reactive one only for a shape the cache never holds. |
| `MutationNotQueueableException` | A write the queue cannot hold could not be sent for want of a connection. |
| `UnrecognizedResponseException` | A write or an `rpc` was answered with a success that is not the server's; a connectivity failure. |
| `NetworkDisabledException` | A request that must reach the server was made while network access was off. |
| `SyncFailedException` | Why a pass stopped with writes queued; `httpStatus` and `code`. |
| `class OfflineClientClosedException : IllegalStateException` | The closed error: a call on a closed client, or one the closing stopped. It is not an `OfflineException`, so a `catch (e: IllegalStateException)` catches it, and its message is "This offline client is closed", which apps may match. No public constructor. |
| `Throwable.isNetworkOrConnectivityFailure()` | Whether a failure is the network's rather than the server's: a timeout or an I/O failure, here or in a cause; never a cancellation, and never anything carrying an HTTP status. It is the test the library itself uses to fall back to the cache and to queue. |
| `Throwable.httpStatusOrNull()` | The HTTP status the server answered with, read from supabase-kt's `RestException` (PostgREST's and Storage's errors), Ktor's `ResponseException` or a `SyncFailedException`, here or in a cause. |

### The markers

| Marker | Level | What it marks |
| --- | --- | --- |
| `@OfflineExperimental` | Error | API whose shape may still change in a minor release. Using it needs `@OptIn(OfflineExperimental::class)`, and it is left out of the API records and the compatibility checks, so it may change without a changelog line. No released API carries it. |
| `@OfflineInternal` | Error | What the library keeps for itself: implementing `Offline` or `OfflineBucketApi`, and the hooks the testing artifact calls. It is not part of the supported API and may change in any release. |

### The testing artifact

`supabase-offline-kt-testing` builds a client the way an app builds one:

```kotlin
val supabase = createSupabaseClient(url, key) {
    httpEngine = MockEngine { request -> … }
    install(Postgrest)
    install(Offline) { inMemory(clock = testClock) }
}
```

| Member | What it does | Rule |
| --- | --- | --- |
| `Offline.Config.inMemory(clock: Clock = Clock.System)` | Keeps the cache, the mutation queue and the Storage file cache in the client's memory; nothing is written to disk. `clock` is the time the client sees: fetch, queue and rejection times, and so how old a cached read is against a `maxAge`. | Every other setting applies as in an app but `dataDirectory`, which has no effect, and each client starts empty unless built over an `InMemoryStore`. It watches no monitor: `syncStatus.network` stays `UNKNOWN`, which counts as online, until the test sets `networkAvailability` or calls `disableNetwork()`, the way to take it offline. The client's work runs in the library's scope, so a background failure is logged, never thrown into the test. supabase-kt's own plugins keep their own state: give Storage a `MemoryResumableCache` and Auth a session manager that keeps the session in memory. The client runs on real time: install `Postgrest { maxRetries = 0 }`, or a read the cache cannot answer waits out supabase-kt's transport retries. Use it under Robolectric too. |
| `Offline.Config.inMemory(clock, store)`, `inMemory(clock, realtime, store)`, `InMemoryStore` | Keep the in-memory local data from one client to the next: a client built over a store after an earlier one closed finds its queued writes, rejected and conflicted lists, cached queries and files. | One client holds a store at a time: building another while it is open or still closing fails with `IllegalStateException`. Nothing a close does clears the store; `clearLocalData()` does. |
| `FakeRealtime` | Stands in for the Realtime channel of the tables `realtime { }` names: `subscribedTables`, `joinCount` (joins the client has handled), `reportInsert`, `reportUpdate`, `reportDelete`, `failChannel`, `dropChannel`. | An insert or an update whose record does not meet the table's `RealtimeFilter` is dropped, as the server would; a delete is not. The test's `MockEngine` plays the server and answers with the rows as they are after each reported change. |
| `appliedOutcome`, `queuedOutcome`, `pendingMutation`, `rejectedMutation`, `serverError`, `mutationConflict`, `conflictedMutation`, `querySnapshot`, `cachedResult`, `stalledRefresh`, `syncReport`, `syncStatus`, `cachedFile`, `downloadProgress` (with overloads of `pendingMutation`, `syncReport` and `syncStatus` for the conflict fields) | Build the value types, for an app's own test doubles. | Every field is a parameter; the ones a test rarely sets have defaults. |
| `cacheMissException`, `mutationNotQueueableException`, `networkDisabledException`, `unrecognizedResponseException`, `offlineClientClosedException`, `syncFailedException` | Build the exceptions. | `syncFailedException(isConnectivityFailure = true)` is one `isNetworkOrConnectivityFailure()` accepts. |

**The version rule.** Use the testing artifact at exactly the library's version. It calls hooks
marked `@OfflineInternal`, which change between releases, so its published metadata pins the library
at its own version with a strict constraint. An older testing artifact beside a newer library fails
dependency resolution; a newer one raises the library in the test classpath to its own version
without a word. Keep both on one version. When a value type gains a field, its factory gains an
overload rather than a new defaulted parameter.

### Moving a call from supabase-kt

**The drop-in rule.** A call written against `supabase.from(table)` or
`supabase.storage.from(bucket)` compiles against `supabase.offline.from(table)` or
`supabase.offline.storage.from(bucket)` with only the receiver changed and the accessor imported.
The builder has supabase-kt's verbs and overloads under their names, with its request DSL and its
serializer, and the offline choices are named parameters with defaults placed before the trailing
lambda, so supabase-kt's call shapes resolve unchanged. These need an edit:

| Call | Why | The edit |
| --- | --- | --- |
| A write whose result is read: `insert(row) { select() }.decodeSingle<Row>()` | A write returns `MutationOutcome`, and a queued one has no response yet. | `.resultOrNull()?.decodeSingle<Row>()`, and decide what to show for a queued write: what was sent, or a later read. |
| A suspending call or an early `return` inside a request lambda | supabase-kt's verbs are `inline`; these are not, because the library keeps the lambda and runs it again. | Make the call, or return, before the verb, and use its result inside the lambda. |
| A request lambda inside the parentheses: `insert(row, { select() })` | The parameter in that place is `mutationStrategy`: the second of `insert`, `upsert` and `update`, the first of `delete`. | Name it, `request = { … }`, or move it after the parentheses. |
| Realtime's `selectAsFlow(…)` on a table | The builder's own `selectAsFlow` is the offline one. | Keep realtime calls on `supabase.from(table)`. |
| The typed `rpc(function, parameters)` | It is this library's extension on `Offline`. | Import `io.github.nesfeder.supabase.offline.rpc` in place of `io.github.jan.supabase.postgrest.rpc`. |
| Any call through the plugin | The accessor is an extension of its own. | Import `io.github.nesfeder.supabase.offline.offline`. |

## How it works

### The components

The plugin forwards every call to one internal `OfflineClient`, which builds the parts below over
the database's tables and owns their lifecycle. One function, `buildCacheComponents`, wires the
cache and queue parts, for the client and for the engine's tests alike. Calls go downward. The cache
reports back up only through callbacks the client wires in: which queries are live, which went
stale, who the current identity is, and a cache another identity owns. The client also builds the
public types it hands out. For the tables `realtime { }` names, a `ServerChangeFollower` decides
when the channels are wanted (the switch, the session, the network), follows each table on a
channel of its own, and joins each again after its end with a doubling wait of its own cut short by
a reconnection or a sign-in, and a `SupabaseRealtimeFeed` turns each of supabase-kt's channels into
the events the follower applies through the client's own `applyServerRecord` and
`applyServerDelete` paths, marking the table's cache stale on each join; a test's scripted feed
stands in for it.

Inside the client, four parts carry what is not a call's own: `SessionIdentity` tells whom the
session speaks for, to the cache, the queue and the replayer; `SessionCoordinator` acts on the
session and the cache's owner (the passes a settled session or a returning network asks for, the
cache dropped for a new user, and the clear; the last two take the locks in
[the lock order](#the-lock-order));
`SyncStatusTracker` keeps `syncStatus`; and `RealtimeApplier` runs the follower and applies server
rows, the app's own included.

The client and its parts:

```mermaid
flowchart TB
    P["Offline plugin"] --> OC["OfflineClient"]
    B["OfflinePostgrestQueryBuilder"] --> T["OfflineTable"]
    S["OfflineBucketApi"] --> FC["StorageFileCache"]
    OC --> T
    OC --> QR["QueryReader and LiveQueries"]
    OC --> R["MutationQueueReplayer and AutomaticReplay"]
    OC --> FC
    OC --> G["ClientOperationGate"]
    OC --> N["NetworkAccess"]
    OC --> RA["RealtimeApplier"]
    RA --> SF["ServerChangeFollower and SupabaseRealtimeFeed"]
    SF --> N
    T --> QR["QueryReader and LiveQueries"]
    T --> R
    T --> G
    T --> N
    S --> G
    S --> N
    QR --> N
    R --> N
    OC --> CQ[["Cache and queue, below"]]
    T --> CQ
    QR --> CQ
    R --> CQ
    FC --> CQ
    FC --> DB[("Room database")]
    CQ --> DB
```

The cache and the queue, with the client parts that call them:

```mermaid
flowchart TB
    SC["SessionCoordinator"] --> LD["LocalData"]
    OC["OfflineClient"] --> CP["CachePatcher"]
    OC --> MQ["MutationQueue"]
    SC --> CO["CacheOwnership"]
    SC --> MQ
    RA["RealtimeApplier"] --> CP
    RA --> CF
    ST["SyncStatusTracker"] --> MQ
    T["OfflineTable"] --> MQ
    T --> CP
    QR["QueryReader"] --> QO["QueryOverlay"]
    QR --> QC["QueryCache"]
    QR --> MQ
    QR --> CF["CacheFreshness"]
    R["MutationQueueReplayer"] --> MQ
    R --> CF
    FC["StorageFileCache"] --> CO
    LD --> QO
    LD --> QC
    LD --> MQ
    LD --> CO
    LD --> CF["CacheFreshness"]
    CP --> QO
    CP --> QC
    CP --> CO
    CP --> CF
    QO --> QC
    QO --> MQ
    QO --> CO
    QC --> MQ
    QC --> CO
    QC --> CF
    MQ --> CF
    QC --> DB[("Room database")]
    MQ --> DB
    CO --> DB
    QO --> DB
    CP --> DB
    LD --> DB
```

The client's parts:

| Part | What it does |
| --- | --- |
| `ClientOperationGate` | Counts every public call and every flow while it is collected, whoever's coroutine runs it, so `close()` never closes the database under one. |
| `OfflineTable` | One table behind the builder: reads through `QueryReader`, writes through the mutation queue or sent directly, and the cache patched with what the server applied. |
| `QueryReader` | Answers reads from the network, the cache or both, as the strategy says; `LiveQueries` shares one upstream and one refresh loop among the collectors of one `CacheFirstThenNetwork` query. |
| `MutationQueueReplayer` | Sends the queue: the immediate send of a write at the head, and replay passes, a guarded write with its version precondition and its read by key. It hands a conflict to a `ConflictPolicy`, the seam the client builds from the app's resolver or the defaults. `AutomaticReplay` starts passes, coalesced and backed off. |
| `NetworkAccess` | The connectivity signal and the app's switch. |
| `StorageFileCache` | The Storage files, shared by every bucket the client hands out (`CachingBucketApi`). |

The cache and the queue are seven components over the Room database, each owning one job and its
own locks.

| Component | Owns | Lock |
| --- | --- | --- |
| `CacheFreshness` | The watermarks that say whether a response or a cache write is still current: each table's last change of the device's own to the cache, and when local data was last cleared or the cache dropped; and each table's recent server changes, laid over a response whose request left before them. | The clear lock |
| `CacheOwnership` | Whose the query cache and the file cache are, and whether the current identity may read or write them; asked on every cache read and write. | The owner record's, always last |
| `MutationQueue` | The queue's rows and the records beside them: enqueue, the head checks, a send's outcome, rejection, retry, discard, the counts and lists the app is shown, the send record, the sync sequence, the base a guarded write records and its forwarding, the rejected list, the conflicted list, and retiring replayed writes. | The queue lock, and a read lock per table that its readers share |
| `QueryCache` | The cached queries: writing a response behind its guards, reading payloads, size eviction, and each query's shape record. | The per-table write locks, the eviction lock, and the query-shape records' own |
| `QueryOverlay` | Every read served with the writes its payload does not hold laid over it, and the key indexes that find rows other queries hold. | A snapshot lock per table, between its readers and a change to both its payloads and its queue |
| `CachePatcher` | Patching an online write or a server change into its table's cached queries, marking stale the queries a write may have changed but cannot be patched into, and laying the server changes a response's request left before over it. | None of its own |
| `LocalData` | Clearing local data, and dropping the cache for a new owner, in one transaction each. | None of its own |

### The lock order

Outermost first: the replayer's send lock, then the file cache's lock, then a table's snapshot lock,
then its write lock, then the queue lock, then the clear lock, then the owner record's and the
query-shape records' own locks. A reader holds a table's snapshot lock only while it reads the
table's queue and one payload; under it, it takes only the queue's per-table read lock, a leaf,
and reads the database. The head send takes the snapshot lock holding no other engine lock, since
it releases the send lock before the answer is applied. Every commit, eviction, move and
invalidation of a file takes the file cache's lock too, but only a clear or a drop holds it while
taking the cache's and the queue's locks; its other users take none of them under it. A clear or a
drop takes no table lock: a write that holds one checks the watermarks under the clear lock instead.
The eviction lock is taken with none of these held. The identity reader's lock, held while one
read of the stored session runs, is a leaf: nothing is taken under it. No lock is held across a
request: the send lock covers choosing a write and recording its outcome, and the queue lock short
sections of database calls.

### The read path

```mermaid
flowchart TD
    A["select or selectAsFlow, through the gate"] --> C{"A list of rows?"}
    C -- "no: single, count, csv…" --> D["Sent as it is, never stored<br/>CacheOnly: CacheMissException"]
    C -- yes --> F{"Strategy"}
    F -- network --> G["Request, its tick read first"]
    F -- cache --> J[("Payload and query shape")]
    G -- "offered to the cache" --> H{"Taken?"}
    H -- yes --> J
    H -- "no: a guard refused it" --> X["Not stored"]
    G -- "a one-shot read" --> O["The server's rows, stored or not<br/>after a clear: none<br/>still stale: the cache's rows"]
    J -- "served from the cache" --> K{"Whose cache?"}
    K -- "another identity's" --> Z["Nothing served, a drop requested"]
    K -- "the current identity's" --> L["Overlay: the identity's queued writes,<br/>and replayed writes the payload lacks"]
    O --> L
    L --> M["Rows, with their provenance"]
```

**The read-shape check.** Before a read touches the cache, the engine builds its SELECT through a
second PostgREST instance configured as the app's but with a fixed token, and a request-pipeline
phase placed ahead of every plugin reads the method and the `Accept` and `Prefer` headers and
stops it. Building the check asks no token provider and sends nothing. It fails closed: a read whose
request cannot be built fails as sending it would. Anything but a JSON array of rows goes to the
network as it is. No app plugin sees the stopped request, but a subscriber to the client's
`HttpRequestCreated` monitor event does, since that event fires before the pipeline runs, and
supabase-kt's own `DEBUG` logging records it as a failed `GET`. The PostgREST instance is built at
the first `from()` and kept, so a setting of the app's PostgREST changed after that is not
followed by the check.

**The cache key.** A cached query lives under `(table, cache key)`. The key is the table, its query
parameters sorted by name and its range, such as
`assets?deleted=eq.false&order=updatedAt.desc|range=0-49`, and a table of another schema is named
`schema.table`. A parameter name or value, or a range, that holds one of the key's separators (`&`,
`=`, `|`) would read as two parameters, or as a range, and share a key with another query. Such a
key ends in `|digest=` and a hash of its parts, each read on its own; every other key is unchanged.
The key is a fingerprint and is never parsed back, and no query is answered from another's key.
What the query admits is captured from its request instead, when it is read: its select list, its
conditions on plain columns and what it asks of the tables it embeds, recorded as a query shape
beside the payload. The shape, like the queue's capture of a write's filter, reads a column's first
value only, as supabase-kt sends only that one; a request with two is refused before this point. A
shape record is written only beside its payload and under the clear lock, so neither a clear nor an
eviction leaves one behind. A record of another format (another build's, or one that does not
decode) is deleted when its table's records are first read, so the next read records the shape this
build knows.

**The overlay of pending writes.** What a read serves is the stored payload with the writes it does
not hold laid on top, oldest first: the current identity's queued writes, and replayed writes newer
than the payload. The engine evaluates `eq`, `neq`, `in` and `is` with Postgres's rules for nulls;
any other condition, and any comparison whose answer depends on the column's type, is unknown.
Unknown admits a row into a list and never lets a queued UPDATE or DELETE touch it. An INSERT adds
the rows the query admits after the list's own rows, past its order and limit; an UPSERT merges by
its conflict columns or the key, adding a new row the same way; an UPDATE patches the rows its
filter provably matches and moves a row out of, or into, a list as its membership changes,
borrowing a row only from a query read with the same select list and embedded options; a DELETE
removes provable matches. A queued row reads back as it was sent, without the columns the server
fills in. A write that fails part-way is undone from a journal and reported once, and the rest
still show.

**One view per emission.** The payload, the table's queue, the sends that may have reached the
server and the refresh's progress change together at their writers but would reach a reader in any
order. So every change of any of them makes a live read read them all again, in the order the
writers publish them: the refresh's progress (written after its payload), the cache's owner, then
the queue and the payload together under the table's snapshot lock (the queue first, since a
refresh writes its payload before it retires the replayed writes that payload holds). The head
send's patch and its row's removal hold the same lock, so a write never shows both patched in and
still queued, a replayed one never drops out, and a refresh is `Idle` only in an emission showing
what it fetched. A live read hears of payload writes through the cache's count of committed writes
to each table, not through the database's change notices, which name only the one table every
payload shares: a write to another table's payloads, or to the engine's own rows, makes it read
nothing.
A one-shot read from the cache takes the same snapshot. An idle refresh whose confirmed rows are
gone (a clear, a drop) is shown `Refreshing` until the read has fetched again.

**The cache's guards.** A network answer is offered to the cache under the table's write lock,
the queue lock and the clear lock, in that order, and is not stored when it is older than a change
to the cache (below), when it started before a clear or a drop, when the cache is another
identity's, when `responseTrust` does not take the session it went out under, when it is not a JSON
array of rows under a JSON media type or none (a proxy's block page, a server's fallback page, at
`200`), or when it is an empty answer the rule does not take as the server's. A blank body stands
for an empty list, served and stored as `[]`. An answer that is not a list of rows counts as a
failed attempt: a reactive read's refresh asks again and reads `Stalled` by that cause after the
fourth in a row, and a `NetworkFirst` or `CacheFirst` read with the query cached within its
`maxAge` is served the cache.

**Freshness ticks.** Every request reads a tick from a monotonic clock before it goes out. Every
change of the device's own to the cache (an online write's patch, a replayed write, a stale mark
from a write the cache cannot follow or a Realtime join) advances its table's watermark, and a
clear or a drop moves its own. A queued write moves none: the overlay lays it over whatever
response lands. A response whose request started before its table's watermark is refused, since it
cannot describe that write and nothing lays an online write over it, and the reader asks again: a
reactive read's refresh once at once and then on its retry schedule until an answer lands, a
one-shot read once more before it serves the cache. A server change (a Realtime record or delete,
`applyServerRecord`, `applyServerDelete`) moves no watermark. `CacheFreshness` logs each patch of
them with its tick, under the table's write lock and the clear lock, and keeps the newest 256
writes per table, of 65,536 characters of JSON at most, however long the table then stays quiet; a
patch that leaves the log moves the watermark to its tick. They are whole-row upserts and deletes by
key, so laying them over again gives the same rows. A response whose request started before logged
changes has them laid over it by `CachePatcher`, with a patch's own overlay, under the table's write
lock before the guards run. When that is exact (each change removes a row by its key or changes in
place a row the response holds, and moves no row in the order or the window the request asked for,
its `RowWindow`), the response is written so, fresh: a one-shot read returns those rows, without
the server's headers when the changes altered them. When it is not (a change shows a row the
response lacks, moves one, or may leave the query wrong, as a patch would mark it stale), the
response is refused as for a local write, and the reader's one more ask is its last: that answer is
written stale-stamped, with the changes laid over it, or, when they may leave it wrong, as it came
less the rows they took out, and the read settles instead of asking again, a one-shot read with
`isFromCache` set. One
whose request started before a clear is refused and not asked again, since it may carry the cleared
session's token. One that started before the cache was dropped for a new owner is not written: a
reactive read's refresh asks again, and a one-shot read asks again only when the session was
restoring, or its refresh had failed, or it moved during the request, and otherwise returns the
server's rows uncached.

**Stale after a write.** A payload's `updated_at` is the time of the response it holds, and a patch
keeps it. A patch writes over the rows it read: eviction holds no table lock, and a list it deleted
between the patch's read and its write stays deleted. A write the cache cannot patch exactly (an
UPDATE or DELETE filtered by something the engine cannot evaluate, an upsert without keys, a write
to another schema) marks stale the cached queries it may reach, by negating that time, and their
live readers fetch again. Stale means "refresh when you can": `CacheFirst` fetches a stale payload
again online and serves it offline within its `maxAge`, and `NetworkFirst` and `CacheOnly` serve it
within theirs.

**Eviction.** The engine keeps a running count of the payloads' length: read once from the table,
in the background after the first response of a process is written, and moved by each payload
written, less the one it replaced, patched or evicted since. When a written response takes the
count past the bound, a pass runs in the engine's scope after the response is returned: it reads
every payload's table, `rowid`, fetch time and length once, oldest fetch first, chooses the payloads
to delete down to 50 MB below the bound (or to the bound when it is 50 MB or less), never one of up
to 500 with a live reader, deletes them by table and `rowid` in one transaction, sparing any fetched
again since the read, and sets the count from what it read. Only the live reads of a table it
deleted from read again. A response that lands during a pass gets a pass of
its own. The engine's own records are never counted or evicted.

**Retries and refreshes.** A `NetworkFirst` read with a warm cache, a `CacheFirst` read fetching a
stale payload again, a `NetworkFirstThenCache` read's first request with a warm cache, and every
reactive refresh send their SELECT with supabase-kt's transport retries off, so a transport failure
falls back at once; a `503` or `520` is still retried on supabase-kt's schedule. A
`CacheFirstThenNetwork` refresh retries after 300, 900 and 2,400 ms, then after 5 s, 15 s and every
60 s, for as long as the flow is collected: `Stalled` after the fourth failure (about 3.6 s),
`Paused` instead when the network is known down, and `Refreshing` for as long as the answers come
back under a session still settling, which is a wait, not a failure. A session settling or the
network coming back cuts the wait short. A list read the cache cannot answer, sent while the network
is known down, goes out once with transport retries off too (a shape the cache never holds keeps
supabase-kt's retries): the monitor is a hint, so it is still
tried, but supabase-kt's waits could only delay the failure. A slow collector is handed the latest
snapshot, never holding back the query's other collectors.

### The write path

```mermaid
flowchart TD
    W["A QueueIfOffline write"] --> Q{"Can the queue hold it?"}
    Q -- "no" --> D["Sent directly"]
    Q -- yes --> S["Saved with its owner, under the queue lock"]
    S --> NS{"Network access on?"}
    NS -- no --> QC["Queued, no pass requested"]
    NS -- yes --> H{"At the head, settled,<br/>not in flight?"}
    H -- no --> QA["Queued, a pass is requested"]
    H -- yes --> X["Sent at once"]
    X -- accepted --> A["Cache patched, row deleted: Applied"]
    X -- "may not have run" --> QB["Queued, no pass requested"]
    X -- "any other status" --> RF["Row deleted, error thrown"]
    QA --> PASS["Replay pass, in order"]
    QB -- "a later trigger" --> PASS
    QC -- "a later trigger" --> PASS
    PASS -- accepted --> SY["Marked replayed, kept for the overlay, later retired"]
    PASS -- "may pass" --> ST["Pass stops, backs off"]
    PASS -- "refused for good" --> RJ["Rejected list"]
```

**Write-ahead.** A `QueueIfOffline` write to the default schema goes through these steps:

1. The identity is read as the write is made: the signed-in user, the stored session's user while
   it restores or refreshes, or the anonymous identity.
2. The engine works out how the write would be queued. An INSERT or UPSERT always can be; an UPDATE
   or DELETE needs a filter the strict capture records exactly and that replays in full.
3. It tells a dry run, a write carrying `Prefer: tx=rollback`, from a write. supabase-kt records
   `dryRun()` only in that header, and a caller can add the header itself. The queue does not keep
   it, so the engine builds the write once more, on the token-free PostgREST instance, under a probe
   that a pipeline phase ahead of every plugin reads (every `Prefer` value) and stops. No app plugin
   sees the stopped request; a subscriber to the client's `HttpRequestCreated` monitor event does,
   as for the read-shape check.
4. It saves the write: one row in `mutation_cache` with its owner, inserted under the queue lock,
   refused when local data was cleared since the write began. The table's readers are told, and the
   overlay shows the write from now on.
5. It sends the write at once when the network switch is on, nothing earlier of the same identity is
   pending in any table, nobody else is sending it, and the session is still that identity and
   settled. Otherwise the write returns `Queued`: with a pass requested when something waits ahead
   of it or the session is unsettled, and with none while network access is off, when a later
   trigger (the network coming back, the session settling, the app's own sync) sends it.

**The queue records.** A row of `mutation_cache` is everything a replay needs: the table, the
operation, the body, the encoded filter, the insert and upsert options, the owner, when it was
made and when it was replayed (`created_at_ms`, `synced_at_ms`), and three more pieces of
bookkeeping. `send_unconfirmed` says a send may have reached the server; `sync_sequence` orders
replayed writes against cached payloads; `schema_cache_misses` counts PostgREST's schema-cache
refusals. On a table with a version column, `base_version` and `base_json` hold the version and the
written columns of the row as the newest cached copy had them, found through the overlay's key
index before the queue lock is taken; a filter that pins no single key, or names the version
column, records none. The order is the row's autoincrement id.

**The head send.** Before a keyed INSERT (one whose rows all carry the table's primary key) goes
out, its send is recorded as possibly delivered. The request runs carrying its owner, which the
replay-token check below reads. Accepted, the response is patched into the cache, then the row, its
send record and any stale rejected entry are deleted, both under the table's snapshot lock, so no
live read sees one without the other, and the caller gets `Applied`; if the patch, the delete or the
read of the queue that follows (whether anything waits behind it) fails, the caller still gets
`Applied`, since the server has the write, and the failure is logged. A refusal is likewise thrown
as the server's error whatever that read does. A failure that may not have run, or may pass when
sent again, keeps the row; one list names those answers for the head send and for replay, which
never rejects a write on them. The send record is cleared only on proof that the write did not run:
every attempt the HTTP engine made failed before connecting (each retry an app plugin made, and
each attempt an engine carried as a suppressed exception, must prove it too), PostgREST answered
`503` with `PGRST000` or `PGRST002`, the token could not be refreshed, the schema cache did not know
the table or a column, or network access was off. Anything else that answers deletes the row and
throws: the immediate refusal.

**Dry runs.** A dry run is never queued. Whether the server rolled it back is read from its
`Preference-Applied` answer, and only a rolled-back write is left out of the cache. PostgREST rolls
a write back only when the project lets a request choose (`db-tx-end` set to `commit-allow-override`
or `rollback-allow-override`); a hosted Supabase project does not by default, so there a dry run
commits. A check beside the HTTP engine notices a successful write that asked for the rollback
(`Prefer: tx=rollback`) and was committed instead, and the client logs one warning for its life,
naming nothing else.

**The cache patch of an online write.** The rows the server accepted, or returned when the write
asked for rows back, are laid into every cached query of the table that admits them, matched by
key and merged with the columns the write sent. A live query with no payload yet gets one made of
the written rows it admits, marked stale. A query the patch may leave wrong is marked stale and its
live readers fetch again. The patch writes under the table's write lock, each payload under the
clear lock, and nothing patches a write whose request started before a clear. An `OnlineOnly` write
is not patched.

**Replay in order.** A pass reads the identity's queue once, then claims each write in turn under
the send lock: still pending, no earlier write in flight whoever owns it, network access still on,
no clear since the pass began, and, in a pass for one table, no earlier write of the identity still
queued in another table. It reads the identity again before every request and stops if it changed. A
canceled pass stops between writes: a request already on the wire runs to its answer, which is
recorded, because a write the server applied but the queue kept would be sent again.

- **An INSERT that may already be on the server**, a keyed INSERT with its send record set, replays
  as an upsert on the primary key that ignores duplicates, with `Prefer: count=exact`. The returned
  count tells an inserted row from one the earlier send had written (`alreadyOnServerCount`). When
  the table has no unique key to match (`42P10`) it is sent again as the plain INSERT.
- **Every other INSERT** replays as it was sent, so a genuine duplicate id is refused with `23505`
  and reaches the rejected list with the server's own error.
- **An UPSERT, and an unguarded UPDATE or DELETE**, replay as sent; they are idempotent, and a
  replay after a lost response overwrites a change another writer made in between. A stored filter
  that can no longer be read, or would not replay in full, is never sent: the write is rejected by
  the library itself.
- **A guarded UPDATE or DELETE** (one with a `base_version`) replays with the stored filter, a
  top-level `eq` on the version column at the base, and a `select` of the key, the version and the
  written columns. Rows back mean it applied: an UPDATE's rows are patched into the cache with
  `CachePatcher.patchReturnedRows`, and every later guarded write to the row by the same user takes
  the returned version and columns as its base, in the transaction that marks the write replayed
  (another user's keeps the base its user saw). No rows back
  is followed by one network-only read by key, which tells a gone row, a filter the row no longer
  meets, a policy denial (the row at the base, meeting the filter: the rejected list), a lost answer
  (the row already holds the written values), a stale base (none of the written columns moved:
  resent at the new version without the policy) and a moved row, classified per column and handed
  to the `ConflictPolicy`. `KeepLocal` and `Apply` resend at the server's version, at most three
  sends in a pass; `KeepServer` removes the write and lays the server's values for the columns read,
  without the version, or the row's deletion, into the cache; `Hold`, a throw, the 30-second bound
  or a third move park it on the conflicted list, with the same values laid in when the read found
  a row, before the write leaves the queue.
  The policy is called outside every transaction and lock but the pass's send lock, in the pass's
  job, so a clear or a close cuts its wait short and leaves the write queued.
- **Accepted**, a write's table watermark advances, then, in one transaction, the write is marked
  replayed with the next sync sequence, its send record cleared and any stale rejected entry
  removed.
- **A schema-cache refusal** (`PGRST204`, `PGRST205`) keeps the write queued and stops the pass. The
  tenth such refusal, each counted at least 30 seconds after the last by the process's monotonic
  clock (the first after a start counts at once), rejects it: at least four and a half minutes of a
  missing table or column while the app keeps running, where the reload a migration triggers takes
  seconds. The spacing is kept per process, so an app restarted often reaches the tenth sooner.

**One owner per mutation.** A set of in-flight ids, changed under the send lock, means one write has
exactly one sender at a time: a pass never sends a write the head send has on the wire, never
overtakes it, and two passes never send one write. A pass releases a write's in-flight mark together
with its recorded outcome, and on every other way out.

**The replay-token rule.** A queued write is sent with its owner's token or not at all. A
request-pipeline phase placed just before the send, after supabase-kt has set the `Authorization`
header, reads the owner the request carries. With Auth installed, it stops a PostgREST request whose
token does not speak for that owner: a user's JWT must name the owner as `sub`, and an anonymous
write must carry no user's token. It also stops a request whose pass was canceled before it went
out. The write then stays queued for its owner's next session, and the send record this attempt made
is cleared, since nothing left the device. A token that does not name its own session's user holds
that user's queue, and is reported once at `WARNING`. A PostgREST configured with its own `jwtToken`
sends that token whoever is signed in, so it is not checked.

**The rejected list.** It is one bounded value in a reserved row of `object_cache`, read once and
written whole under the queue lock. Moving a write onto it, deleting its row and clearing its send
record are one transaction. The conflicted list is a second such row, `conflicted_mutations`, with
the same format versioning and bounds; parking a write on it is likewise one transaction. An
unreadable list is kept aside under a new name, logged at `ERROR`, and started afresh.

**Retirement.** A replayed write stays, marked with its sync sequence, for the queries fetched
before it replayed. Each payload written from a response records the sync sequence it has seen
(`synced_through`), and the overlay applies a replayed write only to payloads that have not. Once
every cached query of its table has seen it, and no live query of the table is still waiting for its
first payload, the write is retired; beyond the newest 1,000 replayed writes of a table, the oldest
go regardless. A table nothing caches keeps none. Every pass sweeps, and no clock is read, so a
device clock set back or forward neither keeps nor retires one.

### The network

`NetworkAccess` combines the connectivity signal, the platform monitor or the app's flow, with the
app's switch. It counts reconnections, and each wakes waiting refreshes and, with `autoSync`, starts
a pass when the settled identity has writes queued, ending the wait a failed pass left. While access
is off, a pass any trigger asks for is skipped. While the monitor says offline, `AutomaticReplay`
runs passes until one fails for want of a connection, then skips them, growing no wait, until the
monitor stops saying offline, the session settles anew, or the app syncs, each of which starts a
new offline period whether or not a pass is asked for then.

**The automatic replay switch** has two conditions, written into the engine where the triggers live:

1. `autoSync = false` turns off the passes the session-settle and reconnection triggers ask for
   (each still starts a new offline period), and the one pass a client without Auth starts when it
   opens with writes queued.
2. It never turns off the passes the write path asks for: a write queued behind an earlier one, what
   a sent, refused or discarded write leaves queued, a retried rejection. With write-ahead, those
   passes are what sends an online write that returned `Queued`.

**The `disableNetwork()` interception.** The switch is checked where requests start, never by
canceling them. Each PostgREST verb of a table handle throws `NetworkDisabledException` before
supabase-kt is called; the head send leaves its write queued; a pass sends nothing; a refresh waits,
`Paused`; the bucket answers a download from the file cache when it holds the file, and otherwise
throws, as for any other call, but a resumable upload's handle, supabase-kt's own, still sends its
chunks; `rpc` throws. The exception proves the request was never sent: a write it stops stays
queued as never sent, and a read falls back to the cache as it would offline.

### The file cache

`StorageFileCache` runs every commit, eviction, move, invalidation and clear under one lock. A
download is written to a temporary file. Under the lock its row is recorded first, then the file is
renamed over the entry's own in one move; a failed move puts the previous row back, so no partial
file is ever served. A file's last use is recorded as its modification time,
which survives a restart and needs no database column. Once the cache is over its bound, eviction
takes the least recently used files until the cache is a tenth below it, sparing the file just
committed, the files being read and any used in the last 30 seconds; when those recently used
files keep it over, it skips the scan until the oldest of them ages out. Temporary files a crash
left behind are swept once per cache, when they are more than a day old and no row names them.

### Lifecycle

**The plugin's `init`.** supabase-kt creates every plugin before calling `init` on each, so the
plugin opens nothing in `create`. In `init` it opens its local data, then compares the supabase-kt
version the app resolved with the tested one: it reads the version supabase-kt reports in its own
`X-Client-Info` header, and logs one warning when the major or minor differs.

**The database claim.** Opening registers the database file and the data directory, with every
symbolic link resolved, in a process-wide registry, and fails when another open client holds either.
On iOS, a database in `Documents`, where an earlier default kept it, first moves to the default
place in `Library/Application Support` with its side files and its file cache, unless another client
holds it or the default place already has a database (then it is left, and a warning logged); a file
cache that cannot move is deleted, so no cached file outlives a clear. With `dataDirectory` set, a
database at the default place moves there, with its side files and then its file cache, when that
directory has none and nothing holds the default one; a file cache that cannot move is deleted
there too, unless the two directories overlap, and one that cannot even be read is left, with a
warning, while the database opens where it moved. Room then opens the database on the bundled SQLite, and the client is built over it: every
setting of `Offline.Config` reaches the engine in that one function, read once (the opener also
reads `dataDirectory`, and the version check `logLevel`). The client installs its request-pipeline
phases once (the dry-run check, the read-shape check, the transport-failure capture and the
replay-token check) and the committed dry-run check beside the engine, and starts its watchers:
connectivity, the session-settle trigger (it starts a new offline period whatever `autoSync` says,
and asks for a pass only when it is on), the cache owner, and the sync status's, so `syncStatus`
counts the queue from the start. A client without Auth, with `autoSync` on, also asks for one pass
when writes an earlier run left are queued. It holds the queue lock from the moment the client
opens until it has read the queue, so a write made meanwhile waits and is sent by its own head send,
never taken for one an earlier run left.

**The operation gate.** Every public call and every flow passes the client's gate, which counts the
calls in flight whoever's coroutine runs them. A flow is checked when it is collected and counted
for as long as it is; its upstream runs in a child job of the collection, so closing can stop it
however the collector behaves. Everything the client starts itself (refreshes, passes, watchers)
runs in the client's own scope, a child of the engine's scope, whose exception handler logs a
background failure by type instead of crashing the process.

**`close()` through `supabase.close()`.** supabase-kt closes its HTTP client, then each plugin. In
between, a request that fails with the closed client's cancellation while its caller still runs
becomes an internal `TransportClosedException`, an `IOException`, so the engine handles it as
offline: the cache answers a read, the queue keeps a write. The gate turns any such failure, or a
cancellation the closing caused, that reaches a call's edge into the closed error. The plugin's own
`close()` then runs, in order:

1. The gate shuts: every new call fails with the closed error, and every collection completes.
2. The client's scope is canceled, which stops its own work, the syncs and every Storage call in
   progress but `cachedFile` and a resumable upload, and `syncStatus` takes its last value.
3. It waits, at most 10 seconds of real time on `Dispatchers.Default`, for that scope to end and for
   no call to be left in the gate.
4. A clear's write-ahead log that an open read held is tried once more; then the database is closed
   and the claim released, once, by whichever waiting call gets there first. A failure to close the
   database is logged, not thrown. A close that gave up marks the database as still closing, and the
   release runs when the last call ends.

### Identity

**Who a request speaks for.** With Auth, a signed-in session is its user, and a signed-out one the
anonymous identity. A session that is restoring, or whose refresh failed, is the stored session's
user for queueing and for the overlay, but is not settled: no write is sent under it and no response
it brings is trusted, since its requests carry the anon key. The overlay waits for the stored
session at most 10 seconds; past that the identity is untold for that session status, so the cache
is not served and a read goes out under the restoring session, on the anon key, instead of waiting
on a session store that hangs. Nothing such a read brings back is cached: a one-shot read waits out
the restore window (a few seconds) and then returns the anon key's answer uncached, with a warning,
which under row-level security can hold fewer rows, or none; a live read shows none of the cached
rows, only the queued writes it admits (`Refreshing`), until the session settles. Without Auth, or
with the app's own token provider, every request is the anonymous identity: the engine cannot tell
those users apart, unless `identityFromAccessToken` is on. Then `AccessTokenIdentity` asks the
provider for its token wherever the engine decides whose data it reads or writes, and publishes the
`sub` it names as the Auth plugin's session status would be: a token that names no user is no
identity, and a provider that fails keeps the last user as the owner, unsettled.

**Ownerless mutations.** Every write the plugin queues records its owner. The queue also accepts a
write with no owner recorded, which the plugin itself does not make; a pass adopts such writes for a
signed-in user when Auth is installed, and for the anonymous identity without it. Lists and counts
show the current identity's writes and the ownerless ones it may adopt, and nothing while the
identity cannot be told; the overlay shows every identity's writes then, so a write is never hidden
from its maker.

**The cache owner record.** One reserved row, `cache_owner`, records the identity the query cache
and the file cache belong to. With Auth, a read is served only from the current identity's cache and
a write goes only into it. A cache no identity owns is adopted by a user, and by the anonymous
identity only while it holds nothing, since rows an earlier session left may be a user's.

**The last-synced record.** One more reserved row, `last_synced_at`, keeps when the current user's
queue was last emptied by sending, with whose queue it was, so `SyncStatus.lastSyncedAt` outlives
the client. The status tracker writes it after it publishes the time, outside its lock, and reads it
once at open: the first counted status carries it when it is the recorded cache owner's, or the
cache has no recorded owner; another identity's, which a drop that failed part-way can leave, is
removed and read as none. A failed read or write is logged, never thrown: the status starts, or the
next client starts, without it.

**`dropCacheFor`.** When the session settles into another identity, or a read or a write finds the
cache another identity's, the client drops it under the send lock (no pass is stopped, since none of
the queue goes) and the file cache's lock: the cached queries, their shapes, the file rows and the
last-synced record of the identity before (the new owner's own stays) go in one transaction that
records the new owner, the status takes the time back under the send lock, the database is
rewritten, the files are deleted, and live queries fetch again, as after a clear, even when a later
step fails. The drop watermark moves, so a response or a patch that started before it
cannot land afterward; a download that started before it is kept out by the file cache's own
generation. The mutation queue is kept: queued writes stay with their owners.

**`clearLocalData`.** The replayer bumps its clear generation, cancels the passes in flight and
takes the send lock; the file cache takes its lock; one transaction deletes every mutation, every
file row and every cached payload, the engine's own records included, and records the owner, the
anonymous identity when nobody is signed in with Auth, and nobody otherwise, so a user's first use
claims it. The queue's in-memory records are set to known-empty, so no later read writes an old one
back. Then `VACUUM` rewrites the database and one `TRUNCATE` checkpoint, with the busy timeout at
zero for its length, tries to empty its write-ahead log, and the cache directories go last. Only
then are the locks let go: when an open read held the log, the clear tries again every 50 ms for at
most a second, then leaves it to the client's scope, which tries with a wait doubling up to five
seconds until the log is emptied, and `close()` tries once more before the database closes. The same
path follows `dropCacheFor`. Live queries fetch again once the clear has let the locks go, and after
a clear that was cut short too. Without Auth there is one identity and its cache is never dropped,
unless `identityFromAccessToken` is on; only this call empties it.

### Logging

The engine logs through one logger that builds a message only when its level passes, and hands it
to supabase-kt's `createLogger("Supabase-Offline", logLevel)`, so it reaches the app's own logging
processor. Messages at `INFO` and above carry no rows, filter values or object paths; a
background failure is logged by its type, never its message, which can carry row data. The library
writes nothing to the console on any platform, which a check in CI enforces.

### The schema

The database is Room schema version 2, identity hash `5f1a878933e35eebaa2b64aac7fccab0`. Version
1, the one 0.1.0 ships, migrates to it by adding two columns to `mutation_cache`; a write queued
under version 1 has no base and replays unguarded. Three tables:

| Table | Key | Columns |
| --- | --- | --- |
| `object_cache` | `(table_name, signature)` | `table_name`, `signature` (the cache key), `payload`, `updated_at` (the fetch time, negated when stale), `synced_through` (the sync sequence the payload has seen) |
| `mutation_cache` | `id`, autoincrement | `table_name`, `operation`, `body_json`, `filter_json`, `created_at_ms`, `synced_at_ms`, `default_to_null`, `on_conflict`, `ignore_duplicates`, `owner`, `sync_sequence`, `schema_cache_misses`, `send_unconfirmed`, `base_version`, `base_json`; indexed on `(owner, synced_at_ms)` and `table_name` |
| `storage_objects` | `key`, `"<bucket>::<path>"` | `bucketId`, `path`, `localPath`, `sizeBytes`, `eTag`, `lastFetchedEpochMs`; unique on `(bucketId, path)` |

**What is `TEXT`, and why.** `payload` is the JSON array PostgREST answered, kept as text because a
cached read is served back as a `PostgrestResult` of the same shape, and the overlay parses it once
per change. `body_json` and `filter_json` are the JSON a replay sends and the filter it rebuilds,
kept as written so a replay sends exactly what the caller made. `operation` is the stored word
(`INSERT`, `UPSERT`, `UPDATE`, `DELETE`), a format pinned by tests. The engine's own records (the
rejected list, the conflicted list, the cache owner, when the current user's queue was last emptied,
each query's shape) are JSON text in reserved rows of `object_cache`, under a table name 94 bytes
long: Postgres truncates identifiers at 63 bytes, so no table can be named that, and `from()`
refuses it. A reserved row is never evicted,
counted, read as a query or overlaid. `localPath` records where a file was written, but a file's
place is always derived from its bucket and path: its own file, or its hashed file when another name
takes that place. The recorded path only says which of the two holds the file, or names a file an
older mapping left, to clean up. Every schema change after 0.1.0, version 2 included, is a new
version with a migration that keeps `mutation_cache`'s rows.

Every payload, overlay and stored filter is read and written with one `Json` instance,
`EngineJson`, so the serializer cache is shared and the settings cannot drift between call sites.
It ignores unknown keys and coerces no values, since coercion would change what the overlay
decodes.

## Decisions

The decisions that shaped the API and the engine, with the date each was settled and its reason.

| Date | Decision | Why |
| --- | --- | --- |
| 2026-09-28 | A supabase-kt plugin with a builder that mirrors supabase-kt's: `supabase.from` becomes `supabase.offline.from`. | supabase-kt's builder is final, its verbs are inline and its request executor cannot be replaced, so nothing can make the existing call sites offline-aware; a new receiver is the drop-in that stays on public API. |
| 2026-09-28 | Writes return `MutationOutcome`. | A queued write has no server response, and pretending otherwise hid failures. |
| 2026-09-28 | Every `QueueIfOffline` write is saved to the queue first, then sent if it is at the head. | It closes two ordering defects at once (an online write overtaking a queued one it depends on, and an older write that timed out replaying over a newer one) and keeps `Applied` with the server's row when nothing waits. |
| 2026-09-28 | The queue is per identity, with an owner recorded for each write. | One account's writes must never be sent under another's session, and a single owner for the whole queue made signed-out writes unsendable. |
| 2026-09-28 | A failure that may pass, a server error included, stops the whole pass. | Skipping a failing write would send the writes behind it out of order; discarding it is the app's decision. |
| 2026-09-28 | The immediate refusal throws: a write sent at once that the server refuses throws supabase-kt's error and is not kept. | An online caller keeps the synchronous error it always had from supabase-kt. |
| 2026-10-27 | A Storage upload made with a `MutationStrategy` is a row of the existing mutation queue, its bytes in a file of `storage-uploads/` written before the row; it is listed apart (`PendingUpload`, `RejectedUpload`) and counted with the writes. | One autoincrement id then orders rows and files, and the head of line, the owner, the send record, discard, retry, the rejected list and the clear hold for it unchanged; a table of its own would need a sequence shared with the queue and a merge in every ordering query. `MutationOperation` is closed, so an upload cannot be a `PendingMutation`. After a lost answer the upload is sent again, and a refusal of that send counts as stored only when the object at the path is verifiably its bytes (size, then the ETag's MD5 or the downloaded bytes). Any object at the path was taken as stored at first, so another device's object hid a refused upload, which the device then cached its own bytes over. |
| 2026-09-28 | PostgREST's `503` and `520` keep the write queued. | A `503` means the database could not be reached, so the write never ran; the send record decides how it replays if it did. |
| 2026-09-28 | A replayed INSERT ignores duplicates only when an earlier send may have reached the server. | Ignoring duplicates on every replay swallowed a genuine duplicate id and lost the user's row. |
| 2026-09-28 | A dry run is never queued. | The queue does not keep the header that makes a write a dry run, so a queued one would replay as a real write. |
| 2026-09-28 | Automatic replay is on by default. | The offline libraries an app's developer is likely to know all send by themselves. |
| 2026-09-28 | Rejected writes are a persisted list, not an event stream. | An event is lost whenever nothing listens, which is when rejections happen. |
| 2026-09-28 | A built-in connectivity monitor, with the app's own flow as an override; a hint, never a gate (2026-10-02). | Without one, the Kotlin library and the Swift package would behave differently out of the box; as a gate, a wrong monitor strands writes, while as a hint it costs one failed attempt. |
| 2026-09-28 | A second client on an open database throws. | Two clients on one database can send the same write twice. |
| 2026-09-28 | The Kotlin artifact runs on the bundled SQLite for 0.1.0. | Every install then runs one SQLite version; the Swift package, whose users have no database to migrate, is to use the system one. |
| 2026-09-28 | Clearing local data rewrites the database and empties its write-ahead log, so the deleted rows cannot be read from the files; best effort, finished in the background and at close when an open read holds the log (2026-10-04). | After a clear, the previous user's rows could still be read from the write-ahead log. Waiting out the read held every send for up to a minute, and failing the clear would leave a sign-out nothing it could do. |
| 2026-09-28 | Nothing internal is visible to a consumer. | Only what is documented is API: internal code lives in internal packages, and a check in CI enforces it. |
| 2026-09-28 | One tested supabase-kt minor per release, with a weekly canary (2026-09-30) and a warning at install (2026-10-02). | The artifact compiles supabase-kt's inline functions into itself, implements its `BucketApi` by delegation and names each of its filter operators, so a range of minors cannot be promised. |
| 2026-10-04 | supabase-kt 3.6.0 now; the first release that carries both Realtime fixes when it lands. Ktor and kotlinx.coroutines are held at the versions 3.6.0 was released with. | supabase-kt 3.7.0 and 3.8.0 carry an uncaught Realtime heartbeat crash and a protocol-V2 leave defect, and the library's pin sets an app's Realtime with the rest. The 3.8-only tests build only while the pin is 3.8 or later, so the weekly canary still runs them and the move costs a version and one Gradle condition. |
| 2026-10-13 | Realtime from the configuration: the plugin owns one channel for the tables `realtime { }` names, reads them again on every join, and keeps `applyServerRecord` and `applyServerDelete` for a channel of the app's own; `realtime-kt` is a dependency of the library. | Every app that wanted Realtime wired the same channel, pause and re-read by hand, and the iOS sample needed supabase-swift's Realtime beside the core for it. Replaying what a dropped channel missed is not possible with Realtime, so the re-read on join is the cost of correctness. |
| 2026-09-28 | Before 1.0, a patch changes nothing in the contract; a supabase-kt minor or a schema version is a minor release. | No change should alter what a version promises without anyone noticing. |
| 2026-09-29 | The cache belongs to one identity at a time. | A signed-out empty answer was served to the next user to sign in, and one user's cached rows and files could be read by the next. |
| 2026-09-29 | A read the cache answers never touches the network. | Built through the app's own plugin, each cached read offline with an expired token asked for a token refresh. |
| 2026-09-29 | Stale means "refresh when you can". | A stale cached list that threw offline was worse than serving it. |
| 2026-09-29 | A write to another schema is sent directly, never queued. | The queue replays to the default schema only, and refusing such a write even online was harsher than needed. |
| 2026-09-30 | One Room schema: 0.1.0 ships version 1 only. | No published build wrote an earlier shape, and keeping one frozen was pushing the queue's records into reserved rows. |
| 2026-09-30 | `NumericDeltaColumn` removed. A queued write replays exactly what was sent, and a value several devices change concurrently is computed on the server. | A lost response after an applied replay doubles a delta, which the client cannot prevent; an update body cannot say whether a number is absolute or relative; and its serial form made a public class a stored format. |
| 2026-10-01 | No deprecated public API at launch. | Deprecated names in a first release confuse every first reader; each old name is deleted where it is replaced. |
| 2026-10-01 | Experimental API is marked at error level and kept out of the API records. | An opt-in that cannot be ignored, for API that may change in a minor release without a changelog line. |
| 2026-10-01 | Logging through supabase-kt. | One logging configuration, the client's, not a second system beside it. |
| 2026-10-01 | The close window: through `supabase.close()`, a call may still be sent, or ends as offline or with the closed error, never with a cancellation. | supabase-kt closes its HTTP client before its plugins; closing that window would need a request plugin installed for it alone. |
| 2026-10-02 | Live collections complete at close; a flow collected after it fails. | A screen torn down with the client sees its flow end, not an error. |
| 2026-10-02 | `autoSync` is read once, when the client opens. | The two triggers it governs must follow one value; one read live and one read at open disagreed. |
| 2026-10-02 | The network switch is not kept across restarts. | It follows the rule of the offline libraries an app's developer is likely to know: a new client starts with access on. |
| 2026-10-29 | `SyncStatus.lastSyncedAt` is kept on the device, in a reserved row beside the cache owner's, with whose queue it was; the network and Realtime switches still are not. | The Sync tab said "never synced" on every cold start while the device held the answer, and both samples had nowhere to get it. One row in the one database keeps the on-device contract as it is, and recording whose it was lets a change of user take it back, so one user's time never shows for the next. The switches stay in memory by the 2026-10-02 decision: a kept switch would hold a client offline, or off Realtime, across launches without the app asking. |
| 2026-10-02 | The exceptions, like every value type, have no public constructor; tests build them with the testing artifact's factories. | The library can then change them without breaking a caller. |
| 2026-10-22 | The closed error has a type of its own, `OfflineClientClosedException`, an `IllegalStateException` with the message it always had, not an `OfflineException`. | The engine told it apart by its message, an app could only match the message, and the Swift bridge took any `IllegalStateException` met while closing for it, so an unrelated one read as a closed client. Keeping the supertype and the message keeps every existing `catch` and match working. |
| 2026-10-04 | `syncPendingMutations(table)` keeps the order across tables: it stops at a write with an earlier write of the user queued in another table, and reports what it held back. | The order is the library's first promise, and an app syncing one table expects the rows its writes depend on to go first. |
| 2026-10-04 | `SyncStatus.lastSyncError` is a `SyncFailedException?`. | It only ever held one; an app reads the server's status and code without a cast, and narrowing it after a release would break binaries. |
| 2026-10-04 | `syncStatus` follows the queue from the moment the client opens. | Read first at start, it said nothing was waiting while writes were queued. Its cost is a count of the queue after each change, conflated: measured on the Android host, a write queued offline at a depth of 1,000 went from about 0.4 to 0.7–0.9 ms of CPU, its wall time from 134–160 to 180–196 µs; online writes and drains are within the noise in wall time. |
| 2026-10-04 | A reconnection or a settled session cuts the replay backoff short; while the monitor says offline, the library makes one failed attempt per offline period and grows no wait; a server's `Retry-After` stays a floor. | A reconnection's pass waited out up to a minute of backoff that passes made while offline had built. |
| 2026-10-04 | A client without Auth, with `autoSync` on, sends what an earlier run left queued when it opens. | No other trigger fires for it: its session is settled from the start. |
| 2026-10-04 | A write that asked for a rollback and was committed is reported with one warning per client. | Hosted projects ignore `tx=rollback`, so an app's dry run changed data, and nothing said so. |
| 2026-10-04 | Two top-level filters on one column are refused, before anything is sent or queued. | supabase-kt sends only the first: a widened read is a wrong list, and a widened queued delete is data loss replayed out of sight. Rewriting them into one `and` group was rejected: it changes the request away from supabase-kt's own, and becomes wrong the day supabase-kt sends every value. |
| 2026-10-04 | On iOS the data lives in `Library/Application Support`; a database found in `Documents` moves there. | `Documents` is the user's own files: with file sharing on, the Files app shows the queue of unsent writes, and the user can delete it. |
| 2026-10-04 | The testing artifact's published metadata pins the library to its own version. | It calls into the library outside the API records; a mismatch should fail resolution, not a test with a missing method. |
| 2026-10-04 | The platform file helpers extend `OfflineBucketApi` and return non-null. | On the offline bucket they needed a `!!`, and on supabase-kt's own they compiled and silently returned `null`. |
| 2026-10-18 | Conflicts are detected on replay, per table, when the app names a version column, and settled by the app's resolver or the defaults; what is not settled is parked on a conflicted list. | A replay after a lost answer, or after another device's edit, overwrote that edit out of sight. A precondition on a column the server's trigger moves is the one check PostgREST evaluates atomically; the per-column classification keeps a change to other columns from reading as a conflict, and the defaults keep the last write winning column by column, so an app that sets nothing loses nothing it had. |
| 2026-10-05 | A pattern list the server would read as another list (empty, or a pattern that is empty, `NULL`, edged with white space or holding a brace) is refused, before anything is sent or queued. | supabase-kt quotes a pattern only when it holds one of `,.:()`, and `LIKE ALL` over no pattern matches every row, so a queued delete with `likeAll(column, listOf(""))` reached every row the user's policies admit. As with two filters on one column, the request is refused rather than rewritten, so it stays supabase-kt's own; a test pins what supabase-kt sends, so the canary shows the day it quotes these. |
| 2026-10-22 | An `in` element, or a value inside an `or` or `and` group, holding `"` or `\` and none of `,.:()` is refused, before anything is sent or queued; `RealtimeFilter` refuses `in` without a non-empty list and another operator with a collection. | supabase-kt escapes such a value but quotes it only beside one of `,.:()`, and PostgREST reads an unquoted element or group value with its escapes, so `isIn("title", listOf("Say \"hi\""))` matched nothing while the overlay, which strips the escapes, showed the row until the next refresh, and a queued delete with such a group changed nothing out of sight. As with the other misread filters, the request is refused rather than rewritten; a test pins what supabase-kt sends. A Realtime `in` with one value, or `eq` with a list, was sent as `owner=in.<id>` or `id=eq.[1]`, which the server refuses, so the channel stalled and retried forever. |
| 2026-10-22 | A write sent at once stays queued on every answer that says the request did not finish (`408`, `429`, `502`, `503`, `504`, `520`, `522`, `524`) and on a `401` for a token PostgREST holds expired or cannot read (`PGRST301`, `PGRST303`); one list serves the head send and replay. | The head threw on answers a replay keeps queued: a `504` after the database committed led a caller's retry to duplicate a write that landed, a `429` dropped a write that never ran, and a device clock behind the server's lost writes to a `401`. A `500` from the database is still thrown, since sending the write again gets the same answer. |
| 2026-10-22 | `single()`, and `maybeSingle()` on supabase-kt 3.8, are cached as their list, one row long, under the list read's key, through the guards a list response passes, and answered offline when that list holds exactly one row, unwrapped, with the queued writes laid over it. | The most common detail-screen read had nothing offline. Only `Accept` tells it from the list read of the same query, so that list, one row long, is its answer in the one shape the cache holds: every list read, patch, Realtime change and overlay already handles it, and the list read is served the list it asked for, where the object stored as it came was served in the list's place (2026-09-30). No row or several answer nothing, as the server would. `maybeSingle()` sends what `single()` sends and answers no row and several rows alike with a blank body, so its blank is not stored, and offline it cannot answer no row with `null`. Online the server's object is returned as it came, so a queued write shows only when the cache answers. |
| 2026-10-22 | A Realtime channel for each named table, with a status of its own (`realtimeTableStatus`) beside the summed `realtimeStatus`; a leave sends the leave supabase-kt 3.6.0 skips for a channel not joined, and closes a socket that holds only the library's channels when supabase-kt's own rejoin has stopped its read loop. | One binding the server refused, such as a filter on a renamed column, ended the one shared channel, so every named table lost Realtime and was read again at each retry. supabase-kt reports a refused binding as an error on the channel and names no binding, so quarantining the refused one would mean probing subsets; a channel per table costs a join message per table and nothing more in reads. |
| 2026-11-08 | supabase-kt 3.9.0, with Ktor 3.6.0, kotlinx.coroutines 1.11.0 and okio 3.18.2 held to it. The rules it made unnecessary go: two top-level filters on one column are sent, captured and replayed; a pattern list is refused only when empty; object names with `%`, `?` or `#` are cached. An `in` element or group value with a quote or a backslash is still refused. A channel's feed ends on a refused binding's system message, the socket close that freed supabase-kt's stuck rejoin goes, and the library closes the socket itself when network access goes off with nothing else on it. | 3.9.0 is the first release with both Realtime fixes the 2026-10-04 pin waited for (supabase-community/supabase-kt#1395 and #1402). It sends every value of a parameter, quotes a pattern or array element as Postgres reads it and percent-encodes object names, so those refusals guarded nothing; keeping the first-value capture while both values are sent would have replayed queued writes broader than written. On 3.9 a refused binding leaves the channel joined and is only logged, so without the watch a table would read `Subscribed` and receive nothing, and an empty socket lingers for `disconnectOnEmptyChannelsAfter`, which would break the promise that nothing is sent while access is off. The cache keys of the queries whose quoting changed change once; normalizing keys was rejected, since it would re-implement supabase-kt's quoting for good. |

| 2026-12-30 | A send that failed for a reason that may pass is tried again on a timer, with `autoSync`; replaces "retry the queue on a timer" among what is not done (2026-09-28). | On a connection that stays up and drops one request, nothing asked for another pass: the write waited until the person did something else, and a `QueueFirst` write's caller had been told it would go by itself. The wait is the one a pass asked for already kept, no timer runs with nothing queued, and none while the monitor says offline. |
| 2026-12-30 | A web page with an error status, and a redirect, are no answer; a full rejected or conflicted list holds the queue rather than drop an entry. | A filter's `403` page rejected a queue of 130 writes, and the list kept 100 of them. A firewall that refuses one write for good now holds the queue, which the app can see and discard; the other way the writes were gone. |
| 2026-12-30 | A write that needs one that was set aside joins it on the rejected list, and a retried set-aside write is parked, never put to the resolver, when its row changed. | Sent meanwhile, a later edit was replaced by the older write on its retry, by the default `KeepLocal` too, and an update of a row whose insert was set aside changed nothing and read as applied. |

### What it deliberately does not do

| Settled | Not done | Why |
| --- | --- | --- |
| 2026-09-30 | Join rows across queries. | A row joins a cached list only when it starts matching and another list read with the same select list holds it; a row a list held before is outside its window, not missing. An embedded table's rows come only from the server. |
| 2026-10-04 | Answer a read never fetched from another cached query's rows, such as one row by its key from a cached list. | A serving path of its own, with its own rules (the same select list, the key compared as the overlay compares it, and a row missing from a list meaning nothing known, since the list may hold a window); it can be added later without a break. Read the row from the list instead. |
| 2026-09-30 | Evaluate conditions beyond `eq`, `neq`, `in` and `is`. | Each needs Postgres's collation and type rules to be right; unknown is always safe. |
| 2026-09-30 | Cache counts and the other shapes. | Stored over the list with the same filters, they were served in its place. `single()` is cached as that list, one row long (2026-10-22). |
| 2026-10-18 | Check an upsert, a write sent at once, or a write that pins no single cached row for conflicts. | PostgREST has no precondition for an upsert; a write sent at once is the caller's own request, sent while nothing waits ahead of it; and a base needs one row the device saw. Those keep the last write wins, and a value several writers change still belongs in a server-side computation. |
| 2026-10-13 | Catch up with what a Realtime channel missed by replaying it. | Realtime replays nothing, so the plugin reads the named tables again on every join instead; a channel the app wires itself reads again on its own terms. |

The cache also does not follow the server's cascades and triggers. A write patches only its own
table's cached queries, so a cascade or a trigger that changes another table shows when that
table's queries are fetched again; a write that asks for its rows back brings the server's values
for those rows.

## Guarantees and limits

What the library promises, each with the tests that pin it:

| Promise | Pinned by |
| --- | --- |
| A user's queued writes are sent in the order they were made, across tables, and none overtakes an earlier one of the same user, in any pass: a pass for one table stops at a write with an earlier one queued in another table. `OnlineOnly` writes, writes the queue cannot hold, `rpc` and Storage writes are never queued, so they go around the queue, but for an upload made with `QueueIfOffline`, which is sent where its id falls. | `WriteAheadOrderTest`, `MutationQueueReplayOrderTest`, `OnlineWriteJoinsQueueTest`, `HeadSendTest`, `SyncReportTest`, `QueuedUploadTest` |
| With Auth installed, a queued write is sent with its owner's token or not at all. A PostgREST configured with its own `jwtToken` is not checked. | `ReplayTokenBindingTest`, `ReplayOwnerCheckTest`, `PerIdentityQueueTest` |
| No write leaves the queue silently. It leaves when the server accepts it; when the server refuses it for good on replay, or its schema-cache refusals reach the bound (it goes to the rejected list, and stays queued while that is full); when, with `setAsideFailingWrites`, it keeps failing by its own fault, with the writes that wait for it, those made later included (the rejected list, `setAsideWith` set); when the library can no longer replay it exactly as it was made (the rejected list too); when, sent at once, it fails with a status that does not keep it queued, a refusal or a `500` from the database among them (the error is thrown to its caller); when a conflict is settled with `KeepServer` (counted in `conflictsKeptServerCount`) or parked (the conflicted list); or when the app discards it or clears local data. A failure that may pass leaves it queued. | `MutationQueueTransientFailureTest`, `SchemaCacheMissTest`, `HeadSendTest`, `DiscardPendingMutationTest`, `RejectedMutationListTest`, `GuardedReplayOutcomesTest`, `ConflictedListTest`, `SetAsideFailingWritesTest`, `RetriedSetAsideWriteTest`, `WebPageRefusalTest`, `FailedSendIsTriedAgainTest`, `UnknownOperationRowAndroidTest`, `UnknownOperationRowIosTest` |
| On a table whose configured key matches a unique key on the server, a keyed INSERT whose send may have reached the server is never inserted twice. | `MutationQueueIdempotentReplayTest`, `UnconfirmedSendProofTest`, `UndeliveredRequestsAndroidTest`, `UndeliveredRequestsIosTest` |
| Answering a read from the cache sends no request. | `CachedReadsSendNothingTest` |
| The time the queue was last emptied is kept across clients for the identity whose queue it was, and never shown for another. | `SyncStatusTest`, `SyncStatusTrackerTest`, `CacheOwnershipTest` |
| On a table with a version column, a queued UPDATE or DELETE that pins one cached row is applied only while the server's row has the version the device saw; a row that moved is never overwritten without the resolver or the defaults deciding, and the device's own earlier writes never read as a conflict. | `MutationBaseCaptureTest`, `GuardedReplayRequestTest`, `GuardedReplayOutcomesTest`, `BaseForwardingTest`, `ConflictPolicyTest`, `ConflictResolverTest` |
| A read, an update or a delete with two top-level filters on one column sends both; a cached query admits a local row only when it meets both, and a queued write captures and replays both. | `SameColumnFiltersTest`, `SameColumnConditionsTest`, `UpstreamRepeatedParameterTest` |
| A read, an update or a delete with an empty pattern list is refused before anything is sent or queued, at the top level and in a group, online and offline; every other pattern list is sent as supabase-kt quotes it. | `PatternListsTest`, `UpstreamPatternListTest` |
| A read, an update or a delete with an `in` element, or a comparison value inside an `or` or `and` group, holding `"` or `\` and none of `,.:()` is refused before anything is sent or queued, at the top level and in a group, online and offline; a value beside one of `,.:()`, a top-level comparison, a pattern list and a text search query are sent as before. A write queued with such an `in` element by an earlier release is moved to the rejected list when it comes up for sending. | `EscapedValuesTest`, `UpstreamInListEscapingTest`, `RejectedMutationListTest`, `IsDistinctEscapedValueTest` |
| A `RealtimeFilter` is made only with a shape the server evaluates: a non-empty list for `in`, one value for another operator. | `RealtimeConfigTest`, `UpstreamRealtimeFilterTest` |
| Each emission of a live read is one view of the cache, the queue and its refresh: no write shows both patched into the cache and still queued, a replayed write never drops out of a list that holds it, and `Idle` comes with the rows its refresh fetched. | `LiveReadConsistencyTest`, `LiveReadSourceOrderTest`, `LiveReadConsistencyAndroidTest`, `LiveReadConsistencyIosTest` |
| No error answer from Storage is cached as a file. | `ChannelDownloadStatusTest`, `DownloadToFileStatusAndroidTest` |
| A 304 answers a download only from the copy its request asked about, while that copy is still cached under the `ETag` asked about, whole on disk, and was not dropped since the download started; a request for part of an object, or carrying a condition of the caller's, by its options or a header set on the bucket, asks about no copy. | `StorageETagRevalidationTest`, `FileCacheConfirmCopyTest` |
| A progress callback runs in its caller's coroutine, one call at a time and never after the call returns, and is handed the last progress before it does; a call that joins a shared download late starts from where it stands, and a download no call watches publishes no progress. | `StorageDownloadProgressTest` |
| No eviction pass takes a copy of an object pinned before the pass removes a file, across restarts; only an unpin, the object's eviction or delete, a clear and a change of owner remove the pin. | `StoragePinnedFileTest`, `PersistedNamesTest` |
| A response whose request started before a write of the device's own changed the cache, before a clear, or before a change of owner never lands in the cache; one that started before a server change lands only with that change laid over it, and as fresh only when that is exact. | `StaleRefreshWatermarkTest`, `ServerChangesOverAnswersTest`, `CacheOwnershipTest`, `ClearLocalDataDuringWritesTest`, `StorageClearDuringDownloadTest` |
| With Auth, one user's cached rows and files are never served to another. | `CacheBelongsToOneIdentityTest`, `CacheOwnershipTest` |
| Only a JSON array of rows is written to the query cache: a `2xx` answer of another shape or media type is refused, a `NetworkFirst` or `CacheFirst` read with the query cached within its `maxAge` is served the cached rows, and a reactive read's refresh asks again, `Stalled` by that cause after its fast retries. | `EmptyResponseGuardTest`, `NonRowListRefreshTest` |
| Two different queries never share one cache key, and a list's shape record never outlives its payload or passes for another format's. | `CacheKeyTest`, `CacheKeyFixtureTest`, `QueryShapeRecordsTest`, `PatchAfterEvictionTest`, `ClearLocalDataDuringReadTest` |
| After `clearLocalData()`, the deleted rows cannot be read back from the database's files once no open read holds its write-ahead log: when the clear returns if none does within a second, otherwise within a few seconds of the read ending while the client is open, or at `close()`. The clear never waits longer, and never fails for it. | `ClearLocalDataAndroidTest`, `ClearLocalDataIosTest`, `DatabaseScrubTest` |
| Within one process, one database is open in one client at a time. | `OfflinePluginAndroidTest`, `OfflinePluginIosTest`, `IosClientLifecycleTest` |
| `close()` returns within 10 seconds of real time and never throws, a clear that has begun completes, and a write whose answer arrives during it is applied and never sent again. A caller canceled while it runs gets its own cancellation. | `SupabaseOfflineClientCloseTest`, `PluginCloseTest`, `PluginCloseRaceAndroidTest`, `PluginCloseRaceIosTest`, `ClientCloseRaceAndroidTest`, `ClientCloseRaceIosTest`, `MutationQueueAcrossCloseTest` |
| A failure in the library's background work never crashes the process, and one failed read of the database never turns an automatic trigger or the status off, nor fails a write the server answered. | `BackgroundFailureContainmentTest`, `QueueCheckFailureTest`, `SyncStatusTest` |
| The library writes nothing to the console itself; its messages go only where supabase-kt's logging sends them. | `scripts/check-no-console.py`, in CI |
| Logs at `INFO` and above carry no rows, filter values, server messages or object paths. | `LogPrivacyTest`, `OfflineMutationQueueDecisionTest`, `OfflineBucketApiDownloadTest` |

What it does not do yet, or does only so far:

| Limit | Planned |
| --- | --- |
| Rejected entries dropped from a full list are not reported anywhere public: an app lets its user dismiss or retry each entry, so the list stays short. | Not yet; a count is additive later |
| Nothing fires when the app comes to the foreground: a resume starts a pass only when Auth refreshes the session on it, and a reconnect starts one through the network trigger. An app calls `syncPendingMutations()` as it comes to the foreground. | Not yet; a trigger is additive later |
| Each request is cached on its own: offline, a read never answered online has nothing, even when another cached read of the table holds its rows. Read a detail from the list a screen already reads. | Not yet; additive later |
| A second top-level `or` group replaces the first, as supabase-kt builds it, and nothing refuses it: only the last group is sent. Put those conditions in one group. | No change planned |
| On a hosted project a dry run commits, unless the project lets a request choose the rollback. | No change planned |
| An upload made without a `MutationStrategy` does not seed the file cache, so a file uploaded that way just before going offline is not available offline: the bytes are the caller's. One made with a strategy does, once Storage has it, and answers its queued copy until then. | Done for `upload(path, data, mutationStrategy)`; resumable uploads and the other writes are not queued |
| An INSERT whose key the server makes is inserted twice when its response is lost and it replays, and shows twice in a read of its table answered while it is on the wire and, unless the INSERT asks for its rows back (`select()`), in that query's cached rows, across restarts, until they are fetched again. Give rows their ids on the device. | No change planned |
| A replayed UPSERT, and an UPDATE or DELETE of a table without a version column (or one that pins no single cached row), overwrites a change another writer made between the lost response and the replay. A guarded UPDATE or DELETE does not: the change is found and settled. | No change planned |
| A queued UPDATE or DELETE whose filter the engine cannot evaluate changes nothing on screen until it is sent and the list fetched again. | No change planned |
| A queued row is appended past a list's order and limit, on every page it matches. | 0.2.0 |
| A JSON `null` reads as SQL `NULL` for `is`, which is wrong for a `jsonb` column holding the JSON value `null`. | No change planned |
| A list that also asks for a count is never cached, so a paginated screen with a total has no offline data. | No change planned |
| Once a table has 1,000 newer replayed writes, a list cached before them and never fetched again stops showing the oldest, and a replayed DELETE's row reappears in it until the list is fetched. | No change planned |
| Offline with a signed-in session whose token has expired, a `NetworkFirst` read throws `TokenExpiredException` instead of serving the cache. | Open: a decision, then 0.2.0 |
| A `NetworkFirst` read against a server that answers `503` for good waits out supabase-kt's retries and throws, with no fallback to the cache, since a `503` is not a connectivity failure. | Open: a decision |
| On iOS, a request that fails as the network path drops can read as never sent, and its replay may be refused as a duplicate of itself: a false rejection, never a loss. | No change planned |
| On Android, Auto Backup includes the database and the file cache unless the app excludes them; `Offline`'s documentation gives the rules. | 0.2.0 moves the data out of backup scope, with a migration |

## What the compatibility checks pin

Each artifact commits three records of its public surface under `api/`: the Android target's JVM
signatures (`api/android/<module>.api`), both iOS targets' Kotlin signatures with the klib's name
and which types are sealed (`api/<module>.klib.api`), and every public function and constructor with
its parameter names in order (`api/<module>.signatures`), since a Kotlin caller passes arguments by
name and neither ABI record shows them. `check` fails on a stale ABI record, and a script fails on a
stale signatures record and on a public `suspend` function that overrides nothing and lacks
`@Throws(Throwable::class)`.
Declarations under `@OfflineInternal` or `@OfflineExperimental` stay out of all three, and a check
ties that list of markers to the sources, so nothing else can be hidden from the records.

A classifier rates every pull request from committed files alone: none, patch, additive or breaking,
flagged `format` for stored data and `dependency` for an upstream pin or a toolchain floor. A
removed or changed record line is breaking; a new member of `Offline` or `OfflineBucketApi` is
additive, because only the library implements them; a new case of `ReadStrategy`,
`FlowReadStrategy`, `MutationStrategy` or `ResponseTrust` is additive, because the policy lists them
as types a caller passes in (though `Offline.Config.responseTrust` can be read back), and a new case
of any other sealed or enum type is breaking. A new supabase-kt minor or major, a new minor or major
of Ktor, okio, kotlinx.coroutines or kotlinx.serialization (held with supabase-kt, and reaching an
app at the versions this build names), a new Kotlin tooling release, and a raised minimum Android
version or compile SDK are flagged as dependencies. On the records it errs toward breaking when it
cannot tell; a catalog entry it watches that is renamed or removed, though, rates nothing, so a
reviewer checks those. A pull request needs a changelog line under the heading its rating needs
(before the first tag, any new line under `Unreleased` does), and the release workflow refuses a
version number too small for everything since the last tag. See [Compatibility](compatibility.md).

The stored data is pinned apart from the records. Once a version is tagged, editing an exported Room
schema is an error that nothing can override; before that it rates `format`, as a new schema version
does. The schema's identity hash, `d82a2435c50b4595368573f8728a370b`, is pinned by a continuity test
and by a fixture of the database a 0.1.0 install holds. Eighteen pinned files (fifteen test classes
and three fixtures) hold the persisted names and reserved
rows, the stored mutation formats and their replay on each SQLite driver, the object-name encoding
and file layout of the file cache, and where the database and the files live on both platforms, the
earlier iOS place they move from included; a change to any of them rates `format`. What no record
shows (a changed default, documented behavior, the body of an inline function, a new opt-in
requirement) is a reviewer's to catch.
