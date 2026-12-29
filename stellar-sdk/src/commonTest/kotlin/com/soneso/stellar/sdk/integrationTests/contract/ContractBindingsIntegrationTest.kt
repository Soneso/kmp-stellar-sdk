package com.soneso.stellar.sdk.integrationTests.contract

import com.ionspin.kotlin.bignum.integer.BigInteger
import com.soneso.stellar.sdk.AbstractTransaction
import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.InvokeHostFunctionOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.MuxedAccount
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Transaction
import com.soneso.stellar.sdk.contract.ContractClient
import com.soneso.stellar.sdk.contract.bindings.AtomicSwapContract
import com.soneso.stellar.sdk.contract.bindings.AuthContract
import com.soneso.stellar.sdk.contract.bindings.BindingsSpecTestContract
import com.soneso.stellar.sdk.contract.bindings.BindingsSpecTestContractComplexEnum
import com.soneso.stellar.sdk.contract.bindings.BindingsSpecTestContractRoyalCard
import com.soneso.stellar.sdk.contract.bindings.BindingsSpecTestContractSimpleEnum
import com.soneso.stellar.sdk.contract.bindings.BindingsSpecTestContractSimpleStruct
import com.soneso.stellar.sdk.contract.bindings.BindingsSpecTestContractTupleStruct
import com.soneso.stellar.sdk.contract.bindings.OptionShapesContract
import com.soneso.stellar.sdk.contract.bindings.OptionShapesContractMaybeStruct
import com.soneso.stellar.sdk.contract.bindings.OptionShapesContractOptUnion
import com.soneso.stellar.sdk.contract.bindings.TokenContract
import com.soneso.stellar.sdk.contract.exception.SimulationFailedException
import com.soneso.stellar.sdk.integrationTests.TESTNET_RPC_URL
import com.soneso.stellar.sdk.integrationTests.accountState
import com.soneso.stellar.sdk.integrationTests.awaitLedgerOf
import com.soneso.stellar.sdk.integrationTests.awaitTransactions
import com.soneso.stellar.sdk.integrationTests.closedWith
import com.soneso.stellar.sdk.integrationTests.deployContract
import com.soneso.stellar.sdk.integrationTests.deployToken
import com.soneso.stellar.sdk.integrationTests.fundedKeyPairs
import com.soneso.stellar.sdk.integrationTests.liveTest
import com.soneso.stellar.sdk.integrationTests.sharedContract
import com.soneso.stellar.sdk.integrationTests.sorobanTest
import com.soneso.stellar.sdk.rpc.responses.ReportedContractError
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.xdr.HostFunctionXdr
import com.soneso.stellar.sdk.xdr.SCStringXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes

/** The contract has no state, so the tests that call it share one instance. */
private val specContract = sharedContract("soroban_bindings_spec_test_contract")

class ContractBindingsIntegrationTest {

    @Test
    fun testAuthContract() = sorobanTest(5.minutes) { server ->
        val (source, user) = fundedKeyPairs(2, rpc = server)
        val sourceId = source.getAccountId()
        val deployed = deployContract(server, "soroban_auth_contract", source)
            .closedWith(this, ContractClient::close)
        val contract = AuthContract.forContract(deployed.contractId, TESTNET_RPC_URL, Network.TESTNET)
            .closedWith(this) { it.client.close() }

        val start = accountState(server, source)
        assertEquals(10u, contract.increment(Address(sourceId), 10u, sourceId, source))
        val afterFirst = awaitTransactions(server, source, start)
        // The contract adds each value to the counter of the user.
        assertEquals(15u, contract.increment(Address(sourceId), 5u, sourceId, source))
        awaitTransactions(server, source, afterFirst)

        val userCall = contract.buildIncrementTx(Address(user.getAccountId()), 7u, sourceId, source)
        assertEquals(setOf(user.getAccountId()), userCall.needsNonInvokerSigningBy())
        userCall.signAuthEntries(user)
        assertEquals(7u, userCall.signAndSubmit())
    }

