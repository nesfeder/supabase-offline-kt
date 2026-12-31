// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
package io.github.nesfeder.supabase.offline.internal

import io.github.jan.supabase.exceptions.RestException
import io.github.jan.supabase.postgrest.exception.PostgrestRestException
import io.github.jan.supabase.storage.StorageRestException
import io.github.nesfeder.supabase.offline.NetworkDisabledException
import io.github.nesfeder.supabase.offline.SyncFailedException
import io.github.nesfeder.supabase.offline.UnrecognizedResponseException
import io.github.nesfeder.supabase.offline.internal.postgrest.isJsonFamily
import io.github.nesfeder.supabase.offline.internal.postgrest.isPage
import io.github.nesfeder.supabase.offline.internal.postgrest.mediaTypeOrNull
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.ResponseException
import io.ktor.client.statement.HttpResponse
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.fromHttpToGmtDate
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException

/**
 * The HTTP status the server answered with, read from this throwable or a cause: a supabase-kt
 * [RestException] (PostgREST's and Storage's errors among them), a Ktor [ResponseException], or a
 * [SyncFailedException]; `null` when none is in the chain, or the answer was not the server's
 * ([isNotTheServers]). The public `httpStatusOrNull` is this one, so
 * [isNetworkOrConnectivityFailure] never calls a failure the network's when the app is told its
 * status.
 */
internal fun Throwable.httpStatusOrNull(): Int? {
    var current: Throwable? = this
    while (current != null) {
        when (current) {
            is RestException ->
                return current.statusCode.takeUnless { current.response.isNotTheServers() }
            is ResponseException ->
                return current.response.status.value.takeUnless {
                    current.response.isNotTheServers()
                }
            is SyncFailedException -> return current.httpStatus
        }
        current = current.cause
    }
    return null
}

/**
 * Whether something on the way answered in the server's place, a captive portal, a content filter
 * or a firewall: a web page with a status that is not a success, or a redirect or a proxy's sign-in
 * (`407`) that is not JSON. PostgREST, Auth, Storage and the gateway in front of them refuse in
 * JSON, in plain text or with no body, never with a page, and redirect no write. A page under one
 * of [MAY_PASS_LATER_STATUSES] is left as the server's: a proxy's page for a server it could not
 * reach, whose status and `Retry-After` say more, and which keeps a write queued as well. So is one
 * under [THIS_REQUEST_STATUSES], whoever sends it.
 */
private fun HttpResponse.isNotTheServers(): Boolean {
    if (status.value in MAY_PASS_LATER_STATUSES || status.value in THIS_REQUEST_STATUSES)
        return false
    val type = headers[HttpHeaders.ContentType]?.let(::mediaTypeOrNull)
    if (status.value in HTTP_REDIRECTS || status.value == HTTP_PROXY_SIGN_IN)
        return type?.isJsonFamily() != true
    return type?.isPage() == true
}

/**
 * The statuses about the size of this one request, its body (`413`) or its URL (`414`): the gateway
 * in front of PostgREST answers them with a page, and the same request meets them every time.
 */
private val THIS_REQUEST_STATUSES: Set<Int> = setOf(413, 414)

/** The status of a proxy that wants its own sign-in, which no server behind it sends. */
private const val HTTP_PROXY_SIGN_IN = 407

/** The statuses of a redirect: the `3xx` but `304`, which answers a request about a cached copy. */
private val HTTP_REDIRECTS: Set<Int> = (300..399).toSet() - 304

/** The PostgREST error code carried by this throwable or a cause, or `null`. */
internal fun Throwable.postgrestCodeOrNull(): String? {
    var current: Throwable? = this
    while (current != null) {
        if (current is PostgrestRestException) return current.code
        current = current.cause
    }
    return null
}

/**
 * Statuses that say a request did not finish, so the same request may pass when sent again: the
 * server stopped waiting for it (`408`), asked the client to slow down (`429`), or PostgREST, or a
 * gateway in front of it, got no usable answer from what serves the request (`502`, `503`, `504`,
 * and Cloudflare's `520`, `522`, `524`). A replay never rejects a write on one, and a write sent at
 * once stays queued on one.
 */
internal val MAY_PASS_LATER_STATUSES: Set<Int> = setOf(408, 429, 502, 503, 504, 520, 522, 524)

