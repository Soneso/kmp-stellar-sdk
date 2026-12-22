package com.soneso.smartdemo.flows

/**
 * Business logic for connecting to an existing smart account wallet.
 *
 * Demonstrates the connection paths of the Smart Account SDK:
 *
 * 1. Restore at start -- [OZWalletOperations.connectWallet] without options.
 *    Reconnects the saved session without a prompt, or returns null when there is none.
 *
 * 2. Connect with Passkey -- [OZWalletOperations.connectWallet] with prompt=true.
 *    Prompts for a passkey and opens the wallet it created or the wallet this device
 *    approved it for.
 *
 * 3. Open Wallet by Address -- [OZWalletOperations.connectToContract].
 *    Opens a wallet by its address without a passkey. The SDK checks only that a contract
 *    with accepted code exists there; every signed action then needs its signers selected.
 *
 * 4. Retry Pending Deploy -- [OZWalletOperations.deployPendingCredential] with credentialId.
 *    Used when a previous wallet creation registered the passkey but the on-chain
 *    deployment did not complete. The credential is stored as "pending" until the
 *    contract is successfully deployed.
 *
 * 5. Connect to Your Wallet -- [OZWalletOperations.connectWallet] with the credentialId and
 *    contractId the app saved from a stored session that the restore could not reconnect.
 */

import com.soneso.smartdemo.config.DemoConfig
import com.soneso.smartdemo.platform.AppStorage
import com.soneso.smartdemo.state.ActivityLogState
import com.soneso.smartdemo.state.DemoState
import com.soneso.smartdemo.state.SavedWallet
import com.soneso.smartdemo.token.DemoTokenService
import com.soneso.smartdemo.util.formatStroopsAsXlm
import com.soneso.smartdemo.util.isUserCancellation
import com.soneso.smartdemo.util.BalanceReader
import com.soneso.smartdemo.util.refreshAllBalances
import com.soneso.smartdemo.util.withConnectRetryHint
import com.soneso.stellar.sdk.smartaccount.oz.ConnectWalletResult
import com.soneso.stellar.sdk.smartaccount.oz.CredentialDeploymentStatus
import com.soneso.stellar.sdk.smartaccount.oz.DeployPendingResult
import com.soneso.stellar.sdk.smartaccount.oz.OZWalletOperations
import com.soneso.stellar.sdk.smartaccount.oz.StoredCredential
import com.soneso.stellar.sdk.smartaccount.oz.StoredSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock

/**
 * Result of deploying a pending credential and provisioning it with tokens.
 *
 * @property success True when deployment and XLM funding succeed; [xlmBalance] is populated.
 * @property deploymentConfirmed True on success or a confirmed deployment with a later failure; false otherwise.
 * @property xlmBalance The XLM balance after deployment, formatted for display (e.g. "100.0").
 * @property demoTokenBalance The DEMO balance after minting, or null if minting failed.
 *   DEMO minting failure is non-fatal -- the wallet is still usable with XLM.
 * @property demoMintError Why the DEMO mint failed after a successful deployment, or null.
 * @property error Failure message, including the confirmed-deployment message when a later step fails. Null on success.
 */
data class DeployAndProvisionResult(
    val success: Boolean,
    val deploymentConfirmed: Boolean,
    val xlmBalance: String,
    val demoTokenBalance: String?,
    val error: String?,
    val demoMintError: String? = null
)

internal suspend fun connectWalletWithConnection(
    sdkCall: suspend () -> ConnectWalletResult?,
    readConnection: () -> Pair<String?, String?>,
    balances: BalanceReader = BalanceReader()
): ConnectWalletResult? = connectionFlowMutex.withLock {
    val result = withConnectRetryHint { reconcileConnection(readConnection, sdkCall) }
    if (result is ConnectWalletResult.Connected) {
        forgetSavedWallet(result.contractId)
        refreshAllBalances(result.contractId, balances)
    }
    result
}

private const val SAVED_CREDENTIAL_ID_KEY = "credentialId"
private const val SAVED_CONTRACT_ID_KEY = "contractId"

