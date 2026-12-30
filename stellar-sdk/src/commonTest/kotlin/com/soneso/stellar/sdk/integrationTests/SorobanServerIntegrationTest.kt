package com.soneso.stellar.sdk.integrationTests

import com.ionspin.kotlin.bignum.integer.BigInteger
import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.ExtendFootprintTTLOperation
import com.soneso.stellar.sdk.InvokeHostFunctionOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.RestoreFootprintOperation
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.horizon.HorizonServer
import com.soneso.stellar.sdk.horizon.responses.operations.ExtendFootprintTTLOperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.InvokeHostFunctionOperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.OperationResponse
import com.soneso.stellar.sdk.horizon.responses.operations.RestoreFootprintOperationResponse
import com.soneso.stellar.sdk.rpc.SorobanDataBuilder
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.rpc.exception.SorobanRpcException
import com.soneso.stellar.sdk.rpc.requests.GetEventsRequest
import com.soneso.stellar.sdk.rpc.requests.GetLedgersRequest
import com.soneso.stellar.sdk.rpc.requests.GetTransactionsRequest
import com.soneso.stellar.sdk.rpc.responses.EventFilterType
import com.soneso.stellar.sdk.rpc.responses.GetEventsResponse
import com.soneso.stellar.sdk.rpc.responses.GetTransactionResponse
import com.soneso.stellar.sdk.rpc.responses.GetTransactionStatus
import com.soneso.stellar.sdk.rpc.responses.GetTransactionsResponse
import com.soneso.stellar.sdk.rpc.responses.TransactionStatus
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.secureRandomBytes
import com.soneso.stellar.sdk.xdr.ContractDataDurabilityXdr
import com.soneso.stellar.sdk.xdr.ContractEventBodyXdr
import com.soneso.stellar.sdk.xdr.ContractEventTypeXdr
import com.soneso.stellar.sdk.xdr.ContractEventV0Xdr
import com.soneso.stellar.sdk.xdr.ContractEventXdr
import com.soneso.stellar.sdk.xdr.ContractExecutableXdr
import com.soneso.stellar.sdk.xdr.HashXdr
import com.soneso.stellar.sdk.xdr.LedgerCloseMetaXdr
import com.soneso.stellar.sdk.xdr.LedgerEntryDataXdr
import com.soneso.stellar.sdk.xdr.LedgerHeaderXdr
import com.soneso.stellar.sdk.xdr.LedgerKeyContractCodeXdr
import com.soneso.stellar.sdk.xdr.LedgerKeyContractDataXdr
import com.soneso.stellar.sdk.xdr.LedgerKeyXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.xdr.SorobanCredentialsTypeXdr
import com.soneso.stellar.sdk.xdr.TransactionMetaXdr
import com.soneso.stellar.sdk.xdr.XdrReader
import com.soneso.stellar.sdk.xdr.XdrWriter
import com.soneso.stellar.sdk.xdr.fromXdrBase64
import com.soneso.stellar.sdk.xdr.toXdrBase64
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes

/**
 * These tests build the transactions with Soroban operations themselves. The contract client only
 * deploys the events contract.
 */
class SorobanServerIntegrationTest {

