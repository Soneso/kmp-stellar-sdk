//
//  MultiSignerTestHelpers.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.unitTests.smartaccount

import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.Auth
import com.soneso.stellar.sdk.InvokeHostFunctionOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Transaction
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.addressCredentials
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountConstants
import com.soneso.stellar.sdk.scval.compareScValHostOrder
import com.soneso.stellar.sdk.smartaccount.oz.OZDeployerSigner
import com.soneso.stellar.sdk.smartaccount.oz.OZExternalEd25519SignerAdapter
import com.soneso.stellar.sdk.smartaccount.oz.OZRelayerClient
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountConfig
import com.soneso.stellar.sdk.xdr.AccountEntryExtXdr
import com.soneso.stellar.sdk.xdr.AccountEntryXdr
import com.soneso.stellar.sdk.xdr.AccountIDXdr
import com.soneso.stellar.sdk.xdr.ContractDataDurabilityXdr
import com.soneso.stellar.sdk.xdr.ContractDataEntryXdr
import com.soneso.stellar.sdk.xdr.ContractExecutableXdr
import com.soneso.stellar.sdk.xdr.ExtensionPointXdr
import com.soneso.stellar.sdk.xdr.HashXdr
import com.soneso.stellar.sdk.xdr.HostFunctionXdr
import com.soneso.stellar.sdk.xdr.Int64Xdr
import com.soneso.stellar.sdk.xdr.InvokeContractArgsXdr
import com.soneso.stellar.sdk.xdr.LedgerEntryDataXdr
import com.soneso.stellar.sdk.xdr.LedgerKeyXdr
import com.soneso.stellar.sdk.xdr.SCContractInstanceXdr
import com.soneso.stellar.sdk.xdr.LedgerFootprintXdr
import com.soneso.stellar.sdk.xdr.PublicKeyXdr
import com.soneso.stellar.sdk.xdr.SCAddressXdr
import com.soneso.stellar.sdk.xdr.SCMapEntryXdr
import com.soneso.stellar.sdk.xdr.SCSymbolXdr
import com.soneso.stellar.sdk.xdr.SCValTypeXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.xdr.SequenceNumberXdr
import com.soneso.stellar.sdk.xdr.SorobanAddressCredentialsXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizationEntryXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizedFunctionXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizedInvocationXdr
import com.soneso.stellar.sdk.xdr.SorobanCredentialsXdr
import com.soneso.stellar.sdk.xdr.SorobanResourcesXdr
import com.soneso.stellar.sdk.xdr.SorobanTransactionDataExtXdr
import com.soneso.stellar.sdk.xdr.SorobanTransactionDataXdr
import com.soneso.stellar.sdk.xdr.String32Xdr
import com.soneso.stellar.sdk.xdr.ThresholdsXdr
import com.soneso.stellar.sdk.xdr.Uint256Xdr
import com.soneso.stellar.sdk.xdr.Uint32Xdr
import com.soneso.stellar.sdk.xdr.XdrWriter
import com.soneso.stellar.sdk.xdr.fromXdrBase64
import com.soneso.stellar.sdk.xdr.toXdrBase64
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteReadChannel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.soneso.stellar.sdk.Account
import com.soneso.stellar.sdk.FeeBumpTransactionBuilder
import com.soneso.stellar.sdk.TransactionBuilder
import com.soneso.stellar.sdk.horizon.HorizonServer
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountUtils
import com.soneso.stellar.sdk.smartaccount.oz.OZIndexerClient
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.xdr.ContractIDPreimageFromAddressXdr
import com.soneso.stellar.sdk.xdr.ContractIDPreimageXdr
import com.soneso.stellar.sdk.xdr.CreateContractArgsV2Xdr
import com.soneso.stellar.sdk.xdr.CreateContractArgsXdr
import com.soneso.stellar.sdk.xdr.OperationBodyXdr
import com.soneso.stellar.sdk.xdr.SCMapXdr
import com.soneso.stellar.sdk.xdr.TransactionEnvelopeXdr
import kotlinx.serialization.builtins.serializer

// ---------------------------------------------------------------------------
// RPC mock response builders
// ---------------------------------------------------------------------------

internal fun ledgerEntriesResponseJson(accountXdrBase64: String, latestLedger: Long = 100): String = """
{
  "jsonrpc": "2.0",
  "id": "test-id",
  "result": {
    "entries": [
      {
        "key": "AAAAAAAAAAA=",
        "xdr": "$accountXdrBase64",
        "lastModifiedLedgerSeq": 100
      }
    ],
    "latestLedger": $latestLedger
  }
}
""".trimIndent()

internal fun emptyLedgerEntriesResponseJson(): String = """
{
  "jsonrpc": "2.0",
  "id": "test-id",
  "result": {
    "entries": [],
    "latestLedger": 100
  }
}
""".trimIndent()

internal fun simulateWithAuthResponseJson(authEntryBase64: String, sorobanDataBase64: String): String = """
{
  "jsonrpc": "2.0",
  "id": "test-id",
  "result": {
    "transactionData": "$sorobanDataBase64",
    "minResourceFee": 100,
    "results": [
      {
        "auth": ["$authEntryBase64"],
        "xdr": null
      }
    ],
    "latestLedger": 100
  }
}
""".trimIndent()

internal fun latestLedgerResponseJson(sequence: Int = 1000): String = """
{
  "jsonrpc": "2.0",
  "id": "test-id",
  "result": {
    "id": "abc123",
    "protocolVersion": 20,
    "sequence": $sequence
  }
}
""".trimIndent()

internal fun simulateCountResponseJson(countXdrBase64: String, sorobanDataBase64: String): String = """
{
  "jsonrpc": "2.0",
  "id": "test-id",
  "result": {
    "transactionData": "$sorobanDataBase64",
    "minResourceFee": 100,
    "results": [
      {
        "auth": [],
        "xdr": "$countXdrBase64"
      }
    ],
    "latestLedger": 100
  }
}
""".trimIndent()

internal fun sendTransactionPendingResponseJson(hash: String): String = """
{
  "jsonrpc": "2.0",
  "id": "test-id",
  "result": {
    "status": "PENDING",
    "hash": "$hash",
    "latestLedger": 1001,
    "latestLedgerCloseTime": 1700000000
  }
}
""".trimIndent()

