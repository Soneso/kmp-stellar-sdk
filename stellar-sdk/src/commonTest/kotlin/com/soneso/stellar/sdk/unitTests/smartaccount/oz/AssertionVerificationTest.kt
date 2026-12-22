//
//  AssertionVerificationTest.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.unitTests.smartaccount.oz

import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.rpc.exception.SorobanRpcException
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountUtils
import com.soneso.stellar.sdk.smartaccount.core.TransactionException
import com.soneso.stellar.sdk.smartaccount.core.ValidationException
import com.soneso.stellar.sdk.smartaccount.core.WalletException
import com.soneso.stellar.sdk.smartaccount.core.WebAuthnSignature
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountConfig
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnAuthenticationResult
import com.soneso.stellar.sdk.unitTests.smartaccount.ConnectWorld
import com.soneso.stellar.sdk.unitTests.smartaccount.TEST_ACCOUNT_WASM
import com.soneso.stellar.sdk.unitTests.smartaccount.TEST_PASSKEY_PUBLIC_KEY
import com.soneso.stellar.sdk.unitTests.smartaccount.TEST_VERIFIER
import com.soneso.stellar.sdk.unitTests.smartaccount.createThrowingMockClient
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.xdr.SCValXdr
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The passkey assertion check: the `verify` simulation of the configured WebAuthn verifier and
 * how its outcomes are classified.
 */
class AssertionVerificationTest {
    private val contract = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC"
    private val credentialIdBytes = ByteArray(16) { (it + 1).toByte() }
    private val credentialIdB64 = Util.base64urlEncode(credentialIdBytes)
    private val challenge = ByteArray(32) { 3 }

    private val config = OZSmartAccountConfig(
        rpcUrl = "https://soroban-testnet.stellar.org",
        networkPassphrase = Network.TESTNET.networkPassphrase,
        accountWasmHash = TEST_ACCOUNT_WASM,
        webauthnVerifierAddress = TEST_VERIFIER
    )

    /** An assertion whose DER signature has r = 1 and s = n - 5, a high S. */
    private val assertion = WebAuthnAuthenticationResult(
        credentialId = credentialIdBytes,
        authenticatorData = ByteArray(37) { it.toByte() },
        clientDataJSON = """{"type":"webauthn.get"}""".encodeToByteArray(),
        signature = Util.hexToBytes("3026020101022100ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc63254c")
    )

    private suspend fun OZSmartAccountKit.verify(result: WebAuthnAuthenticationResult = assertion) =
        walletProvenance.verifyAssertion(contract, credentialIdB64, TEST_PASSKEY_PUBLIC_KEY, credentialIdBytes, challenge, result)

    private suspend fun verifyAgainst(answer: Any, restorePreamble: Boolean = false): ConnectWorld {
        val world = ConnectWorld()
        world.verifyAnswer = answer
        world.verifyRestorePreamble = restorePreamble
        val kit = world.kit(config)
        try {
            kit.verify()
        } finally {
            kit.close()
        }
        return world
    }

    @Test
    fun trueResult_passes_withTheVerifierArguments() = runTest {
        val world = verifyAgainst(Scv.toBoolean(true))

        val (payload, keyData, sigData) = world.verifyArguments.single()
        assertContentEquals(challenge, (payload as SCValXdr.Bytes).value.value)
        assertContentEquals(TEST_PASSKEY_PUBLIC_KEY + credentialIdBytes, (keyData as SCValXdr.Bytes).value.value)
        val expected = WebAuthnSignature(
            assertion.authenticatorData, assertion.clientDataJSON, SmartAccountUtils.normalizeSignature(assertion.signature)
        ).toAuthPayloadBytes()
        assertContentEquals(expected, (sigData as SCValXdr.Bytes).value.value)
        assertEquals(listOf("rpc:simulate:verify"), world.calls)
    }

    @Test
    fun falseResult_isOwnership() = runTest {
        val error = assertFailsWith<WalletException.OwnershipUnverified> { verifyAgainst(Scv.toBoolean(false)) }
        assertEquals(contract, error.contractId)
        assertEquals(credentialIdB64, error.credentialId)
        assertTrue(error.message.contains("returned false"), error.message)
    }

    @Test
    fun verifierContractErrorAndCryptoHostError_areOwnershipCarryingTheSimulationError() = runTest {
        for (hostError in listOf("HostError: Error(Contract, #3117)", "HostError: Error(Crypto, InvalidInput)")) {
            val error = assertFailsWith<WalletException.OwnershipUnverified>(hostError) { verifyAgainst("$hostError\n\nEvent log:") }
            assertTrue(error.message.contains(hostError), error.message)
        }
    }

    @Test
    fun otherHostErrors_restorePreambleAndNonBooleanResults_areSimulationFailures() = runTest {
        for (hostError in listOf("HostError: Error(WasmVm, InvalidAction)", "HostError: Error(Value, UnexpectedType)", "no header")) {
            assertFailsWith<TransactionException.SimulationFailed>(hostError) { verifyAgainst(hostError) }
        }
        assertFailsWith<TransactionException.SimulationFailed> { verifyAgainst(Scv.toBoolean(true), restorePreamble = true) }
        assertFailsWith<TransactionException.SimulationFailed> { verifyAgainst(Scv.toUint32(1u)) }
    }

    @Test
    fun failedRequest_isThrownAsTransportError() = runTest {
        val kit = OZSmartAccountKit.createWithServer(
            config,
            SorobanServer("https://soroban-testnet.stellar.org", createThrowingMockClient(IllegalStateException("offline")))
        )
        assertEquals("offline", assertFailsWith<IllegalStateException> { kit.verify() }.message)
        kit.close()
    }

    @Test
    fun nonMinimalDerSignature_isInvalidInputBeforeTheSimulation() = runTest {
        val world = ConnectWorld()
        val kit = world.kit(config)
        val padded = assertion.copy(signature = Util.hexToBytes("302702020001022100ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc63254c"))
        assertFailsWith<ValidationException.InvalidInput> { kit.verify(padded) }
        assertTrue(world.calls.isEmpty())
        kit.close()
    }

    @Test
    fun rpcErrorAnswer_isThrownAsRpcError() = runTest {
        val kit = OZSmartAccountKit.createWithServer(
            config,
            SorobanServer("https://soroban-testnet.stellar.org", com.soneso.stellar.sdk.unitTests.smartaccount.createMockClient(
                """{"jsonrpc":"2.0","id":"t","error":{"code":-32603,"message":"down"}}"""
            ))
        )
        assertFailsWith<SorobanRpcException> { kit.verify() }
        kit.close()
    }
}
