package com.soneso.smartdemo.flows

/**
 * Business logic for connecting to an existing smart account wallet.
 *
 * Demonstrates three connection strategies provided by the Smart Account SDK:
 *
 * 1. Auto Connect -- [OZWalletOperations.connectWallet] with prompt=true.
 *    Restores the last connected session if available. If no session exists,
 *    triggers passkey authentication and resolves the contract address via indexer.
 *
 * 2. Connect via Indexer -- Two-step: [authenticatePasskey] then [connectWallet] with credentialId.
 *    Authenticates with a passkey, then uses the indexer service to look up the
 *    smart account contract associated with that credential.
 *
 * 3. Retry Pending Deploy -- [OZWalletOperations.deployPendingCredential] with credentialId.
 *    Used when a previous wallet creation registered the passkey but the on-chain
 *    deployment did not complete. The credential is stored as "pending" until the
 *    contract is successfully deployed.
 */

import com.soneso.smartdemo.config.DemoConfig
import com.soneso.smartdemo.state.ActivityLogState
import com.soneso.smartdemo.state.DemoState
import com.soneso.smartdemo.token.DemoTokenService
import com.soneso.smartdemo.util.fetchXlmBalance
import com.soneso.smartdemo.util.formatStroopsAsXlm
import com.soneso.smartdemo.util.isUserCancellation
import com.soneso.smartdemo.util.refreshAllBalances
import com.soneso.smartdemo.util.withConnectRetryHint
import com.soneso.stellar.sdk.smartaccount.oz.ConnectWalletResult
import com.soneso.stellar.sdk.smartaccount.oz.CredentialDeploymentStatus
import com.soneso.stellar.sdk.smartaccount.oz.DeployPendingResult
import com.soneso.stellar.sdk.smartaccount.oz.OZWalletOperations
import com.soneso.stellar.sdk.smartaccount.oz.StoredCredential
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
    readConnection: () -> Pair<String?, String?>
): ConnectWalletResult? = connectionFlowMutex.withLock {
    val result = withConnectRetryHint { reconcileConnection(readConnection, sdkCall) }
    if (result is ConnectWalletResult.Connected) refreshAllBalances(result.contractId)
    result
}

/**
 * Connects to an existing wallet using Auto Connect.
 *
 * SDK workflow:
 * 1. Call [OZSmartAccountKit.walletOperations.connectWallet] with prompt=true.
 *    The SDK first tries to restore from a saved session. If no session exists,
 *    it triggers a WebAuthn authentication ceremony to identify the wallet.
 * 2. On success, update [DemoState] and refresh XLM + DEMO balances.
 *
 * @return [ConnectWalletResult] on success, or null if no wallet was found.
 * @throws Exception if the WebAuthn ceremony fails or the network is unreachable.
 *   Check [isUserCancellation] to distinguish user cancellations from hard errors.
 */
suspend fun quickConnect(): ConnectWalletResult? {
    val kit = DemoState.kit
        ?: throw IllegalStateException("SDK not initialized")

    // connectWallet with prompt=true: restore from session if available,
    // otherwise trigger a WebAuthn authentication to identify the wallet.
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
            // Indexer returned multiple contracts. Surface to the UI so the
            // user can pick. A refused restored session may have been dropped;
            // the picker's result will route through finalizeConnect.
            ActivityLogState.info(
                "Multiple wallets found for this passkey. Please pick one."
            )
        }
    }
    return result
}

/**
 * Connects to a wallet using the two-step Connect via Indexer flow.
 *
 * SDK workflow:
 * 1. Call [OZSmartAccountKit.walletOperations.authenticatePasskey] to perform a
 *    WebAuthn authentication ceremony and obtain the credential ID.
 * 2. Call [OZSmartAccountKit.walletOperations.connectWallet] with the credential ID.
 *    The SDK uses the indexer to look up the smart account contract associated with
 *    that credential and loads the wallet.
 * 3. On success, update [DemoState] and refresh balances.
 *
 * This flow is used when the user wants to explicitly select their passkey credential
 * before the SDK resolves the associated contract address.
 *
 * @return [ConnectWalletResult] on success, or null if the contract could not be resolved.
 * @throws Exception if the WebAuthn ceremony fails or the indexer lookup fails.
 *   Check [isUserCancellation] to distinguish user cancellations from hard errors.
 */
suspend fun manualConnect(): ConnectWalletResult? {
    val kit = DemoState.kit
        ?: throw IllegalStateException("SDK not initialized")

    // Step 1: Authenticate with the platform's WebAuthn provider to get the credential ID.
    // This triggers the biometric / passkey UI on the device.
    val authResult = kit.walletOperations.authenticatePasskey()
    ActivityLogState.success("Authenticated with credential: ${authResult.credentialId.take(16)}...")

    // Step 2: Connect using the credential ID. The SDK runs the
    // storage -> derivation -> indexer cascade. May return Ambiguous if the
    // indexer reports multiple contracts for this credential.
    ActivityLogState.info("Looking up contract for credential...")
    val result = connectWalletWithConnection(
        sdkCall = {
            kit.walletOperations.connectWallet(
                OZWalletOperations.ConnectWalletOptions(credentialId = authResult.credentialId)
            )
        },
        readConnection = DemoState::readKitConnection
    )

    if (result == null) {
        ActivityLogState.error("Failed to resolve contract for credential")
        return null
    }

    when (result) {
        is ConnectWalletResult.Connected -> {
            ActivityLogState.success("Connected to contract: ${result.contractId}")
        }
        is ConnectWalletResult.Ambiguous -> {
            ActivityLogState.info(
                "Multiple wallets found for this passkey. Please pick one."
            )
        }
    }
    return result
}

