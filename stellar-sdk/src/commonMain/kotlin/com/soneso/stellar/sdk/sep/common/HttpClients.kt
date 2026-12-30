// Copyright 2026 Soneso. All rights reserved.
// Use of this source code is governed by a license that can be
// found in the LICENSE file.

package com.soneso.stellar.sdk.sep.common

import com.soneso.stellar.sdk.horizon.exceptions.ConnectionErrorException
import io.ktor.client.HttpClient

/**
 * Runs [block] with [httpClient], which stays open, or with a client from [createClient],
 * which is closed when [block] ends, also when it fails.
 *
 * @param httpClient The client the app passed in, or null if it passed none
 * @param createClient Creates the client used when [httpClient] is null
 * @param block The requests to run, including the handling of their responses
 * @return The result of [block]
 */
internal suspend fun <T> useHttpClient(
    httpClient: HttpClient?,
    createClient: () -> HttpClient,
    block: suspend (HttpClient) -> T
): T = if (httpClient != null) block(httpClient) else createClient().use { block(it) }

/**
 * Runs [block] and throws a [ConnectionErrorException] in place of a plain [Error].
 *
 * On Kotlin/JS the HTTP engine of Ktor reports a failed connection as an [Error], which a
 * `catch (e: Exception)` misses. Only the class [Error] itself is converted: its subclasses,
 * such as [AssertionError], report other failures. They and every [Exception], cancellation
 * included, are rethrown unchanged.
 *
 * @param block The requests to run
 * @return The result of [block]
 * @throws ConnectionErrorException If [block] throws a plain [Error], which becomes the cause
 */
internal inline fun <T> convertConnectionError(block: () -> T): T =
    try {
        block()
    } catch (e: Throwable) {
        throw if (e::class == Error::class) ConnectionErrorException(e) else e
    }
