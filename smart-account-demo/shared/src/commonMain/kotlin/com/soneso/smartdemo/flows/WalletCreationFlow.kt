package com.soneso.smartdemo.flows

/**
 * Business logic for creating a new smart account wallet.
 *
 * Demonstrates the full wallet creation flow using the Smart Account SDK:
 * 1. Register a passkey via the platform's WebAuthn provider.
 * 2. Deploy the smart account contract through the relayer, which submits and pays.
 * 3. Fund the wallet with XLM via Friendbot.
 * 4. Deploy the DEMO token (if not already deployed) and mint 10,000 DEMO.
 *
 * Uses [OZSmartAccountKit.walletOperations.createWallet] as the main SDK entry point.
 * The DEMO token step is non-fatal -- wallet creation succeeds even if token minting fails.
 */

import com.soneso.smartdemo.config.DemoConfig
import com.soneso.smartdemo.state.ActivityLogState
import com.soneso.smartdemo.state.DemoState
import com.soneso.smartdemo.token.DemoTokenResult
import com.soneso.smartdemo.token.DemoTokenService
import com.soneso.smartdemo.util.fetchXlmBalance
import com.soneso.smartdemo.util.formatStroopsAsXlm
import com.soneso.smartdemo.util.isUserCancellation
import com.soneso.stellar.sdk.smartaccount.oz.CreateWalletResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.withLock

/**
 * Result of passkey registration, confirmed deployment, or a confirmed partial failure.
 *
 * @property credentialId The Base64URL-encoded passkey credential ID registered on the device.
 * @property contractId The derived C-address; deployment is pending when no confirmation is reported.
 * @property laterStepError Null unless deployment confirmed and a later step failed; carries the display message.
 * @property transactionHash The Stellar transaction hash for the deployment, if available.
 * @property xlmBalance The initial XLM balance formatted for display (e.g. "100.0").
 * @property demoTokenBalance The minted DEMO balance formatted for display, or null if minting failed.
 * @property demoMintError Why the DEMO mint failed after a successful creation, or null.
 */
data class WalletCreationResult(
    val credentialId: String,
    val contractId: String,
    val transactionHash: String?,
    val nickname: String?,
    val xlmBalance: String,
    val demoTokenBalance: String?,
    val laterStepError: String? = null,
    val demoMintError: String? = null
)

/** The creation card's deployment and provisioning evidence. */
enum class WalletCreationCardState { PENDING, CONFIRMED, PROVISIONED }

/** Combines this creation's result with its reconciled connection, without assuming provisioning finished. */
fun walletCreationCardState(
    result: WalletCreationResult,
    deployedSuccessfully: Boolean,
    connectedContractId: String?
): WalletCreationCardState = when {
    deployedSuccessfully -> WalletCreationCardState.PROVISIONED
    result.laterStepError != null || connectedContractId == result.contractId -> WalletCreationCardState.CONFIRMED
    else -> WalletCreationCardState.PENDING
}

/**
 * Creates a new smart account wallet with passkey authentication.
 *
 * SDK workflow:
 * 1. Call [OZSmartAccountKit.walletOperations.createWallet] with the specified autoSubmit
 *    and autoFund settings. This triggers the WebAuthn passkey registration on the device,
 *    then optionally deploys the smart account contract through the relayer, which pays.
 * 2. Mirror the kit connection in [DemoState], including when creation throws after confirmation.
 * 3. Fetch the initial XLM balance via the Stellar Asset Contract (SAC).
 * 4. Deploy the DEMO token contract (idempotent) and mint 10,000 DEMO to the wallet.
 *    Failure here is non-fatal -- the wallet was already created successfully.
 *
 * When autoSubmit=false, the passkey is registered and the deployment is signed, but the new
 * wallet is not connected. Any existing connection is preserved; a disconnected demo stays
 * disconnected. Steps 3 and 4 are skipped. The pending wallet can be deployed from its
 * creation result or Connect Wallet, Pending Deployments, via [deployPendingAndProvision].
 * The kit connects only after creation is confirmed and the wallet runs an accepted build.
 * When the creation call fails after that, or the funding failed, the connection stays, the XLM
 * balance is loaded and DEMO provisioning is skipped.
 *
 * The passkey is created using the platform's WebAuthn provider:
 * - Android: Credential Manager
 * - iOS/macOS: AuthenticationServices
 * - Web: navigator.credentials
 *
 * @param username Display name shown in the biometric/passkey prompt.
 * @param autoSubmit If true, deploy the contract immediately after passkey registration.
 * @param onProgress Callback for progress messages shown in the UI.
 * @return [WalletCreationResult] with IDs and balances, or [WalletCreationResult.laterStepError]
 *   when deployment confirmed but a later step failed.
 * @throws Exception if wallet creation fails (passkey cancelled, network error, etc.).
 *   Check [isUserCancellation] to distinguish user cancellations from hard errors.
 */
suspend fun createWallet(
    username: String,
    autoSubmit: Boolean = true,
    onProgress: (String) -> Unit
): WalletCreationResult {
    val kit = DemoState.kit
        ?: throw IllegalStateException("Smart Account Kit not initialized")

    onProgress("Creating wallet...")

    ActivityLogState.info("Creating wallet with username: $username")

    // Step 1: createWallet triggers the WebAuthn ceremony on the device (passkey registration),
    // then authorizes deployment with the shared deployer; the relayer submits and pays.
    // - autoSubmit: controls whether the SDK submits the transaction automatically.
    // - autoFund: if true, the new wallet is funded with XLM via Friendbot after deployment.
    // - nativeTokenContract: the XLM SAC address, used to top up the wallet via Friendbot.
    return createWalletWithConnection(
        username = username,
        autoSubmit = autoSubmit,
        onProgress = onProgress,
        sdkCall = {
            kit.walletOperations.createWallet(
                userName = username,
                autoSubmit = autoSubmit,
                autoFund = autoSubmit,
                nativeTokenContract = DemoConfig.NATIVE_TOKEN_CONTRACT
            )
        },
        readConnection = DemoState::readKitConnection
    )
}

