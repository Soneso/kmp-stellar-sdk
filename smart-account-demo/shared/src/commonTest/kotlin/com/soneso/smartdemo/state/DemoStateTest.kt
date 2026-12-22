package com.soneso.smartdemo.state

import com.soneso.smartdemo.flows.buildDemoKitConfig
import com.soneso.smartdemo.flows.connectWalletWithConnection
import com.soneso.smartdemo.flows.createWalletWithConnection
import com.soneso.smartdemo.flows.deployPendingAndProvision
import com.soneso.smartdemo.flows.disconnectWithConnection
import com.soneso.smartdemo.flows.initializeKit
import com.soneso.smartdemo.flows.loadPendingCredentials
import com.soneso.smartdemo.token.DemoTokenResult
import com.soneso.smartdemo.util.BalanceReader
import com.soneso.smartdemo.util.ConnectRetryLaterException
import com.soneso.stellar.sdk.smartaccount.core.TransactionException
import com.soneso.stellar.sdk.smartaccount.core.WalletException
import com.soneso.stellar.sdk.smartaccount.core.WalletProvenanceReason
import com.soneso.stellar.sdk.smartaccount.core.WebAuthnException
import com.soneso.stellar.sdk.smartaccount.oz.AllowCredential
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnAuthenticationResult
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnProvider
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnRegistrationResult
import com.soneso.stellar.sdk.smartaccount.core.AuthDigestScheme
import com.soneso.stellar.sdk.smartaccount.oz.ConnectWalletResult
import com.soneso.stellar.sdk.smartaccount.oz.CreateWalletResult
import com.soneso.stellar.sdk.smartaccount.oz.CredentialDeploymentStatus
import com.soneso.stellar.sdk.smartaccount.oz.DeployPendingResult
import com.soneso.stellar.sdk.smartaccount.oz.FundWalletResult
import com.soneso.stellar.sdk.smartaccount.oz.InMemoryStorageAdapter
import com.soneso.stellar.sdk.smartaccount.oz.RelayerDeploymentPayload
import com.soneso.stellar.sdk.smartaccount.oz.StoredCredential
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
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
import kotlin.test.fail

class DemoStateTest {
    private val currentHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1"
    private val legacyHash = "86b49fe03f7df0ad1c2a28bd8361b923ab57096e09f397f92f0c00ae3bd06d28"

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

    private class Connection(var contract: String? = "CX", var credential: String? = "credX") {
        var readCount = 0
            private set

        fun read(): Pair<String?, String?> {
            readCount++
            return contract to credential
        }
        fun set(contract: String?, credential: String?) {
            this.contract = contract
            this.credential = credential
        }
    }

    private fun connectedWithBalances() {
        DemoState.applyConnection("CX", "credX")
        DemoState.updateBalance("12.0")
        DemoState.updateDemoTokenBalance("34.0")
        DemoState.pendingRequestCount = 5
    }

    private fun assertDisconnected() {
        assertFalse(DemoState.isConnected)
        assertNull(DemoState.contractId)
        assertNull(DemoState.credentialId)
        assertFalse(DemoState.openedByAddress)
        assertClearedBalances()
    }

    private fun assertClearedBalances() {
        assertNull(DemoState.balance)
        assertNull(DemoState.demoTokenBalance)
        assertEquals(0, DemoState.pendingRequestCount)
    }

    private fun assertConnected(contract: String, credential: String) {
        assertTrue(DemoState.isConnected)
        assertEquals(contract, DemoState.contractId)
        assertEquals(credential, DemoState.credentialId)
        assertFalse(DemoState.openedByAddress)
    }

    /** Reads the XLM balance through [xlm] and fails the test on a DEMO balance read. */
    private fun xlmOnly(xlm: suspend (String) -> String) = BalanceReader(xlm = xlm, demo = { fail("no DEMO balance read") })

    private fun assertOneConfirmedError(message: String?, detail: String = "funding failed") {
        assertEquals("Deployment confirmed. A later step failed: $detail", message)
        assertEquals(1, ActivityLogState.entries.count { it.level == LogLevel.ERROR && it.message == message })
    }

    @Test
    fun appliesBothConnectionIds() {
        DemoState.applyConnection("CX", "credX")
        assertConnected("CX", "credX")
    }

    @Test
    fun disconnectClearsWalletValues() {
        connectedWithBalances()
        DemoState.applyConnection(null, null)
        assertDisconnected()
    }

