package com.soneso.smartdemo.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.soneso.smartdemo.config.DemoConfig
import com.soneso.smartdemo.platform.AppStorage
import com.soneso.smartdemo.util.CoordinationClient
import com.soneso.smartdemo.util.ExternalSignerManagerAdapter
import com.soneso.smartdemo.util.HttpCoordinationClient
import com.soneso.smartdemo.util.RecordingWebAuthnProvider
import com.soneso.smartdemo.wallet.DemoEd25519Adapter
import com.soneso.smartdemo.wallet.WalletConnector
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.StorageAdapter
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnProvider

/** The passkey and wallet address of a stored session, kept in the app's own storage. */
data class SavedWallet(val credentialId: String, val contractId: String)

/**
 * Shared demo state holding the OZSmartAccountKit instance and wallet connection status.
 * Screens observe these values to react to wallet connection changes.
 */
object DemoState {
    /** The OZSmartAccountKit instance, null until configuration is applied. */
    var kit: OZSmartAccountKit? by mutableStateOf(null)
        private set

    /**
     * The wallet-connector adapter backing the external-wallet (Freighter) custody model.
     * Injected as the kit's wallet adapter at initialization; flows query it via
     * [kit.externalSigners] for SelectedSigner.Wallet signers connected through a wallet.
     */
    var walletSignerAdapter: ExternalSignerManagerAdapter? = null
        private set

    /**
     * The demo Ed25519 adapter injected into the kit via
     * OZSmartAccountConfig.externalEd25519Adapter at construction. Created once and reused.
     *
     * Flows that exercise the adapter custody path register verified seeds on it via
     * [DemoEd25519Adapter.add] before submitting and clear them via [DemoEd25519Adapter.clearAll]
     * afterwards. The in-process custody path registers keys on [kit.externalSigners] instead and
     * never touches this adapter.
     */
    var demoEd25519Adapter: DemoEd25519Adapter? = null
        private set

    /**
     * Platform-specific WebAuthn provider, set by platform entry points (MainActivity, AppDelegate,
     * etc.), wrapped so a failed operation can name the passkey that did not sign.
     */
    var webauthnProvider: WebAuthnProvider? = null
        private set

    /** Platform-specific storage adapter, set by platform entry points. */
    var storage: StorageAdapter? = null
        private set

    /** The app's own storage, set by platform entry points. */
    var appStorage: AppStorage? = null
        private set

    /**
     * The wallet saved in [appStorage] from a stored session that the start could not restore; the
     * disconnected main view offers to connect to it. Null when none is saved.
     */
    var savedWallet: SavedWallet? by mutableStateOf(null)
        internal set

    /** Platform-specific wallet connector for external wallet signing (Freighter).
     *  Set by platform entry points. Null on macOS where wallet connection is not supported. */
    var walletConnector: WalletConnector? = null
        private set

    /** Whether a wallet is currently connected. */
    var isConnected: Boolean by mutableStateOf(false)
        private set

    /** The connected wallet's contract address (C-address), null if disconnected. */
    var contractId: String? by mutableStateOf(null)
        private set

    /** The active credential ID (Base64URL), null if disconnected or opened by address. */
    var credentialId: String? by mutableStateOf(null)
        private set

    /**
     * True when the wallet was opened by its address: connected with no passkey credential.
     * Every signed action then asks for its signers.
     */
    val openedByAddress: Boolean
        get() = isConnected && credentialId == null

    /**
     * True while the app starts: the kit initializes and the saved session is restored. Every
     * creation and connection entry waits for it.
     */
    var isStarting: Boolean by mutableStateOf(false)
        internal set

    /** True once the start ran its session restore; a cancelled or failed start runs again. */
    var startupCompleted: Boolean = false
        internal set

    /** The connected wallet's XLM balance (display string), null if unknown. */
    var balance: String? by mutableStateOf(null)
        private set

    /** The DEMO token contract ID, null if not yet deployed. */
    var demoTokenContractId: String? by mutableStateOf(null)
        private set

    /** The connected wallet's DEMO token balance (display string), null if unknown. */
    var demoTokenBalance: String? by mutableStateOf(null)
        private set

    /**
     * Number of pending agent escalations for the connected smart account, driving
     * the approval-inbox bell badge on the main screen. Kept in sync by the inbox
     * poller and the inbox screen; reset to 0 on disconnect.
     */
    var pendingRequestCount: Int by mutableStateOf(0)

    /**
     * Whether the coordination server is reachable: null until the first poll answers,
     * true after a successful poll, false after a failed one. When false, the inbox bell
     * is disabled so the agent-approval feature reads as unavailable instead of broken.
     * Reset to null on disconnect.
     */
    var coordinationAvailable: Boolean? by mutableStateOf(null)

