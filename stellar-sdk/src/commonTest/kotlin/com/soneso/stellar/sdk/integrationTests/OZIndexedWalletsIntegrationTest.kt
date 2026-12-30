package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.secureRandomBytes
import com.soneso.stellar.sdk.smartaccount.core.DelegatedSigner
import com.soneso.stellar.sdk.smartaccount.core.ExternalSigner
import com.soneso.stellar.sdk.smartaccount.core.WalletException
import com.soneso.stellar.sdk.smartaccount.oz.AddPasskeySignerResult
import com.soneso.stellar.sdk.smartaccount.oz.AllowCredential
import com.soneso.stellar.sdk.smartaccount.oz.ConnectWalletResult
import com.soneso.stellar.sdk.smartaccount.oz.CreateWalletResult
import com.soneso.stellar.sdk.smartaccount.oz.CredentialDeploymentStatus
import com.soneso.stellar.sdk.smartaccount.oz.InMemoryStorageAdapter
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountConfig
import com.soneso.stellar.sdk.smartaccount.oz.OZWalletOperations.ConnectWalletOptions
import com.soneso.stellar.sdk.smartaccount.oz.PolicyInstallParams
import com.soneso.stellar.sdk.smartaccount.oz.SelectedSigner
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnProvider
import com.soneso.stellar.sdk.xdr.SCValXdr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** The time limit of a test that waits for the indexer: the wait and the setup. */
private val INDEXER_TIMEOUT = 90.minutes

/** A wallet that its passkey created, and the configuration of the device it was created on. */
private class PasskeyWallet(
    val config: OZSmartAccountConfig,
    val provider: SoftwareP256WebAuthnProvider,
    val created: CreateWalletResult,
    val creationLedger: Long
) {
    /** The configuration of another device that has the same passkeys and holds no approval for them. */
    fun configOfAnotherDevice(): OZSmartAccountConfig = config.copy(storage = InMemoryStorageAdapter())
}

/** A wallet with a policy from its constructor, and one with the second passkey [added]. */
private class IndexedWallets(
    val withPolicy: PasskeyWallet,
    val withAddedPasskey: PasskeyWallet,
    val added: AddPasskeySignerResult
)

/**
 * Two wallets that the indexer lists as complete. The tests share them and the one long wait, and change neither
 * wallet.
 */
private val indexedWallets: Deferred<IndexedWallets> =
    CoroutineScope(Dispatchers.Default).async(start = CoroutineStart.LAZY) {
        SorobanServer(TESTNET_RPC_URL).use { server ->
            val (withPolicy, withAddedPasskey) = listOf(
                async { createPasskeyWallet(server, BUILD_070, oneSigner(BUILD_070)) },
                async { createPasskeyWallet(server, BUILD_080) }
            ).awaitAll()
            val added = addPasskey(server, withAddedPasskey)
            listOf(withPolicy, withAddedPasskey).map { wallet ->
                async { awaitIndexedCredential(wallet.created, wallet.creationLedger) }
            }.awaitAll()
            IndexedWallets(withPolicy, withAddedPasskey, added)
        }
    }

private suspend fun createPasskeyWallet(
    server: SorobanServer,
    build: OZAccountBuild,
    policies: Map<String, SCValXdr> = emptyMap()
): PasskeyWallet {
    val provider = SoftwareP256WebAuthnProvider()
    val config = testnetConfig(
        build,
        deployer = fundedKeyPairs(1, rpc = server).single(),
        webauthnProvider = provider,
        acceptedPolicySets = listOf(policies)
    )
    val created = withKit(config) { it.walletOperations.createWallet(autoSubmit = true, policies = policies) }
    val creation = confirmedTransaction(server, created.transactionHash!!)
    return PasskeyWallet(config, provider, created, creation.ledger!!)
}

private suspend fun addPasskey(server: SorobanServer, wallet: PasskeyWallet): AddPasskeySignerResult {
    val added = withKit(wallet.config) { kit ->
        kit.walletOperations.connectWallet()
        kit.signerManager.addNewPasskeySigner(contextRuleId = 0u, userName = "Added passkey")
    }
    confirmedCall(server, added.transactionResult, "adding the passkey", wallet.created.contractId)
    return added
}

/** The policy of a Default rule for which one signature is enough. */
private fun oneSigner(build: OZAccountBuild): Map<String, SCValXdr> =
    mapOf(build.thresholdPolicy to PolicyInstallParams.SimpleThreshold(1u).toScVal())

/** The passkeys of [provider], signing another challenge than the requested one. */
private class ChallengeTamperingProvider(private val provider: WebAuthnProvider) : WebAuthnProvider by provider {
    override suspend fun authenticate(challenge: ByteArray, allowCredentials: List<AllowCredential>?) =
        provider.authenticate(challenge.copyOf().also { it[0]++ }, allowCredentials)
}

/**
 * A device without the approval for a passkey finds its wallet through the indexer. A run without the long wait
 * leaves out this class.
 */
class OZIndexedWalletsIntegrationTest {

