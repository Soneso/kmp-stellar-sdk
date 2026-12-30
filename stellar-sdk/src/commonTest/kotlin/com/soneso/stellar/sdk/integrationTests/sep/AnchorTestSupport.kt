// Copyright 2026 Soneso. All rights reserved.
// Use of this source code is governed by a license that can be
// found in the LICENSE file.

package com.soneso.stellar.sdk.integrationTests.sep

import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.sep.sep10.WebAuth
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.ExperimentalTime

/** The domain of the test anchor of the SDF. */
const val ANCHOR_DOMAIN = "testanchor.stellar.org"

/** The client domain that signs for itself in [signedByClientDomain]. */
const val CLIENT_DOMAIN = "testsigner.stellargate.com"

/** An account that is logged in at the test anchor. Not a data class, whose text would show the token. */
class AnchorLogin(val keyPair: KeyPair, val token: String)

/**
 * Logs a new key pair in at the test anchor with SEP-10. Its account does not exist on the network.
 * The caller closes [httpClient].
 */
suspend fun logInAtAnchor(httpClient: HttpClient): AnchorLogin {
    val keyPair = KeyPair.random()
    val webAuth = WebAuth.fromDomain(ANCHOR_DOMAIN, Network.TESTNET, httpClient)
    return AnchorLogin(keyPair, webAuth.jwtToken(keyPair.getAccountId(), listOf(keyPair)).token)
}

/**
 * Checks the times of a login token, in seconds since the epoch: [issuedAt] lies within five minutes
 * of now and [expiresAt] in the future.
 */
@OptIn(ExperimentalTime::class)
fun assertTokenTimes(issuedAt: Long, expiresAt: Long) {
    val now = Clock.System.now().epochSeconds
    assertTrue(abs(now - issuedAt) <= 5.minutes.inWholeSeconds, "issued at $issuedAt, now $now")
    assertTrue(expiresAt > now, "expires at $expiresAt, now $now")
}

/**
 * Lets the signing service of [CLIENT_DOMAIN] sign [xdr] and returns the signed XDR.
 *
 * Source of the service: https://github.com/Soneso/go-server-signer
 *
 * @param endpoint the path for the kind of login
 * @param field the name of the XDR in the request and in the answer
 */
suspend fun signedByClientDomain(
    httpClient: HttpClient,
    authorization: String,
    endpoint: String,
    field: String,
    xdr: String
): String {
    val response = httpClient.post("https://$CLIENT_DOMAIN/$endpoint") {
        header(HttpHeaders.Authorization, authorization)
        contentType(ContentType.Application.Json)
        setBody(mapOf(field to xdr, "network_passphrase" to Network.TESTNET.networkPassphrase))
    }
    assertEquals(HttpStatusCode.OK, response.status)
    return response.body<JsonObject>().getValue(field).jsonPrimitive.content
}