    @Test
    fun testServerAndNetworkDescription() = sorobanTest(2.minutes) { server ->
        val health = server.getHealth()
        assertEquals("healthy", health.status)
        assertTrue(health.ledgerRetentionWindow!! > 0)
        assertTrue(health.latestLedger!! > health.oldestLedger!!)
        assertTrue(health.latestLedgerCloseTime!! > health.oldestLedgerCloseTime!!)

        val network = server.getNetwork()
        assertEquals("Test SDF Network ; September 2015", network.passphrase)
        assertEquals("https://friendbot.stellar.org/", network.friendbotUrl)

        val versionInfo = server.getVersionInfo()
        assertEquals(network.protocolVersion, versionInfo.protocolVersion)
        assertTrue(versionInfo.version.isNotEmpty())
        assertTrue(versionInfo.commitHash.isNotEmpty())
        assertTrue(versionInfo.buildTimestamp.isNotEmpty())
        assertTrue(versionInfo.captiveCoreVersion.isNotEmpty())

        val feeStats = server.getFeeStats()
        assertTrue(feeStats.latestLedger > 0)
        for (fees in listOf(feeStats.sorobanInclusionFee, feeStats.inclusionFee)) {
            // Percentiles ascend, and the most frequent fee is within their range.
            val ascending = with(fees) { listOf(min, p10, p20, p30, p40, p50, p60, p70, p80, p90, p95, p99, max) }
            assertEquals(ascending.sorted(), ascending)
            assertTrue(fees.mode in fees.min..fees.max)
            assertTrue(fees.transactionCount >= 0)
            assertTrue(fees.ledgerCount > 0)
        }

        val latestLedger = server.getLatestLedger()
        assertEquals(network.protocolVersion, latestLedger.protocolVersion)
        val headerBytes = Base64.decode(latestLedger.headerXdr!!)
        // The hash of a ledger is the SHA-256 of its header.
        assertEquals(Util.bytesToHex(Util.hash(headerBytes)), latestLedger.id)
        val header = LedgerHeaderXdr.decode(XdrReader(headerBytes))
        assertContentEquals(headerBytes, encoded(header))
        assertEquals(latestLedger.sequence, header.ledgerSeq.value.toLong())
        assertEquals(latestLedger.protocolVersion, header.ledgerVersion.value.toInt())
        assertEquals(latestLedger.closeTime, header.scpValue.closeTime.value.value.toLong())
        val metadataXdr = latestLedger.metadataXdr!!
        assertEquals(metadataXdr, LedgerCloseMetaXdr.fromXdrBase64(metadataXdr).toXdrBase64())
    }

    @Test
    fun testTransactionsPageByPage() = sorobanTest(2.minutes) { server ->
        // Ten ledgers of testnet hold far more than the four transactions of the pages.
        val startLedger = server.getLatestLedger().sequence - 10
        val firstPage = server.getTransactions(
            GetTransactionsRequest(startLedger, GetTransactionsRequest.Pagination(limit = 2))
        )
        val secondPage = server.getTransactions(
            GetTransactionsRequest(pagination = GetTransactionsRequest.Pagination(firstPage.cursor, limit = 2))
        )
        val together = server.getTransactions(
            GetTransactionsRequest(startLedger, GetTransactionsRequest.Pagination(limit = 4))
        )

        assertEquals(2, firstPage.transactions.size)
        assertEquals(4, together.transactions.size)
        assertTrue(together.latestLedger > together.oldestLedger)
        assertTrue(together.latestLedgerCloseTimestamp > together.oldestLedgerCloseTimestamp)
        fun places(transactions: List<GetTransactionsResponse.TransactionInfo>) =
            transactions.map { Triple(it.txHash, it.ledger, it.applicationOrder) }
        assertEquals(places(together.transactions), places(firstPage.transactions + secondPage.transactions))

        val unknown = server.getTransaction(Util.bytesToHex(secureRandomBytes(32)))
        assertEquals(GetTransactionStatus.NOT_FOUND, unknown.status)
    }