    @Test
    fun changingContractClearsWalletValues() {
        connectedWithBalances()
        DemoState.applyConnection("CY", "credY")
        assertConnected("CY", "credY")
        assertClearedBalances()
    }

    @Test
    fun sameContractPreservesWalletValues() {
        connectedWithBalances()
        DemoState.applyConnection("CX", "anotherCredential")
        assertConnected("CX", "anotherCredential")
        assertEquals("12.0", DemoState.balance)
        assertEquals("34.0", DemoState.demoTokenBalance)
        assertEquals(5, DemoState.pendingRequestCount)
    }

    @Test
    fun syncWithoutKitDisconnects() {
        connectedWithBalances()
        DemoState.syncConnection()
        assertDisconnected()
    }

    @Test
    fun syncWithUnconnectedKitDisconnects() = runTest {
        val kit = OZSmartAccountKit.create(buildDemoKitConfig())
        try {
            connectedWithBalances()
            DemoState.setKitInstance(kit)
            DemoState.syncConnection()
            assertDisconnected()
        } finally {
            kit.close()
        }
    }

    @Test
    fun demoConfigAcceptsOnlyTheTwoDemoBuildsWithLegacyDigest() {
        val config = buildDemoKitConfig()
        assertEquals(listOf(currentHash, legacyHash), config.resolvedAcceptedWasmHashes)
        assertEquals(mapOf(legacyHash to AuthDigestScheme.LEGACY_CONCAT), config.authDigestSchemes)
    }

    @Test
    fun pendingCreationPreservesExistingConnection() = runTest {
        connectedWithBalances()
        val connection = Connection()
        val result = createWalletWithConnection("new user", false, {}, {
            CreateWalletResult(
                "credY", "CY", byteArrayOf(), nickname = "new user",
                relayerPayload = RelayerDeploymentPayload("func", listOf("auth"))
            )
        }, connection::read)
        assertConnected("CX", "credX")
        assertEquals("12.0", DemoState.balance)
        assertEquals("34.0", DemoState.demoTokenBalance)
        assertEquals(5, DemoState.pendingRequestCount)
        assertEquals("CY", result.contractId)
        assertNull(result.transactionHash)
        assertNull(result.laterStepError)
    }

    @Test
    fun pendingCreationLeavesDisconnectedDemoDisconnected() = runTest {
        val connection = Connection(null, null)
        val result = createWalletWithConnection("new user", false, {}, {
            CreateWalletResult(
                "credY", "CY", byteArrayOf(),
                relayerPayload = RelayerDeploymentPayload("func", listOf("auth"))
            )
        }, connection::read)
        assertDisconnected()
        assertNull(result.transactionHash)
        assertNull(result.laterStepError)
    }

    @Test
    fun failedCreationWithPreservedConnectionThrowsSameError() = runTest {
        connectedWithBalances()
        val connection = Connection()
        val error = Exception("creation failed")
        assertSame(error, assertFailsWith<Exception> {
            createWalletWithConnection("user", true, {}, { throw error }, connection::read, fetchBalance = { fail("no balance read") })
        })
        assertConnected("CX", "credX")
        assertEquals("12.0", DemoState.balance)
    }

    @Test
    fun creationReportsConfirmedDeploymentAfterFundingFailure() = runTest {
        connectedWithBalances()
        val connection = Connection()
        val result = createWalletWithConnection("new user", true, {}, {
            connection.set("CY", "credY")
            CreateWalletResult(
                credentialId = "credY",
                contractId = "CY",
                publicKey = byteArrayOf(),
                transactionHash = "deployment-hash",
                nickname = "new user",
                relayerPayload = RelayerDeploymentPayload("func", listOf("auth")),
                fundResult = FundWalletResult(false, error = TransactionException.SubmissionFailed("funding failed"))
            )
        }, connection::read, fetchBalance = { contract -> assertEquals("CY", contract); "0.5" }, provisionDemo = { fail("no DEMO provisioning") })
        assertConnected("CY", "credY")
        assertEquals("0.5", DemoState.balance)
        assertNull(DemoState.demoTokenBalance)
        assertEquals("CY", result.contractId)
        assertEquals("credY", result.credentialId)
        assertEquals("new user", result.nickname)
        assertEquals("deployment-hash", result.transactionHash)
        assertEquals("0.5", result.xlmBalance)
        assertNull(result.demoTokenBalance)
        assertOneConfirmedError(result.laterStepError)
        assertTrue(ActivityLogState.entries.none { it.level == LogLevel.SUCCESS })
    }

