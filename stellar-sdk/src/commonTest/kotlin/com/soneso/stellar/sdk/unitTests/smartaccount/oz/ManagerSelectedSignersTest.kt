//
//  ManagerSelectedSignersTest.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.unitTests.smartaccount.oz

import com.soneso.stellar.sdk.unitTests.smartaccount.MockWebAuthnProvider
import com.soneso.stellar.sdk.unitTests.smartaccount.RecordingEd25519Adapter
import com.soneso.stellar.sdk.unitTests.smartaccount.buildAccountEntryXdr
import com.soneso.stellar.sdk.unitTests.smartaccount.buildConfig
import com.soneso.stellar.sdk.unitTests.smartaccount.buildMinimalSorobanData
import com.soneso.stellar.sdk.unitTests.smartaccount.contractInstanceEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.getTransactionSuccessResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.ledgerEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.rpcRequestMethod
import com.soneso.stellar.sdk.unitTests.smartaccount.sendTransactionPendingResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.simulateCountResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.simulateWithAuthResponseJson
import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.InvokeHostFunctionOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.StrKey
import com.soneso.stellar.sdk.Transaction
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.smartaccount.core.DelegatedSigner
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountSigner
import com.soneso.stellar.sdk.smartaccount.core.SubmissionMethod
import com.soneso.stellar.sdk.smartaccount.core.ValidationException
import com.soneso.stellar.sdk.smartaccount.core.WalletException
import com.soneso.stellar.sdk.smartaccount.oz.ContextRuleType
import com.soneso.stellar.sdk.smartaccount.oz.CredentialDeploymentStatus
import com.soneso.stellar.sdk.smartaccount.oz.InMemoryStorageAdapter
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountConfig
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.PolicyInstallParams
import com.soneso.stellar.sdk.smartaccount.oz.SelectedSigner
import com.soneso.stellar.sdk.smartaccount.oz.StoredCredential
import com.soneso.stellar.sdk.smartaccount.oz.TransactionResult
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnAuthenticationResult
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnRegistrationResult
import com.soneso.stellar.sdk.xdr.ContractExecutableXdr
import com.soneso.stellar.sdk.xdr.HashXdr
import com.soneso.stellar.sdk.xdr.HostFunctionXdr
import com.soneso.stellar.sdk.xdr.Int64Xdr
import com.soneso.stellar.sdk.xdr.InvokeContractArgsXdr
import com.soneso.stellar.sdk.xdr.LedgerKeyXdr
import com.soneso.stellar.sdk.xdr.SCMapEntryXdr
import com.soneso.stellar.sdk.xdr.SCMapXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.xdr.SorobanAddressCredentialsXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizationEntryXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizedFunctionXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizedInvocationXdr
import com.soneso.stellar.sdk.xdr.SorobanCredentialsXdr
import com.soneso.stellar.sdk.xdr.Uint32Xdr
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
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Unit tests verifying that the `selectedSigners` and `forceMethod` parameters on
 * [OZSignerManager], [OZPolicyManager], and [OZContextRuleManager] methods are
 * correctly accepted and routed.
 *
 * These tests exercise input validation paths that do not require a live Soroban
 * server. Network-dependent behavior (actual multi-signer signing) is covered by
 * integration tests.
 *
 * Each method is tested in two scenarios:
 * - Not connected: throws [WalletException.NotConnected] regardless of selectedSigners
 * - Connected with invalid input: throws the appropriate validation error, confirming
 *   the method accepted the selectedSigners parameter and reached the next validation
 */
class ManagerSelectedSignersTest {

    // ========================================================================
    // Fixtures
    // ========================================================================

    private val validContractId = "CAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD2KM"
    private val validAccountAddress = "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ"

    private suspend fun createConnectedKit(): OZSmartAccountKit {
        val kit = OZSmartAccountKit.create(buildConfig())
        kit.setConnectedState("test-credential-id", validContractId)
        return kit
    }

    private fun passkeySignerStub() = SelectedSigner.Passkey(
        credentialId = null,
        credentialIdBytes = null,
        keyData = null
    )

