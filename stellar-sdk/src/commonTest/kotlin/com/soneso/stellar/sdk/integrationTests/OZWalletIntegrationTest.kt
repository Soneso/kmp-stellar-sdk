package com.soneso.stellar.sdk.integrationTests

import com.ionspin.kotlin.bignum.integer.BigInteger
import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.FeeBumpTransaction
import com.soneso.stellar.sdk.InvokeHostFunctionOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.SetOptionsOperation
import com.soneso.stellar.sdk.SignerKey
import com.soneso.stellar.sdk.StrKey
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.addressCredentials
import com.soneso.stellar.sdk.contract.ContractClient
import com.soneso.stellar.sdk.horizon.HorizonServer
import com.soneso.stellar.sdk.horizon.responses.AccountResponse
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.rpc.responses.GetTransactionResponse
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.secureRandomBytes
import com.soneso.stellar.sdk.smartaccount.core.AuthDigestScheme
import com.soneso.stellar.sdk.smartaccount.core.DelegatedSigner
import com.soneso.stellar.sdk.smartaccount.core.ExternalSigner
import com.soneso.stellar.sdk.smartaccount.core.OZContractError
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountAuth
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountAuthPayloadCodec
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountErrorCode
import com.soneso.stellar.sdk.smartaccount.core.TransactionException
import com.soneso.stellar.sdk.smartaccount.core.ValidationException
import com.soneso.stellar.sdk.smartaccount.core.WalletException
import com.soneso.stellar.sdk.smartaccount.core.WalletProvenanceReason
import com.soneso.stellar.sdk.smartaccount.oz.ConnectedWallet
import com.soneso.stellar.sdk.smartaccount.oz.ContextRuleType
import com.soneso.stellar.sdk.smartaccount.oz.CredentialDeploymentStatus
import com.soneso.stellar.sdk.smartaccount.oz.ExternalWalletAdapter
import com.soneso.stellar.sdk.smartaccount.oz.OZBuilders
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.ParsedContextRule
import com.soneso.stellar.sdk.smartaccount.oz.PolicyInstallParams
import com.soneso.stellar.sdk.smartaccount.oz.SelectedSigner
import com.soneso.stellar.sdk.smartaccount.oz.SignAuthEntryOptions
import com.soneso.stellar.sdk.smartaccount.oz.SignAuthEntryResult
import com.soneso.stellar.sdk.unitTests.smartaccount.IndependentAuthDigest
import com.soneso.stellar.sdk.unitTests.smartaccount.KeyPairDeployerSigner
import com.soneso.stellar.sdk.unitTests.smartaccount.buildConstantResponseMockServer
import com.soneso.stellar.sdk.xdr.ContractEventBodyXdr
import com.soneso.stellar.sdk.xdr.LedgerKeyAccountXdr
import com.soneso.stellar.sdk.xdr.LedgerKeyXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizationEntryXdr
import com.soneso.stellar.sdk.xdr.toXdrBase64
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The tests of signers deploy a wallet with one signer on the Default rule and fund it. The network accepts a
 * transfer only when the signer signed the digest that the code of the wallet checks.
 */
class OZWalletIntegrationTest {

    @Test
    fun testPasskeyTransfer_v080() = sorobanTest(5.minutes) { transferByPasskey(it, BUILD_080) }

    @Test
    fun testPasskeyTransfer_v070() = sorobanTest(5.minutes) { transferByPasskey(it, BUILD_070) }

    @Test
    fun testEd25519Transfer_v080_andTheContractReturnsTheSignedDigest() = sorobanTest(5.minutes) { server ->
        assertContractReturnsSignedDigest(server, transferByEd25519(server, BUILD_080))
    }

    @Test
    fun testEd25519Transfer_v070() = sorobanTest(5.minutes) { transferByEd25519(it, BUILD_070) }

    @Test
    fun testDelegatedTransfer_v080_signedByAnExternalWallet() = sorobanTest(5.minutes) { server ->
        val (deployer, delegate) = fundedKeyPairs(2, rpc = server)
        val config = testnetConfig(BUILD_080, deployer, externalWallet = KeyPairWalletAdapter(delegate))
        withKit(config) { transferByDelegate(server, it, BUILD_080, deployer, delegate) }
    }