    @Test
    fun theKitSignsThroughTheStoredProviderSoAFailedPasskeyIsNamed() = runTest {
        val credentialId = byteArrayOf(7, 7)
        DemoState.setWebAuthnProvider(object : WebAuthnProvider {
            override suspend fun register(challenge: ByteArray, userId: ByteArray, userName: String): WebAuthnRegistrationResult =
                throw WebAuthnException.registrationFailed("not used")
            override suspend fun authenticate(challenge: ByteArray, allowCredentials: List<AllowCredential>?): WebAuthnAuthenticationResult =
                throw WebAuthnException.authenticationFailed("not allowed")
        })
        DemoState.setStorage(InMemoryStorageAdapter())
        initializeKit()
        val kit = assertNotNull(DemoState.kit)
        try {
            val provider = assertNotNull(kit.config.webauthnProvider)
            assertSame(DemoState.webauthnProvider, provider)
            assertFailsWith<WebAuthnException> { provider.authenticate(byteArrayOf(), listOf(AllowCredential(credentialId))) }
            assertTrue(credentialId.contentEquals(DemoState.takeFailedPasskeyCredentialId()))
        } finally {
            kit.close()
        }
    }

    @Test
    fun creationShowsAFailedMintAndStaysSuccessful() = runTest {
        val connection = Connection(null, null)
        val result = createWalletWithConnection("new user", true, {}, {
            connection.set("CY", "credY")
            CreateWalletResult(
                credentialId = "credY",
                contractId = "CY",
                publicKey = byteArrayOf(),
                transactionHash = "deployment-hash",
                nickname = "new user",
                relayerPayload = RelayerDeploymentPayload("func", listOf("auth")),
                fundResult = FundWalletResult(true)
            )
        }, connection::read, fetchBalance = { "10000.0" }, provisionDemo = { throw IllegalStateException("mint refused") })
        assertConnected("CY", "credY")
        assertEquals("deployment-hash", result.transactionHash)
        assertEquals("10000.0", result.xlmBalance)
        assertNull(result.laterStepError)
        assertNull(result.demoTokenBalance)
        assertEquals("DEMO mint failed: mint refused", result.demoMintError)
    }

    @Test
    fun creationWithMintedDemoShowsNoMintFailure() = runTest {
        val connection = Connection(null, null)
        val result = createWalletWithConnection("new user", true, {}, {
            connection.set("CY", "credY")
            CreateWalletResult(
                credentialId = "credY",
                contractId = "CY",
                publicKey = byteArrayOf(),
                transactionHash = "deployment-hash",
                nickname = "new user",
                relayerPayload = RelayerDeploymentPayload("func", listOf("auth")),
                fundResult = FundWalletResult(true)
            )
        }, connection::read, fetchBalance = { "10000.0" }, provisionDemo = { contract ->
            DemoTokenResult(tokenContractId = "CTOKEN", amountMinted = 100_000_000_000L, alreadyExisted = true)
                .also { assertEquals("CY", contract) }
        })
        assertEquals("10000.0", result.demoTokenBalance)
        assertNull(result.demoMintError)
    }

    @Test
    fun creationWithoutCredentialDoesNotClaimConfirmation() = runTest {
        val connection = Connection()
        val error = Exception("creation failed")
        assertSame(error, assertFailsWith<Exception> {
            createWalletWithConnection("user", true, {}, {
                connection.set("CY", null)
                throw error
            }, connection::read)
        })
        assertEquals("CY", DemoState.contractId)
    }

    @Test
    fun retryReportsConfirmedDeploymentAfterFundingFailure() = runTest {
        connectedWithBalances()
        val connection = Connection()
        val result = deployPendingAndProvision("credY", sdkCall = {
            connection.set("CY", "credY")
            DeployPendingResult(
                contractId = "CY",
                transactionHash = "deployment-hash",
                relayerPayload = RelayerDeploymentPayload("func", listOf("auth")),
                fundResult = FundWalletResult(false, error = TransactionException.SubmissionFailed("funding failed"))
            )
        }, readConnection = connection::read, balances = xlmOnly { contract -> assertEquals("CY", contract); "0.5" })
        assertFalse(result.success)
        assertTrue(result.deploymentConfirmed)
        assertOneConfirmedError(result.error)
        assertConnected("CY", "credY")
        assertEquals("0.5", DemoState.balance)
        assertNull(DemoState.demoTokenBalance)
        assertTrue(ActivityLogState.entries.none { it.level == LogLevel.SUCCESS })
        assertEquals("0.5", result.xlmBalance)
        assertNull(result.demoTokenBalance)
    }