/**
 * PostgREST's codes for a request it answered without reaching the database (PGRST000), before its
 * schema cache loaded (PGRST002), or after no pooled connection came free in time (PGRST003). Not
 * PGRST001: the database connection broke during the request, which may have committed.
 */
private val POSTGREST_DID_NOT_RUN_CODES: Set<String> = setOf("PGRST000", "PGRST002", "PGRST003")

/**
 * PostgREST's codes for a table (PGRST205) or column (PGRST204) its schema cache does not know: the
 * statement never ran, and the cache may not have caught up with a migration.
 */
internal val SCHEMA_CACHE_MISS_CODES: Set<String> = setOf("PGRST204", "PGRST205")

/**
 * PostgREST's codes for an access token it refused before running anything: one it could not decode
 * or verify (`PGRST301`), or one whose claims it rejected, an expiry already past by the server's
 * clock among them (`PGRST303`). supabase-kt refreshes by the device's clock, so a device whose
 * clock runs behind the server's sends a token the server holds expired; a later send carries a
 * refreshed one.
 */
private val REFUSED_TOKEN_CODES: Set<String> = setOf("PGRST301", "PGRST303")

/**
 * The SQLSTATE of a write to a database that takes only reads (`read_only_sql_transaction`), as
 * Supabase makes one whose disk is full. PostgREST answers it `405`, for every write of everyone,
 * and takes them again once there is room.
 */
private const val READ_ONLY_DATABASE_SQLSTATE = "25006"

/**
 * Whether this failure is an answer after which the same write may pass when sent again: a status
 * in [MAY_PASS_LATER_STATUSES], a `401` whose PostgREST code is in [REFUSED_TOKEN_CODES], or a
 * database that takes only reads for now ([READ_ONLY_DATABASE_SQLSTATE]). A replay keeps a write
 * queued on each of them, since [isPermanentMutationFailure] is `false` for each; a write sent at
 * once stays queued on one instead of being thrown.
 */
internal fun Throwable.mayPassWhenSentAgain(): Boolean {
    val status = httpStatusOrNull() ?: return false
    if (status in MAY_PASS_LATER_STATUSES) return true
    val code = postgrestCodeOrNull()
    return code == READ_ONLY_DATABASE_SQLSTATE ||
        status == HTTP_UNAUTHORIZED && code in REFUSED_TOKEN_CODES
}

/**
 * Whether this answer says the write did not run: a `429`, whoever sent it, since it turned the
 * request away; a token refused before anything ran ([REFUSED_TOKEN_CODES]); a request PostgREST
 * never gave the database ([POSTGREST_DID_NOT_RUN_CODES], [SCHEMA_CACHE_MISS_CODES]); and a
 * statement the database refused, as one that takes only reads ([READ_ONLY_DATABASE_SQLSTATE]), or
 * failed, which undoes it ([isWritesOwnFault]).
 */
internal fun Throwable.saysWriteDidNotRun(): Boolean {
    val status = httpStatusOrNull()
    val code = postgrestCodeOrNull()
    return status == HTTP_TOO_MANY_REQUESTS ||
        status == HTTP_UNAUTHORIZED && code in REFUSED_TOKEN_CODES ||
        code == READ_ONLY_DATABASE_SQLSTATE ||
        code in POSTGREST_DID_NOT_RUN_CODES ||
        code in SCHEMA_CACHE_MISS_CODES ||
        isWritesOwnFault()
}

private const val HTTP_UNAUTHORIZED = 401

private const val HTTP_TOO_MANY_REQUESTS = 429

/**
 * The SQLSTATE classes that name the server's state rather than the statement: the connection, an
 * invalid transaction, a rollback another transaction caused, resources, an object not ready, the
 * operator (a statement timeout among them) and the system. A database gone read-only never gets
 * here: PostgREST answers it `405` ([READ_ONLY_DATABASE_SQLSTATE]).
 */
private val SERVER_STATE_SQLSTATE_CLASSES: Set<String> =
    setOf("08", "25", "40", "53", "55", "57", "58")

/** SQLSTATEs for damaged data and indexes, which no write is at fault for. */
private val DAMAGED_DATA_SQLSTATES: Set<String> = setOf("XX001", "XX002")

/** The length of a SQLSTATE; PostgREST's own codes (`PGRST…`) are longer. */
private const val SQLSTATE_LENGTH = 5

