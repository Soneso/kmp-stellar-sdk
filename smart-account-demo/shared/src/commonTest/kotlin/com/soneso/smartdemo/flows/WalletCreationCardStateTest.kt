package com.soneso.smartdemo.flows

import kotlin.test.Test
import kotlin.test.assertEquals

class WalletCreationCardStateTest {
    private val pending = WalletCreationResult(
        credentialId = "pending-credential",
        contractId = "pending-wallet",
        transactionHash = null,
        nickname = "Pending wallet",
        xlmBalance = "0.0",
        demoTokenBalance = null
    )

    @Test
    fun matchingConnectionHidesPendingWarningAndActionWithoutProvisionedSuccess() {
        assertEquals(
            WalletCreationCardState.CONFIRMED,
            walletCreationCardState(pending, deployedSuccessfully = false, connectedContractId = pending.contractId)
        )
    }

    @Test
    fun disconnectedOrOtherWalletGuardKeepsPendingWarningAndAction() {
        for (connection in listOf(null, "another-wallet")) {
            assertEquals(
                WalletCreationCardState.PENDING,
                walletCreationCardState(pending, deployedSuccessfully = false, connectedContractId = connection)
            )
        }
    }

    @Test
    fun laterFailureGuardKeepsConfirmationAfterDisconnect() {
        val confirmed = pending.copy(laterStepError = "Deployment confirmed. A later step failed: funding")
        for (connection in listOf(confirmed.contractId, null, "another-wallet")) {
            assertEquals(
                WalletCreationCardState.CONFIRMED,
                walletCreationCardState(confirmed, deployedSuccessfully = false, connectedContractId = connection)
            )
        }
    }

    @Test
    fun provisionedResultGuardKeepsSuccessAfterDisconnect() {
        for (connection in listOf(pending.contractId, null, "another-wallet")) {
            assertEquals(
                WalletCreationCardState.PROVISIONED,
                walletCreationCardState(pending, deployedSuccessfully = true, connectedContractId = connection)
            )
        }
    }
}
