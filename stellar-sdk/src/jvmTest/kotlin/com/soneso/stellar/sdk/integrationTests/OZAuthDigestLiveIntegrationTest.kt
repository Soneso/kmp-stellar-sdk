//
//  OZAuthDigestLiveIntegrationTest.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.integrationTests

import com.ionspin.kotlin.bignum.integer.BigInteger
import com.soneso.stellar.sdk.AbstractTransaction
import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.AssetTypeNative
import com.soneso.stellar.sdk.Auth
import com.soneso.stellar.sdk.FeeBumpTransaction
import com.soneso.stellar.sdk.InvokeHostFunctionOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.SetOptionsOperation
import com.soneso.stellar.sdk.SignerKey
import com.soneso.stellar.sdk.Transaction
import com.soneso.stellar.sdk.TransactionBuilder
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.addressCredentials
import com.soneso.stellar.sdk.contract.ContractClient
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.rpc.exception.AccountNotFoundException
import com.soneso.stellar.sdk.rpc.responses.GetTransactionStatus
import com.soneso.stellar.sdk.rpc.responses.SendTransactionStatus
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.secureRandomBytes
import com.soneso.stellar.sdk.smartaccount.core.AuthDigestScheme
import com.soneso.stellar.sdk.smartaccount.core.ContractErrorCodes
import com.soneso.stellar.sdk.smartaccount.core.DelegatedSigner
import com.soneso.stellar.sdk.smartaccount.core.ExternalSigner
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountAuth
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountAuthPayloadCodec
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountErrorCode
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountSigner
import com.soneso.stellar.sdk.smartaccount.core.TransactionException
import com.soneso.stellar.sdk.smartaccount.core.ValidationException
import com.soneso.stellar.sdk.smartaccount.core.WalletException
import com.soneso.stellar.sdk.smartaccount.oz.AllowCredential
import com.soneso.stellar.sdk.smartaccount.oz.ConnectedWallet
import com.soneso.stellar.sdk.smartaccount.oz.ContextRuleType
import com.soneso.stellar.sdk.smartaccount.oz.ExternalWalletAdapter
import com.soneso.stellar.sdk.smartaccount.oz.OZBuilders
import com.soneso.stellar.sdk.smartaccount.oz.OZConstants
import com.soneso.stellar.sdk.smartaccount.oz.OZDeployerSigner
import com.soneso.stellar.sdk.smartaccount.oz.OZIndexerClient
import com.soneso.stellar.sdk.smartaccount.oz.OZPolicyManager
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountConfig
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.PolicyInstallParams
import com.soneso.stellar.sdk.smartaccount.oz.SelectedSigner
import com.soneso.stellar.sdk.smartaccount.oz.SignAuthEntryOptions
import com.soneso.stellar.sdk.smartaccount.oz.SignAuthEntryResult
import com.soneso.stellar.sdk.smartaccount.oz.TransactionResult
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnAuthenticationResult
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnProvider
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnRegistrationResult
import com.soneso.stellar.sdk.unitTests.smartaccount.IndependentAuthDigest
import com.soneso.stellar.sdk.util.TestResourceUtil
import com.soneso.stellar.sdk.xdr.SCBytesXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizationEntryXdr
import com.soneso.stellar.sdk.xdr.fromXdrBase64
import com.soneso.stellar.sdk.xdr.toXdrBase64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.math.BigInteger as JavaBigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import com.soneso.stellar.sdk.horizon.HorizonServer
import com.soneso.stellar.sdk.horizon.exceptions.BadRequestException
import com.soneso.stellar.sdk.horizon.responses.AccountResponse
import com.soneso.stellar.sdk.smartaccount.core.WalletProvenanceReason
import com.soneso.stellar.sdk.smartaccount.oz.ConnectWalletResult
import com.soneso.stellar.sdk.smartaccount.oz.CreateWalletResult
import com.soneso.stellar.sdk.smartaccount.oz.CredentialDeploymentStatus
import com.soneso.stellar.sdk.smartaccount.oz.CredentialLookupResponse
import com.soneso.stellar.sdk.smartaccount.oz.InMemoryStorageAdapter
import com.soneso.stellar.sdk.smartaccount.oz.OZWalletOperations
import com.soneso.stellar.sdk.smartaccount.oz.StorageAdapter
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json

/**
 * Live gate for signing on OpenZeppelin stellar-accounts wallets on testnet.
 *
 * Every case deploys a wallet of its own from a Friendbot-funded deployer, with one signer on the
 * Default rule, and funds it with native asset through the asset contract before it signs. A
 * case passes only when the network accepts the signatures the SDK produced, so a passing
 * transfer proves that the signer signed the digest the wallet's code checks.
 *
 * - Case A: passkey signer created through `createWallet`, one transfer through `submit`.
 * - Case B: Ed25519 External signer set by the constructor, one transfer through the
 *   multi-signer path. On a 0.8.0 wallet, case F follows on the entry B signed: the wallet's
 *   `auth_digest` view is simulated for that entry and compared with the local digest.
 * - Case C: Delegated signer (a Friendbot-funded account) set by the constructor, one transfer
 *   through the multi-signer path.
 * - Case D: as B; the signer adds a `CallContract` rule for the native asset contract with a
 *   second Ed25519 signer and a spending-limit policy, the second signer transfers under the
 *   limit with that rule selected explicitly, and a transfer over the limit is rejected.
 * - Case E (0.8.0 only): as B; the signer adds a `CreateContractExternalRef` rule with a second
 *   Ed25519 signer, and the second signer deploys a contract by that external reference with
 *   the rule found by resolution.
 *
 * The 0.7 regression runs cases A to D on wallets of the stellar-accounts 0.7.0 build. The smoke
 * test runs a deployment and a transfer through the Soneso relayer proxy and two lookups on the
 * Mercury indexer.
 *
 * The software passkey ([SoftwareP256WebAuthnProvider]) uses the JVM's P-256 implementation, so
 * the class runs on the JVM target only. Every key is generated at run time and never printed;
 * the `RESULT` lines name the case, the wallet and the transaction hash or the error.
 */
class OZAuthDigestLiveIntegrationTest {

    /** An account build with the spending-limit policy its rules use. */
    private class AccountBuild(val label: String, val wasmHash: String, val spendingLimitPolicy: String)

    private val rpcUrl = "https://soroban-testnet.stellar.org"
    private val network = Network.TESTNET
    private val webauthnVerifier = "CB26VN37RCVNTHJZDEPK6IRO2MMTS3Z2IEO5JD5BINY2OOJ5KKJG7NKY"
    private val ed25519Verifier = "CAW2Z46INPO5VIJEILMYSSEOLBVJIIII5GOE3TN5EUURSRM2FJCF7AJ6"
    private val relayerUrl = "https://smart-account-relayer-proxy-next.soneso.workers.dev"
    private val horizonUrl = "https://horizon-testnet.stellar.org"

    /** SimpleThreshold policy contract deployed on testnet, for the 0.7.0 build. */
    private val thresholdPolicy = "CAZJ3UVRY3R3S5C5BH32GMYBRSN23N75ZEEXEOLXOUUAHDFIMVP4AXUC"

    private val v080 = AccountBuild(
        label = "0.8.0",
        wasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1",
        spendingLimitPolicy = "CC3CEYQAP6NPNFIYSWL5MVZRCPJZGWX4XO7WDEJOUVGO2FZX5OONYPA5"
    )
    private val v070 = AccountBuild(
        label = "0.7.0",
        wasmHash = "86b49fe03f7df0ad1c2a28bd8361b923ab57096e09f397f92f0c00ae3bd06d28",
        spendingLimitPolicy = "CBQE7L3UNP5IR4I7IBKLS7NV256WHR5TTH26HTMUIK7WXJC6J64RSE2L"
    )

