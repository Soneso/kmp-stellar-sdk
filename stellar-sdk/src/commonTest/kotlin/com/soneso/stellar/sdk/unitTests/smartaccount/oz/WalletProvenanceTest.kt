//
//  WalletProvenanceTest.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.unitTests.smartaccount.oz

import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.horizon.exceptions.BadRequestException
import com.soneso.stellar.sdk.horizon.exceptions.BadResponseException
import com.soneso.stellar.sdk.horizon.exceptions.ConnectionErrorException
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.smartaccount.core.WalletException
import com.soneso.stellar.sdk.smartaccount.core.WalletProvenanceReason
import com.soneso.stellar.sdk.smartaccount.oz.CredentialLookupResponse
import com.soneso.stellar.sdk.smartaccount.oz.IndexedContractSummary
import com.soneso.stellar.sdk.smartaccount.oz.OZHorizonUrl
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountConfig
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.VerifiedBirth
import com.soneso.stellar.sdk.smartaccount.oz.indexedCreationOf
import com.soneso.stellar.sdk.unitTests.smartaccount.ConnectWorld
import com.soneso.stellar.sdk.unitTests.smartaccount.CreationTx
import com.soneso.stellar.sdk.unitTests.smartaccount.TEST_ACCOUNT_WASM
import com.soneso.stellar.sdk.unitTests.smartaccount.TEST_PASSKEY_PUBLIC_KEY
import com.soneso.stellar.sdk.unitTests.smartaccount.TEST_VERIFIER
import com.soneso.stellar.sdk.unitTests.smartaccount.creationTx
import com.soneso.stellar.sdk.unitTests.smartaccount.passkeySignerScVal
import com.soneso.stellar.sdk.xdr.SCMapEntryXdr
import com.soneso.stellar.sdk.xdr.SCMapXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Birth verification of a wallet's creation: the local hash before the indexer, the RPC before
 * Horizon, the claim checks, the birth profile, and the indexer candidate check.
 */
class WalletProvenanceTest {
    private val credentialId = ByteArray(16) { (it + 1).toByte() }
    private val credentialIdB64 = Util.base64urlEncode(credentialId)
    private val deployer = KeyPair.fromAccountId("GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7")
    private val otherWasm = "ab".repeat(32)

    private fun config(
        acceptedDeployers: List<String> = emptyList(),
        acceptedBirthWasmHashes: List<String>? = null,
        acceptedPolicySets: List<Map<String, SCValXdr>> = emptyList()
    ) = OZSmartAccountConfig(
        rpcUrl = "https://soroban-testnet.stellar.org",
        networkPassphrase = Network.TESTNET.networkPassphrase,
        accountWasmHash = TEST_ACCOUNT_WASM,
        webauthnVerifierAddress = TEST_VERIFIER,
        deployerKeypair = deployer,
        acceptedDeployers = acceptedDeployers,
        acceptedBirthWasmHashes = acceptedBirthWasmHashes,
        acceptedPolicySets = acceptedPolicySets,
        horizonUrl = OZHorizonUrl.Disabled
    )

    private suspend fun ConnectWorld.verify(
        kit: OZSmartAccountKit,
        target: String,
        localHash: String?
    ): VerifiedBirth = kit.walletProvenance.verifyBirth(target, credentialIdB64, localHash, latestLedger)

    private suspend fun assertRefused(
        reason: WalletProvenanceReason,
        block: suspend () -> Unit
    ): WalletException.ProvenanceUnverified {
        val error = assertFailsWith<WalletException.ProvenanceUnverified> { block() }
        assertEquals(reason, error.reason, error.message)
        return error
    }

    private fun ConnectWorld.claim(
        creation: CreationTx,
        ledger: Long = 900,
        wasm: String = TEST_ACCOUNT_WASM,
        hash: String = creation.hash
    ) {
        indexerAnswer = indexerJson(credentialId, listOf(candidateJson(creation, ledger, wasm, hash = hash)))
    }

    // MARK: - Local hash first

    @Test
    fun localHash_ofTheCreation_decidesWithoutTheIndexer() = runTest {
        val world = ConnectWorld()
        val creation = creationTx(deployer, credentialId)
        world.land(creation, emptyList())
        val kit = world.kit(config())

        val birth = world.verify(kit, creation.contractId, creation.hash)

        assertContentEquals(TEST_PASSKEY_PUBLIC_KEY, birth.signer.publicKey)
        assertContentEquals(credentialId, birth.signer.credentialIdBytes)
        assertEquals(TEST_ACCOUNT_WASM, birth.birthWasmHash)
        assertEquals(listOf("rpc:getTransaction"), world.calls)
        kit.close()
    }