private fun requireAppStorage(): AppStorage =
    DemoState.appStorage ?: throw IllegalStateException("App storage not set")

private inline fun logStorageFailure(action: String, step: () -> Unit) {
    try {
        step()
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        ActivityLogState.error("Could not $action: ${e.message ?: e}")
    }
}

/**
 * Copies the passkey and wallet address of the stored session, if any, into the app storage. The
 * SDK restores a session only after this device approved its passkey, and removes it when a
 * connect refuses its wallet, so the app keeps its own copy to connect with. A failure is logged.
 */
private suspend fun saveSessionWallet(readSession: suspend () -> StoredSession?) {
    logStorageFailure("save the wallet of the stored session") {
        val session = readSession() ?: return@logStorageFailure
        val storage = requireAppStorage()
        storage.write(SAVED_CREDENTIAL_ID_KEY, session.credentialId)
        storage.write(SAVED_CONTRACT_ID_KEY, session.contractId)
    }
}

/** Shows the wallet saved in the app storage in [DemoState.savedWallet]; a failed read is logged. */
private fun loadSavedWallet() {
    logStorageFailure("read the saved wallet") {
        val storage = requireAppStorage()
        val credentialId = storage.read(SAVED_CREDENTIAL_ID_KEY)
        val contractId = storage.read(SAVED_CONTRACT_ID_KEY)
        DemoState.savedWallet = if (credentialId != null && contractId != null) SavedWallet(credentialId, contractId) else null
    }
}

/** Removes the saved wallet once a connect to [contractId] succeeded; the start restores it from then on. */
private fun forgetSavedWallet(contractId: String) {
    if (DemoState.savedWallet?.contractId != contractId) return
    logStorageFailure("remove the saved wallet") {
        val storage = requireAppStorage()
        storage.remove(SAVED_CREDENTIAL_ID_KEY)
        storage.remove(SAVED_CONTRACT_ID_KEY)
        DemoState.savedWallet = null
    }
}

/**
 * Restores the saved session once the kit is ready, without a passkey prompt, then loads the
 * restored wallet's balances.
 *
 * Calls [OZSmartAccountKit.walletOperations.connectWallet] without options under the connection
 * lock. A restored wallet shows as after a connect, with its balances, and logs "Restored from
 * saved session". Without a saved session nothing is logged. A failure writes one activity log
 * line and leaves the app disconnected. When nothing was restored, the passkey and address of the
 * stored session are copied into the app storage; at every start the wallet saved there shows in
 * [DemoState.savedWallet]. The balances load after the lock is released, so Disconnect does not
 * wait for them.
 */
suspend fun restoreSession() {
    val restored = restoreSavedSession() ?: return
    loadRestoredBalances(restored)
}

/**
 * The restore of [restoreSession] without the balances: returns the restored contract, whose
 * balances the caller loads with [loadRestoredBalances], or null when nothing was restored.
 */
internal suspend fun restoreSavedSession(): String? {
    val kit = DemoState.kit ?: return null
    return restoreSavedSession(
        connect = { kit.walletOperations.connectWallet(it) },
        readConnection = DemoState::readKitConnection,
        readSession = { kit.config.storage.getSession() }
    )
}

internal suspend fun restoreSavedSession(
    connect: suspend (OZWalletOperations.ConnectWalletOptions) -> ConnectWalletResult?,
    readConnection: () -> Pair<String?, String?>,
    readSession: suspend () -> StoredSession?
): String? {
    val result = try {
        connectionFlowMutex.withLock {
            // The default options restore only: no prompt, null without a saved session.
            reconcileConnection(readConnection) { connect(OZWalletOperations.ConnectWalletOptions()) }
        }
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        ActivityLogState.error("Could not restore the saved session: ${e.message ?: e}")
        null
    }
    // Without options the SDK returns Connected or null.
    val restored = (result as? ConnectWalletResult.Connected)?.contractId
    if (restored == null) saveSessionWallet(readSession)
    loadSavedWallet()
    if (restored == null) return null
    ActivityLogState.success("Restored from saved session")
    return restored
}

