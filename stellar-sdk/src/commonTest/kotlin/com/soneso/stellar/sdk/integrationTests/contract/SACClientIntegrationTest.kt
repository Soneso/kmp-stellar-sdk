package com.soneso.stellar.sdk.integrationTests.contract

import com.ionspin.kotlin.bignum.integer.BigInteger
import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.Asset
import com.soneso.stellar.sdk.AssetTypeCreditAlphaNum4
import com.soneso.stellar.sdk.AssetTypeNative
import com.soneso.stellar.sdk.ChangeTrustOperation
import com.soneso.stellar.sdk.InvokeHostFunctionOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.MuxedAccount
import com.soneso.stellar.sdk.MuxedContract
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.PaymentOperation
import com.soneso.stellar.sdk.contract.ContractClient
import com.soneso.stellar.sdk.contract.SACClient
import com.soneso.stellar.sdk.contract.exception.SimulationFailedException
import com.soneso.stellar.sdk.horizon.HorizonServer
import com.soneso.stellar.sdk.integrationTests.TESTNET_RPC_URL
import com.soneso.stellar.sdk.integrationTests.awaitLedger
import com.soneso.stellar.sdk.integrationTests.awaitLedgerOf
import com.soneso.stellar.sdk.integrationTests.closedWith
import com.soneso.stellar.sdk.integrationTests.fundedKeyPairs
import com.soneso.stellar.sdk.integrationTests.simulateAndSend
import com.soneso.stellar.sdk.integrationTests.sorobanAndHorizonTest
import com.soneso.stellar.sdk.integrationTests.submit
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.rpc.responses.GetTransactionResponse
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.unitTests.contract.SAC_FUNCTION_NAMES
import com.soneso.stellar.sdk.xdr.ContractEventBodyXdr
import com.soneso.stellar.sdk.xdr.toXdrBase64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.minutes

private const val TESTNET_XLM_CONTRACT_ID = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC"

class SACClientIntegrationTest {

    @Test
    fun testSacClient() = sorobanAndHorizonTest(7.minutes) { server, horizon ->
        val issued = issueAsset(server, horizon)
        val a = Address(issued.holderA.getAccountId())
        val b = Address(issued.holderB.getAccountId())

        // The contract has no wasm that holds a specification.
        val detected = ContractClient.forContract(issued.contractId, TESTNET_RPC_URL, Network.TESTNET)
            .closedWith(this, ContractClient::close)
        assertEquals(SAC_FUNCTION_NAMES.toSet(), detected.getMethodNames())

        val reader = SACClient.readOnlyForAsset(issued.asset, Network.TESTNET, TESTNET_RPC_URL)
            .closedWith(this, SACClient::close)
        assertEquals(issued.contractId, reader.contractId)
        assertEquals(7u, reader.decimals())
        assertEquals("TEST:${issued.issuer.getAccountId()}", reader.name())
        assertEquals("TEST", reader.symbol())
        suspend fun assertBalances(ofA: Long, ofB: Long) {
            assertEquals(BigInteger.fromLong(ofA), reader.balance(a))
            assertEquals(BigInteger.fromLong(ofB), reader.balance(b))
        }
        // The issuer paid 1000 TEST, and an amount has 7 decimals.
        assertBalances(ofA = 10_000_000_000, ofB = 0)

        val clientOfA = SACClient.forAsset(issued.asset, issued.holderA, Network.TESTNET, TESTNET_RPC_URL)
            .closedWith(this, SACClient::close)
        val transfer = clientOfA.transferAndSubmit(b, SACClient.toBaseUnits("100"))
        awaitLedger(server, transfer.ledger!!)
        assertBalances(ofA = 9_000_000_000, ofB = 1_000_000_000)

        val muxedB = Address(MuxedAccount(issued.holderB.getAccountId(), 4242uL).address)
        val muxedAmount = BigInteger.fromLong(250_000_000)
        val muxedTransfer = clientOfA.transfer(a, muxedB, muxedAmount)
        muxedTransfer.signAndSubmit()
        // The transfer credits the account, and the event carries the ID.
        assertMuxedTransferEvent(awaitLedgerOf(server, muxedTransfer), issued, a, b, muxedAmount, 4242uL)
        assertBalances(ofA = 8_750_000_000, ofB = 1_250_000_000)

        // The issuer is the source account, so A authorizes the transfer with an entry.
        val clientOfIssuer =
            SACClient.forContractId(issued.contractId, issued.issuer, Network.TESTNET, TESTNET_RPC_URL)
                .closedWith(this, SACClient::close)
        val authorizedTransfer = clientOfIssuer.transfer(a, b, SACClient.toBaseUnits("10.5"))
        assertEquals(setOf(issued.holderA.getAccountId()), authorizedTransfer.needsNonInvokerSigningBy())
        authorizedTransfer.signAuthEntries(issued.holderA)
        authorizedTransfer.signAndSubmit()
        awaitLedgerOf(server, authorizedTransfer)
        assertBalances(ofA = 8_645_000_000, ofB = 1_355_000_000)

        val aboveBalance = assertFailsWith<SimulationFailedException> {
            clientOfA.transferAndSubmit(b, BigInteger.fromLong(8_645_000_001))
        }
        // The contract of every asset reports a balance that is too low with this code.
        val balanceError = 10u
        assertEquals(balanceError, assertNotNull(aboveBalance.reportedContractError).code)

        val nativeReader = SACClient.readOnlyForAsset(AssetTypeNative, Network.TESTNET, TESTNET_RPC_URL)
            .closedWith(this, SACClient::close)
        assertEquals(TESTNET_XLM_CONTRACT_ID, nativeReader.contractId)
        // Friendbot starts an account with 10,000 XLM, and B is the source of no transaction, so it paid
        // no fee.
        assertEquals(BigInteger.fromLong(100_000_000_000), nativeReader.balance(b))
        assertEquals(7u, nativeReader.decimals())
        assertEquals("native", nativeReader.name())
        assertEquals("native", nativeReader.symbol())
    }

