//
//  OZIndexerClient.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount.oz
import com.soneso.stellar.sdk.smartaccount.core.*

import com.soneso.stellar.sdk.HttpTimeouts
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.isFatal
import com.soneso.stellar.sdk.readErrorBodyOrFallback
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// MARK: - Response Models

/**
 * Response from looking up a credential ID in the indexer, a schema-2 answer.
 *
 * Contains the credential ID, all contracts where this credential is registered as a signer,
 * and the total count of contracts. Every listed contract is an unverified candidate: any
 * wallet that holds the passkey as a signer is listed.
 *
 * @property credentialId The credential ID the indexer answered for, in hex
 * @property contracts The candidate contracts
 * @property count The number of candidate contracts
 * @property schema The answer schema version, 2
 * @property complete Whether the indexer scanned completely and confirmed every candidate
 *   through the RPC
 * @property indexedThroughLedger The latest ledger the answer reflects
 * @property incompleteReasons Why the answer is incomplete (`reducer_errors`, `index_behind`);
 *   null when [complete] is true or the indexer names no reason
 */
@Serializable
data class CredentialLookupResponse(
    // Indexer's JSON uses the JS variable name (camelCase) at the top level,
    // even though the inner contracts use snake_case column names.
    val credentialId: String,
    val contracts: List<IndexedContractSummary>,
    val count: Int,
    val schema: Int,
    val complete: Boolean,
    @SerialName("indexed_through_ledger")
    val indexedThroughLedger: Long,
    val incompleteReasons: List<String>? = null
)

/**
 * Response from looking up a signer address in the indexer.
 *
 * Contains the signer address, all contracts where this address is registered as a signer,
 * and the total count of contracts.
 */
@Serializable
data class AddressLookupResponse(
    // Same camelCase top-level convention as CredentialLookupResponse.
    val signerAddress: String,
    val contracts: List<IndexedContractSummary>,
    val count: Int
)

/**
 * Response containing full details of a smart account contract.
 *
 * Includes the contract ID, summary information, and all context rules with their signers and policies.
 */
@Serializable
data class ContractDetailsResponse(
    // Indexer returns the top-level keys in camelCase (JS variable names);
    // only the inner fields use snake_case (SQL column names).
    val contractId: String,
    val summary: IndexedContractSummary,
    val contextRules: List<IndexedContextRule>
)

/**
 * Summary information about a smart account contract.
 *
 * Contains aggregate counts and metadata about signers, policies, and context rules. A credential
 * lookup adds the creation facts of the candidate, each null when the indexer does not report it.
 *
 * @property birthWasmHash The WASM hash of the creation transaction, in hex
 * @property creationTransactionHash The hash of the transaction that created the contract
 * @property creationLedger The ledger of the creation
 * @property currentWasmHash The WASM hash the contract runs, as the indexer confirmed it
 * @property derivedAddress Whether the address matches the indexer's configured deployer and the
 *   credential's salt
 * @property collision Whether derived and non-derived candidates coexist in the answer
 * @property incomplete Whether a fact about this candidate is unavailable
 * @property incompleteReasons Why the candidate is incomplete; present only when [incomplete] is
 *   true
 */
@Serializable
data class IndexedContractSummary(
    @SerialName("contract_id")
    val contractId: String,
    @SerialName("context_rule_count")
    val contextRuleCount: Int,
    @SerialName("external_signer_count")
    val externalSignerCount: Int,
    @SerialName("delegated_signer_count")
    val delegatedSignerCount: Int,
    @SerialName("native_signer_count")
    val nativeSignerCount: Int,
    @SerialName("first_seen_ledger")
    val firstSeenLedger: Int,
    @SerialName("last_seen_ledger")
    val lastSeenLedger: Int,
    @SerialName("context_rule_ids")
    val contextRuleIds: List<Int>,
    @SerialName("birth_wasm_hash")
    val birthWasmHash: String? = null,
    @SerialName("creation_transaction_hash")
    val creationTransactionHash: String? = null,
    @SerialName("creation_ledger")
    val creationLedger: Long? = null,
    @SerialName("current_wasm_hash")
    val currentWasmHash: String? = null,
    @SerialName("derived_address")
    val derivedAddress: Boolean? = null,
    val collision: Boolean? = null,
    val incomplete: Boolean? = null,
    val incompleteReasons: List<String>? = null
)