internal fun getTransactionSuccessResponseJson(hash: String): String = """
{
  "jsonrpc": "2.0",
  "id": "test-id",
  "result": {
    "status": "SUCCESS",
    "latestLedger": 1002,
    "latestLedgerCloseTime": 1700000010,
    "oldestLedger": 900,
    "oldestLedgerCloseTime": 1699990000,
    "ledger": 1001,
    "createdAt": 1700000000,
    "envelopeXdr": null,
    "resultXdr": null,
    "resultMetaXdr": null
  }
}
""".trimIndent()

// ---------------------------------------------------------------------------
// XDR builders
// ---------------------------------------------------------------------------

internal fun buildAccountEntryXdr(deployer: KeyPair): LedgerEntryDataXdr {
    val accountEntry = AccountEntryXdr(
        accountId = AccountIDXdr(PublicKeyXdr.Ed25519(Uint256Xdr(deployer.getPublicKey()))),
        balance = Int64Xdr(100_000_000L),
        seqNum = SequenceNumberXdr(Int64Xdr(1L)),
        numSubEntries = Uint32Xdr(0u),
        inflationDest = null,
        flags = Uint32Xdr(0u),
        homeDomain = String32Xdr(""),
        thresholds = ThresholdsXdr(byteArrayOf(1, 0, 0, 0)),
        signers = emptyList(),
        ext = AccountEntryExtXdr.Void
    )
    return LedgerEntryDataXdr.Account(accountEntry)
}

/**
 * Builds the Base64-encoded binary XDR of an [AccountEntryXdr] whose `homeDomain` carries invalid
 * UTF-8 bytes (`0xFF 0xFE 0xFD 0xFC`). Decoding it throws [CharacterCodingException] rather than
 * [IllegalArgumentException].
 */
@OptIn(ExperimentalEncodingApi::class)
internal fun invalidUtf8AccountEntryXdrBase64(): String {
    val placeholder = "HOME"
    val account = buildAccountEntryXdr(KeyPair.fromPublicKey(ByteArray(32))) as LedgerEntryDataXdr.Account
    val writer = XdrWriter()
    LedgerEntryDataXdr.Account(account.value.copy(homeDomain = String32Xdr(placeholder))).encode(writer)
    val bytes = writer.toByteArray()
    // Offset 72..75 is the 4-byte homeDomain payload (4 discriminant + 36 accountId + 8 balance +
    // 8 seqNum + 4 numSubEntries + 4 inflationDest + 4 flags + 4 string length = 72).
    require(bytes.copyOfRange(72, 76).contentEquals(placeholder.encodeToByteArray())) {
        "Unexpected AccountEntryXdr layout at homeDomain offset"
    }
    bytes[72] = 0xFF.toByte()
    bytes[73] = 0xFE.toByte()
    bytes[74] = 0xFD.toByte()
    bytes[75] = 0xFC.toByte()
    return Base64.encode(bytes)
}

internal fun buildAuthEntry(contractId: String): SorobanAuthorizationEntryXdr {
    val scAddress = Address(contractId).toSCAddress()
    return SorobanAuthorizationEntryXdr(
        credentials = SorobanCredentialsXdr.Address(
            SorobanAddressCredentialsXdr(
                address = scAddress,
                nonce = Int64Xdr(12345L),
                signatureExpirationLedger = Uint32Xdr(0u),
                signature = SCValXdr.Void(SCValTypeXdr.SCV_VOID)
            )
        ),
        rootInvocation = SorobanAuthorizedInvocationXdr(
            function = SorobanAuthorizedFunctionXdr.ContractFn(
                InvokeContractArgsXdr(
                    contractAddress = scAddress,
                    functionName = SCSymbolXdr("noop"),
                    args = emptyList()
                )
            ),
            subInvocations = emptyList()
        )
    )
}

internal fun buildMinimalSorobanData(): SorobanTransactionDataXdr = SorobanTransactionDataXdr(
    ext = SorobanTransactionDataExtXdr.Void,
    resources = SorobanResourcesXdr(
        footprint = LedgerFootprintXdr(emptyList(), emptyList()),
        instructions = Uint32Xdr(0u),
        diskReadBytes = Uint32Xdr(0u),
        writeBytes = Uint32Xdr(0u)
    ),
    resourceFee = Int64Xdr(0L)
)

internal val DEFAULT_TEST_ACCOUNT_EXECUTABLE: ContractExecutableXdr = ContractExecutableXdr.WasmHash(
    HashXdr(Util.hexToBytes("1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a"))
)

/**
 * Builds a `getLedgerEntries` result whose single entry carries a
 * [LedgerEntryDataXdr.ContractData] for the contract-instance key of [contractId]. This makes
 * `SorobanServer.getContractData(...)` return a non-null entry — the structural signal
 * `verifyContractExists` reads to confirm the contract exists on-chain.
 */
internal fun contractInstanceEntriesResponseJson(
    contractId: String,
    executable: ContractExecutableXdr = DEFAULT_TEST_ACCOUNT_EXECUTABLE,
    latestLedger: Long = 100
): String {
    val instance = SCContractInstanceXdr(
        executable = executable,
        storage = null
    )
    val entryData = LedgerEntryDataXdr.ContractData(
        ContractDataEntryXdr(
            ext = ExtensionPointXdr.Void,
            contract = Address(contractId).toSCAddress(),
            key = Scv.toLedgerKeyContractInstance(),
            durability = ContractDataDurabilityXdr.PERSISTENT,
            `val` = Scv.toContractInstance(instance)
        )
    )
    return ledgerEntriesResponseJson(entryData.toXdrBase64(), latestLedger)
}

/** The RPC method of a JSON-RPC request body. */
internal fun rpcRequestMethod(requestBody: String): String =
    Json.parseToJsonElement(requestBody).jsonObject["method"]!!.jsonPrimitive.content

/**
 * Answers the ledger read a signing operation makes before it asks any signer. A
 * `getLedgerEntries` request (the wallet's code read) gets the persistent instance entry of the
 * contract its key names, running [executable]; a `getLatestLedger` request (an operation
 * without a smart account entry) gets the latest ledger. Both report [latestLedger]. The
 * default executable is the build of the test configs, which signs the legacy digest.
 */