    @Test
    fun localHash_contradiction_endsWithoutTheIndexer() = runTest {
        val world = ConnectWorld()
        val creation = creationTx(deployer, credentialId, wasm = otherWasm)
        world.land(creation, emptyList())
        world.claim(creationTx(deployer, credentialId))
        val kit = world.kit(config())

        assertRefused(WalletProvenanceReason.BIRTH_BUILD_NOT_ACCEPTED) {
            world.verify(kit, creation.contractId, creation.hash)
        }
        assertFalse("indexer" in world.calls)
        kit.close()
    }

    @Test
    fun localHash_notFoundFailedOrWithoutCreation_asksTheIndexer() = runTest {
        val good = creationTx(deployer, credentialId)
        val unrelated = creationTx(deployer, ByteArray(16) { 9 })
        for (case in listOf("not found", "failed", "no creation")) {
            val world = ConnectWorld()
            world.land(good, emptyList())
            world.claim(good)
            val localHash = when (case) {
                "not found" -> "cd".repeat(32)
                "failed" -> "ef".repeat(32).also { world.rpcTransactions[it] = world.rpcTransactionJson(good.envelopeXdr, 900, "FAILED") }
                else -> unrelated.hash.also { world.rpcTransactions[it] = world.rpcTransactionJson(unrelated.envelopeXdr, 900) }
            }
            val kit = world.kit(config())

            val birth = world.verify(kit, good.contractId, localHash)

            assertEquals(TEST_ACCOUNT_WASM, birth.birthWasmHash, case)
            assertTrue("indexer" in world.calls, case)
            kit.close()
        }
    }

    @Test
    fun localHashWithoutHistoryAndNoIndexer_isHistoryUnavailable() = runTest {
        val world = ConnectWorld()
        val creation = creationTx(deployer, credentialId)
        val kit = world.kit(config(), indexer = false)
        val error = assertRefused(WalletProvenanceReason.CREATION_HISTORY_UNAVAILABLE) {
            world.verify(kit, creation.contractId, creation.hash)
        }
        assertTrue(error.message.contains("full-history Horizon"), error.message)
        assertEquals(listOf("rpc:getTransaction", "horizon"), world.calls)
        kit.close()
    }

    @Test
    fun noLocalHashAndNoIndexer_isCreationHashUnknown() = runTest {
        val world = ConnectWorld()
        val kit = world.kit(config(), indexer = false)
        val error = assertRefused(WalletProvenanceReason.CREATION_HASH_UNKNOWN) {
            world.verify(kit, creationTx(deployer, credentialId).contractId, null)
        }
        assertTrue(error.message.contains("no creation hash"), error.message)
        assertTrue(world.calls.isEmpty())
        kit.close()
    }

    // MARK: - History source

    @Test
    fun history_missingOnRpcAndHorizon_404And410_isUnavailableNamingAFullHistorySource() = runTest {
        for (status in listOf(404, 410)) {
            val world = ConnectWorld()
            val creation = creationTx(deployer, credentialId)
            world.claim(creation)
            world.horizonTransactions[creation.hash] = status to """{"status":$status}"""
            val kit = world.kit(config())

            val error = assertRefused(WalletProvenanceReason.CREATION_HISTORY_UNAVAILABLE) {
                world.verify(kit, creation.contractId, null)
            }
            assertTrue(error.message.contains("full-history Horizon"), error.message)
            assertEquals(listOf("indexer", "rpc:getTransaction", "horizon"), world.calls)
            kit.close()
        }
    }

    @Test
    fun history_withoutHorizon_isUnavailable() = runTest {
        val world = ConnectWorld()
        val creation = creationTx(deployer, credentialId)
        world.claim(creation)
        val kit = world.kit(config(), horizon = false)
        assertRefused(WalletProvenanceReason.CREATION_HISTORY_UNAVAILABLE) { world.verify(kit, creation.contractId, null) }
        kit.close()
    }

