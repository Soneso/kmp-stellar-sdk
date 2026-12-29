package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.AbstractTransaction
import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.Auth
import com.soneso.stellar.sdk.InvokeHostFunctionOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Operation
import com.soneso.stellar.sdk.Transaction
import com.soneso.stellar.sdk.TransactionBuilder
import com.soneso.stellar.sdk.TransactionPreconditions
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.contract.AssembledTransaction
import com.soneso.stellar.sdk.contract.ContractClient
import com.soneso.stellar.sdk.horizon.HorizonServer
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.rpc.requests.SimulateTransactionRequest
import com.soneso.stellar.sdk.rpc.responses.GetLedgerEntriesResponse
import com.soneso.stellar.sdk.rpc.responses.GetTransactionResponse
import com.soneso.stellar.sdk.rpc.responses.GetTransactionStatus
import com.soneso.stellar.sdk.rpc.responses.SendTransactionStatus
import com.soneso.stellar.sdk.rpc.responses.SimulateTransactionResponse
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.secureRandomBytes
import com.soneso.stellar.sdk.util.TestResourceUtil
import com.soneso.stellar.sdk.xdr.LedgerEntryDataXdr
import com.soneso.stellar.sdk.xdr.LedgerKeyAccountXdr
import com.soneso.stellar.sdk.xdr.LedgerKeyXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizationEntryXdr
import com.soneso.stellar.sdk.xdr.SorobanTransactionDataXdr
import com.soneso.stellar.sdk.xdr.XdrWriter
import com.soneso.stellar.sdk.xdr.toXdrBase64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestResult
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

const val TESTNET_RPC_URL = "https://soroban-testnet.stellar.org"

/** Runs [body] as a [liveTest] with a testnet RPC client of its own and closes the client. */
fun sorobanTest(timeout: Duration, body: suspend CoroutineScope.(SorobanServer) -> Unit): TestResult =
    liveTest(timeout) { SorobanServer(TESTNET_RPC_URL).use { body(it) } }

/** A [sorobanTest] with a Horizon client besides the RPC client, both closed at its end. */
fun sorobanAndHorizonTest(
    timeout: Duration,
    body: suspend CoroutineScope.(SorobanServer, HorizonServer) -> Unit
): TestResult = horizonTest(timeout) { horizon ->
    coroutineScope { SorobanServer(TESTNET_RPC_URL).use { body(it, horizon) } }
}

/** Calls [close] with this client when the coroutine scope [scope] ends, also after a failure. */
fun <T> T.closedWith(scope: CoroutineScope, close: (T) -> Unit): T {
    scope.coroutineContext.job.invokeOnCompletion { close(this) }
    return this
}

// Contracts

/** The code of the test contract in the resource file [name].wasm. */
fun contractWasm(name: String): ByteArray = TestResourceUtil.readWasmFile("$name.wasm")

/**
 * The code of a test contract with a random custom section at its end. The network stores code by its
 * hash, so it does not have this code yet.
 */
fun newContractWasm(name: String): ByteArray {
    val customSectionId: Byte = 0
    val sectionName = "test_run".encodeToByteArray()
    val payload = secureRandomBytes(32)
    // WebAssembly writes sizes as unsigned LEB128, which is a single byte below 128.
    val sectionSize = 1 + sectionName.size + payload.size
    return contractWasm(name) +
        byteArrayOf(customSectionId, sectionSize.toByte(), sectionName.size.toByte()) +
        sectionName + payload
}

/**
 * Installs the code of the test contract [name] with [source] and returns its hash. The next
 * transaction of [source] can follow at once.
 */
suspend fun installContract(server: SorobanServer, name: String, source: KeyPair): String {
    val before = accountState(server, source)
    val wasmId = ContractClient.install(
        wasmBytes = contractWasm(name),
        source = source.getAccountId(),
        signer = source,
        network = Network.TESTNET,
        rpcUrl = TESTNET_RPC_URL
    )
    awaitTransactions(server, source, before)
    return wasmId
}

/**
 * Deploys an instance of the installed code [wasmId] with [source] and waits until the RPC serves the
 * ledger of the deployment. The next transaction of [source] can follow at once.
 *
 * The returned client has an RPC client of its own. The caller owns it and closes it.
 */
suspend fun deployInstalled(
    server: SorobanServer,
    wasmId: String,
    source: KeyPair,
    constructorArgs: List<SCValXdr>
): ContractClient {
    val before = accountState(server, source)
    val client = ContractClient.deployFromWasmId(
        wasmId = wasmId,
        constructorArgs = constructorArgs,
        source = source.getAccountId(),
        signer = source,
        network = Network.TESTNET,
        rpcUrl = TESTNET_RPC_URL
    )
    awaitTransactions(server, source, before)
    return client
}