internal fun signingLedgerReadResponseJson(
    requestBody: String,
    executable: ContractExecutableXdr = DEFAULT_TEST_ACCOUNT_EXECUTABLE,
    latestLedger: Long = 1000
): String = when (val method = rpcRequestMethod(requestBody)) {
    "getLedgerEntries" -> {
        val keyBase64 = Json.parseToJsonElement(requestBody).jsonObject["params"]!!
            .jsonObject["keys"]!!.jsonArray[0].jsonPrimitive.content
        val key = LedgerKeyXdr.fromXdrBase64(keyBase64) as LedgerKeyXdr.ContractData
        contractInstanceEntriesResponseJson(
            Address.fromSCAddress(key.value.contract).toString(),
            executable,
            latestLedger
        )
    }
    "getLatestLedger" -> latestLedgerResponseJson(latestLedger.toInt())
    else -> error("Expected the signing ledger read, got $method")
}

internal fun stubHostFunction(contractId: String): HostFunctionXdr =
    HostFunctionXdr.InvokeContract(
        InvokeContractArgsXdr(
            contractAddress = Address(contractId).toSCAddress(),
            functionName = SCSymbolXdr("noop"),
            args = emptyList()
        )
    )

// ---------------------------------------------------------------------------
// Mock server builders
// ---------------------------------------------------------------------------

private fun buildMockHttpClient(engine: MockEngine): HttpClient = HttpClient(engine) {
    install(ContentNegotiation) {
        json(Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = false
        })
    }
}

/**
 * Creates a [SorobanServer] that returns [responseBody] for every request. Used by the
 * headless connect tests whose successful path makes exactly one `getLedgerEntries` call
 * (the contract-existence check).
 */
internal fun buildConstantResponseMockServer(
    responseBody: String,
    onBody: (() -> Unit)? = null
): SorobanServer {
    val mockEngine = MockEngine { _ ->
        respond(
            content = ByteReadChannel(responseBody),
            status = HttpStatusCode.OK,
            headers = headersOf(HttpHeaders.ContentType, "application/json")
        )
    }
    val client = buildMockHttpClient(mockEngine)
    if (onBody != null) {
        client.responsePipeline.intercept(io.ktor.client.statement.HttpResponsePipeline.Receive) {
            proceed()
            onBody()
        }
    }
    return SorobanServer("https://soroban-testnet.stellar.org", client)
}

/**
 * Creates a [SorobanServer] that fails on any request. Used by tests that must prove a code
 * path short-circuits before reaching the network (address validation, or the headless submit
 * guard).
 */
internal fun buildNoRpcMockServer(): SorobanServer {
    val mockEngine = MockEngine { _ -> error("no RPC expected") }
    return SorobanServer("https://soroban-testnet.stellar.org", buildMockHttpClient(mockEngine))
}

/**
 * Simulation-error marker for tests that assert selected-signer validation *passed*.
 * Simulation runs only after validation, so surfacing this sentinel is positive proof that
 * control reached the simulation step instead of being rejected during validation.
 */
internal const val SIMULATION_REACHED_SENTINEL = "SENTINEL_REACHED_SIMULATION"

/**
 * Creates a [SorobanServer] that fails the first simulation with [error] and fails loudly on
 * any further request. Lets a test prove a call got past validation without depending on a
 * live network.
 */
internal fun buildSimulationErrorMockServer(
    error: String = SIMULATION_REACHED_SENTINEL
): SorobanServer {
    val responses = listOf(simulateErrorResponseJson(error))
    var requestIndex = 0
    val mockEngine = MockEngine { _ ->
        val index = requestIndex++
        val body = responses.getOrNull(index) ?: error("Unexpected RPC request at index $index")
        respond(
            content = ByteReadChannel(body),
            status = HttpStatusCode.OK,
            headers = headersOf(HttpHeaders.ContentType, "application/json")
        )
    }
    return SorobanServer("https://soroban-testnet.stellar.org", buildMockHttpClient(mockEngine))
}

internal fun simulateErrorResponseJson(error: String): String = """
{
  "jsonrpc": "2.0",
  "id": "test-id",
  "result": {
    "error": "$error",
    "latestLedger": 100
  }
}
""".trimIndent()

/**
 * Creates a [SorobanServer] that answers the first request with [contractInstanceJson] (the
 * headless connect existence check) and fails on every subsequent request. Used by the submit
 * guard tests to prove the guard fires before any further network round-trip.
 */
internal fun buildContractInstanceThenNoRpcMockServer(contractInstanceJson: String): SorobanServer {
    var requestIndex = 0
    val mockEngine = MockEngine { _ ->
        val responseBody = when (requestIndex++) {
            0 -> contractInstanceJson
            else -> error("no RPC expected after headless connect")
        }
        respond(
            content = ByteReadChannel(responseBody),
            status = HttpStatusCode.OK,
            headers = headersOf(HttpHeaders.ContentType, "application/json")
        )
    }
    return SorobanServer("https://soroban-testnet.stellar.org", buildMockHttpClient(mockEngine))
}

/**
 * Creates a [SorobanServer] that first answers the headless connect existence check with
 * [contractInstanceJson], then drives the full 7-response RPC
 * [OZMultiSignerManager.submitWithMultipleSigners] submission round-trip. Used by the headline
 * acceptance test that operates a headless kit via the multi-signer pipeline.
 */
internal fun buildHeadlessConnectThenSubmissionMockServer(
    contractInstanceJson: String,
    accountXdrBase64: String,
    authEntryBase64: String,
    sorobanDataBase64: String,
    countXdrBase64: String,
    txHash: String
): SorobanServer {
    var requestIndex = 0
    val mockEngine = MockEngine { request ->
        val responseBody = when (requestIndex++) {
            0 -> contractInstanceJson
            1 -> simulateWithAuthResponseJson(authEntryBase64, sorobanDataBase64)
            2 -> signingLedgerReadResponseJson(request.body.toByteArray().decodeToString())
            3 -> simulateCountResponseJson(countXdrBase64, sorobanDataBase64)
            4 -> ledgerEntriesResponseJson(accountXdrBase64)
            5 -> simulateWithAuthResponseJson(authEntryBase64, sorobanDataBase64)
            6 -> sendTransactionPendingResponseJson(txHash)
            else -> getTransactionSuccessResponseJson(txHash)
        }
        respond(
            content = ByteReadChannel(responseBody),
            status = HttpStatusCode.OK,
            headers = headersOf(HttpHeaders.ContentType, "application/json")
        )
    }
    return SorobanServer("https://soroban-testnet.stellar.org", buildMockHttpClient(mockEngine))
}