    @Test
    fun history_otherHorizonErrorsAndTransportFailures_areThrown() = runTest {
        val creation = creationTx(deployer, credentialId)
        for (case in listOf("400", "503", "transport")) {
            val world = ConnectWorld()
            world.claim(creation)
            when (case) {
                "transport" -> world.horizonFailure = IllegalStateException("connection reset")
                else -> world.horizonTransactions[creation.hash] = case.toInt() to """{"status":$case}"""
            }
            val kit = world.kit(config())
            val error = assertFailsWith<Exception>(case) { world.verify(kit, creation.contractId, null) }
            val expected = when (case) {
                "400" -> BadRequestException::class
                "503" -> BadResponseException::class
                else -> ConnectionErrorException::class
            }
            assertEquals(expected, error::class, "$case: $error")
            kit.close()
        }
    }

    @Test
    fun history_fromHorizon_verifiesByOuterOrInnerHash() = runTest {
        val plain = creationTx(deployer, credentialId)
        val bumped = creationTx(deployer, credentialId, feeBump = true)
        for ((creation, hash) in listOf(plain to plain.hash, bumped to bumped.hash, bumped to bumped.outerHash)) {
            val world = ConnectWorld()
            world.claim(creation, hash = hash)
            world.horizonTransactions[hash] = 200 to world.horizonTransactionJson(hash, creation.envelopeXdr, 900)
            val kit = world.kit(config())

            assertEquals(TEST_ACCOUNT_WASM, world.verify(kit, creation.contractId, null).birthWasmHash)
            assertEquals(listOf("indexer", "rpc:getTransaction", "horizon"), world.calls)
            kit.close()
        }
    }

    @Test
    fun history_undecodableOnRpcOrHorizon_isHistoryUndecodable() = runTest {
        val creation = creationTx(deployer, credentialId)
        for (source in listOf("rpc envelope", "rpc answer", "horizon body")) {
            val world = ConnectWorld()
            world.claim(creation)
            when (source) {
                "rpc envelope" -> world.rpcTransactions[creation.hash] = world.rpcTransactionJson("AAAA", 900)
                "rpc answer" -> world.rpcTransactions[creation.hash] = """{"jsonrpc":"2.0","id":"t","result":{"status":"UNKNOWN"}}"""
                else -> world.horizonTransactions[creation.hash] = 200 to """{"hash":"${creation.hash}"}"""
            }
            val kit = world.kit(config())
            assertRefused(WalletProvenanceReason.HISTORY_UNDECODABLE) { world.verify(kit, creation.contractId, null) }
            kit.close()
        }
    }

    // MARK: - Claim checks

    @Test
    fun claim_rpcFeeBump_matchesItsOuterAndInnerHashOnly() = runTest {
        val world = ConnectWorld()
        val creation = creationTx(deployer, credentialId, feeBump = true)
        world.land(creation, emptyList())
        val kit = world.kit(config())
        for (hash in listOf(creation.hash, creation.outerHash)) {
            world.claim(creation, hash = hash)
            assertEquals(TEST_ACCOUNT_WASM, world.verify(kit, creation.contractId, null).birthWasmHash, hash)
        }

        val wrongHash = "12".repeat(32)
        world.rpcTransactions[wrongHash] = world.rpcTransactionJson(creation.envelopeXdr, 900)
        world.claim(creation, hash = wrongHash)
        assertRefused(WalletProvenanceReason.CLAIM_MISMATCH) { world.verify(kit, creation.contractId, null) }
        kit.close()
    }

    @Test
    fun claim_failedTransaction_ledgerOrWasmMismatch_isClaimMismatch() = runTest {
        val creation = creationTx(deployer, credentialId)
        for (case in listOf("failed", "ledger", "wasm")) {
            val world = ConnectWorld()
            world.land(creation, emptyList())
            when (case) {
                "failed" -> { world.claim(creation); world.rpcTransactions[creation.hash] = world.rpcTransactionJson(creation.envelopeXdr, 900, "FAILED") }
                "ledger" -> world.claim(creation, ledger = 901)
                else -> world.claim(creation, wasm = otherWasm)
            }
            val kit = world.kit(config())
            assertRefused(WalletProvenanceReason.CLAIM_MISMATCH) { world.verify(kit, creation.contractId, null) }
            kit.close()
        }
    }

    @Test
    fun claim_localTransactionLedgerZero_isRefusedAndOneVerifies() = runTest {
        val creation = creationTx(deployer, credentialId)
        for (ledger in listOf(0L, 1L)) {
            val world = ConnectWorld()
            world.land(creation, emptyList(), ledger = ledger)
            val kit = world.kit(config())
            if (ledger == 0L) {
                assertRefused(WalletProvenanceReason.CLAIM_MISMATCH) { world.verify(kit, creation.contractId, creation.hash) }
            } else {
                assertEquals(TEST_ACCOUNT_WASM, world.verify(kit, creation.contractId, creation.hash).birthWasmHash)
            }
            kit.close()
        }
    }