    @Test
    fun testDelegatedTransfer_v070_signedByARegisteredSecret() = sorobanTest(5.minutes) { server ->
        val (deployer, delegate) = fundedKeyPairs(2, rpc = server)
        withKit(testnetConfig(BUILD_070, deployer)) { kit ->
            kit.externalSigners.addFromSecret(delegate.getSecretSeed()!!.concatToString())
            transferByDelegate(server, kit, BUILD_070, deployer, delegate)
        }
    }

    @Test
    fun testSpendingLimitOfAnAddedRule_v080() = sorobanTest(5.minutes) {
        transferWithinSpendingLimit(it, BUILD_080, BUILD_080.spendingLimitPolicy)
    }

    @Test
    fun testSpendingLimitOfAnAddedRule_v070() = sorobanTest(5.minutes) {
        transferWithinSpendingLimit(it, BUILD_070, BUILD_070.spendingLimitPolicy)
    }

    @Test
    fun testSpendingLimitOfAnAddedRule_v070WithThePolicyOfV080() = sorobanTest(5.minutes) {
        transferWithinSpendingLimit(it, BUILD_070, BUILD_080.spendingLimitPolicy)
    }

    @Test
    fun testExternalReferenceRule_letsItsSignerDeployByTheReference() = sorobanTest(5.minutes) { server ->
        val deployer = fundedKeyPairs(1, rpc = server).single()
        withKit(testnetConfig(BUILD_080, deployer)) { kit ->
            val wallet = connectEd25519Wallet(server, kit, BUILD_080, deployer)
            val secondKey = newEd25519Key(kit)

            // The owner contract stores the hash of the code under the tag.
            val owner = deployContract(server, "p28_owner_fixture", deployer).closedWith(this) { it.close() }
            val helloWasmId = installContract(server, "soroban_hello_world_contract", deployer)
            val tag = "sdk-wallet-v1"
            val tagging = owner.buildInvoke<SCValXdr>(
                functionName = "set_executable",
                parameters = listOf(Scv.toString(tag), Scv.toBytes(Util.hexToBytes(helloWasmId))),
                source = deployer.getAccountId(),
                signer = deployer
            )
            tagging.signAndSubmit()
            awaitLedgerOf(server, tagging)

            val rule = addRule(
                server,
                kit,
                contextType = OZBuilders.createCreateContractExternalRefContextType(owner.contractId, tag),
                ruleSigner = secondKey,
                signedBy = wallet.publicKey
            )
            assertEquals(ContextRuleType.CreateContractExternalRef(owner.contractId, tag), rule.contextType)

            val salt = secureRandomBytes(32)
            val deployment = InvokeHostFunctionOperation.createContractFromExternalRef(
                executableOwner = Address(owner.contractId),
                tag = tag,
                address = Address(wallet.contractId),
                salt = salt
            )
            val deployed = kit.multiSignerManager.submitWithMultipleSigners(
                hostFunction = deployment.hostFunction,
                selectedSigners = listOf(ed25519Signer(secondKey))
            )
            confirmedCall(server, deployed, "the deployment by reference", wallet.contractId)

            val helloId = Address.deriveContractId(Address(wallet.contractId), salt, Network.TESTNET)
            val hello = ContractClient.forContract(helloId, TESTNET_RPC_URL, Network.TESTNET)
                .closedWith(this) { it.close() }
            val answer = hello.invoke<SCValXdr>(
                functionName = "hello",
                parameters = listOf(Scv.toString("friend")),
                source = deployer.getAccountId(),
                signer = null
            )
            assertEquals(listOf("Hello", "friend"), hello.funcResToNative("hello", answer))
        }
    }