/**
 * Creates a [SorobanServer] backed by a [MockEngine] that handles the 3-response
 * sequence used when [OZMultiSignerManager.submitWithMultipleSigners] simulates
 * but does NOT reach the submission step (e.g., signing throws before re-simulation).
 *
 * Response sequence:
 * 1. simulateTransaction: main invocation simulation
 * 2. signing ledger read: getLedgerEntries of the wallet instance, or getLatestLedger
 * 3. simulateTransaction: get_context_rules_count query (returns U32(0))
 */
internal fun buildSequentialMockServer(
    authEntryBase64: String,
    sorobanDataBase64: String,
    countXdrBase64: String
): SorobanServer {
    var requestIndex = 0
    val mockEngine = MockEngine { request ->
        val responseBody = when (requestIndex++) {
            0 -> simulateWithAuthResponseJson(authEntryBase64, sorobanDataBase64)
            1 -> signingLedgerReadResponseJson(request.body.toByteArray().decodeToString())
            2 -> simulateCountResponseJson(countXdrBase64, sorobanDataBase64)
            else -> error("Unexpected RPC request at index ${requestIndex - 1}")
        }
        respond(
            content = ByteReadChannel(responseBody),
            status = HttpStatusCode.OK,
            headers = headersOf(HttpHeaders.ContentType, "application/json")
        )
    }
    return SorobanServer("https://soroban-testnet.stellar.org", buildMockHttpClient(mockEngine))
}

/**
 * Creates a [SorobanServer] backed by a [MockEngine] that handles the full 7-response
 * sequence for a successful RPC [OZMultiSignerManager.submitWithMultipleSigners] round-trip:
 *
 * 1. simulateTransaction: main invocation simulation
 * 2. signing ledger read: getLedgerEntries of the wallet instance, or getLatestLedger
 * 3. simulateTransaction: get_context_rules_count query (returns U32(0))
 * 4. getLedgerEntries: deployer account lookup before the re-simulation
 * 5. simulateTransaction: re-simulation with signed auth entries
 * 6. sendTransaction: submission, returns PENDING with [txHash]
 * 7+ getTransaction: polling calls, all return SUCCESS
 */
internal fun buildSequentialMockServerWithSubmission(
    accountXdrBase64: String,
    authEntryBase64: String,
    sorobanDataBase64: String,
    countXdrBase64: String,
    txHash: String,
    onRequest: (() -> Unit)? = null,
    onSendTransaction: ((String) -> Unit)? = null
): SorobanServer {
    var requestIndex = 0
    val mockEngine = MockEngine { request ->
        val index = requestIndex++
        if (index == 5) {
            onSendTransaction?.invoke(request.body.toByteArray().decodeToString())
        }
        val responseBody = when (index) {
            0 -> simulateWithAuthResponseJson(authEntryBase64, sorobanDataBase64)
            1 -> signingLedgerReadResponseJson(request.body.toByteArray().decodeToString())
            2 -> simulateCountResponseJson(countXdrBase64, sorobanDataBase64)
            3 -> ledgerEntriesResponseJson(accountXdrBase64)
            4 -> simulateWithAuthResponseJson(authEntryBase64, sorobanDataBase64)
            5 -> sendTransactionPendingResponseJson(txHash)
            else -> getTransactionSuccessResponseJson(txHash)
        }
        respond(
            content = ByteReadChannel(responseBody),
            status = HttpStatusCode.OK,
            headers = headersOf(HttpHeaders.ContentType, "application/json")
        )
    }
    val client = buildMockHttpClient(mockEngine)
    if (onRequest != null) {
        // Observe an attempted request even when Ktor stops it before the mock engine.
        client.requestPipeline.intercept(io.ktor.client.request.HttpRequestPipeline.Before) {
            onRequest()
            proceed()
        }
    }
    return SorobanServer("https://soroban-testnet.stellar.org", client)
}

// ---------------------------------------------------------------------------
// Kit configuration
// ---------------------------------------------------------------------------

/** A minimal [OZSmartAccountConfig] that produces a kit without optional services. */
internal fun buildConfig(): OZSmartAccountConfig = OZSmartAccountConfig(
    rpcUrl = "https://soroban-testnet.stellar.org",
    networkPassphrase = Network.TESTNET.networkPassphrase,
    accountWasmHash = "1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a",
    webauthnVerifierAddress = "CAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD2KM"
)

// ---------------------------------------------------------------------------
// Relayer mock response builders
// ---------------------------------------------------------------------------

internal fun relayerSuccessWithoutHashJson(): String =
    """{"success":true,"data":{"transactionId":"relayer-tx-1","status":"PENDING"}}"""

internal fun relayerSuccessJson(hash: String): String =
    """{"success":true,"data":{"transactionId":"relayer-tx-1","hash":"$hash","status":"PENDING"}}"""


/** An Ed25519 adapter over a run-time key that records the digests it signs. */
internal class RecordingEd25519Adapter(private val keypair: KeyPair) : OZExternalEd25519SignerAdapter {
    val digests = mutableListOf<ByteArray>()

    override fun canSignFor(verifierAddress: String, publicKey: ByteArray): Boolean =
        publicKey.contentEquals(keypair.getPublicKey())

    override suspend fun signAuthDigest(authDigest: ByteArray, publicKey: ByteArray): ByteArray {
        digests.add(authDigest)
        return keypair.sign(authDigest)
    }
}

/**
 * An [OZRelayerClient] over a Ktor [MockEngine] that answers every submission with
 * [responseBody]. Request payloads are recorded so tests can assert which relayer mode the
 * submission used and what it carried.
 */
internal class MockRelayer(responseBody: String) {
    val requestBodies = mutableListOf<String>()

    val client: OZRelayerClient