/**
 * Installs the test contract [name] as [installContract] does and deploys an instance of it as
 * [deployInstalled] does, both with [source]. The caller owns the returned client and closes it.
 */
suspend fun deployContract(
    server: SorobanServer,
    name: String,
    source: KeyPair,
    constructorArgs: List<SCValXdr> = emptyList()
): ContractClient = deployInstalled(server, installContract(server, name, source), source, constructorArgs)

/**
 * Deploys a token contract with 8 decimals. [name] is also its symbol, and [admin] may mint it. The
 * caller owns the returned client and closes it.
 */
suspend fun deployToken(server: SorobanServer, name: String, admin: KeyPair): ContractClient = deployContract(
    server,
    "soroban_token_contract",
    source = admin,
    constructorArgs = listOf(
        Address(admin.getAccountId()).toSCVal(),
        Scv.toUint32(8u),
        Scv.toString(name),
        Scv.toString(name)
    )
)

/** A contract that several tests call, and the account that deployed it. */
class SharedContract(val contractId: String, val deployer: KeyPair)

/**
 * The deployment of the test contract [name] with a new account. It starts with the first test that
 * awaits it. Every test that awaits it gets the same contract, or the failure of the deployment.
 */
fun sharedContract(name: String): Deferred<SharedContract> =
    CoroutineScope(Dispatchers.Default).async(start = CoroutineStart.LAZY) {
        SorobanServer(TESTNET_RPC_URL).use { server ->
            val deployer = fundedKeyPairs(1, rpc = server).single()
            val client = deployContract(server, name, deployer)
            client.close()
            SharedContract(client.contractId, deployer)
        }
    }

// Reading after writing

/**
 * What the RPC holds of the account entry of a transaction source. The sequence number grows by one
 * with each transaction of the account, also with a failed one.
 */
class AccountState(val sequenceNumber: Long, val lastModifiedLedger: Long)

/** The account entry of [keyPair] in the ledger [asOf] or a later one, by default in the latest ledger. */
suspend fun accountState(
    server: SorobanServer,
    keyPair: KeyPair,
    asOf: Long? = null
): AccountState {
    val key = LedgerKeyXdr.Account(LedgerKeyAccountXdr(keyPair.getXdrAccountId()))
    val entry = ledgerEntries(server, listOf(key), asOf ?: server.getLatestLedger().sequence).entries!!.single()
    val account = (entry.parseXdr() as LedgerEntryDataXdr.Account).value
    return AccountState(account.seqNum.value.value, entry.lastModifiedLedger)
}

/**
 * Waits for the transactions that an SDK call sent for [source] without returning their ledgers, and
 * returns the account entry after them. [before] is the account entry before the SDK call, and [count]
 * is the number of transactions the call sends.
 */
suspend fun awaitTransactions(
    server: SorobanServer,
    source: KeyPair,
    before: AccountState,
    count: Int = 1
): AccountState {
    val state = poll(missing = "$count new transactions of ${source.getAccountId()}") {
        accountState(server, source).takeIf { it.sequenceNumber >= before.sequenceNumber + count }
    }
    awaitLedger(server, state.lastModifiedLedger)
    return state
}

/** The successful transaction with [hash], once the RPC serves its ledger. */
suspend fun confirmedTransaction(server: SorobanServer, hash: String): GetTransactionResponse {
    val response = server.pollTransaction(hash, maxAttempts = 60)
    if (response.status != GetTransactionStatus.SUCCESS) {
        fail("The transaction $hash ended with ${response.status}, result ${response.parseResultXdr()?.toXdrJson()}")
    }
    awaitLedger(server, response.ledger!!)
    return response
}

/** Waits for the ledger of the transaction that [submitted] has sent, and returns the answer of the network. */
suspend fun awaitLedgerOf(server: SorobanServer, submitted: AssembledTransaction<*>): GetTransactionResponse {
    val response = submitted.getTransactionResponse!!
    awaitLedger(server, response.ledger!!)
    return response
}

/**
 * Waits until three answers in a row, one second apart, know [ledger].
 *
 * Several RPC instances answer on testnet and take in ledgers at different times. After a single good
 * answer the next request, such as a simulation, can still reach one that lags.
 */
suspend fun awaitLedger(server: SorobanServer, ledger: Long) {
    val requiredAnswers = 3
    var goodAnswers = 0
    poll(missing = "ledger $ledger in $requiredAnswers answers in a row") {
        goodAnswers = if (server.getLatestLedger().sequence >= ledger) goodAnswers + 1 else 0
        goodAnswers.takeIf { it == requiredAnswers }
    }
}

