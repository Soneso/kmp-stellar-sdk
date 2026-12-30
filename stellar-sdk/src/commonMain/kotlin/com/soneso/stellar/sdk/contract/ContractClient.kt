package com.soneso.stellar.sdk.contract

import com.soneso.stellar.sdk.*
import com.soneso.stellar.sdk.contract.exception.ContractClientSimulationException
import com.soneso.stellar.sdk.contract.exception.SendTransactionFailedException
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.rpc.responses.GetTransactionResponse
import com.soneso.stellar.sdk.rpc.responses.GetTransactionStatus
import com.soneso.stellar.sdk.rpc.responses.SendTransactionResponse
import com.soneso.stellar.sdk.rpc.responses.SendTransactionStatus
import com.soneso.stellar.sdk.rpc.responses.SimulateTransactionResponse
import com.soneso.stellar.sdk.rpc.responses.SimulationFailureMessage
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.xdr.*

/**
 * A client to interact with Soroban smart contracts.
 *
 * ## Beginner-Friendly Usage (Recommended)
 *
 * ```kotlin
 * // Load spec from network - enables automatic type conversion and result parsing
 * val client = ContractClient.forContract(contractId, rpcUrl, network)
 *
 * // Invoke with native types - automatic argument conversion and execution
 * val balance = client.invoke(
 *     functionName = "balance",
 *     arguments = mapOf("account" to "GABC..."),
 *     source = sourceAccount,
 *     signer = null,
 *     parseResultXdrFn = { xdr ->
 *         (xdr as SCValXdr.I128).value.lo.value.toLong()
 *     }
 * )
 *
 * // Or use manual result parsing with funcResToNative
 * val resultXdr = client.invoke(
 *     functionName = "balance",
 *     arguments = mapOf("account" to "GABC..."),
 *     source = sourceAccount,
 *     signer = null
 * )
 * val balance = client.funcResToNative("balance", resultXdr) as BigInteger
 * ```
 *
 * ## Advanced Usage (Transaction Control)
 *
 * ```kotlin
 * // Build transaction for manual control before signing
 * val tx = client.buildInvoke<SCValXdr>(
 *     functionName = "transfer",
 *     arguments = mapOf(
 *         "from" to fromAccount,
 *         "to" to toAccount,
 *         "amount" to 1000
 *     ),
 *     source = account.accountId,
 *     signer = keypair
 * )
 *
 * // Sign and submit
 * tx.signAndSubmit(keypair)
 * ```
 *
 * [AssembledTransaction.raw] shows how to change the transaction before it is simulated.
 *
 * ## Result Parsing
 *
 * ContractClient provides helper methods for manual result parsing:
 * - `funcResToNative(functionName, scVal)` - Convert XDR result to native Kotlin types
 * - `funcArgsToXdrSCValues(functionName, args)` - Convert native arguments to XDR
 *
 * Type mapping (Soroban → Kotlin):
 * | Soroban Type | Kotlin Type |
 * |--------------|-------------|
 * | u32, i32     | UInt, Int   |
 * | u64, i64     | ULong, Long |
 * | u128, i128   | BigInteger  |
 * | bool         | Boolean     |
 * | symbol, string | String    |
 * | address      | String      |
 * | bytes        | ByteArray   |
 * | vec<T>       | List<T>     |
 * | map<K, V>    | Map<K, V>   |
 * | option<T>    | T?          |
 * | void         | null        |
 *
 * ## Spec-Free Usage
 *
 * A client without a loaded spec can be built with [forContractWithoutSpec], which performs
 * no network round-trip, and invoked through the positional `List<SCValXdr>` [invoke] /
 * [buildInvoke] overloads. This is the path used by generated bindings, which carry their
 * own type knowledge. The Map-based overloads and the spec-backed conversion helpers require
 * a loaded spec and are unavailable on such a client.
 *
 * @property contractId The contract ID to interact with (C... address)
 * @property rpcUrl The RPC server URL
 * @property network The network to interact with
 * @property server The SorobanServer instance for RPC calls
 */