    /**
     * Lazily-created coordination client used by the approval inbox and the
     * pending-count poller. Configured from [DemoConfig.COORDINATION_URL] and
     * [DemoConfig.COORDINATION_TOKEN]. Created once, thread-safely, and reused across screens.
     */
    val coordinationClient: CoordinationClient by lazy {
        HttpCoordinationClient(
            baseUrl = DemoConfig.COORDINATION_URL,
            token = DemoConfig.COORDINATION_TOKEN,
        )
    }

    /**
     * Transaction hashes of approval requests whose on-chain submission already
     * confirmed, keyed by request id. A request recorded here must NEVER be
     * re-submitted on-chain; only its report-back may be retried. Living on the
     * shared state lets the guard survive navigation and be observed by any inbox
     * flow instance rebuilt after a fresh inbox view.
     */
    private val confirmedApprovalHashes = mutableMapOf<String, String>()

    fun setKitInstance(newKit: OZSmartAccountKit) {
        kit = newKit
    }

    /** Records the confirmed on-chain hash (or a sentinel) for an approval request. */
    fun recordConfirmedApprovalHash(requestId: String, hash: String) {
        confirmedApprovalHashes[requestId] = hash
    }

    /** Returns the recorded confirmed hash for [requestId], or null if none. */
    fun confirmedApprovalHash(requestId: String): String? = confirmedApprovalHashes[requestId]

    /** Clears the recorded confirmed hash for [requestId] once its report-back succeeds. */
    fun clearConfirmedApprovalHash(requestId: String) {
        confirmedApprovalHashes.remove(requestId)
    }

    fun setWalletSignerAdapter(adapter: ExternalSignerManagerAdapter?) {
        walletSignerAdapter = adapter
    }

    fun setDemoEd25519Adapter(adapter: DemoEd25519Adapter?) {
        demoEd25519Adapter = adapter
    }

    fun setWebAuthnProvider(provider: WebAuthnProvider?) {
        webauthnProvider = provider?.let { RecordingWebAuthnProvider(it) }
    }

    /**
     * Returns the credential id of the passkey whose prompt failed in the last authentication,
     * when that authentication asked for exactly one passkey, and forgets it.
     */
    fun takeFailedPasskeyCredentialId(): ByteArray? =
        (webauthnProvider as? RecordingWebAuthnProvider)?.takeFailedCredentialId()

    fun setStorage(storageAdapter: StorageAdapter?) {
        storage = storageAdapter
    }

    fun setAppStorage(storage: AppStorage?) {
        appStorage = storage
    }

    fun setWalletConnector(connector: WalletConnector?) {
        walletConnector = connector
    }

    /** Mirrors a kit connection, clearing wallet-specific values when its contract changes. */
    fun applyConnection(contractId: String?, credentialId: String?) {
        if (contractId == null || this.contractId != contractId) {
            balance = null
            demoTokenBalance = null
            pendingRequestCount = 0
        }
        isConnected = contractId != null
        this.contractId = contractId
        this.credentialId = if (contractId != null) credentialId else null
    }

    internal fun readKitConnection(): Pair<String?, String?> {
        val currentKit = kit
        return if (currentKit?.isConnected == true) {
            currentKit.contractId to currentKit.credentialId
        } else {
            null to null
        }
    }

    /** Reconciles the displayed connection with the kit's current connection. */
    fun syncConnection() {
        val (contract, credential) = readKitConnection()
        applyConnection(contract, credential)
    }

    fun updateBalance(newBalance: String?) {
        balance = newBalance
    }

    fun updateDemoToken(contractId: String?) {
        demoTokenContractId = contractId
    }

    fun updateDemoTokenBalance(balance: String?) {
        demoTokenBalance = balance
    }

    fun reset() {
        kit = null
        walletSignerAdapter = null
        demoEd25519Adapter = null
        webauthnProvider = null
        storage = null
        appStorage = null
        savedWallet = null
        // walletConnector is NOT reset — it is a platform-level singleton
        // injected at app startup. Wallet sessions are disconnected in the
        // disconnect flow before reset() is called.
        isConnected = false
        contractId = null
        credentialId = null
        isStarting = false
        startupCompleted = false
        balance = null
        demoTokenContractId = null
        demoTokenBalance = null
        pendingRequestCount = 0
        coordinationAvailable = null
        confirmedApprovalHashes.clear()
        // coordinationClient is NOT reset — it is a lazily-initialised, stateless HTTP client
        // reused across wallet sessions and configured from static DemoConfig values.
    }
}