    @Test
    fun testLedgersPageByPage() = sorobanTest(3.minutes) { server ->
        val startLedger = server.getLatestLedger().sequence - 10
        // The two pages hold four ledgers, the page without a limit at least one more.
        awaitLedger(server, startLedger + 4)
        val firstPage = server.getLedgers(GetLedgersRequest(startLedger, GetLedgersRequest.Pagination(limit = 2)))
        val secondPage = server.getLedgers(
            GetLedgersRequest(pagination = GetLedgersRequest.Pagination(firstPage.cursor, limit = 2))
        )
        val paged = firstPage.ledgers + secondPage.ledgers
        assertEquals(2, firstPage.ledgers.size)
        assertEquals((startLedger..startLedger + 3).toList(), paged.map { it.sequence })

        for (ledger in paged) {
            val entry = ledger.parseHeaderXdr()
            assertEquals(ledger.headerXdr, entry.toXdrBase64())
            assertEquals(ledger.sequence, entry.header.ledgerSeq.value.toLong())
            assertEquals(ledger.ledgerCloseTime, entry.header.scpValue.closeTime.value.value.toLong())
            // The hash of a ledger is the SHA-256 of its header.
            assertEquals(Util.bytesToHex(Util.hash(encoded(entry.header))), ledger.hash)
            assertEquals(ledger.hash, Util.bytesToHex(entry.hash.value))

            val metadata = ledger.parseMetadataXdr()
            assertEquals(ledger.metadataXdr, metadata.toXdrBase64())
            assertEquals(ledger.headerXdr, assertIs<LedgerCloseMetaXdr.V2>(metadata).value.ledgerHeader.toXdrBase64())
        }
        // The header of a ledger holds the hash of the ledger before.
        assertEquals(
            paged.dropLast(1).map { it.hash },
            paged.drop(1).map { Util.bytesToHex(it.parseHeaderXdr().header.previousLedgerHash.value) }
        )

        // Without a limit the page goes on to the latest ledger of the server.
        val withoutLimit = server.getLedgers(GetLedgersRequest(startLedger))
        assertTrue(withoutLimit.ledgers.size > paged.size)
        assertEquals((startLedger..withoutLimit.latestLedger).toList(), withoutLimit.ledgers.map { it.sequence })
        assertEquals(paged.map { it.hash }, withoutLimit.ledgers.take(paged.size).map { it.hash })
        assertTrue(withoutLimit.latestLedger > withoutLimit.oldestLedger)
        assertTrue(withoutLimit.latestLedgerCloseTime > withoutLimit.oldestLedgerCloseTime)

        val inTheFuture = assertFailsWith<SorobanRpcException> {
            server.getLedgers(GetLedgersRequest(startLedger + 1_000_000))
        }
        // The JSON-RPC code of an invalid request.
        assertEquals(-32600, inTheFuture.errorCode)
    }

    @Test
    fun testContractLifeCycle() = sorobanAndHorizonTest(6.minutes) { server, horizon ->
        val source = fundedKeyPairs(1, server, horizon).single()
        val wasm = newContractWasm("soroban_hello_world_contract")
        val uploaded = simulateAndSend(server, InvokeHostFunctionOperation.uploadContractWasm(wasm), source)
        val wasmId = uploaded.getWasmId()!!
        assertEquals(Util.bytesToHex(Util.hash(wasm)), wasmId)

        val deployer = Address(source.getAccountId())
        val salt = secureRandomBytes(32)
        val creation = buildTransaction(
            server,
            InvokeHostFunctionOperation.createContract(wasmId, deployer, salt = salt),
            source
        )
        val creationSimulation = simulate(server, creation)
        assertEquals(
            listOf(SorobanCredentialsTypeXdr.SOROBAN_CREDENTIALS_SOURCE_ACCOUNT),
            creationSimulation.results!!.single().parseAuth()!!.map { it.credentials.discriminant }
        )
        val created = signAndSend(server, server.prepareTransaction(creation, creationSimulation), source)
        val contractId = created.getCreatedContractId()!!
        assertEquals(Address.deriveContractId(deployer, salt, Network.TESTNET), contractId)

        // The creation of a contract reads the code and writes the instance.
        val footprint = creationSimulation.parseTransactionData()!!.resources.footprint
        assertEquals(listOf(codeKey(wasmId).toXdrBase64()), footprint.readOnly.map { it.toXdrBase64() })
        assertEquals(listOf(instanceKey(contractId).toXdrBase64()), footprint.readWrite.map { it.toXdrBase64() })
        assertContractEntries(server, contractId, wasm, uploaded.ledger!!, created.ledger!!)

        assertContentEquals(wasm, server.loadContractCodeForWasmId(wasmId)!!.code)
        assertContentEquals(wasm, server.loadContractCodeForContractId(contractId)!!.code)
        val infos = listOf(
            server.loadContractInfoForWasmId(wasmId)!!,
            server.loadContractInfoForContractId(contractId)!!
        )
        // The values stand in the custom sections of soroban_hello_world_contract.wasm.
        for (info in infos) {
            assertEquals(23uL, info.envInterfaceVersion)
            assertEquals(1, info.specEntries.size)
            assertEquals(listOf("hello"), info.funcs.map { it.name.value })
            assertEquals(
                mapOf("rsver" to "1.89.0", "rssdkver" to "23.0.1#510d3feb724c2b01d7e7ab7652f03b9f8efc3f35"),
                info.metaEntries
            )
        }

        val friend = Scv.toString("friend")
        val invoked = simulateAndSend(
            server,
            InvokeHostFunctionOperation.invokeContractFunction(contractId, "hello", listOf(friend)),
            source
        )
        val greeting = Scv.toVec(listOf(Scv.toString("Hello"), friend))
        assertEquals(greeting, invoked.getResultValue())
        for (response in listOf(uploaded, created, invoked)) {
            assertEquals(response.resultXdr, response.parseResultXdr()!!.toXdrBase64())
            assertEquals(response.resultMetaXdr, response.parseResultMetaXdr()!!.toXdrBase64())
        }

        val listed = listedTransaction(server, invoked)
        assertEquals(TransactionStatus.SUCCESS, listed.status)
        assertEquals(invoked.ledger, listed.ledger)
        assertEquals(invoked.applicationOrder, listed.applicationOrder)
        assertEquals(invoked.envelopeXdr, listed.envelopeXdr)
        assertEquals(invoked.resultXdr, listed.resultXdr)
        val listedMeta = metaWithoutDiagnostics(listed.parseResultMetaXdr())
        assertEquals(metaWithoutDiagnostics(invoked.parseResultMetaXdr()!!).toXdrBase64(), listedMeta.toXdrBase64())
        assertEquals(greeting, listedMeta.value.sorobanMeta!!.returnValue)
        val diagnosticEvents = listed.diagnosticEventsXdr!!
        assertTrue(diagnosticEvents.isNotEmpty())
        assertEquals(diagnosticEvents, listed.parseDiagnosticEventsXdr()!!.map { it.toXdrBase64() })

        val uploadRecord = horizonOperation<InvokeHostFunctionOperationResponse>(horizon, uploaded)
        assertEquals("HostFunctionTypeHostFunctionTypeUploadContractWasm", uploadRecord.function)
        val creationRecord = horizonOperation<InvokeHostFunctionOperationResponse>(horizon, created)
        assertEquals("HostFunctionTypeHostFunctionTypeCreateContract", creationRecord.function)
        val invocationRecord = horizonOperation<InvokeHostFunctionOperationResponse>(horizon, invoked)
        assertEquals("HostFunctionTypeHostFunctionTypeInvokeContract", invocationRecord.function)
        assertEquals(
            listOf(
                "Address" to Address(contractId).toSCVal().toXdrBase64(),
                "Sym" to Scv.toSymbol("hello").toXdrBase64(),
                "Str" to friend.toXdrBase64()
            ),
            invocationRecord.parameters!!.map { it.type to it.value }
        )
    }