class ContractClient private constructor(
    val contractId: String,
    val rpcUrl: String,
    val network: Network,
    private val contractSpec: ContractSpec?,
    val server: SorobanServer = SorobanServer(rpcUrl),
    private val readOnly: Boolean = false
) {

    /**
     * Get the contract specification.
     *
     * The spec is present when the client was created via [forContract] (or another
     * spec-loading path). It is `null` for clients created via [forContractWithoutSpec],
     * in which case the Map-based [invoke]/[buildInvoke] overloads and the spec-backed
     * conversion helpers are unavailable; use the positional `List<SCValXdr>` overloads
     * instead.
     */
    fun getContractSpec(): ContractSpec? = contractSpec

    /**
     * Get available method names from contract spec.
     * Returns empty set if spec not loaded. A function whose name is not valid UTF-8 has no
     * name to call it by and is left out.
     */
    fun getMethodNames(): Set<String> {
        return contractSpec?.funcs()?.mapNotNull { Util.utf8OrNull(it.name.bytes) }?.toSet() ?: emptySet()
    }

    /**
     * The [ClientOptions] every invoke/buildInvoke overload defaults to: this client's
     * contract and network, with [signer] (or a signing-incapable keypair for [source])
     * as the transaction source keypair.
     */
    private fun defaultOptions(source: String, signer: KeyPair?): ClientOptions =
        ClientOptions(
            sourceAccountKeyPair = signer ?: KeyPair.fromAccountId(source),
            contractId = contractId,
            network = network,
            rpcUrl = rpcUrl
        )

    /**
     * Invoke a contract function with automatic type conversion (RECOMMENDED).
     *
     * This is the **primary method** for contract interaction. It provides:
     * - Automatic type conversion from native Kotlin types to XDR
     * - Method validation against contract spec
     * - Auto read/write detection - reads return immediately, writes are signed/submitted
     * - Direct result return - no manual .result() or .signAndSubmit() needed
     *
     * ## Result Parsing Options
     *
     * You have two options for parsing results:
     *
     * **Option 1: Custom Parser (parseResultXdrFn)**
     * ```kotlin
     * val balance = client.invoke(
     *     functionName = "balance",
     *     arguments = mapOf("id" to accountId),
     *     source = sourceAccount,
     *     signer = null,
     *     parseResultXdrFn = { xdr ->
     *         (xdr as SCValXdr.I128).value.lo.value.toLong()
     *     }
     * )
     * ```
     *
     * **Option 2: Manual Parsing with funcResToNative**
     * ```kotlin
     * val resultXdr = client.invoke(
     *     functionName = "balance",
     *     arguments = mapOf("id" to accountId),
     *     source = sourceAccount,
     *     signer = null
     * )
     * val balance = client.funcResToNative("balance", resultXdr) as BigInteger
     * ```
     *
     * ## API Comparison
     *
     * **Simple API (this method)**:
     * - Automatic argument conversion: Map<String, Any?> → XDR
     * - Flexible result parsing: parseResultXdrFn or funcResToNative
     * - Auto-execution (reads return results, writes auto-submit)
     *
     * **Advanced API ([buildInvoke])**:
     * - Automatic argument conversion: Map<String, Any?> → XDR
     * - Manual transaction control: Returns [AssembledTransaction]
     * - Allows customization (preconditions) before the simulation
     *
     * @param functionName The contract function to invoke
     * @param arguments Function arguments as Map<String, Any> (native Kotlin types)
     * @param source The source account (G... or M... address)
     * @param signer KeyPair for signing (null for read-only calls)
     * @param parseResultXdrFn Optional custom function to parse result XDR
     * @param options Invocation options
     * @return The parsed result value (using parseResultXdrFn if provided, otherwise raw SCValXdr)
     * @throws IllegalStateException if contract spec not loaded
     * @throws IllegalArgumentException if method not found or invalid arguments
     */
    suspend fun <T> invoke(
        functionName: String,
        arguments: Map<String, Any?>,
        source: String,
        signer: KeyPair?,
        parseResultXdrFn: ((SCValXdr) -> T)? = null,
        options: ClientOptions = defaultOptions(source, signer)
    ): T {
        val spec = contractSpec
            ?: throw IllegalStateException(
                "invoke() requires ContractSpec for automatic type conversion. " +
                "Use ContractClient.forContract() to load spec automatically."
            )

        // Validate method exists
        spec.getFunc(functionName)
            ?: throw IllegalArgumentException(
                "Method '$functionName' not found in contract spec. " +
                "Available methods: ${spec.funcs().joinToString(", ") { XdrJson.displayText(it.name.bytes) }}"
            )

        // Convert arguments using ContractSpec
        val parameters = try {
            spec.funcArgsToXdrSCValues(functionName, arguments)
        } catch (e: Exception) {
            throw IllegalArgumentException(
                "Failed to convert arguments for '$functionName': ${e.message}",
                e
            )
        }

        // The Map path is the positional path plus spec-driven conversion and validation.
        return invoke(functionName, parameters, source, signer, parseResultXdrFn, options)
    }

    /**
     * Invoke a contract function with pre-encoded XDR arguments.
     *
     * This is the spec-free counterpart to the Map-based [invoke]. Arguments are supplied
     * as [SCValXdr] values that the caller has already encoded, so no [ContractSpec] is
     * required and the method works on clients created via [forContractWithoutSpec]. It is
     * the primary entry point for generated bindings, which embed all type knowledge and
     * encode arguments themselves.
     *
     * Semantics match the Map-based [invoke] exactly, minus the spec-driven argument
     * conversion and method-name validation (an unknown function fails at simulation
     * time instead of before the request):
     * - The transaction is built and (when [ClientOptions.simulate] is set) simulated.
     * - Read/write is auto-detected from the simulation's auth entries and read-write
     *   footprint.
     * - Read calls return the simulated result; write calls are signed and submitted when
     *   [ClientOptions.autoSubmit] is set.
     * - A write call requires a non-null [signer] when auto submission applies; otherwise
     *   [IllegalArgumentException] is thrown.
     *
     * @param functionName The contract function to invoke
     * @param parameters Function arguments as pre-encoded [SCValXdr] values, in declaration order
     * @param source The source account (G... or M... address)
     * @param signer KeyPair for signing (null for read-only calls)
     * @param parseResultXdrFn Optional custom function to parse result XDR
     * @param options Invocation options
     * @return The parsed result value (using parseResultXdrFn if provided, otherwise raw SCValXdr)
     * @throws IllegalArgumentException if a write call is attempted without a signer
     */
    suspend fun <T> invoke(
        functionName: String,
        parameters: List<SCValXdr>,
        source: String,
        signer: KeyPair?,
        parseResultXdrFn: ((SCValXdr) -> T)? = null,
        options: ClientOptions = defaultOptions(source, signer)
    ): T {
        val assembled = assembleAndSimulate(
            functionName = functionName,
            parameters = parameters,
            source = source,
            signer = signer,
            parseResultXdrFn = parseResultXdrFn,
            options = options
        )

        return executeAssembled(assembled, functionName, signer, options)
    }

    /**
     * Build a transaction for invoking a contract method with Map arguments.
     *
     * This method returns an [AssembledTransaction] that you can manipulate before
     * signing and submitting. **Essential for multi-signature workflows** where multiple
     * parties need to sign authorization entries before the transaction is submitted.
     *
     * For simple execution without transaction manipulation, use [invoke] instead.
     *
     * ## Primary Use Case: Multi-Signature Workflows
     *
     * When a contract requires authorization from multiple parties (e.g., atomic swaps,
     * multi-party escrow, DAO proposals), use `buildInvoke()` to:
     *
     * 1. Build the transaction with automatic type conversion
     * 2. Check who needs to sign with `needsNonInvokerSigningBy()`
     * 3. Collect signatures from each party with `signAuthEntries()`
     * 4. Submit once all signatures are collected
     *
     * ```kotlin
     * // Alice wants to swap Token A for Bob's Token B
     * val client = ContractClient.forContract(swapContractId, rpcUrl, network)
     *
     * val tx = client.buildInvoke<SCValXdr>(
     *     functionName = "swap",
     *     arguments = mapOf(
     *         "a" to aliceAddress,
     *         "b" to bobAddress,
     *         "token_a" to tokenAContractId,
     *         "token_b" to tokenBContractId,
     *         "amount_a" to 1000,
     *         "min_b_for_a" to 4500,
     *         "amount_b" to 5000,
     *         "min_a_for_b" to 950
     *     ),
     *     source = aliceKeypair.getAccountId(),
     *     signer = aliceKeypair
     * )
     *
     * // Check who else needs to sign
     * val otherSigners = tx.needsNonInvokerSigningBy()
     * println("Bob needs to sign: ${otherSigners.contains(bobAddress)}")
     *
     * // Bob signs his authorization entries
     * tx.signAuthEntries(bobKeypair)
     *
     * // Alice submits the transaction with all signatures
     * val result = tx.signAndSubmit(aliceKeypair)
     * ```
     *
     * ## Other Use Cases
     *
     * - **Custom timeout**: Set how long the transaction is valid
     * - **Simulation inspection**: Review resource costs and footprint before committing
     * - **Custom preconditions**: Add ledger bounds or minimum sequence number
     *
     * The timeout and preconditions are set through [AssembledTransaction.raw].
     *
     * ```kotlin
     * // Example: Inspecting simulation results
     * val tx = client.buildInvoke<SCValXdr>("complexCall", args, source, signer)
     * val simData = tx.getSimulationData()
     * if (simData.transactionData.resourceFee.value < maxAcceptableFee) {
     *     tx.signAndSubmit(signer)
     * }
     * ```
     *
     * @param functionName The contract function to invoke
     * @param arguments Function arguments as Map<String, Any?> (native Kotlin types)
     * @param source The source account (G... or M... address)
     * @param signer KeyPair for signing (null for read-only calls)
     * @param parseResultXdrFn Optional custom function to parse result XDR
     * @param options Invocation options
     * @return AssembledTransaction for manual control
     * @throws IllegalStateException if contract spec not loaded
     * @throws IllegalArgumentException if method not found or invalid arguments
     */
    suspend fun <T> buildInvoke(
        functionName: String,
        arguments: Map<String, Any?>,
        source: String,
        signer: KeyPair?,
        parseResultXdrFn: ((SCValXdr) -> T)? = null,
        options: ClientOptions = defaultOptions(source, signer)
    ): AssembledTransaction<T> {
        val spec = contractSpec
            ?: throw IllegalStateException(
                "buildInvoke() requires ContractSpec for automatic type conversion. " +
                "Use ContractClient.forContract() to load spec automatically."
            )

        // Validate method exists
        spec.getFunc(functionName)
            ?: throw IllegalArgumentException(
                "Method '$functionName' not found in contract spec. " +
                "Available methods: ${spec.funcs().joinToString(", ") { XdrJson.displayText(it.name.bytes) }}"
            )

        // Convert arguments using ContractSpec
        val parameters = try {
            spec.funcArgsToXdrSCValues(functionName, arguments)
        } catch (e: Exception) {
            throw IllegalArgumentException(
                "Failed to convert arguments for '$functionName': ${e.message}",
                e
            )
        }

        // The Map path is the positional path plus spec-driven conversion and validation.
        return buildInvoke(functionName, parameters, source, signer, parseResultXdrFn, options)
    }

    /**
     * Build a transaction for invoking a contract method with pre-encoded XDR arguments.
     *
     * This is the spec-free counterpart to the Map-based [buildInvoke]. Arguments are
     * supplied as [SCValXdr] values that the caller has already encoded, so no
     * [ContractSpec] is required and the method works on clients created via
     * [forContractWithoutSpec]. It is the primary entry point for generated bindings that
     * need transaction control (multi-signature workflows, custom preconditions).
     *
     * The transaction is built and, when [ClientOptions.simulate] is set, simulated; the
     * returned [AssembledTransaction] is not signed or submitted. This mirrors the Map-based
     * [buildInvoke] exactly, minus the spec-driven argument conversion and method-name
     * validation (an unknown function fails at simulation time instead of before the
     * request).
     *
     * @param functionName The contract function to invoke
     * @param parameters Function arguments as pre-encoded [SCValXdr] values, in declaration order
     * @param source The source account (G... or M... address)
     * @param signer KeyPair for signing (null for read-only calls)
     * @param parseResultXdrFn Optional custom function to parse result XDR
     * @param options Invocation options
     * @return AssembledTransaction for manual control
     */
    suspend fun <T> buildInvoke(
        functionName: String,
        parameters: List<SCValXdr>,
        source: String,
        signer: KeyPair?,
        parseResultXdrFn: ((SCValXdr) -> T)? = null,
        options: ClientOptions = defaultOptions(source, signer)
    ): AssembledTransaction<T> {
        return assembleAndSimulate(
            functionName = functionName,
            parameters = parameters,
            source = source,
            signer = signer,
            parseResultXdrFn = parseResultXdrFn,
            options = options
        )
    }

    /**
     * Convert function arguments from native Kotlin types to XDR.
     *
     * This is a **power-user helper** that exposes the type conversion logic.
     * Use this when you want control over conversion timing or need to inspect
     * the XDR before invoking.
     *
     * @param functionName The function name
     * @param arguments Map of argument names to native Kotlin values
     * @return List of SCValXdr ready to pass to the positional [invoke] or [buildInvoke]
     * @throws IllegalStateException if contract spec not loaded
     *
     * @sample
     * ```kotlin
     * val client = ContractClient.forContract(contractId, rpcUrl, network)
     *
     * // Manual conversion for inspection/reuse
     * val args = client.funcArgsToXdrSCValues("transfer", mapOf(
     *     "from" to "GABC...",
     *     "to" to "GXYZ...",
     *     "amount" to 1000
     * ))
     *
     * // Inspect XDR
     * println("Converted args: $args")
     * ```
     */
    fun funcArgsToXdrSCValues(
        functionName: String,
        arguments: Map<String, Any?>
    ): List<SCValXdr> {
        val spec = contractSpec
            ?: throw IllegalStateException(
                "funcArgsToXdrSCValues requires ContractSpec. " +
                "Use ContractClient.forContract()."
            )

        return spec.funcArgsToXdrSCValues(functionName, arguments)
    }

    /**
     * Convert a single native value to XDR based on type definition.
     *
     * This is a **power-user helper** for manual type conversion.
     *
     * @param value The native Kotlin value
     * @param typeDef The XDR type definition
     * @return Converted SCValXdr
     */
    fun nativeToXdrSCVal(value: Any?, typeDef: SCSpecTypeDefXdr): SCValXdr {
        val spec = contractSpec
            ?: throw IllegalStateException(
                "nativeToXdrSCVal requires ContractSpec. " +
                "Use ContractClient.forContract()."
            )

        return spec.nativeToXdrSCVal(value, typeDef)
    }

    /**
     * Convert a contract function result from XDR to native Kotlin types.
     *
     * This is a **power-user helper** that exposes the result parsing logic.
     * Use this when you want control over result parsing or need to parse
     * results obtained outside of the standard invoke flow.
     *
     * @param functionName The function name
     * @param scVal The result value as SCValXdr
     * @return The converted native Kotlin value, or null for void results
     * @throws IllegalStateException if contract spec not loaded
     * @throws com.soneso.stellar.sdk.contract.exception.ContractSpecException if function not found or conversion fails
     *
     * @sample
     * ```kotlin
     * val client = ContractClient.forContract(contractId, rpcUrl, network)
     *
     * // Parse contract result to native type
     * val resultXdr = SCValXdr.I128(Int128PartsXdr(Int64Xdr(0L), Uint64Xdr(1000000UL)))
     * val balance = client.funcResToNative("balance", resultXdr) as BigInteger
     * println("Balance: $balance")  // BigInteger(1000000)
     * ```
     */
    fun funcResToNative(functionName: String, scVal: SCValXdr): Any? {
        val spec = contractSpec
            ?: throw IllegalStateException(
                "funcResToNative requires ContractSpec. " +
                "Use ContractClient.forContract()."
            )

        return spec.funcResToNative(functionName, scVal)
    }

    /**
     * Convert a contract function result from base64-encoded XDR to native Kotlin types.
     *
     * This is a **convenience overload** that first decodes the base64 XDR string
     * before converting to native types.
     *
     * @param functionName The function name
     * @param base64Xdr The result value as base64-encoded XDR string
     * @return The converted native Kotlin value, or null for void results
     * @throws IllegalStateException if contract spec not loaded
     * @throws com.soneso.stellar.sdk.contract.exception.ContractSpecException if function not found or conversion fails
     *
     * @sample
     * ```kotlin
     * val client = ContractClient.forContract(contractId, rpcUrl, network)
     *
     * // Parse base64-encoded result
     * val base64Result = "AAAAAwAAAAQ="  // Encoded SCVal
     * val value = client.funcResToNative("get_value", base64Result) as UInt
     * println("Value: $value")
     * ```
     */
    fun funcResToNative(functionName: String, base64Xdr: String): Any? {
        val spec = contractSpec
            ?: throw IllegalStateException(
                "funcResToNative requires ContractSpec. " +
                "Use ContractClient.forContract()."
            )

        return spec.funcResToNative(functionName, base64Xdr)
    }

    /**
     * Shared helper: build the transaction from pre-encoded parameters and, when
     * [ClientOptions.simulate] is set, simulate it. Used by the positional
     * [invoke]/[buildInvoke] overloads; the Map-based overloads reach it through them.
     */
    private suspend fun <T> assembleAndSimulate(
        functionName: String,
        parameters: List<SCValXdr>,
        source: String,
        signer: KeyPair?,
        parseResultXdrFn: ((SCValXdr) -> T)?,
        options: ClientOptions
    ): AssembledTransaction<T> {
        val assembled = buildTransaction(
            functionName = functionName,
            parameters = parameters,
            source = source,
            signer = signer,
            parseResultXdrFn = parseResultXdrFn,
            options = options
        )

        if (options.simulate) {
            assembled.simulate(restore = options.restore)
        }

        return assembled
    }

    /**
     * Shared helper: auto-detect read/write from the simulated transaction and execute
     * accordingly. Read calls return the simulated result; write calls are signed and
     * submitted when [ClientOptions.autoSubmit] is set and require a non-null [signer].
     * Used by the positional [invoke] overload; the Map-based overload reaches it
     * through the positional one.
     */
    private suspend fun <T> executeAssembled(
        assembled: AssembledTransaction<T>,
        functionName: String,
        signer: KeyPair?,
        options: ClientOptions
    ): T {
        return if (options.autoSubmit) {
            if (assembled.isReadCall()) {
                assembled.result()
            } else {
                if (signer == null) {
                    throw IllegalArgumentException(
                        "Signer required for write call to '$functionName'"
                    )
                }
                assembled.signAndSubmit(signer, force = false)
            }
        } else {
            assembled.result()
        }
    }

    /**
     * Internal helper to build transaction.
     */
    private suspend fun <T> buildTransaction(
        functionName: String,
        parameters: List<SCValXdr>,
        source: String,
        signer: KeyPair?,
        parseResultXdrFn: ((SCValXdr) -> T)?,
        options: ClientOptions
    ): AssembledTransaction<T> {
        val operation = InvokeHostFunctionOperation.invokeContractFunction(
            contractAddress = contractId,
            functionName = functionName,
            parameters = parameters
        )

        // A read-only client loads no account: its transactions are never sent, and simulating
        // one needs no account entry for the source.
        val sourceAccount = if (readOnly) Account(source, 0L) else server.getAccount(source)
        val builder = TransactionBuilder(
            sourceAccount = sourceAccount,
            network = network
        )
            .addOperation(operation)
            .setTimeout(options.transactionTimeout)
            .setBaseFee(options.baseFee.toLong())

        return AssembledTransaction(
            server = server,
            submitTimeout = options.submitTimeout,
            transactionSigner = signer,
            parseResultXdrFn = parseResultXdrFn,
            transactionBuilder = builder,
            useUpgradedAuth = options.useUpgradedAuth,
            readOnly = readOnly
        )
    }

    /**
     * Close the underlying SorobanServer connection.
     */
    fun close() {
        server.close()
    }

    companion object {
        /**
         * Create a ContractClient for a contract with spec loaded from the network (RECOMMENDED).
         *
         * This is the **primary way** to create a ContractClient. It loads the
         * contract specification from the network, enabling:
         * - Automatic type conversion (native Kotlin types → XDR)
         * - Method name validation
         * - Contract introspection
         * - Manual result parsing helpers (funcResToNative)
         *
         * A Stellar Asset Contract runs no wasm, so the network holds no spec for it; such a
         * contract opens with the embedded spec of [SACSpec] after one more read of its
         * instance entry. [SACClient] offers typed calls for it.
         *
         * Throws an exception if the contract spec cannot be loaded.
         *
         * @param contractId The contract ID (C... address)
         * @param rpcUrl The RPC server URL
         * @param network The network (TESTNET/PUBLIC)
         * @return ContractClient with contract spec
         * @throws IllegalArgumentException if contractId is not a contract (C...) address
         * @throws IllegalStateException if contract spec not found or cannot be loaded
         */
        suspend fun forContract(
            contractId: String,
            rpcUrl: String,
            network: Network
        ): ContractClient {
            requireContractStrKey(contractId, "The contract to load")
            return forContractInternal(contractId, rpcUrl, network, sorobanServerFor(rpcUrl))
        }

        /**
         * [forContract] with the server that loads the spec supplied by the caller, the seam
         * through which unit tests inject a mocked server. The server is closed when the spec
         * is loaded or cannot be loaded; the returned client has a server of its own.
         */
        internal suspend fun forContractInternal(
            contractId: String,
            rpcUrl: String,
            network: Network,
            server: SorobanServer
        ): ContractClient {
            val contractSpec = try {
                server.use { rpc ->
                    val contractInfo = rpc.loadContractInfoForContractId(contractId)
                    if (contractInfo?.specEntries?.isNotEmpty() == true) {
                        ContractSpec(contractInfo.specEntries)
                    } else if (contractInfo == null && isStellarAssetContract(contractId, rpc)) {
                        ContractSpec(SACClient.specEntries())
                    } else {
                        // forContract guarantees a usable spec; an empty spec entry set is a load failure.
                        throw IllegalStateException(
                            "Contract spec not found for contract $contractId. " +
                            "Ensure the contract is deployed and has a valid spec."
                        )
                    }
                }
            } catch (e: IllegalStateException) {
                throw e
            } catch (e: Exception) {
                throw IllegalStateException(
                    "Failed to load contract spec for $contractId: ${e.message}",
                    e
                )
            }

            return ContractClient(contractId, rpcUrl, network, contractSpec, sorobanServerFor(rpcUrl))
        }

        /**
         * Whether the instance entry of [contractId] holds the Stellar asset executable. The
         * spec loader yields no contract info for a missing instance or code entry and for a
         * Stellar Asset Contract alike, so this one read tells them apart.
         */
        private suspend fun isStellarAssetContract(contractId: String, server: SorobanServer): Boolean {
            val entry = server.getContractData(
                contractId,
                Scv.toLedgerKeyContractInstance(),
                SorobanServer.Durability.PERSISTENT
            ) ?: return false
            val data = LedgerEntryDataXdr.fromXdrBase64(entry.xdr) as? LedgerEntryDataXdr.ContractData ?: return false
            val instance = data.value.`val` as? SCValXdr.Instance ?: return false
            return instance.value.executable is ContractExecutableXdr.Void
        }

        /**
         * Builds a client with the given spec entries without a request, the construction path
         * of [SACClient]. A [readOnly] client builds its transactions without loading the source
         * account, and they refuse to sign, submit, or restore.
         *
         * @throws IllegalArgumentException if [contractId] is not a contract (C...) address
         */
        internal fun forSpecEntries(
            contractId: String,
            rpcUrl: String,
            network: Network,
            specEntries: List<SCSpecEntryXdr>,
            readOnly: Boolean,
            server: SorobanServer = SorobanServer(rpcUrl)
        ): ContractClient {
            requireContractStrKey(contractId, "The contract to invoke")
            return ContractClient(contractId, rpcUrl, network, ContractSpec(specEntries), server, readOnly)
        }

        /**
         * Create a ContractClient without loading the contract spec from the network.
         *
         * Unlike [forContract], this factory performs no RPC round-trip: it builds the
         * client immediately. Because no [ContractSpec] is loaded, the Map-based
         * [invoke]/[buildInvoke] overloads and the spec-backed conversion helpers
         * (`funcArgsToXdrSCValues`, `funcResToNative`, ...) are unavailable and throw
         * [IllegalStateException]; use the positional `List<SCValXdr>` overloads instead.
         *
         * This is the construction path for generated bindings, which embed all contract
         * type knowledge and therefore neither need the network spec nor the runtime
         * conversion it enables. It also supports interacting with contracts whose spec is
         * unavailable.
         *
         * @param contractId The contract ID (C... address)
         * @param rpcUrl The RPC server URL
         * @param network The network (TESTNET/PUBLIC)
         * @return ContractClient without a contract spec
         * @throws IllegalArgumentException if contractId is not a contract (C...) address
         */
        fun forContractWithoutSpec(
            contractId: String,
            rpcUrl: String,
            network: Network
        ): ContractClient {
            requireContractStrKey(contractId, "The contract to invoke")
            return ContractClient(contractId, rpcUrl, network, null)
        }

        /**
         * Test-only factory that injects a preconstructed [SorobanServer] (typically a
         * mock-engine backed one) and an optional spec. Not part of the public API.
         */
        internal fun forServer(
            contractId: String,
            rpcUrl: String,
            network: Network,
            server: SorobanServer,
            contractSpec: ContractSpec? = null
        ): ContractClient {
            return ContractClient(contractId, rpcUrl, network, contractSpec, server)
        }

        /**
         * Deploy a contract in one step (RECOMMENDED).
         *
         * This is the **primary deployment method** that handles everything:
         * 1. Upload WASM (with duplicate detection)
         * 2. Load the contract spec from the uploaded code
         * 3. Deploy contract with optional constructor
         * 4. Return ready-to-use client
         *
         * The deployment operation always carries the CREATE_CONTRACT_V2 arm with
         * the constructor arguments, an empty vector when none are given. The plain
         * CREATE_CONTRACT form stays available through
         * [InvokeHostFunctionOperation.createContract].
         *
         * For advanced scenarios requiring WASM reuse, see [install] and [deployFromWasmId].
         *
         * @param wasmBytes The contract WASM code
         * @param constructorArgs Constructor arguments as native Kotlin types
         * @param source Source account for transactions
         * @param signer KeyPair for signing
         * @param network Network to deploy to
         * @param rpcUrl RPC server URL
         * @param salt Salt for contract ID generation (default: 32 bytes from the platform CSPRNG)
         * @param loadSpec Whether to load the contract spec from the uploaded code before
         * deploying, so the returned client carries it (default: true)
         * @return ContractClient for the deployed contract
         * @throws SendTransactionFailedException if the network refuses the upload or
         * deployment transaction at submission
         * @throws IllegalStateException if constructor arguments are provided but the
         * uploaded code cannot be found on the RPC to convert them, or if [loadSpec] is true
         * and the uploaded code holds no spec entries; the deployment is not submitted
         * @throws IllegalArgumentException if constructor arguments are provided but the
         * contract spec declares no `__constructor` function
         * @throws SorobanContractParserException if [loadSpec] is true or constructor arguments
         * are provided and the uploaded code cannot be parsed, such as code without a spec section;
         * the deployment is not submitted, so such code needs `loadSpec = false` and no arguments
         *
         * @sample
         * ```kotlin
         * val client = ContractClient.deploy(
         *     wasmBytes = File("token.wasm").readBytes(),
         *     constructorArgs = mapOf(
         *         "name" to "MyToken",
         *         "symbol" to "MTK",
         *         "decimals" to 7
         *     ),
         *     source = sourceAccount,
         *     signer = keypair,
         *     network = Network.TESTNET,
         *     rpcUrl = "https://soroban-testnet.stellar.org:443"
         * )
         * // Ready to use!
         * val balance = client.invoke("balance", mapOf("account" to account), source, null)
         * ```
         */
        suspend fun deploy(
            wasmBytes: ByteArray,
            constructorArgs: Map<String, Any?> = emptyMap(),
            source: String,
            signer: KeyPair,
            network: Network,
            rpcUrl: String,
            salt: ByteArray = secureRandomBytes(32),
            loadSpec: Boolean = true
        ): ContractClient {
            // Step 1: Upload WASM
            val wasmId = installInternal(
                wasmBytes = wasmBytes,
                source = source,
                signer = signer,
                network = network,
                rpcUrl = rpcUrl
            )

            // Step 2: Deploy from WASM ID
            return deployFromWasmIdInternal(
                wasmId = wasmId,
                constructorArgs = constructorArgs,
                source = source,
                signer = signer,
                network = network,
                rpcUrl = rpcUrl,
                salt = salt,
                loadSpec = loadSpec
            )
        }

        /**
         * Upload contract WASM code (ADVANCED - Step 1 of 2).
         *
         * This is a **power-user method** for two-step deployment when you need to:
         * - Reuse the same WASM for multiple contract instances
         * - Inspect the WASM ID before deployment
         * - Separate upload and deployment transactions
         *
         * Most developers should use the one-step [deploy] method instead.
         *
         * Returns the WASM ID (hash) as a hex string which can be used with [deployFromWasmId].
         * Includes duplicate detection - if WASM already installed, returns existing ID.
         *
         * @param wasmBytes The compiled contract WASM code
         * @param source Source account for the transaction
         * @param signer KeyPair for signing
         * @param network Network to upload to
         * @param rpcUrl RPC server URL
         * @return WASM ID as hex string (ready to use)
         * @throws SendTransactionFailedException if the network refuses the upload
         * transaction at submission
         *
         * @sample
         * ```kotlin
         * // Step 1: Install WASM once
         * val wasmId = ContractClient.install(
         *     wasmBytes = File("token.wasm").readBytes(),
         *     source = sourceAccount,
         *     signer = keypair,
         *     network = Network.TESTNET,
         *     rpcUrl = "https://soroban-testnet.stellar.org:443"
         * )
         * println("WASM ID: $wasmId")  // Ready to use!
         *
         * // Step 2: Deploy multiple instances from same WASM
         * val client1 = ContractClient.deployFromWasmId(wasmId = wasmId, ...)
         * val client2 = ContractClient.deployFromWasmId(wasmId = wasmId, ...)
         * ```
         */
        suspend fun install(
            wasmBytes: ByteArray,
            source: String,
            signer: KeyPair,
            network: Network,
            rpcUrl: String
        ): String {
            return installInternal(wasmBytes, source, signer, network, rpcUrl)
        }

        /**
         * Deploy a contract from an existing WASM ID (ADVANCED - Step 2 of 2).
         *
         * This is a **power-user method** for deploying contracts from a previously
         * uploaded WASM. Use this to deploy multiple contract instances from the
         * same WASM code (saves fees and time).
         *
         * Most developers should use the one-step [deploy] method instead.
         *
         * The deployment operation always carries the CREATE_CONTRACT_V2 arm with
         * [constructorArgs] as the constructor vector, an empty vector when none
         * are given. The plain CREATE_CONTRACT form stays available through
         * [InvokeHostFunctionOperation.createContract].
         *
         * @param wasmId WASM ID (hex string) from [install]
         * @param constructorArgs Constructor arguments as List<SCValXdr> (XDR)
         * @param source Source account
         * @param signer KeyPair for signing
         * @param network Network to deploy to
         * @param rpcUrl RPC server URL
         * @param salt Salt for contract ID generation (default: 32 bytes from the platform CSPRNG)
         * @param loadSpec Whether to load the contract spec from the uploaded code before
         * deploying, so the returned client carries it (default: true)
         * @return ContractClient for the deployed contract
         * @throws SendTransactionFailedException if the network refuses the deployment
         * transaction at submission
         * @throws IllegalArgumentException if [wasmId] is not a valid hex string
         * @throws SorobanContractParserException if [loadSpec] is true and the code cannot be parsed,
         * such as code without a spec section; nothing is submitted (deploy it with `loadSpec = false`)
         * @throws IllegalStateException if [loadSpec] is true and the code holds no spec entries; nothing is submitted
         *
         * @sample
         * ```kotlin
         * // After installing WASM...
         * val client = ContractClient.deployFromWasmId(
         *     wasmId = "a1b2c3...",  // Hex string from install()
         *     constructorArgs = listOf(
         *         Scv.toString("MyToken"),
         *         Scv.toString("MTK"),
         *         Scv.toInt32(7)
         *     ),
         *     source = sourceAccount,
         *     signer = keypair,
         *     network = Network.TESTNET,
         *     rpcUrl = "https://soroban-testnet.stellar.org:443"
         * )
         * ```
         */
        suspend fun deployFromWasmId(
            wasmId: String,
            constructorArgs: List<SCValXdr> = emptyList(),
            source: String,
            signer: KeyPair,
            network: Network,
            rpcUrl: String,
            salt: ByteArray = secureRandomBytes(32),
            loadSpec: Boolean = true
        ): ContractClient {
            // Validate hex string format
            require(wasmId.matches(Regex("^[0-9a-fA-F]+$"))) {
                "Invalid WASM ID format: must be a hex string (got: $wasmId)"
            }
            require(wasmId.length % 2 == 0) {
                "Invalid WASM ID format: hex string must have even length (got: ${wasmId.length})"
            }

            // Load the spec from the uploaded code before deploying: the code entry is
            // already settled, while the instance entry this call is about to write can
            // trail getTransaction's SUCCESS on a busy RPC.
            val contractInfo = if (loadSpec) sorobanServerFor(rpcUrl).use { preloadContractInfo(it, wasmId) } else null

            // Convert hex string to ByteArray
            val wasmHash = hexStringToByteArray(wasmId)

            // Deploy contract
            val contractId = sorobanServerFor(rpcUrl).use { rpc ->
                deployContractInternal(
                    wasmHash = wasmHash,
                    constructorParams = constructorArgs,
                    source = source,
                    signer = signer,
                    network = network,
                    rpcUrl = rpcUrl,
                    salt = salt,
                    server = rpc
                )
            }

            return clientForDeployedContract(contractId, rpcUrl, network, contractInfo, loadSpec)
        }

        /**
         * Deploys a contract instance from a CAP-85 external reference (Protocol 28)
         * and returns a [ContractClient] for it.
         *
         * The executable of the new instance names an owner contract and a tag; the
         * owner's persistent entry under that tag holds the hash of the WASM the
         * instance runs. Nothing is installed as part of the deployment; the owner
         * contract already holds the tag entry.
         *
         * The reference is resolved through [SorobanServer.getExternalRefWasmHash]
         * before the transaction is built, so an unresolvable reference fails here
         * instead of on-chain. The contract spec is loaded from the resolved WASM
         * before submission, like [deployFromWasmId].
         *
         * The deployment operation always carries the CREATE_CONTRACT_V2 arm with
         * [constructorArgs] as the constructor vector, an empty vector when none
         * are given. The plain CREATE_CONTRACT form stays available through
         * [InvokeHostFunctionOperation.createContractFromExternalRef].
         *
         * The tag bytes put on the wire are the UTF-8 encoding of [tag]; the
         * ByteArray overload carries arbitrary tag bytes.
         *
         * @param executableOwner The contract holding the executable tag entry ("C..." contract id)
         * @param tag The tag the owner holds the executable entry under, as text
         * @param constructorArgs Optional arguments passed to the contract constructor
         * @param source The account id the deployment is issued from
         * @param signer The keypair signing the deployment transaction
         * @param network The network the contract is deployed to
         * @param rpcUrl The Soroban RPC endpoint
         * @param salt 32 byte salt for contract id generation; random if not provided
         * @param loadSpec Whether to load the contract spec for the returned client
         * @return A [ContractClient] for the newly deployed contract
         * @throws IllegalArgumentException if [executableOwner] is not a valid address,
         * or is not a contract address (before any request is issued)
         * @throws IllegalStateException if the reference cannot be resolved (the tag
         * entry is missing, is not a contract data entry, or does not hold a 32-byte
         * hash; the message names the owner and the tag), if [loadSpec] is true and the
         * resolved code holds no spec entries (nothing is submitted), or if deployment fails
         * @throws SorobanContractParserException if [loadSpec] is true and the resolved code cannot be
         * parsed, such as code without a spec section; nothing is submitted (deploy it with `loadSpec = false`)
         * @throws SendTransactionFailedException if the network refuses the deployment
         * transaction at submission
         */
        suspend fun deployFromExternalRef(
            executableOwner: String,
            tag: String,
            constructorArgs: List<SCValXdr> = emptyList(),
            source: String,
            signer: KeyPair,
            network: Network,
            rpcUrl: String,
            salt: ByteArray = secureRandomBytes(32),
            loadSpec: Boolean = true
        ): ContractClient = deployFromExternalRef(
            executableOwner = executableOwner,
            tag = tag.encodeToByteArray(),
            constructorArgs = constructorArgs,
            source = source,
            signer = signer,
            network = network,
            rpcUrl = rpcUrl,
            salt = salt,
            loadSpec = loadSpec
        )

        /**
         * Deploys a contract instance from a CAP-85 external reference (Protocol 28)
         * and returns a [ContractClient] for it.
         *
         * The executable of the new instance names an owner contract and a tag; the
         * owner's persistent entry under that tag holds the hash of the WASM the
         * instance runs. Nothing is installed as part of the deployment; the owner
         * contract already holds the tag entry.
         *
         * The reference is resolved through [SorobanServer.getExternalRefWasmHash]
         * before the transaction is built, so an unresolvable reference fails here
         * instead of on-chain. The contract spec is loaded from the resolved WASM
         * before submission, like [deployFromWasmId].
         *
         * The deployment operation always carries the CREATE_CONTRACT_V2 arm with
         * [constructorArgs] as the constructor vector, an empty vector when none
         * are given. The plain CREATE_CONTRACT form stays available through
         * [InvokeHostFunctionOperation.createContractFromExternalRef].
         *
         * The one [tag] value feeds both the resolution and the built operation, so
         * the entry the deployment names on-chain is the entry that resolved: the
         * bytes reach both byte for byte, whether or not they are valid UTF-8.
         *
         * @param executableOwner The contract holding the executable tag entry ("C..." contract id)
         * @param tag The tag bytes the owner holds the executable entry under; matched byte for byte
         * @param constructorArgs Optional arguments passed to the contract constructor
         * @param source The account id the deployment is issued from
         * @param signer The keypair signing the deployment transaction
         * @param network The network the contract is deployed to
         * @param rpcUrl The Soroban RPC endpoint
         * @param salt 32 byte salt for contract id generation; random if not provided
         * @param loadSpec Whether to load the contract spec for the returned client
         * @return A [ContractClient] for the newly deployed contract
         * @throws IllegalArgumentException if [executableOwner] is not a valid address,
         * or is not a contract address (before any request is issued)
         * @throws IllegalStateException if the reference cannot be resolved (the tag
         * entry is missing, is not a contract data entry, or does not hold a 32-byte
         * hash; the message names the owner and the tag), if [loadSpec] is true and the
         * resolved code holds no spec entries (nothing is submitted), or if deployment fails
         * @throws SorobanContractParserException if [loadSpec] is true and the resolved code cannot be
         * parsed, such as code without a spec section; nothing is submitted (deploy it with `loadSpec = false`)
         * @throws SendTransactionFailedException if the network refuses the deployment
         * transaction at submission
         */
        suspend fun deployFromExternalRef(
            executableOwner: String,
            tag: ByteArray,
            constructorArgs: List<SCValXdr> = emptyList(),
            source: String,
            signer: KeyPair,
            network: Network,
            rpcUrl: String,
            salt: ByteArray = secureRandomBytes(32),
            loadSpec: Boolean = true
        ): ContractClient = deployFromExternalRefInternal(
            executableOwner = executableOwner,
            tag = tag,
            constructorArgs = constructorArgs,
            source = source,
            signer = signer,
            network = network,
            rpcUrl = rpcUrl,
            salt = salt,
            loadSpec = loadSpec,
            server = sorobanServerFor(rpcUrl)
        )

        /**
         * [deployFromExternalRefInternal] with the tag given as text, encoded as
         * UTF-8, the counterpart of the public String overload.
         */
        internal suspend fun deployFromExternalRefInternal(
            executableOwner: String,
            tag: String,
            constructorArgs: List<SCValXdr>,
            source: String,
            signer: KeyPair,
            network: Network,
            rpcUrl: String,
            salt: ByteArray,
            loadSpec: Boolean,
            server: SorobanServer
        ): ContractClient = deployFromExternalRefInternal(
            executableOwner = executableOwner,
            tag = tag.encodeToByteArray(),
            constructorArgs = constructorArgs,
            source = source,
            signer = signer,
            network = network,
            rpcUrl = rpcUrl,
            salt = salt,
            loadSpec = loadSpec,
            server = server
        )

        /**
         * [deployFromExternalRef] with the server supplied by the caller, the
         * seam through which unit tests inject a mocked server. The server is
         * closed when the deployment ends.
         */
        internal suspend fun deployFromExternalRefInternal(
            executableOwner: String,
            tag: ByteArray,
            constructorArgs: List<SCValXdr>,
            source: String,
            signer: KeyPair,
            network: Network,
            rpcUrl: String,
            salt: ByteArray,
            loadSpec: Boolean,
            server: SorobanServer
        ): ContractClient {
            server.use { rpc ->
                val owner = Address(executableOwner)

                // Resolve the reference before building the transaction. A non-contract
                // owner raises IllegalArgumentException before any request; a tag entry
                // failure raises IllegalStateException naming the owner and the tag.
                // The operation below carries this same reference as its executable, so
                // the resolved entry and the deployed executable cannot diverge.
                val ref = ContractExecutableExternalRefXdr(
                    executableOwner = owner.toSCAddress(),
                    tag = tag
                )
                val wasmHash = rpc.getExternalRefWasmHash(ref)
                val wasmId = Util.bytesToHex(wasmHash)

                // Load the spec from the resolved code before deploying: the code entry
                // is already settled, while the instance entry this call is about to
                // write can trail getTransaction's SUCCESS on a busy RPC.
                val contractInfo = if (loadSpec) preloadContractInfo(rpc, wasmId) else null

                val operation = createContractV2Operation(
                    executable = ContractExecutableXdr.ExternalRef(ref),
                    source = source,
                    salt = salt,
                    constructorArgs = constructorArgs
                )

                val account = rpc.getAccount(source)
                val contractId = deployOperationInternal(
                    operation = operation,
                    account = account,
                    server = rpc,
                    signer = signer,
                    network = network
                )

                return clientForDeployedContract(contractId, rpcUrl, network, contractInfo, loadSpec)
            }
        }

        /**
         * Internal helper to install WASM code.
         * Returns WASM ID as hex string.
         */
        private suspend fun installInternal(
            wasmBytes: ByteArray,
            source: String,
            signer: KeyPair,
            network: Network,
            rpcUrl: String
        ): String = sorobanServerFor(rpcUrl).use { server ->
            val account = server.getAccount(source)

            val uploadFunction = HostFunctionXdr.Wasm(wasmBytes)
            val operation = InvokeHostFunctionOperation(hostFunction = uploadFunction)
            val transaction = TransactionBuilder(
                sourceAccount = account,
                network = network
            )
                .addOperation(operation)
                .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
                .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
                .build()

            val simulateResponse = server.simulateTransaction(transaction)
            simulateResponse.error?.let { simulationError ->
                throw simulationFailure("WASM upload simulation failed: ", simulationError, simulateResponse)
            }

            val preparedTransaction = server.prepareTransaction(transaction, simulateResponse)
            preparedTransaction.sign(signer)

            val sendResponse = server.sendTransaction(preparedTransaction)
            requirePollableSend(sendResponse)
            if (sendResponse.hash == null) {
                throw IllegalStateException("Failed to send WASM upload transaction")
            }

            val rpcResponse = server.pollTransaction(
                hash = sendResponse.hash,
                maxAttempts = 60,
                sleepStrategy = { 3000L }
            )

            requireSuccessfulTransaction("WASM upload transaction", sendResponse.hash, rpcResponse)

            // Already in hex format
            rpcResponse.getWasmId()
                ?: throw IllegalStateException("Failed to extract WASM ID from transaction response")
        }

        /**
         * Internal helper to deploy from WASM ID with Map arguments.
         */
        private suspend fun deployFromWasmIdInternal(
            wasmId: String,
            constructorArgs: Map<String, Any?>,
            source: String,
            signer: KeyPair,
            network: Network,
            rpcUrl: String,
            salt: ByteArray,
            loadSpec: Boolean
        ): ContractClient {
            // Load the contract info from the uploaded code once, before deploying. It
            // converts the constructor arguments, and its spec entries are the spec of the
            // contract this call creates, so the returned client carries them without
            // reading back the instance entry the deployment just wrote. That read can
            // trail getTransaction's SUCCESS on a busy RPC, whose ledger-entry ingestion
            // runs behind transaction status; without loadSpec, it is read only to convert the arguments.
            val contractInfo = if (constructorArgs.isNotEmpty() || loadSpec) {
                sorobanServerFor(rpcUrl).use { rpc ->
                    if (loadSpec) preloadContractInfo(rpc, wasmId) else rpc.loadContractInfoForWasmId(wasmId)
                }
            } else {
                null
            }

            // Supplied constructor arguments must be converted through the spec's
            // __constructor signature. Deploying without them would run no constructor
            // and leave the contract uninitialized, so an unusable spec raises instead.
            val constructorXdr = if (constructorArgs.isEmpty()) {
                emptyList()
            } else {
                val specEntries = contractInfo?.specEntries
                if (specEntries.isNullOrEmpty()) {
                    throw IllegalStateException(
                        "Constructor arguments were provided, but the contract spec could not be " +
                            "loaded from wasm id $wasmId, so they cannot be converted. The code " +
                            "entry may not be visible to the RPC yet."
                    )
                }
                val spec = ContractSpec(specEntries)
                if (spec.getFunc("__constructor") == null) {
                    throw IllegalArgumentException(
                        "Constructor arguments were provided, but the contract spec declares no " +
                            "__constructor function."
                    )
                }
                spec.funcArgsToXdrSCValues("__constructor", constructorArgs)
            }

            // Convert hex string to ByteArray for deployment
            val wasmHash = hexStringToByteArray(wasmId)

            // Deploy contract
            val contractId = sorobanServerFor(rpcUrl).use { rpc ->
                deployContractInternal(
                    wasmHash = wasmHash,
                    constructorParams = constructorXdr,
                    source = source,
                    signer = signer,
                    network = network,
                    rpcUrl = rpcUrl,
                    salt = salt,
                    server = rpc
                )
            }

            return clientForDeployedContract(contractId, rpcUrl, network, contractInfo, loadSpec)
        }

        /**
         * Builds the create-contract operation the [ContractClient] deployment
         * paths submit. The host function always carries the CREATE_CONTRACT_V2
         * arm with [constructorArgs] as the constructor vector, an empty vector
         * when there are none. The plain CREATE_CONTRACT form stays available
         * through [InvokeHostFunctionOperation.createContract] and
         * [InvokeHostFunctionOperation.createContractFromExternalRef].
         *
         * @throws IllegalArgumentException if [salt] is not exactly 32 bytes
         */
        private fun createContractV2Operation(
            executable: ContractExecutableXdr,
            source: String,
            salt: ByteArray,
            constructorArgs: List<SCValXdr>
        ): InvokeHostFunctionOperation {
            require(salt.size == 32) { "Salt must be 32 bytes, got ${salt.size}" }

            val preimage = ContractIDPreimageXdr.FromAddress(
                ContractIDPreimageFromAddressXdr(
                    address = Address(source).toSCAddress(),
                    salt = Uint256Xdr(salt)
                )
            )
            val createContractArgs = CreateContractArgsV2Xdr(
                contractIdPreimage = preimage,
                executable = executable,
                constructorArgs = constructorArgs
            )
            return InvokeHostFunctionOperation(
                hostFunction = HostFunctionXdr.CreateContractV2(createContractArgs)
            )
        }

        /**
         * Internal helper to deploy contract from WASM hash. The [server]
         * parameter is the seam through which unit tests inject a mocked
         * server; it defaults to a server over [rpcUrl].
         */
        internal suspend fun deployContractInternal(
            wasmHash: ByteArray,
            constructorParams: List<SCValXdr>,
            source: String,
            signer: KeyPair,
            network: Network,
            rpcUrl: String,
            salt: ByteArray,
            server: SorobanServer = SorobanServer(rpcUrl)
        ): String {
            val account = server.getAccount(source)

            val operation = createContractV2Operation(
                executable = ContractExecutableXdr.WasmHash(HashXdr(wasmHash)),
                source = source,
                salt = salt,
                constructorArgs = constructorParams
            )

            return deployOperationInternal(
                operation = operation,
                account = account,
                server = server,
                signer = signer,
                network = network
            )
        }

        /**
         * Internal helper submitting a create-contract operation: builds the
         * transaction, simulates, prepares, signs, sends and polls, then returns
         * the created contract id.
         */
        private suspend fun deployOperationInternal(
            operation: InvokeHostFunctionOperation,
            account: TransactionBuilderAccount,
            server: SorobanServer,
            signer: KeyPair,
            network: Network
        ): String {
            val transaction: Transaction = TransactionBuilder(
                sourceAccount = account,
                network = network
            )
                .addOperation(operation)
                .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
                .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
                .build()

            val simulateResponse = server.simulateTransaction(transaction)
            simulateResponse.error?.let { simulationError ->
                throw simulationFailure("Contract deployment simulation failed: ", simulationError, simulateResponse)
            }

            val preparedTransaction = server.prepareTransaction(transaction, simulateResponse)
            preparedTransaction.sign(signer)

            val sendResponse = server.sendTransaction(preparedTransaction)
            requirePollableSend(sendResponse)
            if (sendResponse.hash == null) {
                throw IllegalStateException("Failed to send contract deployment transaction")
            }

            val rpcResponse = server.pollTransaction(
                hash = sendResponse.hash,
                maxAttempts = 60,
                sleepStrategy = { 3000L }
            )

            requireSuccessfulTransaction("Contract deployment transaction", sendResponse.hash, rpcResponse)

            return rpcResponse.getCreatedContractId()
                ?: throw IllegalStateException("Failed to extract contract ID from transaction response")
        }

        /** The info of the code under [wasmId] before a deployment, or null while the RPC holds no code entry. */
        private suspend fun preloadContractInfo(rpc: SorobanServer, wasmId: String): SorobanContractInfo? {
            val contractInfo = rpc.loadContractInfoForWasmId(wasmId) ?: return null
            check(contractInfo.specEntries.isNotEmpty()) { "Contract spec not found in the code of wasm id $wasmId." }
            return contractInfo
        }

        /**
         * Builds the client for a contract this call just deployed, with the preloaded spec, or
         * through [forContract] when the RPC held no code entry for the wasm id before the deployment.
         */
        private suspend fun clientForDeployedContract(
            contractId: String,
            rpcUrl: String,
            network: Network,
            contractInfo: SorobanContractInfo?,
            loadSpec: Boolean
        ): ContractClient = when {
            !loadSpec -> ContractClient(contractId, rpcUrl, network, null, sorobanServerFor(rpcUrl))
            contractInfo != null ->
                ContractClient(
                    contractId,
                    rpcUrl,
                    network,
                    ContractSpec(contractInfo.specEntries),
                    sorobanServerFor(rpcUrl)
                )
            else -> forContract(contractId, rpcUrl, network)
        }

        /**
         * Returns the exception for a failed upload or deployment simulation: [prefix] and the
         * simulation error, with the contract error suffix when the diagnostic events report one.
         */
        private fun simulationFailure(
            prefix: String,
            simulationError: String,
            simulateResponse: SimulateTransactionResponse
        ): ContractClientSimulationException {
            val reported = simulateResponse.reportedContractError()
            return ContractClientSimulationException(
                SimulationFailureMessage.compose(prefix, simulationError, reported),
                simulationError,
                simulateResponse.events.orEmpty(),
                reported
            )
        }

        /**
         * Requires a sendTransaction response to be one whose hash will appear in a ledger
         * query before polling for its result.
         *
         * A PENDING submission was accepted into the queue, and a DUPLICATE one names a
         * transaction the network already knows, so both poll to their true outcome. Any
         * other status reports a submission the network did not accept, so polling its
         * hash is not expected to find a result. The raised
         * [SendTransactionFailedException] carries the status, the error result XDR with
         * its parsed form when the network supplied one, and any diagnostic events,
         * sharing its failure report with [AssembledTransaction.signAndSubmit].
         *
         * @param sendResponse The answer of the RPC server to the send
         * @param assembledTransaction The transaction the exception carries; null for an upload
         *   or a deployment, which has none
         * @throws SendTransactionFailedException when the status is neither PENDING nor DUPLICATE
         */
        internal fun requirePollableSend(
            sendResponse: SendTransactionResponse,
            assembledTransaction: AssembledTransaction<*>? = null
        ) {
            if (sendResponse.status == SendTransactionStatus.PENDING ||
                sendResponse.status == SendTransactionStatus.DUPLICATE
            ) {
                return
            }
            throw SendTransactionFailedException(
                SendTransactionFailedException.describe(sendResponse),
                assembledTransaction
            )
        }

        /**
         * Requires the last status the RPC server reported for an upload or a deployment to be
         * a success.
         *
         * @param description What the failure message calls the transaction
         * @param hash The hash the RPC server returned when the transaction was sent, because a
         *   [response] can come without one
         * @param response The last answer of the polling
         * @throws IllegalStateException when the status is not SUCCESS, naming the status, the
         *   hash and, when the network supplied one, the result XDR
         */
        internal fun requireSuccessfulTransaction(
            description: String,
            hash: String,
            response: GetTransactionResponse
        ) {
            check(response.status == GetTransactionStatus.SUCCESS) {
                val result = response.resultXdr?.let { ", result XDR: $it" }.orEmpty()
                "$description failed with status: ${response.status}, hash: $hash$result"
            }
        }

        /**
         * Convert hex string to ByteArray.
         */
        private fun hexStringToByteArray(hex: String): ByteArray {
            require(hex.length % 2 == 0) { "Hex string must have even length" }
            return hex.chunked(2)
                .map { it.toInt(16).toByte() }
                .toByteArray()
        }
    }
}