    @Test
    fun testUnacceptedBuild_isRefusedAndConnectsWhenListed() = sorobanTest(5.minutes) { server ->
        val deployer = fundedKeyPairs(1, rpc = server).single()
        val signer = ExternalSigner(ED25519_VERIFIER, KeyPair.random().getPublicKey())
        val walletId = deployWallet(server, BUILD_070, deployer, listOf(signer))

        withKit(testnetConfig(BUILD_080, deployer)) { kit ->
            val refusal = assertFailsWith<WalletException.CodeNotAccepted> {
                kit.walletOperations.connectToContract(walletId)
            }
            assertEquals(walletId, refusal.contractId)
            assertEquals(BUILD_070.wasmHash, refusal.actualWasmHash)
            assertEquals(listOf(BUILD_080.wasmHash), refusal.acceptedWasmHashes)
            assertFalse(kit.isConnected)
        }

        val accepting = testnetConfig(
            BUILD_080,
            deployer,
            acceptedWasmHashes = listOf(BUILD_080.wasmHash, BUILD_070.wasmHash)
        )
        withKit(accepting) { kit ->
            assertEquals(walletId, kit.walletOperations.connectToContract(walletId))
            assertTrue(kit.isConnected)
            assertEquals(walletId, kit.contractId)
        }
    }

    @Test
    fun testRuleRename_needsAnAdminCall() = sorobanTest(5.minutes) { server ->
        val deployer = fundedKeyPairs(1, rpc = server).single()
        withKit(testnetConfig(BUILD_080, deployer)) { kit ->
            val wallet = connectEd25519Wallet(server, kit, BUILD_080, deployer)
            val ruleId = kit.contextRuleManager.listContextRules().single().id
            val function = "update_context_rule_name"
            val args = listOf(Scv.toUint32(ruleId), Scv.toString("Renamed"))
            val signers = listOf(ed25519Signer(wallet.publicKey))

            val refusal = assertFailsWith<ValidationException.InvalidInput> {
                kit.multiSignerManager.multiSignerContractCall(wallet.contractId, function, args, signers)
            }
            assertEquals(SmartAccountErrorCode.INVALID_INPUT, refusal.code)
            assertEquals(
                "Refusing a smart-account mutation on a generic signing path. " +
                    "Use the dedicated admin signing method.",
                refusal.message
            )

            val renamed =
                kit.multiSignerManager.multiSignerAdminContractCall(wallet.contractId, function, args, signers)
            confirmedCall(server, renamed, "renaming the rule", wallet.contractId)
            assertEquals("Renamed", kit.contextRuleManager.listContextRules().single().name)
        }
    }

    @Test
    fun testSharedDeployer_createsAWalletThroughTheRelayer() = sorobanTest(5.minutes) { server ->
        val config = testnetConfig(
            BUILD_080,
            webauthnProvider = SoftwareP256WebAuthnProvider(),
            relayerUrl = RELAYER_URL
        )
        withKit(config) { kit ->
            val created = kit.walletOperations.createWallet(autoSubmit = true)
            assertNull(created.signedTransactionXdr)
            assertNotNull(created.relayerPayload)
            assertEquals(created.contractId, kit.contractId)
            confirmedTransaction(server, created.transactionHash!!)
            // The kit connects only to a contract that runs the code of the build.
            kit.walletOperations.connectToContract(created.contractId)
        }
    }

    @Test
    fun testDeployerSigner_needsBothSignaturesOfADeployerWithTwoSigners() =
        sorobanAndHorizonTest(5.minutes) { server, horizon ->
            val (deployer, signers) = twoSignerDeployer(server, horizon)
            var signingKeys = signers.take(1)
            val deployerSigner = KeyPairDeployerSigner(deployer)
            deployerSigner.respond = { entryXdr -> deployerSigner.sign(entryXdr, signingKeys) }
            val config = testnetConfig(
                BUILD_080,
                deployerSigner = deployerSigner,
                webauthnProvider = SoftwareP256WebAuthnProvider(),
                relayerUrl = RELAYER_URL
            )
            withKit(config) { kit ->
                val refusal = assertFailsWith<TransactionException.SubmissionFailed> {
                    kit.walletOperations.createWallet(autoSubmit = true)
                }
                assertEquals(
                    "Transaction submission failed: Deployment relayer error: Submission simulation failed",
                    refusal.message
                )
                val record = kit.credentialManager.getAllCredentials().single()
                assertEquals(CredentialDeploymentStatus.FAILED, record.deploymentStatus)

                signingKeys = signers
                val deployed = kit.walletOperations.deployPendingCredential(record.credentialId)
                assertEquals(record.contractId, deployed.contractId)
                assertTrue(kit.isConnected)
                assertEquals(deployed.contractId, kit.contractId)
                confirmedTransaction(server, deployed.transactionHash!!)
                // The kit connects only to a contract that runs the code of the build.
                kit.walletOperations.connectToContract(deployed.contractId)
            }
        }