    @Test
    fun testContractWithConstructor() = sorobanTest(5.minutes) { server ->
        val source = fundedKeyPairs(1, rpc = server).single()
        val uploaded = simulateAndSend(
            server,
            InvokeHostFunctionOperation.uploadContractWasm(contractWasm("soroban_token_contract")),
            source
        )
        val admin = Address(source.getAccountId())
        val constructorArgs = listOf(
            admin.toSCVal(),
            Scv.toUint32(8u),
            Scv.toString("Test Token"),
            Scv.toString("TTK")
        )
        val created = simulateAndSend(
            server,
            InvokeHostFunctionOperation.createContract(uploaded.getWasmId()!!, admin, constructorArgs),
            source
        )

        val contractId = created.getCreatedContractId()!!
        suspend fun read(functionName: String): SCValXdr? {
            val call = InvokeHostFunctionOperation.invokeContractFunction(contractId, functionName, emptyList())
            return simulate(server, buildTransaction(server, call, source)).results!!.single().parseXdr()
        }
        assertEquals(Scv.toUint32(8u), read("decimals"))
        assertEquals(Scv.toString("Test Token"), read("name"))
        assertEquals(Scv.toString("TTK"), read("symbol"))
    }

    @Test
    fun testExtendLifetimeOfCodeAndInstance() = sorobanAndHorizonTest(6.minutes) { server, horizon ->
        val source = fundedKeyPairs(1, server, horizon).single()
        val uploaded = uploadNewCode(server, source)
        val wasmId = uploaded.getWasmId()!!
        val created = simulateAndSend(
            server,
            InvokeHostFunctionOperation.createContract(wasmId, Address(source.getAccountId())),
            source
        )
        val keys = listOf(codeKey(wasmId), instanceKey(created.getCreatedContractId()!!))
        val before = ledgerEntries(server, keys, asOf = created.ledger!!)

        // The network leaves an entry as it is that already lives longer than the target.
        val longestLifetime = before.entries!!.maxOf { it.liveUntilLedger!! } - before.latestLedger
        val extendTo = longestLifetime + 10_000
        val transaction = buildTransaction(
            server,
            ExtendFootprintTTLOperation(extendTo.toInt()),
            source,
            SorobanDataBuilder().setReadOnly(keys).build()
        )
        val extended = signAndSend(
            server,
            server.prepareTransaction(transaction, simulate(server, transaction)),
            source
        )

        // The new lifetime counts from the ledger that holds the transaction.
        val liveUntil = extended.ledger!! + extendTo
        val after = ledgerEntries(server, keys, asOf = extended.ledger)
        assertEquals(listOf<Long?>(liveUntil, liveUntil), after.entries!!.map { it.liveUntilLedger })
        assertEquals(extendTo, horizonOperation<ExtendFootprintTTLOperationResponse>(horizon, extended).extendTo)
    }

