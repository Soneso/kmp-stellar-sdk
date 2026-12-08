//
//  MultiSignerAuthDigestTest.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.unitTests.smartaccount.oz

import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.InvokeHostFunctionOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.StrKey
import com.soneso.stellar.sdk.Transaction
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.rpc.exception.SorobanRpcException
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.smartaccount.core.AuthDigestScheme
import com.soneso.stellar.sdk.smartaccount.core.DelegatedSigner
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountAuth
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountErrorCode
import com.soneso.stellar.sdk.smartaccount.core.TransactionException
import com.soneso.stellar.sdk.smartaccount.core.ValidationException
import com.soneso.stellar.sdk.smartaccount.core.WalletException
import com.soneso.stellar.sdk.smartaccount.oz.ConnectedWallet
import com.soneso.stellar.sdk.smartaccount.oz.ContextRuleType
import com.soneso.stellar.sdk.smartaccount.oz.ExternalWalletAdapter
import com.soneso.stellar.sdk.smartaccount.oz.OZExternalEd25519SignerAdapter
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountConfig
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.ResolveContextRuleIds
import com.soneso.stellar.sdk.smartaccount.oz.SelectedSigner
import com.soneso.stellar.sdk.smartaccount.oz.SignAuthEntryOptions
import com.soneso.stellar.sdk.smartaccount.oz.SignAuthEntryResult
import com.soneso.stellar.sdk.smartaccount.oz.TransactionResult
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnAuthenticationResult
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnProvider
import com.soneso.stellar.sdk.unitTests.smartaccount.DEFAULT_TEST_ACCOUNT_EXECUTABLE
import com.soneso.stellar.sdk.unitTests.smartaccount.IndependentAuthDigest
import com.soneso.stellar.sdk.unitTests.smartaccount.MockRelayer
import com.soneso.stellar.sdk.unitTests.smartaccount.MockWebAuthnProvider
import com.soneso.stellar.sdk.unitTests.smartaccount.RecordingEd25519Adapter
import com.soneso.stellar.sdk.unitTests.smartaccount.assertSignedInOrder
import com.soneso.stellar.sdk.unitTests.smartaccount.assertSubmitsSignedEntries
import com.soneso.stellar.sdk.unitTests.smartaccount.buildAccountEntryXdr
import com.soneso.stellar.sdk.unitTests.smartaccount.buildAuthEntry
import com.soneso.stellar.sdk.unitTests.smartaccount.buildMinimalSorobanData
import com.soneso.stellar.sdk.unitTests.smartaccount.contractInstanceEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.emptyLedgerEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.getTransactionSuccessResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.latestLedgerResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.ledgerEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.rpcRequestMethod
import com.soneso.stellar.sdk.unitTests.smartaccount.sendTransactionPendingResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.simulateCountResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.stubHostFunction
import com.soneso.stellar.sdk.unitTests.smartaccount.withCredentialAddress
import com.soneso.stellar.sdk.unitTests.smartaccount.withNonce
import com.soneso.stellar.sdk.xdr.ContractExecutableExternalRefXdr
import com.soneso.stellar.sdk.xdr.ContractExecutableXdr
import com.soneso.stellar.sdk.xdr.ContractIDXdr
import com.soneso.stellar.sdk.xdr.HashIDPreimageXdr
import com.soneso.stellar.sdk.xdr.HashXdr
import com.soneso.stellar.sdk.xdr.HostFunctionXdr
import com.soneso.stellar.sdk.xdr.InvokeContractArgsXdr
import com.soneso.stellar.sdk.xdr.LedgerKeyXdr
import com.soneso.stellar.sdk.xdr.MuxedContractXdr
import com.soneso.stellar.sdk.xdr.SCAddressXdr
import com.soneso.stellar.sdk.xdr.SCMapEntryXdr
import com.soneso.stellar.sdk.xdr.SCMapXdr
import com.soneso.stellar.sdk.xdr.SCSymbolXdr
import com.soneso.stellar.sdk.xdr.SCValTypeXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizationEntryXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizedFunctionXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizedInvocationXdr
import com.soneso.stellar.sdk.xdr.SorobanCredentialsXdr
import com.soneso.stellar.sdk.xdr.Uint32Xdr
import com.soneso.stellar.sdk.xdr.Uint64Xdr
import com.soneso.stellar.sdk.xdr.XdrReader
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
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The digest scheme through [com.soneso.stellar.sdk.smartaccount.oz.OZMultiSignerManager.submitWithMultipleSigners]:
 * the Ed25519 digest and the delegated `__check_auth` argument for both schemes, and the order
 * of the scheme read and the signer guard relative to every signer, foreign wallet entries
 * included.
 */
@OptIn(ExperimentalEncodingApi::class)
class MultiSignerAuthDigestTest {

    private val wallet = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC"
    private val webauthnVerifier = "CB26VN37RCVNTHJZDEPK6IRO2MMTS3Z2IEO5JD5BINY2OOJ5KKJG7NKY"
    private val ed25519Verifier = StrKey.encodeContract(ByteArray(32) { (it + 40).toByte() })
    private val txHash = "d4721e2a61e9a6b3c6c2e5c0d4c0a5f3e2d1c0b9a8f7e6d5c4b3a2f1e0d9c8b7"

    private val defaultWasmHash = "1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a"
    private val v073WasmHash = "203e2970d9fed24fb5fca2e0aeebb3c1e4648b76dd6601567178e6474c9fec6f"
    private val v08WasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1"

    private val v08Executable = ContractExecutableXdr.WasmHash(
        HashXdr(Util.hexToBytes(v08WasmHash))
    )
    private val legacyExecutable = DEFAULT_TEST_ACCOUNT_EXECUTABLE

    /** Latest ledger the scripted signing read reports; the expiration adds the default 720. */
    private val signingLedger = 1000L
    private val expiration = (signingLedger + 720).toUInt()

    private val rpcErrorJson = """{"jsonrpc":"2.0","id":"test-id","error":{"code":-32603,"message":"instance read failed"}}"""

    /** A scripted RPC that records each method and body; requests past the script get [trailing]. */
    private class RecordingRpc(private val responses: List<String>, private val trailing: String? = null) {
        val methods = mutableListOf<String>()
        val bodies = mutableListOf<String>()