/**
 * A context rule within a smart account contract.
 *
 * Defines authorization requirements (signers and policies) for a specific context
 * (e.g., "Default" or "Call Token Contract X").
 */
@Serializable
data class IndexedContextRule(
    @SerialName("context_rule_id")
    val contextRuleId: Int,
    val signers: List<IndexedSigner>,
    val policies: List<IndexedPolicy>
)

/**
 * A signer within a context rule.
 *
 * Can be an external signer (WebAuthn/passkey with credential ID), a delegated
 * signer (Stellar address), or a native signer.
 */
@Serializable
data class IndexedSigner(
    @SerialName("signer_type")
    val signerType: String,  // "External", "Delegated", or "Native"
    @SerialName("signer_address")
    val signerAddress: String? = null,
    @SerialName("credential_id")
    val credentialId: String? = null
)

/**
 * A policy attached to a context rule.
 *
 * Policies enforce additional authorization requirements beyond signature verification
 * (e.g., spending limits, time locks, threshold requirements).
 */
@Serializable
data class IndexedPolicy(
    @SerialName("policy_address")
    val policyAddress: String,
    @SerialName("install_params")
    val installParams: JsonElement? = null  // Can be any JSON structure
)

/**
 * Response from the indexer stats endpoint.
 *
 * Contains aggregate statistics about the indexer state including total contracts,
 * credentials, and event type breakdowns.
 */
@Serializable
data class IndexerStatsResponse(
    val stats: IndexerStats
)

/**
 * Statistics about the indexer state.
 */
@Serializable
data class IndexerStats(
    @SerialName("total_events")
    val totalEvents: Long,
    @SerialName("unique_contracts")
    val uniqueContracts: Long,
    @SerialName("unique_credentials")
    val uniqueCredentials: Long,
    @SerialName("first_ledger")
    val firstLedger: Long,
    @SerialName("last_ledger")
    val lastLedger: Long,
    @SerialName("eventTypes")
    val eventTypes: List<EventTypeCount>
)

/**
 * Count of events by type.
 */
@Serializable
data class EventTypeCount(
    @SerialName("event_type")
    val eventType: String,
    val count: Long
)

/**
 * Response from the health check endpoint.
 */
@Serializable
data class HealthCheckResponse(
    val status: String
)

// MARK: - Indexer Client

/**
 * Client for interacting with the OpenZeppelin Smart Account indexer service.
 *
 * A public suspend call whose coroutine is cancelled ends with
 * [kotlin.coroutines.cancellation.CancellationException].
 *
 * The indexer maps WebAuthn credential IDs and signer addresses to deployed smart account
 * contract addresses. The contracts a lookup returns stay unverified until a connect to one of
 * them succeeds.
 *
 * Example usage:
 * ```kotlin
 * val client = OZIndexerClient(indexerUrl = "https://indexer.example.com")
 *
 * // Look up contracts by credential ID
 * val credentialResponse = client.lookupByCredentialId("abc123...")
 * println("Found ${credentialResponse.count} contracts")
 *
 * // Look up contracts by signer address
 * val addressResponse = client.lookupByAddress("GABC123...")
 * println("Signer is registered in ${addressResponse.count} contracts")
 *
 * // Get full contract details
 * val contractDetails = client.getContract("CABC123...")
 * println("Contract has ${contractDetails.contextRules.size} context rules")
 * ```
 *
 * @param indexerUrl The indexer endpoint URL (trailing slashes are stripped)
 * @param timeoutMs Request timeout in milliseconds
 * @param injectedClient Optional custom HTTP client for testing
 * @throws ConfigurationException.InvalidConfig if the URL is blank or does not use HTTPS
 *   (http://localhost is permitted for development).
 */