    /** The shortest lifetime of a persistent entry is several days, so a test run has no archived entry. */
    @Test
    fun testRestoreLeavesLifetimeOfLiveEntry() = sorobanAndHorizonTest(6.minutes) { server, horizon ->
        val source = fundedKeyPairs(1, server, horizon).single()
        val uploaded = uploadNewCode(server, source)
        val keys = listOf(codeKey(uploaded.getWasmId()!!))
        val before = ledgerEntries(server, keys, asOf = uploaded.ledger!!)
        val liveUntil = before.entries!!.single().liveUntilLedger!!
        assertTrue(liveUntil > before.latestLedger)

        val transaction = buildTransaction(
            server,
            RestoreFootprintOperation(),
            source,
            SorobanDataBuilder().setReadWrite(keys).build()
        )
        val simulation = simulate(server, transaction)
        // The simulation keeps only archived entries in the footprint.
        val footprint = simulation.parseTransactionData()!!.resources.footprint
        assertEquals(emptyList(), footprint.readOnly + footprint.readWrite)
        val restored = signAndSend(server, server.prepareTransaction(transaction, simulation), source)

        val after = ledgerEntries(server, keys, asOf = restored.ledger!!)
        assertEquals(liveUntil, after.entries!!.single().liveUntilLedger)
        assertEquals(
            "restore_footprint",
            horizonOperation<RestoreFootprintOperationResponse>(horizon, restored).type
        )
    }

