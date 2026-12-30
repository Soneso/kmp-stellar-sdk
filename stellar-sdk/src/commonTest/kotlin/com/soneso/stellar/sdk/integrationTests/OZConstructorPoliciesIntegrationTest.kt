package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.smartaccount.core.OZContractError
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.PolicyInstallParams
import com.soneso.stellar.sdk.xdr.SCValXdr
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** The deployer signs a deployment, so no test asks the passkey for a signature. */
class OZConstructorPoliciesIntegrationTest {

    /** A policy for which [threshold] signers of the rule have to sign. */
    private fun thresholdPolicy(threshold: UInt): Map<String, SCValXdr> =
        mapOf(BUILD_070.thresholdPolicy to PolicyInstallParams.SimpleThreshold(threshold).toScVal())

    /**
     * Runs [body] with a kit that has a new account as its deployer and accepts wallets with [policies], and
     * checks that no passkey signature was asked for.
     */
    private suspend fun withDeployingKit(
        server: SorobanServer,
        policies: Map<String, SCValXdr> = emptyMap(),
        body: suspend (OZSmartAccountKit) -> Unit
    ) {
        val provider = SoftwareP256WebAuthnProvider()
        val config = testnetConfig(
            BUILD_070,
            deployer = fundedKeyPairs(1, rpc = server).single(),
            webauthnProvider = provider,
            acceptedPolicySets = listOf(policies)
        )
        withKit(config, body)
        assertEquals(0, provider.authenticateCalls)
    }

    @Test
    fun testDeploymentOfAPendingCredential_connectsTheKit() = sorobanTest(5.minutes) { server ->
        withDeployingKit(server) { kit ->
            val created = kit.walletOperations.createWallet(autoSubmit = false)
            assertFalse(kit.isConnected)

            val deployed = kit.walletOperations.deployPendingCredential(created.credentialId)
            confirmedTransaction(server, deployed.transactionHash!!)
            assertEquals(created.contractId, deployed.contractId)
            assertTrue(kit.isConnected)
            assertEquals(created.contractId, kit.contractId)
            assertApproved(kit.credentialManager.getCredential(created.credentialId), created, BUILD_070)
        }
    }

    @Test
    fun testThresholdPolicy_isOnTheDefaultRuleOfANewWallet() = sorobanTest(5.minutes) { server ->
        val policies = thresholdPolicy(1u)
        withDeployingKit(server, policies) { kit ->
            val created = kit.walletOperations.createWallet(autoSubmit = true, policies = policies)
            confirmedTransaction(server, created.transactionHash!!)

            val defaultRule = kit.contextRuleManager.listContextRules().single { it.id == 0u }
            assertEquals(listOf(BUILD_070.thresholdPolicy), defaultRule.policies)
        }
    }

    @Test
    fun testThresholdAboveTheNumberOfSigners_isRefusedByThePolicy() = sorobanTest(5.minutes) { server ->
        // The passkey is the only signer of a new wallet. The app accepts the policy, so the policy contract
        // decides in the simulation.
        val policies = thresholdPolicy(2u)
        withDeployingKit(server, policies) { kit ->
            assertSimulationFails(OZContractError(3201, "SimpleThresholdError", "InvalidThreshold")) {
                kit.walletOperations.createWallet(autoSubmit = false, policies = policies)
            }
        }
    }
}
