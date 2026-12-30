package com.soneso.stellar.sdk.unitTests.contract

import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.StrKey
import com.soneso.stellar.sdk.contract.ContractClient
import com.soneso.stellar.sdk.contract.SorobanContractParserException
import com.soneso.stellar.sdk.contract.SorobanServerFactory
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.unitTests.rpc.responses.ScriptedRpc
import com.soneso.stellar.sdk.unitTests.smartaccount.contractInstanceEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.emptyLedgerEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.ledgerEntriesResponseJson
import com.soneso.stellar.sdk.util.TestResourceUtil
import com.soneso.stellar.sdk.xdr.ContractCodeEntryExtXdr
import com.soneso.stellar.sdk.xdr.ContractCodeEntryXdr
import com.soneso.stellar.sdk.xdr.ContractExecutableXdr
import com.soneso.stellar.sdk.xdr.ContractIDXdr
import com.soneso.stellar.sdk.xdr.HashXdr
import com.soneso.stellar.sdk.xdr.LedgerEntryDataXdr
import com.soneso.stellar.sdk.xdr.SCAddressXdr
import com.soneso.stellar.sdk.xdr.SCBytesXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.xdr.toXdrBase64
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The spec preload of [ContractClient.deployFromWasmId] and [ContractClient.deploy], over scripts that serve the
 * same code on every read through the [SorobanServerFactory] in the coroutine context, and the servers that
 * these calls, [ContractClient.forContract] and [ContractClient.install] close.
 */
class ContractClientDeploySpecPreloadTest {

    private lateinit var signer: KeyPair
    private val source: String get() = signer.getAccountId()

    /** Runs [body] under `runTest` with a fresh [signer]. */
    private fun test(body: suspend () -> Unit): TestResult = runTest {
        signer = KeyPair.random()
        body()
    }

    private val wasmHash = ByteArray(32) { 3 }
    private val createdContractHash = ByteArray(32) { (it + 1).toByte() }
    private val createdContractId = StrKey.encodeContract(createdContractHash)
    private val txHash = "3389e9f0f1a7c19f0e9b8a1e9d2b3c4d5e6f70819293a4b5c6d7e8f901020304"

    private fun rpcResult(result: String) = """{"jsonrpc":"2.0","id":"1","result":$result}"""

    private fun codeEntry(code: ByteArray) = ledgerEntriesResponseJson(
        LedgerEntryDataXdr.ContractCode(ContractCodeEntryXdr(ContractCodeEntryExtXdr.Void, HashXdr(wasmHash), code))
            .toXdrBase64()
    )

    /** A transaction: the account fetch, the simulation, the submission and its result [returnValue]. */
    private fun transaction(returnValue: SCValXdr) = listOf(
        rpcResult(ledgerEntriesResultJson(source)),
        rpcResult(simulateResultJson(Scv.toVoid())),
        rpcResult("""{"status":"PENDING","hash":"$txHash","latestLedger":14245}"""),
        rpcResult(
            """{"status":"SUCCESS","txHash":"$txHash","latestLedger":14246,""" +
                """"resultMetaXdr":"${successResultMetaBase64(returnValue)}"}"""
        )
    )

    /** The deployment, then the instance and code reads of [ContractClient.forContract] for the created contract. */
    private fun deploymentAndForContract(code: ByteArray) =
        transaction(SCValXdr.Address(SCAddressXdr.ContractId(ContractIDXdr(HashXdr(createdContractHash))))) + listOf(
            contractInstanceEntriesResponseJson(createdContractId, ContractExecutableXdr.WasmHash(HashXdr(wasmHash))),
            codeEntry(code)
        )

    private fun rpcOf(script: List<String>) = ScriptedRpc(*script.toTypedArray())

    private suspend fun <T> withRpc(rpc: ScriptedRpc, block: suspend () -> T): T =
        withContext(SorobanServerFactory { url -> rpc.server(url) }) { block() }

    private suspend fun deployFromWasmId(loadSpec: Boolean = true): ContractClient = ContractClient.deployFromWasmId(
        wasmId = "03".repeat(32), source = source, signer = signer, network = Network.TESTNET,
        rpcUrl = MOCK_RPC_SERVER_URL, loadSpec = loadSpec
    )

