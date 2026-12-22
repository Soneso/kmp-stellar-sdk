package com.soneso.smartdemo.flows

/**
 * Business logic for the main screen.
 *
 * Demonstrates how to:
 * - Initialize OZSmartAccountKit with platform-specific WebAuthn and storage providers
 * - Derive the deterministic DEMO token contract address without a network call
 * - Refresh XLM and DEMO balances for the connected wallet
 * - Disconnect the active wallet session
 *
 * Uses [OZSmartAccountKit] as the entry point to all Smart Account SDK operations.
 */

import com.soneso.smartdemo.config.DemoConfig
import com.soneso.smartdemo.state.ActivityLogState
import com.soneso.smartdemo.state.DemoState
import com.soneso.smartdemo.token.DemoTokenService
import com.soneso.smartdemo.util.BalanceReader
import com.soneso.smartdemo.util.ExternalSignerManagerAdapter
import com.soneso.smartdemo.util.refreshAllBalances
import com.soneso.smartdemo.wallet.DemoEd25519Adapter
import com.soneso.stellar.sdk.smartaccount.oz.InMemoryStorageAdapter
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountConfig
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.StorageAdapter
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Initializes the OZSmartAccountKit and stores it in DemoState.
 *
 * SDK workflow:
 * 1. Derive the deterministic DEMO token contract address and store it in [DemoState]
 *    so [TransferScreen] can reference it immediately without a full deploy.
 * 2. Build an [OZSmartAccountConfig] with RPC URL, network passphrase, WASM hash,
 *    WebAuthn verifier address, relayer URL, indexer URL, and platform-specific providers.
 * 3. Call [OZSmartAccountKit.create] to instantiate the kit.
 * 4. Store the kit in [DemoState] for use by all other flows. It is stored last, so an
 *    initialization cancelled before then leaves no kit and runs again in full.
 *
 * The relayer enables fee-sponsored transactions so wallets do not need XLM for fees.
 * The indexer enables credential-to-contract lookup during wallet connection.
 *
 * The kit uses the providers the platform entry point stored in [DemoState]: the WebAuthn
 * provider as [DemoState.setWebAuthnProvider] wrapped it, so a failed operation can name the
 * passkey that did not sign, and the storage adapter, or an in-memory adapter when none is set.
 */
suspend fun initializeKit() {
    // Derive the DEMO token contract address using the same deterministic salt and admin keypair
    // that DemoTokenService uses for deployment. This is a pure computation — no network call.
    // Storing it here means TransferScreen can show the DEMO option immediately on first launch.
    val tokenAddress = DemoTokenService.deriveTokenContractAddress(DemoConfig.NETWORK_PASSPHRASE)
    DemoState.updateDemoToken(tokenAddress)

    val webauthnProvider = DemoState.webauthnProvider
    val storage = DemoState.storage
    // Wallet (Freighter) custody adapter for SelectedSigner.Wallet signers that sign through a
    // connected external wallet. Supplied as the kit's wallet adapter via config.externalWallet;
    // the kit-owned manager (kit.externalSigners) routes wallet signing through it.
    val walletSignerAdapter = ExternalSignerManagerAdapter()
    walletSignerAdapter.walletConnector = DemoState.walletConnector

    // Ed25519 adapter custody backend for SelectedSigner.Ed25519 signers that route through the
    // adapter path. Injected via config.externalEd25519Adapter and consulted by kit.externalSigners
    // ahead of its in-memory keypair registry. The Approve flow registers verified seeds on it; the
    // Transfer flow uses the in-process path (kit.externalSigners.addEd25519FromRawKey) instead.
    val demoEd25519Adapter = DemoEd25519Adapter()

    val config = buildDemoKitConfig(webauthnProvider, storage, walletSignerAdapter, demoEd25519Adapter)

    // Create the kit instance. This is the main entry point to all SDK operations.
    // The kit constructs its OZExternalSignerManager from the two config adapters and exposes it
    // as kit.externalSigners.
    val kit = OZSmartAccountKit.create(config)
    DemoState.setKitInstance(kit)
    DemoState.setWalletSignerAdapter(walletSignerAdapter)
    DemoState.setDemoEd25519Adapter(demoEd25519Adapter)

    ActivityLogState.success("SDK initialized")

    // Log optional feature availability so developers can see what is enabled.
    if (DemoConfig.DEFAULT_RELAYER_URL.isNotBlank()) {
        ActivityLogState.info("Relayer fee sponsoring enabled")
    }
    if (DemoConfig.DEFAULT_INDEXER_URL.isNotBlank()) {
        ActivityLogState.info("Indexer lookup enabled")
    }
}

