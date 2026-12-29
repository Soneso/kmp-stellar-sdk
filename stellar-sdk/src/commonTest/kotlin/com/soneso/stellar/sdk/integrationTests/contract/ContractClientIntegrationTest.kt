package com.soneso.stellar.sdk.integrationTests.contract

import com.ionspin.kotlin.bignum.integer.BigInteger
import com.soneso.stellar.sdk.AbstractTransaction
import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.Auth
import com.soneso.stellar.sdk.InvokeHostFunctionOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Transaction
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.contract.AssembledTransaction
import com.soneso.stellar.sdk.contract.ClientOptions
import com.soneso.stellar.sdk.contract.ContractClient
import com.soneso.stellar.sdk.contract.exception.NeedsMoreSignaturesException
import com.soneso.stellar.sdk.contract.exception.NoSignatureNeededException
import com.soneso.stellar.sdk.contract.exception.SimulationFailedException
import com.soneso.stellar.sdk.currentTimeMillis
import com.soneso.stellar.sdk.integrationTests.TESTNET_RPC_URL
import com.soneso.stellar.sdk.integrationTests.accountState
import com.soneso.stellar.sdk.integrationTests.assertSignature
import com.soneso.stellar.sdk.integrationTests.awaitLedgerOf
import com.soneso.stellar.sdk.integrationTests.awaitTransactions
import com.soneso.stellar.sdk.integrationTests.closedWith
import com.soneso.stellar.sdk.integrationTests.deployContract
import com.soneso.stellar.sdk.integrationTests.deployToken
import com.soneso.stellar.sdk.integrationTests.fundedKeyPairs
import com.soneso.stellar.sdk.integrationTests.liveTest
import com.soneso.stellar.sdk.integrationTests.newContractWasm
import com.soneso.stellar.sdk.integrationTests.sharedContract
import com.soneso.stellar.sdk.integrationTests.sorobanTest
import com.soneso.stellar.sdk.rpc.responses.GetTransactionStatus
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.secureRandomBytes
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizationEntryXdr
import com.soneso.stellar.sdk.xdr.SorobanCredentialsXdr
import com.soneso.stellar.sdk.xdr.fromXdrBase64
import com.soneso.stellar.sdk.xdr.toXdrBase64
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** The hello contract has no state, so the tests that only call it share one instance. */
private val helloContract = sharedContract("soroban_hello_world_contract")

class ContractClientIntegrationTest {

    @Test
    fun testInstallAndDeploy() = sorobanTest(7.minutes) { server ->
        val source = fundedKeyPairs(1, rpc = server).single()
        val sourceId = source.getAccountId()
        val wasm = newContractWasm("soroban_token_contract")
        val wasmId = Util.bytesToHex(Util.hash(wasm))
        val start = accountState(server, source)

        // The SDK sends a transaction each time, also for code the network has.
        var state = start
        repeat(2) {
            assertEquals(wasmId, ContractClient.install(wasm, sourceId, source, Network.TESTNET, TESTNET_RPC_URL))
            state = awaitTransactions(server, source, state)
        }
        assertEquals(2, state.sequenceNumber - start.sequenceNumber)

        val salt = secureRandomBytes(32)
        val first = ContractClient.deployFromWasmId(
            wasmId = wasmId,
            constructorArgs = listOf(
                Address(sourceId).toSCVal(),
                Scv.toUint32(8u),
                Scv.toString("First"),
                Scv.toString("ONE")
            ),
            source = sourceId,
            signer = source,
            network = Network.TESTNET,
            rpcUrl = TESTNET_RPC_URL,
            salt = salt
        ).closedWith(this, ContractClient::close)
        state = awaitTransactions(server, source, state)
        assertEquals(3, state.sequenceNumber - start.sequenceNumber)
        assertEquals(Address.deriveContractId(Address(sourceId), salt, Network.TESTNET), first.contractId)

        val second = ContractClient.deploy(
            wasmBytes = wasm,
            constructorArgs = mapOf("admin" to sourceId, "decimal" to 8, "name" to "Second", "symbol" to "TWO"),
            source = sourceId,
            signer = source,
            network = Network.TESTNET,
            rpcUrl = TESTNET_RPC_URL
        ).closedWith(this, ContractClient::close)
        // One transaction installs the code and one deploys the contract.
        state = awaitTransactions(server, source, state, count = 2)
        assertEquals(5, state.sequenceNumber - start.sequenceNumber)

        // The two instances of one code have an ID and a state of their own.
        assertNotEquals(first.contractId, second.contractId)
        suspend fun name(token: ContractClient): SCValXdr = token.invoke("name", emptyList(), sourceId, signer = null)
        assertEquals(Scv.toString("First"), name(first))
        assertEquals(Scv.toString("Second"), name(second))
        for (token in listOf(first, second)) {
            assertEquals(wasmId, Util.bytesToHex(server.loadContractCodeForContractId(token.contractId)!!.hash.value))
        }
    }

