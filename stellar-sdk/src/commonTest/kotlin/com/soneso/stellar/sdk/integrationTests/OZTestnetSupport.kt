package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.AbstractTransaction
import com.soneso.stellar.sdk.AssetTypeNative
import com.soneso.stellar.sdk.FeeBumpTransaction
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Transaction
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.rpc.responses.GetTransactionResponse
import com.soneso.stellar.sdk.rpc.responses.GetTransactionStatus
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.smartaccount.core.AuthDigestScheme
import com.soneso.stellar.sdk.smartaccount.core.ContractErrorCodes
import com.soneso.stellar.sdk.smartaccount.core.IndexerException
import com.soneso.stellar.sdk.smartaccount.core.OZContractError
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountSigner
import com.soneso.stellar.sdk.smartaccount.core.TransactionException
import com.soneso.stellar.sdk.smartaccount.oz.AddressLookupResponse
import com.soneso.stellar.sdk.smartaccount.oz.CreateWalletResult
import com.soneso.stellar.sdk.smartaccount.oz.CredentialDeploymentStatus
import com.soneso.stellar.sdk.smartaccount.oz.ExternalWalletAdapter
import com.soneso.stellar.sdk.smartaccount.oz.FundWalletResult
import com.soneso.stellar.sdk.smartaccount.oz.OZDeployerSigner
import com.soneso.stellar.sdk.smartaccount.oz.OZIndexerClient
import com.soneso.stellar.sdk.smartaccount.oz.OZPolicyManager
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountConfig
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.SelectedSigner
import com.soneso.stellar.sdk.smartaccount.oz.StoredCredential
import com.soneso.stellar.sdk.smartaccount.oz.TransactionResult
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnProvider
import com.soneso.stellar.sdk.xdr.SCValXdr
import kotlinx.coroutines.delay
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

// The code and the contracts of OpenZeppelin stellar-accounts on testnet, and the relayer. A reset of
// testnet removes the code and the contracts.

/** Installed account code with the policy contracts of its release. */
class OZAccountBuild(val wasmHash: String, val spendingLimitPolicy: String, val thresholdPolicy: String)

/** stellar-accounts 0.8.0. */
val BUILD_080 = OZAccountBuild(
    wasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1",
    spendingLimitPolicy = "CC3CEYQAP6NPNFIYSWL5MVZRCPJZGWX4XO7WDEJOUVGO2FZX5OONYPA5",
    thresholdPolicy = "CAZ2WFUDXGX265LOEARFEOYYUL6F4BYWXZLGUAWZNJY3MRFPNLSZVS4S"
)

/** stellar-accounts 0.7.0. */
val BUILD_070 = OZAccountBuild(
    wasmHash = "86b49fe03f7df0ad1c2a28bd8361b923ab57096e09f397f92f0c00ae3bd06d28",
    spendingLimitPolicy = "CBQE7L3UNP5IR4I7IBKLS7NV256WHR5TTH26HTMUIK7WXJC6J64RSE2L",
    thresholdPolicy = "CAZJ3UVRY3R3S5C5BH32GMYBRSN23N75ZEEXEOLXOUUAHDFIMVP4AXUC"
)

private const val WEBAUTHN_VERIFIER = "CB26VN37RCVNTHJZDEPK6IRO2MMTS3Z2IEO5JD5BINY2OOJ5KKJG7NKY"
const val ED25519_VERIFIER = "CAW2Z46INPO5VIJEILMYSSEOLBVJIIII5GOE3TN5EUURSRM2FJCF7AJ6"
const val RELAYER_URL = "https://smart-account-relayer-proxy-next.soneso.workers.dev"

/** The asset contract of XLM on testnet. */
suspend fun nativeToken(): String = AssetTypeNative.getContractId(Network.TESTNET)

// Kits and wallets