    init {
        val engine = MockEngine { request ->
            requestBodies.add(request.body.toByteArray().decodeToString())
            respond(
                content = ByteReadChannel(responseBody),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        client = OZRelayerClient(
            relayerUrl = "https://relayer.example.com",
            injectedClient = HttpClient(engine) {
                install(ContentNegotiation) {
                    json(Json { ignoreUnknownKeys = true; isLenient = true })
                }
            }
        )
    }

    /** The single recorded payload, parsed as a JSON object. */
    fun singleRequestJson() = Json.parseToJsonElement(requestBodies.single()).jsonObject

    /** Whether the single submission used the envelope mode (`xdr`) rather than the host-function mode. */
    fun usedEnvelopeMode(): Boolean = singleRequestJson()["xdr"] != null

    /** The auth entries (base64 XDR) of the single submission, in either relayer mode. */
    fun submittedAuthXdr(): List<String> {
        val payload = singleRequestJson()
        val envelope = payload["xdr"]?.jsonPrimitive?.content
            ?: return payload["auth"]!!.jsonArray.map { it.jsonPrimitive.content }
        return envelopeAuthXdr(envelope)
    }
}

/** The auth entries (base64 XDR) of the single invoke operation in a testnet transaction envelope. */
internal fun envelopeAuthXdr(envelopeXdr: String): List<String> =
    (Transaction.fromEnvelopeXdr(envelopeXdr, Network.TESTNET).operations.single() as InvokeHostFunctionOperation)
        .auth.map { it.toXdrBase64() }

/** The auth entries (base64 XDR) of the transaction in a `simulateTransaction` or `sendTransaction` request body. */
internal fun requestAuthXdr(requestBody: String): List<String> =
    envelopeAuthXdr(Json.parseToJsonElement(requestBody).jsonObject["params"]!!.jsonObject["transaction"]!!.jsonPrimitive.content)

/** The source account and sequence number of the transaction in a `simulateTransaction` or `sendTransaction` request body. */
internal fun requestTransactionSource(requestBody: String): Pair<String, Long> {
    val envelope = Json.parseToJsonElement(requestBody).jsonObject["params"]!!.jsonObject["transaction"]!!.jsonPrimitive.content
    val transaction = Transaction.fromEnvelopeXdr(envelope, Network.TESTNET)
    return transaction.sourceAccount to transaction.sequenceNumber
}

/**
 * Asserts that [signedXdr] holds [original] signed, entry by entry: a source-account entry
 * unchanged, and an address entry with its address, nonce and invocation, a signature and the
 * expiration [expirationLedger].
 */
internal fun assertSignedInOrder(
    original: List<SorobanAuthorizationEntryXdr>,
    signedXdr: List<String>,
    expirationLedger: UInt
) {
    assertEquals(original.size, signedXdr.size, "One signed entry per simulated entry")
    for ((entry, signedBase64) in original.zip(signedXdr)) {
        val originalCredentials = entry.credentials.addressCredentials()
        if (originalCredentials == null) {
            assertEquals(entry.toXdrBase64(), signedBase64, "A source-account entry passes unchanged")
            continue
        }
        val signed = SorobanAuthorizationEntryXdr.fromXdrBase64(signedBase64)
        val credentials = assertNotNull(signed.credentials.addressCredentials())
        assertEquals(Address.fromSCAddress(originalCredentials.address).toString(), Address.fromSCAddress(credentials.address).toString())
        assertEquals(originalCredentials.nonce, credentials.nonce)
        assertContentEquals(invocationXdr(entry.rootInvocation), invocationXdr(signed.rootInvocation))
        assertEquals(expirationLedger, credentials.signatureExpirationLedger.value)
        assertNotEquals<SCValXdr>(SCValXdr.Void(SCValTypeXdr.SCV_VOID), credentials.signature)
    }
}

/**
 * Runs [submit] for each first simulation of [firstAuths] and each re-simulation of
 * [reSimAuths], over the RPC and over a relayer, and asserts that the submission carries exactly
 * the entries the re-simulation received, which [assertSigned] checks against the first
 * simulation. [submit] records every RPC request body in the list it receives. The relayer uses
 * the envelope mode exactly when a signed entry keeps source-account credentials.
 */
internal suspend fun assertSubmitsSignedEntries(
    firstAuths: Map<String, List<SorobanAuthorizationEntryXdr>>,
    reSimAuths: Map<String, List<SorobanAuthorizationEntryXdr>>,
    submit: suspend (
        firstAuth: List<SorobanAuthorizationEntryXdr>,
        reSimAuth: List<SorobanAuthorizationEntryXdr>,
        relayer: MockRelayer?,
        bodies: MutableList<String>
    ) -> Unit,
    assertSigned: (firstAuth: List<SorobanAuthorizationEntryXdr>, signed: List<String>) -> Unit
) {
    val failures = mutableListOf<String>()
    for ((firstName, firstAuth) in firstAuths) {
        for ((reSimName, reSimAuth) in reSimAuths) {
            for (viaRelayer in listOf(false, true)) {
                try {
                    val relayer = if (viaRelayer) {
                        MockRelayer(relayerSuccessJson("e7f8091a2b3c4d5e6f708192a3b4c5d6e7f80910a1b2c3d4e5f60718293a4b5c"))
                    } else {
                        null
                    }
                    val bodies = mutableListOf<String>()
                    submit(firstAuth, reSimAuth, relayer, bodies)
                    val signed = requestAuthXdr(bodies.last { rpcRequestMethod(it) == "simulateTransaction" })
                    assertSigned(firstAuth, signed)
                    val submitted = relayer?.submittedAuthXdr()
                        ?: requestAuthXdr(bodies.last { rpcRequestMethod(it) == "sendTransaction" })
                    assertEquals(signed, submitted, "The submission carries exactly the signed entries")
                    if (relayer != null) {
                        assertEquals(
                            signed.any { SorobanAuthorizationEntryXdr.fromXdrBase64(it).credentials is SorobanCredentialsXdr.Void },
                            relayer.usedEnvelopeMode(),
                            "Envelope mode exactly when a signed entry keeps source-account credentials"
                        )
                    }
                } catch (e: Throwable) {
                    failures.add("$firstName, re-simulation with $reSimName, ${if (viaRelayer) "relayer" else "RPC"}: ${e.message}")
                }
            }
        }
    }
    assertEquals(emptyList<String>(), failures)
}

/** The XDR bytes of [invocation], for comparing invocation trees. */
internal fun invocationXdr(invocation: SorobanAuthorizedInvocationXdr): ByteArray =
    XdrWriter().also { invocation.encode(it) }.toByteArray()

/** [this] entry with its address credential carrying [nonce]. */
internal fun SorobanAuthorizationEntryXdr.withNonce(nonce: Long): SorobanAuthorizationEntryXdr =
    copy(credentials = SorobanCredentialsXdr.Address((credentials as SorobanCredentialsXdr.Address).value.copy(nonce = Int64Xdr(nonce))))

/** [this] entry with its address credential naming [address]. */
internal fun SorobanAuthorizationEntryXdr.withCredentialAddress(address: SCAddressXdr): SorobanAuthorizationEntryXdr =
    copy(credentials = SorobanCredentialsXdr.Address((credentials as SorobanCredentialsXdr.Address).value.copy(address = address)))

// ---------------------------------------------------------------------------
// Mock HTTP client builders
// ---------------------------------------------------------------------------

/** Creates an [HttpClient] that answers every request with [responseBody]. */
internal fun createMockClient(
    responseBody: String,
    statusCode: HttpStatusCode = HttpStatusCode.OK,
    contentType: String = "application/json"
): HttpClient {
    return HttpClient(MockEngine) {
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true; isLenient = true })
        }
        engine {
            addHandler {
                respond(
                    content = responseBody,
                    status = statusCode,
                    headers = headersOf(HttpHeaders.ContentType, contentType)
                )
            }
        }
    }
}