    @Test
    fun testEvents() = sorobanTest(6.minutes) { server ->
        val source = fundedKeyPairs(1, rpc = server).single()
        val client = deployContract(server, "soroban_events_contract", source)
        client.close()
        val contractId = client.contractId
        val increment = InvokeHostFunctionOperation.invokeContractFunction(contractId, "increment", emptyList())
        val counterTopic = Scv.toSymbol("COUNTER")
        val incrementTopic = Scv.toSymbol("increment")

        val transaction = buildTransaction(server, increment, source)
        val simulation = simulate(server, transaction)
        val simulatedEvent = simulation.parseEvents()!!
            .map { it.event }
            .single { it.type == ContractEventTypeXdr.CONTRACT }
        val expectedEvent = ContractEventV0Xdr(listOf(counterTopic, incrementTopic), Scv.toUint32(1u))
        assertEquals(expectedEvent, bodyOf(simulatedEvent))

        val first = signAndSend(server, server.prepareTransaction(transaction, simulation), source)
        val second = simulateAndSend(server, increment, source)
        assertTransactionEvents(first, source, expectedEvent)

        val startLedger = first.ledger!!
        val secondLedger = second.ledger!!
        suspend fun read(
            vararg topics: List<String>,
            endLedger: Long? = null,
            pagination: GetEventsRequest.Pagination? = null
        ) = server.getEvents(
            GetEventsRequest(
                // The network refuses a request that has both a cursor and a ledger.
                startLedger = startLedger.takeIf { pagination?.cursor == null },
                endLedger = endLedger,
                filters = listOf(
                    GetEventsRequest.EventFilter(
                        type = GetEventsRequest.EventFilterType.CONTRACT,
                        contractIds = listOf(contractId),
                        topics = topics.toList().ifEmpty { null }
                    )
                ),
                pagination = pagination
            )
        )

        fun assertCounterEvents(page: GetEventsResponse, vararg invocations: Pair<GetTransactionResponse, UInt>) {
            assertEquals(invocations.map { it.first.txHash }, page.events.map { it.transactionHash })
            for ((event, expected) in page.events.zip(invocations)) {
                val (invocation, counter) = expected
                assertEquals(invocation.ledger, event.ledger)
                assertEquals(EventFilterType.CONTRACT, event.type)
                assertEquals(contractId, event.contractId)
                assertEquals(listOf(counterTopic, incrementTopic), event.parseTopic())
                assertEquals(Scv.toUint32(counter), event.parseValue())
            }
        }

        // Without a topic filter all events of the contract match.
        assertCounterEvents(read(), first to 1u, second to 2u)
        val anyIncrement = listOf("*", incrementTopic.toXdrBase64())
        // The end ledger is exclusive.
        assertCounterEvents(read(anyIncrement, endLedger = secondLedger), first to 1u)
        val firstPage = read(
            anyIncrement,
            endLedger = secondLedger + 1,
            pagination = GetEventsRequest.Pagination(limit = 1)
        )
        assertCounterEvents(firstPage, first to 1u)
        assertTrue(firstPage.oldestLedger!! <= startLedger)
        assertTrue(firstPage.latestLedger >= secondLedger)
        assertTrue(firstPage.latestLedgerCloseTime!! > firstPage.oldestLedgerCloseTime!!)
        val secondPage = read(anyIncrement, pagination = GetEventsRequest.Pagination(firstPage.cursor, limit = 1))
        assertCounterEvents(secondPage, second to 2u)

        // A filter without the trailing wildcard matches only events with the same number of topics.
        val anyCounter = listOf(counterTopic.toXdrBase64(), "**")
        val other = listOf(Scv.toSymbol("OTHER").toXdrBase64(), "**")
        assertCounterEvents(read(anyCounter), first to 1u, second to 2u)
        assertCounterEvents(read(listOf(counterTopic.toXdrBase64())))
        assertCounterEvents(read(other, anyCounter), first to 1u, second to 2u)
        assertCounterEvents(read(other))
    }

    /** Checks the events of a transaction of [source] whose only contract event is [contractEvent]. */
    private fun assertTransactionEvents(
        response: GetTransactionResponse,
        source: KeyPair,
        contractEvent: ContractEventV0Xdr
    ) {
        val diagnosticEvents = response.diagnosticEventsXdr!!
        assertTrue(diagnosticEvents.isNotEmpty())
        assertEquals(diagnosticEvents, response.parseDiagnosticEventsXdr()!!.map { it.toXdrBase64() })

        val events = response.events!!
        val operationEvents = events.parseContractEventsXdr()!!.single()
        assertEquals(events.contractEventsXdr!!.single(), operationEvents.map { it.toXdrBase64() })
        assertEquals(listOf(contractEvent), operationEvents.map(::bodyOf))

        // The network reports the fee and the refund as events, and a refund is a negative fee.
        val transactionEvents = events.parseTransactionEventsXdr()!!
        assertEquals(events.transactionEventsXdr, transactionEvents.map { it.toXdrBase64() })
        val feeEvents = transactionEvents.map { bodyOf(it.event) }
        val feeTopics = listOf(Scv.toSymbol("fee"), Address(source.getAccountId()).toSCVal()).map { it.toXdrBase64() }
        for (event in feeEvents) {
            assertEquals(feeTopics, event.topics.map { it.toXdrBase64() })
        }
        assertEquals(
            BigInteger.fromLong(response.parseResultXdr()!!.feeCharged.value),
            feeEvents.map { Scv.fromInt128(it.data) }.reduce(BigInteger::add)
        )
    }

    private fun bodyOf(event: ContractEventXdr): ContractEventV0Xdr = (event.body as ContractEventBodyXdr.V0).value

    /**
     * Uploads code the network does not have. The network limits how far a lifetime can grow, so code
     * that other runs share could already be at the limit.
     */
    private suspend fun uploadNewCode(server: SorobanServer, source: KeyPair): GetTransactionResponse {
        val wasm = newContractWasm("soroban_hello_world_contract")
        return simulateAndSend(server, InvokeHostFunctionOperation.uploadContractWasm(wasm), source)
    }