    @Test
    fun testDeviceWithoutApproval_connectsByPromptAndRestoresWithoutOne() = liveTest(INDEXER_TIMEOUT) {
        val wallets = indexedWallets.await()
        for ((wallet, build) in listOf(wallets.withAddedPasskey to BUILD_080, wallets.withPolicy to BUILD_070)) {
            val created = wallet.created
            val device = wallet.configOfAnotherDevice()
            val connected = ConnectWalletResult.Connected(
                created.credentialId,
                created.contractId,
                restoredFromSession = false
            )
            assertEquals(
                connected,
                withKit(device) { it.walletOperations.connectWallet(ConnectWalletOptions(prompt = true)) }
            )
            assertApproved(device.storage.get(created.credentialId), created, build)

            val promptsBefore = wallet.provider.authenticateCalls
            assertEquals(
                connected.copy(restoredFromSession = true),
                withKit(device) { it.walletOperations.connectWallet() }
            )
            assertEquals(promptsBefore, wallet.provider.authenticateCalls)
        }

        val wallet = wallets.withAddedPasskey
        val tampering = wallet.configOfAnotherDevice()
            .copy(webauthnProvider = ChallengeTamperingProvider(wallet.provider))
        val refusal = assertFailsWith<WalletException.OwnershipUnverified> {
            withKit(tampering) { it.walletOperations.connectWallet(ConnectWalletOptions(prompt = true)) }
        }
        assertEquals(wallet.created.contractId, refusal.contractId)
        assertEquals(wallet.created.credentialId, refusal.credentialId)
        // The type also stands for a passkey that is no signer.
        assertTrue("the WebAuthn verifier refused the assertion" in refusal.message, refusal.message)
        assertEquals(emptyList(), tampering.storage.getAll())
    }

    @Test
    fun testAddedPasskey_connectsWithoutAPromptWhereItWasAddedOrConfirmed() = liveTest(INDEXER_TIMEOUT) {
        val wallets = indexedWallets.await()
        val wallet = wallets.withAddedPasskey
        val created = wallet.created
        val added = wallets.added
        val byAddedPasskey = ConnectWalletOptions(credentialId = added.credentialId)
        val connected =
            ConnectWalletResult.Connected(added.credentialId, created.contractId, restoredFromSession = false)

        withKit(wallet.configOfAnotherDevice()) { kit ->
            // Without the hash of the creation, the sync asks the indexer for it.
            kit.credentialManager.saveCredential(
                created.credentialId,
                created.publicKey,
                contractId = created.contractId
            )
            assertTrue(kit.credentialManager.sync(created.credentialId))
            val record = kit.credentialManager.getCredential(created.credentialId)!!
            assertEquals(CredentialDeploymentStatus.PENDING, record.deploymentStatus)
            assertNull(record.birthWasmHash)
        }

        val promptsBefore = wallet.provider.authenticateCalls
        withKit(wallet.config) { kit ->
            assertTrue(kit.credentialManager.sync(created.credentialId))
            assertEquals(connected, kit.walletOperations.connectWallet(byAddedPasskey))
            // The addition leaves its record pending when the RPC does not serve the changed rule yet. The
            // connect approves it.
            val record = kit.credentialManager.getCredential(added.credentialId)!!
            assertApproved(record, created, BUILD_080)
            assertEquals(0u, record.contextRuleId)
        }
        assertEquals(promptsBefore, wallet.provider.authenticateCalls)

        withKit(wallet.configOfAnotherDevice()) { kit ->
            kit.walletOperations.connectWallet(ConnectWalletOptions(credentialId = created.credentialId))
            val confirmed = kit.signerManager.confirmPasskeySigner(added.credentialId)
            assertApproved(confirmed, created, BUILD_080)
            assertEquals(0u, confirmed.contextRuleId)
            assertContentEquals(added.publicKey, confirmed.publicKey)

            val promptsBeforeConnect = wallet.provider.authenticateCalls
            assertEquals(connected, kit.walletOperations.connectWallet(byAddedPasskey))
            assertEquals(promptsBeforeConnect, wallet.provider.authenticateCalls)
        }
    }

    @Test
    fun testLookupByAddress_findsTheWalletOfBothSigners() = sorobanTest(INDEXER_TIMEOUT) { server ->
        val deployer = fundedKeyPairs(1, rpc = server).single()
        val delegateId = KeyPair.random().getAccountId()
        withKit(testnetConfig(BUILD_080, deployer, relayerUrl = RELAYER_URL)) { kit ->
            val publicKey = kit.externalSigners.addEd25519FromRawKey(secureRandomBytes(32), ED25519_VERIFIER)
            val walletId = deployWallet(
                server,
                BUILD_080,
                deployer,
                signers = listOf(ExternalSigner(ED25519_VERIFIER, publicKey), DelegatedSigner(delegateId)),
                // A rule without a policy needs the signatures of all its signers.
                policies = oneSigner(BUILD_080)
            )
            val (_, ofDelegate) = listOf(ED25519_VERIFIER, delegateId)
                .map { async { awaitIndexedAddress(it, walletId) } }
                .awaitAll()
            assertEquals(delegateId, ofDelegate.signerAddress)
            assertEquals(listOf(walletId), ofDelegate.contracts.map { it.contractId })

            kit.walletOperations.connectToContract(walletId)
            fundWallet(server, kit)
            val signer = SelectedSigner.Ed25519(ED25519_VERIFIER, publicKey)
            val confirmed = transferOneXlm(server, kit, recipient = deployer, signer)
            assertNotEquals(deployer.getAccountId(), innerTransactionOf(confirmed).sourceAccount)
        }
    }
}