    @Test
    fun testCallsThroughSpec() = liveTest(4.minutes) {
        val hello = helloContract.await()
        val source = hello.deployer.getAccountId()
        val client = openClient(hello.contractId).closedWith(this, ContractClient::close)
        assertEquals(setOf("hello"), client.getMethodNames())
        val function = client.getContractSpec()!!.getFunc("hello")!!
        assertEquals(listOf("to"), function.inputs.map { it.name })

        val positional = client.invoke<SCValXdr>("hello", listOf(Scv.toString("John")), source, signer = null)
        assertEquals(greeting("John"), positional)
        assertEquals(listOf("Hello", "John"), client.funcResToNative("hello", positional))

        val named = client.invoke<SCValXdr>("hello", mapOf("to" to "Maria"), source, signer = null)
        assertEquals(greeting("Maria"), named)
        assertEquals(listOf("Hello", "Maria"), client.funcResToNative("hello", named.toXdrBase64()))
    }

    @Test
    fun testAuthorizationForAnotherUser() = sorobanTest(6.minutes) { server ->
        val (source, user) = fundedKeyPairs(2, rpc = server)
        val client = deployContract(server, "soroban_auth_contract", source)
            .closedWith(this, ContractClient::close)
        val start = accountState(server, source)
        suspend fun buildIncrement(of: KeyPair, value: Int) = client.buildInvoke(
            functionName = "increment",
            arguments = mapOf("user" to of.getAccountId(), "value" to value),
            source = source.getAccountId(),
            signer = source,
            parseResultXdrFn = Scv::fromUint32
        )

        // The signature of the source account on the transaction covers its own authorization.
        val ownCall = buildIncrement(of = source, value = 3)
        assertEquals(emptySet(), ownCall.needsNonInvokerSigningBy())
        assertEquals(3u, ownCall.signAndSubmit())
        val ownCallLedger = awaitLedgerOf(server, ownCall).ledger!!
        val afterOwnCall = accountState(server, source, asOf = ownCallLedger)
        assertEquals(1, afterOwnCall.sequenceNumber - start.sequenceNumber)

        val userCall = buildIncrement(of = user, value = 4)
        assertEquals(setOf(user.getAccountId()), userCall.needsNonInvokerSigningBy())
        val refusal = assertFailsWith<NeedsMoreSignaturesException> { userCall.signAndSubmit() }
        assertContains(refusal.message!!, user.getAccountId())
        assertEquals(
            afterOwnCall.sequenceNumber,
            accountState(server, source, asOf = ownCallLedger).sequenceNumber
        )

        userCall.signAuthEntries(user)
        assertEquals(emptySet(), userCall.needsNonInvokerSigningBy())
        val entry = authorizationEntries(userCall).single()
        val credentials = assertIs<SorobanCredentialsXdr.AddressV2>(entry.credentials).value
        assertSignature(credentials.signature, user, entry)
        assertEquals(4u, userCall.signAndSubmit())
        val userCallLedger = awaitLedgerOf(server, userCall).ledger!!
        // By default a signature expires 100 ledgers after the latest one, which lay between the calls.
        assertTrue(
            credentials.signatureExpirationLedger.value.toLong() in ownCallLedger + 100..userCallLedger + 99
        )

        // The user signs elsewhere: the entry travels to the signer and back as base64 XDR.
        val remoteCall = buildIncrement(of = user, value = 5)
        remoteCall.signAuthEntries(KeyPair.fromAccountId(user.getAccountId())) { unsigned, network ->
            val received = SorobanAuthorizationEntryXdr.fromXdrBase64(unsigned.toXdrBase64())
            val expiration = assertIs<SorobanCredentialsXdr.AddressV2>(received.credentials)
                .value.signatureExpirationLedger.value.toLong()
            val signed = Auth.authorizeEntry(received, user, expiration, network)
            SorobanAuthorizationEntryXdr.fromXdrBase64(signed.toXdrBase64())
        }
        assertEquals(emptySet(), remoteCall.needsNonInvokerSigningBy())
        // The contract keeps one counter per user and adds each value to it.
        assertEquals(9u, remoteCall.signAndSubmit())
        val end = accountState(server, source, asOf = awaitLedgerOf(server, remoteCall).ledger!!)
        assertEquals(3, end.sequenceNumber - start.sequenceNumber)
    }