    @Test
    fun testAtomicSwap() = sorobanTest(9.minutes) { server ->
        val (source, alice, bob) = fundedKeyPairs(3, rpc = server)
        val sourceId = source.getAccountId()
        val aliceAddress = Address(alice.getAccountId())
        val bobAddress = Address(bob.getAccountId())
        val deployedSwap = deployContract(server, "soroban_atomic_swap_contract", source)
            .closedWith(this, ContractClient::close)
        val swapContract = AtomicSwapContract.forContract(deployedSwap.contractId, TESTNET_RPC_URL, Network.TESTNET)
            .closedWith(this) { it.client.close() }
        val (tokenA, tokenB) = listOf("TokenA", "TokenB").map { name ->
            val deployed = deployToken(server, name, admin = source).closedWith(this, ContractClient::close)
            TokenContract.forContract(deployed.contractId, TESTNET_RPC_URL, Network.TESTNET)
                .closedWith(this) { it.client.close() }
        }
        assertEquals("TokenA", tokenA.name(sourceId, signer = null))
        assertEquals("TokenB", tokenB.symbol(sourceId, signer = null))
        assertEquals(8u, tokenA.decimals(sourceId, signer = null))

        val mintedAmount = BigInteger.fromLong(10_000_000_000_000)
        for ((token, holder) in listOf(tokenA to aliceAddress, tokenB to bobAddress)) {
            val mint = token.buildMintTx(holder, mintedAmount, sourceId, source)
            mint.signAndSubmit()
            awaitLedgerOf(server, mint)
            assertEquals(mintedAmount, token.balance(holder, sourceId, signer = null))
        }

        val allowance = BigInteger.fromLong(250)
        val approvalExpiration = server.getLatestLedger().sequence.toUInt() + 100u
        val approval =
            tokenA.buildApproveTx(aliceAddress, bobAddress, allowance, approvalExpiration, sourceId, source)
        approval.signAuthEntries(alice)
        approval.signAndSubmit()
        awaitLedgerOf(server, approval)
        assertEquals(allowance, tokenA.allowance(aliceAddress, bobAddress, sourceId, signer = null))

        val swap = swapContract.buildSwapTx(
            a = aliceAddress,
            b = bobAddress,
            tokenA = Address(tokenA.client.contractId),
            tokenB = Address(tokenB.client.contractId),
            amountA = BigInteger.fromLong(1000),
            minBForA = BigInteger.fromLong(4500),
            amountB = BigInteger.fromLong(5000),
            minAForB = BigInteger.fromLong(950),
            source = sourceId,
            signer = source
        )
        assertEquals(setOf(alice.getAccountId(), bob.getAccountId()), swap.needsNonInvokerSigningBy())
        swap.signAuthEntries(alice)
        swap.signAuthEntries(bob)
        swap.signAndSubmit()
        awaitLedgerOf(server, swap)

        // The contract transfers the minimum amounts: 950 of token A and 4500 of token B.
        val expectedBalances = listOf(
            Triple(tokenA, aliceAddress, 9_999_999_999_050),
            Triple(tokenB, aliceAddress, 4500L),
            Triple(tokenA, bobAddress, 950L),
            Triple(tokenB, bobAddress, 9_999_999_995_500)
        )
        for ((token, holder, amount) in expectedBalances) {
            assertEquals(BigInteger.fromLong(amount), token.balance(holder, sourceId, signer = null))
        }
    }

    @Test
    fun testSpecTypes() = liveTest(5.minutes) {
        val deployed = specContract.await()
        val source = deployed.deployer.getAccountId()
        val contract = BindingsSpecTestContract.forContract(deployed.contractId, TESTNET_RPC_URL, Network.TESTNET)
            .closedWith(this) { it.client.close() }
        suspend fun <T> assertEcho(value: T, function: suspend (T, String, KeyPair?) -> T) =
            assertEquals(value, function(value, source, null))

        assertEcho(UInt.MAX_VALUE, contract::u32)
        assertEcho(Int.MIN_VALUE, contract::i32)
        assertEcho(ULong.MAX_VALUE, contract::u64)
        assertEcho(Long.MIN_VALUE, contract::i64)
        assertEcho(BigInteger.TWO.pow(128) - 1, contract::u128)
        assertEcho(-BigInteger.TWO.pow(127), contract::i128)
        assertEcho(BigInteger.TWO.pow(256) - 1, contract::u256)
        assertEcho(-BigInteger.TWO.pow(255), contract::i256)
        assertEcho(1_700_000_000uL, contract::timepoint)
        assertEcho(3600uL, contract::duration)

        assertEcho(true, contract::boolean)
        assertEquals(false, contract.not(true, source, signer = null))
        assertEcho("symbol", contract::hello)
        assertEcho("Grüße, Soroban", contract::string)
        val bytes = byteArrayOf(0, 1, 2, 127, -1, -128)
        assertContentEquals(bytes, contract.bytes(bytes, source, signer = null))
        val nineBytes = ByteArray(9) { it.toByte() }
        assertContentEquals(nineBytes, contract.bytesN(nineBytes, source, signer = null))

        assertEcho(listOf(3u, UInt.MAX_VALUE, 1u), contract::vec)
        // The network refuses a map whose keys do not ascend, so the generated code sorts them.
        assertEcho(mapOf(7u to true, 1u to false, 2u to true), contract::map)
        assertEcho("greeting" to 5u, contract::tuple)
        assertEcho<UInt?>(42u, contract::option)
        assertEcho<UInt?>(null, contract::option)

        val address = Address(source)
        assertEcho(address, contract::address)
        assertEcho(Address(MuxedAccount(source, 123_456_789uL).address), contract::muxedAddress)

        val struct = BindingsSpecTestContractSimpleStruct(a = 11u, b = true, c = "sym")
        assertEcho(struct, contract::strukt)
        assertEquals(listOf("Hello", "sym"), contract.struktHel(struct, source, signer = null))
        val tupleStruct = BindingsSpecTestContractTupleStruct(struct, BindingsSpecTestContractSimpleEnum.First)
        assertEcho(tupleStruct, contract::tupleStrukt)
        assertEcho(struct to BindingsSpecTestContractSimpleEnum.Third, contract::tupleStruktNested)
        assertEcho(BindingsSpecTestContractRoyalCard.King, contract::card)
        assertEcho(BindingsSpecTestContractSimpleEnum.Second, contract::simple)
        val unions = listOf(
            BindingsSpecTestContractComplexEnum.Void,
            BindingsSpecTestContractComplexEnum.Struct(struct),
            BindingsSpecTestContractComplexEnum.Tuple(tupleStruct),
            BindingsSpecTestContractComplexEnum.Enum(BindingsSpecTestContractSimpleEnum.Third),
            BindingsSpecTestContractComplexEnum.Asset(address, BigInteger.TWO.pow(127) - 1)
        )
        for (union in unions) {
            assertEcho(union, contract::complex)
        }

        contract.void(source, signer = null)
        contract.emptyTuple(source, signer = null)
        // The function returns its first argument if the second one is true, and else 0.
        assertEquals(7u, contract.multiArgs(7u, true, source, signer = null))
        assertEquals(0u, contract.multiArgs(7u, false, source, signer = null))
        // The function `val` and the parameter `finally` have names of Kotlin keywords.
        assertEquals(Scv.toUint32(99u), contract.`val`(5u, Scv.toUint32(99u), source, signer = null))
        assertEquals("keyword", contract.from(`finally` = "keyword", source = source, signer = null))

        assertEquals(7u, contract.u32FailOnEven(7u, source, signer = null))
        val failure = assertFailsWith<SimulationFailedException> {
            contract.u32FailOnEven(8u, source, signer = null)
        }
        val numberMustBeOdd = 1u
        assertEquals(
            ReportedContractError(numberMustBeOdd, ReportedContractError.Provenance.HOST_ERROR, contractId = null),
            failure.reportedContractError
        )
    }

