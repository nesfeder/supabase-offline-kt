// Copyright (c) 2026 nesfeder
// SPDX-License-Identifier: MIT
@file:OptIn(ExperimentalAtomicApi::class)

package io.github.nesfeder.supabase.offline.internal.storage

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.storage.Storage
import io.github.nesfeder.supabase.offline.UnrecognizedResponseException
import io.github.nesfeder.supabase.offline.internal.postgrest.isPage
import io.github.nesfeder.supabase.offline.internal.postgrest.mediaTypeOrNull
import io.github.nesfeder.supabase.offline.internal.postgrest.notTheServersAnswer
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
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

/** Carried in the coroutine of a Storage write, it records a web page that answered it. */
private class CheckedStorageWrite : AbstractCoroutineContextElement(CheckedStorageWriteKey) {
    private val page = AtomicReference<String?>(null)

    /** The type of the page a success carried; `null` when none did. */
    val pageType: String?
        get() = page.load()

    /** Records a success that was a page of type [contentType]. */
    fun recordPage(contentType: String) {
        page.store(contentType)
    }
}

/** The key [CheckedStorageWrite] is found under in a coroutine context. */
private object CheckedStorageWriteKey : CoroutineContext.Key<CheckedStorageWrite>

/**
 * Runs [write], a write through supabase-kt's Storage plugin, and throws when a web page answered
 * it with a success: Storage answers every write in JSON, and a page is a captive portal's or a
 * filter's. supabase-kt reads no answer of a delete, a move or a copy, and takes it for done; an
 * upload's fails to decode, which reads as no lost connection. Needs the check on the client
 * ([installStorageAnswerCheck]).
 *
 * @throws UnrecognizedResponseException when a page answered.
 */
internal suspend fun <T> refusingPages(write: suspend () -> T): T {
    val checked = CheckedStorageWrite()
    val result =
        try {
            withContext(checked) { write() }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            throw checked.pageType?.let(::notTheServersAnswer) ?: failure
        }
    checked.pageType?.let { type -> throw notTheServersAnswer(type) }
    return result
}

/** Set on a client's HTTP client once the Storage answer check is installed. */
private val StorageAnswerCheckInstallation =
    AttributeKey<AtomicBoolean>("io.github.nesfeder.supabase.offline.StorageAnswerCheck")

/**
 * Installs, once per client with Storage, an interceptor beside the engine that records a success
 * that is a web page on a write made through [refusingPages]. No request or answer is changed.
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
        val contentType = call.response.headers[HttpHeaders.ContentType]
        if (
            contentType != null &&
                call.response.status.isSuccess() &&
                mediaTypeOrNull(contentType)?.isPage() == true
        )
            checked.recordPage(contentType)
        call
    }
}