/** The configuration of a kit for [build] on testnet. */
fun testnetConfig(
    build: OZAccountBuild,
    deployer: KeyPair? = null,
    deployerSigner: OZDeployerSigner? = null,
    webauthnProvider: WebAuthnProvider? = null,
    externalWallet: ExternalWalletAdapter? = null,
    relayerUrl: String? = null,
    acceptedWasmHashes: List<String>? = null,
    acceptedPolicySets: List<Map<String, SCValXdr>> = emptyList()
): OZSmartAccountConfig = OZSmartAccountConfig(
    rpcUrl = TESTNET_RPC_URL,
    networkPassphrase = Network.TESTNET.networkPassphrase,
    accountWasmHash = build.wasmHash,
    webauthnVerifierAddress = WEBAUTHN_VERIFIER,
    deployerKeypair = deployer,
    deployerSigner = deployerSigner,
    webauthnProvider = webauthnProvider,
    externalWallet = externalWallet,
    relayerUrl = relayerUrl,
    // The SDK knows the scheme of BUILD_080, but not that of BUILD_070.
    authDigestSchemes = mapOf(BUILD_070.wasmHash to AuthDigestScheme.LEGACY_CONCAT),
    acceptedWasmHashes = acceptedWasmHashes,
    acceptedPolicySets = acceptedPolicySets
)

/** Runs [body] with a kit for [config] and closes the kit whatever happens. */
suspend fun <T> withKit(config: OZSmartAccountConfig, body: suspend (OZSmartAccountKit) -> T): T =
    OZSmartAccountKit.create(config).use(body)

/** Runs [body] with this kit and closes the kit whatever happens. */
suspend fun <T> OZSmartAccountKit.use(body: suspend (OZSmartAccountKit) -> T): T =
    try {
        body(this)
    } finally {
        close()
    }

/**
 * Deploys a wallet of [build] whose Default rule holds [signers] and [policies], and returns its address. The
 * next transaction of [source] can follow at once.
 */
suspend fun deployWallet(
    server: SorobanServer,
    build: OZAccountBuild,
    source: KeyPair,
    signers: List<SmartAccountSigner>,
    policies: Map<String, SCValXdr> = emptyMap()
): String {
    val client = deployInstalled(
        server,
        build.wasmHash,
        source,
        constructorArgs = listOf(Scv.toVec(signers.map { it.toScVal() }), OZPolicyManager.policiesToScVal(policies))
    )
    client.close()
    return client.contractId
}

/** Funds the wallet that [kit] is connected to with XLM and waits for the transaction. */
suspend fun fundWallet(server: SorobanServer, kit: OZSmartAccountKit) {
    val funding = kit.transactionOperations.fundWalletWithResult(nativeToken(), forceMethod = null)
    confirmedFunding(server, funding, kit.contractId!!)
}

/**
 * Sends 1 XLM from the wallet that [kit] is connected to, signed by [signer] alone, and returns the confirmed
 * transaction.
 */
suspend fun transferOneXlm(
    server: SorobanServer,
    kit: OZSmartAccountKit,
    recipient: KeyPair,
    signer: SelectedSigner
): GetTransactionResponse {
    val transfer = kit.multiSignerManager.multiSignerTransfer(
        tokenContract = nativeToken(),
        recipient = recipient.getAccountId(),
        amount = "1",
        selectedSigners = listOf(signer)
    )
    return confirmedCall(server, transfer, step = "the transfer", wallet = kit.contractId!!)
}

// Results of the kit

/** The successful transaction with [hash], once the RPC serves its ledger. */
suspend fun confirmedTransaction(server: SorobanServer, hash: String): GetTransactionResponse {
    val response = server.pollTransaction(hash, maxAttempts = 60)
    if (response.status != GetTransactionStatus.SUCCESS) {
        fail("The transaction $hash ended with ${response.status}, result ${response.parseResultXdr()?.toXdrJson()}")
    }
    awaitLedger(server, response.ledger!!)
    return response
}

/**
 * The confirmed transaction of the call [step] that a kit sent for [wallet]. A failure that the kit reports
 * fails the test.
 */
suspend fun confirmedCall(
    server: SorobanServer,
    result: TransactionResult,
    step: String,
    wallet: String
): GetTransactionResponse {
    val hash = result.hash
    if (!result.success || hash == null) {
        fail("The kit reports a failure of $step, wallet $wallet, transaction $hash: ${result.error}")
    }
    return confirmedTransaction(server, hash)
}

/** The confirmed transaction that funded [wallet], as [confirmedCall]. */
suspend fun confirmedFunding(
    server: SorobanServer,
    result: FundWalletResult,
    wallet: String
): GetTransactionResponse = confirmedCall(
    server,
    TransactionResult(result.success, result.transactionHash, error = result.error?.message),
    step = "the funding",
    wallet = wallet
)

