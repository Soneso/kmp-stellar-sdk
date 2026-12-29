package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.AbstractTransaction
import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.Auth
import com.soneso.stellar.sdk.DelegateDescriptor
import com.soneso.stellar.sdk.InvokeHostFunctionOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Transaction
import com.soneso.stellar.sdk.contract.ContractClient
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.rpc.requests.SimulateTransactionRequest
import com.soneso.stellar.sdk.rpc.responses.GetTransactionResponse
import com.soneso.stellar.sdk.rpc.responses.SimulateTransactionResponse
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.xdr.HashIDPreimageXdr
import com.soneso.stellar.sdk.xdr.SorobanAddressCredentialsXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizationEntryXdr
import com.soneso.stellar.sdk.xdr.SorobanCredentialsXdr
import com.soneso.stellar.sdk.xdr.toXdrBase64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes

private val authContract = sharedContract("soroban_auth_contract")

/** The contract returns the sum per user, so a new user gets this value back. */
private const val INCREMENT_VALUE = 5u

/** Ledgers from the simulation until a signature expires. */
private const val SIGNATURE_LIFETIME = 100

/**
 * These tests sign authorization entries between the simulation and the sending of a transaction. See
 * the [authorization guide](https://developers.stellar.org/docs/learn/fundamentals/contract-development/authorization).
 */
class SorobanAuthIntegrationTest {

    @Test
    fun testUserSignsAddressV2Entry() = sorobanAndHorizonTest(5.minutes) { server, horizon ->
        val user = fundedKeyPairs(1, rpc = server).single()
        val transaction = incrementTransaction(server, user.getAccountId())
        val simulation = simulate(server, transaction)

        val credentials = assertIs<SorobanCredentialsXdr.AddressV2>(authorizationEntry(simulation).credentials)
        assertEquals(user.getAccountId(), Address.fromSCAddress(credentials.value.address).toString())
        val signedEntry = signEntry(simulation, user)
        val signedCredentials = assertIs<SorobanCredentialsXdr.AddressV2>(signedEntry.credentials)
        // The payload that is signed holds the address of the signer.
        assertIs<HashIDPreimageXdr.SorobanAuthorizationWithAddress>(
            Auth.buildHashIDPreimage(signedCredentials, Network.TESTNET.networkId(), signedEntry.rootInvocation)
        )
        assertSignedBy(user, signedCredentials.value, signedEntry, simulation)

        val response = sendWithEntry(server, transaction, simulation, signedEntry)
        assertEquals(Scv.toUint32(INCREMENT_VALUE), response.getResultValue())

        val stored = readIngested { horizon.transactions().transaction(response.txHash!!) }
        assertEquals(response.envelopeXdr, stored.envelopeXdr)
        val storedTransaction = AbstractTransaction.fromEnvelopeXdr(stored.envelopeXdr!!, Network.TESTNET)
        val storedOperation = (storedTransaction as Transaction).operations.single() as InvokeHostFunctionOperation
        assertEquals(signedEntry.toXdrBase64(), storedOperation.auth.single().toXdrBase64())
    }

    @Test
    fun testUserSignsAddressEntry() = sorobanTest(5.minutes) { server ->
        val user = fundedKeyPairs(1, rpc = server).single()
        val transaction = incrementTransaction(server, user.getAccountId())
        val simulation = simulate(server, transaction, useUpgradedAuth = false)

        val credentials = assertIs<SorobanCredentialsXdr.Address>(authorizationEntry(simulation).credentials)
        assertEquals(user.getAccountId(), Address.fromSCAddress(credentials.value.address).toString())
        val signedEntry = signEntry(simulation, user)
        val signedCredentials = assertIs<SorobanCredentialsXdr.Address>(signedEntry.credentials)
        assertSignedBy(user, signedCredentials.value, signedEntry, simulation)

        val response = sendWithEntry(server, transaction, simulation, signedEntry)
        assertEquals(Scv.toUint32(INCREMENT_VALUE), response.getResultValue())
    }

