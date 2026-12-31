// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
@file:OptIn(ExperimentalAtomicApi::class)

package io.github.nesfeder.supabase.offline.internal.storage

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.storage.Storage
import io.github.nesfeder.supabase.offline.UnrecognizedResponseException
import io.github.nesfeder.supabase.offline.internal.postgrest.isJsonFamily
import io.github.nesfeder.supabase.offline.internal.postgrest.mediaTypeOrNull
import io.github.nesfeder.supabase.offline.internal.postgrest.notTheServersAnswer
import io.ktor.client.call.save
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.util.AttributeKey
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/** Carried in the coroutine of a Storage write, it records a success that was not Storage's. */
private class CheckedStorageWrite : AbstractCoroutineContextElement(CheckedStorageWriteKey) {
    private val recorded = AtomicReference<UnrecognizedResponseException?>(null)

    /** What to throw for a success that was not Storage's; `null` when none was. */
    val failure: UnrecognizedResponseException?
        get() = recorded.load()

    /** Records a success of type [contentType] that was not Storage's. */
    fun recordAnothersAnswer(contentType: String?) {
        recorded.store(notTheServersAnswer(contentType))
    }
}

/** The key [CheckedStorageWrite] is found under in a coroutine context. */
private object CheckedStorageWriteKey : CoroutineContext.Key<CheckedStorageWrite>

/**
 * Runs [write], a write through supabase-kt's Storage plugin, and throws when anything but JSON
 * answered it with a success: Storage answers every write in JSON, and a page is a captive portal's
 * or a filter's. An answer that names no type is read, and is Storage's when it starts as a JSON
 * object or list. supabase-kt reads no answer of a delete, a move or a copy, and takes it for done;
 * an upload's fails to decode, which reads as no lost connection. Needs the check on the client
 * ([installStorageAnswerCheck]).
 *
 * @throws UnrecognizedResponseException when something else than Storage answered.
 */
internal suspend fun <T> refusingPages(write: suspend () -> T): T {
    val checked = CheckedStorageWrite()
    val result =
        try {
            withContext(checked) { write() }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            throw checked.failure ?: failure
        }
    checked.failure?.let { failure -> throw failure }
    return result
}

/** Set on a client's HTTP client once the Storage answer check is installed. */
private val StorageAnswerCheckInstallation =
    AttributeKey<AtomicBoolean>("io.github.nesfeder.supabase.offline.StorageAnswerCheck")

/**
 * Installs, once per client with Storage, an interceptor beside the engine that records a success
 * that is not JSON on a write made through [refusingPages]. No request or answer is changed; one
 * that names no type is read here first and passed on as read.
 */
@OptIn(SupabaseInternal::class)
internal fun SupabaseClient.installStorageAnswerCheck() {
    pluginManager.getPluginOrNull(Storage) ?: return
    val client = httpClient.httpClient
    val installation =
        client.attributes.computeIfAbsent(StorageAnswerCheckInstallation) { AtomicBoolean(false) }
    if (!installation.compareAndSet(expectedValue = false, newValue = true)) return
    client.plugin(HttpSend).intercept { request ->
        val call = execute(request)
        val checked = currentCoroutineContext()[CheckedStorageWriteKey] ?: return@intercept call
        if (!call.response.status.isSuccess()) return@intercept call
        val contentType = call.response.headers[HttpHeaders.ContentType]
        if (contentType != null) {
            if (mediaTypeOrNull(contentType)?.isJsonFamily() != true)
                checked.recordAnothersAnswer(contentType)
            return@intercept call
        }
        val saved = call.save()
        val firstCharacter = saved.response.bodyAsText().trimStart().firstOrNull()
        if (firstCharacter == null || firstCharacter !in "[{") checked.recordAnothersAnswer(null)
        saved
    }
}