    /**
     * The bytes 0xFF and 0xFE never occur in UTF-8. The generated `string` takes a [String], which cannot
     * hold them.
     */
    @Test
    fun testStringThatIsNotUtf8() = sorobanTest(5.minutes) { server ->
        val deployed = specContract.await()
        val client = ContractClient.forContract(deployed.contractId, TESTNET_RPC_URL, Network.TESTNET)
            .closedWith(this, ContractClient::close)
        val bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x20, 0x61, 0x62, 0x63)

        val transaction = client.buildInvoke<SCValXdr>(
            functionName = "string",
            parameters = listOf(SCValXdr.Str(SCStringXdr(bytes))),
            source = deployed.deployer.getAccountId(),
            signer = deployed.deployer
        )
        assertStringBytes(bytes, transaction.result())
        assertStringBytes(bytes, transaction.signAndSubmit(force = true))

        val envelope = awaitLedgerOf(server, transaction).envelopeXdr!!
        val stored = AbstractTransaction.fromEnvelopeXdr(envelope, Network.TESTNET) as Transaction
        val hostFunction = (stored.operations.single() as InvokeHostFunctionOperation).hostFunction
        val call = assertIs<HostFunctionXdr.InvokeContract>(hostFunction).value
        assertStringBytes(bytes, call.args.single())
    }

    @Test
    fun testOptionShapes() = sorobanTest(5.minutes) { server ->
        val source = fundedKeyPairs(1, rpc = server).single()
        val sourceId = source.getAccountId()
        val deployed = deployContract(server, "soroban_bindings_option_shapes_contract", source)
            .closedWith(this, ContractClient::close)
        val contract = OptionShapesContract.forContract(deployed.contractId, TESTNET_RPC_URL, Network.TESTNET)
            .closedWith(this) { it.client.close() }

        for (tuple in listOf<Pair<UInt?, UInt>>(3u to 9u, null to 9u)) {
            assertEquals(tuple, contract.optTuple(tuple, sourceId, signer = null))
        }
        for (maybe in listOf(2u, null)) {
            val struct = OptionShapesContractMaybeStruct(flag = 1u, maybe = maybe)
            assertEquals(struct, contract.optStrukt(struct, sourceId, signer = null))
        }
        val unsortedMap = mapOf(5u to null, 1u to 10u, 3u to null)
        assertEquals(unsortedMap, contract.optMap(unsortedMap, sourceId, signer = null))
        val unions = listOf(
            OptionShapesContractOptUnion.Nothing,
            OptionShapesContractOptUnion.Maybe(9u),
            OptionShapesContractOptUnion.Maybe(null)
        )
        for (union in unions) {
            assertEquals(union, contract.optUnion(union, sourceId, signer = null))
        }
        assertEquals(64u, contract.default(64u, sourceId, signer = null))
    }

    private fun assertStringBytes(expected: ByteArray, actual: SCValXdr) =
        assertContentEquals(expected, assertIs<SCValXdr.Str>(actual).value.bytes)
}
