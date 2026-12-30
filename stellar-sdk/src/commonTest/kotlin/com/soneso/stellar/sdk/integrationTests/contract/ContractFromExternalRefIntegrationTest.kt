package com.soneso.stellar.sdk.integrationTests.contract

import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.contract.ContractClient
import com.soneso.stellar.sdk.integrationTests.TESTNET_RPC_URL
import com.soneso.stellar.sdk.integrationTests.accountState
import com.soneso.stellar.sdk.integrationTests.awaitLedgerOf
import com.soneso.stellar.sdk.integrationTests.awaitTransactions
import com.soneso.stellar.sdk.integrationTests.closedWith
import com.soneso.stellar.sdk.integrationTests.contractWasm
import com.soneso.stellar.sdk.integrationTests.deployContract
import com.soneso.stellar.sdk.integrationTests.fundedKeyPairs
import com.soneso.stellar.sdk.integrationTests.installContract
import com.soneso.stellar.sdk.integrationTests.ledgerEntries
import com.soneso.stellar.sdk.integrationTests.sorobanTest
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.secureRandomBytes
import com.soneso.stellar.sdk.xdr.ContractDataDurabilityXdr
import com.soneso.stellar.sdk.xdr.ContractExecutableExternalRefXdr
import com.soneso.stellar.sdk.xdr.ContractExecutableXdr
import com.soneso.stellar.sdk.xdr.LedgerEntryDataXdr
import com.soneso.stellar.sdk.xdr.LedgerKeyContractDataXdr
import com.soneso.stellar.sdk.xdr.LedgerKeyXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.xdr.tagString
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes

/**
 * An external reference (CAP-85) names a contract and a tag under which it stores the hash of the code.
 * The contract `p28_owner_fixture` stores these entries.
 */
class ContractFromExternalRefIntegrationTest {

    @Test
    fun testDeployFromExternalRef() = sorobanTest(7.minutes) { server ->
        val source = fundedKeyPairs(1, rpc = server).single()
        val sourceId = source.getAccountId()
        val owner = deployContract(server, "p28_owner_fixture", source).closedWith(this, ContractClient::close)
        assertContains(owner.getMethodNames(), "set_executable")
        val targetWasmId = installContract(server, "soroban_hello_world_contract", source)
        val tag = "sdk-e2e-v1"
        val tagging = owner.buildInvoke<SCValXdr>(
            functionName = "set_executable",
            parameters = listOf(Scv.toString(tag), Scv.toBytes(Util.hexToBytes(targetWasmId))),
            source = sourceId,
            signer = source
        )
        tagging.signAndSubmit()
        val taggedLedger = awaitLedgerOf(server, tagging).ledger!!

        val ownerAddress = Address(owner.contractId).toSCAddress()
        val reference = ContractExecutableExternalRefXdr(ownerAddress, tag)
        assertEquals(targetWasmId, Util.bytesToHex(server.getExternalRefWasmHash(reference)))

        val unusedTag = "no entry exists under this tag"
        val unusedKey = LedgerKeyXdr.ContractData(
            LedgerKeyContractDataXdr(ownerAddress, Scv.toExecutableTag(unusedTag), ContractDataDurabilityXdr.PERSISTENT)
        )
        assertEquals(emptyList(), ledgerEntries(server, listOf(unusedKey), asOf = taggedLedger).entries.orEmpty())
        val missing = assertFailsWith<IllegalStateException> {
            server.getExternalRefWasmHash(ContractExecutableExternalRefXdr(ownerAddress, unusedTag))
        }
        assertContains(missing.message!!, "No executable tag entry found")

        val salt = secureRandomBytes(32)
        val beforeDeployment = accountState(server, source)
        val client = ContractClient.deployFromExternalRef(
            executableOwner = owner.contractId,
            tag = tag,
            source = sourceId,
            signer = source,
            network = Network.TESTNET,
            rpcUrl = TESTNET_RPC_URL,
            salt = salt
        ).closedWith(this, ContractClient::close)
        awaitTransactions(server, source, beforeDeployment)
        assertEquals(Address.deriveContractId(Address(sourceId), salt, Network.TESTNET), client.contractId)
        assertEquals(setOf("hello"), client.getMethodNames())

        val instance = server.getContractData(
            client.contractId,
            Scv.toLedgerKeyContractInstance(),
            SorobanServer.Durability.PERSISTENT
        )!!
        val instanceData = assertIs<LedgerEntryDataXdr.ContractData>(instance.parseXdr()).value
        val executable = assertIs<SCValXdr.Instance>(instanceData.`val`).value.executable
        val storedReference = assertIs<ContractExecutableXdr.ExternalRef>(executable).value
        assertEquals(owner.contractId, Address.fromSCAddress(storedReference.executableOwner).toString())
        assertEquals(tag, storedReference.tagString)

        val code = server.loadContractCodeForContractId(client.contractId)!!
        assertEquals(targetWasmId, Util.bytesToHex(code.hash.value))
        assertContentEquals(contractWasm("soroban_hello_world_contract"), code.code)
        val info = server.loadContractInfoForContractId(client.contractId)!!
        assertEquals(listOf("hello"), info.funcs.map { it.name.value })

        val greeting = client.invoke<SCValXdr>("hello", listOf(Scv.toString("friend")), sourceId, signer = null)
        assertEquals(Scv.toVec(listOf(Scv.toString("Hello"), Scv.toString("friend"))), greeting)
    }
}
