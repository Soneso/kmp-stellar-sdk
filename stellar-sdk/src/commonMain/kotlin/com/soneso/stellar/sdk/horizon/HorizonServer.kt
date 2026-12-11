package com.soneso.stellar.sdk.horizon

import com.soneso.stellar.sdk.HttpTimeouts
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.serialization.json.Json
import com.soneso.stellar.sdk.horizon.requests.AccountsRequestBuilder
import com.soneso.stellar.sdk.isFatal
import com.soneso.stellar.sdk.readErrorBodyOrFallback

/**
 * Main class used to connect to Horizon server.
 *
 * This class provides factory methods for creating request builders to interact with
 * various Horizon API endpoints.
 *
 * @property serverUri The URI of the Horizon server
 * @property httpClient The HTTP client used for general requests (30s timeout)
 * @property submitHttpClient The HTTP client used for submitting transactions (65s timeout)
 */
class HorizonServer(
    serverUri: String,
    httpClient: HttpClient? = null,
    submitHttpClient: HttpClient? = null
) {
    companion object {
        /**
         * HORIZON_SUBMIT_TIMEOUT is a time in seconds after Horizon sends a timeout response
         * after internal txsub timeout.
         */
        const val HORIZON_SUBMIT_TIMEOUT = 60

        /** Request and socket timeout for Horizon submission, including its response grace period. */
        private const val SUBMIT_TIMEOUT_MS = (HORIZON_SUBMIT_TIMEOUT + 5) * 1_000L

        /**
         * Default JSON configuration for serialization/deserialization
         */
        val defaultJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
            prettyPrint = false
            encodeDefaults = true
        }

        /**
         * Creates a default HTTP client with standard timeout settings.
         *
         * The client is configured with:
         * - JSON content negotiation with lenient parsing
         * - Timeout settings (10s connect, 30s request/socket)
         * - Retry configuration with exponential backoff
         * - Client identification headers (X-Client-Name, X-Client-Version)
         *
         * Client identification headers help Stellar server operators track SDK usage
         * and identify SDK-specific issues.
         */
        fun createDefaultHttpClient(): HttpClient = HttpClient {
            install(ContentNegotiation) {
                json(defaultJson)
            }
            install(HttpTimeout) {
                connectTimeoutMillis = HttpTimeouts.CONNECT_TIMEOUT_MS
                requestTimeoutMillis = HttpTimeouts.REQUEST_TIMEOUT_MS
                socketTimeoutMillis = HttpTimeouts.SOCKET_TIMEOUT_MS
            }
            install(HttpRequestRetry) {
                retryOnServerErrors(maxRetries = 3)
                exponentialDelay()
            }
            install(DefaultRequest) {
                header("X-Client-Name", com.soneso.stellar.sdk.Util.CLIENT_NAME)
                header("X-Client-Version", com.soneso.stellar.sdk.Util.getSdkVersion())
            }
        }

        /**
         * Creates an HTTP client for submitting transactions with extended timeout.
         *
         * The client is configured with:
         * - JSON content negotiation with lenient parsing
         * - Extended timeout settings (10s connect, 65s request/socket for transaction submission)
         * - Retry configuration with exponential backoff
         * - Client identification headers (X-Client-Name, X-Client-Version)
         *
         * Client identification headers help Stellar server operators track SDK usage
         * and identify SDK-specific issues.
         */
        fun createSubmitHttpClient(): HttpClient = HttpClient {
            install(ContentNegotiation) {
                json(defaultJson)
            }
            install(HttpTimeout) {
                connectTimeoutMillis = HttpTimeouts.CONNECT_TIMEOUT_MS
                requestTimeoutMillis = SUBMIT_TIMEOUT_MS
                socketTimeoutMillis = SUBMIT_TIMEOUT_MS
            }
            install(HttpRequestRetry) {
                retryOnServerErrors(maxRetries = 3)
                exponentialDelay()
            }
            install(DefaultRequest) {
                header("X-Client-Name", com.soneso.stellar.sdk.Util.CLIENT_NAME)
                header("X-Client-Version", com.soneso.stellar.sdk.Util.getSdkVersion())
            }
        }
    }

    val serverUri: Url = Url(serverUri)
    val httpClient: HttpClient = httpClient ?: createDefaultHttpClient()
    val submitHttpClient: HttpClient = submitHttpClient ?: createSubmitHttpClient()

    // SEP-29 checker for memo required validation
    private val sep29Checker = Sep29Checker(this.httpClient, this.serverUri)

    /**
     * Returns a [RootRequestBuilder] instance for querying server and network information.
     *
     * The root endpoint provides information about the Horizon server and the Stellar network
     * it's connected to, including version information, protocol versions, and network passphrase.
     *
     * @return [com.soneso.stellar.sdk.horizon.requests.RootRequestBuilder] instance
     */
    fun root(): com.soneso.stellar.sdk.horizon.requests.RootRequestBuilder {
        return com.soneso.stellar.sdk.horizon.requests.RootRequestBuilder(httpClient, serverUri)
    }

    /**
     * Returns an [AccountsRequestBuilder] instance for querying accounts.
     *
     * @return [AccountsRequestBuilder] instance
     */
    fun accounts(): AccountsRequestBuilder {
        return AccountsRequestBuilder(httpClient, serverUri)
    }

    /**
     * Returns a [TransactionsRequestBuilder] instance for querying transactions.
     *
     * @return [TransactionsRequestBuilder] instance
     */
    fun transactions(): com.soneso.stellar.sdk.horizon.requests.TransactionsRequestBuilder {
        return com.soneso.stellar.sdk.horizon.requests.TransactionsRequestBuilder(httpClient, serverUri)
    }

    /**
     * Returns an [OperationsRequestBuilder] instance for querying operations.
     *
     * @return [OperationsRequestBuilder] instance
     */
    fun operations(): com.soneso.stellar.sdk.horizon.requests.OperationsRequestBuilder {
        return com.soneso.stellar.sdk.horizon.requests.OperationsRequestBuilder(httpClient, serverUri)
    }

    /**
     * Returns a [PaymentsRequestBuilder] instance for querying payment operations.
     *
     * @return [PaymentsRequestBuilder] instance
     */
    fun payments(): com.soneso.stellar.sdk.horizon.requests.PaymentsRequestBuilder {
        return com.soneso.stellar.sdk.horizon.requests.PaymentsRequestBuilder(httpClient, serverUri)
    }

    /**
     * Returns an [EffectsRequestBuilder] instance for querying effects.
     *
     * @return [EffectsRequestBuilder] instance
     */
    fun effects(): com.soneso.stellar.sdk.horizon.requests.EffectsRequestBuilder {
        return com.soneso.stellar.sdk.horizon.requests.EffectsRequestBuilder(httpClient, serverUri)
    }

    /**
     * Returns a [LedgersRequestBuilder] instance for querying ledgers.
     *
     * @return [LedgersRequestBuilder] instance
     */
    fun ledgers(): com.soneso.stellar.sdk.horizon.requests.LedgersRequestBuilder {
        return com.soneso.stellar.sdk.horizon.requests.LedgersRequestBuilder(httpClient, serverUri)
    }

    /**
     * Returns an [OffersRequestBuilder] instance for querying offers.
     *
     * @return [OffersRequestBuilder] instance
     */
    fun offers(): com.soneso.stellar.sdk.horizon.requests.OffersRequestBuilder {
        return com.soneso.stellar.sdk.horizon.requests.OffersRequestBuilder(httpClient, serverUri)
    }

    /**
     * Returns a [TradesRequestBuilder] instance for querying trades.
     *
     * @return [TradesRequestBuilder] instance
     */
    fun trades(): com.soneso.stellar.sdk.horizon.requests.TradesRequestBuilder {
        return com.soneso.stellar.sdk.horizon.requests.TradesRequestBuilder(httpClient, serverUri)
    }

    /**
     * Returns an [AssetsRequestBuilder] instance for querying assets.
     *
     * @return [AssetsRequestBuilder] instance
     */
    fun assets(): com.soneso.stellar.sdk.horizon.requests.AssetsRequestBuilder {
        return com.soneso.stellar.sdk.horizon.requests.AssetsRequestBuilder(httpClient, serverUri)
    }

    /**
     * Returns a [ClaimableBalancesRequestBuilder] instance for querying claimable balances.
     *
     * @return [ClaimableBalancesRequestBuilder] instance
     */
    fun claimableBalances(): com.soneso.stellar.sdk.horizon.requests.ClaimableBalancesRequestBuilder {
        return com.soneso.stellar.sdk.horizon.requests.ClaimableBalancesRequestBuilder(httpClient, serverUri)
    }

    /**
     * Returns a [LiquidityPoolsRequestBuilder] instance for querying liquidity pools.
     *
     * @return [LiquidityPoolsRequestBuilder] instance
     */
    fun liquidityPools(): com.soneso.stellar.sdk.horizon.requests.LiquidityPoolsRequestBuilder {
        return com.soneso.stellar.sdk.horizon.requests.LiquidityPoolsRequestBuilder(httpClient, serverUri)
    }

    /**
     * Returns an [OrderBookRequestBuilder] instance for querying order books.
     *
     * @return [OrderBookRequestBuilder] instance
     */
    fun orderBook(): com.soneso.stellar.sdk.horizon.requests.OrderBookRequestBuilder {
        return com.soneso.stellar.sdk.horizon.requests.OrderBookRequestBuilder(httpClient, serverUri)
    }

    /**
     * Returns a [StrictSendPathsRequestBuilder] instance for finding payment paths with strict send.
     *
     * Strict send paths find possible payment routes starting with a specific source asset and amount.
     * Use this when you know how much you want to send and want to find out what destinations are reachable.
     *
     * @return [StrictSendPathsRequestBuilder] instance
     */
    fun strictSendPaths(): com.soneso.stellar.sdk.horizon.requests.StrictSendPathsRequestBuilder {
        return com.soneso.stellar.sdk.horizon.requests.StrictSendPathsRequestBuilder(httpClient, serverUri)
    }

    /**
     * Returns a [StrictReceivePathsRequestBuilder] instance for finding payment paths with strict receive.
     *
     * Strict receive paths find possible payment routes to arrive at a specific destination asset and amount.
     * Use this when you know how much you want to receive and want to find out what sources can provide it.
     *
     * @return [StrictReceivePathsRequestBuilder] instance
     */
    fun strictReceivePaths(): com.soneso.stellar.sdk.horizon.requests.StrictReceivePathsRequestBuilder {
        return com.soneso.stellar.sdk.horizon.requests.StrictReceivePathsRequestBuilder(httpClient, serverUri)
    }

    /**
     * Returns a [TradeAggregationsRequestBuilder] instance for querying trade aggregations.
     *
     * Trade aggregations divide a given time range into segments and aggregate statistics about
     * trading activity for each segment. This is useful for displaying price charts and analyzing
     * trading patterns.
     *
     * All parameters are required:
     * @param baseAssetType The base asset type (native, credit_alphanum4, credit_alphanum12)
     * @param baseAssetCode The base asset code (null for native)
     * @param baseAssetIssuer The base asset issuer (null for native)
     * @param counterAssetType The counter asset type (native, credit_alphanum4, credit_alphanum12)
     * @param counterAssetCode The counter asset code (null for native)
     * @param counterAssetIssuer The counter asset issuer (null for native)
     * @param startTime Start of time range in milliseconds since epoch
     * @param endTime End of time range in milliseconds since epoch
     * @param resolution Size of each time bucket in milliseconds
     * @param offset Offset from start time for bucketing in milliseconds (default 0)
     * @return [TradeAggregationsRequestBuilder] instance
     */
    fun tradeAggregations(
        baseAssetType: String,
        baseAssetCode: String?,
        baseAssetIssuer: String?,
        counterAssetType: String,
        counterAssetCode: String?,
        counterAssetIssuer: String?,
        startTime: Long,
        endTime: Long,
        resolution: Long,
        offset: Long = 0
    ): com.soneso.stellar.sdk.horizon.requests.TradeAggregationsRequestBuilder {
        return com.soneso.stellar.sdk.horizon.requests.TradeAggregationsRequestBuilder(
            httpClient,
            serverUri,
            baseAssetType,
            baseAssetCode,
            baseAssetIssuer,
            counterAssetType,
            counterAssetCode,
            counterAssetIssuer,
            startTime,
            endTime,
            resolution,
            offset
        )
    }

    /**
     * Returns a [FeeStatsRequestBuilder] instance for querying fee statistics.
     *
     * Fee stats provide information about the transaction fees network validators are currently
     * accepting. This data helps users set appropriate transaction fees to ensure their transactions
     * are accepted by the network in a timely manner.
     *
     * @return [FeeStatsRequestBuilder] instance
     */
    fun feeStats(): com.soneso.stellar.sdk.horizon.requests.FeeStatsRequestBuilder {
        return com.soneso.stellar.sdk.horizon.requests.FeeStatsRequestBuilder(httpClient, serverUri)
    }

    /**
     * Returns a [HealthRequestBuilder] instance for querying server health status.
     *
     * The health endpoint provides information about the current operational status of the Horizon server.
     * It returns three key indicators:
     * - Database connectivity
     * - Stellar Core availability
     * - Stellar Core synchronization status
     *
     * The server is considered healthy when all three indicators are true.
     *
     * Example usage:
     * ```kotlin
     * val health = horizonServer.health().execute()
     * if (health.isHealthy) {
     *     println("Server is operational")
     * } else {
     *     println("Server is experiencing issues")
     * }
     * ```
     *
     * @return [HealthRequestBuilder] instance
     * @see <a href="https://developers.stellar.org/docs/data/horizon/api-reference/structure/health">Health endpoint documentation</a>
     */
    fun health(): com.soneso.stellar.sdk.horizon.requests.HealthRequestBuilder {
        return com.soneso.stellar.sdk.horizon.requests.HealthRequestBuilder(httpClient, serverUri)
    }

    /**
     * Submits a transaction to the Stellar network.
     *
     * This method submits a base64-encoded transaction envelope to Horizon and waits for it
     * to be ingested into a ledger. By default, this function checks if destination accounts
     * require a memo as defined in SEP-0029. Use the overloaded version with skipMemoRequiredCheck
     * to bypass this validation. The check decodes the envelope with its line breaks (`\r` and `\n`)
     * removed, since Horizon's base64 decoder skips them; an envelope it cannot decode is not checked.
     * The envelope is submitted as passed.
     *
     * @param transactionEnvelopeXdr Base64-encoded transaction envelope XDR
     * @return [com.soneso.stellar.sdk.horizon.responses.TransactionResponse] containing the result
     * @throws com.soneso.stellar.sdk.horizon.exceptions.AccountRequiresMemoException when a transaction is trying to submit an operation to an account which requires a memo
     * @throws com.soneso.stellar.sdk.horizon.exceptions.NetworkException All the exceptions below are subclasses of NetworkException
     * @throws com.soneso.stellar.sdk.horizon.exceptions.BadRequestException if the request fails due to a bad request (4xx)
     * @throws com.soneso.stellar.sdk.horizon.exceptions.BadResponseException if the request fails due to a bad response from the server (5xx other than 504)
     * @throws com.soneso.stellar.sdk.horizon.exceptions.TooManyRequestsException if the request fails due to too many requests sent to the server
     * @throws com.soneso.stellar.sdk.horizon.exceptions.RequestTimeoutException when Horizon returns HTTP 504 (Gateway Timeout)
     * @throws com.soneso.stellar.sdk.horizon.exceptions.UnknownResponseException if the server returns an unknown status code
     * @throws com.soneso.stellar.sdk.horizon.exceptions.ConnectionErrorException when the request cannot be executed due to connectivity problems or a client-side timeout
     * @see <a href="https://github.com/stellar/stellar-protocol/blob/master/ecosystem/sep-0029.md">SEP-0029</a>
     */
    suspend fun submitTransaction(transactionEnvelopeXdr: String): com.soneso.stellar.sdk.horizon.responses.TransactionResponse {
        return submitTransaction(transactionEnvelopeXdr, skipMemoRequiredCheck = false)
    }

    /**
     * Submits a transaction to the Stellar network with optional memo required check.
     *
     * This method submits a base64-encoded transaction envelope to Horizon and waits for it
     * to be ingested into a ledger. The submission uses the submitHttpClient with extended
     * timeout (65 seconds) to account for transaction processing time. The SEP-0029 check decodes
     * the envelope with its line breaks (`\r` and `\n`) removed, since Horizon's base64 decoder
     * skips them; an envelope it cannot decode is not checked. The envelope is submitted as passed.
     *
     * @param transactionEnvelopeXdr Base64-encoded transaction envelope XDR
     * @param skipMemoRequiredCheck Set to true to skip the SEP-0029 memo required check and submit the string without decoding it
     * @return [com.soneso.stellar.sdk.horizon.responses.TransactionResponse] containing the result
     * @throws com.soneso.stellar.sdk.horizon.exceptions.AccountRequiresMemoException when skipMemoRequiredCheck is false and a transaction is trying to submit an operation to an account which requires a memo
     * @throws com.soneso.stellar.sdk.horizon.exceptions.NetworkException All the exceptions below are subclasses of NetworkException
     * @throws com.soneso.stellar.sdk.horizon.exceptions.BadRequestException if the request fails due to a bad request (4xx)
     * @throws com.soneso.stellar.sdk.horizon.exceptions.BadResponseException if the request fails due to a bad response from the server (5xx other than 504)
     * @throws com.soneso.stellar.sdk.horizon.exceptions.TooManyRequestsException if the request fails due to too many requests sent to the server
     * @throws com.soneso.stellar.sdk.horizon.exceptions.RequestTimeoutException when Horizon returns HTTP 504 (Gateway Timeout)
     * @throws com.soneso.stellar.sdk.horizon.exceptions.UnknownResponseException if the server returns an unknown status code
     * @throws com.soneso.stellar.sdk.horizon.exceptions.ConnectionErrorException when the request cannot be executed due to connectivity problems or a client-side timeout
     * @see <a href="https://github.com/stellar/stellar-protocol/blob/master/ecosystem/sep-0029.md">SEP-0029</a>
     */
    suspend fun submitTransaction(
        transactionEnvelopeXdr: String,
        skipMemoRequiredCheck: Boolean
    ): com.soneso.stellar.sdk.horizon.responses.TransactionResponse {
        if (!skipMemoRequiredCheck) {
            sep29Checker.checkMemoRequired(transactionEnvelopeXdr)
        }

        return executePostRequest(
            client = submitHttpClient,
            url = URLBuilder(serverUri).apply {
                appendPathSegments("transactions")
            }.build(),
            formParameters = io.ktor.http.parameters {
                append("tx", transactionEnvelopeXdr)
            }
        )
    }

    /**
     * Submits a transaction to the Stellar network asynchronously.
     *
     * Unlike the synchronous version ([submitTransaction]), which blocks and waits for the
     * transaction to be ingested in Horizon, this endpoint relays the response from Stellar Core
     * directly back to the user. By default, this function checks if destination accounts
     * require a memo as defined in SEP-0029. The check decodes the envelope with its line breaks
     * (`\r` and `\n`) removed, since Horizon's base64 decoder skips them; an envelope it cannot
     * decode is not checked. The envelope is submitted as passed.
     *
     * @param transactionEnvelopeXdr Base64-encoded transaction envelope XDR
     * @return [com.soneso.stellar.sdk.horizon.responses.SubmitTransactionAsyncResponse] containing the submission status, including TRY_AGAIN_LATER with HTTP 503
     * @throws com.soneso.stellar.sdk.horizon.exceptions.AccountRequiresMemoException when a transaction is trying to submit an operation to an account which requires a memo
     * @throws com.soneso.stellar.sdk.horizon.exceptions.NetworkException All the exceptions below are subclasses of NetworkException
     * @throws com.soneso.stellar.sdk.horizon.exceptions.BadRequestException if the request fails due to a bad request (4xx)
     * @throws com.soneso.stellar.sdk.horizon.exceptions.BadResponseException if the request fails due to a bad response from the server (5xx other than 504)
     * @throws com.soneso.stellar.sdk.horizon.exceptions.TooManyRequestsException if the request fails due to too many requests sent to the server
     * @throws com.soneso.stellar.sdk.horizon.exceptions.RequestTimeoutException when Horizon returns HTTP 504 (Gateway Timeout)
     * @throws com.soneso.stellar.sdk.horizon.exceptions.UnknownResponseException if the server returns an unknown status code
     * @throws com.soneso.stellar.sdk.horizon.exceptions.ConnectionErrorException when the request cannot be executed due to connectivity problems or a client-side timeout
     * @see <a href="https://developers.stellar.org/docs/data/horizon/api-reference/submit-async-transaction">Submit a Transaction Asynchronously</a>
     * @see <a href="https://github.com/stellar/stellar-protocol/blob/master/ecosystem/sep-0029.md">SEP-0029</a>
     */
    suspend fun submitTransactionAsync(transactionEnvelopeXdr: String): com.soneso.stellar.sdk.horizon.responses.SubmitTransactionAsyncResponse {
        return submitTransactionAsync(transactionEnvelopeXdr, skipMemoRequiredCheck = false)
    }

    /**
     * Submits a transaction to the Stellar network asynchronously with optional memo required check.
     *
     * Unlike the synchronous version, which blocks and waits for the transaction to be ingested
     * in Horizon, this endpoint relays the response from Stellar Core directly back to the user.
     * This is useful for fire-and-forget scenarios or when you want to poll for results separately.
     * The SEP-0029 check decodes the envelope with its line breaks (`\r` and `\n`) removed, since
     * Horizon's base64 decoder skips them; an envelope it cannot decode is not checked. The envelope
     * is submitted as passed.
     *
     * The async endpoint has different HTTP status code semantics:
     * - HTTP 201: Transaction submitted successfully (PENDING status)
     * - HTTP 409: Duplicate transaction (DUPLICATE status)
     * - HTTP 400: Either a validation error (ERROR status with error_result_xdr) or malformed request
     * - HTTP 503: A valid TRY_AGAIN_LATER response is returned with its HTTP status; other bodies throw
     *
     * @param transactionEnvelopeXdr Base64-encoded transaction envelope XDR
     * @param skipMemoRequiredCheck Set to true to skip the SEP-0029 memo required check and submit the string without decoding it
     * @return [com.soneso.stellar.sdk.horizon.responses.SubmitTransactionAsyncResponse] containing the submission status, including TRY_AGAIN_LATER with HTTP 503
     * @throws com.soneso.stellar.sdk.horizon.exceptions.AccountRequiresMemoException when skipMemoRequiredCheck is false and a transaction is trying to submit an operation to an account which requires a memo
     * @throws com.soneso.stellar.sdk.horizon.exceptions.NetworkException All the exceptions below are subclasses of NetworkException
     * @throws com.soneso.stellar.sdk.horizon.exceptions.BadRequestException if the request is truly malformed (cannot be parsed as valid response)
     * @throws com.soneso.stellar.sdk.horizon.exceptions.BadResponseException if the request fails due to a bad response from the server (5xx other than 504)
     * @throws com.soneso.stellar.sdk.horizon.exceptions.TooManyRequestsException if the request fails due to too many requests sent to the server
     * @throws com.soneso.stellar.sdk.horizon.exceptions.RequestTimeoutException when Horizon returns HTTP 504 (Gateway Timeout)
     * @throws com.soneso.stellar.sdk.horizon.exceptions.UnknownResponseException if the server returns an unknown status code
     * @throws com.soneso.stellar.sdk.horizon.exceptions.ConnectionErrorException when the request cannot be executed due to connectivity problems or a client-side timeout
     * @see <a href="https://developers.stellar.org/docs/data/horizon/api-reference/submit-async-transaction">Submit a Transaction Asynchronously</a>
     * @see <a href="https://github.com/stellar/stellar-protocol/blob/master/ecosystem/sep-0029.md">SEP-0029</a>
     */
    suspend fun submitTransactionAsync(
        transactionEnvelopeXdr: String,
        skipMemoRequiredCheck: Boolean
    ): com.soneso.stellar.sdk.horizon.responses.SubmitTransactionAsyncResponse {
        if (!skipMemoRequiredCheck) {
            sep29Checker.checkMemoRequired(transactionEnvelopeXdr)
        }

        // Custom HTTP handling for async transaction submission
        // HTTP status codes have different semantics for this endpoint:
        // - 201: PENDING (success)
        // - 409: DUPLICATE (success, already submitted)
        // - 400: Either ERROR (with valid JSON) or malformed (invalid JSON)
        // - 503: Either TRY_AGAIN_LATER or a server error
        return try {
            val response = submitHttpClient.post(URLBuilder(serverUri).apply {
                appendPathSegments("transactions_async")
            }.build()) {
                setBody(io.ktor.client.request.forms.FormDataContent(
                    io.ktor.http.parameters {
                        append("tx", transactionEnvelopeXdr)
                    }
                ))
            }

            val statusCode = response.status.value

            when (statusCode) {
                // HTTP 201: PENDING - transaction accepted
                in 200..299 -> {
                    val result = response.body<com.soneso.stellar.sdk.horizon.responses.SubmitTransactionAsyncResponse>()
                    result.httpResponseCode = statusCode
                    result
                }
                // HTTP 409: DUPLICATE - transaction already submitted
                409 -> {
                    val result = response.body<com.soneso.stellar.sdk.horizon.responses.SubmitTransactionAsyncResponse>()
                    result.httpResponseCode = statusCode
                    result
                }
                // HTTP 400: Could be ERROR (valid JSON with error_result_xdr) or malformed
                400 -> {
                    // Try to parse as SubmitTransactionAsyncResponse
                    try {
                        val result = response.body<com.soneso.stellar.sdk.horizon.responses.SubmitTransactionAsyncResponse>()
                        result.httpResponseCode = statusCode
                        result
                    } catch (e: Throwable) {
                        if (isFatal(e)) throw e
                        // If parsing fails, it's truly malformed - throw exception
                        val body = readErrorBodyOrFallback("") { response.body<String>() }
                        throw com.soneso.stellar.sdk.horizon.exceptions.BadRequestException(
                            code = statusCode,
                            body = body
                        )
                    }
                }
                // Horizon uses 503 for backpressure as well as for problem responses.
                503 -> {
                    val body = readErrorBodyOrFallback("") { response.body<String>() }
                    val result = try {
                        defaultJson.decodeFromString<com.soneso.stellar.sdk.horizon.responses.SubmitTransactionAsyncResponse>(body)
                    } catch (e: kotlinx.serialization.SerializationException) {
                        null
                    }
                    if (result?.txStatus == com.soneso.stellar.sdk.horizon.responses.SubmitTransactionAsyncResponse.TransactionStatus.TRY_AGAIN_LATER) {
                        result.httpResponseCode = statusCode
                        result
                    } else {
                        throw com.soneso.stellar.sdk.horizon.exceptions.BadResponseException(
                            code = statusCode,
                            body = body
                        )
                    }
                }
                // Other 4xx errors
                in 400..499 -> {
                    val body = readErrorBodyOrFallback("") { response.body<String>() }
                    when (statusCode) {
                        429 -> throw com.soneso.stellar.sdk.horizon.exceptions.TooManyRequestsException(
                            code = statusCode,
                            body = body
                        )
                        else -> throw com.soneso.stellar.sdk.horizon.exceptions.BadRequestException(
                            code = statusCode,
                            body = body
                        )
                    }
                }
                // 5xx errors
                in 500..599 -> {
                    val body = readErrorBodyOrFallback("") { response.body<String>() }
                    when (statusCode) {
                        504 -> throw com.soneso.stellar.sdk.horizon.exceptions.RequestTimeoutException(
                            code = statusCode,
                            body = body
                        )
                        else -> throw com.soneso.stellar.sdk.horizon.exceptions.BadResponseException(
                            code = statusCode,
                            body = body
                        )
                    }
                }
                // Unknown status codes
                else -> {
                    val body = readErrorBodyOrFallback("") { response.body<String>() }
                    throw com.soneso.stellar.sdk.horizon.exceptions.UnknownResponseException(
                        code = statusCode,
                        body = body
                    )
                }
            }
        } catch (e: com.soneso.stellar.sdk.horizon.exceptions.NetworkException) {
            throw e
        } catch (e: com.soneso.stellar.sdk.horizon.exceptions.SdkException) {
            throw e
        } catch (e: Throwable) {
            // Throwable rather than Exception: on Kotlin/JS the HTTP engine reports
            // connectivity failures as kotlin.Error, which must surface as the
            // documented ConnectionErrorException instead of escaping unwrapped.
            if (isFatal(e)) throw e
            throw com.soneso.stellar.sdk.horizon.exceptions.ConnectionErrorException(e)
        }
    }

    /**
     * Executes a POST request with form parameters and handles the response.
     *
     * @param T The type of the response object
     * @param client The HTTP client to use for the request
     * @param url The URL to send the POST request to
     * @param formParameters The form parameters to include in the request body
     * @return The response object of type T
     * @throws com.soneso.stellar.sdk.horizon.exceptions.NetworkException All the exceptions below are subclasses of NetworkException
     * @throws com.soneso.stellar.sdk.horizon.exceptions.BadRequestException If the request fails due to a bad request (4xx)
     * @throws com.soneso.stellar.sdk.horizon.exceptions.BadResponseException If the request fails due to a bad response from the server (5xx other than 504)
     * @throws com.soneso.stellar.sdk.horizon.exceptions.TooManyRequestsException If the request fails due to too many requests sent to the server
     * @throws com.soneso.stellar.sdk.horizon.exceptions.RequestTimeoutException When Horizon returns HTTP 504 (Gateway Timeout)
     * @throws com.soneso.stellar.sdk.horizon.exceptions.UnknownResponseException If the server returns an unknown status code
     * @throws com.soneso.stellar.sdk.horizon.exceptions.ConnectionErrorException When the request cannot be executed due to connectivity problems or a client-side timeout
     */
    private suspend inline fun <reified T> executePostRequest(
        client: HttpClient,
        url: Url,
        formParameters: io.ktor.http.Parameters
    ): T {
        return try {
            val response = client.post(url) {
                setBody(io.ktor.client.request.forms.FormDataContent(formParameters))
            }

            when (response.status.value) {
                in 200..299 -> response.body<T>()
                in 400..499 -> {
                    val body = readErrorBodyOrFallback("") { response.body<String>() }
                    when (response.status.value) {
                        429 -> throw com.soneso.stellar.sdk.horizon.exceptions.TooManyRequestsException(
                            code = response.status.value,
                            body = body
                        )
                        else -> throw com.soneso.stellar.sdk.horizon.exceptions.BadRequestException(
                            code = response.status.value,
                            body = body
                        )
                    }
                }
                in 500..599 -> {
                    val body = readErrorBodyOrFallback("") { response.body<String>() }
                    when (response.status.value) {
                        504 -> throw com.soneso.stellar.sdk.horizon.exceptions.RequestTimeoutException(
                            code = response.status.value,
                            body = body
                        )
                        else -> throw com.soneso.stellar.sdk.horizon.exceptions.BadResponseException(
                            code = response.status.value,
                            body = body
                        )
                    }
                }
                else -> {
                    val body = readErrorBodyOrFallback("") { response.body<String>() }
                    throw com.soneso.stellar.sdk.horizon.exceptions.UnknownResponseException(
                        code = response.status.value,
                        body = body
                    )
                }
            }
        } catch (e: com.soneso.stellar.sdk.horizon.exceptions.NetworkException) {
            throw e
        } catch (e: com.soneso.stellar.sdk.horizon.exceptions.SdkException) {
            throw e
        } catch (e: Throwable) {
            // Throwable rather than Exception: on Kotlin/JS the HTTP engine reports
            // connectivity failures as kotlin.Error, which must surface as the
            // documented ConnectionErrorException instead of escaping unwrapped.
            if (isFatal(e)) throw e
            throw com.soneso.stellar.sdk.horizon.exceptions.ConnectionErrorException(e)
        }
    }

    /**
     * Loads an account from Horizon and returns it as a TransactionBuilderAccount.
     *
     * This is a convenience method that fetches the account from Horizon and wraps it
     * in a format suitable for building transactions. The account object includes the
     * current sequence number which is incremented automatically when building transactions.
     *
     * For muxed accounts (M...), this method fetches the underlying G... account and
     * preserves the muxed account ID in the returned Account object.
     *
     * @param address The account address (G... or M...)
     * @return Account object ready for use with TransactionBuilder
     * @throws com.soneso.stellar.sdk.horizon.exceptions.NetworkException If the request fails
     * @throws com.soneso.stellar.sdk.horizon.exceptions.BadRequestException If the account is not found (404)
     */
    suspend fun loadAccount(address: String): com.soneso.stellar.sdk.Account {
        val muxedAccount = com.soneso.stellar.sdk.MuxedAccount(address)
        val accountResponse = accounts().account(muxedAccount.accountId)
        return com.soneso.stellar.sdk.Account(address, accountResponse.sequenceNumber.toLong())
    }

    /**
     * Closes the HTTP clients and releases resources.
     * Call this when you're done using the HorizonServer instance.
     */
    fun close() {
        httpClient.close()
        submitHttpClient.close()
    }
}