    @Test
    fun testAtomicSwap() = sorobanTest(9.minutes) { server ->
        val (source, alice, bob) = fundedKeyPairs(3, rpc = server)
        val sourceId = source.getAccountId()
        val swap = deployContract(server, "soroban_atomic_swap_contract", source)
            .closedWith(this, ContractClient::close)
        val tokenA = deployToken(server, "TokenA", admin = source).closedWith(this, ContractClient::close)
        val tokenB = deployToken(server, "TokenB", admin = source).closedWith(this, ContractClient::close)

        for ((token, holder) in listOf(tokenA to alice, tokenB to bob)) {
            val mint = token.buildInvoke<SCValXdr>(
                functionName = "mint",
                arguments = mapOf("to" to holder.getAccountId(), "amount" to 10_000_000_000_000L),
                source = sourceId,
                signer = source
            )
            mint.signAndSubmit()
            awaitLedgerOf(server, mint)
        }

        val transaction = swap.buildInvoke<SCValXdr>(
            functionName = "swap",
            arguments = mapOf(
                "a" to alice.getAccountId(),
                "b" to bob.getAccountId(),
                "token_a" to tokenA.contractId,
                "token_b" to tokenB.contractId,
                "amount_a" to 1000,
                "min_b_for_a" to 4500,
                "amount_b" to 5000,
                "min_a_for_b" to 950
            ),
            source = sourceId,
            signer = source
        )
        assertEquals(
            setOf(alice.getAccountId(), bob.getAccountId()),
            transaction.needsNonInvokerSigningBy()
        )
        val expirationLedger = server.getLatestLedger().sequence + 100
        for (signer in listOf(alice, bob)) {
            transaction.signAuthEntries(signer, expirationLedger)
        }
        assertEquals(
            listOf(expirationLedger, expirationLedger),
            authorizationEntries(transaction).map {
                assertIs<SorobanCredentialsXdr.AddressV2>(it.credentials)
                    .value.signatureExpirationLedger.value.toLong()
            }
        )
        assertEquals(Scv.toVoid(), transaction.signAndSubmit())
        awaitLedgerOf(server, transaction)

        suspend fun balance(token: ContractClient, holder: KeyPair): BigInteger = token.invoke(
            functionName = "balance",
            arguments = mapOf("id" to holder.getAccountId()),
            source = sourceId,
            signer = null,
            parseResultXdrFn = Scv::fromInt128
        )
        // The contract transfers the minimum amounts: 950 of token A and 4500 of token B.
        assertEquals(BigInteger.fromLong(9_999_999_999_050), balance(tokenA, alice))
        assertEquals(BigInteger.fromLong(4500), balance(tokenB, alice))
        assertEquals(BigInteger.fromLong(950), balance(tokenA, bob))
        assertEquals(BigInteger.fromLong(9_999_999_995_500), balance(tokenB, bob))
    }