    // The kit sends the deployment of an own deployer as a signed transaction, which the relayer wraps in a fee
    // bump. It sends a transfer as a host function with its authorization, and the relayer builds the transaction.
    @Test
    fun testRelayer_paysTheDeploymentOfAPasskeyWalletAndSendsItsTransfer() = sorobanTest(5.minutes) { server ->
        val deployer = fundedKeyPairs(1, rpc = server).single()
        val config = testnetConfig(
            BUILD_080,
            deployer,
            webauthnProvider = SoftwareP256WebAuthnProvider(),
            relayerUrl = RELAYER_URL
        )
        withKit(config) { kit ->
            val created = kit.walletOperations.createWallet(autoSubmit = true)
            assertNotNull(created.signedTransactionXdr)
            assertNull(created.relayerPayload)
            val deployment = assertIs<FeeBumpTransaction>(
                envelopeOf(confirmedTransaction(server, created.transactionHash!!))
            )
            assertEquals(deployer.getAccountId(), deployment.innerTransaction.sourceAccount)
            assertNotEquals(deployer.getAccountId(), deployment.feeSource)

            fundWallet(server, kit)
            val transfer = kit.transactionOperations.transfer(nativeToken(), deployer.getAccountId(), amount = "1")
            val confirmed = confirmedCall(server, transfer, "the passkey transfer", created.contractId)
            assertNotEquals(deployer.getAccountId(), innerTransactionOf(confirmed).sourceAccount)
        }
    }

    // The kit reads a creation from the RPC and falls back to Horizon without a word, so each source is read
    // alone. The relayer wraps the creation in a fee bump, and a device can hold the hash of either transaction.
    @Test
    fun testCreationHistory_isReadFromTheRpcAndFromHorizonByInnerAndOuterHash() =
        sorobanAndHorizonTest(5.minutes) { server, horizon ->
            val config = testnetConfig(
                BUILD_080,
                deployer = fundedKeyPairs(1, rpc = server).single(),
                webauthnProvider = SoftwareP256WebAuthnProvider(),
                relayerUrl = RELAYER_URL
            )
            val created = withKit(config) { it.walletOperations.createWallet(autoSubmit = true) }
            val confirmed = confirmedTransaction(server, created.transactionHash!!)
            val creation = assertIs<FeeBumpTransaction>(envelopeOf(confirmed))
            val hashes = listOf(creation.innerTransaction.hashHex(), creation.hashHex())
            readIngested { horizon.transactions().transaction(creation.hashHex()) }

            suspend fun verifyBirth(kit: OZSmartAccountKit, hash: String) = kit.walletProvenance.verifyBirth(
                created.contractId,
                created.credentialId,
                localHash = hash,
                latestLedger = confirmed.ledger!!
            )

            suspend fun assertHistory(kit: OZSmartAccountKit) {
                for (hash in hashes) {
                    val birth = verifyBirth(kit, hash)
                    assertEquals(BUILD_080.wasmHash, birth.birthWasmHash)
                    assertContentEquals(created.publicKey, birth.signer.publicKey)
                }
            }

            OZSmartAccountKit.createWithServer(config, SorobanServer(TESTNET_RPC_URL)).use { assertHistory(it) }

            val rpcWithoutHistory = buildConstantResponseMockServer(
                """{"jsonrpc":"2.0","id":"1","result":{"status":"NOT_FOUND"}}"""
            )
            val kitHorizon = HorizonServer(config.effectiveHorizonUrl()!!)
            OZSmartAccountKit.createWithServer(config, rpcWithoutHistory, horizonServer = kitHorizon).use { kit ->
                assertHistory(kit)
                val refusal = assertFailsWith<WalletException.ProvenanceUnverified> {
                    verifyBirth(kit, Util.bytesToHex(secureRandomBytes(32)))
                }
                assertEquals(WalletProvenanceReason.CREATION_HISTORY_UNAVAILABLE, refusal.reason)
            }
        }

    // Transfers