/** Loads the balances of the restored wallet [contractId]; a failure is logged. */
internal suspend fun loadRestoredBalances(contractId: String, balances: BalanceReader = BalanceReader()) {
    try {
        refreshAllBalances(contractId, balances)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        ActivityLogState.error("Failed to refresh balance: ${e.message ?: e}")
    }
}

/**
 * Connects to an existing wallet with a passkey.
 *
 * SDK workflow:
 * 1. Call [OZSmartAccountKit.walletOperations.connectWallet] with prompt=true.
 *    The SDK reconnects a saved session; without one it prompts for a passkey and opens the
 *    wallet the passkey created or the wallet this device approved it for.
 * 2. On success, update [DemoState] and refresh XLM + DEMO balances.
 *
 * @return [ConnectWalletResult] on success, or null if no wallet was found.
 * @throws Exception if the WebAuthn ceremony fails or the network is unreachable.
 *   Check [isUserCancellation] to distinguish user cancellations from hard errors.
 */
suspend fun connectWithPasskey(): ConnectWalletResult? {
    val kit = DemoState.kit
        ?: throw IllegalStateException("SDK not initialized")

    val result = connectWalletWithConnection(
        sdkCall = { kit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(prompt = true)) },
        readConnection = DemoState::readKitConnection
    )

    // With prompt=true the SDK always prompts if needed, so null is unexpected.
    // We return null defensively in case the platform returns no credential.
    if (result == null) {
        ActivityLogState.info("No wallet session found")
        return null
    }

    when (result) {
        is ConnectWalletResult.Connected -> {
            if (result.restoredFromSession) {
                ActivityLogState.success("Restored from saved session")
            } else {
                ActivityLogState.success("Connected via passkey authentication")
            }
        }
        is ConnectWalletResult.Ambiguous -> {
            // Several derived addresses of the passkey hold a contract. Surface to the UI so the
            // user can pick; the picker's result routes through finalizeConnect.
            ActivityLogState.info(
                "Multiple wallets found for this passkey. Please pick one."
            )
        }
    }
    return result
}

/**
 * Opens the wallet at [contractAddress] without a passkey.
 *
 * SDK workflow:
 * 1. Call [OZSmartAccountKit.walletOperations.connectToContract]. The SDK checks only that a
 *    contract with accepted code exists at the address, clears the saved session and connects
 *    with no credential. Nothing else about the wallet is verified, and every signed action
 *    needs its signers selected.
 * 2. Update [DemoState], log one line naming the address and refresh XLM + DEMO balances.
 *
 * @param contractAddress The C-address of the smart account contract.
 * @return The connected contract address.
 * @throws Exception if the address is not a contract address, no contract with accepted code
 *   exists there, or the network is unreachable.
 */
suspend fun openWalletByAddress(contractAddress: String): String {
    val kit = DemoState.kit
        ?: throw IllegalStateException("SDK not initialized")

    return openWalletByAddress(
        sdkCall = { kit.walletOperations.connectToContract(contractAddress) },
        readConnection = DemoState::readKitConnection
    )
}

internal suspend fun openWalletByAddress(
    sdkCall: suspend () -> String,
    readConnection: () -> Pair<String?, String?>,
    balances: BalanceReader = BalanceReader()
): String {
    val contractId = connectionFlowMutex.withLock { reconcileConnection(readConnection, sdkCall) }
    ActivityLogState.success("Connected headlessly to $contractId")
    // Outside the lock, so Disconnect does not wait for the balances.
    refreshAllBalances(contractId, balances)
    return contractId
}

/**
 * Connects with a given credential ID and contract address. The SDK prompts for the passkey when
 * this device has not approved it for the wallet.
 *
 * Used by the picker that handles `ConnectWalletResult.Ambiguous` and by Connect to Your Wallet.
 *
 * @param credentialId The Base64URL-encoded credential ID of the passkey.
 * @param contractAddress The C-address of the wallet.
 * @return [ConnectWalletResult.Connected] on success, or null if the connect
 *   failed.
 */