/** Creates an [HttpClient] that throws [exception] instead of answering a request. */
internal fun createThrowingMockClient(exception: Throwable): HttpClient {
    return HttpClient(MockEngine) {
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true; isLenient = true })
        }
        engine {
            addHandler {
                throw exception
            }
        }
    }
}

// ---------------------------------------------------------------------------
// SCVal inspection
// ---------------------------------------------------------------------------

/**
 * Extracts the symbol name from a Sym SCValXdr.
 */
internal fun extractSymbolName(scVal: SCValXdr): String {
    assertIs<SCValXdr.Sym>(scVal)
    return (scVal as SCValXdr.Sym).value.value
}

/**
 * Encodes an SCValXdr to its hex string representation.
 */
internal fun encodeToXdrHex(scVal: SCValXdr): String {
    val writer = XdrWriter()
    scVal.encode(writer)
    return writer.toByteArray().toHexString()
}

/**
 * Asserts that the keys of the given map entries are in strictly ascending host
 * ScMap key order, as defined by [compareScValHostOrder].
 */
internal fun assertKeysAreInHostOrder(entries: List<SCMapEntryXdr>) {
    for (i in 0 until entries.size - 1) {
        assertTrue(
            compareScValHostOrder(entries[i].key, entries[i + 1].key) < 0,
            "Key at index $i must precede key at index ${i + 1} in host order"
        )
    }
}

/**
 * Converts a ByteArray to a lowercase hex string.
 */