    private suspend fun transferByPasskey(server: SorobanServer, build: OZAccountBuild) {
        val deployer = fundedKeyPairs(1, rpc = server).single()
        val config = testnetConfig(build, deployer, webauthnProvider = SoftwareP256WebAuthnProvider())
        withKit(config) { kit ->
            val created = kit.walletOperations.createWallet(
                autoSubmit = true,
                autoFund = true,
                nativeTokenContract = nativeToken()
            )
            confirmedFunding(server, created.fundResult!!, created.contractId)
            val transfer = kit.transactionOperations.transfer(nativeToken(), deployer.getAccountId(), amount = "1")
            val confirmed = confirmedCall(server, transfer, "the passkey transfer", created.contractId)
            assertOneXlmTransfer(confirmed, from = created.contractId, to = deployer)
        }
    }

    /** A wallet with the entry that its Ed25519 signer signed in a confirmed transaction. */
    private class SignedWalletEntry(
        val wallet: Ed25519Wallet,
        val deployer: KeyPair,
        val entry: SorobanAuthorizationEntryXdr
    )

    private suspend fun transferByEd25519(server: SorobanServer, build: OZAccountBuild): SignedWalletEntry {
        val deployer = fundedKeyPairs(1, rpc = server).single()
        return withKit(testnetConfig(build, deployer)) { kit ->
            val wallet = connectEd25519Wallet(server, kit, build, deployer)
            fundWallet(server, kit)
            val confirmed = transferOneXlm(server, kit, deployer, ed25519Signer(wallet.publicKey))
            assertOneXlmTransfer(confirmed, from = wallet.contractId, to = deployer)

            val operation = innerTransactionOf(confirmed).operations.single() as InvokeHostFunctionOperation
            val entry = operation.auth.single { entry ->
                entry.credentials.addressCredentials()?.address
                    ?.let { Address.fromSCAddress(it).toString() } == wallet.contractId
            }
            SignedWalletEntry(wallet, deployer, entry)
        }
    }

    /**
     * The digest that the `auth_digest` view returns for the entry of [signed] is the one the SDK computes, the
     * one built from the definition of stellar-accounts, and the one the signature of the entry verifies over.
     */
    private suspend fun assertContractReturnsSignedDigest(server: SorobanServer, signed: SignedWalletEntry) {
        val walletId = signed.wallet.contractId
        val credentials = signed.entry.credentials.addressCredentials()!!
        val payload = SmartAccountAuthPayloadCodec.read(credentials.signature)
        val ruleIds = payload.contextRuleIds
        val local = SmartAccountAuth.computeEntryAuthDigest(
            entry = signed.entry,
            expirationLedger = credentials.signatureExpirationLedger.value,
            networkPassphrase = Network.TESTNET.networkPassphrase,
            contextRuleIds = ruleIds,
            scheme = AuthDigestScheme.PREIMAGE_V1
        )
        val preimage = IndependentAuthDigest.preimage(walletId, local.signaturePayload, ruleIds)

        val view = InvokeHostFunctionOperation.invokeContractFunction(walletId, "auth_digest", listOf(preimage))
        val simulation = simulate(server, buildTransaction(server, view, signed.deployer))
        val contractDigest = Scv.fromBytes(simulation.results!!.single().parseXdr()!!)

        assertContentEquals(contractDigest, local.authDigest)
        assertContentEquals(
            contractDigest,
            IndependentAuthDigest.preimageDigest(walletId, local.signaturePayload, ruleIds)
        )
        // A delegated signer authorizes the preimage.
        assertEquals(listOf(preimage.toXdrBase64()), local.delegatedAuthArgs.map { it.toXdrBase64() })
        val signature = payload.signers.values.single()
        assertTrue(KeyPair.fromPublicKey(signed.wallet.publicKey).verify(contractDigest, signature))
    }

    private suspend fun transferByDelegate(
        server: SorobanServer,
        kit: OZSmartAccountKit,
        build: OZAccountBuild,
        deployer: KeyPair,
        delegate: KeyPair
    ) {
        val signer = DelegatedSigner(delegate.getAccountId())
        kit.walletOperations.connectToContract(deployWallet(server, build, deployer, listOf(signer)))
        fundWallet(server, kit)
        transferOneXlm(server, kit, deployer, SelectedSigner.Wallet(delegate.getAccountId()))
    }