class OZIndexerClient(
    indexerUrl: String,
    timeoutMs: Long = OZConstants.DEFAULT_INDEXER_TIMEOUT_MS,
    private val injectedClient: HttpClient? = null
) : AutoCloseable {
    private val baseUrl: String

    init {
        requireSecureEndpointUrl(indexerUrl, "Indexer")
        baseUrl = indexerUrl.trimEnd('/')
    }

    /**
     * Persistent HTTP client for production use. Closed by [close].
     * When [injectedClient] is provided (testing), that client is used instead.
     */
    private val ownedClient: HttpClient = createHttpClient(timeoutMs)

    /**
     * The effective HTTP client used for requests.
     */
    private val effectiveClient: HttpClient get() = injectedClient ?: ownedClient

    companion object {
        private const val HEALTH_STATUS_OK = "ok"

        /** Response-level reasons of a schema-2 credential lookup. */
        internal const val REASON_REDUCER_ERRORS = "reducer_errors"
        internal const val REASON_INDEX_BEHIND = "index_behind"
        private val LOOKUP_REASONS = setOf(REASON_REDUCER_ERRORS, REASON_INDEX_BEHIND)

        /** Candidate-level reasons of a schema-2 credential lookup. */
        private val CANDIDATE_REASONS = setOf(
            "missing_birth", "rpc_unchecked", "signer_unconfirmed",
            "instance_missing", "wasm_unresolved", "inconsistent_creation_ledger"
        )

        private val answerJson = Json { ignoreUnknownKeys = true; isLenient = true }
        private val POSITIVE_INTEGER = Regex("[1-9][0-9]*")
        private val NON_NEGATIVE_INTEGER = Regex("0|[1-9][0-9]*")

        /** Candidate fields smart-account-kit reads as JSON booleans only. */
        private val CANDIDATE_BOOLEANS = listOf("incomplete", "derived_address", "collision")

        /**
         * Default indexer URLs by network passphrase.
         *
         * Default indexer endpoints for known Stellar networks. Used as defaults
         * when no custom indexer URL is provided.
         */
        val DEFAULT_INDEXER_URLS: Map<String, String> = mapOf(
            Network.TESTNET.networkPassphrase to "https://testnet.mercurydata.app/rest/smart-account-indexer",
            Network.PUBLIC.networkPassphrase to "https://mainnet.mercurydata.app/rest/smart-account-indexer"
        )

        /**
         * Returns the default indexer URL for a given network passphrase.
         *
         * @param networkPassphrase The Stellar network passphrase
         * @return The default indexer URL, or null if no default is configured for this network
         */
        fun getDefaultUrl(networkPassphrase: String): String? = DEFAULT_INDEXER_URLS[networkPassphrase]

        /**
         * Creates an OZIndexerClient for a specific network using the default indexer URL.
         *
         * Uses the default indexer endpoint for known networks (testnet and mainnet).
         * Returns null if no default URL is configured for the network.
         *
         * @param networkPassphrase The Stellar network passphrase
         * @param timeoutMs Optional request timeout in milliseconds
         * @return An OZIndexerClient configured for the network, or null if no default URL exists
         *
         * Example:
         * ```kotlin
         * val client = OZIndexerClient.forNetwork("Test SDF Network ; September 2015")
         * if (client != null) {
         *     val contracts = client.lookupByCredentialId(credentialId)
         * }
         * ```
         */
        fun forNetwork(
            networkPassphrase: String,
            timeoutMs: Long = OZConstants.DEFAULT_INDEXER_TIMEOUT_MS
        ): OZIndexerClient? {
            val url = getDefaultUrl(networkPassphrase) ?: return null
            return OZIndexerClient(url, timeoutMs)
        }
    }

    /**
     * Creates an HTTP client configured for indexer requests.
     *
     * @param timeoutMs Request timeout in milliseconds
     * @return Configured HttpClient instance
     */
    private fun createHttpClient(timeoutMs: Long): HttpClient = HttpClient {
        // No client-identification headers here: custom headers force a CORS preflight in
        // browsers, and indexer providers (including the default Mercury endpoints) only
        // allowlist standard headers, which would block every request from the web target.
        install(ContentNegotiation) {
            json(Json {
                ignoreUnknownKeys = true
                isLenient = true
                prettyPrint = false
                encodeDefaults = false
            })
        }
        install(HttpTimeout) {
            requestTimeoutMillis = timeoutMs
            connectTimeoutMillis = minOf(timeoutMs, HttpTimeouts.CONNECT_TIMEOUT_MS)
        }
    }

    /**
     * Looks up smart account contracts by WebAuthn credential ID.
     *
     * Queries the indexer for all smart account contracts where the specified credential ID
     * is registered as an external signer in any context rule. The answer must be a valid
     * schema-2 answer: schema 2, a completeness flag, an indexed-through ledger of at least 1,
     * the requested credential ID, a count equal to the number of contracts, and reason lists
     * from the schema's closed sets. The listed contracts are unverified candidates.
     *
     * @param credentialId The credential ID to look up (base64url-encoded, no padding).
     *                     Will be converted to hex for the API call.
     * @return A response containing the credential ID, matching contracts, and count.
     * @throws ValidationException.InvalidInput if the credential ID is not valid base64url.
     * @throws IndexerException.RequestFailed if the request fails or the answer is not a valid
     *   schema-2 answer.
     * @throws IndexerException.Timeout if the request times out.
     */
    suspend fun lookupByCredentialId(credentialId: String): CredentialLookupResponse = try {
        lookupSchema2(credentialId)
    } catch (e: InvalidIndexerAnswer) {
        throw IndexerException.requestFailed("Indexer returned an invalid schema-2 credential response: ${e.message}", e)
    }

    /**
     * Looks up [credentialId] like [lookupByCredentialId] and throws [InvalidIndexerAnswer] for an
     * answer that is not a valid schema-2 answer, so a caller can tell it from a failed request.
     */
    internal suspend fun lookupSchema2(credentialId: String): CredentialLookupResponse {
        currentCoroutineContext().ensureActive()
        val hexCredentialId = base64UrlToHex(credentialId)
        val body: String = performRequest("$baseUrl/api/lookup/$hexCredentialId")
        val response = try {
            val answer = Json.parseToJsonElement(body) as? JsonObject ?: throw InvalidIndexerAnswer("the answer is no JSON object")
            requireSchema2Primitives(answer)
            answerJson.decodeFromJsonElement(CredentialLookupResponse.serializer(), answer)
        } catch (e: IllegalArgumentException) {
            throw InvalidIndexerAnswer(e.message ?: "the answer does not decode")
        }
        requireSchema2(response, hexCredentialId)
        return response
    }

    /**
     * Looks up smart account contracts by signer address.
     *
     * Queries the indexer for all smart account contracts where the specified address
     * is registered as a delegated signer in any context rule.
     *
     * @param address The signer address to look up (G... or C... format).
     * @return A response containing the signer address, matching contracts, and count.
     * @throws ValidationException.InvalidAddress if the address format is invalid.
     * @throws IndexerException.RequestFailed if the request fails.
     * @throws IndexerException.Timeout if the request times out.
     */
    suspend fun lookupByAddress(address: String): AddressLookupResponse {
        currentCoroutineContext().ensureActive()
        requireStellarAddress(address, "address")

        val url = "$baseUrl/api/lookup/address/$address"
        return performRequest(url)
    }

    /**
     * Gets detailed information about a smart account contract.
     *
     * Retrieves full contract details including summary information and all context rules
     * with their signers and policies.
     *
     * @param contractId The contract ID to query (C... format).
     * @return A response containing the contract ID, summary, and all context rules.
     * @throws ValidationException.InvalidAddress if the contract ID format is invalid.
     * @throws IndexerException.RequestFailed if the request fails.
     * @throws IndexerException.Timeout if the request times out.
     */
    suspend fun getContract(contractId: String): ContractDetailsResponse {
        currentCoroutineContext().ensureActive()
        requireContractAddress(contractId, "contractId")

        val url = "$baseUrl/api/contract/$contractId"
        return performRequest(url)
    }

    /**
     * Gets statistics from the indexer.
     *
     * Retrieves aggregate statistics about the indexer state including:
     * - Total number of events processed
     * - Number of unique contracts indexed
     * - Number of unique credentials indexed
     * - Ledger range (first and last seen)
     * - Breakdown of events by type
     *
     * Useful for debugging and monitoring indexer health.
     *
     * @return Indexer statistics
     * @throws IndexerException.RequestFailed if the request fails.
     * @throws IndexerException.Timeout if the request times out.
     */
    suspend fun getStats(): IndexerStatsResponse {
        val url = "$baseUrl/api/stats"
        return performRequest(url)
    }

    /**
     * Checks if the indexer service is healthy and reachable.
     *
     * Performs a lightweight health check by calling the root endpoint and verifying
     * the service returns a successful status.
     *
     * This method does not throw exceptions for request failures - it returns false
     * for any error condition (network failure, timeout, unhealthy response).
     * Coroutine cancellation and fatal platform errors propagate instead of being
     * reported as false.
     *
     * Note: Uses Throwable instead of Exception because on Kotlin/JS, Ktor network
     * failures throw JavaScript Error objects that map to Throwable, not Exception.
     *
     * @return true if the indexer is healthy and reachable, false otherwise
     */
    suspend fun isHealthy(): Boolean = preserveCallerCancellation {
        isHealthyInternal()
    }

    private suspend fun isHealthyInternal(): Boolean {
        return try {
            val response: HttpResponse = effectiveClient.get("$baseUrl/") {
                headers {
                    append(HttpHeaders.Accept, ContentType.Application.Json.toString())
                }
            }

            if (!response.status.isSuccess()) {
                return false
            }

            val healthCheck: HealthCheckResponse = response.body()
            healthCheck.status == HEALTH_STATUS_OK
        } catch (e: Throwable) {
            // Catches all errors including JS Error ("Fail to fetch") which is
            // a Throwable but not an Exception on Kotlin/JS.
            if (isFatal(e)) throw e
            false
        }
    }

    /**
     * Closes the owned HTTP client and releases resources.
     *
     * When an injected client was provided (testing), it is not closed —
     * the caller retains ownership. After calling close, this client
     * instance should not be used again.
     */
    override fun close() {
        ownedClient.close()
    }

    // MARK: - Private Helper Methods

    /**
     * Performs an HTTP GET request and decodes the JSON response.
     *
     * @param url The full URL to request
     * @return The decoded response object
     * @throws IndexerException.RequestFailed for non-success HTTP status or network/decoding errors
     * @throws IndexerException.Timeout if the request times out
     */
    private suspend inline fun <reified T> performRequest(url: String): T = preserveCallerCancellation {
        try {
            val response: HttpResponse = effectiveClient.get(url) {
                headers {
                    append(HttpHeaders.Accept, ContentType.Application.Json.toString())
                }
            }

            // Handle non-200 status codes
            if (!response.status.isSuccess()) {
                val errorBody = readErrorBodyOrFallback("(unable to decode response body)") { response.bodyAsText() }
                val truncatedBody = if (errorBody.length > 200) errorBody.take(200) + "..." else errorBody
                throw IndexerException.requestFailed(
                    "HTTP ${response.status.value}: $truncatedBody"
                )
            }

            response.body<T>()
        } catch (e: HttpRequestTimeoutException) {
            throw IndexerException.timeout(url, e)
        } catch (e: SmartAccountException) {
            // Re-throw SDK exceptions as-is (includes IndexerException, ValidationException)
            throw e
        } catch (e: Throwable) {
            // Throwable rather than Exception: on Kotlin/JS the HTTP engine reports
            // connectivity failures as kotlin.Error, which must surface as the
            // documented IndexerException instead of escaping unwrapped.
            if (isFatal(e)) throw e
            val errorMessage = e.message ?: e.toString()
            throw IndexerException.requestFailed(errorMessage, e)
        }
    }

    /**
     * Checks the top-level fields whose JSON type smart-account-kit checks strictly: `schema` is
     * the number 2, `complete` a boolean, and `indexed_through_ledger` and `count` integers,
     * given as numbers or, as Postgres returns big integers, as strings. A candidate's
     * `incomplete`, `derived_address` and `collision` are booleans when present.
     */
    private fun requireSchema2Primitives(answer: JsonObject) {
        fun invalid(field: String): Nothing = throw InvalidIndexerAnswer("$field is ${answer[field]}")
        val schema = answer["schema"] as? JsonPrimitive
        if (schema == null || schema.isString || schema.content != "2") invalid("schema")
        if (!isBooleanLiteral(answer["complete"])) invalid("complete")
        if (!isIntegerLiteral(answer["indexed_through_ledger"], POSITIVE_INTEGER)) invalid("indexed_through_ledger")
        if (!isIntegerLiteral(answer["count"], NON_NEGATIVE_INTEGER)) invalid("count")
        for (contract in (answer["contracts"] as? JsonArray).orEmpty()) {
            for (field in CANDIDATE_BOOLEANS) {
                val value = (contract as? JsonObject)?.get(field) ?: continue
                if (value !is JsonNull && !isBooleanLiteral(value)) throw InvalidIndexerAnswer("candidate $field is $value")
            }
        }
    }

    private fun isBooleanLiteral(value: JsonElement?): Boolean =
        value is JsonPrimitive && !value.isString && value.booleanOrNull != null

    private fun isIntegerLiteral(value: JsonElement?, pattern: Regex): Boolean =
        value is JsonPrimitive && value !is JsonNull && pattern.matches(value.content) && value.content.toLongOrNull() != null

    /** Checks the schema-2 rules of the smart-account-kit `lookupByCredentialId`. */
    private fun requireSchema2(response: CredentialLookupResponse, hexCredentialId: String) {
        fun invalid(reason: String): Nothing = throw InvalidIndexerAnswer(reason)
        if (response.credentialId.lowercase().removePrefix("0x") != hexCredentialId) {
            invalid("the answer names credential ${response.credentialId}")
        }
        if (response.count != response.contracts.size) {
            invalid("count ${response.count} for ${response.contracts.size} contracts")
        }
        val reasons = response.incompleteReasons
        if (if (response.complete) reasons != null else reasons != null && !isReasonList(reasons, LOOKUP_REASONS)) {
            invalid("incompleteReasons $reasons with complete ${response.complete}")
        }
        for (contract in response.contracts) {
            val candidateReasons = contract.incompleteReasons
            val valid = if (contract.incomplete == true) {
                candidateReasons != null && isReasonList(candidateReasons, CANDIDATE_REASONS)
            } else {
                candidateReasons == null
            }
            if (!valid) invalid("contract ${contract.contractId} has incompleteReasons $candidateReasons")
        }
    }

    private fun isReasonList(reasons: List<String>, allowed: Set<String>): Boolean =
        reasons.isNotEmpty() && reasons.all { it in allowed }

    /**
     * Converts a base64url-encoded string to hex encoding.
     *
     * The SDK stores credential IDs in base64url format (RFC 4648, no padding).
     * The indexer API expects hex encoding (no 0x prefix).
     *
     * @param base64url The base64url-encoded string (no padding)
     * @return The hex-encoded string (lowercase, no 0x prefix)
     * @throws ValidationException.InvalidInput if the input is not valid base64url
     */
    private fun base64UrlToHex(base64url: String): String {
        val bytes = try {
            Util.base64urlDecode(base64url)
        } catch (e: IllegalArgumentException) {
            throw ValidationException.InvalidInput(
                "Failed to decode base64url credential ID: $base64url"
            )
        }

        return Util.bytesToHex(bytes)
    }
}

