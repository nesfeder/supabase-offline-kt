// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
@file:OptIn(ExperimentalAtomicApi::class)

package io.github.nesfeder.supabase.offline.internal.postgrest

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.postgrest.result.PostgrestResult
import io.github.nesfeder.supabase.offline.UnrecognizedResponseException
import io.github.nesfeder.supabase.offline.internal.cache.isJsonArrayPayload
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.http.BadContentTypeFormatException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.util.AttributeKey
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/*
 * Tells PostgREST's own success from another's. A captive portal's sign-in page or a filter's block
 * page answers a write `200`, and supabase-kt takes any `200` for the server's. PostgREST answers in
 * the media type the request accepts, and supabase-kt always names one (`application/json` unless
 * the caller asks for another), so an answer in a type nobody asked for is not PostgREST's.
 */

/**
 * Sends a write of table rows with [send], and refuses a success that is not PostgREST's: anything
 * but rows as a JSON array, an empty body, or a type the request asked for. Needs the client to
 * record what each request asks for ([installAcceptedTypesCheck]).
 *
 * @throws UnrecognizedResponseException when something other than PostgREST answered.
 */
internal suspend fun sendingRows(send: suspend () -> PostgrestResult): PostgrestResult =
    sendingChecked(send, PostgrestResult::answersRowWrite)

/** [sendingRows] for a function call, which may answer with any JSON value. */
internal suspend fun sendingCall(send: suspend () -> PostgrestResult): PostgrestResult =
    sendingChecked(send, PostgrestResult::answersCall)

private suspend fun sendingChecked(
    send: suspend () -> PostgrestResult,
    isTheServers: PostgrestResult.(accepted: List<ContentType>) -> Boolean,
): PostgrestResult {
    val sent = AcceptedTypes()
    val result =
        try {
            withContext(sent) { send() }
        } catch (malformed: BadContentTypeFormatException) {
            // Thrown as an answer's body is read; a request with such a type was never sent
            throw if (sent.wasAnswered) notTheServersAnswer(null) else malformed
        }
    if (!result.isTheServers(sent.accepted)) throw notTheServersAnswer(result.contentType)
    return result
}

/** Carried in a request's coroutine, it records the media types the request accepts, as sent. */
private class AcceptedTypes : AbstractCoroutineContextElement(AcceptedTypesKey) {
    private val types = AtomicReference<List<ContentType>?>(null)

    /** The types the request accepts; empty when none was sent. */
    val accepted: List<ContentType>
        get() = types.load().orEmpty()

    /** Whether the request was sent and answered. */
    val wasAnswered: Boolean
        get() = types.load() != null

    /** Records the `Accept` header [values] of an answered request. */
    fun record(values: List<String>) {
        types.store(values.flatMap { it.split(',') }.mapNotNull(::mediaTypeOrNull))
    }
}

/** The key [AcceptedTypes] is found under in a coroutine context. */
private object AcceptedTypesKey : CoroutineContext.Key<AcceptedTypes>

/** Set on a client's HTTP client once the accepted-types check is installed. */
private val AcceptedTypesInstallation =
    AttributeKey<AtomicBoolean>("io.github.nesfeder.supabase.offline.AcceptedTypes")

/**
 * Installs, once per client, an interceptor beside the engine that records what a request sent
 * through [sendingRows] or [sendingCall] accepts. supabase-kt keeps the type `single()` or `csv()`
 * chose to itself, so only the request shows it. No request or answer is changed.
 */
@OptIn(SupabaseInternal::class)
internal fun SupabaseClient.installAcceptedTypesCheck() {
    val client = httpClient.httpClient
    val installation =
        client.attributes.computeIfAbsent(AcceptedTypesInstallation) { AtomicBoolean(false) }
    if (!installation.compareAndSet(expectedValue = false, newValue = true)) return
    client.plugin(HttpSend).intercept { request ->
        val call = execute(request)
        currentCoroutineContext()[AcceptedTypesKey]?.record(
            call.request.headers.getAll(HttpHeaders.Accept).orEmpty()
        )
        call
    }
}

/** Whether [answer] to a read is rows as PostgREST sends them: a JSON array, never blank. */
internal fun isRowArray(answer: PostgrestResult): Boolean {
    val named = answer.contentType
    val isJson = named == null || mediaTypeOrNull(named)?.isJsonFamily() == true
    return isJson && isJsonArrayPayload(answer.data)
}

/** The failure for a success of type [contentType] that is not the server's. */
internal fun notTheServersAnswer(contentType: String?): UnrecognizedResponseException =
    UnrecognizedResponseException(
        contentType?.let(::mediaTypeOrNull)?.withoutParameters()?.toString()
    )

private val PostgrestResult.contentType: String?
    get() = headers[HttpHeaders.ContentType]

/** Whether this success is one PostgREST gives a write of rows that [accepted] these types. */
private fun PostgrestResult.answersRowWrite(accepted: List<ContentType>): Boolean {
    val body = data.trim()
    val named = contentType ?: return body.isEmpty() || body.first() in "[{"
    val type = mediaTypeOrNull(named) ?: return false
    return when {
        // One object under the plain type only where the request asked for one object
        type.match(ContentType.Application.Json) ->
            body.isEmpty() ||
                isJsonArrayPayload(body) ||
                body.first() == '{' && accepted.any { !it.match(ContentType.Application.Json) }
        type.isJsonFamily() -> true
        else -> type.wasAskedFor(accepted)
    }
}

/** Whether this success is one PostgREST gives a call of a function that [accepted] these types. */
private fun PostgrestResult.answersCall(accepted: List<ContentType>): Boolean {
    val named = contentType ?: return !data.trimStart().startsWith('<')
    val type = mediaTypeOrNull(named) ?: return false
    return if (type.isJsonFamily()) !data.trimStart().startsWith('<')
    else type.wasAskedFor(accepted)
}

/**
 * Whether a request that accepts [accepted] asked for an answer of this type, which is not JSON: a
 * page only when it named HTML, since a page is what a portal answers with.
 */
private fun ContentType.wasAskedFor(accepted: List<ContentType>): Boolean =
    if (isPage()) accepted.any { it.isPage() } else accepted.any { !it.isJsonFamily() }

/** Whether this type is a web page's. */
internal fun ContentType.isPage(): Boolean =
    match(ContentType.Text.Html) ||
        contentType == ContentType.Application.TYPE && contentSubtype == "xhtml+xml"

/** Whether this type is `application/json` or a `+json` type. */
internal fun ContentType.isJsonFamily(): Boolean =
    contentType == ContentType.Application.TYPE &&
        (contentSubtype == "json" || contentSubtype.endsWith("+json"))

/** [value] as a media type; `null` when it is malformed. */
internal fun mediaTypeOrNull(value: String): ContentType? =
    try {
        ContentType.parse(value)
    } catch (_: BadContentTypeFormatException) {
        null
    }