    private fun codeKey(wasmId: String): LedgerKeyXdr =
        LedgerKeyXdr.ContractCode(LedgerKeyContractCodeXdr(HashXdr(Util.hexToBytes(wasmId))))

    private fun instanceKey(contractId: String): LedgerKeyXdr = LedgerKeyXdr.ContractData(
        LedgerKeyContractDataXdr(
            Address(contractId).toSCAddress(),
            Scv.toLedgerKeyContractInstance(),
            ContractDataDurabilityXdr.PERSISTENT
        )
    )

    /** Checks the code entry and the instance entry of a contract that was not called yet. */
    private suspend fun assertContractEntries(
        server: SorobanServer,
        contractId: String,
        wasm: ByteArray,
        uploadLedger: Long,
        creationLedger: Long
    ) {
        val wasmHash = Util.hash(wasm)
        val keys = listOf(codeKey(Util.bytesToHex(wasmHash)), instanceKey(contractId))
        val (code, instance) = ledgerEntries(server, keys, asOf = creationLedger).entries!!

        assertEquals(keys.map { it.toXdrBase64() }, listOf(code.key, instance.key))
        assertEquals(uploadLedger, code.lastModifiedLedger)
        assertContentEquals(wasm, assertIs<LedgerEntryDataXdr.ContractCode>(code.parseXdr()).value.code)

        assertEquals(creationLedger, instance.lastModifiedLedger)
        val instanceData = assertIs<LedgerEntryDataXdr.ContractData>(instance.parseXdr()).value
        val executable = assertIs<SCValXdr.Instance>(instanceData.`val`).value.executable
        assertContentEquals(wasmHash, assertIs<ContractExecutableXdr.WasmHash>(executable).value.value)
        assertEquals(
            instance,
            server.getContractData(
                contractId,
                Scv.toLedgerKeyContractInstance(),
                SorobanServer.Durability.PERSISTENT
            )
        )
    }

    /**
     * Finds a transaction in the pages of `getTransactions` that start at its ledger. A page holds at
     * most 200 transactions, and a ledger can hold more.
     */
    private suspend fun listedTransaction(
        server: SorobanServer,
        response: GetTransactionResponse
    ): GetTransactionsResponse.TransactionInfo {
        val pageSize = 200L
        val ledger = response.ledger!!
        var request = GetTransactionsRequest(ledger, GetTransactionsRequest.Pagination(limit = pageSize))
        while (true) {
            val page = server.getTransactions(request)
            page.transactions.firstOrNull { it.txHash == response.txHash }?.let { return it }
            // A page that is not full or whose last transaction is in a later ledger holds the end of
            // this ledger.
            if (page.transactions.size < pageSize || page.transactions.last().ledger != ledger) {
                fail("getTransactions does not list the transaction in ledger $ledger")
            }
            request = GetTransactionsRequest(
                pagination = GetTransactionsRequest.Pagination(page.cursor, limit = pageSize)
            )
        }
    }

    /**
     * The transaction meta without its diagnostic events. They hold the execution time that each node
     * measures itself, so they differ between RPC instances.
     */
    private fun metaWithoutDiagnostics(meta: TransactionMetaXdr): TransactionMetaXdr.V4 =
        TransactionMetaXdr.V4(assertIs<TransactionMetaXdr.V4>(meta).value.copy(diagnosticEvents = emptyList()))

    /**
     * The only operation of a transaction as Horizon shows it, after a check of the envelope that
     * Horizon holds.
     */
    private suspend inline fun <reified T : OperationResponse> horizonOperation(
        horizon: HorizonServer,
        response: GetTransactionResponse
    ): T {
        val hash = response.txHash!!
        val transaction = readIngested { horizon.transactions().transaction(hash) }
        assertEquals(1, transaction.operationCount)
        assertEquals(response.envelopeXdr, transaction.envelopeXdr)
        return assertIs<T>(horizon.operations().forTransaction(hash).execute().records.single())
    }

    private fun encoded(header: LedgerHeaderXdr): ByteArray = XdrWriter().also { header.encode(it) }.toByteArray()
}