suspend fun finalizeConnect(
    credentialId: String,
    contractAddress: String
): ConnectWalletResult.Connected? {
    val kit = DemoState.kit
        ?: throw IllegalStateException("SDK not initialized")

    return finalizeConnect(
        credentialId = credentialId,
        contractAddress = contractAddress,
        connect = { kit.walletOperations.connectWallet(it) },
        readConnection = DemoState::readKitConnection
    )
}

internal suspend fun finalizeConnect(
    credentialId: String,
    contractAddress: String,
    connect: suspend (OZWalletOperations.ConnectWalletOptions) -> ConnectWalletResult?,
    readConnection: () -> Pair<String?, String?>,
    balances: BalanceReader = BalanceReader()
): ConnectWalletResult.Connected? {
    // Supplying contractId bypasses the cascade in the SDK, so the result is
    // always Connected (Ambiguous is by-construction unreachable on this path).
    ActivityLogState.info("Connecting to contract: ${contractAddress.take(8)}...")
    val result = connectWalletWithConnection(
        sdkCall = {
            connect(
                OZWalletOperations.ConnectWalletOptions(
                    credentialId = credentialId,
                    contractId = contractAddress
                )
            )
        },
        readConnection = readConnection,
        balances = balances
    )

    if (result == null) {
        ActivityLogState.error("Failed to connect to contract: $contractAddress")
        return null
    }

    val connected = when (result) {
        is ConnectWalletResult.Connected -> result
        is ConnectWalletResult.Ambiguous -> error(
            "Unreachable: connectWallet with explicit contractId never returns Ambiguous"
        )
    }

    ActivityLogState.success("Connected to contract: ${connected.contractId}")

    return connected
}

/**
 * Connects to [DemoState.savedWallet] with its passkey and address through [finalizeConnect]: the
 * user confirms the passkey once, and the SDK checks the wallet. A connected wallet's saved values
 * are removed before its balances load.
 *
 * @throws Exception if no wallet is saved, the SDK refuses the wallet, or the WebAuthn ceremony
 *   or network call fails. Check [isUserCancellation] to distinguish user cancellations.
 */
suspend fun connectToSavedWallet() {
    val kit = DemoState.kit
        ?: throw IllegalStateException("SDK not initialized")

    connectToSavedWallet(
        connect = { kit.walletOperations.connectWallet(it) },
        readConnection = DemoState::readKitConnection
    )
}

internal suspend fun connectToSavedWallet(
    connect: suspend (OZWalletOperations.ConnectWalletOptions) -> ConnectWalletResult?,
    readConnection: () -> Pair<String?, String?>,
    balances: BalanceReader = BalanceReader()
) {
    val saved = DemoState.savedWallet ?: throw IllegalStateException("No saved wallet")
    finalizeConnect(saved.credentialId, saved.contractId, connect, readConnection, balances)
}

/**
 * Retries a pending wallet deployment for a stored credential.
 *
 * A "pending" credential exists when a wallet creation registered the passkey on the
 * device but the deployment did not complete. Runs [sdkCall] and reconciles [DemoState]
 * with the SDK through [readConnection] whether the call succeeds or throws.
 *
 * The caller holds `connectionFlowMutex`; the Mutex is not reentrant.
 *
 * @param credentialId The Base64URL-encoded credential ID of the pending deployment.
 * @param sdkCall The SDK deployment call for this credential.
 * @param readConnection Reads the SDK's connected credential ID and contract ID.
 * @return The deployment result, including its funding outcome for the provisioning flow.
 */
internal suspend fun retryPendingDeploy(
    credentialId: String,
    sdkCall: suspend () -> DeployPendingResult,
    readConnection: () -> Pair<String?, String?>
): DeployPendingResult {
    ActivityLogState.info("Retrying deployment for ${credentialId.take(16)}...")
    val result = reconcileConnection(readConnection, sdkCall)

    // Funding failure still confirms deployment; return it before the success log.
    if (result.fundResult?.success == false) return result

    ActivityLogState.success("Successfully deployed contract: ${result.contractId}")

    return result
}