/** An indexer answer that is not a valid schema-2 answer. */
internal class InvalidIndexerAnswer(reason: String) : Exception(reason)

/**
 * The creation of a connect target as the indexer reports it: an unverified claim that birth
 * verification checks against the creation transaction.
 */
internal class IndexedCreation(val transactionHash: String, val ledger: Long, val birthWasmHash: String)

private val HASH_HEX = Regex("[0-9a-f]{64}")

/** [value] as lowercase hex without a `0x` prefix, or null when it is no 32-byte hex hash. */
private fun normalizedHash(value: String?): String? =
    value?.lowercase()?.removePrefix("0x")?.takeIf { HASH_HEX.matches(it) }

/**
 * Takes the creation claim of [target] from a schema-2 [lookup], checking the target's candidate
 * as smart-account-kit checks each candidate. Other candidates and an index behind
 * [latestLedger] do not block, since only the target's own creation is used.
 *
 * @throws WalletException.ProvenanceUnverified for reducer errors, an incomplete answer that
 *   neither a lag nor an incomplete candidate explains, a missing, duplicate or incomplete target,
 *   or a target created after the indexed-through ledger
 * @throws WalletException.IndexerBehind when the target is missing from an answer that is behind
 */
internal fun indexedCreationOf(lookup: CredentialLookupResponse, target: String, latestLedger: Long): IndexedCreation {
    fun refuse(reason: WalletProvenanceReason, details: String): Nothing =
        throw WalletException.provenanceUnverified(target, reason, details)

    val reasons = lookup.incompleteReasons.orEmpty()
    if (OZIndexerClient.REASON_REDUCER_ERRORS in reasons) {
        refuse(WalletProvenanceReason.INDEXER_REDUCER_ERRORS, "the indexer reports reducer errors")
    }
    val behind = OZIndexerClient.REASON_INDEX_BEHIND in reasons || lookup.indexedThroughLedger < latestLedger
    if (!lookup.complete && !behind && lookup.contracts.none { it.incomplete == true }) {
        refuse(WalletProvenanceReason.INDEXER_MALFORMED, "the indexer answer is incomplete without a reason")
    }
    val candidates = lookup.contracts.filter { it.contractId == target }
    if (candidates.isEmpty()) {
        if (behind) throw WalletException.indexerBehind(target, lookup.indexedThroughLedger, latestLedger)
        refuse(WalletProvenanceReason.INDEXER_TARGET_MISSING, "the indexer does not list the wallet for this passkey")
    }
    val candidate = candidates.singleOrNull()
        ?: refuse(WalletProvenanceReason.INDEXER_TARGET_DUPLICATE, "the indexer lists the wallet ${candidates.size} times")
    val hash = normalizedHash(candidate.creationTransactionHash)
    val ledger = candidate.creationLedger
    val wasm = normalizedHash(candidate.birthWasmHash)
    if (candidate.incomplete != false || hash == null || ledger == null || ledger < 1 || wasm == null ||
        normalizedHash(candidate.currentWasmHash) == null || candidate.derivedAddress == null || candidate.collision == null
    ) {
        refuse(
            WalletProvenanceReason.INDEXER_TARGET_INCOMPLETE,
            "the indexer lists the wallet as incomplete (${candidate.incompleteReasons ?: "facts missing"})"
        )
    }
    if (ledger > lookup.indexedThroughLedger) {
        refuse(
            WalletProvenanceReason.INDEXER_TARGET_INCOMPLETE,
            "the indexer lists the creation in ledger $ledger, after the indexed-through ledger ${lookup.indexedThroughLedger}"
        )
    }
    return IndexedCreation(hash, ledger, wasm)
}