/**
 * Whether the database itself failed this write for what it is, in an answer that otherwise keeps
 * it queued: a `5xx`, or a `401` for a role that may not write, whose PostgREST error carries a
 * SQLSTATE that does not name the server's state. A gateway's page carries none, and a status in
 * [MAY_PASS_LATER_STATUSES] is never the write's fault.
 */
internal fun Throwable.isWritesOwnFault(): Boolean {
    val status = httpStatusOrNull() ?: return false
    if (status in MAY_PASS_LATER_STATUSES) return false
    if (status !in HTTP_SERVER_ERRORS && status != HTTP_UNAUTHORIZED) return false
    val code = postgrestCodeOrNull() ?: return false
    if (code.length != SQLSTATE_LENGTH) return false
    return code.take(2) !in SERVER_STATE_SQLSTATE_CLASSES && code !in DAMAGED_DATA_SQLSTATES
}

/** The statuses of a failure on the server's side: the `5xx`. */
private val HTTP_SERVER_ERRORS: IntRange = 500..599

/**
 * Returns `true` if this throwable's status marks a **permanent** mutation failure – i.e. one that
 * will not succeed when retried. The replayer asks only after ruling out PostgREST's schema-cache
 * misses (`PGRST204`, `PGRST205`): 4xx answers that pass once the cache reloads. A database that
 * takes only reads for now is not one ([READ_ONLY_DATABASE_SQLSTATE]).
 */
internal fun Throwable.isPermanentMutationFailure(): Boolean {
    val status = httpStatusOrNull() ?: return false
    if (postgrestCodeOrNull() == READ_ONLY_DATABASE_SQLSTATE) return false
    return status.isPermanentMutationFailureStatus()
}

/**
 * Status-code based predicate used by [isPermanentMutationFailure]. Split out so we can unit test
 * the classification logic without having to construct concrete HTTP exception types (which are
 * platform-specific in Ktor/Supabase).
 */
internal fun Int.isPermanentMutationFailureStatus(): Boolean {
    val status = this

    // 401 Unauthorized is transient on the offline-replay path, not permanent: it is routine
    // right after reconnect when the access token expired while offline and replay fires before
    // supabase-kt's auto-refresh completes. Dropping the mutation here would silently lose the
    // user's queued write; instead we keep it and let a later sync retry once the refreshed token
    // is in place.
    if (status == HTTP_UNAUTHORIZED) return false

    // An answer that says the request did not finish (a 408 or a 429 among the 4xx) may pass later:
    // the same list keeps a write sent at once queued, so the two paths cannot disagree on one
    if (status in MAY_PASS_LATER_STATUSES) return false

    // Treat all other 4xx (403 / 404 / 409 / 422, …) as permanent: the request itself is "bad"
    // and will not start succeeding just by retrying. A schema-cache miss is decided before this
    if (status in 400..499) return true

    // 5xx, 1xx, 2xx, 3xx and unknown → assume transient / server side
    return false
}

/**
 * Whether this failure is the network's rather than the server's: a timeout, an [IOException], a
 * [NetworkDisabledException], an [UnrecognizedResponseException] or an error answer that is not the
 * server's ([isNotTheServers]), here or in a cause. A cancellation, or anything carrying a status
 * of the server's, never is. Read fallback, write queueing and replay all decide on it.
 */
internal fun Throwable.isNetworkOrConnectivityFailure(): Boolean {
    // Cancellation is never treated as a network error.
    if (this is CancellationException) return false

    // A failure with an HTTP status is the server's answer, not a transport failure.
    if (httpStatusOrNull() != null) return false

    var current: Throwable? = this
    while (current != null) {
        when (current) {
            is CancellationException -> return false
            // The app turned network access off: offline, as far as reads and writes go
            is NetworkDisabledException -> return true
            // Something on the way answered in the server's place: the server was not reached
            is UnrecognizedResponseException -> return true
            is RestException -> return current.response.isNotTheServers()
            is ResponseException -> return current.response.isNotTheServers()
            is SyncFailedException -> return current.isConnectivityFailure
            is HttpRequestTimeoutException -> return true
            is ConnectTimeoutException -> return true
            is SocketTimeoutException -> return true
            is IOException -> return true
        }

        current = current.cause
    }

    return false
}

/**
 * How long the server asked the client to wait, from a `Retry-After` header on the response this
 * failure, or a cause, carries: a number of seconds, or an HTTP date.
 *
 * @param now the current time, for an HTTP date.
 * @return the wait, never negative; `null` when no response in the chain carries a readable one.
 */