    /**
     * The `__check_auth` of the modular account verifies no signature of its own. It accepts a call that
     * one of the signers from its constructor authorizes as delegate.
     */
    @Test
    fun testDelegateSignsForContractAccount() = sorobanTest(6.minutes) { server ->
        val delegate = fundedKeyPairs(1, rpc = server).single()
        val delegateAddress = delegate.getAccountId()
        val account = deployContract(
            server,
            "soroban_modular_account_contract",
            source = authContract.await().deployer,
            constructorArgs = listOf(Scv.toVec(listOf(Address(delegateAddress).toSCVal())))
        ).closedWith(this, ContractClient::close)
        val transaction = incrementTransaction(server, account.contractId)
        val simulation = simulate(server, transaction)

        val simulatedEntry = authorizationEntry(simulation)
        val simulatedCredentials = assertIs<SorobanCredentialsXdr.AddressV2>(simulatedEntry.credentials).value
        assertEquals(account.contractId, Address.fromSCAddress(simulatedCredentials.address).toString())
        val expirationLedger = expirationLedger(simulation)
        val signedEntry = Auth.authorizeEntry(
            entry = Auth.attachDelegates(simulatedEntry, expirationLedger, listOf(DelegateDescriptor(delegateAddress))),
            signer = delegate,
            validUntilLedgerSeq = expirationLedger,
            network = Network.TESTNET,
            options = Auth.AuthOptions(forAddress = delegateAddress)
        )

        val credentials = assertIs<SorobanCredentialsXdr.AddressWithDelegates>(signedEntry.credentials).value
        // Only the expiration ledger of the account differs from the simulation. Its signature stays void.
        assertEquals(Scv.toVoid(), credentials.addressCredentials.signature)
        assertEquals(simulatedCredentials.nonce, credentials.addressCredentials.nonce)
        assertEquals(expirationLedger, credentials.addressCredentials.signatureExpirationLedger.value.toLong())
        val delegateSignature = credentials.delegates.single()
        assertEquals(delegateAddress, Address.fromSCAddress(delegateSignature.address).toString())
        assertSignature(delegateSignature.signature, delegate, signedEntry)

        // Only the enforcing simulation runs `__check_auth`, so only its footprint and resources cover
        // what the account and its delegate read.
        val signedTransaction = withEntry(server, transaction, signedEntry)
        val enforced = simulate(server, signedTransaction, SimulateTransactionRequest.AuthMode.ENFORCE)
        val prepared = server.prepareTransaction(signedTransaction, enforced)
        assertEquals(AbstractTransaction.MIN_BASE_FEE + enforced.minResourceFee!!, prepared.fee)
        val response = signAndSend(server, prepared, authContract.await().deployer)
        assertEquals(Scv.toUint32(INCREMENT_VALUE), response.getResultValue())
    }

    /** An unsigned call that adds to the counter of [user] and needs the authorization of [user]. */
    private suspend fun incrementTransaction(server: SorobanServer, user: String): Transaction {
        val contract = authContract.await()
        val operation = InvokeHostFunctionOperation.invokeContractFunction(
            contract.contractId,
            "increment",
            listOf(Address(user).toSCVal(), Scv.toUint32(INCREMENT_VALUE))
        )
        return buildTransaction(server, operation, contract.deployer)
    }

    private fun authorizationEntry(simulation: SimulateTransactionResponse): SorobanAuthorizationEntryXdr =
        simulation.results!!.single().parseAuth()!!.single()

    private fun expirationLedger(simulation: SimulateTransactionResponse): Long =
        simulation.latestLedger!! + SIGNATURE_LIFETIME

    private suspend fun signEntry(simulation: SimulateTransactionResponse, signer: KeyPair) =
        Auth.authorizeEntry(authorizationEntry(simulation), signer, expirationLedger(simulation), Network.TESTNET)

    private suspend fun assertSignedBy(
        signer: KeyPair,
        credentials: SorobanAddressCredentialsXdr,
        entry: SorobanAuthorizationEntryXdr,
        simulation: SimulateTransactionResponse
    ) {
        assertEquals(expirationLedger(simulation), credentials.signatureExpirationLedger.value.toLong())
        assertSignature(credentials.signature, signer, entry)
    }

    /** The call in [transaction] with [entry] as its authorization. */
    private suspend fun withEntry(
        server: SorobanServer,
        transaction: Transaction,
        entry: SorobanAuthorizationEntryXdr
    ): Transaction {
        val call = transaction.operations.single() as InvokeHostFunctionOperation
        val signedCall = InvokeHostFunctionOperation(call.hostFunction, listOf(entry))
        return buildTransaction(server, signedCall, authContract.await().deployer)
    }

    private suspend fun sendWithEntry(
        server: SorobanServer,
        transaction: Transaction,
        simulation: SimulateTransactionResponse,
        entry: SorobanAuthorizationEntryXdr
    ): GetTransactionResponse {
        val prepared = server.prepareTransaction(withEntry(server, transaction, entry), simulation)
        return signAndSend(server, prepared, authContract.await().deployer)
    }
}