    @Test
    fun testTransferToMuxedContract() = sorobanAndHorizonTest(6.minutes) { server, horizon ->
        val issued = issueAsset(server, horizon)
        val a = Address(issued.holderA.getAccountId())
        val contract = Address(issued.contractId)
        val client = SACClient.forAsset(issued.asset, issued.holderA, Network.TESTNET, TESTNET_RPC_URL)
            .closedWith(this, SACClient::close)

        val muxedContract = Address(MuxedContract(issued.contractId, 7uL).address)
        val amount = BigInteger.fromLong(50_000_000)
        val transfer = client.transfer(a, muxedContract, amount)
        transfer.signAndSubmit()
        val response = awaitLedgerOf(server, transfer)
        assertMuxedTransferEvent(response, issued, a, contract, amount, 7uL)

        // A held 1000 TEST, and the contract without the ID is credited.
        assertEquals(BigInteger.fromLong(9_950_000_000), client.balance(a))
        assertEquals(amount, client.balance(contract))
        val entry = server.getSACBalance(issued.contractId, issued.asset, Network.TESTNET).balanceEntry!!
        assertEquals("50000000", entry.amount)
        assertEquals(response.ledger, entry.lastModifiedLedgerSeq)
        // The issuer has set none of its account flags.
        assertEquals(true, entry.authorized)
        assertEquals(false, entry.clawback)
    }

    private class IssuedAsset(
        val asset: Asset,
        val contractId: String,
        val issuer: KeyPair,
        val holderA: KeyPair,
        val holderB: KeyPair
    )

    /**
     * Issues a new asset TEST, opens the trustlines of two holders, pays 1000 TEST to the first one and
     * deploys the contract of the asset at the ID that the asset and the network give.
     */
    private suspend fun issueAsset(server: SorobanServer, horizon: HorizonServer): IssuedAsset {
        val (issuer, holderA, holderB) = fundedKeyPairs(3, server, horizon)
        val asset = AssetTypeCreditAlphaNum4("TEST", issuer.getAccountId())
        val trustlines = listOf(holderA, holderB).map { holder ->
            ChangeTrustOperation(asset).apply { sourceAccount = holder.getAccountId() }
        }
        val payment = PaymentOperation(holderA.getAccountId(), asset, "1000")
        val funded = submit(
            horizon,
            trustlines + payment,
            source = server.getAccount(issuer.getAccountId()),
            signers = listOf(issuer, holderA, holderB)
        )
        awaitLedger(server, funded.ledger)

        val deployed = simulateAndSend(server, InvokeHostFunctionOperation.createStellarAssetContract(asset), issuer)
        val contractId = asset.getContractId(Network.TESTNET)
        assertEquals(contractId, deployed.getCreatedContractId())
        return IssuedAsset(asset, contractId, issuer, holderA, holderB)
    }

    /** Checks the only event of a transfer of [amount] from [from] to the muxed address of [to] with [muxedId]. */
    private fun assertMuxedTransferEvent(
        response: GetTransactionResponse,
        issued: IssuedAsset,
        from: Address,
        to: Address,
        amount: BigInteger,
        muxedId: ULong
    ) {
        val event = response.events!!.parseContractEventsXdr()!!.single().single()
        val body = (event.body as ContractEventBodyXdr.V0).value
        val topics = listOf(
            Scv.toSymbol("transfer"),
            from.toSCVal(),
            to.toSCVal(),
            Scv.toString("TEST:${issued.issuer.getAccountId()}")
        )
        assertEquals(topics.map { it.toXdrBase64() }, body.topics.map { it.toXdrBase64() })
        assertEquals(
            mapOf(
                Scv.toSymbol("amount") to Scv.toInt128(amount),
                Scv.toSymbol("to_muxed_id") to Scv.toUint64(muxedId)
            ),
            Scv.fromMap(body.data).toMap()
        )
    }
}