    @Test
    fun claim_withReducerErrors_isCheckedAgainstTheClaimedTransaction() = runTest {
        val world = ConnectWorld()
        val creation = creationTx(deployer, credentialId)
        world.land(creation, emptyList())
        world.indexerAnswer = world.indexerJson(
            credentialId, listOf(world.candidateJson(creation, ledger = 901)), complete = false, reasons = "[\"reducer_errors\"]"
        )
        val kit = world.kit(config())
        assertRefused(WalletProvenanceReason.CLAIM_MISMATCH) { world.verify(kit, creation.contractId, null) }
        assertEquals(listOf("indexer", "rpc:getTransaction"), world.calls)
        kit.close()
    }

    @Test
    fun claim_twoCreationsOfTheTarget_isClaimMismatch() = runTest {
        val world = ConnectWorld()
        val creation = creationTx(deployer, credentialId, copies = 2)
        world.land(creation, emptyList())
        val kit = world.kit(config())
        assertRefused(WalletProvenanceReason.CLAIM_MISMATCH) { world.verify(kit, creation.contractId, creation.hash) }
        kit.close()
    }

    @Test
    fun claim_createContractV1_isProfileMismatch_andNoTopLevelCreation_isNotTopLevel() = runTest {
        val v1 = creationTx(deployer, credentialId, asCreateContractV1 = true)
        val world = ConnectWorld()
        world.land(v1, emptyList())
        val kit = world.kit(config())
        assertRefused(WalletProvenanceReason.BIRTH_PROFILE_MISMATCH) { world.verify(kit, v1.contractId, v1.hash) }

        val target = creationTx(deployer, credentialId)
        val unrelated = creationTx(deployer, ByteArray(16) { 9 })
        world.rpcTransactions[unrelated.hash] = world.rpcTransactionJson(unrelated.envelopeXdr, 900)
        world.claim(target)
        world.indexerAnswer = world.indexerAnswer!!.replace(target.hash, unrelated.hash)
        assertRefused(WalletProvenanceReason.NOT_TOP_LEVEL_CREATION) { world.verify(kit, target.contractId, null) }
        kit.close()
    }

    // MARK: - Birth profile

    @Test
    fun profile_deployerMustBeAccepted() = runTest {
        val otherDeployer = KeyPair.random()
        val creation = creationTx(otherDeployer, credentialId)
        for (listed in listOf(false, true)) {
            val world = ConnectWorld()
            world.land(creation, emptyList())
            val kit = world.kit(config(acceptedDeployers = if (listed) listOf(otherDeployer.getAccountId()) else emptyList()))
            if (listed) {
                assertEquals(TEST_ACCOUNT_WASM, world.verify(kit, creation.contractId, creation.hash).birthWasmHash)
            } else {
                assertRefused(WalletProvenanceReason.BIRTH_PROFILE_MISMATCH) { world.verify(kit, creation.contractId, creation.hash) }
            }
            kit.close()
        }
    }

    @Test
    fun profile_buildMustBeInAcceptedBirthWasmHashes() = runTest {
        val creation = creationTx(deployer, credentialId, wasm = otherWasm)
        for (listed in listOf(false, true)) {
            val world = ConnectWorld()
            world.land(creation, emptyList())
            val kit = world.kit(config(acceptedBirthWasmHashes = if (listed) listOf(TEST_ACCOUNT_WASM, otherWasm) else null))
            if (listed) {
                assertEquals(otherWasm, world.verify(kit, creation.contractId, creation.hash).birthWasmHash)
            } else {
                val error = assertRefused(WalletProvenanceReason.BIRTH_BUILD_NOT_ACCEPTED) {
                    world.verify(kit, creation.contractId, creation.hash)
                }
                assertTrue(error.message.contains("acceptedBirthWasmHashes"), error.message)
            }
            kit.close()
        }
    }