/**
 * Connects to a smart account using a known contract address and any registered passkey.
 *
 * This is the recovery flow: the user knows the contract address (saved during wallet
 * creation) and authenticates with a passkey that is registered as a signer on the
 * contract (e.g., a recovery passkey added via a Default context rule).
 *
 * The indexer is not needed -- the contract address is provided directly.
 *
 * @param contractAddress The C-address of the smart account contract.
 * @return [ConnectWalletResult] on success, or null if connection failed.
 */
suspend fun connectWithAddress(contractAddress: String): ConnectWalletResult.Connected? {
    val kit = DemoState.kit
        ?: throw IllegalStateException("SDK not initialized")

    // Step 1: Authenticate with any passkey for this RP.
    val authResult = kit.walletOperations.authenticatePasskey()
    ActivityLogState.success("Authenticated with credential: ${authResult.credentialId.take(16)}...")

    // Step 2: Connect using both the credential ID and the provided contract address.
    return finalizeConnect(
        credentialId = authResult.credentialId,
        contractAddress = contractAddress
    )
}

/**
 * Finalizes a connect when both the credential ID and the contract address
 * are already known, skipping the WebAuthn ceremony.
 *
 * Used by the picker flow that handles `ConnectWalletResult.Ambiguous`: the
 * user has already authenticated with a passkey to produce the ambiguous
 * result, so we re-use that same `credentialId` rather than prompting again.
 *
 * @param credentialId The Base64URL-encoded credential ID from the
 *   authentication that produced the Ambiguous result.
 * @param contractAddress The C-address chosen by the user from the picker.
 * @return [ConnectWalletResult.Connected] on success, or null if the connect
 *   failed.
 */
suspend fun finalizeConnect(
    credentialId: String,
    contractAddress: String
): ConnectWalletResult.Connected? {
    val kit = DemoState.kit
        ?: throw IllegalStateException("SDK not initialized")

    // Supplying contractId bypasses the cascade in the SDK, so the result is
    // always Connected (Ambiguous is by-construction unreachable on this path).
    ActivityLogState.info("Connecting to contract: ${contractAddress.take(8)}...")
    val result = connectWalletWithConnection(
        sdkCall = {
            kit.walletOperations.connectWallet(
                OZWalletOperations.ConnectWalletOptions(
                    credentialId = credentialId,
                    contractId = contractAddress
                )
            )
        },
        readConnection = DemoState::readKitConnection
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
 * Retries a pending wallet deployment for a stored credential.
 *
 * A "pending" credential exists when a wallet creation registered the passkey on the
 * device but the deployment did not complete. Runs [sdkCall], reconciles [DemoState]
 * with the SDK through [readConnection] whether the call succeeds or throws, and
 * refreshes the balances only when funding has not failed.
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

    // Funding failure still confirms deployment; return it before success logs or balance I/O.
    if (result.fundResult?.success == false) return result

    ActivityLogState.success("Successfully deployed contract: ${result.contractId}")
    refreshAllBalances(result.contractId)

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
 * XLM balance. This matches the [createWallet] provisioning pattern.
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
    readConnection: () -> Pair<String?, String?>
): DeployAndProvisionResult = connectionFlowMutex.withLock {
    // Reconcile the kit's confirmed connection before balance refresh and provisioning.
    val (previousContract, _) = readConnection()
    val connectionResult: DeployPendingResult
    try {
        onProgress("Deploying contract...")
        connectionResult = retryPendingDeploy(credentialId, sdkCall, readConnection)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        val contract = DemoState.contractId
        val connectedCredential = DemoState.credentialId
        val confirmed = contract != null && contract != previousContract && connectedCredential == credentialId
        return@withLock DeployAndProvisionResult(
            success = false,
            deploymentConfirmed = confirmed,
            xlmBalance = "0.0",
            demoTokenBalance = null,
            error = if (confirmed) deploymentConfirmedError(e) else e.message ?: "Deployment failed"
        )
    }

    // The returned funding outcome proves confirmation even if this wallet was already connected.
    val funding = connectionResult.fundResult
    if (funding?.success == false) {
        return@withLock DeployAndProvisionResult(
            success = false,
            deploymentConfirmed = true,
            xlmBalance = "0.0",
            demoTokenBalance = null,
            error = deploymentConfirmedError(funding.error ?: Exception("Funding failed"))
        )
    }

    // Step 2: Fetch the XLM balance. retryPendingDeploy already called
    // refreshAllBalances which updates DemoState, but we need the value
    // for the result. Fetch it explicitly so we return an accurate value.
    var xlmBalance = "0.0"
    try {
        xlmBalance = fetchXlmBalance(connectionResult.contractId)
        DemoState.updateBalance(xlmBalance)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        // Balance fetch failure is non-fatal; DemoState was already updated
        // by refreshAllBalances in retryPendingDeploy.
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