/** Reads ledger entries and repeats the request only while the answer is older than the ledger [asOf]. */
suspend fun ledgerEntries(server: SorobanServer, keys: List<LedgerKeyXdr>, asOf: Long): GetLedgerEntriesResponse =
    poll(missing = "ledger entries of ledger $asOf") {
        server.getLedgerEntries(keys).takeIf { it.latestLedger >= asOf }
    }

/**
 * Calls [read] once a second until it returns a value. After 60 seconds the test fails and names what
 * is [missing].
 */
private suspend fun <T : Any> poll(missing: String, read: suspend () -> T?): T {
    val limit = 60.seconds
    val start = TimeSource.Monotonic.markNow()
    while (true) {
        read()?.let { return it }
        if (start.elapsedNow() > limit) fail("The RPC did not serve $missing within $limit")
        delay(1.seconds)
    }
}

// Transactions by hand

/**
 * An unsigned transaction with the sequence number the RPC reports. [sorobanData] is for operations
 * whose footprint the simulation does not find itself.
 */
suspend fun buildTransaction(
    server: SorobanServer,
    operation: Operation,
    source: KeyPair,
    sorobanData: SorobanTransactionDataXdr? = null
): Transaction {
    val builder = TransactionBuilder(server.getAccount(source.getAccountId()), Network.TESTNET)
        .addOperation(operation)
        .setTimeout(TransactionPreconditions.TIMEOUT_INFINITE)
        .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
    sorobanData?.let { builder.setSorobanData(it) }
    return builder.build()
}

/**
 * Simulates a transaction with one Soroban operation and checks what every successful simulation holds.
 * A simulation that reports an error fails the test with it.
 */
suspend fun simulate(
    server: SorobanServer,
    transaction: Transaction,
    authMode: SimulateTransactionRequest.AuthMode? = null,
    useUpgradedAuth: Boolean = true
): SimulateTransactionResponse {
    val simulation = server.simulateTransaction(transaction, authMode = authMode, useUpgradedAuth = useUpgradedAuth)
    simulation.error?.let { fail("The simulation reports: $it") }
    if (transaction.operations.single() is InvokeHostFunctionOperation) {
        assertEquals(1, simulation.results?.size)
    }
    assertNotNull(simulation.transactionData)
    assertTrue(simulation.minResourceFee!! > 0)
    return simulation
}

/**
 * Signs a prepared transaction with its source account, sends it, waits until the RPC serves its ledger
 * and returns the successful transaction. A refusal fails the test with the reason.
 */
suspend fun signAndSend(server: SorobanServer, transaction: Transaction, source: KeyPair): GetTransactionResponse {
    transaction.sign(source)
    val envelope = transaction.toEnvelopeXdrBase64()
    assertEquals(envelope, AbstractTransaction.fromEnvelopeXdr(envelope, Network.TESTNET).toEnvelopeXdrBase64())

    val hash = transaction.hashHex()
    val sent = server.sendTransaction(transaction)
    if (sent.status != SendTransactionStatus.PENDING) {
        fail("The RPC answered with status ${sent.status}, result ${sent.parseErrorResultXdr()?.toXdrJson()}")
    }
    assertEquals(hash, sent.hash)

    val response = confirmedTransaction(server, hash)
    assertEquals(hash, response.txHash)
    assertEquals(envelope, response.envelopeXdr)
    return response
}

/**
 * Sends [operation] in a transaction of [source] with the authorization and the resources of its
 * simulation, and returns the successful transaction.
 */
suspend fun simulateAndSend(server: SorobanServer, operation: Operation, source: KeyPair): GetTransactionResponse {
    val transaction = buildTransaction(server, operation, source)
    val prepared = server.prepareTransaction(transaction, simulate(server, transaction))
    return signAndSend(server, prepared, source)
}

// Authorization

/** Checks that [signature] is a list with the signature of [signer] over [entry] as its only element. */
suspend fun assertSignature(signature: SCValXdr, signer: KeyPair, entry: SorobanAuthorizationEntryXdr) {
    val preimage = XdrWriter()
    Auth.buildHashIDPreimage(entry.credentials, Network.TESTNET.networkId(), entry.rootInvocation).encode(preimage)
    // The same key and payload always give the same Ed25519 signature.
    val accountSignature = Scv.toMap(
        linkedMapOf(
            Scv.toSymbol("public_key") to Scv.toBytes(signer.getPublicKey()),
            Scv.toSymbol("signature") to Scv.toBytes(signer.sign(Util.hash(preimage.toByteArray())))
        )
    )
    assertEquals(Scv.toVec(listOf(accountSignature)).toXdrBase64(), signature.toXdrBase64())
}
