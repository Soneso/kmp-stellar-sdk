package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.rpc.responses.ReportedContractError
import com.soneso.stellar.sdk.smartaccount.core.ContractErrorCodes
import com.soneso.stellar.sdk.smartaccount.core.DelegatedSigner
import com.soneso.stellar.sdk.smartaccount.core.OZContractError
import com.soneso.stellar.sdk.smartaccount.core.TransactionException
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.PolicyInstallParams
import com.soneso.stellar.sdk.smartaccount.oz.SelectedSigner
import com.soneso.stellar.sdk.unitTests.smartaccount.rpcRequestMethod
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.plugin
import io.ktor.http.content.OutgoingContent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class OZCheckAuthPolicyIntegrationTest {

    // The recording simulation does not run __check_auth. In the enforcing one the wallet authenticates the one
    // signer, and the policy counts it against its threshold of 2. The host reports Error(Auth, InvalidAction),
    // and only the diagnostic events hold the code of the policy.
    @Test
    fun testPolicyThatRefusesInsideCheckAuth_isReportedWithItsOwnError() = sorobanTest(5.minutes) { server ->
        val policy = BUILD_070.thresholdPolicy
        val (deployer, signer) = fundedKeyPairs(2, rpc = server)
        val signerId = signer.getAccountId()
        val walletId = deployWallet(
            server,
            BUILD_070,
            deployer,
            signers = listOf(DelegatedSigner(signerId), DelegatedSigner(KeyPair.random().getAccountId())),
            policies = mapOf(policy to PolicyInstallParams.SimpleThreshold(2u).toScVal())
        )

        val rpcMethods = mutableListOf<String>()
        val httpClient = SorobanServer.defaultHttpClient()
        httpClient.plugin(HttpSend).intercept { request ->
            rpcMethods += rpcRequestMethod((request.body as OutgoingContent).toByteArray().decodeToString())
            execute(request)
        }
        val config = testnetConfig(BUILD_070, deployer)
        OZSmartAccountKit.createWithServer(config, SorobanServer(TESTNET_RPC_URL, httpClient)).use { kit ->
            kit.walletOperations.connectToContract(walletId)
            kit.externalSigners.addFromSecret(signer.getSecretSeed()!!.concatToString())
            val failure = assertFailsWith<TransactionException.SimulationFailed> {
                kit.contextRuleManager.updateName(0u, "Renamed", listOf(SelectedSigner.Wallet(signerId)))
            }

            val message = failure.message
            assertTrue(
                message.startsWith(
                    "Transaction simulation failed: Re-simulation error: HostError: Error(Auth, InvalidAction)"
                ),
                message
            )
            assertTrue(
                message.endsWith(
                    " (contract error in diagnostic events: Error(Contract, #3202), contract $policy)"
                ),
                message
            )
            assertEquals(
                ReportedContractError(3202u, ReportedContractError.Provenance.DIAGNOSTIC_EVENTS, policy),
                failure.reportedContractError
            )
            assertEquals(
                OZContractError(3202, "SimpleThresholdError", "NotAllowed"),
                ContractErrorCodes.decodeFromSimulationFailure(failure)
            )
        }
        assertTrue("simulateTransaction" in rpcMethods)
        assertTrue("sendTransaction" !in rpcMethods)
    }
}