    /** Runs a creation and a retry whose deployment confirmed without funding and whose balance read throws [failure]. */
    private suspend fun forEachUnfundedDeployment(failure: Exception, check: suspend (flow: suspend () -> String?) -> Unit) {
        val funding = FundWalletResult(false, error = TransactionException.SubmissionFailed("funding failed"))
        val flows = listOf<suspend (Connection) -> String?>(
            { connection ->
                createWalletWithConnection("new user", true, {}, {
                    connection.set("CY", "credY")
                    CreateWalletResult(
                        "credY", "CY", byteArrayOf(),
                        relayerPayload = RelayerDeploymentPayload("func", listOf("auth")), fundResult = funding
                    )
                }, connection::read, fetchBalance = { throw failure }).laterStepError
            },
            { connection ->
                deployPendingAndProvision("credY", sdkCall = {
                    connection.set("CY", "credY")
                    DeployPendingResult("CY", fundResult = funding)
                }, readConnection = connection::read, balances = xlmOnly { throw failure }).error
            }
        )
        for (flow in flows) {
            DemoState.reset()
            ActivityLogState.clear()
            check { flow(Connection(null, null)) }
        }
    }

    @Test
    fun aFailedBalanceReadAfterAFundingFailureIsLoggedAndKeepsTheFundingFailure() = runTest {
        forEachUnfundedDeployment(IllegalStateException("rpc unreachable")) { flow ->
            assertOneConfirmedError(flow())
            assertEquals(1, ActivityLogState.entries.count {
                it.level == LogLevel.ERROR && it.message == "Failed to fetch balance: rpc unreachable"
            })
            assertConnected("CY", "credY")
            assertNull(DemoState.balance)
        }
    }

    @Test
    fun aCancelledBalanceReadAfterAFundingFailureThrowsTheSameCancellation() = runTest {
        val cancellation = CancellationException("cancelled")
        forEachUnfundedDeployment(cancellation) { flow ->
            assertSame(cancellation, assertFailsWith<CancellationException> { flow() })
            assertTrue(ActivityLogState.entries.none { it.message.startsWith("Failed to fetch balance") })
        }
    }

    @Test
    fun creationReadsAndLogsAFailedBalanceReadOnce() = runTest {
        val connection = Connection(null, null)
        var reads = 0
        val result = createWalletWithConnection("new user", true, {}, {
            connection.set("CY", "credY")
            CreateWalletResult(
                "credY", "CY", byteArrayOf(),
                relayerPayload = RelayerDeploymentPayload("func", listOf("auth")), fundResult = FundWalletResult(true)
            )
        }, connection::read, fetchBalance = { reads++; throw IllegalStateException("rpc unreachable") }, provisionDemo = {
            DemoTokenResult(tokenContractId = "CTOKEN", amountMinted = 100_000_000_000L, alreadyExisted = true)
        })
        assertEquals(1, reads)
        assertEquals(
            listOf("Failed to fetch balance: rpc unreachable"),
            ActivityLogState.entries.filter { it.level == LogLevel.ERROR }.map { it.message }
        )
        assertNull(result.laterStepError)
        assertEquals("0.0", result.xlmBalance)
        assertEquals("10000.0", result.demoTokenBalance)
    }

    @Test
    fun retryReadsAndLogsAFailedBalanceReadOnce() = runTest {
        val cancellation = CancellationException("cancelled")
        for (failure in listOf(IllegalStateException("rpc unreachable"), cancellation)) {
            DemoState.reset()
            ActivityLogState.clear()
            val connection = Connection(null, null)
            var reads = 0
            suspend fun retry() = deployPendingAndProvision("credY", sdkCall = {
                connection.set("CY", "credY")
                DeployPendingResult("CY", fundResult = FundWalletResult(true))
            }, readConnection = connection::read, balances = xlmOnly { reads++; throw failure })
            if (failure === cancellation) {
                assertSame(cancellation, assertFailsWith<CancellationException> { retry() })
                assertTrue(ActivityLogState.entries.none { it.level == LogLevel.ERROR })
            } else {
                val result = retry()
                assertFalse(result.success)
                assertTrue(result.deploymentConfirmed)
                assertEquals("0.0", result.xlmBalance)
                assertOneConfirmedError(result.error, "rpc unreachable")
                assertEquals(1, ActivityLogState.entries.count { it.level == LogLevel.ERROR })
            }
            assertEquals(1, reads)
            assertConnected("CY", "credY")
            assertNull(DemoState.balance)
        }
    }