private fun ByteArray.toHexString(): String {
    return joinToString("") { byte ->
        (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
    }
}

// ---------------------------------------------------------------------------
// Signer and invocation fixtures
// ---------------------------------------------------------------------------

/** A well-formed uncompressed secp256r1 public key with deterministic coordinate bytes. */
internal fun secp256r1Key(): ByteArray {
    val key = ByteArray(SmartAccountConstants.SECP256R1_PUBLIC_KEY_SIZE)
    key[0] = SmartAccountConstants.UNCOMPRESSED_PUBKEY_PREFIX
    for (i in 1 until key.size) key[i] = (i % 256).toByte()
    return key
}

/** A single-level `transfer` invocation on [contractAddress] taking no arguments. */
internal fun createTestInvocation(contractAddress: String): SorobanAuthorizedInvocationXdr {
    val scAddress = Address(contractAddress).toSCAddress()
    return SorobanAuthorizedInvocationXdr(
        function = SorobanAuthorizedFunctionXdr.ContractFn(
            InvokeContractArgsXdr(
                contractAddress = scAddress,
                functionName = SCSymbolXdr("transfer"),
                args = emptyList()
            )
        ),
        subInvocations = emptyList()
    )
}

/** An [OZDeployerSigner] that records the entries it receives and signs them with [keyPair] unless [respond] answers. */
internal class KeyPairDeployerSigner(
    private val keyPair: KeyPair,
    var respond: (suspend (entryXdr: String) -> String)? = null
) : OZDeployerSigner {
    override val address: String = keyPair.getAccountId()
    val calls = mutableListOf<String>()

    override suspend fun signAuthEntry(entryXdr: String): String {
        calls.add(entryXdr)
        return respond?.invoke(entryXdr) ?: sign(entryXdr)
    }

    /** Signs [entryXdr] on testnet with each of [keys] in turn, at [expiration] or else the one the entry holds. */
    suspend fun sign(entryXdr: String, keys: List<KeyPair> = listOf(keyPair), expiration: Long? = null): String {
        var entry = SorobanAuthorizationEntryXdr.fromXdrBase64(entryXdr)
        val until = expiration ?: assertNotNull(entry.credentials.addressCredentials()).signatureExpirationLedger.value.toLong()
        for (key in keys) entry = Auth.authorizeEntry(entry, key, until, Network.TESTNET)
        return entry.toXdrBase64()
    }
}

// ---------------------------------------------------------------------------
// Passkey connect world
// ---------------------------------------------------------------------------

/** The account build of the test configs, in hex. */
internal const val TEST_ACCOUNT_WASM = "1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a"

/** The WebAuthn verifier of the test configs. */
internal const val TEST_VERIFIER = "CAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD2KM"

/** An uncompressed P-256 key on the curve: the generator point. */
internal val TEST_PASSKEY_PUBLIC_KEY: ByteArray = Util.hexToBytes(
    "04" + "6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296" +
        "4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5"
)

/** The External signer of [verifier] with [publicKey] followed by [credentialId], as the contract encodes it. */
internal fun passkeySignerScVal(publicKey: ByteArray, credentialId: ByteArray, verifier: String = TEST_VERIFIER): SCValXdr =
    Scv.toVec(listOf(Scv.toSymbol("External"), Scv.toAddress(Address(verifier).toSCAddress()), Scv.toBytes(publicKey + credentialId)))

/** A Default context rule with every field of the contract's struct, as `get_context_rule` returns it. */
internal fun contextRuleScVal(signers: List<SCValXdr>, validUntil: UInt? = null, id: UInt = 0u): SCValXdr =
    SCValXdr.Map(SCMapXdr(listOf(
        "context_type" to Scv.toVec(listOf(Scv.toSymbol("Default"))),
        "id" to Scv.toUint32(id),
        "name" to Scv.toString("default"),
        "policies" to Scv.toVec(emptyList()),
        "policy_ids" to Scv.toVec(emptyList()),
        "signer_ids" to Scv.toVec(signers.indices.map { Scv.toUint32(it.toUInt()) }),
        "signers" to Scv.toVec(signers),
        "valid_until" to (validUntil?.let { Scv.toUint32(it) } ?: Scv.toVoid())
    ).map { (key, value) -> SCMapEntryXdr(Scv.toSymbol(key), value) }))

/**
 * A wallet creation transaction: its envelope, its hash, the hash of the envelope (a fee bump's
 * own hash, otherwise [hash]) and the contract it creates.
 */
internal class CreationTx(val envelopeXdr: String, val hash: String, val contractId: String, val outerHash: String = hash)

/**
 * Builds a transaction of [deployer] whose single operation creates a wallet with CreateContractV2:
 * the salt of [saltCredentialId], [wasm], and the constructor arguments [signers] and [policies].
 * The operation is repeated [copies] times. With [feeBump] the transaction is wrapped in a fee
 * bump: [CreationTx.hash] is the inner hash and [CreationTx.outerHash] the fee bump's.
 */
internal suspend fun creationTx(
    deployer: KeyPair,
    credentialId: ByteArray,
    publicKey: ByteArray = TEST_PASSKEY_PUBLIC_KEY,
    wasm: String = TEST_ACCOUNT_WASM,
    signers: List<SCValXdr> = listOf(passkeySignerScVal(publicKey, credentialId)),
    policies: SCValXdr = SCValXdr.Map(SCMapXdr(emptyList())),
    saltCredentialId: ByteArray = credentialId,
    constructorArgs: List<SCValXdr> = listOf(Scv.toVec(signers), policies),
    feeBump: Boolean = false,
    asCreateContractV1: Boolean = false,
    copies: Int = 1
): CreationTx {
    val preimage = ContractIDPreimageXdr.FromAddress(
        ContractIDPreimageFromAddressXdr(
            Address(deployer.getAccountId()).toSCAddress(),
            Uint256Xdr(SmartAccountUtils.getContractSalt(saltCredentialId))
        )
    )
    val executable = ContractExecutableXdr.WasmHash(HashXdr(Util.hexToBytes(wasm)))
    val hostFunction = if (asCreateContractV1) {
        HostFunctionXdr.CreateContract(CreateContractArgsXdr(preimage, executable))
    } else {
        HostFunctionXdr.CreateContractV2(CreateContractArgsV2Xdr(preimage, executable, constructorArgs))
    }
    val transaction = TransactionBuilder(Account(deployer.getAccountId(), 1L), Network.TESTNET)
        .setBaseFee(100L)
        .addOperations(List(copies) { InvokeHostFunctionOperation(hostFunction, emptyList()) })
        .setTimeout(300L)
        .build()
    val contractId = SmartAccountUtils.deriveContractAddress(
        saltCredentialId, deployer.getAccountId(), Network.TESTNET.networkPassphrase
    )
    if (!feeBump) return CreationTx(transaction.toEnvelopeXdrBase64(), transaction.hashHex(), contractId)
    val bump = FeeBumpTransactionBuilder(transaction).setFeeSource(deployer.getAccountId()).setFee(1_000_000L).build()
    return CreationTx(bump.toEnvelopeXdrBase64(), transaction.hashHex(), contractId, bump.hashHex())
}

/**
 * A testnet of one passkey's wallets for the connect path: a Soroban RPC, a Horizon server and an
 * indexer over Ktor MockEngines, answering from the maps below. Every request is recorded in
 * [calls] as `rpc:<method>`, `rpc:simulate:<function>`, `horizon` or `indexer`.
 */
internal class ConnectWorld(val latestLedger: Long = 1000) {
    /** Contracts on chain and the WASM hash each runs. */
    val instances = mutableMapOf<String, String>()

    /** Answers of `get_context_rule` by contract and rule ID: a rule ScVal, a host error text, or a whole JSON-RPC body starting with `{`. */
    val rules = mutableMapOf<Pair<String, UInt>, Any>()

    /** The `verify` simulation answer: a result ScVal, or a host error text. */
    var verifyAnswer: Any = Scv.toBoolean(true)

    /** A restore preamble the `verify` simulation reports with its result. */
    var verifyRestorePreamble = false

    /** `getTransaction` results by hash; a missing hash is NOT_FOUND. */
    val rpcTransactions = mutableMapOf<String, String>()

    /** Horizon answers by hash: status and body; a missing hash is 404. */
    val horizonTransactions = mutableMapOf<String, Pair<Int, String>>()

    /** A failure the Horizon client raises instead of answering. */
    var horizonFailure: Throwable? = null

    /** The indexer's answer body, or null for HTTP 500. */
    var indexerAnswer: String? = null

    val calls = mutableListOf<String>()

    /** The `verify` simulations' arguments: signature payload, key data, signature data. */
    val verifyArguments = mutableListOf<List<SCValXdr>>()

    val sorobanServer = SorobanServer("https://soroban-testnet.stellar.org", buildMockHttpClient(MockEngine { request ->
        val body = request.body.toByteArray().decodeToString()
        respond(ByteReadChannel(rpcAnswer(body)), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
    }))

    val horizonServer = HorizonServer("https://horizon-testnet.stellar.org", buildMockHttpClient(MockEngine { request ->
        calls.add("horizon")
        horizonFailure?.let { throw it }
        val (status, body) = horizonTransactions[request.url.encodedPath.substringAfterLast('/')]
            ?: (404 to """{"status":404,"title":"Resource Missing"}""")
        respond(ByteReadChannel(body), HttpStatusCode.fromValue(status), headersOf(HttpHeaders.ContentType, "application/json"))
    }))

    val indexerClient = OZIndexerClient("https://indexer.example.com", injectedClient = buildMockHttpClient(MockEngine { _ ->
        calls.add("indexer")
        val answer = indexerAnswer
        respond(
            ByteReadChannel(answer ?: "unavailable"),
            if (answer == null) HttpStatusCode.InternalServerError else HttpStatusCode.OK,
            headersOf(HttpHeaders.ContentType, "application/json")
        )
    }))

    /** A kit over this world; [indexer] and [horizon] false leave the client out. */
    fun kit(config: OZSmartAccountConfig, indexer: Boolean = true, horizon: Boolean = true): OZSmartAccountKit =
        OZSmartAccountKit.createWithServer(
            config, sorobanServer, indexerClient = indexerClient.takeIf { indexer },
            horizonServer = horizonServer.takeIf { horizon }
        )

    /**
     * Puts the creation of [creation] on chain: the instance, its RPC transaction in [ledger] under
     * both its hashes, and rule 0 holding [signers].
     */
    fun land(creation: CreationTx, signers: List<SCValXdr>, ledger: Long = 900, wasm: String = TEST_ACCOUNT_WASM) {
        instances[creation.contractId] = wasm
        rpcTransactions[creation.hash] = rpcTransactionJson(creation.envelopeXdr, ledger)
        rpcTransactions[creation.outerHash] = rpcTransactionJson(creation.envelopeXdr, ledger)
        rules[creation.contractId to 0u] = contextRuleScVal(signers)
    }

    fun rpcTransactionJson(envelopeXdr: String, ledger: Long, status: String = "SUCCESS"): String =
        """{"jsonrpc":"2.0","id":"t","result":{"status":"$status","envelopeXdr":"$envelopeXdr","ledger":$ledger,""" +
            """"latestLedger":$latestLedger,"latestLedgerCloseTime":1700000010,"oldestLedger":1,""" +
            """"oldestLedgerCloseTime":1699990000,"createdAt":1700000000}}"""

    fun horizonTransactionJson(hash: String, envelopeXdr: String, ledger: Long, successful: Boolean = true): String =
        """{"id":"$hash","paging_token":"1","successful":$successful,"hash":"$hash","ledger":$ledger,""" +
            """"created_at":"2026-01-01T00:00:00Z","source_account":"GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7",""" +
            """"source_account_sequence":"1","fee_account":"GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7",""" +
            """"fee_charged":"100","max_fee":"100","operation_count":1,"envelope_xdr":"$envelopeXdr",""" +
            """"result_xdr":"AAAAAAAAAGQAAAAAAAAAAA==","result_meta_xdr":"","fee_meta_xdr":"","memo_type":"none",""" +
            """"signatures":[],"_links":{"self":{"href":""},"account":{"href":""},"ledger":{"href":""},""" +
            """"operations":{"href":""},"effects":{"href":""},"precedes":{"href":""},"succeeds":{"href":""},""" +
            """"transaction":{"href":""}}}"""

    /** A schema-2 indexer answer for [credentialId] listing [contracts] (JSON objects). */
    fun indexerJson(
        credentialId: ByteArray,
        contracts: List<String>,
        complete: Boolean = true,
        indexedThroughLedger: Long = latestLedger,
        reasons: String? = null
    ): String = """{"schema":2,"complete":$complete,"indexed_through_ledger":$indexedThroughLedger,""" +
        """"credentialId":"${Util.bytesToHex(credentialId)}","count":${contracts.size},"contracts":[${contracts.joinToString(",")}]""" +
        (reasons?.let { ""","incompleteReasons":$it""" } ?: "") + "}"

    /** A complete candidate claiming [creation] in [ledger]. */
    fun candidateJson(
        creation: CreationTx,
        ledger: Long = 900,
        wasm: String = TEST_ACCOUNT_WASM,
        extra: String = "",
        hash: String = creation.hash
    ): String =
        """{"contract_id":"${creation.contractId}","context_rule_count":1,"external_signer_count":1,""" +
            """"delegated_signer_count":0,"native_signer_count":0,"first_seen_ledger":$ledger,"last_seen_ledger":$ledger,""" +
            """"context_rule_ids":[0],"birth_wasm_hash":"$wasm","creation_transaction_hash":"$hash",""" +
            """"creation_ledger":$ledger,"current_wasm_hash":"$wasm","derived_address":true,"collision":false,""" +
            """"incomplete":false$extra}"""

    private fun rpcAnswer(body: String): String {
        val request = Json.parseToJsonElement(body).jsonObject
        val method = request["method"]!!.jsonPrimitive.content
        val params = request["params"]?.jsonObject
        return when (method) {
            "getLedgerEntries" -> {
                calls.add("rpc:getLedgerEntries")
                val key = LedgerKeyXdr.fromXdrBase64(params!!["keys"]!!.jsonArray[0].jsonPrimitive.content) as LedgerKeyXdr.ContractData
                val contract = Address.fromSCAddress(key.value.contract).toString()
                instances[contract]?.let {
                    contractInstanceEntriesResponseJson(contract, ContractExecutableXdr.WasmHash(HashXdr(Util.hexToBytes(it))), latestLedger)
                } ?: """{"jsonrpc":"2.0","id":"t","result":{"entries":[],"latestLedger":$latestLedger}}"""
            }
            "getTransaction" -> {
                calls.add("rpc:getTransaction")
                rpcTransactions[params!!["hash"]!!.jsonPrimitive.content]
                    ?: """{"jsonrpc":"2.0","id":"t","result":{"status":"NOT_FOUND","latestLedger":$latestLedger,""" +
                    """"latestLedgerCloseTime":1700000010,"oldestLedger":1,"oldestLedgerCloseTime":1699990000}}"""
            }
            "simulateTransaction" -> {
                val envelope = TransactionEnvelopeXdr.fromXdrBase64(params!!["transaction"]!!.jsonPrimitive.content) as TransactionEnvelopeXdr.V1
                val invoke = ((envelope.value.tx.operations.single().body as OperationBodyXdr.InvokeHostFunctionOp)
                    .value.hostFunction as HostFunctionXdr.InvokeContract).value
                val function = invoke.functionName.value
                calls.add("rpc:simulate:$function")
                val answer = when (function) {
                    "get_context_rule" -> rules[Address.fromSCAddress(invoke.contractAddress).toString() to
                        (invoke.args.single() as SCValXdr.U32).value.value] ?: "HostError: Error(Contract, #3000)"
                    "verify" -> { verifyArguments.add(invoke.args); verifyAnswer }
                    else -> error("unexpected simulation of $function")
                }
                simulationJson(answer, restorePreamble = function == "verify" && verifyRestorePreamble)
            }
            else -> error("unexpected RPC method $method")
        }
    }

    private fun simulationJson(answer: Any, restorePreamble: Boolean): String = when {
        answer is String && answer.startsWith("{") -> answer
        else -> scValOrErrorJson(answer, restorePreamble)
    }

    private fun scValOrErrorJson(answer: Any, restorePreamble: Boolean): String = when (answer) {
        is SCValXdr -> {
            val preamble = if (restorePreamble) {
                ""","restorePreamble":{"transactionData":"${buildMinimalSorobanData().toXdrBase64()}","minResourceFee":"1"}"""
            } else ""
            """{"jsonrpc":"2.0","id":"t","result":{"transactionData":"${buildMinimalSorobanData().toXdrBase64()}",""" +
                """"minResourceFee":"100","results":[{"auth":[],"xdr":"${answer.toXdrBase64()}"}],"latestLedger":$latestLedger$preamble}}"""
        }
        else -> """{"jsonrpc":"2.0","id":"t","result":{"error":${Json.encodeToString(String.serializer(), answer.toString())},"latestLedger":$latestLedger}}"""
    }
}
