package com.soneso.smartdemo.flows

import com.soneso.smartdemo.state.ActivityLogState
import com.soneso.smartdemo.state.LogLevel
import com.soneso.stellar.sdk.smartaccount.oz.CredentialDeploymentStatus
import com.soneso.stellar.sdk.smartaccount.oz.StoredCredential
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WalletConnectionFlowTest {
    @BeforeTest
    fun before() = ActivityLogState.clear()

    @AfterTest
    fun after() = ActivityLogState.clear()

    @Test
    fun cancelledDeletePropagatesCancellationWithoutLoggingAnError() = runTest {
        val entered = CompletableDeferred<Unit>()
        val cancellation = CancellationException("screen closed")
        var thrownBySdk: CancellationException? = null
        var propagated: CancellationException? = null
        var returned = false
        val job = launch {
            try {
                deletePendingCredential("pending") { credentialId ->
                    assertEquals("pending", credentialId)
                    entered.complete(Unit)
                    try {
                        awaitCancellation()
                    } catch (e: CancellationException) {
                        thrownBySdk = e
                        throw e
                    }
                }
                returned = true
            } catch (e: CancellationException) {
                propagated = e
                throw e
            }
        }

        entered.await()
        job.cancel(cancellation)
        job.join()

        // A cancelled Job alone does not prove that the flow rethrew the cancellation.
        val sdkCancellation = assertNotNull(thrownBySdk)
        // Coroutine stack-trace recovery may copy the Job's exception before the SDK boundary.
        assertTrue(sdkCancellation === cancellation || sdkCancellation.cause === cancellation)
        assertSame(sdkCancellation, propagated)
        assertFalse(returned)
        assertTrue(ActivityLogState.entries.none { it.level == LogLevel.ERROR })
        assertTrue(ActivityLogState.entries.none { it.message == "Deleted pending credential" })
    }

    @Test
    fun ordinaryDeleteFailureStillReturnsFalseAndLogsErrorGuard() = runTest {
        assertFalse(deletePendingCredential("pending") { throw IllegalStateException("storage failed") })
        val entry = ActivityLogState.entries.single()
        assertEquals(LogLevel.ERROR, entry.level)
        assertEquals("Delete failed: storage failed", entry.message)
    }

    @Test
    fun occupiedRowOffersNoRetryDeploy() {
        val credential = StoredCredential(
            credentialId = "occupied",
            publicKey = byteArrayOf(),
            deploymentStatus = CredentialDeploymentStatus.OCCUPIED
        )
        assertFalse(showsRetryDeploy(credential, connectedCredentialId = null, isDeploying = false))
        val pending = credential.copy(deploymentStatus = CredentialDeploymentStatus.PENDING)
        assertTrue(showsRetryDeploy(pending, connectedCredentialId = null, isDeploying = false))
        assertFalse(showsRetryDeploy(pending, connectedCredentialId = "occupied", isDeploying = false))
        assertTrue(showsRetryDeploy(pending, connectedCredentialId = "occupied", isDeploying = true))
    }
}