    private suspend fun forContract(): ContractClient =
        ContractClient.forContract(createdContractId, MOCK_RPC_SERVER_URL, Network.TESTNET)

    private suspend fun install(): String =
        ContractClient.install(hello, source, signer, Network.TESTNET, MOCK_RPC_SERVER_URL)

    /** Uploads [code] and deploys it under the wasm id the script answers the upload with. */
    private suspend fun deploy(code: ByteArray, constructorArgs: Map<String, Any?>, loadSpec: Boolean) =
        ContractClient.deploy(
            code, constructorArgs, source, signer, Network.TESTNET, MOCK_RPC_SERVER_URL, loadSpec = loadSpec
        )

    private val upload get() = transaction(SCValXdr.Bytes(SCBytesXdr(wasmHash)))
    private val hello get() = TestResourceUtil.readWasmFile("soroban_hello_world_contract.wasm")

    /** A transaction whose simulation fails. */
    private val failingTransaction get() = listOf(
        rpcResult(ledgerEntriesResultJson(source)),
        rpcResult("""{"error":"host function failed","latestLedger":14245}""")
    )
    private val transactionMethods =
        listOf("getLedgerEntries", "simulateTransaction", "sendTransaction", "getTransaction")

    @Test
    fun deployFromWasmId_codeTheParserRejects_failsBeforeTheDeploymentIsSubmitted() = test {
        val rejected = undecodableSpecModule()
        val rpc = rpcOf(listOf(codeEntry(rejected)) + deploymentAndForContract(rejected))

        val failure = assertFailsWith<SorobanContractParserException> { withRpc(rpc) { deployFromWasmId() } }

        assertEquals(UNDECODABLE_SPEC_ERROR, failure.message)
        assertEquals(listOf("getLedgerEntries"), rpc.methods)
    }

    @Test
    fun deploy_codeTheParserRejects_failsAfterTheUploadBeforeTheDeploymentIsSubmitted() = test {
        val rejected = undecodableSpecModule()
        val rpc = rpcOf(upload + codeEntry(rejected) + deploymentAndForContract(rejected))

        val failure = assertFailsWith<SorobanContractParserException> {
            withRpc(rpc) { deploy(rejected, emptyMap(), loadSpec = true) }
        }

        assertEquals(UNDECODABLE_SPEC_ERROR, failure.message)
        assertEquals(transactionMethods + "getLedgerEntries", rpc.methods)
    }

    @Test
    fun deploy_constructorArgumentsWithoutLoadSpec_codeTheParserRejectsFailsBeforeTheDeployment() = test {
        val rejected = undecodableSpecModule()
        val rpc = rpcOf(upload + codeEntry(rejected) + deploymentAndForContract(rejected))

        val failure = assertFailsWith<SorobanContractParserException> {
            withRpc(rpc) { deploy(rejected, mapOf("admin" to source), loadSpec = false) }
        }

        assertEquals(UNDECODABLE_SPEC_ERROR, failure.message)
        assertEquals(transactionMethods + "getLedgerEntries", rpc.methods)
    }

    @Test
    fun deployFromWasmId_noCodeEntryBeforeTheDeployment_loadsTheSpecThroughForContract() = test {
        val rpc = rpcOf(listOf(emptyLedgerEntriesResponseJson()) + deploymentAndForContract(hello))

        val client = withRpc(rpc) { deployFromWasmId() }

        assertEquals(createdContractId, client.contractId)
        assertTrue("hello" in client.getMethodNames())
        assertEquals(listOf("getLedgerEntries") + transactionMethods + List(2) { "getLedgerEntries" }, rpc.methods)
    }

    // ==================== Servers ====================

    /**
     * Asserts that [call] opens [servers] servers over [script] and leaves open the last one alone, the server of
     * the client it returns, until the app closes that client.
     */
    private suspend fun assertKeepsServerOfReturnedClient(
        servers: Int,
        script: List<String>,
        call: suspend () -> ContractClient
    ) {
        val rpc = rpcOf(script)

        val client = withRpc(rpc) { call() }

        assertEquals(List(servers - 1) { false } + true, rpc.clients.map { it.isActive })
        client.close()
        assertFalse(rpc.clients.last().isActive)
    }