internal suspend fun createWalletWithConnection(
    username: String,
    autoSubmit: Boolean,
    onProgress: (String) -> Unit,
    sdkCall: suspend () -> CreateWalletResult,
    readConnection: () -> Pair<String?, String?>,
    fetchBalance: suspend (contractId: String) -> String = { fetchXlmBalance(it) },
    provisionDemo: suspend (contractId: String) -> DemoTokenResult = {
        DemoTokenService(DemoConfig.RPC_URL, DemoConfig.NETWORK_PASSPHRASE).ensureTokenAndMint(it)
    }
): WalletCreationResult = connectionFlowMutex.withLock {
    val (previousContract, _) = readConnection()
    val result = try {
        reconcileConnection(readConnection, sdkCall)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        val contract = DemoState.contractId
        val credential = DemoState.credentialId
        // A preserved older connection does not prove that this creation confirmed.
        if (contract == null || credential == null || contract == previousContract) throw e
        val laterStepError = deploymentConfirmedError(e)
        return@withLock WalletCreationResult(
            credentialId = credential,
            contractId = contract,
            transactionHash = null,
            nickname = username,
            xlmBalance = loadXlmBalance(contract, fetchBalance),
            demoTokenBalance = null,
            laterStepError = laterStepError
        )
    }

    // A funding failure follows confirmed deployment, so keep the connection and stop provisioning.
    val funding = result.fundResult
    if (funding?.success == false) {
        val fundingError = deploymentConfirmedError(funding.error ?: Exception("Funding failed"))
        return@withLock WalletCreationResult(
            credentialId = result.credentialId,
            contractId = result.contractId,
            transactionHash = result.transactionHash,
            nickname = result.nickname,
            xlmBalance = loadXlmBalance(result.contractId, fetchBalance),
            demoTokenBalance = null,
            laterStepError = fundingError
        )
    }

    if (autoSubmit) {
        ActivityLogState.success("Wallet created successfully")
    } else {
        ActivityLogState.success("Passkey registered (deployment pending)")
    }
    ActivityLogState.info("Credential ID: ${result.credentialId}")
    ActivityLogState.info("Contract ID: ${result.contractId}")

    if (result.transactionHash != null) {
        ActivityLogState.info("Transaction Hash: ${result.transactionHash}")
    }

    // Steps 3-4 only apply when the contract is deployed on-chain.
    var xlmBalance = "0.0"
    var demoTokenBalance: String? = null
    var demoMintError: String? = null

    if (autoSubmit) {
        // Step 3: Fetch the initial XLM balance via the Stellar Asset Contract (SAC).
        // The wallet was funded with XLM via Friendbot.
        xlmBalance = loadXlmBalance(result.contractId, fetchBalance)

        // Step 4: Deploy the DEMO token (idempotent) and mint 10,000 DEMO to the new wallet.
        // The DEMO token is a demo-only Soroban token used to showcase token transfers.
        // This step is non-fatal: if it fails, the wallet was already created and the user
        // can still use XLM transfers. The creation result shows the failure.
        try {
            onProgress("Deploying demo token...")
            ActivityLogState.info("Deploying demo token...")

            // ensureTokenAndMint deploys the contract if not already deployed, then mints to the wallet.
            val tokenResult = provisionDemo(result.contractId)

            // Store the DEMO token contract address for use by TransferScreen.
            DemoState.updateDemoToken(tokenResult.tokenContractId)

            val mintedFormatted = formatStroopsAsXlm(tokenResult.amountMinted)
            demoTokenBalance = mintedFormatted
            DemoState.updateDemoTokenBalance(mintedFormatted)
            ActivityLogState.success("Minted 10,000 DEMO to wallet")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            // DEMO token failure shows on the creation result but does not fail wallet creation.
            demoMintError = demoMintFailure(e)
            ActivityLogState.error(demoMintError)
        }
    }

    WalletCreationResult(
        credentialId = result.credentialId,
        contractId = result.contractId,
        transactionHash = result.transactionHash,
        nickname = result.nickname,
        xlmBalance = xlmBalance,
        demoTokenBalance = demoTokenBalance,
        demoMintError = demoMintError
    )
}

/** Shows the XLM balance of the deployed wallet [contractId] and returns it; a failed read is logged and returns "0.0". */
internal suspend fun loadXlmBalance(contractId: String, fetchBalance: suspend (contractId: String) -> String): String =
    try {
        val balance = fetchBalance(contractId)
        DemoState.updateBalance(balance)
        ActivityLogState.info("Balance: $balance XLM")
        balance
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        ActivityLogState.error("Failed to fetch balance: ${e.message}")
        "0.0"
    }

/** The message the creation result shows when the DEMO deploy or mint failed with [error]. */
internal fun demoMintFailure(error: Throwable): String = "DEMO mint failed: ${error.message ?: error}"


internal fun deploymentConfirmedError(error: Exception): String {
    val message = "Deployment confirmed. A later step failed: ${error.message ?: error}"
    ActivityLogState.error(message)
    return message
}