private suspend fun deployPendingCredential(
    walletOperations: OZWalletOperations,
    credentialId: String
): DeployPendingResult = walletOperations.deployPendingCredential(
    credentialId = credentialId,
    autoFund = true,
    nativeTokenContract = DemoConfig.NATIVE_TOKEN_CONTRACT
)

/**
 * Deploys a pending wallet and provisions it with XLM and DEMO tokens.
 *
 * Combines [retryPendingDeploy] with DEMO token minting and balance refresh into a
 * single flow function. Both Compose and macOS Swift call sites use this to ensure
 * identical post-deploy provisioning behavior.
 *
 * Steps:
 * 1. Deploy the pending credential via [retryPendingDeploy].
 * 2. Fetch the XLM balance and update [DemoState].
 * 3. Deploy the DEMO token (idempotent) and mint 10,000 DEMO to the wallet.
 * 4. Update [DemoState] with DEMO token contract and balance.
 *
 * DEMO minting is non-fatal: if it fails, the result still indicates success with the
 * XLM balance. This matches the [createWallet] provisioning pattern. When the SDK
 * call fails after the confirmed deployment, or the funding failed, only the XLM balance is
 * loaded, and the result reports the failure.
 *
 * @param credentialId The Base64URL-encoded credential ID of the pending deployment.
 * @param onProgress Callback for progress messages shown in the UI.
 * @return [DeployAndProvisionResult] with deployment status and balances.
 */
suspend fun deployPendingAndProvision(
    credentialId: String,
    onProgress: (String) -> Unit = {}
): DeployAndProvisionResult {
    val kit = DemoState.kit ?: throw IllegalStateException("SDK not initialized")
    return deployPendingAndProvision(
        credentialId = credentialId,
        onProgress = onProgress,
        sdkCall = { deployPendingCredential(kit.walletOperations, credentialId) },
        readConnection = DemoState::readKitConnection
    )
}

internal suspend fun deployPendingAndProvision(
    credentialId: String,
    onProgress: (String) -> Unit = {},
    sdkCall: suspend () -> DeployPendingResult,
    readConnection: () -> Pair<String?, String?>,
    balances: BalanceReader = BalanceReader()
): DeployAndProvisionResult = connectionFlowMutex.withLock {
    // Reconcile the kit's confirmed connection before balance refresh and provisioning.
    val (previousContract, _) = readConnection()
    val connectionResult: DeployPendingResult
    var deployed = false
    try {
        onProgress("Deploying contract...")
        connectionResult = retryPendingDeploy(credentialId, sdkCall, readConnection)
        deployed = true
        if (connectionResult.fundResult?.success != false) refreshAllBalances(connectionResult.contractId, balances)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        val contract = DemoState.contractId
        val connectedCredential = DemoState.credentialId
        val confirmed = contract != null && contract != previousContract && connectedCredential == credentialId
        val error = if (confirmed) deploymentConfirmedError(e) else e.message ?: "Deployment failed"
        return@withLock DeployAndProvisionResult(
            success = false,
            deploymentConfirmed = confirmed,
            // Once deployed, the balance read itself failed and is not repeated.
            xlmBalance = if (confirmed && !deployed) loadXlmBalance(contract, balances.xlm) else "0.0",
            demoTokenBalance = null,
            error = error
        )
    }

    // The returned funding outcome proves confirmation even if this wallet was already connected.
    val funding = connectionResult.fundResult
    if (funding?.success == false) {
        val fundingError = deploymentConfirmedError(funding.error ?: Exception("Funding failed"))
        return@withLock DeployAndProvisionResult(
            success = false,
            deploymentConfirmed = true,
            xlmBalance = loadXlmBalance(connectionResult.contractId, balances.xlm),
            demoTokenBalance = null,
            error = fundingError
        )
    }

    // Step 2: Fetch the XLM balance. The deployment step already called
    // refreshAllBalances which updates DemoState, but we need the value
    // for the result. Fetch it explicitly so we return an accurate value.
    var xlmBalance = "0.0"
    try {
        xlmBalance = balances.xlm(connectionResult.contractId)
        DemoState.updateBalance(xlmBalance)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        // Balance fetch failure is non-fatal; DemoState was already updated
        // by refreshAllBalances in the deployment step.
        xlmBalance = DemoState.balance ?: "0.0"
    }

    // Step 3: Deploy the DEMO token (idempotent) and mint 10,000 DEMO.
    // This is non-fatal -- wallet creation succeeds even if token minting fails.
    var demoTokenBalance: String? = null
    var demoMintError: String? = null
    try {
        onProgress("Deploying demo token...")
        ActivityLogState.info("Deploying demo token...")

        val tokenService = DemoTokenService(
            DemoConfig.RPC_URL,
            DemoConfig.NETWORK_PASSPHRASE
        )
        val tokenResult = tokenService.ensureTokenAndMint(connectionResult.contractId)

        DemoState.updateDemoToken(tokenResult.tokenContractId)
        val mintedFormatted = formatStroopsAsXlm(tokenResult.amountMinted)
        demoTokenBalance = mintedFormatted
        DemoState.updateDemoTokenBalance(mintedFormatted)
        ActivityLogState.success("Minted 10,000 DEMO to wallet")
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        demoMintError = demoMintFailure(e)
        ActivityLogState.error(demoMintError)
    }

    DeployAndProvisionResult(
        success = true,
        deploymentConfirmed = true,
        xlmBalance = xlmBalance,
        demoTokenBalance = demoTokenBalance,
        error = null,
        demoMintError = demoMintError
    )
}