    @Test
    fun profile_eachConstructorPartOutsideTheProfile_isProfileMismatch() = runTest {
        val signer = passkeySignerScVal(TEST_PASSKEY_PUBLIC_KEY, credentialId)
        val offCurve = byteArrayOf(4) + ByteArray(64) { 1 }
        val policy = SCValXdr.Map(SCMapXdr(listOf(SCMapEntryXdr(Scv.toAddress(com.soneso.stellar.sdk.Address(TEST_VERIFIER).toSCAddress()), Scv.toVoid()))))
        val cases = mapOf(
            "salt of another credential" to creationTx(deployer, credentialId, saltCredentialId = ByteArray(16) { 7 }),
            "three arguments" to creationTx(deployer, credentialId, constructorArgs = listOf(Scv.toVec(listOf(signer)), SCValXdr.Map(SCMapXdr(emptyList())), Scv.toVoid())),
            "two signers" to creationTx(deployer, credentialId, signers = listOf(signer, passkeySignerScVal(TEST_PASSKEY_PUBLIC_KEY, ByteArray(4) { 5 }))),
            "delegated signer" to creationTx(deployer, credentialId, signers = listOf(Scv.toVec(listOf(Scv.toSymbol("Delegated"), Scv.toAddress(com.soneso.stellar.sdk.Address(deployer.getAccountId()).toSCAddress()))))),
            "other verifier" to creationTx(deployer, credentialId, signers = listOf(passkeySignerScVal(TEST_PASSKEY_PUBLIC_KEY, credentialId, "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC"))),
            "key data without credential ID" to creationTx(
                deployer, credentialId, saltCredentialId = ByteArray(0), signers = listOf(passkeySignerScVal(TEST_PASSKEY_PUBLIC_KEY, ByteArray(0)))
            ),
            "key off the curve" to creationTx(deployer, credentialId, signers = listOf(passkeySignerScVal(offCurve, credentialId))),
            "policies not accepted" to creationTx(deployer, credentialId, policies = policy),
            "signer not a signer encoding" to creationTx(deployer, credentialId, signers = listOf(Scv.toUint32(1u)))
        )
        for ((case, creation) in cases) {
            val world = ConnectWorld()
            world.land(creation, emptyList())
            val kit = world.kit(config())
            val error = assertFailsWith<WalletException.ProvenanceUnverified>(case) {
                world.verify(kit, creation.contractId, creation.hash)
            }
            assertEquals(WalletProvenanceReason.BIRTH_PROFILE_MISMATCH, error.reason, "$case: ${error.message}")
            kit.close()
        }
    }

    @Test
    fun profile_policiesOfAnAcceptedPolicySet_verify() = runTest {
        val policyAddress = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC"
        val set = mapOf(policyAddress to Scv.toUint32(7u))
        val policies = SCValXdr.Map(SCMapXdr(listOf(SCMapEntryXdr(Scv.toAddress(com.soneso.stellar.sdk.Address(policyAddress).toSCAddress()), Scv.toUint32(7u)))))
        val creation = creationTx(deployer, credentialId, policies = policies)
        val world = ConnectWorld()
        world.land(creation, emptyList())
        val kit = world.kit(config(acceptedPolicySets = listOf(set)))
        assertEquals(TEST_ACCOUNT_WASM, world.verify(kit, creation.contractId, creation.hash).birthWasmHash)
        kit.close()
    }

    // MARK: - Indexer candidate check

    private val target = "CAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD2KM"

    private fun candidate(
        contractId: String = target,
        creationLedger: Long? = 900,
        incomplete: Boolean = false,
        derivedAddress: Boolean? = true
    ) = IndexedContractSummary(
        contractId = contractId, contextRuleCount = 1, externalSignerCount = 1, delegatedSignerCount = 0,
        nativeSignerCount = 0, firstSeenLedger = 1, lastSeenLedger = 1, contextRuleIds = listOf(0),
        birthWasmHash = TEST_ACCOUNT_WASM, creationTransactionHash = "ab".repeat(32), creationLedger = creationLedger,
        currentWasmHash = TEST_ACCOUNT_WASM, derivedAddress = derivedAddress, collision = false,
        incomplete = incomplete, incompleteReasons = if (incomplete) listOf("missing_birth") else null
    )

    private fun lookup(
        contracts: List<IndexedContractSummary>,
        complete: Boolean = true,
        indexedThroughLedger: Long = 1000,
        reasons: List<String>? = null
    ) = CredentialLookupResponse("00", contracts, contracts.size, 2, complete, indexedThroughLedger, reasons)

    private fun assertCandidateRefused(reason: WalletProvenanceReason, answer: CredentialLookupResponse) {
        val error = assertFailsWith<WalletException.ProvenanceUnverified> { indexedCreationOf(answer, target, 1000) }
        assertEquals(reason, error.reason, error.message)
    }