    private suspend fun transferWithinSpendingLimit(server: SorobanServer, build: OZAccountBuild, policy: String) {
        val deployer = fundedKeyPairs(1, rpc = server).single()
        withKit(testnetConfig(build, deployer)) { kit ->
            val wallet = connectEd25519Wallet(server, kit, build, deployer)
            val secondKey = newEd25519Key(kit)
            fundWallet(server, kit)

            val tenXlm = BigInteger.fromLong(10 * Util.STROOPS_PER_XLM)
            val limit = PolicyInstallParams.SpendingLimit(tenXlm, Util.LEDGERS_PER_DAY.toUInt())
            val rule = addRule(
                server,
                kit,
                contextType = ContextRuleType.CallContract(nativeToken()),
                ruleSigner = secondKey,
                signedBy = wallet.publicKey,
                policies = mapOf(policy to limit.toScVal())
            )
            assertEquals(listOf(policy), rule.policies)

            suspend fun transfer(amount: String) = kit.multiSignerManager.multiSignerTransfer(
                tokenContract = nativeToken(),
                recipient = deployer.getAccountId(),
                amount = amount,
                selectedSigners = listOf(ed25519Signer(secondKey)),
                resolveContextRuleIds = { _, _ -> listOf(rule.id) }
            )
            confirmedCall(server, transfer("1"), "the transfer under the limit", wallet.contractId)
            assertSimulationFails(OZContractError(3221, "SpendingLimitError", "SpendingLimitExceeded")) {
                transfer("20")
            }
        }
    }

    /** Checks that a transaction holds a single transfer event, over 1 XLM from the wallet [from] to [to]. */
    private suspend fun assertOneXlmTransfer(response: GetTransactionResponse, from: String, to: KeyPair) {
        val (contractId, event) = response.events!!.parseContractEventsXdr()!!.flatten()
            .map { it.contractId!! to (it.body as ContractEventBodyXdr.V0).value }
            .single { (_, event) -> event.topics.first() == Scv.toSymbol("transfer") }
        assertEquals(nativeToken(), StrKey.encodeContract(contractId.value.value))
        assertEquals(
            listOf(
                Scv.toSymbol("transfer"),
                Address(from).toSCVal(),
                Address(to.getAccountId()).toSCVal(),
                Scv.toString("native")
            ).map { it.toXdrBase64() },
            event.topics.map { it.toXdrBase64() }
        )
        assertEquals(BigInteger.fromLong(Util.STROOPS_PER_XLM), Scv.fromInt128(event.data))
    }

    // Signers and rules

    /** Gives [kit] a new Ed25519 key to sign with and returns the public key. */
    private suspend fun newEd25519Key(kit: OZSmartAccountKit): ByteArray =
        kit.externalSigners.addEd25519FromRawKey(secureRandomBytes(32), ED25519_VERIFIER)

    private fun ed25519Signer(publicKey: ByteArray) = SelectedSigner.Ed25519(ED25519_VERIFIER, publicKey)

    /** A wallet whose only signer is the Ed25519 key [publicKey]. */
    private class Ed25519Wallet(val contractId: String, val publicKey: ByteArray)

    /** Deploys a wallet with a new Ed25519 key that [kit] holds, and connects [kit] to it. */
    private suspend fun connectEd25519Wallet(
        server: SorobanServer,
        kit: OZSmartAccountKit,
        build: OZAccountBuild,
        deployer: KeyPair
    ): Ed25519Wallet {
        val publicKey = newEd25519Key(kit)
        val signer = ExternalSigner(ED25519_VERIFIER, publicKey)
        val contractId = deployWallet(server, build, deployer, listOf(signer))
        kit.walletOperations.connectToContract(contractId)
        return Ed25519Wallet(contractId, publicKey)
    }

