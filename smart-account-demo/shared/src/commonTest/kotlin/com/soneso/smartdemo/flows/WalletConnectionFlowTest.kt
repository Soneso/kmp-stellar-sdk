package com.soneso.smartdemo.flows

import com.soneso.smartdemo.state.ActivityLogState
import com.soneso.smartdemo.state.DemoState
import com.soneso.smartdemo.state.LogLevel
import com.soneso.smartdemo.util.BalanceReader
import com.soneso.stellar.sdk.smartaccount.oz.ConnectWalletResult
import com.soneso.stellar.sdk.smartaccount.oz.CredentialDeploymentStatus
import com.soneso.stellar.sdk.smartaccount.oz.OZWalletOperations
import com.soneso.stellar.sdk.smartaccount.oz.StoredCredential
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WalletConnectionFlowTest {
    private val wallet = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC"
    private val otherWallet = "CAS3J7GYLGXMF6TDJBBYYSE3HQ6BBSMLNUQ34T6TZMYMW2EVH34XOWMA"

    @BeforeTest
    fun before() {
        DemoState.reset()
        ActivityLogState.clear()
    }

    @AfterTest
    fun after() {
        DemoState.reset()
        ActivityLogState.clear()
    }

    /** The kit's connection as the fakes leave it: contract and credential id. */
    private class KitConnection {
        var contract: String? = null
        var credential: String? = null
        fun read(): Pair<String?, String?> = contract to credential
    }

    /** Balances that arrive at once. */
    private fun balances() = BalanceReader(xlm = { "12.0" }, demo = { "34.0" })

    /** A restore that connects [wallet] as [kit] and counts its SDK calls in [calls]. */
    private fun restoring(kit: KitConnection, calls: () -> Unit = {}): suspend () -> String? = {
        restoreSavedSession(connect = {
            calls()
            kit.contract = wallet
            kit.credential = "cred"
            ConnectWalletResult.Connected("cred", wallet, restoredFromSession = true)
        }, readConnection = kit::read)
    }

    /**
     * Starts the demo with an initialization that succeeds unless [initFailure] is set and a restore
     * whose SDK call [connect] answers. Returns how often the SDK call ran and whether the entries
     * waited during it.
     */
    private suspend fun start(
        kit: KitConnection,
        initFailure: Exception? = null,
        connect: suspend (OZWalletOperations.ConnectWalletOptions) -> ConnectWalletResult?
    ): Pair<Int, Boolean> {
        var calls = 0
        var entriesWaited = false
        startDemo(initialize = { initFailure?.let { throw it } }, restore = {
            restoreSavedSession(connect = {
                calls++
                entriesWaited = DemoState.isStarting
                connect(it)
            }, readConnection = kit::read)
        }, loadBalances = { loadRestoredBalances(it, balances()) })
        return calls to entriesWaited
    }

    @Test
    fun startRestoresTheSavedSessionOnceWithoutAPromptWhileTheEntriesWait() = runTest {
        val kit = KitConnection()
        var options: OZWalletOperations.ConnectWalletOptions? = null

        val (calls, entriesWaited) = start(kit) {
            options = it
            kit.contract = wallet
            kit.credential = "cred"
            ConnectWalletResult.Connected("cred", wallet, restoredFromSession = true)
        }

        assertEquals(1, calls)
        // The default options restore only and never prompt.
        assertEquals(OZWalletOperations.ConnectWalletOptions(), options)
        assertTrue(entriesWaited)
        assertFalse(DemoState.isStarting)
        assertTrue(DemoState.isConnected)
        assertEquals(wallet, DemoState.contractId)
        assertEquals("cred", DemoState.credentialId)
        assertEquals("12.0", DemoState.balance)
        assertEquals("34.0", DemoState.demoTokenBalance)
        val entry = ActivityLogState.entries.single()
        assertEquals(LogLevel.SUCCESS, entry.level)
        assertEquals("Restored from saved session", entry.message)
    }

    @Test
    fun startWithoutASavedSessionStaysDisconnectedAndLogsNothing() = runTest {
        val (calls, entriesWaited) = start(KitConnection()) { null }

        assertEquals(1, calls)
        assertTrue(entriesWaited)
        assertFalse(DemoState.isConnected)
        assertFalse(DemoState.isStarting)
        assertNull(DemoState.balance)
        assertTrue(ActivityLogState.entries.isEmpty())
    }

    @Test
    fun aFailedRestoreAtStartLogsOneLineAndStaysDisconnected() = runTest {
        val (calls, _) = start(KitConnection()) { throw IllegalStateException("storage read failed") }

        assertEquals(1, calls)
        assertFalse(DemoState.isConnected)
        assertFalse(DemoState.isStarting)
        val entry = ActivityLogState.entries.single()
        assertEquals(LogLevel.ERROR, entry.level)
        assertEquals("Could not restore the saved session: storage read failed", entry.message)
    }

    @Test
    fun aFailedInitializationRestoresNothing() = runTest {
        val (calls, _) = start(KitConnection(), initFailure = IllegalStateException("no provider")) { null }

        assertEquals(0, calls)
        assertEquals("Failed to initialize SDK: no provider", ActivityLogState.entries.single().message)
    }

    @Test
    fun aStartCancelledDuringADelayedInitializationRunsAgainAndRestoresOnce() = runTest {
        val kit = KitConnection()
        val initialized = CompletableDeferred<Unit>()
        var initializations = 0
        var restores = 0
        suspend fun startOnce() = startDemo(
            initialize = { initializations++; initialized.await() },
            restore = { restoreSavedSession(connect = { restores++; null }, readConnection = kit::read) },
            loadBalances = { loadRestoredBalances(it, balances()) }
        )

        val first = launch { startOnce() }
        runCurrent()
        // The entries wait from before the initialization can suspend.
        assertTrue(DemoState.isStarting)
        // Leaving the screen cancels the start before it restored.
        first.cancel()
        first.join()
        assertFalse(DemoState.isStarting)
        assertEquals(0, restores)

        // The screen returns: the start runs again and restores once.
        initialized.complete(Unit)
        startOnce()
        assertEquals(2, initializations)
        assertEquals(1, restores)
        assertFalse(DemoState.isStarting)

        // A completed start does not run again.
        startOnce()
        assertEquals(2, initializations)
        assertEquals(1, restores)
    }

    @Test
    fun aScreenLeftWhileTheRestoredBalancesLoadKeepsTheStartAndRestoresOnce() = runTest {
        val kit = KitConnection()
        val balanceRead = CompletableDeferred<Unit>()
        var restores = 0
        val startup = DemoStartup(this) {
            startDemo(initialize = {}, restore = restoring(kit) { restores++ }, loadBalances = {
                loadRestoredBalances(it, BalanceReader(xlm = { balanceRead.await(); "12.0" }, demo = { "34.0" }))
            })
        }

        val screen = launch { startup.awaitStart() }
        runCurrent()
        // The restore ended: the entries are free while the balances load.
        assertFalse(DemoState.isStarting)
        // Leaving the screen stops its wait; the start goes on.
        screen.cancel()
        screen.join()
        balanceRead.complete(Unit)
        runCurrent()

        // The screen returns: nothing is restored again, and both balances are shown.
        startup.awaitStart()
        assertEquals(1, restores)
        assertTrue(DemoState.isConnected)
        assertEquals("12.0", DemoState.balance)
        assertEquals("34.0", DemoState.demoTokenBalance)
        assertEquals("Restored from saved session", ActivityLogState.entries.single().message)
    }

    /**
     * Runs [scenario] twice: once with the XLM read delayed until the release completes and once
     * with the DEMO read delayed, each on a fresh state.
     */
    private suspend fun TestScope.forEachDelayedRead(
        scenario: suspend TestScope.(reader: BalanceReader, release: CompletableDeferred<Unit>) -> Unit
    ) {
        for (delayXlm in listOf(true, false)) {
            DemoState.reset()
            ActivityLogState.clear()
            val release = CompletableDeferred<Unit>()
            val reader = BalanceReader(
                xlm = { if (delayXlm) release.await(); "12.0" },
                demo = { if (!delayXlm) release.await(); "34.0" }
            )
            scenario(reader, release)
        }
    }

    @Test
    fun aBalanceThatArrivesAfterDisconnectIsDroppedAndDisconnectDoesNotWaitForIt() = runTest {
        forEachDelayedRead { reader, release ->
            val kit = KitConnection()
            val restore = launch {
                startDemo(initialize = {}, restore = restoring(kit), loadBalances = { loadRestoredBalances(it, reader) })
            }
            runCurrent()

            disconnectWithConnection({ kit.contract = null; kit.credential = null }, kit::read)
            release.complete(Unit)
            restore.join()

            assertFalse(DemoState.isConnected)
            assertNull(DemoState.balance)
            assertNull(DemoState.demoTokenBalance)
        }
    }

    @Test
    fun openingByAddressConnectsWithoutACredentialAndLogsOneLine() = runTest {
        val kit = KitConnection()

        val opened = openWalletByAddress(sdkCall = {
            kit.contract = wallet
            wallet
        }, readConnection = kit::read, balances = balances())

        assertEquals(wallet, opened)
        assertTrue(DemoState.isConnected)
        assertEquals(wallet, DemoState.contractId)
        assertNull(DemoState.credentialId)
        assertTrue(DemoState.openedByAddress)
        assertEquals("12.0", DemoState.balance)
        val entry = ActivityLogState.entries.single()
        assertEquals("Connected headlessly to $wallet", entry.message)
    }

    @Test
    fun aBalanceOfAWalletOpenedByAddressIsDroppedAfterAnotherConnection() = runTest {
        forEachDelayedRead { reader, release ->
            val kit = KitConnection()
            val open = launch {
                openWalletByAddress(sdkCall = {
                    kit.contract = wallet
                    wallet
                }, readConnection = kit::read, balances = reader)
            }
            runCurrent()

            DemoState.applyConnection(otherWallet, "cred")
            release.complete(Unit)
            open.join()

            assertEquals(otherWallet, DemoState.contractId)
            assertNull(DemoState.balance)
            assertNull(DemoState.demoTokenBalance)
        }
    }

    @Test
    fun aRefreshThatArrivesAfterAnotherConnectionIsDroppedWithoutALogLine() = runTest {
        forEachDelayedRead { reader, release ->
            DemoState.applyConnection(wallet, null)
            val refresh = launch { refreshBalances(reader) }
            runCurrent()

            DemoState.applyConnection(otherWallet, "cred")
            release.complete(Unit)
            refresh.join()

            assertNull(DemoState.balance)
            assertNull(DemoState.demoTokenBalance)
            assertTrue(ActivityLogState.entries.isEmpty())
        }

        // The connected wallet's own refresh is shown and logged.
        DemoState.applyConnection(wallet, null)
        refreshBalances(balances())
        assertEquals("12.0", DemoState.balance)
        assertEquals("Balances refreshed: 12.0 XLM, 34.0 DEMO", ActivityLogState.entries.single().message)
    }

    @Test
    fun aRefusedAddressLeavesTheAppDisconnected() = runTest {
        val kit = KitConnection()
        val refusal = IllegalStateException("code not accepted")

        assertSame(refusal, assertFailsWith<IllegalStateException> {
            openWalletByAddress(sdkCall = { throw refusal }, readConnection = kit::read, balances = balances())
        })
        assertFalse(DemoState.isConnected)
        assertTrue(ActivityLogState.entries.isEmpty())
    }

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