    /** The 0.7.0 build with the 0.8.0 spending-limit policy on its rule. */
    private val v070WithV080Policy = AccountBuild(
        label = "0.7.0 with the 0.8.0 spending limit",
        wasmHash = v070.wasmHash,
        spendingLimitPolicy = v080.spendingLimitPolicy
    )

    /** Spending limit of case D: 10 XLM in stroops per day. */
    private val spendingLimitStroops = BigInteger.fromLong(100_000_000L)
    private val spendingPeriodLedgers = 17_280u

    // ========================================================================
    // 0.8.0 cases
    // ========================================================================

    @Test
    fun testV080CaseA_passkeyTransfer() = live { caseA(v080) }

    @Test
    fun testV080CaseB_ed25519Transfer_thenCaseF_authDigestView() = live {
        val signed = caseB(v080)
        caseF(signed)
    }

    @Test
    fun testV080CaseC_delegatedTransfer() = live { caseC(v080) }

    @Test
    fun testV080CaseD_ruleWithSpendingLimit() = live { caseD(v080) }

    @Test
    fun testV080CaseE_externalRefRuleDeploysByReference() = live { caseE(v080) }

    // ========================================================================
    // 0.7 regression
    // ========================================================================

    @Test
    fun testV070CaseA_passkeyTransfer() = live { caseA(v070) }

    @Test
    fun testV070CaseB_ed25519Transfer() = live { caseB(v070) }

    @Test
    fun testV070CaseC_delegatedTransfer() = live { caseC(v070) }

    @Test
    fun testV070CaseD_ruleWithSpendingLimit() = live { caseD(v070) }

    @Test
    fun testV070CaseD_ruleWithV080SpendingLimit() = live { caseD(v070WithV080Policy) }

    @Test
    fun testCodeIdentity_refusesUnacceptedBuild_thenAcceptsListedBuild() = live {
        val deployer = fundedAccount()
        val signerPublicKey = KeyPair.random().getPublicKey()
        val walletId = deployWallet(deployer, v070, listOf(ExternalSigner(ed25519Verifier, signerPublicKey)))

        val defaultKit = kit(v080, deployer)
        try {
            val ex = assertFailsWith<WalletException.CodeNotAccepted> {
                defaultKit.walletOperations.connectToContract(walletId)
            }
            assertEquals(walletId, ex.contractId)
            assertEquals(v070.wasmHash, ex.actualWasmHash)
            assertEquals(listOf(v080.wasmHash), ex.acceptedWasmHashes)
            assertFalse(defaultKit.isConnected)
        } finally {
            defaultKit.close()
        }

        val acceptingKit = kit(
            build = v080,
            deployer = deployer,
            authDigestSchemes = mapOf(v070.wasmHash to AuthDigestScheme.LEGACY_CONCAT),
            acceptedWasmHashes = listOf(v080.wasmHash, v070.wasmHash)
        )
        try {
            val connected = acceptingKit.walletOperations.connectToContract(walletId)
            assertEquals(walletId, connected)
            assertTrue(acceptingKit.isConnected)
            assertEquals(walletId, acceptingKit.contractId)
        } finally {
            acceptingKit.close()
        }
    }

    @Test
    fun testAdminCall_refusesGenericMutation_thenRenamesRuleOnAdminPath() = live {
        val deployer = fundedAccount()
        val kit = kit(v080, deployer)
        try {
            val publicKey = kit.externalSigners.addEd25519FromRawKey(secureRandomBytes(32), ed25519Verifier)
            val walletId = deployWallet(deployer, v080, listOf(ExternalSigner(ed25519Verifier, publicKey)))
            kit.walletOperations.connectToContract(walletId)

            val ruleId = kit.contextRuleManager.listContextRules().first().id
            val args = listOf(Scv.toUint32(ruleId), Scv.toString("Renamed"))
            val signers = listOf(SelectedSigner.Ed25519(ed25519Verifier, publicKey))

            val ex = assertFailsWith<ValidationException.InvalidInput> {
                kit.multiSignerManager.multiSignerContractCall(
                    target = walletId,
                    targetFn = "update_context_rule_name",
                    targetArgs = args,
                    selectedSigners = signers
                )
            }
            assertEquals(SmartAccountErrorCode.INVALID_INPUT, ex.code)
            assertEquals(
                "Refusing a smart-account mutation on a generic signing path. Use the dedicated admin signing method.",
                ex.message
            )

            val outcome = kit.multiSignerManager.multiSignerAdminContractCall(
                target = walletId,
                targetFn = "update_context_rule_name",
                targetArgs = args,
                selectedSigners = signers
            )
            requireSuccess("admin-rename", v080, walletId, outcome)

            val renamed = kit.contextRuleManager.listContextRules().single { it.id == ruleId }
            assertEquals("Renamed", renamed.name)
        } finally {
            kit.close()
        }
    }

    // ========================================================================
    // Relayer proxy and indexer
    // ========================================================================

    @Test
    fun testSharedDefaultDeployer_relayerDeployment() = live {
        val kit = kit(v080, OZSmartAccountConfig.createDefaultDeployer(),
            webauthnProvider = SoftwareP256WebAuthnProvider(), relayerUrl = relayerUrl)
        try {
            val created = kit.walletOperations.createWallet(userName = "Shared deployer", autoSubmit = true)
            assertTrue(assertNotNull(created.transactionHash).isNotEmpty())
            assertNull(created.signedTransactionXdr)
            assertNotNull(created.relayerPayload)
            SorobanServer(rpcUrl).use { server ->
                var instance = server.getContractData(created.contractId, Scv.toLedgerKeyContractInstance(), SorobanServer.Durability.PERSISTENT)
                for (attempt in 1..10) {
                    if (instance != null) break
                    realDelay(2000)
                    instance = server.getContractData(created.contractId, Scv.toLedgerKeyContractInstance(), SorobanServer.Durability.PERSISTENT)
                }
                assertNotNull(instance, "The deployed contract must be readable from RPC")
            }
            assertEquals(created.contractId, kit.contractId)
            result("shared-relayer-deploy", v080, created.contractId, created.transactionHash)
        } finally {
            kit.close()
        }
    }