    /**
     * Asserts that [call] fails over [script] after it opened [servers] servers, and leaves none open.
     *
     * @return The message of the failure
     */
    private suspend fun assertFailureClosesServers(
        servers: Int,
        script: List<String>,
        call: suspend () -> Unit
    ): String? {
        val rpc = rpcOf(script)

        val failure = assertFailsWith<IllegalStateException> { withRpc(rpc) { call() } }

        assertEquals(List(servers) { false }, rpc.clients.map { it.isActive })
        return failure.message
    }

    @Test
    fun forContract_closesTheServerThatLoadsTheSpec() = test {
        assertKeepsServerOfReturnedClient(2, deploymentAndForContract(hello).takeLast(2)) { forContract() }
        assertFailureClosesServers(1, List(2) { emptyLedgerEntriesResponseJson() }) { forContract() }

        val emptySpec = deploymentAndForContract(moduleWithSpec(ByteArray(0))).takeLast(2)
        assertEquals(
            "Contract spec not found for contract $createdContractId. " +
                "Ensure the contract is deployed and has a valid spec.",
            assertFailureClosesServers(1, emptySpec) { forContract() }
        )
    }

    @Test
    fun install_closesItsServer() = test {
        val rpc = rpcOf(upload)

        assertEquals("03".repeat(32), withRpc(rpc) { install() })

        assertEquals(listOf(false), rpc.clients.map { it.isActive })
        assertFailureClosesServers(1, failingTransaction) { install() }
        assertEquals(
            "Failed to extract WASM ID from transaction response",
            assertFailureClosesServers(1, transaction(Scv.toVoid())) { install() }
        )
    }

    @Test
    fun install_cancelled_closesItsServer() = runTest {
        signer = KeyPair.random()
        val requested = CompletableDeferred<Unit>()
        val client = HttpClient(MockEngine { requested.complete(Unit); awaitCancellation() })

        val job = launch(SorobanServerFactory { url -> SorobanServer(url, client) }) { install() }
        requested.await()
        assertTrue(client.isActive)
        job.cancelAndJoin()

        assertFalse(client.isActive)
    }

    @Test
    fun deployFromWasmId_closesTheServersOfTheCall() = test {
        val deployment = deploymentAndForContract(hello)

        assertKeepsServerOfReturnedClient(3, listOf(codeEntry(hello)) + deployment) { deployFromWasmId() }
        assertKeepsServerOfReturnedClient(2, deployment) { deployFromWasmId(loadSpec = false) }
        assertFailureClosesServers(2, listOf(codeEntry(hello)) + failingTransaction) { deployFromWasmId() }
        assertFailureClosesServers(1, failingTransaction) { deployFromWasmId(loadSpec = false) }
    }

    @Test
    fun deployFromWasmId_specLoadedThroughForContract_closesTheServersOfTheCall() = test {
        val noCodeEntry = listOf(emptyLedgerEntriesResponseJson())
        val deployment = deploymentAndForContract(hello)

        assertKeepsServerOfReturnedClient(4, noCodeEntry + deployment) { deployFromWasmId() }
        assertFailureClosesServers(3, noCodeEntry + deployment.dropLast(2) + noCodeEntry + noCodeEntry) {
            deployFromWasmId()
        }
    }

    @Test
    fun deploy_closesTheServersOfTheCall() = test {
        val deployment = deploymentAndForContract(hello)
        val preload = codeEntry(hello)

        assertKeepsServerOfReturnedClient(4, upload + preload + deployment) { deploy(hello, emptyMap(), true) }
        assertKeepsServerOfReturnedClient(3, upload + deployment) { deploy(hello, emptyMap(), false) }
        assertFailureClosesServers(1, failingTransaction) { deploy(hello, emptyMap(), true) }
        assertFailureClosesServers(3, upload + preload + failingTransaction) { deploy(hello, emptyMap(), true) }
        assertFailureClosesServers(2, upload + failingTransaction) { deploy(hello, emptyMap(), false) }
    }
}