    /**
     * Adds a rule with the Ed25519 key [ruleSigner] as its signer to the wallet of [kit], signed by the Ed25519
     * key [signedBy], and returns the rule as the wallet lists it.
     */
    private suspend fun addRule(
        server: SorobanServer,
        kit: OZSmartAccountKit,
        contextType: ContextRuleType,
        ruleSigner: ByteArray,
        signedBy: ByteArray,
        policies: Map<String, SCValXdr> = emptyMap()
    ): ParsedContextRule {
        val name = "Added rule"
        val added = kit.contextRuleManager.addContextRule(
            contextType = contextType,
            name = name,
            signers = listOf(ExternalSigner(ED25519_VERIFIER, ruleSigner)),
            policies = policies,
            selectedSigners = listOf(ed25519Signer(signedBy))
        )
        confirmedCall(server, added, "adding the rule", kit.contractId!!)
        return kit.contextRuleManager.listContextRules().single { it.name == name }
    }

    // Deployer with two signers

    /**
     * The fixed deployer that the relayer accepts, and its two signers in the order in which the network checks
     * their signatures. The deployer account has the master key weight 0, both signers with weight 1 and all
     * thresholds 2. It is set up when testnet does not have it.
     */
    private suspend fun twoSignerDeployer(
        server: SorobanServer,
        horizon: HorizonServer
    ): Pair<KeyPair, List<KeyPair>> {
        suspend fun seeded(label: String) = KeyPair.fromSecretSeed(Util.hash(label.encodeToByteArray()))

        val deployer = seeded("soneso-smart-account-deployer-signer-test")
        val deployerId = deployer.getAccountId()
        assertEquals("GDQPJLYUUOATPPYMSLTSTVVW4N3XV73CDY3YH4EPFC34I5EISQYWT5PS", deployerId)
        val signers = List(2) { seeded("soneso-smart-account-deployer-signer-test-signer-${it + 1}") }
            .sortedWith { a, b -> Util.compareBytesUnsigned(a.getPublicKey(), b.getPublicKey()) }

        fun needsBothSigners(account: AccountResponse): Boolean {
            val weights = account.signers.associate { it.key to it.weight }
            return weights[deployerId] == 0 &&
                signers.all { weights[it.getAccountId()] == 1 } &&
                account.thresholds == AccountResponse.Thresholds(2, 2, 2)
        }

        val accountKey = LedgerKeyXdr.Account(LedgerKeyAccountXdr(deployer.getXdrAccountId()))
        if (server.getLedgerEntries(listOf(accountKey)).entries.isNullOrEmpty()) {
            fundTestAccountAndAwaitVisibility(deployerId, server, horizon)
        }
        if (!needsBothSigners(horizon.accounts().account(deployerId))) {
            // A SetOptions operation adds one signer.
            val setup = submit(
                horizon,
                listOf(
                    SetOptionsOperation(
                        signer = SignerKey.ed25519PublicKey(signers[0].getPublicKey()),
                        signerWeight = 1
                    ),
                    SetOptionsOperation(
                        masterKeyWeight = 0,
                        lowThreshold = 2,
                        mediumThreshold = 2,
                        highThreshold = 2,
                        signer = SignerKey.ed25519PublicKey(signers[1].getPublicKey()),
                        signerWeight = 1
                    )
                ),
                source = horizon.loadAccount(deployerId),
                signers = listOf(deployer)
            )
            assertTrue(needsBothSigners(readAccount(horizon, deployerId, atLeast = setup.ledger)))
            awaitLedger(server, setup.ledger)
        }
        return deployer to signers
    }

    /** An external wallet that signs auth entries with the key of [keyPair]. */
    private class KeyPairWalletAdapter(private val keyPair: KeyPair) : ExternalWalletAdapter {
        private val wallet = ConnectedWallet(keyPair.getAccountId(), walletId = "keypair", walletName = "Key pair")

        override suspend fun connect(): ConnectedWallet = wallet

        override suspend fun disconnect() = Unit

        override suspend fun signAuthEntry(
            preimageXdr: String,
            options: SignAuthEntryOptions?
        ): SignAuthEntryResult {
            assertEquals(wallet.address, options?.address)
            val signature = keyPair.sign(Util.hash(Base64.decode(preimageXdr)))
            return SignAuthEntryResult(signedAuthEntry = Base64.encode(signature), signerAddress = wallet.address)
        }

        override fun getConnectedWallets(): List<ConnectedWallet> = listOf(wallet)

        override fun canSignFor(address: String): Boolean = address == wallet.address
    }
}