    private fun walletSignerStub() = SelectedSigner.Wallet(address = validAccountAddress)

    private val multiSigners = listOf(passkeySignerStub(), walletSignerStub())

    // ========================================================================
    // OZSignerManager.addDelegated — selectedSigners
    // ========================================================================

    @Test
    fun testAddDelegated_notConnected_withSelectedSigners_throwsNotConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.signerManager.addDelegated(
                contextRuleId = 0u,
                address = validAccountAddress,
                selectedSigners = multiSigners
            )
        }
    }

    @Test
    fun testAddDelegated_connected_withSelectedSigners_reachesAddressValidation() = runTest {
        val kit = createConnectedKit()
        // Invalid address should trigger validation after the not-connected check passes.
        assertFailsWith<ValidationException.InvalidAddress> {
            kit.signerManager.addDelegated(
                contextRuleId = 0u,
                address = "INVALID",
                selectedSigners = multiSigners
            )
        }
    }

    // ========================================================================
    // OZSignerManager.addEd25519 — selectedSigners
    // ========================================================================

    @Test
    fun testAddEd25519_notConnected_withSelectedSigners_throwsNotConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.signerManager.addEd25519(
                contextRuleId = 0u,
                verifierAddress = validContractId,
                publicKey = ByteArray(32),
                selectedSigners = multiSigners
            )
        }
    }

    @Test
    fun testAddEd25519_connected_withSelectedSigners_reachesKeyValidation() = runTest {
        val kit = createConnectedKit()
        // Wrong key size should trigger validation after the not-connected check passes.
        assertFailsWith<ValidationException.InvalidInput> {
            kit.signerManager.addEd25519(
                contextRuleId = 0u,
                verifierAddress = validContractId,
                publicKey = ByteArray(10), // Invalid size
                selectedSigners = multiSigners
            )
        }
    }

    // ========================================================================
    // OZSignerManager.addPasskey — selectedSigners
    // ========================================================================

    @Test
    fun testAddPasskey_notConnected_withSelectedSigners_throwsNotConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.signerManager.addPasskey(
                contextRuleId = 0u,
                publicKey = ByteArray(65),
                credentialId = ByteArray(16),
                selectedSigners = multiSigners
            )
        }
    }

    @Test
    fun testAddPasskey_connected_withSelectedSigners_reachesKeyValidation() = runTest {
        val kit = createConnectedKit()
        // Wrong public key size should trigger validation.
        assertFailsWith<ValidationException.InvalidInput> {
            kit.signerManager.addPasskey(
                contextRuleId = 0u,
                publicKey = ByteArray(10), // Invalid size (should be 65)
                credentialId = ByteArray(16),
                selectedSigners = multiSigners
            )
        }
    }

    // ========================================================================
    // OZSignerManager.removeSigner — selectedSigners
    // ========================================================================

    @Test
    fun testRemoveSigner_notConnected_withSelectedSigners_throwsNotConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.signerManager.removeSigner(
                contextRuleId = 0u,
                signerId = 1u,
                selectedSigners = multiSigners
            )
        }
    }

    @Test
    fun testRemoveSignerBySigner_notConnected_throwsNotConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.signerManager.removeSigner(
                contextRuleId = 0u,
                signer = DelegatedSigner(address = "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ"),
                selectedSigners = multiSigners
            )
        }
    }

    // ========================================================================
    // OZPolicyManager.addPolicy — selectedSigners
    // ========================================================================

    @Test
    fun testAddPolicy_notConnected_withSelectedSigners_throwsNotConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.policyManager.addPolicy(
                contextRuleId = 0u,
                policyAddress = validContractId,
                installParams = Scv.toVoid(),
                selectedSigners = multiSigners
            )
        }
    }

    @Test
    fun testAddPolicy_connected_withSelectedSigners_reachesAddressValidation() = runTest {
        val kit = createConnectedKit()
        assertFailsWith<ValidationException.InvalidAddress> {
            kit.policyManager.addPolicy(
                contextRuleId = 0u,
                policyAddress = "INVALID",
                installParams = Scv.toVoid(),
                selectedSigners = multiSigners
            )
        }
    }

    // ========================================================================
    // OZPolicyManager.removePolicy — selectedSigners
    // ========================================================================

    @Test
    fun testRemovePolicy_notConnected_withSelectedSigners_throwsNotConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.policyManager.removePolicy(
                contextRuleId = 0u,
                policyId = 1u,
                selectedSigners = multiSigners
            )
        }
    }

    @Test
    fun testRemovePolicyByAddress_notConnected_throwsNotConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.policyManager.removePolicy(
                contextRuleId = 0u,
                policyAddress = "CAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD2KM",
                selectedSigners = multiSigners
            )
        }
    }

    // ========================================================================
    // OZContextRuleManager.updateName — selectedSigners
    // ========================================================================

    @Test
    fun testUpdateName_notConnected_withSelectedSigners_throwsNotConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.contextRuleManager.updateName(
                id = 0u,
                name = "New Name",
                selectedSigners = multiSigners
            )
        }
    }

    @Test
    fun testUpdateName_connected_withSelectedSigners_reachesInputValidation() = runTest {
        val kit = createConnectedKit()
        assertFailsWith<ValidationException.InvalidInput> {
            kit.contextRuleManager.updateName(
                id = 0u,
                name = "", // Empty name is invalid
                selectedSigners = multiSigners
            )
        }
    }

    // ========================================================================
    // OZContextRuleManager.updateValidUntil — selectedSigners
    // ========================================================================

    @Test
    fun testUpdateValidUntil_notConnected_withSelectedSigners_throwsNotConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.contextRuleManager.updateValidUntil(
                id = 0u,
                validUntil = 100u,
                selectedSigners = multiSigners
            )
        }
    }

    // ========================================================================
    // OZSignerManager.addNewPasskeySigner — selectedSigners
    // ========================================================================

    @Test
    fun testAddNewPasskeySigner_notConnected_withSelectedSigners_throwsNotConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.signerManager.addNewPasskeySigner(
                contextRuleId = 0u,
                userName = "test",
                selectedSigners = multiSigners
            )
        }
    }

    // ========================================================================
    // Default parameter value — methods callable without selectedSigners
    // ========================================================================

    @Test
    fun testAddDelegated_defaultSelectedSigners_isEmptyList() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        // Calling without selectedSigners should compile and use the default empty list.
        // It will throw NotConnected before reaching the signers parameter logic.
        assertFailsWith<WalletException.NotConnected> {
            kit.signerManager.addDelegated(
                contextRuleId = 0u,
                address = validAccountAddress
            )
        }
    }

    @Test
    fun testRemoveSigner_defaultSelectedSigners_isEmptyList() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.signerManager.removeSigner(
                contextRuleId = 0u,
                signerId = 1u
            )
        }
    }

    @Test
    fun testAddPolicy_defaultSelectedSigners_isEmptyList() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.policyManager.addPolicy(
                contextRuleId = 0u,
                policyAddress = validContractId,
                installParams = Scv.toVoid()
            )
        }
    }

    @Test
    fun testRemovePolicy_defaultSelectedSigners_isEmptyList() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.policyManager.removePolicy(
                contextRuleId = 0u,
                policyId = 1u
            )
        }
    }

    @Test
    fun testUpdateName_notConnected_throwsWalletNotConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.contextRuleManager.updateName(
                id = 0u,
                name = "Test"
            )
        }
    }

    @Test
    fun testUpdateValidUntil_notConnected_throwsWalletNotConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.contextRuleManager.updateValidUntil(
                id = 0u,
                validUntil = 100u
            )
        }
    }

    // ========================================================================
    // OZContextRuleManager.addContextRule — selectedSigners
    // ========================================================================

    @Test
    fun testAddContextRule_withSelectedSigners_notConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.contextRuleManager.addContextRule(
                contextType = ContextRuleType.Default,
                name = "TestRule",
                signers = emptyList(),
                selectedSigners = multiSigners
            )
        }
    }

    @Test
    fun testAddContextRule_defaultSelectedSigners() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        // Calling without selectedSigners should compile and use the default empty list.
        assertFailsWith<WalletException.NotConnected> {
            kit.contextRuleManager.addContextRule(
                contextType = ContextRuleType.Default,
                name = "TestRule",
                signers = emptyList()
            )
        }
    }

    // ========================================================================
    // OZContextRuleManager.removeContextRule — selectedSigners
    // ========================================================================

    @Test
    fun testRemoveContextRule_withSelectedSigners_notConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.contextRuleManager.removeContextRule(
                id = 0u,
                selectedSigners = multiSigners
            )
        }
    }

    @Test
    fun testRemoveContextRule_defaultSelectedSigners() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        // Calling without selectedSigners should compile and use the default empty list.
        assertFailsWith<WalletException.NotConnected> {
            kit.contextRuleManager.removeContextRule(
                id = 0u
            )
        }
    }

    // ========================================================================
    // forceMethod parameter — accepted by manager methods
    // ========================================================================

    @Test
    fun testAddDelegated_withForceMethod_notConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.signerManager.addDelegated(
                contextRuleId = 0u,
                address = validAccountAddress,
                forceMethod = SubmissionMethod.RPC
            )
        }
    }

    @Test
    fun testRemovePolicy_withForceMethod_notConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.policyManager.removePolicy(
                contextRuleId = 0u,
                policyId = 1u,
                forceMethod = SubmissionMethod.RPC
            )
        }
    }

    @Test
    fun testAddContextRule_withForceMethod_notConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.contextRuleManager.addContextRule(
                contextType = ContextRuleType.Default,
                name = "TestRule",
                signers = emptyList(),
                forceMethod = SubmissionMethod.RELAYER
            )
        }
    }

    @Test
    fun testRemoveContextRule_withForceMethod_notConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.contextRuleManager.removeContextRule(
                id = 0u,
                forceMethod = SubmissionMethod.RPC
            )
        }
    }

    @Test
    fun testRemoveSigner_withForceMethod_notConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.signerManager.removeSigner(
                contextRuleId = 0u,
                signerId = 1u,
                forceMethod = SubmissionMethod.RPC
            )
        }
    }

    @Test
    fun testUpdateValidUntil_withForceMethod_notConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.contextRuleManager.updateValidUntil(
                id = 0u,
                validUntil = 100u,
                forceMethod = SubmissionMethod.RELAYER
            )
        }
    }

    @Test
    fun testAddSpendingLimit_withForceMethod_notConnected() = runTest {
        val kit = OZSmartAccountKit.create(buildConfig())
        assertFailsWith<WalletException.NotConnected> {
            kit.policyManager.addSpendingLimit(
                contextRuleId = 0u,
                policyAddress = validContractId,
                spendingLimit = "100",
                periodLedgers = 17280u,
                forceMethod = SubmissionMethod.RPC
            )
        }
    }

    // ========================================================================
    // Admin intent end-to-end across all submitting manager methods (both routes)
    // ========================================================================

    private val defaultWasmHash = "1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a"
    private val v08WasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1"
    private val validDerSignature = Util.hexToBytes(
        "302502200102030405060708091011121314151617181920212223242526272829303132" +
            "020105"
    )
    private val ed25519Verifier = StrKey.encodeContract(ByteArray(32) { (it + 40).toByte() })
    private val policyContract = StrKey.encodeContract(ByteArray(32) { (it + 50).toByte() })

    private fun lookupRuleScVal(delegated: DelegatedSigner): SCValXdr {
        val fields = listOf(
            "context_type" to Scv.toVec(listOf(Scv.toSymbol("Default"))),
            "id" to Scv.toUint32(0u),
            "name" to Scv.toString("Default"),
            "policies" to Scv.toVec(listOf(Scv.toAddress(Address(policyContract).toSCAddress()))),
            "policy_ids" to Scv.toVec(listOf(Scv.toUint32(9u))),
            "signer_ids" to Scv.toVec(listOf(Scv.toUint32(7u))),
            "signers" to Scv.toVec(listOf(delegated.toScVal())),
            "valid_until" to Scv.toVoid()
        )
        return SCValXdr.Map(
            SCMapXdr(fields.map { (key, value) -> SCMapEntryXdr(Scv.toSymbol(key), value) })
        )
    }

    /**
     * Dynamic RPC mock that reflects each simulated wallet mutation back as a smart-account
     * authorization entry whose root equals the submitted host function (or returns [lookupRule]
     * for read-only `get_context_rule` / `get_context_rules_count` queries).
     */
    private fun adminReflectingMockServer(
        deployer: KeyPair,
        wallet: String,
        lookupRule: SCValXdr,
        txHash: String,
        onMutationSimulated: (InvokeContractArgsXdr) -> Unit
    ): SorobanServer {
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val instanceJson = contractInstanceEntriesResponseJson(
            wallet,
            ContractExecutableXdr.WasmHash(HashXdr(Util.hexToBytes(v08WasmHash))),
            latestLedger = 1000L
        )
        val countZeroJson = simulateCountResponseJson(SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64(), sorobanData)
        val ruleJson = simulateCountResponseJson(lookupRule.toXdrBase64(), sorobanData)

        val engine = MockEngine { request ->
            val body = request.body.toByteArray().decodeToString()
            val method = rpcRequestMethod(body)
            val response = when (method) {
                "getLedgerEntries" -> {
                    val keys = Json.parseToJsonElement(body).jsonObject["params"]!!.jsonObject["keys"]!!.jsonArray
                    val isContractData = keys.any { LedgerKeyXdr.fromXdrBase64(it.jsonPrimitive.content) is LedgerKeyXdr.ContractData }
                    if (isContractData) instanceJson else accountJson
                }
                "simulateTransaction" -> {
                    val envelope = Json.parseToJsonElement(body).jsonObject["params"]!!
                        .jsonObject["transaction"]!!.jsonPrimitive.content
                    val tx = Transaction.fromEnvelopeXdr(envelope, Network.TESTNET)
                    val op = tx.operations.single() as InvokeHostFunctionOperation
                    val invoke = (op.hostFunction as HostFunctionXdr.InvokeContract).value
                    when (invoke.functionName.value) {
                        "get_context_rules_count" -> countZeroJson
                        "get_context_rule" -> ruleJson
                        else -> {
                            if (op.auth.isEmpty()) {
                                onMutationSimulated(invoke)
                                val entry = SorobanAuthorizationEntryXdr(
                                    credentials = SorobanCredentialsXdr.Address(
                                        SorobanAddressCredentialsXdr(
                                            address = Address(wallet).toSCAddress(),
                                            nonce = Int64Xdr(12345L),
                                            signatureExpirationLedger = Uint32Xdr(0u),
                                            signature = Scv.toVoid()
                                        )
                                    ),
                                    rootInvocation = SorobanAuthorizedInvocationXdr(
                                        function = SorobanAuthorizedFunctionXdr.ContractFn(invoke),
                                        subInvocations = emptyList()
                                    )
                                )
                                simulateWithAuthResponseJson(entry.toXdrBase64(), sorobanData)
                            } else {
                                simulateWithAuthResponseJson(op.auth.first().toXdrBase64(), sorobanData)
                            }
                        }
                    }
                }
                "sendTransaction" -> sendTransactionPendingResponseJson(txHash)
                "getTransaction" -> getTransactionSuccessResponseJson(txHash)
                else -> error("Unexpected RPC method: $method")
            }
            respond(
                content = ByteReadChannel(response),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        return SorobanServer(
            "https://soroban-testnet.stellar.org",
            HttpClient(engine) {
                install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true; isLenient = true }) }
            }
        )
    }

    @Test
    fun allSubmittingManagerMethods_passAdminIntent_onSingleSignerAndMultiSignerRoutes() = runTest {
        val delegated = DelegatedSigner(validAccountAddress)
        val lookupRule = lookupRuleScVal(delegated)
        val credIdBytes = MockWebAuthnProvider.testCredentialId(seed = 5)
        val credId = Util.base64urlEncode(credIdBytes)
        val pubKey = MockWebAuthnProvider.testPublicKey(seed = 5)

        val cases: List<Triple<String, String, suspend (OZSmartAccountKit, List<SelectedSigner>) -> TransactionResult>> = listOf(
            Triple("addNewPasskeySigner", "add_signer") { kit, signers ->
                kit.signerManager.addNewPasskeySigner(
                    contextRuleId = 0u,
                    userName = "Backup",
                    selectedSigners = signers,
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                ).transactionResult
            },
            Triple("addPasskey", "add_signer") { kit, signers ->
                kit.signerManager.addPasskey(
                    contextRuleId = 0u,
                    publicKey = pubKey,
                    credentialId = credIdBytes,
                    selectedSigners = signers,
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
            },
            Triple("addDelegated", "add_signer") { kit, signers ->
                kit.signerManager.addDelegated(
                    contextRuleId = 0u,
                    address = validAccountAddress,
                    selectedSigners = signers,
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
            },
            Triple("addEd25519", "add_signer") { kit, signers ->
                kit.signerManager.addEd25519(
                    contextRuleId = 0u,
                    verifierAddress = ed25519Verifier,
                    publicKey = ByteArray(32) { 1 },
                    selectedSigners = signers,
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
            },
            Triple("removeSigner(signerId)", "remove_signer") { kit, signers ->
                kit.signerManager.removeSigner(
                    contextRuleId = 0u,
                    signerId = 7u,
                    selectedSigners = signers,
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
            },
            Triple("removeSigner(signer)", "remove_signer") { kit, signers ->
                kit.signerManager.removeSigner(
                    contextRuleId = 0u,
                    signer = delegated,
                    selectedSigners = signers,
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
            },
            Triple("addSimpleThreshold", "add_policy") { kit, signers ->
                kit.policyManager.addSimpleThreshold(
                    contextRuleId = 0u,
                    policyAddress = policyContract,
                    threshold = 1u,
                    selectedSigners = signers,
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
            },
            Triple("addWeightedThreshold", "add_policy") { kit, signers ->
                kit.policyManager.addWeightedThreshold(
                    contextRuleId = 0u,
                    policyAddress = policyContract,
                    signerWeights = mapOf<SmartAccountSigner, UInt>(delegated to 1u),
                    threshold = 1u,
                    selectedSigners = signers,
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
            },
            Triple("addSpendingLimit", "add_policy") { kit, signers ->
                kit.policyManager.addSpendingLimit(
                    contextRuleId = 0u,
                    policyAddress = policyContract,
                    spendingLimit = "10",
                    periodLedgers = 100u,
                    selectedSigners = signers,
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
            },
            Triple("addPolicy(SCValXdr)", "add_policy") { kit, signers ->
                kit.policyManager.addPolicy(
                    contextRuleId = 0u,
                    policyAddress = policyContract,
                    installParams = Scv.toVoid(),
                    selectedSigners = signers,
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
            },
            Triple("addPolicy(PolicyInstallParams)", "add_policy") { kit, signers ->
                kit.policyManager.addPolicy(
                    contextRuleId = 0u,
                    policyAddress = policyContract,
                    installParams = PolicyInstallParams.SimpleThreshold(1u),
                    selectedSigners = signers,
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
            },
            Triple("removePolicy(policyId)", "remove_policy") { kit, signers ->
                kit.policyManager.removePolicy(
                    contextRuleId = 0u,
                    policyId = 9u,
                    selectedSigners = signers,
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
            },
            Triple("removePolicy(policyAddress)", "remove_policy") { kit, signers ->
                kit.policyManager.removePolicy(
                    contextRuleId = 0u,
                    policyAddress = policyContract,
                    selectedSigners = signers,
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
            },
            Triple("addContextRule", "add_context_rule") { kit, signers ->
                kit.contextRuleManager.addContextRule(
                    contextType = ContextRuleType.Default,
                    name = "Rule",
                    signers = listOf(delegated),
                    selectedSigners = signers,
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
            },
            Triple("updateName", "update_context_rule_name") { kit, signers ->
                kit.contextRuleManager.updateName(
                    id = 0u,
                    name = "Renamed",
                    selectedSigners = signers,
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
            },
            Triple("updateValidUntil", "update_context_rule_valid_until") { kit, signers ->
                kit.contextRuleManager.updateValidUntil(
                    id = 0u,
                    validUntil = 2000u,
                    selectedSigners = signers,
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
            },
            Triple("removeContextRule", "remove_context_rule") { kit, signers ->
                kit.contextRuleManager.removeContextRule(
                    id = 1u,
                    selectedSigners = signers,
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
            }
        )

        val failures = mutableListOf<String>()
        for ((name, expectedFn, call) in cases) {
            for (useMultiSigner in listOf(false, true)) {
                val route = if (useMultiSigner) "multi-signer" else "single-signer"
                try {
                    val deployer = KeyPair.random()
                    val storage = InMemoryStorageAdapter()
                    // An approved record of the connected passkey, which addNewPasskeySigner requires.
                    storage.save(
                        StoredCredential(
                            credentialId = credId,
                            publicKey = pubKey,
                            contractId = validContractId,
                            transports = listOf("internal"),
                            deploymentStatus = CredentialDeploymentStatus.DEPLOYED,
                            birthWasmHash = defaultWasmHash
                        )
                    )
                    val provider = MockWebAuthnProvider().apply {
                        registrationResult = WebAuthnRegistrationResult(
                            credentialId = MockWebAuthnProvider.testCredentialId(seed = 9),
                            publicKey = MockWebAuthnProvider.testPublicKey(seed = 9),
                            attestationObject = MockWebAuthnProvider.testAttestationObject(seed = 9),
                            transports = listOf("internal"),
                            deviceType = "multiDevice",
                            backedUp = true
                        )
                        authenticationResult = WebAuthnAuthenticationResult(
                            credentialId = credIdBytes,
                            authenticatorData = ByteArray(37) { it.toByte() },
                            clientDataJSON = """{"type":"webauthn.get","challenge":"test"}""".encodeToByteArray(),
                            signature = validDerSignature
                        )
                    }
                    val edSeed = Random.nextBytes(32)
                    val edAdapter = RecordingEd25519Adapter(KeyPair.fromSecretSeed(edSeed))
                    var observedFn: String? = null
                    val txHash = "a0b1c2d3e4f5061728394a5b6c7d8e9f00112233445566778899aabbccddeeff"
                    val server = adminReflectingMockServer(deployer, validContractId, lookupRule, txHash) { invoke ->
                        assertEquals(validContractId, Address.fromSCAddress(invoke.contractAddress).toString())
                        observedFn = invoke.functionName.value
                    }
                    val config = OZSmartAccountConfig(
                        rpcUrl = "https://soroban-testnet.stellar.org",
                        networkPassphrase = Network.TESTNET.networkPassphrase,
                        accountWasmHash = defaultWasmHash,
                        webauthnVerifierAddress = VERIFIER_A,
                        deployerKeypair = deployer,
                        webauthnProvider = provider,
                        storage = storage,
                        acceptedWasmHashes = listOf(defaultWasmHash, v08WasmHash),
                        externalEd25519Adapter = edAdapter
                    )
                    val kit = OZSmartAccountKit.createWithServer(config, server)
                    kit.setConnectedState(credId, validContractId)

                    val selectedSigners = if (useMultiSigner) {
                        val edKey = kit.externalSigners.addEd25519FromRawKey(edSeed, ed25519Verifier)
                        listOf(SelectedSigner.Ed25519(ed25519Verifier, edKey))
                    } else {
                        emptyList()
                    }

                    val result = call(kit, selectedSigners)
                    assertTrue(result.success, "error=${result.error}")
                    assertEquals(expectedFn, observedFn)
                    if (useMultiSigner) {
                        assertEquals(1, edAdapter.digests.size, "Ed25519 signer must sign once")
                    } else {
                        assertEquals(1, provider.authenticateCallCount, "Passkey must sign once")
                    }
                } catch (e: Throwable) {
                    failures.add("$name ($route): ${e.message}")
                }
            }
        }
        assertEquals(emptyList<String>(), failures, "Every manager method must pass admin intent on both routes")
    }
}