    @Test
    fun candidate_completeTarget_givesItsClaim() {
        val claim = indexedCreationOf(lookup(listOf(candidate())), target, 1000)
        assertEquals("ab".repeat(32), claim.transactionHash)
        assertEquals(900L, claim.ledger)
        assertEquals(TEST_ACCOUNT_WASM, claim.birthWasmHash)
    }

    @Test
    fun candidate_reducerErrors_completeTarget_givesItsClaim() {
        for (reasons in listOf(listOf("reducer_errors"), listOf("index_behind", "reducer_errors"))) {
            val behind = "index_behind" in reasons
            val answer = lookup(listOf(candidate()), complete = false, indexedThroughLedger = if (behind) 999 else 1000, reasons = reasons)
            assertEquals(900L, indexedCreationOf(answer, target, 1000).ledger, "$reasons")
        }
    }

    @Test
    fun candidate_missingTarget_isBehindOrMissing() {
        for (answer in listOf(
            lookup(emptyList(), complete = false, reasons = listOf("index_behind")),
            lookup(emptyList(), indexedThroughLedger = 999),
            lookup(emptyList(), complete = false, reasons = listOf("index_behind", "reducer_errors")),
            lookup(emptyList(), complete = false, indexedThroughLedger = 999, reasons = listOf("reducer_errors"))
        )) {
            val error = assertFailsWith<WalletException.IndexerBehind> { indexedCreationOf(answer, target, 1000) }
            assertEquals(answer.indexedThroughLedger, error.indexedThroughLedger)
            assertEquals(1000L, error.latestLedger)
        }
        assertCandidateRefused(WalletProvenanceReason.INDEXER_TARGET_MISSING, lookup(emptyList()))
        assertCandidateRefused(WalletProvenanceReason.INDEXER_REDUCER_ERRORS,
            lookup(emptyList(), complete = false, reasons = listOf("reducer_errors")))
    }

    @Test
    fun candidate_duplicateOrIncompleteTarget_isRefused() {
        for (reasons in listOf(null, listOf("reducer_errors"))) {
            fun answer(vararg contracts: IndexedContractSummary, complete: Boolean = reasons == null) =
                lookup(contracts.toList(), complete = complete, reasons = reasons)
            assertCandidateRefused(WalletProvenanceReason.INDEXER_TARGET_DUPLICATE, answer(candidate(), candidate()))
            assertCandidateRefused(WalletProvenanceReason.INDEXER_TARGET_INCOMPLETE, answer(candidate(incomplete = true), complete = false))
            assertCandidateRefused(WalletProvenanceReason.INDEXER_TARGET_INCOMPLETE, answer(candidate(derivedAddress = null)))
            assertCandidateRefused(WalletProvenanceReason.INDEXER_TARGET_INCOMPLETE, answer(candidate(creationLedger = null)))
        }
    }

    @Test
    fun candidate_creationLedgerAtTheIndexedThroughLedger_passesAndOneAboveIsIncomplete() {
        assertEquals(1000L, indexedCreationOf(lookup(listOf(candidate(creationLedger = 1000))), target, 1000).ledger)
        for (reasons in listOf(null, listOf("reducer_errors"))) {
            assertCandidateRefused(WalletProvenanceReason.INDEXER_TARGET_INCOMPLETE,
                lookup(listOf(candidate(creationLedger = 1001)), complete = reasons == null, reasons = reasons))
        }
    }

    @Test
    fun candidate_otherIncompleteCandidatesAndLag_doNotBlock() {
        val other = candidate(contractId = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC", incomplete = true)
        assertEquals(900L, indexedCreationOf(lookup(listOf(candidate(), other), complete = false), target, 1000).ledger)
        assertEquals(900L, indexedCreationOf(
            lookup(listOf(candidate()), complete = false, indexedThroughLedger = 999, reasons = listOf("index_behind")), target, 1000
        ).ledger)
    }

    @Test
    fun candidate_incompleteAnswerWithoutLagOrIncompleteCandidate_isMalformed() {
        assertCandidateRefused(WalletProvenanceReason.INDEXER_MALFORMED, lookup(listOf(candidate()), complete = false))
    }

    @Test
    fun indexerAnswerOutsideSchema2_isMalformed() = runTest {
        val world = ConnectWorld()
        world.indexerAnswer = """{"credentialId":"${Util.bytesToHex(credentialId)}","contracts":[],"count":0}"""
        val kit = world.kit(config())
        assertRefused(WalletProvenanceReason.INDEXER_MALFORMED) {
            world.verify(kit, creationTx(deployer, credentialId).contractId, null)
        }
        kit.close()
    }
}