/**
 * Loads the list of pending (not yet deployed) credentials from local storage.
 *
 * SDK workflow:
 * - Calls [OZSmartAccountKit.credentialManager.getPendingCredentials] which reads from
 *   the configured [StorageAdapter] (Android Keystore, iOS Keychain, or in-memory).
 *
 * A credential is "pending" if the passkey was registered but the Stellar deployment
 * transaction was never successfully submitted or confirmed.
 *
 * @return List of [StoredCredential] objects, empty if no pending credentials exist.
 * @throws Exception if the kit is not initialized or storage read fails.
 */
suspend fun loadPendingCredentials(): List<StoredCredential> {
    val kit = DemoState.kit
        ?: throw IllegalStateException("SDK not initialized")

    // getPendingCredentials reads credentials that were registered but whose
    // contracts have not yet been confirmed on-chain.
    return kit.credentialManager.getPendingCredentials()
}

/**
 * Whether a pending credential row offers Retry Deploy.
 *
 * Demo policy: an occupied address already holds a wallet that fails this app's creation
 * checks, so the passkey cannot be deployed there and the row offers no retry. The connected
 * credential offers none either, unless its own deployment is running.
 */
fun showsRetryDeploy(credential: StoredCredential, connectedCredentialId: String?, isDeploying: Boolean): Boolean =
    credential.deploymentStatus != CredentialDeploymentStatus.OCCUPIED &&
        (isDeploying || credential.credentialId != connectedCredentialId)

/**
 * Deletes a pending credential from local storage.
 *
 * SDK workflow:
 * - Calls [OZSmartAccountKit.credentialManager.deleteCredential] which removes
 *   the credential from the configured [StorageAdapter].
 *
 * Use this to clean up credentials for deployments that the user no longer wants to retry.
 *
 * @param credentialId The Base64URL-encoded credential ID to delete.
 * @return True on success, false if the deletion failed.
 * @throws CancellationException if the SDK call is cancelled.
 */
suspend fun deletePendingCredential(credentialId: String): Boolean {
    val kit = DemoState.kit
        ?: throw IllegalStateException("SDK not initialized")

    return deletePendingCredential(credentialId, kit.credentialManager::deleteCredential)
}

// Inject the SDK boundary to test cancellation without platform storage or network I/O.
internal suspend fun deletePendingCredential(
    credentialId: String,
    sdkCall: suspend (String) -> Unit
): Boolean {
    return try {
        // deleteCredential removes the credential from the platform's storage adapter.
        sdkCall(credentialId)
        ActivityLogState.info("Deleted pending credential")
        true
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        ActivityLogState.error("Delete failed: ${e.message}")
        false
    }
}