/**
 * Refreshes XLM and DEMO token balances for the connected wallet.
 *
 * SDK workflow:
 * 1. Read the connected wallet's contract address from [DemoState].
 * 2. Call [refreshAllBalances] which fetches XLM via the Stellar Asset Contract (SAC)
 *    and DEMO via [ContractClient.invoke], then updates [DemoState].
 *
 * Logs the refreshed balance values on success. Balances that arrive after the app disconnected
 * or connected another wallet are dropped without a log line.
 *
 * @throws IllegalStateException if no wallet is connected (no contract ID available).
 */
suspend fun refreshBalances() = refreshBalances(BalanceReader())

internal suspend fun refreshBalances(balances: BalanceReader) {
    val contractId = DemoState.contractId
        ?: throw IllegalStateException("No contract ID available")

    // refreshAllBalances fetches XLM via SAC and DEMO via ContractClient,
    // then updates DemoState.balance and DemoState.demoTokenBalance.
    if (!refreshAllBalances(contractId, balances)) return

    ActivityLogState.success(
        "Balances refreshed: ${DemoState.balance ?: "0.0"} XLM, ${DemoState.demoTokenBalance ?: "0.0"} DEMO"
    )
}

/**
 * Starts the demo once the platform providers are set: initializes the kit unless it exists, then
 * restores the saved session without a prompt. [DemoState.isStarting] is set before anything can
 * suspend and cleared once the restore ended, so the creation and connection entries wait for it.
 * The start counts as completed at that point and never runs again; the restored wallet's balances
 * load afterwards. A cancelled start, or one whose initialization failed, runs again on the next
 * call. A failed initialization is logged and nothing is restored. Screens start it through
 * [awaitDemoStart].
 */
internal suspend fun startDemo() = startDemo(
    initialize = ::initializeKit,
    restore = { restoreSavedSession() },
    loadBalances = { loadRestoredBalances(it) }
)

internal suspend fun startDemo(
    initialize: suspend () -> Unit,
    restore: suspend () -> String?,
    loadBalances: suspend (String) -> Unit
) {
    if (DemoState.startupCompleted) return
    DemoState.isStarting = true
    val restored: String?
    try {
        if (DemoState.kit == null) {
            try {
                initialize()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                ActivityLogState.error("Failed to initialize SDK: ${e.message}")
                return
            }
        }
        restored = restore()
        DemoState.startupCompleted = true
    } finally {
        DemoState.isStarting = false
    }
    restored?.let { loadBalances(it) }
}

/**
 * Owns the demo's start in [scope], which outlives the screens. [awaitStart] launches [start]
 * unless it runs, and waits for it; a cancelled caller stops waiting while the start goes on, so
 * a screen that disappears never cuts off the restore or the restored balances.
 */
internal class DemoStartup(private val scope: CoroutineScope, private val start: suspend () -> Unit) {
    private var running: Job? = null

    suspend fun awaitStart() {
        val job = running?.takeIf { it.isActive } ?: scope.launch { start() }.also { running = it }
        job.join()
    }
}

private val appStartup by lazy { DemoStartup(MainScope(), ::startDemo) }

/**
 * Runs [startDemo] in an app-wide scope and waits for it. Screens call it to start the demo; the
 * start runs once, and again only after its initialization failed.
 */