    @Test
    fun creationReportsErrorThatStillThrowsAfterConnect() = runTest {
        val connection = Connection()
        val result = createWalletWithConnection("new user", true, {}, {
            connection.set("CY", "credY")
            throw IllegalStateException("session storage failed")
        }, connection::read, fetchBalance = { contract -> assertEquals("CY", contract); "0.5" }, provisionDemo = { fail("no DEMO provisioning") })
        assertConnected("CY", "credY")
        assertEquals("0.5", DemoState.balance)
        assertEquals("0.5", result.xlmBalance)
        assertNull(result.demoTokenBalance)
        assertOneConfirmedError(result.laterStepError, "session storage failed")
        // Classification must use the reconciled IDs, with no second read after failure.
        assertEquals(2, connection.readCount)
    }

    @Test
    fun retryReportsErrorThatStillThrowsAfterConnect() = runTest {
        val connection = Connection()
        val result = deployPendingAndProvision("credY", sdkCall = {
            connection.set("CY", "credY")
            throw IllegalStateException("session storage failed")
        }, readConnection = connection::read, balances = xlmOnly { contract -> assertEquals("CY", contract); "0.5" })
        assertConnected("CY", "credY")
        assertEquals("0.5", DemoState.balance)
        assertEquals("0.5", result.xlmBalance)
        assertNull(result.demoTokenBalance)
        assertFalse(result.success)
        assertTrue(result.deploymentConfirmed)
        assertOneConfirmedError(result.error, "session storage failed")
        assertEquals(2, connection.readCount)
    }

    @Test
    fun retryReturnedFundingFailureConfirmsAnAlreadyConnectedWallet() = runTest {
        connectedWithBalances()
        val connection = Connection()
        val result = deployPendingAndProvision("credX", sdkCall = {
            DeployPendingResult(
                "CX", fundResult = FundWalletResult(
                    false, error = TransactionException.SubmissionFailed("funding failed")
                )
            )
        }, readConnection = connection::read, balances = xlmOnly { "13.0" })
        assertFalse(result.success)
        assertTrue(result.deploymentConfirmed)
        assertOneConfirmedError(result.error)
        assertConnected("CX", "credX")
        assertEquals("13.0", DemoState.balance)
        assertEquals("34.0", DemoState.demoTokenBalance)
        assertTrue(ActivityLogState.entries.none { it.level == LogLevel.SUCCESS })
    }

    @Test
    fun pendingCredentialWithOpenConfirmationIsListedAndRetryReachesSdk() = runTest {
        val storage = InMemoryStorageAdapter()
        // Missing key makes the real SDK reject locally, before any network or passkey I/O.
        val credential = StoredCredential(
            credentialId = "pending",
            publicKey = byteArrayOf(),
            // An empty contract ID is deployable: the SDK deploys to the derived address.
            contractId = "",
            deploymentStatus = CredentialDeploymentStatus.PENDING,
            deploymentTransactionHash = "open-confirmation-hash"
        )
        storage.save(credential)
        val kit = OZSmartAccountKit.create(buildDemoKitConfig(storage = storage))
        try {
            DemoState.setKitInstance(kit)
            val pending = loadPendingCredentials()
            assertEquals(listOf(credential), pending)
            val result = deployPendingAndProvision(pending.single().credentialId)
            assertFalse(result.success)
            assertFalse(result.deploymentConfirmed)
            assertTrue(result.error.orEmpty().contains("Credential 'pending' holds an invalid publicKey"))
            assertEquals(listOf(credential), loadPendingCredentials())
        } finally {
            kit.close()
        }
    }

    @Test
    fun failedRetryWithPreservedConnectionDoesNotClaimConfirmation() = runTest {
        connectedWithBalances()
        val connection = Connection()
        val result = deployPendingAndProvision("credX", sdkCall = {
            throw Exception("deployment failed")
        }, readConnection = connection::read, balances = xlmOnly { fail("no balance read") })
        assertFalse(result.success)
        assertFalse(result.deploymentConfirmed)
        assertEquals("deployment failed", result.error)
        assertConnected("CX", "credX")
        assertEquals("12.0", DemoState.balance)
    }