        val server = SorobanServer(
            "https://soroban-testnet.stellar.org",
            HttpClient(MockEngine { request ->
                val body = request.body.toByteArray().decodeToString()
                bodies.add(body)
                methods.add(rpcRequestMethod(body))
                val response = responses.getOrNull(methods.size - 1) ?: trailing
                    ?: error("Unexpected RPC request ${methods.size - 1}: ${methods.last()}")
                respond(
                    content = ByteReadChannel(response),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            }) {
                install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true; isLenient = true }) }
            }
        )

        /** Number of getLedgerEntries requests for a contract data key, the instance reads. */
        fun instanceReads(): Int = bodies.count { body ->
            rpcRequestMethod(body) == "getLedgerEntries" &&
                Json.parseToJsonElement(body).jsonObject["params"]!!.jsonObject["keys"]!!.jsonArray.any {
                    LedgerKeyXdr.fromXdrBase64(it.jsonPrimitive.content) is LedgerKeyXdr.ContractData
                }
        }
    }

    /** A wallet adapter over a run-time key that records the preimages it signs. */
    private class RecordingWalletAdapter(private val keypair: KeyPair) : ExternalWalletAdapter {
        val preimages = mutableListOf<HashIDPreimageXdr>()
        private val connected = ConnectedWallet(address = keypair.getAccountId(), walletId = "test", walletName = "Test")

        override suspend fun connect(): ConnectedWallet = connected
        override suspend fun disconnect() {}
        override fun canSignFor(address: String): Boolean = address == keypair.getAccountId()
        override fun getConnectedWallets(): List<ConnectedWallet> = listOf(connected)
        override fun getWalletForAddress(address: String): ConnectedWallet? = if (canSignFor(address)) connected else null

        override suspend fun signAuthEntry(preimageXdr: String, options: SignAuthEntryOptions?): SignAuthEntryResult {
            preimages.add(HashIDPreimageXdr.decode(XdrReader(Base64.decode(preimageXdr))))
            val signature = keypair.sign(Util.hash(Base64.decode(preimageXdr)))
            return SignAuthEntryResult(signedAuthEntry = Base64.encode(signature), signerAddress = keypair.getAccountId())
        }
    }

    private fun kit(
        rpc: RecordingRpc,
        deployer: KeyPair,
        ed25519Adapter: OZExternalEd25519SignerAdapter? = null,
        walletAdapter: ExternalWalletAdapter? = null,
        webauthnProvider: WebAuthnProvider? = null,
        authDigestSchemes: Map<String, AuthDigestScheme> = emptyMap(),
        acceptedWasmHashes: List<String>? = listOf(defaultWasmHash, v08WasmHash),
        relayer: MockRelayer? = null
    ): OZSmartAccountKit {
        val kit = OZSmartAccountKit.createWithServer(
            OZSmartAccountConfig(
                rpcUrl = "https://soroban-testnet.stellar.org",
                networkPassphrase = Network.TESTNET.networkPassphrase,
                accountWasmHash = defaultWasmHash,
                webauthnVerifierAddress = webauthnVerifier,
                deployerKeypair = deployer,
                webauthnProvider = webauthnProvider,
                externalEd25519Adapter = ed25519Adapter,
                externalWallet = walletAdapter,
                authDigestSchemes = authDigestSchemes,
                acceptedWasmHashes = acceptedWasmHashes
            ),
            rpc.server,
            relayer?.client
        )
        return kit
    }

    private fun simulateJson(entries: List<SorobanAuthorizationEntryXdr>): String {
        val auth = entries.joinToString(",") { "\"${it.toXdrBase64()}\"" }
        return """
        {"jsonrpc":"2.0","id":"test-id","result":{"transactionData":"${buildMinimalSorobanData().toXdrBase64()}",
        "minResourceFee":100,"results":[{"auth":[$auth],"xdr":null}],"latestLedger":100}}
        """.trimIndent()
    }

    /**
     * The full submission script of one multi-signer operation, with [signingRead] at index 1:
     * the simulation returns [entries], the re-simulation [reSimEntries], and the RPC accepts the
     * send unless [send] is false. Without [send] the relayer submits, and the re-simulation
     * fetches the deployer account only for an envelope with source-account entries.
     */
    private fun submissionScript(
        deployer: KeyPair,
        entries: List<SorobanAuthorizationEntryXdr>,
        signingRead: String,
        reSimEntries: List<SorobanAuthorizationEntryXdr> = entries,
        send: Boolean = true
    ): List<String> {
        val account = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val envelope = send || entries.any { it.credentials is SorobanCredentialsXdr.Void }
        return listOfNotNull(
            simulateJson(entries),
            signingRead,
            simulateCountResponseJson(SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64(), sorobanData),
            account.takeIf { envelope },
            simulateJson(reSimEntries)
        ) + listOfNotNull(sendTransactionPendingResponseJson(txHash).takeIf { send })
    }

    private fun instanceRead(executable: ContractExecutableXdr) =
        contractInstanceEntriesResponseJson(wallet, executable, signingLedger)

    /** An auth entry of the G-address [address] that the wallet adapter signs directly. */
    private fun foreignEntry(address: String) = buildAuthEntry(address)

    private fun rawWalletCall(functionName: String, args: List<SCValXdr>): SorobanAuthorizationEntryXdr =
        buildAuthEntry(wallet).copy(
            rootInvocation = SorobanAuthorizedInvocationXdr(
                function = SorobanAuthorizedFunctionXdr.ContractFn(
                    InvokeContractArgsXdr(Address(wallet).toSCAddress(), SCSymbolXdr(functionName), args)
                ),
                subInvocations = emptyList()
            )
        )

    private val validDerSignature = Util.hexToBytes(
        "3044022001020304050607080910111213141516171819202122232425262728293031320220" +
            "0000000000000000000000000000000000000000000000000000000000000005"
    )

    private fun passkeyProvider(credIdBytes: ByteArray): MockWebAuthnProvider = MockWebAuthnProvider().apply {
        authenticationResult = WebAuthnAuthenticationResult(
            credentialId = credIdBytes,
            authenticatorData = ByteArray(37) { it.toByte() },
            clientDataJSON = """{"type":"webauthn.get","challenge":"test"}""".encodeToByteArray(),
            signature = validDerSignature
        )
    }

    private fun submittedOperation(rpc: RecordingRpc): InvokeHostFunctionOperation {
        val sendBody = rpc.bodies.last { rpcRequestMethod(it) == "sendTransaction" }
        val envelope = Json.parseToJsonElement(sendBody).jsonObject["params"]!!
            .jsonObject["transaction"]!!.jsonPrimitive.content
        val tx = Transaction.fromEnvelopeXdr(envelope, Network.TESTNET)
        return tx.operations.first { it is InvokeHostFunctionOperation } as InvokeHostFunctionOperation
    }

    private enum class SignerKind { PASSKEY, ED25519, WALLET }

    /**
     * A kit connected to [wallet] with one selected [signer], the RPC it records and the number of
     * times that signer was asked; [ed25519Adapter] is set for an Ed25519 signer.
     */
    private class SignerRun(
        val kit: OZSmartAccountKit,
        val rpc: RecordingRpc,
        val signer: SelectedSigner,
        val ed25519Adapter: RecordingEd25519Adapter?,
        val askedCount: () -> Int
    )

    /**
     * A [SignerRun] with one signer of [kind] whose RPC runs [script] for the deployer, by default
     * one submission of [entries] on a 0.8.0 wallet, and then answers every request with a
     * successful `getTransaction`, so a regressed refusal finishes instead of waiting.
     */
    private suspend fun signerRun(
        kind: SignerKind,
        entries: List<SorobanAuthorizationEntryXdr>,
        relayer: MockRelayer? = null,
        script: (KeyPair) -> List<String> = { submissionScript(it, entries, instanceRead(v08Executable)) }
    ): SignerRun {
        val deployer = KeyPair.random()
        val rpc = RecordingRpc(script(deployer), getTransactionSuccessResponseJson(txHash))
        val run = when (kind) {
            SignerKind.PASSKEY -> {
                val credIdBytes = MockWebAuthnProvider.testCredentialId(seed = 2)
                val provider = passkeyProvider(credIdBytes)
                val signer = SelectedSigner.Passkey(
                    credentialId = Util.base64urlEncode(credIdBytes),
                    credentialIdBytes = credIdBytes,
                    keyData = MockWebAuthnProvider.testPublicKey(seed = 2) + credIdBytes
                )
                SignerRun(kit(rpc, deployer, webauthnProvider = provider, relayer = relayer), rpc, signer, null) {
                    provider.authenticateCallCount
                }
            }
            SignerKind.ED25519 -> {
                val rawSeed = Random.nextBytes(32)
                val adapter = RecordingEd25519Adapter(KeyPair.fromSecretSeed(rawSeed))
                val kit = kit(rpc, deployer, ed25519Adapter = adapter, relayer = relayer)
                val publicKey = kit.externalSigners.addEd25519FromRawKey(rawSeed, ed25519Verifier)
                SignerRun(kit, rpc, SelectedSigner.Ed25519(ed25519Verifier, publicKey), adapter) { adapter.digests.size }
            }
            SignerKind.WALLET -> {
                val walletKey = KeyPair.random()
                val adapter = RecordingWalletAdapter(walletKey)
                SignerRun(kit(rpc, deployer, walletAdapter = adapter, relayer = relayer), rpc, SelectedSigner.Wallet(walletKey.getAccountId()), null) {
                    adapter.preimages.size
                }
            }
        }
        run.kit.setConnectedState(null, wallet)
        return run
    }

    private val genericPathRefusal =
        "Refusing a smart-account mutation on a generic signing path. Use the dedicated admin signing method."

    /**
     * Runs [call] on [run] and asserts the refusal [message] before its signer is asked and before
     * any request after the simulation.
     */
    private suspend fun assertRefusedBeforeSigning(run: SignerRun, message: String, call: suspend (OZSmartAccountKit) -> Unit) {
        val thrown = runCatching { call(run.kit) }.exceptionOrNull()

        assertEquals(0, run.askedCount(), "No signer must be asked")
        assertEquals(listOf("simulateTransaction"), run.rpc.methods, "No instance read, re-simulation or send after the refusal")
        val ex = assertIs<ValidationException.InvalidInput>(thrown)
        assertEquals(SmartAccountErrorCode.INVALID_INPUT, ex.code)
        assertEquals(message, ex.message)
    }

    private fun checkAuthArgs(preimage: HashIDPreimageXdr): List<SCValXdr> {
        val invocation = when (preimage) {
            is HashIDPreimageXdr.SorobanAuthorizationWithAddress -> preimage.value.invocation
            is HashIDPreimageXdr.SorobanAuthorization -> preimage.value.invocation
            else -> error("Unexpected preimage $preimage")
        }
        val call = (invocation.function as SorobanAuthorizedFunctionXdr.ContractFn).value
        assertEquals("__check_auth", call.functionName.value)
        assertEquals(wallet, Address.fromSCAddress(call.contractAddress).toString())
        return call.args
    }

    /** The signature payload of [entry] at the operation's expiration ledger. */
    private suspend fun payload(entry: SorobanAuthorizationEntryXdr): ByteArray =
        SmartAccountAuth.buildAuthPayloadHash(entry, expiration, Network.TESTNET.networkPassphrase)

    // MARK: - Ed25519 digest

    private suspend fun ed25519Digest(
        executable: ContractExecutableXdr,
        entry: SorobanAuthorizationEntryXdr = buildAuthEntry(wallet),
        authDigestSchemes: Map<String, AuthDigestScheme> = emptyMap(),
        acceptedWasmHashes: List<String>? = listOf(defaultWasmHash, v08WasmHash)
    ): Pair<ByteArray, SorobanAuthorizationEntryXdr> {
        val deployer = KeyPair.random()
        val rawSeed = Random.nextBytes(32)
        val adapter = RecordingEd25519Adapter(KeyPair.fromSecretSeed(rawSeed))
        val rpc = RecordingRpc(submissionScript(deployer, listOf(entry), instanceRead(executable)), getTransactionSuccessResponseJson(txHash))
        val kit = kit(
            rpc,
            deployer,
            ed25519Adapter = adapter,
            authDigestSchemes = authDigestSchemes,
            acceptedWasmHashes = acceptedWasmHashes
        )
        val publicKey = kit.externalSigners.addEd25519FromRawKey(rawSeed, ed25519Verifier)
        kit.setConnectedState(null, wallet)

        val result = kit.multiSignerManager.submitWithMultipleSigners(
            hostFunction = stubHostFunction(wallet),
            selectedSigners = listOf(SelectedSigner.Ed25519(verifierAddress = ed25519Verifier, publicKey = publicKey)),
            resolveContextRuleIds = { _, _ -> listOf(0u) }
        )
        assertTrue(result.success, "error=${result.error}")
        assertEquals(1, rpc.instanceReads(), "One instance read per operation")
        assertTrue("getLatestLedger" !in rpc.methods, "The instance read sets the expiration")
        return adapter.digests.single() to entry
    }

    @Test
    fun ed25519Signer_v08Wallet_signsThePreimageDigest() = runTest {
        val (digest, entry) = ed25519Digest(v08Executable)
        assertContentEquals(IndependentAuthDigest.preimageDigest(wallet, payload(entry), listOf(0u)), digest)
    }

    @Test
    fun ed25519Signer_legacyWallet_signsTheLegacyDigest() = runTest {
        val (digest, entry) = ed25519Digest(legacyExecutable)
        assertContentEquals(IndependentAuthDigest.legacyDigest(payload(entry), listOf(0u)), digest)
    }

    private fun defaultContextRuleScVal(
        id: UInt,
        validUntil: UInt? = null
    ): SCValXdr {
        val fields = listOf(
            "context_type" to Scv.toVec(listOf(Scv.toSymbol("Default"))),
            "id" to Scv.toUint32(id),
            "name" to Scv.toString("Default rule"),
            "policies" to Scv.toVec(emptyList()),
            "policy_ids" to Scv.toVec(emptyList()),
            "signer_ids" to Scv.toVec(emptyList()),
            "signers" to Scv.toVec(emptyList()),
            "valid_until" to (validUntil?.let { Scv.toUint32(it) } ?: Scv.toVoid())
        )
        return SCValXdr.Map(
            SCMapXdr(fields.map { (key, value) -> SCMapEntryXdr(key = Scv.toSymbol(key), `val` = value) })
        )
    }

    @Test
    fun ed25519Signer_withoutResolver_expiredRuleOnChain_signsWithTheRuleValidAtTheLatestLedger() = runTest {
        val deployer = KeyPair.random()
        val rawSeed = Random.nextBytes(32)
        val adapter = RecordingEd25519Adapter(KeyPair.fromSecretSeed(rawSeed))
        val entry = buildAuthEntry(wallet)
        val account = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val simulation = simulateJson(listOf(entry))
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val expiredRule = defaultContextRuleScVal(id = 0u, validUntil = (signingLedger - 1).toUInt())
        val validRule = defaultContextRuleScVal(id = 1u, validUntil = signingLedger.toUInt())
        val script = listOf(
            simulation,
            instanceRead(v08Executable),
            simulateCountResponseJson(SCValXdr.U32(Uint32Xdr(2u)).toXdrBase64(), sorobanData),
            simulateCountResponseJson(expiredRule.toXdrBase64(), sorobanData),
            simulateCountResponseJson(validRule.toXdrBase64(), sorobanData),
            account,
            simulation,
            sendTransactionPendingResponseJson(txHash)
        )
        val rpc = RecordingRpc(script, getTransactionSuccessResponseJson(txHash))
        val kit = kit(rpc, deployer, ed25519Adapter = adapter)
        val publicKey = kit.externalSigners.addEd25519FromRawKey(rawSeed, ed25519Verifier)
        kit.setConnectedState(null, wallet)

        val result = kit.multiSignerManager.submitWithMultipleSigners(
            hostFunction = stubHostFunction(wallet),
            selectedSigners = listOf(SelectedSigner.Ed25519(verifierAddress = ed25519Verifier, publicKey = publicKey))
        )
        assertTrue(result.success, "error=${result.error}")
        assertEquals(1, rpc.instanceReads(), "One instance read per operation")
        assertTrue("getLatestLedger" !in rpc.methods, "The instance read sets the expiration")
        assertContentEquals(
            IndependentAuthDigest.preimageDigest(wallet, payload(entry), listOf(1u)),
            adapter.digests.single()
        )
    }

    @Test
    fun managerMethods_selectedSignersAndResolver_signTheCallbackRuleIds() = runTest {
        val account = KeyPair.random().getAccountId()
        val resolver: ResolveContextRuleIds = { _, _ -> listOf(42u) }
        val cases: List<Pair<String, suspend (OZSmartAccountKit, List<SelectedSigner>, ResolveContextRuleIds) -> TransactionResult>> = listOf(
            "removeSigner(signerId)" to { kit, signers, r ->
                kit.signerManager.removeSigner(contextRuleId = 0u, signerId = 1u, selectedSigners = signers, resolveContextRuleIds = r)
            },
            "addDelegated" to { kit, signers, r ->
                kit.signerManager.addDelegated(contextRuleId = 0u, address = account, selectedSigners = signers, resolveContextRuleIds = r)
            },
            "removePolicy(policyId)" to { kit, signers, r ->
                kit.policyManager.removePolicy(contextRuleId = 0u, policyId = 1u, selectedSigners = signers, resolveContextRuleIds = r)
            },
            "addPolicy(SCValXdr)" to { kit, signers, r ->
                kit.policyManager.addPolicy(contextRuleId = 0u, policyAddress = ed25519Verifier, installParams = Scv.toVoid(), selectedSigners = signers, resolveContextRuleIds = r)
            },
            "addContextRule" to { kit, signers, r ->
                kit.contextRuleManager.addContextRule(contextType = ContextRuleType.Default, name = "rule", signers = listOf(DelegatedSigner(account)), selectedSigners = signers, resolveContextRuleIds = r)
            },
            "updateName" to { kit, signers, r ->
                kit.contextRuleManager.updateName(id = 1u, name = "rule", selectedSigners = signers, resolveContextRuleIds = r)
            },
            "updateValidUntil" to { kit, signers, r ->
                kit.contextRuleManager.updateValidUntil(id = 1u, validUntil = 2000u, selectedSigners = signers, resolveContextRuleIds = r)
            },
            "removeContextRule" to { kit, signers, r ->
                kit.contextRuleManager.removeContextRule(id = 1u, selectedSigners = signers, resolveContextRuleIds = r)
            }
        )

        val failures = mutableListOf<String>()
        for ((name, call) in cases) {
            try {
                val deployer = KeyPair.random()
                val rawSeed = Random.nextBytes(32)
                val adapter = RecordingEd25519Adapter(KeyPair.fromSecretSeed(rawSeed))
                val entry = buildAuthEntry(wallet)
                val rpc = RecordingRpc(submissionScript(deployer, listOf(entry), instanceRead(v08Executable)), getTransactionSuccessResponseJson(txHash))
                val kit = kit(rpc, deployer, ed25519Adapter = adapter)
                val publicKey = kit.externalSigners.addEd25519FromRawKey(rawSeed, ed25519Verifier)
                kit.setConnectedState(null, wallet)

                val selectedSigners = listOf(SelectedSigner.Ed25519(verifierAddress = ed25519Verifier, publicKey = publicKey))
                val result = call(kit, selectedSigners, resolver)
                assertTrue(result.success, "error=${result.error}")
                assertEquals(1, rpc.instanceReads(), "One instance read per operation")
                assertTrue("getLatestLedger" !in rpc.methods, "The instance read sets the expiration")
                assertContentEquals(
                    IndependentAuthDigest.preimageDigest(wallet, payload(entry), listOf(42u)),
                    adapter.digests.single()
                )
            } catch (e: Throwable) {
                failures.add("$name: ${e.message}")
            }
        }
        assertEquals(emptyList<String>(), failures, "Every multi-signer branch must pass the callback on")
    }

    // MARK: - Raw signer additions the contract accepts

    private fun externalSignerValue(verifierAddress: String, keyData: ByteArray): SCValXdr = Scv.toVec(
        listOf(Scv.toSymbol("External"), Scv.toAddress(Address(verifierAddress).toSCAddress()), Scv.toBytes(keyData))
    )

    /** Submits [entry] via the admin path on a 0.8.0 wallet with one Ed25519 signer, which signs its preimage digest. */
    private suspend fun assertSignsWithEd25519(entry: SorobanAuthorizationEntryXdr) {
        val deployer = KeyPair.random()
        val rawSeed = Random.nextBytes(32)
        val adapter = RecordingEd25519Adapter(KeyPair.fromSecretSeed(rawSeed))
        val rpc = RecordingRpc(submissionScript(deployer, listOf(entry), instanceRead(v08Executable)), getTransactionSuccessResponseJson(txHash))
        val kit = kit(rpc, deployer, ed25519Adapter = adapter)
        val publicKey = kit.externalSigners.addEd25519FromRawKey(rawSeed, ed25519Verifier)
        kit.setConnectedState(null, wallet)

        val rootCall = (entry.rootInvocation.function as SorobanAuthorizedFunctionXdr.ContractFn).value
        val result = kit.multiSignerManager.multiSignerAdminContractCall(
            target = wallet,
            targetFn = rootCall.functionName.value,
            targetArgs = rootCall.args,
            selectedSigners = listOf(SelectedSigner.Ed25519(verifierAddress = ed25519Verifier, publicKey = publicKey)),
            resolveContextRuleIds = { _, _ -> listOf(0u) }
        )
        assertTrue(result.success, "error=${result.error}")
        assertEquals(1, rpc.instanceReads(), "One instance read per operation")
        assertTrue("getLatestLedger" !in rpc.methods, "The instance read sets the expiration")
        assertContentEquals(IndependentAuthDigest.preimageDigest(wallet, payload(entry), listOf(0u)), adapter.digests.single())
    }

    @Test
    fun rawAddSigner_externalWithEmptyKeyData_signs() = runTest {
        assertSignsWithEd25519(rawWalletCall("add_signer", listOf(Scv.toUint32(0u), externalSignerValue(ed25519Verifier, ByteArray(0)))))
    }

    @Test
    fun rawBatchAddSigner_externalWithEmptyKeyData_signs() = runTest {
        assertSignsWithEd25519(
            rawWalletCall("batch_add_signer", listOf(Scv.toUint32(0u), Scv.toVec(listOf(externalSignerValue(ed25519Verifier, ByteArray(0))))))
        )
    }

    @Test
    fun rawAddContextRule_externalWithEmptyKeyData_signs() = runTest {
        assertSignsWithEd25519(
            rawWalletCall(
                "add_context_rule",
                listOf(
                    ContextRuleType.Default.toScVal(),
                    Scv.toString("rule"),
                    Scv.toVoid(),
                    Scv.toVec(listOf(externalSignerValue(ed25519Verifier, ByteArray(0)))),
                    SCValXdr.Map(SCMapXdr(emptyList()))
                )
            )
        )
    }

    @Test
    fun rawAddSigner_externalWithAnAccountVerifier_signs() = runTest {
        val accountVerifier = KeyPair.random().getAccountId()
        assertSignsWithEd25519(rawWalletCall("add_signer", listOf(Scv.toUint32(0u), externalSignerValue(accountVerifier, ByteArray(65) { 4 }))))
    }

    private val muxedContract: SCAddressXdr = SCAddressXdr.MuxedContract(
        MuxedContractXdr(Uint64Xdr(42uL), ContractIDXdr(HashXdr(ByteArray(32) { 7 })))
    )

    /** Submits [entry] via the admin path with an Ed25519 signer and expects the refusal naming [field], before any signer or instance read. */
    private suspend fun assertRefusedBeforeAnySigner(entry: SorobanAuthorizationEntryXdr, field: String) {
        val deployer = KeyPair.random()
        val rawSeed = Random.nextBytes(32)
        val adapter = RecordingEd25519Adapter(KeyPair.fromSecretSeed(rawSeed))
        val rpc = RecordingRpc(submissionScript(deployer, listOf(entry), instanceRead(v08Executable)))
        val kit = kit(rpc, deployer, ed25519Adapter = adapter)
        val publicKey = kit.externalSigners.addEd25519FromRawKey(rawSeed, ed25519Verifier)
        kit.setConnectedState(null, wallet)

        val rootCall = (entry.rootInvocation.function as SorobanAuthorizedFunctionXdr.ContractFn).value
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            kit.multiSignerManager.multiSignerAdminContractCall(
                target = wallet,
                targetFn = rootCall.functionName.value,
                targetArgs = rootCall.args,
                selectedSigners = listOf(SelectedSigner.Ed25519(verifierAddress = ed25519Verifier, publicKey = publicKey)),
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
        assertTrue(
            ex.message.contains("$field has an unsupported address type: SC_ADDRESS_TYPE_MUXED_CONTRACT, got: ${Address.fromSCAddress(muxedContract)}"),
            ex.message
        )
        assertEquals(0, adapter.digests.size, "No signer is asked")
        assertEquals(listOf("simulateTransaction"), rpc.methods, "No instance read after the refusal")
    }

    @Test
    fun rawAddSigner_delegatedMuxedContract_isRefusedBeforeAnySigner() = runTest {
        assertRefusedBeforeAnySigner(
            rawWalletCall("add_signer", listOf(Scv.toUint32(0u), Scv.toVec(listOf(Scv.toSymbol("Delegated"), Scv.toAddress(muxedContract))))),
            "Delegated signer address"
        )
    }

    @Test
    fun rawAddSigner_externalMuxedContractVerifier_isRefusedBeforeAnySigner() = runTest {
        assertRefusedBeforeAnySigner(
            rawWalletCall(
                "add_signer",
                listOf(Scv.toUint32(0u), Scv.toVec(listOf(Scv.toSymbol("External"), Scv.toAddress(muxedContract), Scv.toBytes(ByteArray(65) { 4 }))))
            ),
            "External signer verifier address"
        )
    }

    @Test
    fun rawAddSigner_delegatedAccount_signs() = runTest {
        val delegate = KeyPair.random().getAccountId()
        assertSignsWithEd25519(
            rawWalletCall("add_signer", listOf(Scv.toUint32(0u), Scv.toVec(listOf(Scv.toSymbol("Delegated"), Scv.toAddress(Address(delegate).toSCAddress())))))
        )
    }

    // MARK: - Delegated argument

    private suspend fun delegatedArgs(executable: ContractExecutableXdr): Pair<List<SCValXdr>, SorobanAuthorizationEntryXdr> {
        val deployer = KeyPair.random()
        val walletSigner = KeyPair.random()
        val adapter = RecordingWalletAdapter(walletSigner)
        val entry = buildAuthEntry(wallet)
        val rpc = RecordingRpc(submissionScript(deployer, listOf(entry), instanceRead(executable)), getTransactionSuccessResponseJson(txHash))
        val kit = kit(rpc, deployer, walletAdapter = adapter)
        kit.setConnectedState(null, wallet)

        val result = kit.multiSignerManager.submitWithMultipleSigners(
            hostFunction = stubHostFunction(wallet),
            selectedSigners = listOf(SelectedSigner.Wallet(address = walletSigner.getAccountId())),
            resolveContextRuleIds = { _, _ -> listOf(0u) }
        )
        assertTrue(result.success, "error=${result.error}")
        return checkAuthArgs(adapter.preimages.single()) to entry
    }

    @Test
    fun delegatedSigner_v08Wallet_authorizesThePreimage() = runTest {
        val (args, entry) = delegatedArgs(v08Executable)
        val expected = IndependentAuthDigest.preimage(wallet, payload(entry), listOf(0u))
        assertEquals(listOf(expected.toXdrBase64()), args.map { it.toXdrBase64() }, "The 0.8 argument is the AuthDigestPreimage map")
    }

    @Test
    fun delegatedSigner_legacyWallet_authorizesTheDigestBytes() = runTest {
        val (args, entry) = delegatedArgs(legacyExecutable)
        val expected = Scv.toBytes(IndependentAuthDigest.legacyDigest(payload(entry), listOf(0u)))
        assertEquals(listOf(expected.toXdrBase64()), args.map { it.toXdrBase64() })
    }

    // MARK: - Order: nothing is signed before the scheme read and the guard

    @Test
    fun foreignEntryFirst_instanceReadFails_noSignerIsAsked() = runTest {
        val deployer = KeyPair.random()
        val walletSigner = KeyPair.random()
        val walletAdapter = RecordingWalletAdapter(walletSigner)
        val rawSeed = Random.nextBytes(32)
        val ed25519Adapter = RecordingEd25519Adapter(KeyPair.fromSecretSeed(rawSeed))
        val entries = listOf(foreignEntry(walletSigner.getAccountId()), buildAuthEntry(wallet))
        val rpc = RecordingRpc(submissionScript(deployer, entries, rpcErrorJson))
        val kit = kit(rpc, deployer, ed25519Adapter = ed25519Adapter, walletAdapter = walletAdapter)
        val publicKey = kit.externalSigners.addEd25519FromRawKey(rawSeed, ed25519Verifier)
        kit.setConnectedState(null, wallet)

        assertFailsWith<SorobanRpcException> {
            kit.multiSignerManager.submitWithMultipleSigners(
                hostFunction = stubHostFunction(wallet),
                selectedSigners = listOf(
                    SelectedSigner.Wallet(address = walletSigner.getAccountId()),
                    SelectedSigner.Ed25519(verifierAddress = ed25519Verifier, publicKey = publicKey)
                ),
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
        assertEquals(0, walletAdapter.preimages.size, "The foreign entry's wallet signer must not be asked")
        assertEquals(0, ed25519Adapter.digests.size)
        assertEquals(listOf("simulateTransaction", "getLedgerEntries"), rpc.methods)
    }

    @Test
    fun foreignEntryFirst_rawBatchAddOfDefaultDeployer_refusedBeforeAnySignerOrRead() = runTest {
        val deployer = KeyPair.random()
        val walletSigner = KeyPair.random()
        val walletAdapter = RecordingWalletAdapter(walletSigner)
        val defaultDeployer = OZSmartAccountConfig.createDefaultDeployer().getAccountId()
        val batchAddArgs = listOf(
            Scv.toUint32(0u),
            Scv.toVec(listOf(Scv.toVec(listOf(Scv.toSymbol("Delegated"), Scv.toAddress(Address(defaultDeployer).toSCAddress())))))
        )
        val batchAdd = rawWalletCall("batch_add_signer", batchAddArgs)
        val entries = listOf(foreignEntry(walletSigner.getAccountId()), batchAdd)
        val rpc = RecordingRpc(submissionScript(deployer, entries, instanceRead(v08Executable)))
        val kit = kit(rpc, deployer, walletAdapter = walletAdapter)
        kit.setConnectedState(null, wallet)

        val ex = assertFailsWith<ValidationException.InvalidInput> {
            kit.multiSignerManager.multiSignerAdminContractCall(
                target = wallet,
                targetFn = "batch_add_signer",
                targetArgs = batchAddArgs,
                selectedSigners = listOf(SelectedSigner.Wallet(address = walletSigner.getAccountId())),
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
        assertTrue(ex.message.contains(defaultDeployer), "The refusal names the default deployer: ${ex.message}")
        assertEquals(0, walletAdapter.preimages.size, "The foreign entry's wallet signer must not be asked")
        assertEquals(listOf("simulateTransaction"), rpc.methods)
    }

    @Test
    fun noSmartAccountEntry_readsNoInstance() = runTest {
        val deployer = KeyPair.random()
        val walletSigner = KeyPair.random()
        val walletAdapter = RecordingWalletAdapter(walletSigner)
        val entries = listOf(foreignEntry(walletSigner.getAccountId()))
        val rpc = RecordingRpc(
            submissionScript(deployer, entries, latestLedgerResponseJson(signingLedger.toInt())),
            getTransactionSuccessResponseJson(txHash)
        )
        val kit = kit(rpc, deployer, walletAdapter = walletAdapter)
        kit.setConnectedState(null, wallet)

        val result = kit.multiSignerManager.submitWithMultipleSigners(
            hostFunction = stubHostFunction(wallet),
            selectedSigners = listOf(SelectedSigner.Wallet(address = walletSigner.getAccountId())),
            resolveContextRuleIds = { _, _ -> listOf(0u) }
        )

        assertTrue(result.success, "error=${result.error}")
        assertEquals(0, rpc.instanceReads(), "Zero instance reads without a smart account entry")
        assertEquals("getLatestLedger", rpc.methods[1])
        val signed = assertNotNull(walletAdapter.preimages.singleOrNull(), "The foreign entry is signed once")
        assertTrue(signed is HashIDPreimageXdr.SorobanAuthorization || signed is HashIDPreimageXdr.SorobanAuthorizationWithAddress)
    }

    @Test
    fun signingOperation_missingInstanceEntry_throwsSigningFailedBeforeAnySigner() = runTest {
        val deployer = KeyPair.random()
        val rawSeed = Random.nextBytes(32)
        val adapter = RecordingEd25519Adapter(KeyPair.fromSecretSeed(rawSeed))
        val entry = buildAuthEntry(wallet)
        val rpc = RecordingRpc(
            submissionScript(deployer, listOf(entry), emptyLedgerEntriesResponseJson()),
            getTransactionSuccessResponseJson(txHash)
        )
        val kit = kit(rpc, deployer, ed25519Adapter = adapter, acceptedWasmHashes = null)
        val publicKey = kit.externalSigners.addEd25519FromRawKey(rawSeed, ed25519Verifier)
        kit.setConnectedState(null, wallet)

        val ex = assertFailsWith<TransactionException.SigningFailed> {
            kit.multiSignerManager.submitWithMultipleSigners(
                hostFunction = stubHostFunction(wallet),
                selectedSigners = listOf(SelectedSigner.Ed25519(verifierAddress = ed25519Verifier, publicKey = publicKey)),
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
        assertEquals(
            "Transaction signing failed: Smart account $wallet has no contract instance entry, so its code cannot be checked before signing",
            ex.message
        )
        assertEquals(0, adapter.digests.size)
    }

    @Test
    fun signingOperation_unacceptedCode_throwsCodeNotAcceptedBeforeAnySigner() = runTest {
        val unacceptedHash = "f".repeat(64)
        val deployer = KeyPair.random()
        val rawSeed = Random.nextBytes(32)
        val adapter = RecordingEd25519Adapter(KeyPair.fromSecretSeed(rawSeed))
        val entry = buildAuthEntry(wallet)
        val executable = ContractExecutableXdr.WasmHash(HashXdr(Util.hexToBytes(unacceptedHash)))
        val rpc = RecordingRpc(
            submissionScript(deployer, listOf(entry), instanceRead(executable)),
            getTransactionSuccessResponseJson(txHash)
        )
        val kit = kit(rpc, deployer, ed25519Adapter = adapter, acceptedWasmHashes = null)
        val publicKey = kit.externalSigners.addEd25519FromRawKey(rawSeed, ed25519Verifier)
        kit.setConnectedState(null, wallet)

        val ex = assertFailsWith<WalletException.CodeNotAccepted> {
            kit.multiSignerManager.submitWithMultipleSigners(
                hostFunction = stubHostFunction(wallet),
                selectedSigners = listOf(SelectedSigner.Ed25519(verifierAddress = ed25519Verifier, publicKey = publicKey)),
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
        assertEquals(SmartAccountErrorCode.WALLET_CODE_NOT_ACCEPTED, ex.code)
        assertEquals(wallet, ex.contractId)
        assertEquals(unacceptedHash, ex.actualWasmHash)
        assertEquals(listOf(defaultWasmHash), ex.acceptedWasmHashes)
        assertEquals(0, adapter.digests.size)
    }

    @Test
    fun signingOperation_nonWasmExecutables_throwCodeNotAcceptedBeforeAnySigner() = runTest {
        val externalRef = ContractExecutableXdr.ExternalRef(
            ContractExecutableExternalRefXdr(Address(ed25519Verifier).toSCAddress(), "account-v1".encodeToByteArray())
        )
        for (executable in listOf(ContractExecutableXdr.Void, externalRef)) {
            val deployer = KeyPair.random()
            val rawSeed = Random.nextBytes(32)
            val adapter = RecordingEd25519Adapter(KeyPair.fromSecretSeed(rawSeed))
            val entry = buildAuthEntry(wallet)
            val rpc = RecordingRpc(
                submissionScript(deployer, listOf(entry), instanceRead(executable)),
                getTransactionSuccessResponseJson(txHash)
            )
            val kit = kit(rpc, deployer, ed25519Adapter = adapter, acceptedWasmHashes = null)
            val publicKey = kit.externalSigners.addEd25519FromRawKey(rawSeed, ed25519Verifier)
            kit.setConnectedState(null, wallet)

            val ex = assertFailsWith<WalletException.CodeNotAccepted> {
                kit.multiSignerManager.submitWithMultipleSigners(
                    hostFunction = stubHostFunction(wallet),
                    selectedSigners = listOf(SelectedSigner.Ed25519(verifierAddress = ed25519Verifier, publicKey = publicKey)),
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
            }
            assertEquals(SmartAccountErrorCode.WALLET_CODE_NOT_ACCEPTED, ex.code)
            assertEquals(wallet, ex.contractId)
            assertNull(ex.actualWasmHash)
            assertEquals(listOf(defaultWasmHash), ex.acceptedWasmHashes)
            assertEquals(0, adapter.digests.size)
        }
    }

    @Test
    fun ed25519Signer_v073WalletListed_signsTheLegacyDigest() = runTest {
        val v073Executable = ContractExecutableXdr.WasmHash(HashXdr(Util.hexToBytes(v073WasmHash)))
        val (digest, entry) = ed25519Digest(
            executable = v073Executable,
            acceptedWasmHashes = listOf(defaultWasmHash, v073WasmHash)
        )
        assertContentEquals(IndependentAuthDigest.legacyDigest(payload(entry), listOf(0u)), digest)
    }

    @Test
    fun ed25519Signer_ownMappedHashListed_signsThePreimageDigest() = runTest {
        val ownHash = "1f".repeat(32)
        val ownExecutable = ContractExecutableXdr.WasmHash(HashXdr(Util.hexToBytes(ownHash)))
        val (digest, entry) = ed25519Digest(
            executable = ownExecutable,
            authDigestSchemes = mapOf(ownHash to AuthDigestScheme.PREIMAGE_V1),
            acceptedWasmHashes = listOf(defaultWasmHash, ownHash)
        )
        assertContentEquals(IndependentAuthDigest.preimageDigest(wallet, payload(entry), listOf(0u)), digest)
    }

    @Test
    fun signingOperation_mappedButUnlistedBuild_throwsCodeNotAcceptedBeforeAnySigner() = runTest {
        val deployer = KeyPair.random()
        val rawSeed = Random.nextBytes(32)
        val adapter = RecordingEd25519Adapter(KeyPair.fromSecretSeed(rawSeed))
        val entry = buildAuthEntry(wallet)
        val rpc = RecordingRpc(
            listOf(instanceRead(legacyExecutable)) + submissionScript(deployer, listOf(entry), instanceRead(v08Executable)),
            getTransactionSuccessResponseJson(txHash)
        )
        val kit = kit(rpc, deployer, ed25519Adapter = adapter, acceptedWasmHashes = null)
        val publicKey = kit.externalSigners.addEd25519FromRawKey(rawSeed, ed25519Verifier)
        kit.walletOperations.connectToContract(wallet)

        val ex = assertFailsWith<WalletException.CodeNotAccepted> {
            kit.multiSignerManager.submitWithMultipleSigners(
                hostFunction = stubHostFunction(wallet),
                selectedSigners = listOf(SelectedSigner.Ed25519(verifierAddress = ed25519Verifier, publicKey = publicKey)),
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
        assertEquals(SmartAccountErrorCode.WALLET_CODE_NOT_ACCEPTED, ex.code)
        assertEquals(wallet, ex.contractId)
        assertEquals(v08WasmHash, ex.actualWasmHash)
        assertEquals(listOf(defaultWasmHash), ex.acceptedWasmHashes)
        assertEquals(0, adapter.digests.size)
    }

    // MARK: - Wallet mutation guard

    private val addDelegatedSignerArgs = listOf(
        Scv.toUint32(0u),
        Scv.toVec(listOf(Scv.toSymbol("Delegated"), Scv.toAddress(Address("GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ").toSCAddress())))
    )

    @Test
    fun multiSignerContractCall_walletMutationRoot_refusedBeforeEachSignerKind() = runTest {
        val failures = mutableListOf<String>()
        for (kind in SignerKind.entries) {
            try {
                val run = signerRun(kind, listOf(rawWalletCall("add_signer", addDelegatedSignerArgs)))
                assertRefusedBeforeSigning(run, genericPathRefusal) { kit ->
                    kit.multiSignerManager.multiSignerContractCall(
                        target = wallet,
                        targetFn = "add_signer",
                        targetArgs = addDelegatedSignerArgs,
                        selectedSigners = listOf(run.signer),
                        resolveContextRuleIds = { _, _ -> listOf(0u) }
                    )
                }
            } catch (e: Throwable) {
                failures.add("$kind: ${e.message}")
            }
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun submitWithMultipleSigners_nestedMutationBelowOtherContract_refusedBeforeAnySigner() = runTest {
        val nestedEntry = buildAuthEntry(wallet).copy(
            rootInvocation = SorobanAuthorizedInvocationXdr(
                function = SorobanAuthorizedFunctionXdr.ContractFn(
                    InvokeContractArgsXdr(Address(ed25519Verifier).toSCAddress(), SCSymbolXdr("route"), emptyList())
                ),
                subInvocations = listOf(rawWalletCall("remove_context_rule", listOf(Scv.toUint32(1u))).rootInvocation)
            )
        )
        val run = signerRun(SignerKind.ED25519, listOf(nestedEntry))
        assertRefusedBeforeSigning(run, genericPathRefusal) { kit ->
            kit.multiSignerManager.submitWithMultipleSigners(
                hostFunction = stubHostFunction(ed25519Verifier),
                selectedSigners = listOf(run.signer),
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
    }

    @Test
    fun multiSignerAdminContractCall_matchingRoot_signsAndSubmitsForEachSignerKind() = runTest {
        val args = listOf(Scv.toUint32(0u), Scv.toString("Renamed"))
        val entry = rawWalletCall("update_context_rule_name", args)
        val failures = mutableListOf<String>()
        for (kind in SignerKind.entries) {
            try {
                val run = signerRun(kind, listOf(entry))
                val result = run.kit.multiSignerManager.multiSignerAdminContractCall(
                    target = wallet,
                    targetFn = "update_context_rule_name",
                    targetArgs = args,
                    selectedSigners = listOf(run.signer),
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
                assertTrue(result.success, "error=${result.error}")
                assertEquals(1, run.askedCount(), "The signer signs once")
                assertEquals(1, run.rpc.instanceReads(), "One instance read per operation")
                assertTrue("getLatestLedger" !in run.rpc.methods, "The instance read sets the expiration")
                run.ed25519Adapter?.let {
                    assertContentEquals(IndependentAuthDigest.preimageDigest(wallet, payload(entry), listOf(0u)), it.digests.single())
                }
            } catch (e: Throwable) {
                failures.add("$kind: ${e.message}")
            }
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun multiSignerAdminContractCall_simulatedRootArgumentDiffers_refusedBeforeAnySigner() = runTest {
        val run = signerRun(
            SignerKind.ED25519,
            listOf(rawWalletCall("update_context_rule_name", listOf(Scv.toUint32(0u), Scv.toString("Tampered"))))
        )
        assertRefusedBeforeSigning(run, "The admin authorization root does not match the transaction host function.") { kit ->
            kit.multiSignerManager.multiSignerAdminContractCall(
                target = wallet,
                targetFn = "update_context_rule_name",
                targetArgs = listOf(Scv.toUint32(0u), Scv.toString("Renamed")),
                selectedSigners = listOf(run.signer),
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
    }

    @Test
    fun foreignEntryFirst_refusedSmartAccountMutationAfterForeignEntry_asksNoSigner() = runTest {
        val deployer = KeyPair.random()
        val walletSigner = KeyPair.random()
        val walletAdapter = RecordingWalletAdapter(walletSigner)
        val rawSeed = Random.nextBytes(32)
        val ed25519Adapter = RecordingEd25519Adapter(KeyPair.fromSecretSeed(rawSeed))
        val mutationEntry = rawWalletCall("remove_context_rule", listOf(Scv.toUint32(1u)))
        val entries = listOf(foreignEntry(walletSigner.getAccountId()), mutationEntry)
        val rpc = RecordingRpc(submissionScript(deployer, entries, instanceRead(v08Executable)), getTransactionSuccessResponseJson(txHash))
        val kit = kit(rpc, deployer, ed25519Adapter = ed25519Adapter, walletAdapter = walletAdapter)
        val publicKey = kit.externalSigners.addEd25519FromRawKey(rawSeed, ed25519Verifier)
        kit.setConnectedState(null, wallet)

        val ex = assertFailsWith<ValidationException.InvalidInput> {
            kit.multiSignerManager.submitWithMultipleSigners(
                hostFunction = stubHostFunction(wallet),
                selectedSigners = listOf(
                    SelectedSigner.Wallet(walletSigner.getAccountId()),
                    SelectedSigner.Ed25519(ed25519Verifier, publicKey)
                ),
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
        assertEquals(SmartAccountErrorCode.INVALID_INPUT, ex.code)
        assertEquals(genericPathRefusal, ex.message)
        assertEquals(0, walletAdapter.preimages.size, "Foreign wallet signer must not be asked")
        assertEquals(0, ed25519Adapter.digests.size)
        assertEquals(listOf("simulateTransaction"), rpc.methods)
    }

    @Test
    fun multiSignerAdminContractCall_twoSmartAccountEntries_signsBothForHarmlessPlusMutationAndTwoMatchingRoots() = runTest {
        val args = listOf(Scv.toUint32(0u), Scv.toString("Renamed"))
        val mutation = rawWalletCall("update_context_rule_name", args)
        val harmless = buildAuthEntry(wallet).withNonce(101L)

        for (entries in listOf(listOf(harmless, mutation), listOf(mutation, mutation.withNonce(202L)))) {
            val run = signerRun(SignerKind.ED25519, entries)
            val result = run.kit.multiSignerManager.multiSignerAdminContractCall(
                target = wallet,
                targetFn = "update_context_rule_name",
                targetArgs = args,
                selectedSigners = listOf(run.signer),
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
            assertTrue(result.success, "error=${result.error}")
            assertEquals(2, run.askedCount(), "Both smart account entries must be signed")
        }
    }

    @Test
    fun submitWithMultipleSigners_muxedContractCredentialAddress_refusedBeforeAnySigner() = runTest {
        val run = signerRun(SignerKind.ED25519, listOf(buildAuthEntry(ed25519Verifier).withCredentialAddress(muxedContract)))
        assertRefusedBeforeSigning(run, "Auth entry credential address has an unsupported address type: scAddressTypeMuxedContract") { kit ->
            kit.multiSignerManager.submitWithMultipleSigners(
                hostFunction = stubHostFunction(ed25519Verifier),
                selectedSigners = listOf(run.signer),
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
    }

    @Test
    fun submitWithMultipleSigners_sourceAccountEntryBesideValidSmartAccountEntry_passesSourceAccountThroughUnchanged() = runTest {
        val sourceEntry = buildAuthEntry(ed25519Verifier).copy(credentials = SorobanCredentialsXdr.Void)
        val run = signerRun(SignerKind.ED25519, listOf(sourceEntry, buildAuthEntry(wallet)))

        val result = run.kit.multiSignerManager.submitWithMultipleSigners(
            hostFunction = stubHostFunction(ed25519Verifier),
            selectedSigners = listOf(run.signer),
            resolveContextRuleIds = { _, _ -> listOf(0u) }
        )
        assertTrue(result.success, "error=${result.error}")
        assertEquals(1, run.askedCount())
        val submitted = submittedOperation(run.rpc).auth
        assertEquals(2, submitted.size)
        assertEquals(sourceEntry.toXdrBase64(), submitted[0].toXdrBase64())
        val signedCreds = assertIs<SorobanCredentialsXdr.Address>(submitted[1].credentials).value
        assertEquals(expiration, signedCreds.signatureExpirationLedger.value)
        assertNotEquals(SCValXdr.Void(SCValTypeXdr.SCV_VOID), signedCreds.signature)
    }

    @Test
    fun multiSignerExecuteAndSubmit_matchingRootSucceeds_mismatchedTargetRefused() = runTest {
        val targetArgs = listOf(Scv.toUint32(9u))
        fun executeEntry(target: String) = rawWalletCall(
            "execute",
            listOf(Scv.toAddress(Address(target).toSCAddress()), Scv.toSymbol("vote"), Scv.toVec(targetArgs))
        )
        val execute: suspend (SignerRun) -> TransactionResult = { run ->
            run.kit.multiSignerManager.multiSignerExecuteAndSubmit(
                target = ed25519Verifier,
                targetFn = "vote",
                targetArgs = targetArgs,
                selectedSigners = listOf(run.signer),
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }

        val matching = signerRun(SignerKind.ED25519, listOf(executeEntry(ed25519Verifier)))
        val result = execute(matching)
        assertTrue(result.success, "error=${result.error}")
        assertEquals(1, matching.askedCount())

        val mismatched = signerRun(SignerKind.ED25519, listOf(executeEntry(webauthnVerifier)))
        assertRefusedBeforeSigning(mismatched, "The admin authorization root does not match the transaction host function.") {
            execute(mismatched)
        }
    }

    @Test
    fun submitWithMultipleSigners_resolverMutatesReceivedEntry_submittedEntryUnchanged() = runTest {
        val originalEntry = buildAuthEntry(wallet).copy(
            rootInvocation = SorobanAuthorizedInvocationXdr(
                function = SorobanAuthorizedFunctionXdr.ContractFn(
                    InvokeContractArgsXdr(
                        contractAddress = Address(ed25519Verifier).toSCAddress(),
                        functionName = SCSymbolXdr("pay"),
                        args = listOf(Scv.toUint32(10u), Scv.toBytes(byteArrayOf(1, 2, 3, 4)))
                    )
                ),
                subInvocations = emptyList()
            )
        )
        val originalRootXdr = XdrWriter().apply { originalEntry.rootInvocation.encode(this) }.toByteArray()
        val originalCreds = (originalEntry.credentials as SorobanCredentialsXdr.Address).value
        val run = signerRun(SignerKind.ED25519, listOf(originalEntry))

        val result = run.kit.multiSignerManager.submitWithMultipleSigners(
            hostFunction = stubHostFunction(ed25519Verifier),
            selectedSigners = listOf(run.signer),
            resolveContextRuleIds = { receivedEntry, _ ->
                ((receivedEntry.credentials as SorobanCredentialsXdr.Address).value.address as SCAddressXdr.ContractId)
                    .value.value.value.fill(0xAA.toByte())
                val call = (receivedEntry.rootInvocation.function as SorobanAuthorizedFunctionXdr.ContractFn).value
                @Suppress("UNCHECKED_CAST")
                (call.args as MutableList<SCValXdr>)[0] = Scv.toUint32(999u)
                (call.args[1] as SCValXdr.Bytes).value.value.fill(0xFF.toByte())
                listOf(0u)
            }
        )
        assertTrue(result.success, "error=${result.error}")

        val submitted = submittedOperation(run.rpc).auth.single()
        val submittedCreds = assertIs<SorobanCredentialsXdr.Address>(submitted.credentials).value
        assertEquals(wallet, Address.fromSCAddress(submittedCreds.address).toString())
        assertEquals(originalCreds.nonce, submittedCreds.nonce)
        assertContentEquals(originalRootXdr, XdrWriter().apply { submitted.rootInvocation.encode(this) }.toByteArray())
        assertEquals(expiration, submittedCreds.signatureExpirationLedger.value)
        assertNotEquals(SCValXdr.Void(SCValTypeXdr.SCV_VOID), submittedCreds.signature)
        assertContentEquals(
            IndependentAuthDigest.preimageDigest(wallet, payload(originalEntry), listOf(0u)),
            assertNotNull(run.ed25519Adapter).digests.single()
        )
    }

    @Test
    fun submitWithMultipleSigners_resolverMutatesCallerHostFunction_submittedOperationKeepsOriginalHostFunction() = runTest {
        val run = signerRun(SignerKind.ED25519, listOf(buildAuthEntry(wallet)))
        val mutableBytes = byteArrayOf(1, 2, 3, 4)
        val mutableArgs = mutableListOf<SCValXdr>(Scv.toUint32(10u), Scv.toBytes(mutableBytes))
        val hostFunction = HostFunctionXdr.InvokeContract(
            InvokeContractArgsXdr(Address(ed25519Verifier).toSCAddress(), SCSymbolXdr("pay"), mutableArgs)
        )
        val originalHostFunctionXdr = hostFunction.toXdrBase64()

        val result = run.kit.multiSignerManager.submitWithMultipleSigners(
            hostFunction = hostFunction,
            selectedSigners = listOf(run.signer),
            resolveContextRuleIds = { _, _ ->
                mutableArgs[0] = Scv.toUint32(999u)
                mutableBytes.fill(0x7F.toByte())
                listOf(0u)
            }
        )
        assertTrue(result.success, "error=${result.error}")
        assertEquals(originalHostFunctionXdr, submittedOperation(run.rpc).hostFunction.toXdrBase64())
    }

    @Test
    fun submitWithMultipleSigners_reSimulationReturnsOtherAuth_submitsExactlyTheSignedEntries() = runTest {
        val walletEntry = buildAuthEntry(wallet)
        assertSubmitsSignedEntries(
            firstAuths = mapOf(
                "a smart account entry" to listOf(walletEntry),
                "no entry" to emptyList(),
                "a source-account and a smart account entry" to
                    listOf(buildAuthEntry(ed25519Verifier).copy(credentials = SorobanCredentialsXdr.Void), walletEntry)
            ),
            reSimAuths = mapOf(
                "another contract's entry" to listOf(buildAuthEntry(ed25519Verifier).withNonce(99999L)),
                "no entry" to emptyList(),
                "a wallet mutation entry" to listOf(rawWalletCall("remove_context_rule", listOf(Scv.toUint32(1u))))
            ),
            submit = { firstAuth, reSimAuth, relayer, bodies ->
                // Without a smart account entry the signing read is the latest ledger.
                val signingRead = if (firstAuth.isEmpty()) latestLedgerResponseJson(signingLedger.toInt()) else instanceRead(v08Executable)
                val run = signerRun(SignerKind.ED25519, firstAuth, relayer) { deployer ->
                    submissionScript(deployer, firstAuth, signingRead, reSimEntries = reSimAuth, send = relayer == null)
                }
                val result = run.kit.multiSignerManager.submitWithMultipleSigners(
                    hostFunction = stubHostFunction(ed25519Verifier),
                    selectedSigners = listOf(run.signer),
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
                assertTrue(result.success, "error=${result.error}")
                bodies.addAll(run.rpc.bodies)
            },
            assertSigned = { firstAuth, signed -> assertSignedInOrder(firstAuth, signed, expiration) }
        )
    }
}