suspend fun awaitDemoStart() = appStartup.awaitStart()

/**
 * Disconnects the active wallet session.
 *
 * SDK workflow:
 * 1. Call [OZSmartAccountKit.disconnect] to clear the session state stored by the kit.
 * 2. Update [DemoState] to reflect the disconnected state.
 *
 * After disconnect, [DemoState.isConnected] is false and screens will show the
 * "Connect Wallet" prompt.
 *
 * @throws Exception if the kit is not initialized.
 */
suspend fun disconnect() {
    disconnectWithConnection(
        sdkCall = { DemoState.kit?.disconnect() },
        readConnection = DemoState::readKitConnection
    )
}

// One lock protects connection snapshots even when tasks outlive their screens.
internal val connectionFlowMutex = Mutex()

// Callers hold connectionFlowMutex through reconciliation and any failure classification.
internal suspend fun <T> reconcileConnection(
    readConnection: () -> Pair<String?, String?>,
    block: suspend () -> T
): T = try {
    block()
} finally {
    val (contract, credential) = readConnection()
    DemoState.applyConnection(contract, credential)
}

internal suspend fun disconnectWithConnection(
    sdkCall: suspend () -> Unit,
    readConnection: () -> Pair<String?, String?>
) = connectionFlowMutex.withLock {
    reconcileConnection(readConnection, sdkCall)
    ActivityLogState.info("Wallet disconnected")
}

internal fun buildDemoKitConfig(
    webauthnProvider: WebAuthnProvider? = null,
    storage: StorageAdapter? = null,
    walletSignerAdapter: ExternalSignerManagerAdapter = ExternalSignerManagerAdapter(),
    demoEd25519Adapter: DemoEd25519Adapter = DemoEd25519Adapter()
): OZSmartAccountConfig {
    // Build the SDK configuration from DemoConfig constants.
    // takeIf { isNotBlank() } ensures blank strings are treated as absent (no relayer/indexer).
    return OZSmartAccountConfig(
        rpcUrl = DemoConfig.RPC_URL,
        networkPassphrase = DemoConfig.NETWORK_PASSPHRASE,
        accountWasmHash = DemoConfig.ACCOUNT_WASM_HASH,
        acceptedWasmHashes = DemoConfig.ACCEPTED_WASM_HASHES,
        authDigestSchemes = DemoConfig.AUTH_DIGEST_SCHEMES,
        webauthnVerifierAddress = DemoConfig.WEBAUTHN_VERIFIER_ADDRESS,
        relayerUrl = DemoConfig.DEFAULT_RELAYER_URL.takeIf { it.isNotBlank() },
        indexerUrl = DemoConfig.DEFAULT_INDEXER_URL.takeIf { it.isNotBlank() },
        webauthnProvider = webauthnProvider,
        storage = storage ?: InMemoryStorageAdapter(),
        externalWallet = walletSignerAdapter,
        externalEd25519Adapter = demoEd25519Adapter,
        maxContextRuleScanId = DemoConfig.MAX_CONTEXT_RULE_SCAN_ID.toUInt(),
        // The external wallet builds the demo connects to are not confirmed to sign the
        // address-bound preimage (ENVELOPE_TYPE_SOROBAN_AUTHORIZATION_WITH_ADDRESS), so
        // delegated wallet entries stay on the legacy ADDRESS credential arm. Flip this to
        // the SDK default (true) once a wallet is confirmed to sign the address-bound form.
        useUpgradedAuthForWalletSigners = false,
        // The relayer chain the demo submits through (OpenZeppelin Relayer Channels) parses the
        // submitted auth XDR with a pre-protocol-27 schema and rejects ADDRESS_V2 entries. Legacy
        // ADDRESS entries stay valid on-chain, so the kit requests and builds those instead.
        // Remove this override once the relayer parses protocol-27 XDR.
        useUpgradedAuth = false
    )
}