    @Test
    fun testFeeAndTimeLimitSetBeforeSimulation() = sorobanTest(5.minutes) { server ->
        val source = fundedKeyPairs(1, rpc = server).single()
        val client = deployContract(server, "soroban_auth_contract", source)
            .closedWith(this, ContractClient::close)
        val baseFee = 2500
        val transaction = client.buildInvoke(
            functionName = "increment",
            arguments = mapOf("user" to source.getAccountId(), "value" to 6),
            source = source.getAccountId(),
            signer = source,
            parseResultXdrFn = Scv::fromUint32,
            options = ClientOptions(
                sourceAccountKeyPair = source,
                contractId = client.contractId,
                network = Network.TESTNET,
                rpcUrl = TESTNET_RPC_URL,
                baseFee = baseFee,
                transactionTimeout = 300,
                simulate = false
            )
        )
        assertNull(transaction.builtTransaction)
        assertNull(transaction.simulation)

        val timeout = 120L
        transaction.raw!!.setTimeout(timeout)
        val secondsBefore = currentTimeMillis() / 1000
        transaction.simulate()
        val secondsAfter = currentTimeMillis() / 1000
        assertEquals(6u, transaction.signAndSubmit())

        val envelope = transaction.getTransactionResponse!!.envelopeXdr!!
        val stored = AbstractTransaction.fromEnvelopeXdr(envelope, Network.TESTNET) as Transaction
        assertEquals(baseFee + transaction.simulation!!.minResourceFee!!, stored.fee)
        assertTrue(stored.getTimeBounds()!!.maxTime in secondsBefore + timeout..secondsAfter + timeout)
    }

    @Test
    fun testReadCallIsSentOnlyByForce() = sorobanTest(5.minutes) { server ->
        val hello = helloContract.await()
        val source = fundedKeyPairs(1, rpc = server).single()
        val client = openClient(hello.contractId).closedWith(this, ContractClient::close)
        val start = accountState(server, source)

        val transaction = client.buildInvoke<SCValXdr>(
            functionName = "hello",
            arguments = mapOf("to" to "Maria"),
            source = source.getAccountId(),
            signer = source
        )
        assertTrue(transaction.isReadCall())
        assertEquals(greeting("Maria"), transaction.result())
        val refusal = assertFailsWith<NoSignatureNeededException> { transaction.signAndSubmit() }
        assertSame(transaction, refusal.assembledTransaction)
        assertNull(transaction.sendTransactionResponse)
        assertEquals(start.sequenceNumber, accountState(server, source).sequenceNumber)

        assertEquals(greeting("Maria"), transaction.signAndSubmit(force = true))
        val response = awaitLedgerOf(server, transaction)
        assertEquals(GetTransactionStatus.SUCCESS, response.status)
        assertEquals(greeting("Maria"), response.getResultValue())
        val end = accountState(server, source, asOf = response.ledger!!)
        assertEquals(1, end.sequenceNumber - start.sequenceNumber)
    }

    @Test
    fun testContractErrorIsReportedWithItsCode() = sorobanTest(5.minutes) { server ->
        val source = fundedKeyPairs(1, rpc = server).single()
        val client = deployContract(server, "soroban_bindings_spec_test_contract", source)
            .closedWith(this, ContractClient::close)
        suspend fun failOnEven(number: UInt): UInt = client.invoke(
            functionName = "u32_fail_on_even",
            parameters = listOf(Scv.toUint32(number)),
            source = source.getAccountId(),
            signer = source,
            parseResultXdrFn = Scv::fromUint32
        )

        val numberMustBeOdd = 1u
        val failure = assertFailsWith<SimulationFailedException> { failOnEven(2u) }
        assertEquals(numberMustBeOdd, assertNotNull(failure.reportedContractError).code)
        assertEquals(3u, failOnEven(3u))
    }

    /** A client that reads the specification from the deployed contract. */
    private suspend fun openClient(contractId: String): ContractClient =
        ContractClient.forContract(contractId, TESTNET_RPC_URL, Network.TESTNET)

    private fun greeting(name: String): SCValXdr = Scv.toVec(listOf(Scv.toString("Hello"), Scv.toString(name)))

    private fun authorizationEntries(transaction: AssembledTransaction<*>): List<SorobanAuthorizationEntryXdr> =
        (transaction.builtTransaction!!.operations.single() as InvokeHostFunctionOperation).auth
}