/** The transaction of [response], which is a fee bump when the relayer wrapped it. */
fun envelopeOf(response: GetTransactionResponse): AbstractTransaction =
    AbstractTransaction.fromEnvelopeXdr(response.envelopeXdr!!, Network.TESTNET)

/** The transaction of [response] with the operations: the inner one of a fee bump. */
fun innerTransactionOf(response: GetTransactionResponse): Transaction =
    when (val transaction = envelopeOf(response)) {
        is FeeBumpTransaction -> transaction.innerTransaction
        else -> transaction as Transaction
    }

/** Checks that [call] throws because its simulation failed with the contract error [expected]. */
suspend fun assertSimulationFails(expected: OZContractError, call: suspend () -> Unit) {
    val failure = assertFailsWith<TransactionException.SimulationFailed> { call() }
    assertEquals(expected, ContractErrorCodes.decodeFromSimulationFailure(failure))
}

/** Checks that [record] holds the approval of its device for the wallet [created] of [build]. */
fun assertApproved(record: StoredCredential?, created: CreateWalletResult, build: OZAccountBuild) {
    assertNotNull(record)
    assertEquals(CredentialDeploymentStatus.DEPLOYED, record.deploymentStatus)
    assertEquals(build.wasmHash, record.birthWasmHash)
    assertEquals(created.contractId, record.contractId)
}

// Indexer

/** A client of the default testnet indexer. The caller closes it. */
fun testnetIndexer(): OZIndexerClient = OZIndexerClient.forNetwork(Network.TESTNET.networkPassphrase)!!

/**
 * Waits until the indexer lists the wallet of [created] for its passkey as complete, in an answer that covers
 * [creationLedger].
 */
suspend fun awaitIndexedCredential(created: CreateWalletResult, creationLedger: Long) {
    testnetIndexer().use { indexer ->
        pollIndexer(created.contractId) {
            val answer = indexer.lookupByCredentialId(created.credentialId)
            val wallet = answer.contracts.singleOrNull { it.contractId == created.contractId }
            Lookup(
                answer,
                isIndexed = wallet?.incomplete == false && answer.indexedThroughLedger >= creationLedger,
                summary = "indexed through ${answer.indexedThroughLedger}, wallet of ledger $creationLedger: $wallet"
            )
        }
    }
}

/**
 * Waits until the indexer lists [wallet] for the [address] of one of its signers, and returns this answer. The
 * answer does not tell whether the wallet is complete.
 */
suspend fun awaitIndexedAddress(address: String, wallet: String): AddressLookupResponse =
    testnetIndexer().use { indexer ->
        pollIndexer(wallet) {
            val answer = indexer.lookupByAddress(address)
            Lookup(
                answer,
                isIndexed = answer.contracts.any { it.contractId == wallet },
                summary = "${answer.count} wallets for ${answer.signerAddress}"
            )
        }
    }

/** An [answer] of the indexer, whether it holds the wallet as the caller needs it, and its [summary] for an error. */
private class Lookup<T>(val answer: T, val isIndexed: Boolean, val summary: String)

/**
 * Repeats [lookup] once a minute until its answer holds [wallet] as the caller needs it. A failed lookup does
 * not end the wait, three in a row do.
 */
private suspend fun <T> pollIndexer(wallet: String, lookup: suspend () -> Lookup<T>): T {
    // The testnet indexer completes the creation data of new wallets about once an hour.
    val limit = 80.minutes
    val pause = 1.minutes
    val maxFailedLookups = 3
    val start = TimeSource.Monotonic.markNow()
    var failedLookups = 0
    while (true) {
        val lastAnswer = try {
            val result = lookup()
            if (result.isIndexed) return result.answer
            failedLookups = 0
            result.summary
        } catch (e: IndexerException) {
            failedLookups++
            e.toString()
        }
        if (failedLookups == maxFailedLookups) {
            fail("The indexer failed $failedLookups lookups of $wallet in a row, last answer: $lastAnswer")
        }
        if (start.elapsedNow() + pause > limit) {
            fail("The indexer did not list $wallet within $limit, last answer: $lastAnswer")
        }
        delay(pause)
    }
}