internal fun Throwable.retryAfterOrNull(
    now: () -> Long = { Clock.System.now().toEpochMilliseconds() }
): Duration? {
    var current: Throwable? = this
    while (current != null) {
        val headers: Headers? =
            when (current) {
                is RestException -> current.response.headers
                is ResponseException -> current.response.headers
                else -> null
            }
        headers?.get(HttpHeaders.RetryAfter)?.let { value ->
            return retryAfterValueOrNull(value.trim(), now)
        }
        current = current.cause
    }
    return null
}

/** A `Retry-After` value read as a wait: delta-seconds, or an HTTP date; `null` when unreadable. */
private fun retryAfterValueOrNull(value: String, now: () -> Long): Duration? {
    value.toLongOrNull()?.let { seconds ->
        return seconds.coerceAtLeast(0L).seconds
    }
    val date =
        try {
            value.fromHttpToGmtDate()
        } catch (_: IllegalStateException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
    return (date.timestamp - now()).coerceAtLeast(0L).milliseconds
}

/**
 * The status of the answer this throwable or a cause carries from Storage: a [RestException]'s, or
 * a [ResponseException]'s; `null` when neither is in the chain. supabase-kt's Storage throws a
 * [StorageRestException] for every error answer, and its status is the one Storage's error body
 * names, not the HTTP status line: hosted Storage may answer a refusal with a `400` and its own
 * status in the body, and the body's is the one that says what happened. An answer whose body is
 * not Storage's error carries the HTTP status instead, and one that is not the server's at all
 * ([isNotTheServers]) carries none.
 */
internal fun Throwable.storageStatusOrNull(): Int? {
    var current: Throwable? = this
    while (current != null) {
        when (current) {
            is RestException ->
                return current.statusCode.takeUnless { current.response.isNotTheServers() }
            is ResponseException ->
                return current.response.status.value.takeUnless {
                    current.response.isNotTheServers()
                }
        }
        current = current.cause
    }
    return null
}

/**
 * Whether Storage refused the access token rather than the upload: a `401`, or Storage's own error
 * for a token it could not verify or found expired (`InvalidJWT`, as its error or its code, or `jwt
 * expired`), whatever status carries it. A later send carries a refreshed token, so such an upload
 * stays queued.
 */
internal fun Throwable.isStorageTokenRefusal(): Boolean {
    if (storageStatusOrNull() == HTTP_UNAUTHORIZED) return true
    var current: Throwable? = this
    while (current != null) {
        if (current is RestException) {
            val text = current.error + " " + current.description.orEmpty()
            val code = (current as? StorageRestException)?.code
            return current.error.equals(STORAGE_INVALID_TOKEN_ERROR, ignoreCase = true) ||
                code.equals(STORAGE_INVALID_TOKEN_ERROR, ignoreCase = true) ||
                text.contains(STORAGE_EXPIRED_TOKEN_MESSAGE, ignoreCase = true)
        }
        current = current.cause
    }
    return false
}

/** Storage's error name for a token it could not verify, or whose expiry has passed. */
private const val STORAGE_INVALID_TOKEN_ERROR = "InvalidJWT"

/** What Storage's message says of an expired token. */
private const val STORAGE_EXPIRED_TOKEN_MESSAGE = "jwt expired"

/**
 * Whether a queued upload Storage answered with this failure may pass when sent again: a status in
 * [MAY_PASS_LATER_STATUSES], or a token Storage refused ([isStorageTokenRefusal]). An upload sent
 * at once stays queued on one, as a row write does on its own list.
 */
internal fun Throwable.uploadMayPassWhenSentAgain(): Boolean {
    val status = storageStatusOrNull() ?: return false
    return status in MAY_PASS_LATER_STATUSES || isStorageTokenRefusal()
}

/**
 * Whether this failure is Storage refusing a queued upload for good: a `4xx` that is neither a
 * status that may pass later ([MAY_PASS_LATER_STATUSES]) nor a refused token
 * ([isStorageTokenRefusal]). Any other answer, a `5xx` among them, may pass on a later send.
 */
internal fun Throwable.isStorageRefusal(): Boolean {
    val status = storageStatusOrNull() ?: return false
    if (status !in HTTP_CLIENT_ERRORS || status in MAY_PASS_LATER_STATUSES) return false
    return !isStorageTokenRefusal()
}

/** The statuses of a refusal: the `4xx`. */
private val HTTP_CLIENT_ERRORS: IntRange = 400..499