    @Test
    fun testDeployerSigner_multisigDeployer_refusesOneSignatureThenDeploysWithTwo() = live {
        // The relayer proxy allowlists this fixed deployer. Its master key has weight 0, and the two
        // fixed test signers of weight 1 reach its thresholds of 2 only together.
        val deployer = KeyPair.fromSecretSeed(Util.hash("soneso-smart-account-deployer-signer-test".encodeToByteArray()))
        assertEquals("GDQPJLYUUOATPPYMSLTSTVVW4N3XV73CDY3YH4EPFC34I5EISQYWT5PS", deployer.getAccountId())
        val (first, second) = listOf(1, 2)
            .map { KeyPair.fromSecretSeed(Util.hash("soneso-smart-account-deployer-signer-test-signer-$it".encodeToByteArray())) }
        requireMultisigDeployer(deployer, first, second)
        // The network takes the signatures in ascending order of the raw public keys.
        val testSigners = listOf(first, second).sortedWith { a, b -> Util.compareBytesUnsigned(a.getPublicKey(), b.getPublicKey()) }
        var signingKeys = testSigners.take(1)
        val signer = object : OZDeployerSigner {
            override val address = deployer.getAccountId()
            override suspend fun signAuthEntry(entryXdr: String): String {
                var entry = SorobanAuthorizationEntryXdr.fromXdrBase64(entryXdr)
                val expiration = assertNotNull(entry.credentials.addressCredentials()).signatureExpirationLedger.value.toLong()
                for (key in signingKeys) entry = Auth.authorizeEntry(entry, key, expiration, network)
                return entry.toXdrBase64()
            }
        }
        val kit = OZSmartAccountKit.create(
            OZSmartAccountConfig(
                rpcUrl = rpcUrl,
                networkPassphrase = network.networkPassphrase,
                accountWasmHash = v080.wasmHash,
                webauthnVerifierAddress = webauthnVerifier,
                webauthnProvider = SoftwareP256WebAuthnProvider(),
                relayerUrl = relayerUrl,
                deployerSigner = signer
            )
        )
        try {
            // One signature of weight 1 stays below the medium threshold of 2.
            val refused = assertFailsWith<TransactionException.SubmissionFailed> {
                kit.walletOperations.createWallet(userName = "Deployer signer", autoSubmit = true)
            }
            assertEquals("Transaction submission failed: Deployment relayer error: Submission simulation failed", refused.message)
            val record = kit.getStorage().getAll().single()
            result("signer-one-signature-refused", v080, record.contractId.orEmpty(), error = refused.message)
            assertEquals(CredentialDeploymentStatus.FAILED, record.deploymentStatus)

            signingKeys = testSigners
            val deployed = kit.walletOperations.deployPendingCredential(record.credentialId)
            SorobanServer(rpcUrl).use { server ->
                var instance = server.getContractData(deployed.contractId, Scv.toLedgerKeyContractInstance(), SorobanServer.Durability.PERSISTENT)
                for (attempt in 1..10) {
                    if (instance != null) break
                    realDelay(2000)
                    instance = server.getContractData(deployed.contractId, Scv.toLedgerKeyContractInstance(), SorobanServer.Durability.PERSISTENT)
                }
                assertNotNull(instance, "The deployed contract must be readable from RPC")
            }
            assertTrue(kit.isConnected)
            assertEquals(deployed.contractId, kit.contractId)
            result("signer-two-signatures-deploy", v080, deployed.contractId, deployed.transactionHash)
        } finally {
            kit.close()
        }
    }

    @Test
    fun testSmoke_relayerDeployAndTransfer_indexerLookups() = live {
        val deployer = fundedAccount()

        // A passkey wallet deployed by createWallet through the relayer.
        val provider = SoftwareP256WebAuthnProvider()
        val passkeyKit = kit(v080, deployer, webauthnProvider = provider, relayerUrl = relayerUrl)
        val passkeyWallet = try {
            val created = passkeyKit.walletOperations.createWallet(userName = "Relayer smoke", autoSubmit = true)
            result("smoke-relayer-deploy", v080, created.contractId, created.transactionHash)
            assertNotNull(created.transactionHash, "the relayer deployment must report a transaction hash")
            created
        } finally {
            passkeyKit.close()
        }

        // The proxy sponsors only passkey wallet deployments, so this Ed25519 wallet
        // deploys through the RPC and its transfer runs through the relayer.
        val ed25519Kit = kit(v080, deployer, relayerUrl = relayerUrl)
        val ed25519Wallet = try {
            val publicKey = ed25519Kit.externalSigners.addEd25519FromRawKey(secureRandomBytes(32), ed25519Verifier)
            val walletId = deployWallet(
                deployer, v080, listOf(ExternalSigner(ed25519Verifier, publicKey))
            )
            ed25519Kit.walletOperations.connectToContract(walletId)
            ed25519Kit.transactionOperations.fundWallet(nativeAssetContract())
            val transfer = ed25519Kit.multiSignerManager.multiSignerTransfer(
                tokenContract = nativeAssetContract(),
                recipient = deployer.getAccountId(),
                amount = "1",
                selectedSigners = listOf(SelectedSigner.Ed25519(ed25519Verifier, publicKey))
            )
            requireSuccess("smoke-relayer-transfer", v080, walletId, transfer)
            walletId
        } finally {
            ed25519Kit.close()
        }

        // The indexer returns the Ed25519 wallet under its verifier and the passkey wallet
        // under its credential.
        val indexer = assertNotNull(OZIndexerClient.forNetwork(network.networkPassphrase))
        try {
            assumeIndexerReachable(assertNotNull(OZIndexerClient.getDefaultUrl(network.networkPassphrase)))
            awaitIndexed("smoke-indexer-address", ed25519Wallet) {
                indexer.lookupByAddress(ed25519Verifier).contracts.map { it.contractId }
            }
            awaitIndexed("smoke-indexer-credential", passkeyWallet.contractId) {
                indexer.lookupByCredentialId(passkeyWallet.credentialId).contracts.map { it.contractId }
            }
        } finally {
            indexer.close()
        }
    }

    // ========================================================================
    // Verified passkey connect
    // ========================================================================

    @Test
    fun testPasskeyConnect_emptyStorage_verifiesAndApproves_thenRestoresWithoutAssertion() = live {
        val deployer = fundedAccount()
        val provider = SoftwareP256WebAuthnProvider()
        val created = createWalletAndAwaitIndexing(v080, deployer, provider)

        // A tampered assertion signs another challenge; the verifier refuses it.
        val tamperedKit = kit(v080, deployer, webauthnProvider = ChallengeTamperingProvider(provider))
        try {
            val refusal = assertFailsWith<WalletException.OwnershipUnverified> {
                tamperedKit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(prompt = true))
            }
            println("RESULT case=connect-tampered build=${v080.label} wallet=${created.contractId} error=${refusal.message}")
            assertNull(tamperedKit.credentialManager.getCredential(created.credentialId))
        } finally {
            tamperedKit.close()
        }