    @Test
    fun retryWithDifferentCredentialDoesNotClaimConfirmation() = runTest {
        val connection = Connection()
        val result = deployPendingAndProvision("credY", sdkCall = {
            connection.set("CY", "otherCredential")
            throw Exception("deployment failed")
        }, readConnection = connection::read)
        assertFalse(result.success)
        assertFalse(result.deploymentConfirmed)
        assertEquals("deployment failed", result.error)
    }

    @Test
    fun codeRefusalReconcilesDisconnectAndPreservesError() = runTest {
        connectedWithBalances()
        val connection = Connection()
        val error = WalletException.CodeNotAccepted("refused build")
        assertSame(error, assertFailsWith<WalletException.CodeNotAccepted> {
            connectWalletWithConnection({
                connection.set(null, null)
                throw error
            }, connection::read)
        })
        assertDisconnected()
    }

    @Test
    fun transientProvenanceRefusalReconcilesAndTellsUserToRetry() = runTest {
        connectedWithBalances()
        val connection = Connection()
        val error = WalletException.provenanceUnverified(
            "CY", WalletProvenanceReason.INDEXER_TARGET_INCOMPLETE, "the indexer lists the wallet as incomplete"
        )
        val thrown = assertFailsWith<ConnectRetryLaterException> {
            connectWalletWithConnection({
                connection.set(null, null)
                throw error
            }, connection::read)
        }
        assertSame(error, thrown.cause)
        assertDisconnected()
    }

    @Test
    fun ambiguousRestoreReconcilesDroppedConnection() = runTest {
        connectedWithBalances()
        val connection = Connection()
        val ambiguous = ConnectWalletResult.Ambiguous("credY", listOf("CY", "CZ"))
        assertSame(ambiguous, connectWalletWithConnection({
            connection.set(null, null)
            ambiguous
        }, connection::read))
        assertDisconnected()
    }

    @Test
    fun emptyRestoreReconcilesDroppedConnection() = runTest {
        connectedWithBalances()
        val connection = Connection()
        assertNull(connectWalletWithConnection({
            connection.set(null, null)
            null
        }, connection::read))
        assertDisconnected()
    }

    @Test
    fun cancelledCreationReconcilesAndThrowsSameCancellation() = runTest {
        val connection = Connection()
        val error = CancellationException("cancelled")
        assertSame(error, assertFailsWith<CancellationException> {
            createWalletWithConnection("user", true, {}, {
                connection.set("CY", "credY")
                throw error
            }, connection::read)
        })
        assertConnected("CY", "credY")
        assertTrue(ActivityLogState.entries.none { it.message.startsWith("Deployment confirmed.") })
    }

    @Test
    fun cancelledRetryReconcilesAndThrowsSameCancellation() = runTest {
        val connection = Connection()
        val error = CancellationException("cancelled")
        assertSame(error, assertFailsWith<CancellationException> {
            deployPendingAndProvision("credY", sdkCall = {
                connection.set("CY", "credY")
                throw error
            }, readConnection = connection::read)
        })
        assertConnected("CY", "credY")
        assertTrue(ActivityLogState.entries.none { it.message.startsWith("Deployment confirmed.") })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun disconnectWaitsForRetryClassification() = runTest {
        val connection = Connection(null, null)
        val connected = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val retry = async {
            deployPendingAndProvision("credA", sdkCall = {
                connection.set("CA", "credA")
                connected.complete(Unit)
                release.await()
                DeployPendingResult(
                    "CA", fundResult = FundWalletResult(
                        false, error = TransactionException.SubmissionFailed("funding failed")
                    )
                )
            }, readConnection = connection::read, balances = xlmOnly { "0.5" })
        }
        connected.await()
        var disconnectEntered = false
        val disconnect = async {
            disconnectWithConnection({
                disconnectEntered = true
                connection.set(null, null)
            }, connection::read)
        }
        runCurrent()
        assertFalse(disconnectEntered)
        release.complete(Unit)
        val result = retry.await()
        disconnect.await()
        assertFalse(result.success)
        assertTrue(result.deploymentConfirmed)
        assertOneConfirmedError(result.error)
        assertTrue(disconnectEntered)
        assertDisconnected()
    }
}
