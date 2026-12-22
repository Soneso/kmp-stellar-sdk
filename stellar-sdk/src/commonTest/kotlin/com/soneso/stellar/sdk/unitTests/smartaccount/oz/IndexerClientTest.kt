//
//  IndexerClientTest.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.unitTests.smartaccount.oz

import com.soneso.stellar.sdk.unitTests.smartaccount.assertCallerCancellation
import com.soneso.stellar.sdk.unitTests.smartaccount.createMockClient
import com.soneso.stellar.sdk.unitTests.smartaccount.createThrowingMockClient
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.smartaccount.core.*
import com.soneso.stellar.sdk.smartaccount.oz.*
import io.ktor.client.statement.HttpResponsePipeline
import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IndexerClientTest {
    @Test
    fun testCallerCancellationOnEntry_precedesValidation() = runTest {
        val rows: List<Pair<String, suspend (OZIndexerClient) -> Unit>> = listOf(
            "lookupByCredentialId entry" to { it.lookupByCredentialId("!") },
            "lookupByAddress entry" to { it.lookupByAddress("invalid") },
            "getContract entry" to { it.getContract("invalid") }
        )
        for ((name, call) in rows) {
            var requests = 0
            val http = createCapturingMockClient("{}") { requests++ }
            val client = OZIndexerClient("https://indexer.example.com", injectedClient = http)
            try {
                assertCallerCancellation { cancel -> cancel(); call(client) }
                assertEquals(0, requests, name)
            } finally {
                client.close()
                http.close()
            }
        }
    }

    @Test
    fun testCallerCancellationBoundaries() = runTest {
        // Guards: valid inputs also encounter the request cancellation boundary.
        val methods: List<suspend (OZIndexerClient) -> Unit> = listOf(
            { it.lookupByCredentialId("AQIDBA") }, { it.lookupByAddress(testAccountId) },
            { it.getContract(testContractId) }, { it.getStats() }, { it.isHealthy() }
        )
        for ((index, call) in methods.withIndex()) for (onEntry in listOf(true, false)) {
            var requests = 0
            var cancel: () -> Unit = {}
            val http = createCapturingMockClient(
                """{"status":"ok"}""",
                if (index == 4) HttpStatusCode.OK else HttpStatusCode.InternalServerError,
                unconfined = true
            ) { requests++ }
            http.responsePipeline.intercept(HttpResponsePipeline.Receive) { proceed(); cancel() }
            val client = OZIndexerClient("https://indexer.example.com", injectedClient = http)
            assertCallerCancellation { cancelCall ->
                cancel = cancelCall
                if (onEntry) cancel()
                call(client)
            }
            assertEquals(if (onEntry) 0 else 1, requests)
            client.close()
            http.close()
        }
    }

    // Valid Stellar test addresses (56 characters with valid checksum)
    private val testAccountId = "GCZHXL5HXQX5ABDM26LHYRCQZ5OJFHLOPLZX47WEBP3V2PF5AVFK2A5D"
    private val testContractId = "CA2LVQXQLGPWHV2QO5ENVAGWM2TYICRMWXW4UXBPVKV26WLKU2V3UTH5"

    companion object {
        private val contractSummaryJson = """
            {
                "contract_id": "CA2LVQXQLGPWHV2QO5ENVAGWM2TYICRMWXW4UXBPVKV26WLKU2V3UTH5",
                "context_rule_count": 2,
                "external_signer_count": 1,
                "delegated_signer_count": 1,
                "native_signer_count": 0,
                "first_seen_ledger": 100000,
                "last_seen_ledger": 200000,
                "context_rule_ids": [0, 1]
            }
        """.trimIndent()

        private fun createCapturingMockClient(
            responseBody: String,
            statusCode: HttpStatusCode = HttpStatusCode.OK,
            unconfined: Boolean = false,
            onRequestUrl: (String) -> Unit
        ): HttpClient {
            return HttpClient(MockEngine) {
                install(ContentNegotiation) {
                    json(Json { ignoreUnknownKeys = true; isLenient = true })
                }
                engine {
                    if (unconfined) dispatcher = Dispatchers.Unconfined
                    addHandler { request ->
                        onRequestUrl(request.url.toString())
                        respond(
                            content = responseBody,
                            status = statusCode,
                            headers = headersOf(HttpHeaders.ContentType, "application/json")
                        )
                    }
                }
            }
        }
    }

    // MARK: - Constructor validation

    @Test
    fun testConstructor_blankUrl_throwsConfigurationException() {
        assertFailsWith<ConfigurationException.InvalidConfig> {
            OZIndexerClient(indexerUrl = "")
        }
    }

    @Test
    fun testConstructor_whitespaceUrl_throwsConfigurationException() {
        assertFailsWith<ConfigurationException.InvalidConfig> {
            OZIndexerClient(indexerUrl = "   ")
        }
    }

    @Test
    fun testConstructor_httpUrl_throwsConfigurationException() {
        assertFailsWith<ConfigurationException.InvalidConfig> {
            OZIndexerClient(indexerUrl = "http://indexer.example.com")
        }
    }

    @Test
    fun testConstructor_httpsUrlSucceeds() {
        val client = OZIndexerClient(indexerUrl = "https://indexer.example.com")
        client.close()
    }

    @Test
    fun testConstructor_localhostHttpUrlSucceeds() {
        val client = OZIndexerClient(indexerUrl = "http://localhost:8080")
        client.close()
    }

    @Test
    fun testConstructor_ftpSchemeThrows() {
        assertFailsWith<ConfigurationException.InvalidConfig> {
            OZIndexerClient(indexerUrl = "ftp://indexer.example.com")
        }
    }

    @Test
    fun testConstructor_noSchemeThrows() {
        assertFailsWith<ConfigurationException.InvalidConfig> {
            OZIndexerClient(indexerUrl = "indexer.example.com")
        }
    }

    @Test
    fun testConstructor_urlWithoutHostThrows() {
        for (url in listOf("https://", "https:///", "https:///path", "https://indexer.example.com:abc")) {
            val ex = assertFailsWith<ConfigurationException.InvalidConfig>(url) { OZIndexerClient(indexerUrl = url) }
            assertEquals("Invalid configuration: Indexer URL must include a host: $url", ex.message)
        }
    }

    @Test
    fun testConstructor_urlWithPortPathAndQuerySucceeds() {
        OZIndexerClient(indexerUrl = "https://indexer.example.com:8443/v1?key=abc").close()
    }

    // MARK: - DEFAULT_INDEXER_URLS

    @Test
    fun testDefaultIndexerUrls_testnetHasUrl() {
        val url = OZIndexerClient.DEFAULT_INDEXER_URLS[Network.TESTNET.networkPassphrase]
        assertNotNull(url, "Testnet should have a default indexer URL configured")
        assertTrue(url.startsWith("https://"), "Default indexer URL must use HTTPS")
        assertEquals(
            "https://testnet.mercurydata.app/rest/smart-account-indexer",
            url,
            "Testnet default indexer must point at the Mercury endpoint"
        )
    }

    @Test
    fun testDefaultIndexerUrls_unknownNetworkReturnsNull() {
        val url = OZIndexerClient.DEFAULT_INDEXER_URLS["Custom Network ; 2026"]
        assertNull(url, "Unknown network must not have a default indexer URL")
    }

    // MARK: - getDefaultUrl

    @Test
    fun testGetDefaultUrl_testnetReturnsUrl() {
        val url = OZIndexerClient.getDefaultUrl(Network.TESTNET.networkPassphrase)
        assertNotNull(url)
        assertTrue(url.startsWith("https://"))
    }

    @Test
    fun testGetDefaultUrl_unknownNetworkReturnsNull() {
        val url = OZIndexerClient.getDefaultUrl("Unknown Network ; January 2099")
        assertNull(url)
    }

    @Test
    fun testGetDefaultUrl_mainnetReturnsMercuryUrl() {
        val url = OZIndexerClient.getDefaultUrl(Network.PUBLIC.networkPassphrase)
        assertNotNull(url, "Mainnet must have a default indexer URL configured")
        assertTrue(url.startsWith("https://"), "Mainnet default indexer URL must use HTTPS")
        assertEquals(
            "https://mainnet.mercurydata.app/rest/smart-account-indexer",
            url,
            "Mainnet default indexer must point at the Mercury endpoint"
        )
    }

    // MARK: - forNetwork

    @Test
    fun testForNetwork_testnetReturnsClient() {
        val client = OZIndexerClient.forNetwork(Network.TESTNET.networkPassphrase)
        assertNotNull(client, "forNetwork must return a client for testnet")
        client.close()
    }

    @Test
    fun testForNetwork_unknownNetworkReturnsNull() {
        val client = OZIndexerClient.forNetwork("Unknown Network ; 2099")
        assertNull(client, "forNetwork must return null for unknown networks")
    }

    @Test
    fun testForNetwork_mainnetReturnsClient() {
        val client = OZIndexerClient.forNetwork(Network.PUBLIC.networkPassphrase)
        assertNotNull(
            client,
            "Mainnet has a default indexer URL, so forNetwork must return a client"
        )
        client.close()
    }

    // MARK: - lookupByCredentialId

    @Test
    fun testLookupByCredentialId_success() = runTest {
        val responseJson = """
            {
                "credentialId": "aabbccdd",
                "contracts": [$contractSummaryJson],
                "count": 1,
                "schema": 2,
                "complete": true,
                "indexed_through_ledger": 100
            }
        """.trimIndent()

        val mockClient = createMockClient(responseJson)
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            // "qrvM3Q" is the base64url encoding of bytes [aa bb cc dd]
            val result = indexer.lookupByCredentialId("qrvM3Q")

            assertEquals("aabbccdd", result.credentialId)
            assertEquals(1, result.count)
            assertEquals(1, result.contracts.size)
            assertEquals(testContractId, result.contracts[0].contractId)
            assertEquals(2, result.contracts[0].contextRuleCount)

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testLookupByCredentialId_verifiesUrlPath() = runTest {
        val responseJson = """
            {
                "credentialId": "aabbccdd",
                "contracts": [],
                "count": 0,
                "schema": 2,
                "complete": true,
                "indexed_through_ledger": 100
            }
        """.trimIndent()

        var capturedUrl: String? = null
        val mockClient = createCapturingMockClient(responseJson) { url ->
            capturedUrl = url
        }

        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            indexer.lookupByCredentialId("qrvM3Q")

            assertNotNull(capturedUrl)
            assertTrue(
                capturedUrl!!.contains("/api/lookup/"),
                "Request URL must contain /api/lookup/ path"
            )
            // "qrvM3Q" decodes to bytes [aa bb cc dd] -> hex "aabbccdd"
            assertTrue(
                capturedUrl!!.endsWith("aabbccdd"),
                "Request URL must end with hex-encoded credential ID"
            )

            // The standard alphabet names the same bytes as the URL alphabet
            val standardClient = createCapturingMockClient(responseJson.replace("aabbccdd", "fbffff")) { url -> capturedUrl = url }
            val standardIndexer = OZIndexerClient(indexerUrl = "https://indexer.example.com", injectedClient = standardClient)
            standardIndexer.lookupByCredentialId("+///")
            assertTrue(capturedUrl!!.endsWith("/api/lookup/fbffff"), capturedUrl)
            standardIndexer.close()
            standardClient.close()

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testLookupByCredentialId_invalidBase64url_throwsValidationException() = runTest {
        val seed = KeyPair.random().getSecretSeed()!!.concatToString()
        var requests = 0
        val mockClient = createCapturingMockClient("{}") { requests++ }
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            for (credentialId in listOf("!!!invalid-base64url!!!", "", "====", "AA=", " $seed ")) {
                val error = assertFailsWith<ValidationException.InvalidInput>(credentialId) {
                    indexer.lookupByCredentialId(credentialId)
                }
                assertFalse(error.message.contains(seed), error.message)
            }
            assertEquals(0, requests)

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testLookupByCredentialId_http404_throwsIndexerException() = runTest {
        val mockClient = createMockClient(
            responseBody = """{"error": "not found"}""",
            statusCode = HttpStatusCode.NotFound
        )
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            val exception = assertFailsWith<IndexerException.RequestFailed> {
                indexer.lookupByCredentialId("qrvM3Q")
            }
            assertTrue(exception.message!!.contains("404"))

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testLookupByCredentialId_http500_throwsIndexerException() = runTest {
        val mockClient = createMockClient(
            responseBody = """{"error": "internal server error"}""",
            statusCode = HttpStatusCode.InternalServerError
        )
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            val exception = assertFailsWith<IndexerException.RequestFailed> {
                indexer.lookupByCredentialId("qrvM3Q")
            }
            assertTrue(exception.message!!.contains("500"))

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testLookupByCredentialId_nonJsonResponse_throwsIndexerException() = runTest {
        val mockClient = createMockClient(
            responseBody = "<html>Not JSON</html>",
            contentType = "text/html"
        )
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            assertFailsWith<IndexerException.RequestFailed> {
                indexer.lookupByCredentialId("qrvM3Q")
            }

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    // MARK: - lookupByCredentialId schema 2

    private val incompleteCandidateJson = contractSummaryJson.trimEnd('}').trimEnd() +
        ""","creation_ledger":null,"incomplete":true,"incompleteReasons":["missing_birth"]}"""

    /** A lookup answer for credential `aabbccdd` with [fields] replacing or adding top-level fields. */
    private fun schema2Answer(vararg fields: Pair<String, String?>): String {
        val answer = linkedMapOf<String, String?>(
            "schema" to "2", "complete" to "true", "indexed_through_ledger" to "100",
            "credentialId" to "\"aabbccdd\"", "count" to "1", "contracts" to "[$contractSummaryJson]"
        )
        fields.forEach { (key, value) -> answer[key] = value }
        return answer.filterValues { it != null }.entries.joinToString(",", "{", "}") { "\"${it.key}\":${it.value}" }
    }

    private suspend fun lookup(body: String): CredentialLookupResponse {
        val client = createMockClient(body)
        val indexer = OZIndexerClient(indexerUrl = "https://indexer.example.com", injectedClient = client)
        try {
            return indexer.lookupByCredentialId("qrvM3Q")
        } finally {
            indexer.close()
            client.close()
        }
    }

    @Test
    fun testLookupByCredentialId_schema2Fields_decode() = runTest {
        val result = lookup(schema2Answer(
            "complete" to "false", "indexed_through_ledger" to "\"123\"", "count" to "\"1\"",
            "incompleteReasons" to "[\"index_behind\"]", "contracts" to "[$incompleteCandidateJson]"
        ))
        assertEquals(2, result.schema)
        assertFalse(result.complete)
        assertEquals(123L, result.indexedThroughLedger)
        assertEquals(listOf("index_behind"), result.incompleteReasons)
        assertEquals(true, result.contracts.single().incomplete)
        assertNull(result.contracts.single().creationLedger)
        assertEquals(listOf("missing_birth"), result.contracts.single().incompleteReasons)
    }

    @Test
    fun testLookupByCredentialId_answerOutsideSchema2_throwsRequestFailed() = runTest {
        val invalid = mapOf(
            "schema 1" to schema2Answer("schema" to "1"),
            "schema as string" to schema2Answer("schema" to "\"2\""),
            "schema missing" to schema2Answer("schema" to null),
            "complete as string" to schema2Answer("complete" to "\"true\""),
            "indexed_through_ledger 0" to schema2Answer("indexed_through_ledger" to "0"),
            "indexed_through_ledger missing" to schema2Answer("indexed_through_ledger" to null),
            "indexed_through_ledger fraction" to schema2Answer("indexed_through_ledger" to "1.5"),
            "other credential" to schema2Answer("credentialId" to "\"aabbccde\""),
            "count mismatch" to schema2Answer("count" to "2"),
            "reasons on a complete answer" to schema2Answer("incompleteReasons" to "[\"index_behind\"]"),
            "empty reasons" to schema2Answer("complete" to "false", "incompleteReasons" to "[]"),
            "unknown reason" to schema2Answer("complete" to "false", "incompleteReasons" to "[\"stale\"]"),
            "incomplete candidate without reasons" to schema2Answer(
                "contracts" to "[${contractSummaryJson.trimEnd('}').trimEnd()},\"incomplete\":true}]"
            ),
            "candidate reasons without incomplete" to schema2Answer(
                "contracts" to "[${contractSummaryJson.trimEnd('}').trimEnd()},\"incompleteReasons\":[\"missing_birth\"]}]"
            ),
            "unknown candidate reason" to schema2Answer(
                "contracts" to "[${contractSummaryJson.trimEnd('}').trimEnd()},\"incomplete\":true,\"incompleteReasons\":[\"index_behind\"]}]"
            ),
            "candidate boolean as string" to schema2Answer(
                "contracts" to "[${contractSummaryJson.trimEnd('}').trimEnd()},\"derived_address\":\"true\"}]"
            ),
            "JSON array" to "[]"
        )
        for ((case, body) in invalid) {
            val error = assertFailsWith<IndexerException.RequestFailed>(case) { lookup(body) }
            assertTrue(error.message!!.contains("schema-2"), "$case: ${error.message}")
        }
    }

    @Test
    fun testLookupByCredentialId_prefixedUppercaseCredentialId_matches() = runTest {
        assertEquals("0xAABBCCDD", lookup(schema2Answer("credentialId" to "\"0xAABBCCDD\"")).credentialId)
    }

    // MARK: - lookupByAddress

    @Test
    fun testLookupByAddress_successWithGAddress() = runTest {
        val responseJson = """
            {
                "signerAddress": "$testAccountId",
                "contracts": [$contractSummaryJson],
                "count": 1
            }
        """.trimIndent()

        val mockClient = createMockClient(responseJson)
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            val result = indexer.lookupByAddress(testAccountId)

            assertEquals(testAccountId, result.signerAddress)
            assertEquals(1, result.count)
            assertEquals(1, result.contracts.size)

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testLookupByAddress_successWithCAddress() = runTest {
        val responseJson = """
            {
                "signerAddress": "$testContractId",
                "contracts": [$contractSummaryJson],
                "count": 1
            }
        """.trimIndent()

        val mockClient = createMockClient(responseJson)
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            val result = indexer.lookupByAddress(testContractId)

            assertEquals(testContractId, result.signerAddress)
            assertEquals(1, result.count)

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testLookupByAddress_verifiesUrlPath() = runTest {
        val responseJson = """
            {
                "signerAddress": "$testAccountId",
                "contracts": [],
                "count": 0
            }
        """.trimIndent()

        var capturedUrl: String? = null
        val mockClient = createCapturingMockClient(responseJson) { url ->
            capturedUrl = url
        }

        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            indexer.lookupByAddress(testAccountId)

            assertNotNull(capturedUrl)
            assertTrue(
                capturedUrl!!.contains("/api/lookup/address/"),
                "Request URL must contain /api/lookup/address/ path"
            )
            assertTrue(
                capturedUrl!!.endsWith(testAccountId),
                "Request URL must end with the address"
            )

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testLookupByAddress_invalidAddress_throwsValidationException() = runTest {
        val mockClient = createMockClient("{}")
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            assertFailsWith<ValidationException.InvalidAddress> {
                indexer.lookupByAddress("INVALID_ADDRESS")
            }

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testLookupByAddress_httpError_throwsIndexerException() = runTest {
        val mockClient = createMockClient(
            responseBody = """{"error": "service unavailable"}""",
            statusCode = HttpStatusCode.ServiceUnavailable
        )
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            assertFailsWith<IndexerException.RequestFailed> {
                indexer.lookupByAddress(testAccountId)
            }

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    // MARK: - getContract

    @Test
    fun testGetContract_success() = runTest {
        val responseJson = """
            {
                "contractId": "$testContractId",
                "summary": $contractSummaryJson,
                "contextRules": [
                    {
                        "context_rule_id": 0,
                        "signers": [
                            {
                                "signer_type": "External",
                                "credential_id": "aabbccdd"
                            },
                            {
                                "signer_type": "Delegated",
                                "signer_address": "$testAccountId"
                            }
                        ],
                        "policies": [
                            {
                                "policy_address": "$testContractId",
                                "install_params": {"limit": "1000000000"}
                            }
                        ]
                    },
                    {
                        "context_rule_id": 1,
                        "signers": [
                            {
                                "signer_type": "Native"
                            }
                        ],
                        "policies": []
                    }
                ]
            }
        """.trimIndent()

        val mockClient = createMockClient(responseJson)
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            val result = indexer.getContract(testContractId)

            assertEquals(testContractId, result.contractId)
            assertEquals(2, result.summary.contextRuleCount)
            assertEquals(1, result.summary.externalSignerCount)
            assertEquals(1, result.summary.delegatedSignerCount)
            assertEquals(0, result.summary.nativeSignerCount)
            assertEquals(100000, result.summary.firstSeenLedger)
            assertEquals(200000, result.summary.lastSeenLedger)
            assertEquals(listOf(0, 1), result.summary.contextRuleIds)

            // Context rule 0: External + Delegated signers, 1 policy
            val rule0 = result.contextRules[0]
            assertEquals(0, rule0.contextRuleId)
            assertEquals(2, rule0.signers.size)
            assertEquals("External", rule0.signers[0].signerType)
            assertEquals("aabbccdd", rule0.signers[0].credentialId)
            assertEquals("Delegated", rule0.signers[1].signerType)
            assertEquals(testAccountId, rule0.signers[1].signerAddress)
            assertEquals(1, rule0.policies.size)
            assertEquals(testContractId, rule0.policies[0].policyAddress)
            assertNotNull(rule0.policies[0].installParams)

            // Context rule 1: Native signer, no policies
            val rule1 = result.contextRules[1]
            assertEquals(1, rule1.contextRuleId)
            assertEquals(1, rule1.signers.size)
            assertEquals("Native", rule1.signers[0].signerType)
            assertEquals(0, rule1.policies.size)

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testGetContract_verifiesUrlPath() = runTest {
        val responseJson = """
            {
                "contractId": "$testContractId",
                "summary": $contractSummaryJson,
                "contextRules": []
            }
        """.trimIndent()

        var capturedUrl: String? = null
        val mockClient = createCapturingMockClient(responseJson) { url ->
            capturedUrl = url
        }

        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            indexer.getContract(testContractId)

            assertNotNull(capturedUrl)
            assertTrue(
                capturedUrl!!.contains("/api/contract/"),
                "Request URL must contain /api/contract/ path"
            )
            assertTrue(
                capturedUrl!!.endsWith(testContractId),
                "Request URL must end with the contract ID"
            )

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testGetContract_invalidContractId_throwsValidationException() = runTest {
        val mockClient = createMockClient("{}")
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            assertFailsWith<ValidationException.InvalidAddress> {
                indexer.getContract(testAccountId) // G... address, not C...
            }

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testGetContract_httpError_throwsIndexerException() = runTest {
        val mockClient = createMockClient(
            responseBody = """{"error": "not found"}""",
            statusCode = HttpStatusCode.NotFound
        )
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            assertFailsWith<IndexerException.RequestFailed> {
                indexer.getContract(testContractId)
            }

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    // MARK: - getStats

    @Test
    fun testGetStats_success() = runTest {
        val responseJson = """
            {
                "stats": {
                    "total_events": 15234,
                    "unique_contracts": 842,
                    "unique_credentials": 1203,
                    "first_ledger": 50000,
                    "last_ledger": 250000,
                    "eventTypes": [
                        {"event_type": "signer_added", "count": 5000},
                        {"event_type": "signer_removed", "count": 1200},
                        {"event_type": "policy_added", "count": 3500}
                    ]
                }
            }
        """.trimIndent()

        val mockClient = createMockClient(responseJson)
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            val result = indexer.getStats()

            assertEquals(15234L, result.stats.totalEvents)
            assertEquals(842L, result.stats.uniqueContracts)
            assertEquals(1203L, result.stats.uniqueCredentials)
            assertEquals(50000L, result.stats.firstLedger)
            assertEquals(250000L, result.stats.lastLedger)
            assertEquals(3, result.stats.eventTypes.size)
            assertEquals("signer_added", result.stats.eventTypes[0].eventType)
            assertEquals(5000L, result.stats.eventTypes[0].count)
            assertEquals("signer_removed", result.stats.eventTypes[1].eventType)
            assertEquals(1200L, result.stats.eventTypes[1].count)
            assertEquals("policy_added", result.stats.eventTypes[2].eventType)
            assertEquals(3500L, result.stats.eventTypes[2].count)

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testGetStats_verifiesUrlPath() = runTest {
        val responseJson = """
            {
                "stats": {
                    "total_events": 0,
                    "unique_contracts": 0,
                    "unique_credentials": 0,
                    "first_ledger": 0,
                    "last_ledger": 0,
                    "eventTypes": []
                }
            }
        """.trimIndent()

        var capturedUrl: String? = null
        val mockClient = createCapturingMockClient(responseJson) { url ->
            capturedUrl = url
        }

        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            indexer.getStats()

            assertNotNull(capturedUrl)
            assertTrue(
                capturedUrl!!.endsWith("/api/stats"),
                "Request URL must end with /api/stats"
            )

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testGetStats_httpError_throwsIndexerException() = runTest {
        val mockClient = createMockClient(
            responseBody = """{"error": "internal server error"}""",
            statusCode = HttpStatusCode.InternalServerError
        )
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            val exception = assertFailsWith<IndexerException.RequestFailed> {
                indexer.getStats()
            }
            assertTrue(exception.message!!.contains("500"))

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testGetStats_engineThrowable_throwsIndexerException() = runTest {
        // Non-Exception Throwable simulates the Kotlin/JS HTTP engine reporting
        // a connectivity failure as kotlin.Error
        val failure = Error("Fail to fetch")
        val mockClient = createThrowingMockClient(failure)
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            val exception = assertFailsWith<IndexerException.RequestFailed> {
                indexer.getStats()
            }
            assertTrue(exception.message!!.contains("Fail to fetch"))
            // Type and message are asserted instead of instance identity because the
            // JVM coroutine machinery copies exceptions for stack-trace recovery
            val cause = assertIs<Error>(exception.cause)
            assertEquals(failure.message, cause.message)

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testGetStats_cancellation_propagates() = runTest {
        val mockClient = createThrowingMockClient(CancellationException("cancelled"))
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            assertFailsWith<CancellationException> {
                indexer.getStats()
            }

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    // MARK: - performRequest: error body truncation

    @Test
    fun testPerformRequest_truncatesLongErrorBody() = runTest {
        val longBody = "x".repeat(300)
        val mockClient = createMockClient(
            responseBody = longBody,
            statusCode = HttpStatusCode.BadRequest
        )
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            val exception = assertFailsWith<IndexerException.RequestFailed> {
                indexer.lookupByCredentialId("qrvM3Q")
            }
            // Error body is 300 chars, should be truncated to 200 + "..."
            assertTrue(
                exception.message!!.contains("..."),
                "Long error body must be truncated with ellipsis"
            )
            // The truncated body should be at most 200 chars of the original
            assertFalse(
                exception.message!!.contains("x".repeat(201)),
                "Error body must be truncated to at most 200 characters"
            )

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testPerformRequest_shortErrorBodyNotTruncated() = runTest {
        val shortBody = "short error"
        val mockClient = createMockClient(
            responseBody = shortBody,
            statusCode = HttpStatusCode.BadRequest
        )
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            val exception = assertFailsWith<IndexerException.RequestFailed> {
                indexer.lookupByCredentialId("qrvM3Q")
            }
            assertTrue(exception.message!!.contains("short error"))
            assertFalse(
                exception.message!!.endsWith("..."),
                "Short error body must not be truncated"
            )

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    // MARK: - performRequest: timeout

    @Test
    fun testPerformRequest_timeout_throwsIndexerTimeoutException() = runTest {
        val mockClient = createThrowingMockClient(
            HttpRequestTimeoutException("https://indexer.example.com/api/stats", 10_000L)
        )
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            val exception = assertFailsWith<IndexerException.Timeout> {
                indexer.getStats()
            }
            assertTrue(
                exception.message!!.contains("timed out"),
                "Timeout exception message must indicate timeout"
            )

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    // MARK: - performRequest: generic exception wrapping

    @Test
    fun testPerformRequest_genericException_wrappedAsRequestFailed() = runTest {
        val mockClient = createThrowingMockClient(
            RuntimeException("unexpected network failure")
        )
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            val exception = assertFailsWith<IndexerException.RequestFailed> {
                indexer.lookupByCredentialId("qrvM3Q")
            }
            assertTrue(exception.message!!.contains("unexpected network failure"))

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    // MARK: - isHealthy

    @Test
    fun testIsHealthy_returnsTrue_whenStatusOk() = runTest {
        val mockClient = createMockClient("""{"status": "ok"}""")
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            assertTrue(indexer.isHealthy())

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testIsHealthy_returnsFalse_whenStatusError() = runTest {
        val mockClient = createMockClient("""{"status": "error"}""")
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            assertFalse(indexer.isHealthy())

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testIsHealthy_returnsFalse_whenNetworkError() = runTest {
        val mockClient = createThrowingMockClient(Exception("Connection refused"))
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            assertFalse(indexer.isHealthy())

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testIsHealthy_returnsFalse_whenEngineThrowable() = runTest {
        // Non-Exception Throwable simulates the Kotlin/JS HTTP engine reporting
        // a connectivity failure as kotlin.Error
        val mockClient = createThrowingMockClient(Error("Fail to fetch"))
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            assertFalse(indexer.isHealthy())

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testIsHealthy_cancellation_propagates() = runTest {
        val mockClient = createThrowingMockClient(CancellationException("cancelled"))
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            assertFailsWith<CancellationException> {
                indexer.isHealthy()
            }

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testIsHealthy_returnsFalse_whenNon2xxStatus() = runTest {
        val mockClient = createMockClient(
            responseBody = """{"status": "ok"}""",
            statusCode = HttpStatusCode.InternalServerError
        )
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            assertFalse(indexer.isHealthy())

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    @Test
    fun testIsHealthy_verifiesUrlPath() = runTest {
        var capturedUrl: String? = null
        val mockClient = createCapturingMockClient("""{"status": "ok"}""") { url ->
            capturedUrl = url
        }

        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            indexer.isHealthy()

            // endsWith("/") alone would also accept an API path such as /api/lookup/, so the
            // whole URL is pinned to the indexer root.
            assertEquals(
                "https://indexer.example.com",
                assertNotNull(capturedUrl).trimEnd('/'),
                "The health check must hit the indexer root, not an API path"
            )

            indexer.close()
        } finally {
            mockClient.close()
        }
    }

    // MARK: - close

    @Test
    fun testClose_clientIsAutoCloseable() {
        val indexer = OZIndexerClient(
            indexerUrl = "https://indexer.example.com"
        )
        // AutoCloseable contract: close() should not throw
        indexer.close()
    }

    @Test
    fun testClose_doubleCloseDoesNotThrow() {
        val indexer = OZIndexerClient(
            indexerUrl = "https://indexer.example.com"
        )
        indexer.close()
        // Second close should be safe
        indexer.close()
    }

    // MARK: - Response model wire format

    @Test
    fun testContractDetailsResponse_wireFormatRoundTripWithAllOptionalFields() {
        val response = ContractDetailsResponse(
            contractId = testContractId,
            summary = IndexedContractSummary(
                contractId = testContractId,
                contextRuleCount = 2,
                externalSignerCount = 1,
                delegatedSignerCount = 1,
                nativeSignerCount = 3,
                firstSeenLedger = 100_000,
                lastSeenLedger = 200_000,
                contextRuleIds = listOf(0, 1)
            ),
            contextRules = listOf(
                IndexedContextRule(
                    contextRuleId = 7,
                    signers = listOf(
                        IndexedSigner(
                            signerType = "External",
                            signerAddress = testAccountId,
                            credentialId = "aabbccdd"
                        )
                    ),
                    policies = listOf(
                        IndexedPolicy(
                            policyAddress = testContractId,
                            installParams = Json.parseToJsonElement("""{"limit":"1000000000"}""")
                        )
                    )
                )
            )
        )

        val encoded = Json.encodeToString(response)
        val json = Json.parseToJsonElement(encoded).jsonObject

        // Top-level keys use the indexer's JS variable names (camelCase)
        assertEquals(setOf("contractId", "summary", "contextRules"), json.keys)

        // Inner keys use the indexer's SQL column names (snake_case)
        val summaryJson = json["summary"]!!.jsonObject
        assertEquals(
            setOf(
                "contract_id",
                "context_rule_count",
                "external_signer_count",
                "delegated_signer_count",
                "native_signer_count",
                "first_seen_ledger",
                "last_seen_ledger",
                "context_rule_ids"
            ),
            summaryJson.keys
        )
        assertEquals(3, summaryJson["native_signer_count"]!!.jsonPrimitive.int)

        val ruleJson = json["contextRules"]!!.jsonArray[0].jsonObject
        assertEquals(setOf("context_rule_id", "signers", "policies"), ruleJson.keys)
        assertEquals(7, ruleJson["context_rule_id"]!!.jsonPrimitive.int)

        val signerJson = ruleJson["signers"]!!.jsonArray[0].jsonObject
        assertEquals(setOf("signer_type", "signer_address", "credential_id"), signerJson.keys)

        val policyJson = ruleJson["policies"]!!.jsonArray[0].jsonObject
        assertEquals(setOf("policy_address", "install_params"), policyJson.keys)

        assertEquals(
            response,
            Json.decodeFromString<ContractDetailsResponse>(encoded),
            "Encoding then decoding must reproduce the original response"
        )
    }

    @Test
    fun testContractDetailsResponse_wireFormatOmitsAbsentOptionalFields() {
        val response = ContractDetailsResponse(
            contractId = testContractId,
            summary = IndexedContractSummary(
                contractId = testContractId,
                contextRuleCount = 1,
                externalSignerCount = 0,
                delegatedSignerCount = 0,
                nativeSignerCount = 1,
                firstSeenLedger = 1,
                lastSeenLedger = 2,
                contextRuleIds = listOf(0)
            ),
            contextRules = listOf(
                IndexedContextRule(
                    contextRuleId = 0,
                    signers = listOf(IndexedSigner(signerType = "Native")),
                    policies = listOf(IndexedPolicy(policyAddress = testContractId))
                )
            )
        )

        val encoded = Json.encodeToString(response)
        val ruleJson = Json.parseToJsonElement(encoded).jsonObject["contextRules"]!!.jsonArray[0].jsonObject

        val signerJson = ruleJson["signers"]!!.jsonArray[0].jsonObject
        assertEquals(
            setOf("signer_type"),
            signerJson.keys,
            "Absent signer_address and credential_id must not be written to the wire"
        )

        val policyJson = ruleJson["policies"]!!.jsonArray[0].jsonObject
        assertEquals(
            setOf("policy_address"),
            policyJson.keys,
            "Absent install_params must not be written to the wire"
        )

        val decoded = Json.decodeFromString<ContractDetailsResponse>(encoded)
        assertEquals(response, decoded)
        assertNull(decoded.contextRules[0].signers[0].signerAddress)
        assertNull(decoded.contextRules[0].signers[0].credentialId)
        assertNull(decoded.contextRules[0].policies[0].installParams)
    }

    @Test
    fun testIndexedSigner_equalityDistinguishesAbsentFromPresentFields() {
        val external = IndexedSigner(
            signerType = "External",
            signerAddress = null,
            credentialId = "aabbccdd"
        )
        val delegated = IndexedSigner(
            signerType = "Delegated",
            signerAddress = testAccountId,
            credentialId = null
        )

        assertEquals(
            external,
            IndexedSigner(signerType = "External", credentialId = "aabbccdd"),
            "Omitted signerAddress must be equivalent to an explicit null"
        )
        assertNotEquals(external, external.copy(credentialId = null))
        assertNotEquals(external, external.copy(signerAddress = testAccountId))
        assertNotEquals(delegated, delegated.copy(signerAddress = null))
        assertNotEquals(
            external.hashCode(),
            external.copy(credentialId = "eeff0011").hashCode(),
            "credential_id must contribute to the hash code"
        )
    }

    @Test
    fun testLookupResponses_wireFormatUsesCamelCaseTopLevelKeys() {
        val summary = IndexedContractSummary(
            contractId = testContractId,
            contextRuleCount = 1,
            externalSignerCount = 1,
            delegatedSignerCount = 0,
            nativeSignerCount = 0,
            firstSeenLedger = 10,
            lastSeenLedger = 20,
            contextRuleIds = listOf(0)
        )

        val credentialResponse = CredentialLookupResponse(
            credentialId = "aabbccdd",
            contracts = listOf(summary),
            count = 1,
            schema = 2,
            complete = false,
            indexedThroughLedger = 100,
            incompleteReasons = listOf("index_behind")
        )
        val credentialJson = Json.parseToJsonElement(
            Json.encodeToString(credentialResponse)
        ).jsonObject
        assertEquals(
            setOf("credentialId", "contracts", "count", "schema", "complete", "indexed_through_ledger", "incompleteReasons"),
            credentialJson.keys
        )
        assertEquals(
            credentialResponse,
            Json.decodeFromString<CredentialLookupResponse>(Json.encodeToString(credentialResponse))
        )

        val addressResponse = AddressLookupResponse(
            signerAddress = testAccountId,
            contracts = listOf(summary),
            count = 1
        )
        val addressJson = Json.parseToJsonElement(
            Json.encodeToString(addressResponse)
        ).jsonObject
        assertEquals(setOf("signerAddress", "contracts", "count"), addressJson.keys)
        assertEquals(
            addressResponse,
            Json.decodeFromString<AddressLookupResponse>(Json.encodeToString(addressResponse))
        )

        assertNotEquals(
            credentialResponse,
            credentialResponse.copy(count = 2),
            "count participates in equality"
        )
        assertNotEquals(
            addressResponse,
            addressResponse.copy(contracts = emptyList()),
            "contracts participate in equality"
        )
    }

    @Test
    fun testIndexerStatsAndHealth_wireFormatRoundTrip() {
        val stats = IndexerStatsResponse(
            stats = IndexerStats(
                totalEvents = 15_234L,
                uniqueContracts = 842L,
                uniqueCredentials = 1_203L,
                firstLedger = 50_000L,
                lastLedger = 250_000L,
                eventTypes = listOf(EventTypeCount(eventType = "signer_added", count = 5_000L))
            )
        )

        val encoded = Json.encodeToString(stats)
        val statsJson = Json.parseToJsonElement(encoded).jsonObject["stats"]!!.jsonObject
        assertEquals(
            setOf(
                "total_events",
                "unique_contracts",
                "unique_credentials",
                "first_ledger",
                "last_ledger",
                "eventTypes"
            ),
            statsJson.keys,
            "eventTypes is the one stats key the indexer returns in camelCase"
        )
        assertEquals(
            setOf("event_type", "count"),
            statsJson["eventTypes"]!!.jsonArray[0].jsonObject.keys
        )
        assertEquals(stats, Json.decodeFromString<IndexerStatsResponse>(encoded))
        assertNotEquals(
            stats,
            stats.copy(stats = stats.stats.copy(lastLedger = 250_001L)),
            "last_ledger participates in equality"
        )

        val health = HealthCheckResponse(status = "ok")
        val healthEncoded = Json.encodeToString(health)
        assertEquals(
            setOf("status"),
            Json.parseToJsonElement(healthEncoded).jsonObject.keys
        )
        assertEquals(health, Json.decodeFromString<HealthCheckResponse>(healthEncoded))
        assertNotEquals(health, HealthCheckResponse(status = "degraded"))
    }

    // MARK: - performRequest: exception without a message

    @Test
    fun testPerformRequest_exceptionWithoutMessage_usesStringRepresentation() = runTest {
        // Some engines surface failures whose message is null; the client must still
        // produce a non-empty diagnostic instead of an empty error string.
        val mockClient = createThrowingMockClient(RuntimeException())
        try {
            val indexer = OZIndexerClient(
                indexerUrl = "https://indexer.example.com",
                injectedClient = mockClient
            )

            val exception = assertFailsWith<IndexerException.RequestFailed> {
                indexer.getStats()
            }
            val message = assertNotNull(exception.message)
            assertTrue(
                message.contains("RuntimeException"),
                "Message must fall back to the exception's toString(); got: $message"
            )

            indexer.close()
        } finally {
            mockClient.close()
        }
    }
}