        val storage = InMemoryStorageAdapter()
        val connectKit = kit(v080, deployer, webauthnProvider = provider, storage = storage)
        try {
            val connected = assertIs<ConnectWalletResult.Connected>(
                connectKit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(prompt = true))
            )
            assertEquals(created.contractId, connected.contractId)
            val record = assertNotNull(storage.get(created.credentialId))
            assertEquals(CredentialDeploymentStatus.DEPLOYED, record.deploymentStatus)
            assertEquals(v080.wasmHash, record.birthWasmHash)
            println("RESULT case=connect-empty-storage build=${v080.label} wallet=${connected.contractId} approved=true")
        } finally {
            connectKit.close()
        }

        // The approved record restores the session without a prompt or a history read.
        val restoreKit = kit(v080, deployer, webauthnProvider = NoPromptProvider, storage = storage)
        try {
            val restored = assertIs<ConnectWalletResult.Connected>(restoreKit.walletOperations.connectWallet())
            assertTrue(restored.restoredFromSession)
            assertEquals(created.contractId, restored.contractId)
            println("RESULT case=connect-restore build=${v080.label} wallet=${restored.contractId} restoredFromSession=true")
        } finally {
            restoreKit.close()
        }
    }

    @Test
    fun testBirthVerification_fromRpcAndHorizon_unknownHashIsUnavailable() = live {
        val deployer = fundedAccount()
        val provider = SoftwareP256WebAuthnProvider()
        val kit = kit(v080, deployer, webauthnProvider = provider)
        val created = try {
            kit.walletOperations.createWallet(userName = "Birth", autoSubmit = true)
        } finally {
            kit.close()
        }
        val hash = assertNotNull(created.transactionHash)
        val config = kit.config

        val rpcKit = OZSmartAccountKit.create(config)
        try {
            val birth = rpcKit.walletProvenance.verifyBirth(created.contractId, created.credentialId, hash, 0)
            assertEquals(v080.wasmHash, birth.birthWasmHash)
            println("RESULT case=birth-rpc build=${v080.label} wallet=${created.contractId} tx=$hash")
        } finally {
            rpcKit.close()
        }

        // An RPC that holds no transaction sends the lookup to SDF testnet Horizon.
        val horizon = HorizonServer(horizonUrl)
        awaitHorizonTransaction(horizon, hash)
        val horizonKit = OZSmartAccountKit.createWithServer(config, rpcWithoutTransactions(), horizonServer = horizon)
        try {
            val birth = horizonKit.walletProvenance.verifyBirth(created.contractId, created.credentialId, hash, 0)
            assertEquals(v080.wasmHash, birth.birthWasmHash)
            println("RESULT case=birth-horizon build=${v080.label} wallet=${created.contractId} tx=$hash")

            val unknownHash = Util.bytesToHex(secureRandomBytes(32))
            val error = assertFailsWith<WalletException.ProvenanceUnverified> {
                horizonKit.walletProvenance.verifyBirth(created.contractId, created.credentialId, unknownHash, 0)
            }
            assertEquals(WalletProvenanceReason.CREATION_HISTORY_UNAVAILABLE, error.reason)
            println("RESULT case=birth-horizon-unknown wallet=${created.contractId} reason=${error.reason}")
        } finally {
            horizonKit.close()
        }
    }

    @Test
    fun testPasskeyConnect_walletOfAnAcceptedPolicySet_connectsOnEmptyStorage() = live {
        val deployer = fundedAccount()
        val provider = SoftwareP256WebAuthnProvider()
        val policySet = mapOf(thresholdPolicy to PolicyInstallParams.SimpleThreshold(threshold = 1u).toScVal())
        val created = createWalletAndAwaitIndexing(v070, deployer, provider, policySet)

        val storage = InMemoryStorageAdapter()
        val connectKit = kit(
            v070, deployer, webauthnProvider = provider, storage = storage, acceptedPolicySets = listOf(policySet)
        )
        try {
            val connected = assertIs<ConnectWalletResult.Connected>(
                connectKit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(prompt = true))
            )
            assertEquals(created.contractId, connected.contractId)
            val record = assertNotNull(storage.get(created.credentialId))
            assertEquals(CredentialDeploymentStatus.DEPLOYED, record.deploymentStatus)
            assertEquals(v070.wasmHash, record.birthWasmHash)
            println("RESULT case=connect-policy-set build=${v070.label} wallet=${connected.contractId} approved=true")
        } finally {
            connectKit.close()
        }
    }

    // ========================================================================
    // Sync, adding and confirming
    // ========================================================================

    @Test
    fun testSyncAndAddition_approvedAndUnapprovedRecords_addedPasskeyConnectsWithoutAssertion() = live {
        val deployer = fundedAccount()
        val provider = SoftwareP256WebAuthnProvider()
        val storage = InMemoryStorageAdapter()
        val kit = kit(v080, deployer, webauthnProvider = provider, storage = storage)
        try {
            val created = kit.walletOperations.createWallet(userName = "Sync", autoSubmit = true)
            val creationHash = assertNotNull(created.transactionHash)
            result("create", v080, created.contractId, creationHash)

            // The approved record reads rule 0; an unapproved record with the creation hash verifies the birth.
            assertTrue(kit.credentialManager.sync(created.credentialId))
            println("RESULT case=sync-approved build=${v080.label} wallet=${created.contractId} synced=true")
            val approved = assertNotNull(storage.get(created.credentialId))
            val unapproved = approved.copy(
                deploymentStatus = CredentialDeploymentStatus.FAILED, birthWasmHash = null, deploymentTransactionHash = creationHash,
                deploymentError = "earlier attempt"
            )
            val unapprovedStorage = InMemoryStorageAdapter().also { it.save(unapproved) }
            val syncKit = kit(v080, deployer, storage = unapprovedStorage)
            try {
                assertTrue(syncKit.credentialManager.sync(created.credentialId))
                val after = assertNotNull(unapprovedStorage.get(created.credentialId))
                assertEquals(CredentialDeploymentStatus.PENDING, after.deploymentStatus)
                assertNull(after.birthWasmHash)
                println("RESULT case=sync-unapproved build=${v080.label} wallet=${created.contractId} synced=true status=${after.deploymentStatus}")
            } finally {
                syncKit.close()
            }

            val added = kit.signerManager.addNewPasskeySigner(contextRuleId = 0u, userName = "Second")
            assertTrue(added.transactionResult.success, "${added.transactionResult.error}")
            val addedRecord = assertNotNull(storage.get(added.credentialId))
            assertEquals(CredentialDeploymentStatus.DEPLOYED, addedRecord.deploymentStatus)
            assertEquals(0u, addedRecord.contextRuleId)
            assertEquals(v080.wasmHash, addedRecord.birthWasmHash)
            result("add-passkey", v080, created.contractId, added.transactionResult.hash)

            val addedKit = kit(v080, deployer, webauthnProvider = NoPromptProvider, storage = storage)
            try {
                val connected = assertIs<ConnectWalletResult.Connected>(addedKit.walletOperations.connectWallet(
                    OZWalletOperations.ConnectWalletOptions(credentialId = added.credentialId, contractId = created.contractId)
                ))
                assertEquals(added.credentialId, connected.credentialId)
                assertTrue(addedKit.credentialManager.sync(added.credentialId))
                println("RESULT case=connect-added build=${v080.label} wallet=${connected.contractId} credential=${connected.credentialId} prompt=false")
            } finally {
                addedKit.close()
            }
        } finally {
            kit.close()
        }
    }

    @Test
    fun testPasskeyConfirmation_secondKitWithEmptyStorage_confirmsTheAddedPasskeyAndConnectsWithIt() = live {
        val deployer = fundedAccount()
        val provider = SoftwareP256WebAuthnProvider()
        val firstStorage = InMemoryStorageAdapter()
        val created = createWalletAndAwaitIndexing(v080, deployer, provider, storage = firstStorage)

        val firstKit = kit(v080, deployer, webauthnProvider = provider, storage = firstStorage)
        val added = try {
            firstKit.walletOperations.connectWallet(
                OZWalletOperations.ConnectWalletOptions(credentialId = created.credentialId, contractId = created.contractId)
            )
            firstKit.signerManager.addNewPasskeySigner(contextRuleId = 0u, userName = "Second").also {
                assertTrue(it.transactionResult.success, "${it.transactionResult.error}")
                result("add-passkey", v080, created.contractId, it.transactionResult.hash)
            }
        } finally {
            firstKit.close()
        }

        // The second device connects with the creating passkey, then confirms the added one.
        val secondStorage = InMemoryStorageAdapter()
        val secondKit = kit(v080, deployer, webauthnProvider = provider, storage = secondStorage)
        try {
            assertIs<ConnectWalletResult.Connected>(secondKit.walletOperations.connectWallet(
                OZWalletOperations.ConnectWalletOptions(credentialId = created.credentialId)
            ))
            val confirmed = secondKit.signerManager.confirmPasskeySigner(added.credentialId)
            assertEquals(CredentialDeploymentStatus.DEPLOYED, confirmed.deploymentStatus)
            assertEquals(0u, confirmed.contextRuleId)
            assertEquals(v080.wasmHash, confirmed.birthWasmHash)
            assertTrue(added.publicKey.contentEquals(confirmed.publicKey))
            println("RESULT case=confirm-added build=${v080.label} wallet=${created.contractId} ruleId=${confirmed.contextRuleId}")
        } finally {
            secondKit.close()
        }

        val addedKit = kit(v080, deployer, webauthnProvider = NoPromptProvider, storage = secondStorage)
        try {
            val connected = assertIs<ConnectWalletResult.Connected>(addedKit.walletOperations.connectWallet(
                OZWalletOperations.ConnectWalletOptions(credentialId = added.credentialId, contractId = created.contractId)
            ))
            assertEquals(added.credentialId, connected.credentialId)
            println("RESULT case=connect-confirmed build=${v080.label} wallet=${connected.contractId} prompt=false")
        } finally {
            addedKit.close()
        }
    }

    /**
     * Creates a passkey wallet of [build] from [deployer] through the RPC with [policies] and waits
     * until the indexer lists it as a complete candidate at or after its creation ledger. The
     * creating passkey's approved record lands in [storage]. The own
     * funded deployer is used because the relayer proxy allowlists no 0.7.0 creation by the shared
     * deployer.
     */
    private suspend fun createWalletAndAwaitIndexing(
        build: AccountBuild,
        deployer: KeyPair,
        provider: WebAuthnProvider,
        policies: Map<String, SCValXdr>? = null,
        storage: StorageAdapter = InMemoryStorageAdapter()
    ): CreateWalletResult {
        assumeIndexerReachable(assertNotNull(OZIndexerClient.getDefaultUrl(network.networkPassphrase)))
        val kit = kit(build, deployer, webauthnProvider = provider, acceptedPolicySets = listOfNotNull(policies), storage = storage)
        val created = try {
            kit.walletOperations.createWallet(userName = "Connect", autoSubmit = true, policies = policies)
        } finally {
            kit.close()
        }
        val hash = assertNotNull(created.transactionHash)
        result("create", build, created.contractId, hash)
        val ledger = SorobanServer(rpcUrl).use { assertNotNull(it.getTransaction(hash).ledger) }
        awaitCandidate(created.credentialId, created.contractId, ledger)
        return created
    }

    /**
     * Polls the indexer every 15 seconds until its answer for [credentialId] lists [contractId] as
     * a complete candidate and has indexed through [creationLedger], for at most 60 minutes;
     * otherwise fails with the candidate's incomplete reasons.
     */
    private suspend fun awaitCandidate(credentialId: String, contractId: String, creationLedger: Long) {
        val indexer = assertNotNull(OZIndexerClient.forNetwork(network.networkPassphrase))
        try {
            var last: CredentialLookupResponse? = null
            // The testnet indexer has needed from under two minutes to over 30 minutes to complete
            // a birth; the SDK never retries.
            repeat(INDEXING_ATTEMPTS) { attempt ->
                val answer = indexer.lookupByCredentialId(credentialId)
                last = answer
                val candidate = answer.contracts.singleOrNull { it.contractId == contractId }
                if (candidate?.incomplete == false && answer.indexedThroughLedger >= creationLedger) {
                    println("RESULT case=indexed wallet=$contractId attempts=${attempt + 1} indexedThrough=${answer.indexedThroughLedger}")
                    return
                }
                realDelay(INDEXING_INTERVAL_MS)
            }
            val reasons = last?.contracts?.singleOrNull { it.contractId == contractId }?.incompleteReasons
            throw AssertionError(
                "the indexer must list $contractId as complete within 60 minutes, incomplete reasons: $reasons, last answer: $last"
            )
        } finally {
            indexer.close()
        }
    }

    /** Waits until SDF testnet Horizon serves transaction [hash], for at most 60 seconds. */
    private suspend fun awaitHorizonTransaction(horizon: HorizonServer, hash: String) {
        repeat(HORIZON_ATTEMPTS) {
            try {
                horizon.transactions().transaction(hash)
                return
            } catch (e: BadRequestException) {
                if (e.code != 404) throw e
            }
            realDelay(HORIZON_INTERVAL_MS)
        }
        throw AssertionError("Horizon must serve transaction $hash within 60 s")
    }

    /** A Soroban RPC that holds no transaction. */
    private fun rpcWithoutTransactions(): SorobanServer = SorobanServer(rpcUrl, HttpClient(MockEngine {
        respond(
            """{"jsonrpc":"2.0","id":"1","result":{"status":"NOT_FOUND","latestLedger":1,"latestLedgerCloseTime":"1",""" +
                """"oldestLedger":1,"oldestLedgerCloseTime":"1"}}""",
            headers = headersOf(HttpHeaders.ContentType, "application/json")
        )
    }) { install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) } })

    /** A passkey that signs another challenge than the one it is given. */
    private class ChallengeTamperingProvider(private val delegate: WebAuthnProvider) : WebAuthnProvider by delegate {
        override suspend fun authenticate(challenge: ByteArray, allowCredentials: List<AllowCredential>?): WebAuthnAuthenticationResult =
            delegate.authenticate(challenge.copyOf().also { it[0] = (it[0] + 1).toByte() }, allowCredentials)
    }

    /** A provider that fails the test when the SDK asks for a passkey. */
    private object NoPromptProvider : WebAuthnProvider {
        override suspend fun register(challenge: ByteArray, userId: ByteArray, userName: String): WebAuthnRegistrationResult =
            throw AssertionError("no registration expected")

        override suspend fun authenticate(challenge: ByteArray, allowCredentials: List<AllowCredential>?): WebAuthnAuthenticationResult =
            throw AssertionError("a connect with an approved record must not prompt")
    }

    // ========================================================================
    // Cases
    // ========================================================================

    private suspend fun caseA(build: AccountBuild) {
        val deployer = fundedAccount()
        val provider = SoftwareP256WebAuthnProvider()
        val kit = kit(build, deployer, webauthnProvider = provider)
        try {
            val created = kit.walletOperations.createWallet(
                userName = "Case A",
                autoSubmit = true,
                autoFund = true,
                nativeTokenContract = nativeAssetContract()
            )
            val transfer = kit.transactionOperations.transfer(
                tokenContract = nativeAssetContract(),
                recipient = deployer.getAccountId(),
                amount = "1"
            )
            requireSuccess("A", build, created.contractId, transfer)
        } finally {
            kit.close()
        }
    }

    /** Runs case B and returns the wallet with the auth entry its signer signed. */
    private suspend fun caseB(build: AccountBuild): SignedWalletEntry {
        val deployer = fundedAccount()
        val kit = kit(build, deployer)
        try {
            val publicKey = kit.externalSigners.addEd25519FromRawKey(secureRandomBytes(32), ed25519Verifier)
            val walletId = deployWallet(deployer, build, listOf(ExternalSigner(ed25519Verifier, publicKey)))
            kit.walletOperations.connectToContract(walletId)
            kit.transactionOperations.fundWallet(nativeAssetContract())
            val transfer = kit.multiSignerManager.multiSignerTransfer(
                tokenContract = nativeAssetContract(),
                recipient = deployer.getAccountId(),
                amount = "1",
                selectedSigners = listOf(SelectedSigner.Ed25519(ed25519Verifier, publicKey))
            )
            val hash = requireSuccess("B", build, walletId, transfer)
            return SignedWalletEntry(
                walletId = walletId,
                source = deployer,
                entry = walletEntryOf(hash, walletId),
                ed25519PublicKey = publicKey
            )
        } finally {
            kit.close()
        }
    }

    private suspend fun caseC(build: AccountBuild) {
        val deployer = fundedAccount()
        val delegate = fundedAccount()
        val kit = kit(build, deployer, externalWallet = KeyPairWalletAdapter(delegate))
        try {
            val walletId = deployWallet(deployer, build, listOf(DelegatedSigner(delegate.getAccountId())))
            kit.walletOperations.connectToContract(walletId)
            kit.transactionOperations.fundWallet(nativeAssetContract())
            val transfer = kit.multiSignerManager.multiSignerTransfer(
                tokenContract = nativeAssetContract(),
                recipient = deployer.getAccountId(),
                amount = "1",
                selectedSigners = listOf(SelectedSigner.Wallet(delegate.getAccountId()))
            )
            requireSuccess("C", build, walletId, transfer)
        } finally {
            kit.close()
        }
    }

    private suspend fun caseD(build: AccountBuild) {
        val deployer = fundedAccount()
        val kit = kit(build, deployer)
        try {
            val firstKey = kit.externalSigners.addEd25519FromRawKey(secureRandomBytes(32), ed25519Verifier)
            val secondKey = kit.externalSigners.addEd25519FromRawKey(secureRandomBytes(32), ed25519Verifier)
            val walletId = deployWallet(deployer, build, listOf(ExternalSigner(ed25519Verifier, firstKey)))
            kit.walletOperations.connectToContract(walletId)
            kit.transactionOperations.fundWallet(nativeAssetContract())

            val ruleName = "Case D spending"
            val added = kit.contextRuleManager.addContextRule(
                contextType = ContextRuleType.CallContract(nativeAssetContract()),
                name = ruleName,
                signers = listOf(ExternalSigner(ed25519Verifier, secondKey)),
                policies = mapOf(
                    build.spendingLimitPolicy to
                        PolicyInstallParams.SpendingLimit(spendingLimitStroops, spendingPeriodLedgers).toScVal()
                ),
                selectedSigners = listOf(SelectedSigner.Ed25519(ed25519Verifier, firstKey))
            )
            requireSuccess("D-add-rule", build, walletId, added)

            val rule = kit.contextRuleManager.listContextRules().single { it.name == ruleName }
            assertEquals(listOf(build.spendingLimitPolicy), rule.policies, "the rule must carry the spending limit")
            val secondSigner = listOf(SelectedSigner.Ed25519(ed25519Verifier, secondKey))

            val underLimit = kit.multiSignerManager.multiSignerTransfer(
                tokenContract = nativeAssetContract(),
                recipient = deployer.getAccountId(),
                amount = "1",
                selectedSigners = secondSigner,
                resolveContextRuleIds = { _, _ -> listOf(rule.id) }
            )
            requireSuccess("D-under-limit", build, walletId, underLimit)

            val overLimit = runCatching {
                kit.multiSignerManager.multiSignerTransfer(
                    tokenContract = nativeAssetContract(),
                    recipient = deployer.getAccountId(),
                    amount = "20",
                    selectedSigners = secondSigner,
                    resolveContextRuleIds = { _, _ -> listOf(rule.id) }
                )
            }
            val failure = overLimit.exceptionOrNull()?.message
                ?: overLimit.getOrNull()?.takeIf { !it.success }?.error
            result("D-over-limit", build, walletId, error = failure ?: "accepted: ${overLimit.getOrNull()}")
            assertNotNull(failure, "a transfer over the limit must be rejected, got: ${overLimit.getOrNull()}")
            val decoded = assertNotNull(
                ContractErrorCodes.decodeFromMessage(failure),
                "the rejection must name a contract error, got: $failure"
            )
            assertEquals(3221, decoded.code, "the rejection must be SpendingLimitExceeded, got: $failure")
        } finally {
            kit.close()
        }
    }

    private suspend fun caseE(build: AccountBuild) {
        val deployer = fundedAccount()
        val kit = kit(build, deployer)
        try {
            val firstKey = kit.externalSigners.addEd25519FromRawKey(secureRandomBytes(32), ed25519Verifier)
            val secondKey = kit.externalSigners.addEd25519FromRawKey(secureRandomBytes(32), ed25519Verifier)
            val walletId = deployWallet(deployer, build, listOf(ExternalSigner(ed25519Verifier, firstKey)))
            kit.walletOperations.connectToContract(walletId)

            // The owner fixture holds the tag for the hello world contract's code.
            val owner = ContractClient.deploy(
                wasmBytes = TestResourceUtil.readWasmFile("p28_owner_fixture.wasm"),
                source = deployer.getAccountId(),
                signer = deployer,
                network = network,
                rpcUrl = rpcUrl
            )
            val helloWasmId = ContractClient.install(
                wasmBytes = TestResourceUtil.readWasmFile("soroban_hello_world_contract.wasm"),
                source = deployer.getAccountId(),
                signer = deployer,
                network = network,
                rpcUrl = rpcUrl
            )
            val tag = "sa08-live-${Util.bytesToHex(secureRandomBytes(4))}"
            owner.invoke<SCValXdr>(
                functionName = "set_executable",
                parameters = listOf(Scv.toString(tag), SCValXdr.Bytes(SCBytesXdr(Util.hexToBytes(helloWasmId)))),
                source = deployer.getAccountId(),
                signer = deployer
            )

            val ruleName = "Case E reference"
            val added = kit.contextRuleManager.addContextRule(
                contextType = OZBuilders.createCreateContractExternalRefContextType(owner.contractId, tag),
                name = ruleName,
                signers = listOf(ExternalSigner(ed25519Verifier, secondKey)),
                selectedSigners = listOf(SelectedSigner.Ed25519(ed25519Verifier, firstKey))
            )
            requireSuccess("E-add-rule", build, walletId, added)

            val rule = kit.contextRuleManager.listContextRules().single { it.name == ruleName }
            val ruleType = assertIs<ContextRuleType.CreateContractExternalRef>(rule.contextType)
            assertEquals(owner.contractId, ruleType.owner, "the listed rule must name the owner")
            assertEquals(tag, ruleType.tag, "the listed rule must name the tag")

            val salt = secureRandomBytes(32)
            val deployment = InvokeHostFunctionOperation.createContractFromExternalRef(
                executableOwner = Address(owner.contractId),
                tag = tag,
                address = Address(walletId),
                salt = salt
            )
            val deployed = kit.multiSignerManager.submitWithMultipleSigners(
                hostFunction = deployment.hostFunction,
                selectedSigners = listOf(SelectedSigner.Ed25519(ed25519Verifier, secondKey))
            )
            requireSuccess("E-deploy-by-reference", build, walletId, deployed)

            val createdId = Address.deriveContractId(Address(walletId), salt, network)
            val hello = ContractClient.forContract(createdId, rpcUrl, network)
            val answer = hello.funcResToNative(
                "hello",
                hello.invoke<SCValXdr>(
                    functionName = "hello",
                    parameters = listOf(Scv.toString("friend")),
                    source = deployer.getAccountId(),
                    signer = deployer
                )
            )
            assertEquals(listOf("Hello", "friend"), answer, "the contract deployed by reference must answer")
            println("RESULT case=E-hello build=${build.label} contract=$createdId answer=$answer")
        } finally {
            kit.close()
        }
    }

    /**
     * Case F: the wallet's `auth_digest` view, simulated for the preimage of the entry case B
     * signed, returns the digest the SDK computes for that entry, the digest built from the
     * stellar-accounts definition, and the digest the entry's Ed25519 signature verifies over.
     */
    private suspend fun caseF(signed: SignedWalletEntry) {
        val credentials = assertNotNull(signed.entry.credentials.addressCredentials(), "the wallet entry must carry address credentials")
        val payload = SmartAccountAuthPayloadCodec.read(credentials.signature)
        val local = SmartAccountAuth.computeEntryAuthDigest(
            entry = signed.entry,
            expirationLedger = credentials.signatureExpirationLedger.value,
            networkPassphrase = network.networkPassphrase,
            contextRuleIds = payload.contextRuleIds,
            scheme = AuthDigestScheme.PREIMAGE_V1
        )
        val preimage = IndependentAuthDigest.preimage(signed.walletId, local.signaturePayload, payload.contextRuleIds)
        val independent = IndependentAuthDigest.preimageDigest(signed.walletId, local.signaturePayload, payload.contextRuleIds)

        val view = ContractClient.forContractWithoutSpec(signed.walletId, rpcUrl, network).invoke<SCValXdr>(
            functionName = "auth_digest",
            parameters = listOf(preimage),
            source = signed.source.getAccountId(),
            signer = null
        )
        val contractDigest = assertIs<SCValXdr.Bytes>(view, "auth_digest must return bytes").value.value

        val signature = payload.signers.entries.single().value
        val signatureVerifies = KeyPair.fromPublicKey(signed.ed25519PublicKey).verify(contractDigest, signature)

        println(
            "RESULT case=F build=0.8.0 wallet=${signed.walletId} ruleIds=${payload.contextRuleIds} " +
                "signaturePayload=${Util.bytesToHex(local.signaturePayload)} " +
                "contract=${Util.bytesToHex(contractDigest)} local=${Util.bytesToHex(local.authDigest)} " +
                "independent=${Util.bytesToHex(independent)} signatureVerifies=$signatureVerifies"
        )
        assertContentEquals(contractDigest, local.authDigest, "the SDK digest must equal the contract's")
        assertContentEquals(contractDigest, independent, "the definition's digest must equal the contract's")
        assertEquals(
            listOf(preimage.toXdrBase64()),
            local.delegatedAuthArgs.map { it.toXdrBase64() },
            "a Delegated signer authorizes the preimage"
        )
        assertTrue(signatureVerifies, "the signer's signature must verify over the contract's digest")
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    /** A wallet with the auth entry its Ed25519 signer signed in a confirmed transaction. */
    private class SignedWalletEntry(
        val walletId: String,
        val source: KeyPair,
        val entry: SorobanAuthorizationEntryXdr,
        val ed25519PublicKey: ByteArray
    )

    private fun live(block: suspend () -> Unit): TestResult = runTest(timeout = 4200.seconds) {
        // Off the test dispatcher, so confirmation polling waits wall-clock time.
        withContext(Dispatchers.Default) { block() }
    }

    private suspend fun fundedAccount(): KeyPair {
        val account = KeyPair.random()
        fundTestAccountAndAwaitVisibility(account.getAccountId(), rpcUrl = rpcUrl)
        return account
    }

    /**
     * Brings [deployer] into one state, also after a testnet reset: master key weight 0, each of
     * [first] and [second] with weight 1, and every threshold 2. An account in that state stays as
     * it is; otherwise one transaction sets it, signed by exactly the keys that carry weight,
     * because the network refuses a transaction with an unneeded signature.
     */
    private suspend fun requireMultisigDeployer(deployer: KeyPair, first: KeyPair, second: KeyPair) {
        val accountId = deployer.getAccountId()
        val target = mapOf(accountId to 0, first.getAccountId() to 1, second.getAccountId() to 1)
        SorobanServer(rpcUrl).use { server ->
            try {
                server.getAccount(accountId)
            } catch (e: AccountNotFoundException) {
                fundTestAccountAndAwaitVisibility(accountId, rpcUrl = rpcUrl)
            }
            val account = awaitHorizonAccount(accountId)
            val weights = account.signers.associate { it.key to it.weight }
            if (target.all { (key, weight) -> (weights[key] ?: 0) == weight } &&
                account.thresholds == AccountResponse.Thresholds(2, 2, 2)) return

            // A SetOptions operation adds one signer, so the second one also sets the weights.
            val transaction = TransactionBuilder(server.getAccount(accountId), network)
                .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
                .setTimeout(OZConstants.DEFAULT_TIMEOUT_SECONDS.toLong())
                .addOperation(SetOptionsOperation(signer = SignerKey.ed25519PublicKey(first.getPublicKey()), signerWeight = 1))
                .addOperation(SetOptionsOperation(
                    masterKeyWeight = 0, lowThreshold = 2, mediumThreshold = 2, highThreshold = 2,
                    signer = SignerKey.ed25519PublicKey(second.getPublicKey()), signerWeight = 1
                ))
                .build()
            for (key in listOf(deployer, first, second)) {
                if ((weights[key.getAccountId()] ?: 0) > 0) transaction.sign(key)
            }
            val sent = server.sendTransaction(transaction)
            assertEquals(SendTransactionStatus.PENDING, sent.status, "the signer setup of $accountId must be accepted, got: $sent")
            val confirmed = server.pollTransaction(assertNotNull(sent.hash), maxAttempts = 60)
            assertEquals(GetTransactionStatus.SUCCESS, confirmed.status, "the signer setup ${sent.hash} must succeed")
            println("RESULT case=signer-setup deployer=$accountId tx=${sent.hash}")
        }
    }

    /** The account [accountId] as SDF testnet Horizon serves it, waiting at most 60 seconds. */
    private suspend fun awaitHorizonAccount(accountId: String): AccountResponse {
        val horizon = HorizonServer(horizonUrl)
        try {
            repeat(HORIZON_ATTEMPTS) {
                try {
                    return horizon.accounts().account(accountId)
                } catch (e: BadRequestException) {
                    if (e.code != 404) throw e
                }
                realDelay(HORIZON_INTERVAL_MS)
            }
        } finally {
            horizon.close()
        }
        throw AssertionError("Horizon must serve account $accountId within 60 s")
    }

    private suspend fun nativeAssetContract(): String = AssetTypeNative.getContractId(network)

    private suspend fun kit(
        build: AccountBuild,
        deployer: KeyPair,
        webauthnProvider: WebAuthnProvider? = null,
        externalWallet: ExternalWalletAdapter? = null,
        relayerUrl: String? = null,
        authDigestSchemes: Map<String, AuthDigestScheme> =
            if (build.wasmHash == v070.wasmHash) mapOf(v070.wasmHash to AuthDigestScheme.LEGACY_CONCAT) else emptyMap(),
        acceptedWasmHashes: List<String>? = null,
        storage: StorageAdapter = InMemoryStorageAdapter(),
        acceptedPolicySets: List<Map<String, SCValXdr>> = emptyList()
    ): OZSmartAccountKit = OZSmartAccountKit.create(
        OZSmartAccountConfig(
            rpcUrl = rpcUrl,
            networkPassphrase = network.networkPassphrase,
            accountWasmHash = build.wasmHash,
            webauthnVerifierAddress = webauthnVerifier,
            deployerKeypair = deployer,
            webauthnProvider = webauthnProvider,
            externalWallet = externalWallet,
            relayerUrl = relayerUrl,
            authDigestSchemes = authDigestSchemes,
            acceptedWasmHashes = acceptedWasmHashes,
            storage = storage,
            acceptedPolicySets = acceptedPolicySets
        )
    )

    /**
     * Deploys a wallet of [build] whose Default rule holds [signers], from [deployer] with a
     * random salt, through the RPC, and returns its address once it is confirmed.
     */
    private suspend fun deployWallet(
        deployer: KeyPair,
        build: AccountBuild,
        signers: List<SmartAccountSigner>
    ): String {
        val salt = secureRandomBytes(32)
        val operation = InvokeHostFunctionOperation.createContract(
            wasmId = build.wasmHash,
            address = Address(deployer.getAccountId()),
            constructorArgs = listOf(Scv.toVec(signers.map { it.toScVal() }), OZPolicyManager.policiesToScVal(emptyMap())),
            salt = salt
        )
        val walletId = Address.deriveContractId(Address(deployer.getAccountId()), salt, network)
        SorobanServer(rpcUrl).use { server ->
            val transaction = TransactionBuilder(server.getAccount(deployer.getAccountId()), network)
                .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
                .addOperation(operation)
                .setTimeout(OZConstants.DEFAULT_TIMEOUT_SECONDS.toLong())
                .build()
            val prepared = server.prepareTransaction(transaction)
            prepared.sign(deployer)
            val sent = server.sendTransaction(prepared)
            val hash = assertNotNull(sent.hash, "the deployment of $walletId must be accepted, got: $sent")
            val confirmed = server.pollTransaction(hash, maxAttempts = 60)
            assertEquals(
                GetTransactionStatus.SUCCESS, confirmed.status,
                "the deployment $hash of $walletId must succeed, got: ${confirmed.status}"
            )
            println("RESULT case=deploy build=${build.label} wallet=$walletId tx=$hash")
        }
        return walletId
    }

    /** The entry of [walletId] in the confirmed transaction [hash], as the network received it. */
    private suspend fun walletEntryOf(hash: String, walletId: String): SorobanAuthorizationEntryXdr =
        SorobanServer(rpcUrl).use { server ->
            val response = server.pollTransaction(hash, maxAttempts = 60)
            val envelope = assertNotNull(response.envelopeXdr, "transaction $hash must carry its envelope")
            val transaction = when (val parsed = AbstractTransaction.fromEnvelopeXdr(envelope, network)) {
                is Transaction -> parsed
                is FeeBumpTransaction -> parsed.innerTransaction
                else -> error("transaction $hash is neither a transaction nor a fee bump: $parsed")
            }
            val operation = assertIs<InvokeHostFunctionOperation>(transaction.operations.single())
            operation.auth.single { entry ->
                val address = entry.credentials.addressCredentials()?.address
                address != null && Address.fromSCAddress(address).toString() == walletId
            }
        }

    /** Polls the indexer until [lookup] lists [contractId], for at most three minutes. */
    private suspend fun awaitIndexed(case: String, contractId: String, lookup: suspend () -> List<String>) {
        var listed: List<String> = emptyList()
        repeat(18) { attempt ->
            listed = lookup()
            if (contractId in listed) {
                println("RESULT case=$case wallet=$contractId listedAfterAttempts=${attempt + 1} count=${listed.size}")
                return
            }
            realDelay(10_000)
        }
        println("RESULT case=$case wallet=$contractId error=not listed after 18 lookups, count=${listed.size}")
        throw AssertionError("the indexer must list $contractId, got ${listed.size} contracts without it")
    }

    private fun requireSuccess(case: String, build: AccountBuild, walletId: String, outcome: TransactionResult): String {
        result(case, build, walletId, outcome.hash, outcome.error.takeIf { !outcome.success })
        assertTrue(outcome.success, "case $case on ${build.label} must succeed, got: ${outcome.error}")
        return assertNotNull(outcome.hash, "case $case on ${build.label} must report a transaction hash")
    }

    private fun result(case: String, build: AccountBuild, walletId: String, hash: String? = null, error: String? = null) {
        println("RESULT case=$case build=${build.label} wallet=$walletId ${if (error != null) "error=$error" else "tx=$hash"}")
    }

    /**
     * A WebAuthn authenticator in software: a P-256 key generated per registration, assertions
     * with the user present and user verified flags over client data that carries the
     * challenge as given. It keeps every passkey it registered and signs with the first allowed
     * one, or with the first registered one when the request allows any.
     */
    private class SoftwareP256WebAuthnProvider : WebAuthnProvider {
        private val keys = mutableListOf<Pair<ByteArray, java.security.PrivateKey>>()

        override suspend fun register(challenge: ByteArray, userId: ByteArray, userName: String): WebAuthnRegistrationResult {
            val generator = KeyPairGenerator.getInstance("EC")
            generator.initialize(ECGenParameterSpec("secp256r1"))
            val keyPair = generator.generateKeyPair()
            val point = (keyPair.public as ECPublicKey).w
            val id = secureRandomBytes(16)
            keys.add(id to keyPair.private)
            return WebAuthnRegistrationResult(
                credentialId = id,
                publicKey = byteArrayOf(0x04) + point.affineX.toFixed32() + point.affineY.toFixed32(),
                attestationObject = ByteArray(0),
                transports = listOf("internal"),
                deviceType = "singleDevice",
                backedUp = false
            )
        }

        @OptIn(ExperimentalEncodingApi::class)
        override suspend fun authenticate(
            challenge: ByteArray,
            allowCredentials: List<AllowCredential>?
        ): WebAuthnAuthenticationResult {
            val (id, key) = checkNotNull(
                keys.firstOrNull { (id, _) -> allowCredentials == null || allowCredentials.any { it.id.contentEquals(id) } }
            ) { "no registered passkey is allowed" }
            val clientDataJson = (
                "{\"type\":\"webauthn.get\",\"challenge\":\"" +
                    Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(challenge) +
                    "\",\"origin\":\"https://localhost\",\"crossOrigin\":false}"
                ).encodeToByteArray()
            val sha256 = MessageDigest.getInstance("SHA-256")
            // rpIdHash, flags user present and user verified, sign count 1.
            val authenticatorData = sha256.digest("localhost".encodeToByteArray()) + byteArrayOf(0x05, 0, 0, 0, 1)
            val signer = Signature.getInstance("SHA256withECDSA")
            signer.initSign(key)
            signer.update(authenticatorData + sha256.digest(clientDataJson))
            return WebAuthnAuthenticationResult(
                credentialId = id,
                authenticatorData = authenticatorData,
                clientDataJSON = clientDataJson,
                signature = signer.sign()
            )
        }

        private fun JavaBigInteger.toFixed32(): ByteArray {
            val bytes = toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
            require(bytes.size <= 32) { "a P-256 coordinate has at most 32 bytes, got ${bytes.size}" }
            return ByteArray(32 - bytes.size) + bytes
        }
    }

    /** An external wallet that signs auth entries with one account key held in memory. */
    private class KeyPairWalletAdapter(private val keyPair: KeyPair) : ExternalWalletAdapter {
        private val wallet = ConnectedWallet(address = keyPair.getAccountId(), walletId = "keypair", walletName = "Key pair")

        override suspend fun connect(): ConnectedWallet = wallet

        override suspend fun disconnect() = Unit

        @OptIn(ExperimentalEncodingApi::class)
        override suspend fun signAuthEntry(preimageXdr: String, options: SignAuthEntryOptions?): SignAuthEntryResult {
            check(options?.address == null || options.address == keyPair.getAccountId()) {
                "asked to sign for ${options?.address}, holding ${keyPair.getAccountId()}"
            }
            val hash = MessageDigest.getInstance("SHA-256").digest(Base64.decode(preimageXdr))
            return SignAuthEntryResult(
                signedAuthEntry = Base64.encode(keyPair.sign(hash)),
                signerAddress = keyPair.getAccountId()
            )
        }

        override fun getConnectedWallets(): List<ConnectedWallet> = listOf(wallet)

        override fun canSignFor(address: String): Boolean = address == keyPair.getAccountId()
    }

    private companion object {
        const val INDEXING_ATTEMPTS = 240
        const val INDEXING_INTERVAL_MS = 15_000L
        const val HORIZON_ATTEMPTS = 12
        const val HORIZON_INTERVAL_MS = 5_000L
    }
}
