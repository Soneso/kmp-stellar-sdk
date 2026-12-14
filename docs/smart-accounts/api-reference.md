# Smart Accounts API Reference

OpenZeppelin Smart Account Kit for Stellar/Soroban. This reference documents all public APIs for creating, managing, and operating smart accounts with WebAuthn/passkey authentication.

**Location**: `com.soneso.stellar.sdk.smartaccount`

**Platform Support**: JVM, iOS/macOS, JavaScript, Android

---

Code examples assume a `suspend` calling context and these imports:

```kotlin
import com.soneso.stellar.sdk.*
import com.soneso.stellar.sdk.smartaccount.core.*
import com.soneso.stellar.sdk.smartaccount.oz.*
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.xdr.*
```

## Table of Contents

1. [Quick Start](#quick-start)
2. [OZSmartAccountKit](#ozsmartaccountkit-main-entry-point)
3. [OZSmartAccountConfig](#ozsmartaccountconfig)
4. [Wallet Operations](#wallet-operations)
5. [Transaction Operations](#transaction-operations)
6. [Credential Management](#credential-management)
7. [Signer Management](#signer-management)
8. [Policy Management](#policy-management)
9. [Context Rule Management](#context-rule-management)
10. [Builder Helpers](#builder-helpers)
11. [Utilities](#utilities)
12. [Multi-Signer Operations](#multi-signer-operations)
13. [External Signer Management](#external-signer-management)
14. [Indexer Client](#indexer-client)
15. [Relayer Client](#relayer-client)
16. [Auth Helpers](#auth-helpers)
17. [Events](#events)
18. [Errors](#errors)
19. [Types](#types)
20. [Constants](#constants)
21. [Platform-Specific Implementations](#platform-specific-implementations)
22. [Error Handling Example](#error-handling-example)
23. [License](#license)

---

## Quick Start

See the [Quick Start in the README](README.md#quick-start) for an end-to-end example covering kit configuration, wallet creation, token transfer, and the reconnection patterns. The sections below document each public symbol in detail.

---

## OZSmartAccountKit (Main Entry Point)

### Factory Method

```kotlin
fun create(
    config: OZSmartAccountConfig
): OZSmartAccountKit
```

Creates a new OZSmartAccountKit instance. Storage and external wallet adapters are configured via `OZSmartAccountConfig`.

**Parameters**:
- `config`: Configuration defining network endpoints, contract addresses, storage, and optional external wallet adapter

**Returns**: Initialized OZSmartAccountKit instance

**Throws**: `ConfigurationException` if `relayerUrl` or the resolved indexer URL is invalid (must be HTTPS or localhost, with a host). All other fields are validated earlier by the `OZSmartAccountConfig` constructor (or `OZSmartAccountConfig.builder(...).build()`).

---

### Properties

#### config
```kotlin
val config: OZSmartAccountConfig
```

The configuration object containing network settings, contract addresses, and operational parameters.

#### events
```kotlin
val events: SmartAccountEventEmitter
```

Event emitter for wallet lifecycle events. Subscribe to receive notifications about wallet operations.

#### isConnected
```kotlin
val isConnected: Boolean
```

True when a contract address is connected. The credential is optional and is absent for a headless `walletOperations.connectToContract()` connection. Reflects in-memory state only; after an app restart, call `walletOperations.connectWallet()` to restore a saved session.

#### isHeadless
```kotlin
val isHeadless: Boolean
```

True when the kit is connected to a contract with no passkey credential (contract address set, `credentialId == null`) -- the state established by `walletOperations.connectToContract()`. Headless connections operate only through the multi-signer / external-signer pipeline; the single-passkey paths reject them.

#### credentialId
```kotlin
val credentialId: String?
```

Base64URL-encoded credential ID of the currently connected wallet, or null when no wallet is connected and for a headless `walletOperations.connectToContract()` connection. Use `isHeadless` to tell a headless connection apart from no connection.

#### contractId
```kotlin
val contractId: String?
```

Contract address (C-address, 56 characters starting with 'C') of the currently connected wallet, or null if not connected.

---

### Manager Properties

#### walletOperations
```kotlin
val walletOperations: OZWalletOperations
```

Access wallet creation, connection, and disconnection operations.

#### transactionOperations
```kotlin
val transactionOperations: OZTransactionOperations
```

Access transaction building, signing, and submission operations.

#### signerManager
```kotlin
val signerManager: OZSignerManager
```

Access signer management operations (add/remove signers to context rules).

#### contextRuleManager
```kotlin
val contextRuleManager: OZContextRuleManager
```

Access context rule operations (add/remove/query rules).

#### policyManager
```kotlin
val policyManager: OZPolicyManager
```

Access policy management operations (add/remove policies).

#### credentialManager
```kotlin
val credentialManager: OZCredentialManager
```

Access credential storage and lifecycle operations.

#### multiSignerManager
```kotlin
val multiSignerManager: OZMultiSignerManager
```

Access multi-signature operations and available signer queries.

#### externalSigners
```kotlin
val externalSigners: OZExternalSignerManager
```

Read-only property exposing the kit-owned [OZExternalSignerManager] — the single front door for all external (non-passkey) signers. Always non-null: the kit constructs the manager from its configuration, injecting the wallet adapter (`OZSmartAccountConfig.externalWallet`) and the Ed25519 adapter (`OZSmartAccountConfig.externalEd25519Adapter`). The multi-signer pipeline routes all wallet (G-address) and Ed25519 signing through this manager.

Use this property to register in-memory keypairs at runtime and to query signing capability before a multi-signer operation that includes `SelectedSigner.Wallet` or `SelectedSigner.Ed25519` selectors.

```kotlin
val config = OZSmartAccountConfig.builder(rpcUrl, networkPassphrase, wasmHash, verifier)
    .externalEd25519Adapter(myHardwareAdapter)
    .build()
val kit = OZSmartAccountKit.create(config)

// Register an in-memory Ed25519 signer at runtime
kit.externalSigners.addEd25519FromRawKey(secretKeyBytes, verifierAddress)

// Register an in-memory wallet (G-address) signer at runtime
kit.externalSigners.addFromSecret("S...")
```

---

### Client Properties

#### indexerClient
```kotlin
val indexerClient: OZIndexerClient?
```

Indexer client. A wallet this device approved for a passkey is one whose stored credential of that passkey records that this device verified the passkey's place in that wallet. A confirmed creation by `createWallet` or `deployPendingCredential`, a verified passkey connect, `confirmPasskeySigner`, and `addNewPasskeySigner` or `sync` once the context rule holds the new signer store this. For a passkey added on this device, the kit skips the creation check. For another wallet this device has not approved, it first tries a creation transaction hash stored with the credential. It reads that transaction from the RPC and Horizon, and otherwise reads the creation transaction the indexer names. Null only when no indexer URL is configured and no built-in default exists for the network (testnet and mainnet have defaults; see `effectiveIndexerUrl()`). Use for looking up contracts by credential ID or signer address, and for retrieving contract details (rules, signers, policies).

```kotlin
val contractId = "CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC"
val credentialId = "Xk3vR8pLq2Tz0bNcY7mWdA"
// Unverified candidates: every wallet that holds the passkey as a signer
val contracts = kit.indexerClient?.lookupByCredentialId(credentialId)

// Get full contract details
val details = kit.indexerClient?.getContract(contractId)
```

#### relayerClient
```kotlin
val relayerClient: OZRelayerClient?
```

Relayer client for fee-sponsored transaction submission. Null when no relayer URL is configured. The SDK uses this internally for transaction submission when a relayer is configured. Direct access is available for advanced use cases.

---

### Lifecycle Methods

#### disconnect
```kotlin
suspend fun disconnect()
```

Disconnects the currently connected wallet, clearing the in-memory connection state and removing the stored session. Stored credentials remain and can be reconnected later.

**Throws**: Propagates exceptions from the storage adapter's `clearSession()`. Safe to call when not connected.

---

#### close
```kotlin
fun close()
```

Closes the kit and releases all held resources: the Soroban RPC, indexer, and relayer HTTP clients, plus in-memory state (event listeners and registered signing keys).

`close()` does not clear the connection state or stored session — call `disconnect()` first if you also want to end the session. The kit must not be used after calling this method.

**Throws**: None

---

#### getDeployer

```kotlin
suspend fun getDeployer(): KeyPair
```

Returns the deployer keypair, resolving to the default if not explicitly configured (see [effectiveDeployer](#effectivedeployer) for the derivation). Its G-address is the account to fund when your own `deployerKeypair` sources transactions (see [Submission route](#submission-route)). With `deployerSigner`, it returns the keypair of the signer's address, which holds no secret key.

**Returns**: The configured or default deployer keypair

**Throws**: `ConfigurationException` if default deployer creation fails

---

## OZSmartAccountConfig

Configuration data class for smart account operations.

```kotlin
data class OZSmartAccountConfig(
    // Required
    val rpcUrl: String,
    val networkPassphrase: String,
    val accountWasmHash: String,
    val webauthnVerifierAddress: String,

    // Optional
    val deployerKeypair: KeyPair? = null,
    val sessionExpiryMs: Long = 604800000L,  // 7 days
    val signatureExpirationLedgers: Int = 720,  // ~1 hour
    val timeoutInSeconds: Int = 30,
    val relayerUrl: String? = null,
    val indexerUrl: String? = null,
    val webauthnProvider: WebAuthnProvider? = null,
    val storage: StorageAdapter = InMemoryStorageAdapter(),
    val externalWallet: ExternalWalletAdapter? = null,
    val externalEd25519Adapter: OZExternalEd25519SignerAdapter? = null,
    val maxContextRuleScanId: UInt = 50u,
    val defaultPolicies: Map<String, SCValXdr> = emptyMap(),
    val useUpgradedAuthForWalletSigners: Boolean = true,
    val useUpgradedAuth: Boolean = true,
    val authDigestSchemes: Map<String, AuthDigestScheme> = emptyMap(),
    val acceptedWasmHashes: List<String>? = null,
    val deployerSigner: OZDeployerSigner? = null,
    val acceptedDeployers: List<String> = emptyList(),
    val acceptedBirthWasmHashes: List<String>? = null,
    val acceptedPolicySets: List<Map<String, SCValXdr>> = emptyList(),
    val horizonUrl: OZHorizonUrl = OZHorizonUrl.NetworkDefault
)
```

**Required Fields**:
- `rpcUrl`: Soroban RPC endpoint (e.g., "https://soroban-testnet.stellar.org")
- `networkPassphrase`: Stellar network passphrase
- `accountWasmHash`: SHA-256 hash of smart account contract WASM (hex string)
- `webauthnVerifierAddress`: Contract address (C-address) for WebAuthn signature verification

**Optional Fields**:
- `deployerKeypair`: Keypair that signs deployments and sources the wallet's RPC transactions. When null and `deployerSigner` is not set, the shared default deployer, which needs a relayer (see [Submission route](#submission-route))
- `deployerSigner`: Signs the deployer's authorization of each wallet creation for an account whose secret key the app does not hold. Transactions go through a relayer, as with the shared default deployer. The constructor throws `ConfigurationException.InvalidConfig` when `deployerKeypair` is also set, or when `address` is not an account address (`G...`). See [OZDeployerSigner](#ozdeployersigner) and [Deployer key on your backend](onboarding.md#deployer-key-on-your-backend)
- `sessionExpiryMs`: Session validity duration in milliseconds
- `signatureExpirationLedgers`: Auth entry signature expiration in ledgers
- `timeoutInSeconds`: Sets each transaction's TimeBounds (`max_time = now + timeoutInSeconds`; `0` = no expiry)
- `relayerUrl`: Optional relayer endpoint for fee sponsoring
- `indexerUrl`: Optional indexer endpoint the kit reads a wallet's creation transaction from when it verifies a wallet this device has not approved. `null` uses the network default
- `webauthnProvider`: Platform-specific WebAuthn provider
- `storage`: Storage adapter for credential persistence (defaults to `InMemoryStorageAdapter()`)
- `externalWallet`: Optional wallet adapter (`ExternalWalletAdapter`) backing the adapter custody model for `SelectedSigner.Wallet` (G-address) signers. The kit injects it into `kit.externalSigners`.
- `externalEd25519Adapter`: Optional Ed25519 adapter (`OZExternalEd25519SignerAdapter`) backing the adapter custody model for `SelectedSigner.Ed25519` signers (hardware wallet, HSM, remote signing service). The kit injects it into `kit.externalSigners`. See [External Signer Management](#external-signer-management).
- `maxContextRuleScanId`: Upper bound on rule IDs to scan when iterating context rules (defaults to 50). Increase if the account has had many add/remove cycles.
- `defaultPolicies`: Policies installed on a new wallet's Default context rule at deploy time, keyed by policy contract address (C...) with the policy's install parameters as the value (see `PolicyInstallParams.toScVal()`). Applied through the contract constructor by `createWallet` and `deployPendingCredential`; a per-call `policies` map must equal it or an entry of `acceptedPolicySets`. Defaults to no policies. Maximum 5. See the `createWallet` `policies` parameter for the built-in policies' install constraints at deploy time.
- `authDigestSchemes`: Maps account WASM hashes (64-character hex) to the `AuthDigestScheme` their `__check_auth` checks. Entries override the built-in table of three builds. Every hash in `acceptedWasmHashes` needs a scheme from one of the two; there is no default scheme. With the wrong scheme the contract rejects every authorization after the signers have signed. Defaults to empty. See [Code Identity](README.md#code-identity).
- `acceptedWasmHashes`: The account builds the kit connects to, as WASM hashes (64-character hex, any case). `null`, the default, accepts `accountWasmHash` alone. `copy()` keeps the value: `null` follows a changed `accountWasmHash`, an explicit list must contain it, and `copy(acceptedWasmHashes = null)` selects the default. `Builder.acceptedWasmHashes(value: List<String>)` takes a list; a builder without the call uses the default. See [Code Identity](README.md#code-identity). The constructor throws `ConfigurationException.InvalidConfig` with one of these messages:
  - `Invalid configuration: acceptedWasmHashes must not be empty; omit it to accept only accountWasmHash`
  - `Invalid configuration: acceptedWasmHashes entry must be a 64-character hex string (SHA-256 of WASM), got: <entry>`
  - `Invalid configuration: acceptedWasmHashes must contain accountWasmHash (<accountWasmHash in lowercase>)`
  - `Invalid configuration: acceptedWasmHashes entry <hash in lowercase> has no digest scheme; add it to authDigestSchemes`
- `resolvedAcceptedWasmHashes` (`val resolvedAcceptedWasmHashes: List<String>`, a read-only property): The accepted hashes as the kit applies them: lowercase, duplicates collapsed, `accountWasmHash` alone when `acceptedWasmHashes` is `null`. `acceptedWasmHashes` returns the value the caller passed.
- `acceptedDeployers`: Account (`G...`) addresses of further deployers. A passkey connect finds a wallet at the address derived from the passkey and the configured deployer or one of these. List a deployer the app used before. Defaults to empty. An entry that is not an account address throws `ConfigurationException.InvalidConfig`.
- `acceptedBirthWasmHashes`: The account builds a wallet may have been created with, as WASM hashes (64-character hex, any case). A passkey connect refuses a wallet created with another build. `null`, the default, accepts `accountWasmHash` alone. A hash listed only here needs no digest scheme; list it in `acceptedWasmHashes` too while wallets run that build. An empty list, an entry that is not 64 hex characters, or a list without `accountWasmHash` throws `ConfigurationException.InvalidConfig`.
- `acceptedPolicySets`: Policy maps, in the form of `defaultPolicies`, that a wallet's constructor may have installed besides `defaultPolicies`. A device that verifies a wallet's creation refuses another map. List the earlier map when `defaultPolicies` changes. Defaults to empty. A set with more than 5 entries or a key that is not a contract address throws `ConfigurationException.InvalidConfig`.
- `horizonUrl`: The Horizon server a device reads a wallet's creation transaction from when the RPC does not hold it. `OZHorizonUrl.NetworkDefault`, the default, is SDF's Horizon on testnet and mainnet, which keeps about one year of history. `OZHorizonUrl.Custom(url)` sets a full-history server for older wallets, and `OZHorizonUrl.Disabled` reads from the RPC only. A custom URL that is blank, uses neither HTTPS nor `http://localhost`, or has no host throws `ConfigurationException.InvalidConfig`.

### Platform-Specific Providers

#### WebAuthnProvider implementations

The SDK provides ready-to-use WebAuthn providers for each platform:

| Platform | Class | Constructor |
|----------|-------|-------------|
| Android | `AndroidWebAuthnProvider` | `AndroidWebAuthnProvider(context, rpId, rpName)` |
| iOS/macOS | `AppleWebAuthnProvider` | `AppleWebAuthnProvider(rpId, rpName)` |
| JS/Web | `JsWebAuthnProvider` | `JsWebAuthnProvider(rpId, rpName)` |

#### StorageAdapter implementations

Storage adapters persist credentials and sessions across app restarts:

| Platform | Class | Description |
|----------|-------|-------------|
| All | `InMemoryStorageAdapter` | Non-persistent, for testing only (default) |
| Android | `AndroidStorageAdapter` | Encrypted storage (EncryptedSharedPreferences) backed by Android Keystore |
| iOS/macOS | `UserDefaultsStorageAdapter` | Persists to UserDefaults |
| JS/Web | `IndexedDBStorageAdapter` | Browser IndexedDB (recommended for web) |
| JS/Web | `LocalStorageAdapter` | Browser localStorage |

#### ExternalWalletAdapter

Interface for delegated (G-address) signers in multi-signer operations. Implement this to integrate external Stellar wallets (e.g., Freighter, Lobstr) that can sign auth entries on behalf of delegated signers. Key methods:

- `canSignFor(address: String): Boolean` — check if the adapter can sign for an address
- `suspend signAuthEntry(preimageXdr: String, options: SignAuthEntryOptions?): SignAuthEntryResult` — sign an auth entry preimage
- `suspend connect(): ConnectedWallet?` — connect to the external wallet
- `suspend disconnect()` — disconnect all wallets
- `suspend disconnectByAddress(address: String)` — disconnect a specific wallet by address (default no-op)
- `getConnectedWallets(): List<ConnectedWallet>` — list connected wallets

The kit-owned `OZExternalSignerManager` (`kit.externalSigners`) composes an `ExternalWalletAdapter` supplied via `OZSmartAccountConfig.externalWallet` and routes `SelectedSigner.Wallet` signing through it. See [External Signer Management](#external-signer-management) for details.

**Factory Methods**:

```kotlin
companion object {
    suspend fun createDefaultDeployer(): KeyPair
    fun builder(
        rpcUrl: String,
        networkPassphrase: String,
        accountWasmHash: String,
        webauthnVerifierAddress: String
    ): Builder
}
```

**Builder**:

```kotlin
fun createConfig(
    storage: StorageAdapter,
    externalWallet: ExternalWalletAdapter,
    webauthnProvider: WebAuthnProvider
) = OZSmartAccountConfig.builder(
    rpcUrl = "https://soroban-testnet.stellar.org",
    networkPassphrase = "Test SDF Network ; September 2015",
    accountWasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1",
    webauthnVerifierAddress = "CCJZ5DGASBWQXR5MPFCJXMBI333XE5U3FSJTNQU7RIKE3P5GN2K2WYD5"
)
    .sessionExpiryMs(86400000L)  // 1 day
    .relayerUrl("https://relayer.example.com")
    .storage(storage)
    .externalWallet(externalWallet)
    .webauthnProvider(webauthnProvider)
    .build()
```

**Instance Methods**:

#### effectiveDeployer

```kotlin
suspend fun effectiveDeployer(): KeyPair
```

Returns the deployer keypair that will be used for contract deployment and transaction submission. If `deployerKeypair` is explicitly set in the config, that value is returned. With `deployerSigner`, the keypair of the signer's address is returned, which holds no secret key. Otherwise, a deterministic keypair is derived from `SHA-256("openzeppelin-smart-account-kit")`, always producing the same deployer address. This shared default never sources or pays a transaction (see [Submission route](#submission-route)). The deployer does not control user wallets.

**Returns**: The configured deployer or the default deterministic deployer

**Throws**: `ConfigurationException` if default deployer creation fails

#### effectiveIndexerUrl

```kotlin
fun effectiveIndexerUrl(): String?
```

Returns the indexer URL that will be used after applying fallback logic. If `indexerUrl` is explicitly set in the config, that value is returned. Otherwise, the SDK falls back to the built-in default URL for the network (testnet and mainnet have built-in defaults).

**Returns**: The resolved indexer URL, or null if no URL is configured and no default exists for the network

---

## Wallet Operations

### OZWalletOperations

Manages wallet creation and connection.

```kotlin
val kit = OZSmartAccountKit.create(config)
val walletOps = kit.walletOperations
```

---

#### createWallet

```kotlin
suspend fun createWallet(
    userName: String = "Smart Account User",
    autoSubmit: Boolean = false,
    autoFund: Boolean = false,
    nativeTokenContract: String? = null,
    forceMethod: SubmissionMethod? = null,
    policies: Map<String, SCValXdr>? = null
): CreateWalletResult
```

Creates a new smart account wallet with WebAuthn passkey authentication.

With `autoSubmit = true`, the call submits the transaction and waits for the network to confirm it. It then checks the transaction that the network confirmed under the hash the relayer or the RPC returned. That transaction must be in a ledger, which the network reports with a number of at least 1, and contain this wallet creation exactly once. Only then does the call store the credential as approved, connect the kit to the new wallet, emit `WalletConnected`, and save the session. Funding with `autoFund` follows. This approval lets later connects on this device skip reading the creation. When the submission or the confirmation fails, the kit keeps its previous connection and session. The call stores the transaction hash in `deploymentTransactionHash` as soon as it knows it. The network may still create the wallet after a failed send request to the RPC. The same holds after a confirmation that times out or a confirmed transaction that fails the check, so these leave the credential `PENDING`. A refusal before the transaction reaches the network, a relayer that gives no answer or no hash, and an on-chain failure mark it `FAILED`. They do so only when no contract exists at its address; otherwise the credential stays unchanged.

With `autoSubmit = false`, the call returns the signed transaction, or the relayer payload for the shared default deployer or a `deployerSigner`. It leaves the kit's connection and session as they are, so `fundWallet` and the signing operations act on the previous wallet. The credential stays in storage with status `PENDING`. To deploy the wallet, take one of two ways:

- Submit the returned `signedTransactionXdr` yourself, or send the `relayerPayload` to a relayer. Once the network confirms it, connect with `connectWallet(ConnectWalletOptions(credentialId = credentialId))`, using the `credentialId` of the result. That connect verifies the wallet's creation and prompts for the passkey, and it can throw the verification errors of [connectWallet](#connectwallet).
- Call [deployPendingCredential](#deploypendingcredential). It builds and signs a new deployment from the stored credential. Pass the `policies` of this call to it again; without them it installs `OZSmartAccountConfig.defaultPolicies`.

When the app cancels the coroutine that runs the call, the call throws `CancellationException`. A call canceled before it starts shows no passkey prompt and stores no credential. If the passkey prompt returns after the app cancels the call, `createWallet` saves the credential as `PENDING` before it throws. A call canceled later does not mark the credential `FAILED` or connect the kit. A call canceled before the approval does not approve the credential. A connection the call has already made stays, unless the code check refuses the wallet. A credential update that has already started may complete, and a submitted transaction stays submitted.

**Parameters**:
- `userName`: Display name for the user
- `autoSubmit`: Whether to automatically submit the deploy transaction. With the shared default deployer or a `deployerSigner`, the relayer submits it and pays. A `deployerKeypair` with its secret key sources the transaction and pays the fees unless a relayer sponsors them through a fee bump. Your own deployer's account must exist; see [Deployer](onboarding.md#deployer).
- `autoFund`: Whether to fund the wallet with [fundWallet](#fundwallet) after deployment (testnet only). A funding error does not throw; it is in `fundResult`
- `nativeTokenContract`: Required if `autoFund` is true; the native token contract address
- `forceMethod`: Optional override to force relayer or RPC submission (default: auto-detect based on config)
- `policies`: Policies to install on the new wallet's Default context rule at deploy time (via the contract constructor), keyed by policy contract address (C...) with the policy's install parameters as the value (see `PolicyInstallParams.toScVal()`). When null (default), `OZSmartAccountConfig.defaultPolicies` is used. A map you pass must equal `defaultPolicies` or an entry of `acceptedPolicySets`: a connect verifies the wallet's creation against these maps, so a wallet created with another map could not connect. Another map throws `ValidationException.InvalidInput` (7003). Validated before the passkey ceremony, so an invalid policy config fails without creating an orphaned credential. Maximum 5 policies. Note the built-in policies' own install rules apply against this Default rule and its single initial signer: a spending-limit policy installs only on CallContract rules and cannot be installed here, and a threshold must not exceed the signer count. A threshold of 1 installs and keeps the rule at 1-of-N as more signers are added; beyond that, constructor policies are primarily useful for custom policies.

**Returns**: `CreateWalletResult` containing credential ID, contract address, the signed transaction XDR or the relayer payload, optional transaction hash, funding outcome, and nickname

**Throws**:
- `WebAuthnException.NotSupported`: No WebAuthn provider configured
- `WebAuthnException.Cancelled` (4004): The user dismissed the passkey prompt
- `WebAuthnException.RegistrationFailed` (4001): The passkey registration failed. Other `WebAuthnException` types from the provider reach the caller unchanged
- `ValidationException`: Invalid inputs or missing required parameters
- `ValidationException.InvalidInput` (7003): `policies` that equal neither `defaultPolicies` nor an entry of `acceptedPolicySets`, before the passkey prompt; or a passkey whose credential ID makes the signer key data longer than 256 bytes
- `TransactionException`: Deployment failed
- `TransactionException.SubmissionFailed` (5003): The deployment failed in one of these cases:
  - With `autoSubmit`, the shared default deployer or a `deployerSigner` has no relayer to submit through, or `forceMethod` is `SubmissionMethod.RPC`. The call throws before the passkey prompt.
  - The deployer holds no secret key and `deployerSigner` is not set. The call throws before the passkey prompt, also without `autoSubmit`.
  - With `autoSubmit`, `forceMethod` is `SubmissionMethod.RELAYER` and no relayer is configured.
  - The request to the relayer or the RPC failed, or the relayer reported an error.
  - The relayer or the RPC returned no transaction hash or an empty one. For the hash a relayer returns, see [RelayerResponse](#relayerresponse).
  - The RPC answered the send with `TRY_AGAIN_LATER` or `ERROR`. The message names the status and, when the RPC returns it, the result XDR.
  - The transaction failed on-chain.
  - The confirmed transaction names no ledger number of at least 1, is unavailable, has another hash, or does not contain this wallet creation exactly once. The credential then stays `PENDING`. A relayer may report a fee bump by its own hash or by its inner transaction's hash; both are accepted.
- `TransactionException.Timeout` (5004): The network did not confirm the deployment within 10 status polls, 2 seconds apart. A poll that fails on the network counts as one of them
- `TransactionException.SigningFailed` (5002): The `deployerSigner` threw, or its result failed a check of [OZDeployerSigner](#ozdeployersigner). The stored credential is `FAILED` when no contract exists at its address, otherwise unchanged; [deployPendingCredential](#deploypendingcredential) can retry the deployment
- `WalletException.CodeNotAccepted`: The deployed wallet runs code that is not in `acceptedWasmHashes`, checked only with `autoSubmit` and `autoFund`. The kit disconnects from the new wallet and removes its session. See [WalletException](#walletexception)
- `CredentialException`: Credential storage failed
- `StorageException`: Storage write failed
- `CancellationException`: The app canceled the coroutine that runs the call

**Example**:

```kotlin
// Create without deploying
val wallet1 = walletOps.createWallet(userName = "Alice", autoSubmit = false)
println("Created: ${wallet1.contractId}")

// Create, deploy, and fund
val wallet2 = walletOps.createWallet(
    userName = "Bob",
    autoSubmit = true,
    autoFund = true,
    nativeTokenContract = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC"
)
println("Funded: ${wallet2.fundResult?.success}")
```

---

#### connectWallet

```kotlin
suspend fun connectWallet(
    options: ConnectWalletOptions = ConnectWalletOptions()
): ConnectWalletResult?

data class ConnectWalletOptions(
    val credentialId: String? = null,
    val contractId: String? = null,
    val fresh: Boolean = false,
    val prompt: Boolean = false
)
```

Connects to an existing smart account wallet. Returns `null` when no session exists and no WebAuthn prompt is requested, enabling a two-phase connect pattern.

The non-null result is one of two arms (see [ConnectWalletResult](#connectwalletresult)):
- `Connected`: a single contract was resolved and verified; kit state is set and a session is saved. When the passkey's stored credential records this device's approval of another wallet, that credential stays unchanged and no session is saved.
- `Ambiguous`: several addresses derived from the passkey hold a contract. They are unverified candidates. The kit state is NOT set; the caller must let the user pick a contract from `candidates` and reconnect with the chosen `contractId` and the `credentialId` from the result. That connect verifies the wallet and prompts for the passkey.

`Ambiguous` is unreachable when `contractId` is supplied or the passkey's stored record names a contract.

**Options Decision Matrix**:

| Options | Behavior |
|---------|----------|
| (default) | Session restore; return `null` if no session |
| `credentialId` (optionally plus `contractId`) | Skip session restore; trigger WebAuthn unless this device approved the wallet or added the passkey to it; with `fresh = true` always trigger WebAuthn |
| `fresh = true` | Skip session, always trigger WebAuthn |
| `prompt = true` | Session restore; trigger WebAuthn if no session |
| `fresh = true, prompt = true` | `fresh` takes priority, always trigger WebAuthn |

**Session restore** (default options): the kit reconnects the stored session without a prompt only when this device approved the session's wallet or added the session's passkey to it. It still checks the wallet's code, the build stored with the credential against `acceptedBirthWasmHashes`, and the context rule. An expired session, a session without such a credential (before any network read), and a restore refused with `CodeNotAccepted`, `ProvenanceUnverified`, `OwnershipUnverified` or `NotFound` end the session. The kit clears the stored session and ends a connection made with it, but only while that connection has not changed since the restore began. When the connection or the stored session changed meanwhile, nothing is cleared or emitted. The kit emits `SessionExpired` for an expired session, then `WalletDisconnected` when it ended a connection. The call then returns `null`, or prompts for the passkey when `prompt = true` is set. A failed clear throws its `StorageException`, keeps the connection and emits no event. Other request errors, such as a transport error, are thrown and keep the session.

**Contract lookup** (when `credentialId` is provided or WebAuthn was triggered):

1. The target is the `contractId` option, else the contract the passkey's stored record names. A `contractId` must be an address derived from the passkey or that record's contract; another throws `WalletException.ProvenanceUnverified` with reason `NOT_DERIVED_ADDRESS` before any request.
2. Without either, the kit reads the passkey's derived addresses, one for the configured deployer and one for each `acceptedDeployers` entry. If none holds a contract, the call throws `WalletException.NotFound`. If one does, it is the target. If several do, the call returns `Ambiguous(candidates)` with those addresses, unverified.
3. The kit verifies the target's code and the passkey's context rule, which must be unexpired and hold the passkey's signer exactly once. For a wallet this device approved, or a passkey this device added to it, the kit checks the build stored with the credential against `acceptedBirthWasmHashes`. Otherwise it verifies the wallet's creation and a passkey assertion. It reads the creation by the stored transaction hash or the creation transaction the indexer names, from the RPC, then from Horizon (`horizonUrl`). An assertion from a prompt or `fresh = true` is always verified.

A `FAILED` credential whose contract is not on-chain throws `WalletException.NotFound` with a message that suggests `deployPendingCredential()` or `deleteCredential()`. A verified connect stores the credential as approved (`DEPLOYED` with `birthWasmHash`). Only `deleteCredential` and `clearAll` remove a credential.

**Code check**: every connect checks the code of the contract it connects to, with the instance entry the on-chain verification reads, so the check adds no RPC request. A refusal throws `WalletException.CodeNotAccepted` before the kit connects. A session restore does not throw it; it ends the session as **Session restore** describes. A connection the kit holds to another wallet stays. See [Code Identity](README.md#code-identity).

**Throws**:
- `WebAuthnException`: Authentication failed or the user dismissed the prompt (only when WebAuthn is triggered)
- `WalletException.CodeNotAccepted`: The contract runs code that is not in `acceptedWasmHashes`, or no WASM code. A session restore does not throw it
- `WalletException.NotFound`: No contract at the target or at any derived address of the passkey, or a `FAILED` credential whose contract is not on-chain
- `WalletException.ProvenanceUnverified` (2006): The wallet's creation cannot be verified, or a `contractId` is not a derived address of the passkey or its record's contract. `reason.isPermanent` tells whether checking again can succeed
- `WalletException.OwnershipUnverified` (2007): The passkey neither created the wallet nor is a passkey added to it that this device approved, its context rule does not hold it, or the WebAuthn verifier refuses its assertion
- `WalletException.IndexerBehind` (2008): The indexer has not indexed the wallet yet; retry later
- `ValidationException`: Invalid options, or malformed deployer config (from `deriveContractAddress`)
- `ValidationException.InvalidAddress`: A malformed `contractId`
- `TransactionException.SimulationFailed`: The context rule read or the assertion check failed for another reason than a refusal
- `StorageException`: The session or a credential record cannot be read, the session cannot be saved, or a restore cannot clear the session. When the session cannot be saved, the kit keeps its previous connection and emits no `WalletConnected`
- `TransactionException`: Internal XDR encoding failure (from `deriveContractAddress`)
- `IllegalArgumentException`: The wallet lookup response cannot be parsed. The stored session stays, so the app can retry
- `SorobanRpcException`: An RPC call failed with a server-side error. Transport failures propagate as their original types. The stored session stays
- `IndexerException`: The indexer call failed for transport or server reasons

**Example**:

```kotlin
import com.soneso.stellar.sdk.smartaccount.oz.OZWalletOperations.ConnectWalletOptions

// Phase 1: Silent restore at app launch (returns null if no session)
when (val result = walletOps.connectWallet()) {
    null -> {
        // No saved session — show a "Connect" button in the UI
    }
    is ConnectWalletResult.Connected -> {
        println("Silently reconnected to ${result.contractId}")
    }
    is ConnectWalletResult.Ambiguous -> {
        // Unreachable for the silent restore path
    }
}

// Phase 2: User taps "Connect" — triggers WebAuthn if no session
val result = walletOps.connectWallet(ConnectWalletOptions(prompt = true))
when (result) {
    null -> { /* unreachable when prompt = true */ }
    is ConnectWalletResult.Connected -> println("Connected: ${result.contractId}")
    is ConnectWalletResult.Ambiguous -> {
        // Let the user pick, then reconnect with credentialId and the chosen contractId.
        // That connect verifies the wallet and prompts for the passkey.
        val chosen = userPicker(result.candidates)
        walletOps.connectWallet(
            ConnectWalletOptions(
                credentialId = result.credentialId,
                contractId = chosen
            )
        )
    }
}

// Force fresh authentication
walletOps.connectWallet(ConnectWalletOptions(fresh = true))

// Direct connection: with a contractId, the result on success is Connected
walletOps.connectWallet(
    ConnectWalletOptions(
        credentialId = "Xk3vR8pLq2Tz0bNcY7mWdA",
        contractId = "CCJZ5DGASBWQXR5MPFCJXMBI333XE5U3FSJTNQU7RIKE3P5GN2K2WYD5"
    )
)
```

---

#### connectToContract

```kotlin
suspend fun connectToContract(contractId: String): String
```

Connects to an existing smart account by its contract address alone, with no passkey credential and no WebAuthn ceremony. Validates the address is a contract address (`C...`), verifies the contract exists on-chain (a one-shot existence check, not a poll), clears any previously saved session, then sets the connected state with a null credential and emits `SmartAccountEvent.HeadlessConnected(contractId)`. After the call, `isConnected` and `isHeadless` are both `true`, `contractId` is the connected address, and `credentialId` is null.

Intended for backends and autonomous signers (for example a reference agent holding an Ed25519 key) that operate through the multi-signer / external-signer pipeline.

Before it clears the session, the call checks the code of the contract with the instance entry of the existence check. See [Code Identity](README.md#code-identity).

**Operating boundary**: a headless connection holds no passkey credential. The single-passkey signing paths (`transactionOperations.submit`, `executeAndSubmit`, `transfer`, `contractCall`, `adminContractCall`, and any manager operation left at the default empty `selectedSigners`) therefore reject it with `WalletException.HeadlessConnection`. Drive these through the multi-signer / external-signer pipeline (calls made with a non-empty `selectedSigners`) instead. `transactionOperations.fundWallet` is the exception: it works headlessly on testnet because it signs with a temporary keypair and never routes through the single-passkey submit path.

**Parameters**:
- `contractId`: Smart account contract address (`C...` strkey) to attach to.

**Returns**: The connected contract address (the validated `contractId`).

**Throws**:
- `ValidationException.InvalidAddress`: `contractId` is not a valid C-address
- `WalletException.NotFound`: no contract instance exists at `contractId`
- `IllegalArgumentException`: The wallet lookup response cannot be parsed
- `WalletException.CodeNotAccepted`: the contract runs code that is not in `acceptedWasmHashes`, or no WASM code. The kit does not connect, and the saved session of another wallet stays
- `SorobanRpcException`: The existence check failed with a server-side RPC error. Transport failures propagate as their original types

**Example**:

```kotlin
// Backend or autonomous signer: attach to a known smart account, no passkey
val contractId = kit.walletOperations.connectToContract("CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC")
println("Headless: ${kit.isHeadless}") // true

// Register an Ed25519 signer and sign through the multi-signer pipeline
val publicKey = kit.externalSigners.addEd25519FromRawKey(secretKeyBytes, verifierAddress)
val result = kit.multiSignerManager.multiSignerTransfer(
    tokenContract = "C...",
    recipient = "C...",
    amount = "10",
    selectedSigners = listOf(
        SelectedSigner.Ed25519(verifierAddress = verifierAddress, publicKey = publicKey)
    )
)
```

---

#### authenticatePasskey

```kotlin
suspend fun authenticatePasskey(
    challenge: ByteArray? = null,
    credentialIds: List<String>? = null
): AuthenticatePasskeyResult
```

Authenticates with a passkey without connecting to a wallet. See [AuthenticatePasskeyResult](#authenticatepasskeyresult) for the result shape.

Use this to sign a challenge of your own and in multi-signer flows. The result is no proof for `connectWallet`, which runs its own assertion; to connect with one prompt, call `connectWallet(ConnectWalletOptions(prompt = true))`.

**Parameters**:
- `challenge`: Optional challenge bytes (generates random 32 bytes if null)
- `credentialIds`: Optional list of Base64URL-encoded credential IDs. When provided, the OS/browser only offers these specific passkeys during authentication. When null, all passkeys for this Relying Party are offered.

**Returns**: `AuthenticatePasskeyResult` with credential ID, signature, and public key

**Throws**:
- `WebAuthnException`: Authentication failed, no provider is configured, or the user dismissed the prompt
- `ValidationException`: Signature normalization failed
- `StorageException.ReadFailed`: A stored credential cannot be read

---

#### deployPendingCredential

```kotlin
suspend fun deployPendingCredential(
    credentialId: String,
    autoSubmit: Boolean = true,
    autoFund: Boolean = false,
    nativeTokenContract: String? = null,
    forceMethod: SubmissionMethod? = null,
    policies: Map<String, SCValXdr>? = null
): DeployPendingResult
```

Deploys a wallet from a previously created pending credential. Use this to retry a failed deployment or to deploy a wallet that was created with `createWallet(autoSubmit = false)`. It builds and signs a new deployment from the stored credential. The credential must record neither this device's approval of a wallet nor a context rule ID, and must hold a valid uncompressed P-256 public key. Its `contractId` must be empty or the address the kit derives from the credential ID, the configured deployer, and the network passphrase.

With `autoSubmit = true`, the call submits the transaction and connects the kit to the wallet once the network confirms the wallet creation. The checks and their order are those of [createWallet](#createwallet). With `autoSubmit = false`, it returns the signed transaction or the relayer payload and leaves the kit's connection, its session, and the stored credential as they are, so a `FAILED` credential keeps its status. Once the network confirms a transaction you submitted yourself, connect with `connectWallet(ConnectWalletOptions(credentialId = credentialId))`: [connectWallet](#connectwallet) connects a `PENDING` or `FAILED` credential whose wallet is on-chain with accepted code. It also verifies the wallet's creation, prompts for the passkey, and stores the record as approved.

**Parameters**:
- `credentialId`: Base64URL-encoded credential ID of the pending credential
- `autoSubmit`: Whether to submit the deploy transaction (default: true)
- `autoFund`: Whether to fund the wallet with [fundWallet](#fundwallet) after deployment (default: false, testnet only). A funding error does not throw; it is in `fundResult`
- `nativeTokenContract`: Required if `autoFund` is true; the native token contract address
- `forceMethod`: Optional override to force relayer or RPC submission (default: auto-detect based on config)
- `policies`: Policies to install on the Default context rule at deploy time, keyed by policy contract address (C...). When null (default), `OZSmartAccountConfig.defaultPolicies` is used. A map you pass must equal `defaultPolicies` or an entry of `acceptedPolicySets`, as for [createWallet](#createwallet). Constructor args are not part of the contract-address preimage, so the derived address is unchanged. Maximum 5 policies.

**Returns**: `DeployPendingResult` containing contract address, the signed transaction XDR or the relayer payload, optional transaction hash, and funding outcome

**Throws**:
- `CredentialException`: Credential not found in storage or missing required fields
- `CredentialException.Invalid` (3003): The credential records this device's approval of a wallet, carries a context rule ID, or holds an invalid public key, or its stored contract ID differs from the derived address. The call throws before it builds the transaction. A differing address means that the configured deployer or network is not the one that derives the stored address. Configure the deployer and the network that `createWallet` used for this credential, or delete the credential and create a new wallet
- `ValidationException`: `autoFund` is true but `nativeTokenContract` is null
- `ValidationException.InvalidInput` (7003): `policies` that equal neither `defaultPolicies` nor an entry of `acceptedPolicySets`, or a credential ID that makes the signer key data longer than 256 bytes
- `TransactionException`: Building, simulating, or submitting the deploy transaction failed
- `TransactionException.SubmissionFailed` (5003) and `TransactionException.Timeout` (5004): The cases and their effect on the connection are those of [createWallet](#createwallet). The deployer refusals listed there come before the call builds the transaction and leave the credential as it is
- `TransactionException.SigningFailed` (5002): The `deployerSigner` threw, or its result failed a check of [OZDeployerSigner](#ozdeployersigner). The credential is marked `FAILED` when no contract exists at its address, otherwise unchanged; call `deployPendingCredential` again to retry
- `WalletException.CodeNotAccepted`: The deployed wallet runs code that is not in `acceptedWasmHashes`, checked only with `autoSubmit` and `autoFund`. The kit disconnects from the new wallet and removes its session. See [WalletException](#walletexception)
- `CancellationException`: The app canceled the coroutine that runs the call. The effect on the credential and the connection is that of [createWallet](#createwallet)

**Example**:

```kotlin
// Retry a failed deployment
val result = walletOps.deployPendingCredential(
    credentialId = "Xk3vR8pLq2Tz0bNcY7mWdA",
    autoSubmit = true
)
println("Deployed: ${result.contractId}, tx: ${result.transactionHash}")

// Build the deployment without submitting (for external submission)
val deferred = walletOps.deployPendingCredential(
    credentialId = "Xk3vR8pLq2Tz0bNcY7mWdA",
    autoSubmit = false
)
println(deferred.signedTransactionXdr ?: deferred.relayerPayload)
```

---

### Result Types

#### CreateWalletResult
```kotlin
data class CreateWalletResult(
    val credentialId: String,
    val contractId: String,
    val publicKey: ByteArray,
    val signedTransactionXdr: String? = null,
    val transactionHash: String? = null,
    val nickname: String? = null,
    val relayerPayload: RelayerDeploymentPayload? = null,
    val fundResult: FundWalletResult? = null
)
```

**Fields**:
- `credentialId`: Base64URL-encoded credential ID
- `contractId`: Smart account contract address (C-address)
- `publicKey`: Uncompressed secp256r1 public key (65 bytes)
- `signedTransactionXdr`: Base64-encoded deploy transaction envelope signed by your own `deployerKeypair`; null with the shared default deployer or a `deployerSigner`
- `transactionHash`: Transaction hash if auto-submitted, null otherwise
- `nickname`: Display name from the `userName` parameter, stored with the credential
- `relayerPayload`: With the shared default deployer or a `deployerSigner`, the deployment for a relayer; null with your own `deployerKeypair`
- `fundResult`: Funding outcome with `autoSubmit` and `autoFund`, null otherwise

#### RelayerDeploymentPayload
```kotlin
data class RelayerDeploymentPayload(val func: String, val auth: List<String>)
```

The host function (`func`) and the signed authorization entries (`auth`) as base64 XDR, the values of a relayer request. [send](#send) takes them decoded.

#### FundWalletResult
```kotlin
data class FundWalletResult(
    val success: Boolean,
    val amount: String? = null,
    val transactionHash: String? = null,
    val error: SmartAccountException? = null
)
```

**Fields**:
- `success`: Whether the funding succeeded
- `amount`: Funded amount in XLM, set on success
- `transactionHash`: Hash of the funding transaction when its submission returned one
- `error`: The funding error, set on failure; retry with [fundWallet](#fundwallet)

#### ConnectWalletResult
```kotlin
sealed class ConnectWalletResult {
    abstract val credentialId: String

    data class Connected(
        override val credentialId: String,
        val contractId: String,
        val restoredFromSession: Boolean
    ) : ConnectWalletResult()

    data class Ambiguous(
        override val credentialId: String,
        val candidates: List<String>
    ) : ConnectWalletResult()
}
```

**Connected fields**:
- `credentialId`: Base64URL-encoded credential ID
- `contractId`: Smart account contract address
- `restoredFromSession`: True if reconnected from saved session, false if new authentication

**Ambiguous fields**:
- `credentialId`: Base64URL-encoded credential ID; pass it to the reconnect with the chosen address
- `candidates`: The addresses (C-addresses) derived from the passkey that hold a contract, unverified. The caller should let the user pick one and reconnect with `OZWalletOperations.ConnectWalletOptions(credentialId, contractId = chosen)`, which verifies the wallet and prompts for the passkey.

#### DeployPendingResult
```kotlin
data class DeployPendingResult(
    val contractId: String,
    val signedTransactionXdr: String? = null,
    val transactionHash: String? = null,
    val relayerPayload: RelayerDeploymentPayload? = null,
    val fundResult: FundWalletResult? = null
)
```

**Fields**:
- `contractId`: Smart account contract address (C-address)
- `signedTransactionXdr`, `relayerPayload`, `fundResult`: As in [CreateWalletResult](#createwalletresult)
- `transactionHash`: Transaction hash if auto-submitted, null when `autoSubmit` is false

#### AuthenticatePasskeyResult
```kotlin
data class AuthenticatePasskeyResult(
    val credentialId: String,
    val signature: WebAuthnSignature,
    val publicKey: ByteArray
)
```

**Fields**:
- `credentialId`: Base64URL-encoded credential ID of the authenticated passkey
- `signature`: Normalized WebAuthn signature (compact format, low-S)
- `publicKey`: Uncompressed secp256r1 public key (65 bytes) when the credential is in local storage; an empty `ByteArray` otherwise

---

## Transaction Operations

### OZTransactionOperations

Handles transaction building, signing, and submission.

Every signing operation with an authorization entry of the smart account reads its instance entry once and checks the code before the kit asks a signer. An unaccepted hash and an account without WASM code throw `WalletException.CodeNotAccepted`. A smart account whose instance entry the RPC does not return throws `TransactionException.SigningFailed` with the message `Transaction signing failed: Smart account <contractId> has no contract instance entry, so its code cannot be checked before signing`. Signing never falls back to the legacy digest. See [Code Identity](README.md#code-identity).

```kotlin
val txOps = kit.transactionOperations
```

#### Submission route

A wallet call goes through the relayer when `relayerUrl` is set, otherwise through the RPC; `forceMethod` overrides the choice. For deployment and funding, see [createWallet](#createwallet) and [fundWallet](#fundwallet).

- Relayer, simulation without a source-account authorization entry: the kit sends the host function and the signed entries (`func` and `auth`). The relayer's account sources and pays the transaction, so the deployer needs no account.
- Relayer, simulation with a source-account entry: the deployer sources and signs the envelope, and the relayer pays through a fee bump.
- RPC: the deployer sources and pays the transaction.

The shared default deployer (no `deployerKeypair`, or the same keypair set) never sources a transaction, because anyone can derive its key. A `deployerSigner` deployer and a `deployerKeypair` without a secret key never source one either, because the kit holds no secret key for them. Without a relayer or with `forceMethod = SubmissionMethod.RPC`, a call throws `TransactionException.SubmissionFailed` (5003) after its input checks and before any prompt or request. A source-account entry throws the same error after the simulation and before signing.

Your own `deployerKeypair` needs an account with XLM on the last two routes. A missing account throws 5003 after signing, with the account in the message and `AccountNotFoundException` as the cause. Without a relayer, `forceMethod = SubmissionMethod.RELAYER` throws 5003 with "Relayer is not configured".

The single-signer methods sign only the authorization entries of the connected wallet. A simulated address entry for another address throws `ValidationException.InvalidInput` (7003) with "The authorization entry is not for the connected smart account" before any signing prompt. `addNewPasskeySigner` has run its passkey registration by then.

These rules hold for the submitting methods of `OZMultiSignerManager`, `OZSignerManager`, `OZPolicyManager` and `OZContextRuleManager` too; the rule on other addresses holds there when `selectedSigners` is empty.

---

#### transfer

```kotlin
suspend fun transfer(
    tokenContract: String,
    recipient: String,
    amount: String,
    decimals: Int? = null,
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Transfers tokens from the smart account to a recipient. The amount is a decimal string (e.g., "100" or "10.5") converted to the token's base units: `decimals` is used when supplied, otherwise the token's on-chain `decimals()` is fetched via `fetchTokenDecimals`. Works with any SEP-41 compatible token (XLM SAC, custom Soroban tokens).

**Parameters**:
- `tokenContract`: Token contract address (C-address). Use the SAC address for XLM or the token's contract address for custom tokens.
- `recipient`: Recipient address (G-address for accounts, C-address for contracts)
- `amount`: Decimal amount string (e.g., "10", "100.5")
- `decimals`: Token decimal scale used to convert `amount`. When null (default), the token's on-chain `decimals()` is fetched automatically. Supply it to skip the extra simulation round-trip (XLM and SAC-wrapped classic assets use 7).
- `forceMethod`: Optional override to force RELAYER or RPC submission
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `TransactionResult` with success status, hash, ledger, and optional error

**Throws**:
- `WalletException.NotConnected`: Wallet is not connected
- `ValidationException`: Invalid addresses, invalid amount, or more fractional digits than the token's decimals allow
- `ValidationException.InvalidInput` (7003): the simulated token call holds a wallet change (see [adminContractCall](#admincontractcall)), or an authorization entry is for another address (see [Submission route](#submission-route))
- `TransactionException`: Simulation, signing, or submission failed. `SubmissionFailed` (5003) also when the deployer cannot take the route; see [Submission route](#submission-route)
- `WebAuthnException`: Biometric authentication failed
- `CredentialException`: Credential lookup failed during signing

**Example**:

```kotlin
val result = kit.transactionOperations.transfer(
    tokenContract = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC",
    recipient = "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ",
    amount = "100.5"
)

if (result.success) {
    println("Hash: ${result.hash}")
    println("Ledger: ${result.ledger}")
} else {
    println("Error: ${result.error}")
}
```

---

#### fetchTokenDecimals

```kotlin
suspend fun fetchTokenDecimals(tokenContract: String): Int
```

Reads the `decimals()` value from a SEP-41 token contract. Simulates the token contract's `decimals` function and returns the reported `u32` scale.

**Parameters**:
- `tokenContract`: SEP-41 token contract address (C-address)

**Returns**: The token's decimal scale

**Throws**:
- `ValidationException.InvalidAddress`: `tokenContract` is not a valid contract address
- `TransactionException.SimulationFailed`: Simulation failed or the contract did not return a valid u32 value

---

#### amountToBaseUnits

```kotlin
fun amountToBaseUnits(amount: String, decimals: Int): BigInteger
```

Companion-object helper that converts a positive decimal `amount` string to its base-units value scaled by `decimals` decimal places. Rejects scientific notation, empty or non-numeric strings, values less than or equal to zero, and values carrying more fractional digits than `decimals` allows. `decimals` must be in `0..MAX_TOKEN_DECIMALS` (38).

**Throws**: `ValidationException.InvalidAmount` when `amount` is invalid or `decimals` is out of range

---

#### contractCall

```kotlin
suspend fun contractCall(
    target: String,
    targetFn: String,
    targetArgs: List<SCValXdr> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Calls an arbitrary function on an external contract directly from the smart account. The host function invokes `target.targetFn(targetArgs)` without going through the smart account's `execute()` entry point. Context rules of type `CallContract(target)` and Default rules are matched for authorization.

Use this for external contract interactions (e.g., token approve, DeFi protocol calls) where the smart account is the authorized party. For multi-signer authorization, see [multiSignerContractCall](#multisignercontractcall).

The method refuses wallet changes, including changes nested in the simulated authorization tree. Submit the wallet function directly through [adminContractCall](#admincontractcall), under its admin signing rules.

**Parameters**:
- `target`: Contract address to call (C-address)
- `targetFn`: Function name to invoke on the target contract
- `targetArgs`: Arguments for the target function as XDR values. Use `Scv` helpers for encoding (e.g., `Scv.toUint32()`, `Scv.toAddress(Address(...).toSCAddress())`)
- `forceMethod`: Optional submission method override
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `TransactionResult` with submission outcome

**Throws**:
- `WalletException.NotConnected`: Wallet is not connected
- `ValidationException`: Invalid addresses or arguments
- `ValidationException.InvalidInput` (7003): the call or its simulation holds a wallet change (see [adminContractCall](#admincontractcall)), or an authorization entry is for another address (see [Submission route](#submission-route))
- `TransactionException`: Simulation, signing, or submission failed. `SubmissionFailed` (5003) also when the deployer cannot take the route; see [Submission route](#submission-route)
- `WebAuthnException`: Biometric authentication failed
- `CredentialException`: Credential lookup failed during signing

**Example**:

```kotlin
// Approve a token allowance directly on the token contract
val smartAccountAddress = kit.contractId!!
val spenderAddress = "GBVPKXWMAB3FIUJB6T7LF66DABKKA2ZHRHDOQZ25GBAEFZVHTBPJNOJI"
val tokenContractId = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC"
val expirationLedger = 2_000_000u  // absolute ledger number

val result = kit.transactionOperations.contractCall(
    target = tokenContractId,
    targetFn = "approve",
    targetArgs = listOf(
        Scv.toAddress(Address(smartAccountAddress).toSCAddress()),
        Scv.toAddress(Address(spenderAddress).toSCAddress()),
        Scv.toInt128(OZTransactionOperations.amountToBaseUnits("100", decimals = 7)),
        Scv.toUint32(expirationLedger)
    )
)

if (result.success) {
    println("Approved: ${result.hash}")
}
```

---

#### adminContractCall

```kotlin
suspend fun adminContractCall(
    target: String,
    targetFn: String,
    targetArgs: List<SCValXdr> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Calls `target.targetFn(targetArgs)` as [contractCall](#contractcall) does and signs a wallet change. A wallet change is a call to one of eleven functions of the connected smart account, at any depth of an authorization entry of the smart account. The functions are `execute`, `upgrade`, `add_policy`, `remove_policy`, `add_signer`, `remove_signer`, `add_context_rule`, `remove_context_rule`, `batch_add_signer`, `update_context_rule_name`, and `update_context_rule_valid_until`.

The methods of the generic signing path refuse a wallet change: `contractCall`, `transfer`, `submit`, `fundWallet`, `multiSignerContractCall`, `multiSignerTransfer`, and `submitWithMultipleSigners`. The refusal covers a call the app passes and a call the simulation shows inside the submitted call. It comes after the simulation and before the kit signs anything, as `ValidationException.InvalidInput` (7003) with this message:

```text
Refusing a smart-account mutation on a generic signing path. Use the dedicated admin signing method.
```

The admin signing path signs a wallet change. Pick the method by the change:

- Signers, policies, and context rules: the methods of `kit.signerManager`, `kit.policyManager`, and `kit.contextRuleManager`.
- `execute`: [executeAndSubmit](#executeandsubmit), or [multiSignerExecuteAndSubmit](#multisignerexecuteandsubmit) with several signers.
- A function no manager builds, such as `upgrade` or `batch_add_signer`: `adminContractCall`, or [multiSignerAdminContractCall](#multisigneradmincontractcall) with several signers.

On the admin path, each authorization entry of the smart account holds at most one wallet change, at the root of its invocation tree. That root equals the submitted call byte for byte. An entry without a wallet change passes. A nested or repeated wallet change, and a root that differs from the submitted call, throw `ValidationException.InvalidInput` (7003) with one of these messages:

```text
Refusing nested or multiple smart-account mutations in one authorization tree.
The admin authorization root does not match the transaction host function.
```

An `upgrade` takes two arguments: the 32-byte WASM hash of the new build, and the smart account itself as operator. The kit connects only to wallets whose code is in `acceptedWasmHashes` (see [Code Identity](README.md#code-identity)), so a hash outside that list throws:

```text
newWasmHash <hex> is not in `acceptedWasmHashes`, so the SDK would refuse to connect to the wallet after the upgrade
```

`OZExternalSignerManager.signAuthEntry` and `signEd25519AuthDigest` produce signatures, and `SmartAccountAuth.signAuthEntry` and `addRawSignatureMapEntry` attach a supplied signature or map entry. None of the four checks whether the entry changes the smart account; the signing pipelines of the kit make that check.

**Parameters** and **Returns**: as for [contractCall](#contractcall).

**Throws**:
- `WalletException.NotConnected`: Wallet is not connected
- `ValidationException`: Invalid addresses or arguments
- `ValidationException.InvalidInput` (7003): a nested or repeated wallet change, a root that differs from the submitted call, or an `upgrade` whose first argument is not a 32-byte hash in `acceptedWasmHashes` or whose operator is not the smart account, or an authorization entry for another address
- `TransactionException`: Simulation, signing, or submission failed. `SubmissionFailed` (5003) also when the deployer cannot take the route; see [Submission route](#submission-route)
- `WebAuthnException`: Biometric authentication failed
- `CredentialException`: Credential lookup failed during signing

**Example**:

The example upgrades the wallet to a build the app ships. `kit` has a passkey connection to the wallet. `newWasmHash` is an app-supplied 32-byte `ByteArray` that identifies WASM already uploaded and available on the configured network, and the kit's `acceptedWasmHashes` lists its hexadecimal string.

```kotlin
// The wallet upgrades itself, so its address is both the target and the operator
val walletAddress = kit.contractId!!
val result = kit.transactionOperations.adminContractCall(
    target = walletAddress,
    targetFn = "upgrade",
    targetArgs = listOf(
        Scv.toBytes(newWasmHash),
        Scv.toAddress(Address(walletAddress).toSCAddress())
    )
)

if (result.success) {
    println("Upgraded: ${result.hash}")
}
```

---

#### executeAndSubmit

```kotlin
suspend fun executeAndSubmit(
    target: String,
    targetFn: String,
    targetArgs: List<SCValXdr> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Executes a contract call through the smart account's `execute()` entry point. The smart account invokes the target contract on behalf of itself, making it the direct caller. This is required for contracts that check their invoker (e.g., policy contracts that verify the smart account is the caller).

The auth context for `execute()` is `CallContract(smartAccountAddress)`, which means only Default rules (or rules targeting the smart account address) match. For external contract calls with contract-specific rules (e.g., `CallContract(tokenContract)`), use [contractCall](#contractcall) instead.

The method signs on the admin path with `execute` as the one wallet change of the authorization entry; see [adminContractCall](#admincontractcall). Passing the connected wallet as `target` fails simulation with `TransactionException.SimulationFailed` (5001), because Soroban prohibits contract re-entry. Use the matching manager method, or submit the wallet function directly through `adminContractCall`.

For the multi-signer equivalent, see [multiSignerExecuteAndSubmit](#multisignerexecuteandsubmit).

**Parameters**:
- `target`: Contract address to call (C-address)
- `targetFn`: Function name to invoke on the target contract
- `targetArgs`: Arguments for the target function as XDR values (use `Scv` helpers)
- `forceMethod`: Optional submission method override
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `TransactionResult` with submission outcome

**Throws**:
- `WalletException.NotConnected`: Wallet is not connected
- `ValidationException`: Invalid addresses or arguments
- `ValidationException.InvalidInput` (7003): an authorization entry is for another address (see [Submission route](#submission-route))
- `TransactionException`: Simulation, signing, or submission failed. `SubmissionFailed` (5003) also when the deployer cannot take the route; see [Submission route](#submission-route)
- `WebAuthnException`: Biometric authentication failed
- `CredentialException`: Credential lookup failed during signing

**Example**:

```kotlin
// Update a threshold policy via the smart account's execute() entry point
val ruleId = 1u
val thresholdPolicyAddress = "CAQCCIRDEQSSMJZIFEVCWLBNFYXTAMJSGM2DKNRXHA4TUOZ4HU7D7V6Z"
val newThreshold = 3u

val contextRuleScVal = kit.contextRuleManager.getContextRule(ruleId)
val result = kit.transactionOperations.executeAndSubmit(
    target = thresholdPolicyAddress,
    targetFn = "set_threshold",
    targetArgs = listOf(
        Scv.toUint32(newThreshold),
        contextRuleScVal,
        Address(kit.contractId!!).toSCVal()
    )
)

if (result.success) {
    println("Threshold updated: ${result.hash}")
}
```

---

#### submit

```kotlin
suspend fun submit(
    hostFunction: HostFunctionXdr,
    auth: List<SorobanAuthorizationEntryXdr>,
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Low-level submission method. Accepts a pre-built host function and handles the full authorization lifecycle: simulation, auth entry extraction, WebAuthn signing, re-simulation, and submission.

`submit` signs on the generic path that `transfer` and `contractCall` use, so it refuses a wallet change; see [adminContractCall](#admincontractcall). Use it for a host function that the higher-level methods do not build.

**Parameters**:
- `hostFunction`: The Soroban host function to execute
- `auth`: Initial authorization entries (typically empty; simulation provides them)
- `forceMethod`: Optional submission method override
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `TransactionResult` with submission outcome

**Throws**:
- `WalletException.NotConnected`: Wallet is not connected
- `ValidationException`: Invalid configuration
- `ValidationException.InvalidInput` (7003): the simulation of `hostFunction` holds a wallet change (see [adminContractCall](#admincontractcall)), or an authorization entry is for another address (see [Submission route](#submission-route))
- `TransactionException`: Simulation, signing, or submission failed. `SubmissionFailed` (5003) also when the deployer cannot take the route; see [Submission route](#submission-route)
- `WebAuthnException`: Biometric authentication failed
- `CredentialException`: Credential lookup failed during signing

---

#### fundWallet

```kotlin
suspend fun fundWallet(
    nativeTokenContract: String,
    forceMethod: SubmissionMethod? = null
): String
```

Funds the smart account wallet using Friendbot (testnet only).

Creates a temporary keypair, funds it via Friendbot, then transfers to the smart account. On other networks the call throws `TransactionException.SubmissionFailed` (5003) before any request. The transfer goes through the RPC even with a relayer configured, and the temporary account pays the fee. `forceMethod = SubmissionMethod.RELAYER` sends it through the relayer, which refuses it when it sponsors only smart account wallet calls.

**Parameters**:
- `nativeTokenContract`: Native token contract address (C-address)
- `forceMethod`: Optional submission method override

**Returns**: Amount funded in XLM as a decimal string

**Throws**:
- `WalletException.NotConnected`: Wallet is not connected
- `ValidationException`: Invalid contract address
- `ValidationException.InvalidInput` (7003): the simulated transfer through `nativeTokenContract` holds a wallet change. See [adminContractCall](#admincontractcall)
- `TransactionException`: Funding failed at any step

**Example**:

```kotlin
val fundedAmount = kit.transactionOperations.fundWallet(
    nativeTokenContract = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC"
)
println("Funded: $fundedAmount XLM")
```

---

### Result Types

#### TransactionResult

Returned by all state-changing operations (transfer, contractCall, addContextRule, addPasskey, addPolicy, etc.).

```kotlin
data class TransactionResult(
    val success: Boolean,
    val hash: String? = null,
    val ledger: UInt? = null,
    val error: String? = null
)
```

**Fields**:
- `success`: Whether the transaction succeeded
- `hash`: Transaction hash if submitted successfully
- `ledger`: Ledger number where confirmed
- `error`: Error message if failed

---

## Credential Management

### OZCredentialManager

Manages the lifecycle of stored credentials (WebAuthn passkeys).

```kotlin
val credMgr = kit.credentialManager
```

---

#### createPendingCredential

```kotlin
suspend fun createPendingCredential(
    credentialId: String,
    publicKey: ByteArray,
    contractId: String,
    nickname: String? = null,
    transports: List<String>? = null,
    deviceType: String? = null,
    backedUp: Boolean? = null
): StoredCredential
```

Creates a new pending credential in storage.

**Parameters**:
- `credentialId`: Base64URL-encoded credential ID (must be unique)
- `publicKey`: Uncompressed secp256r1 public key (65 bytes)
- `contractId`: Smart account contract address
- `nickname`: Display name for the credential (e.g., from the userName passed to createWallet)
- `transports`: Authenticator transport hints ("usb", "nfc", "ble", "internal")
- `deviceType`: "singleDevice" or "multiDevice"
- `backedUp`: Whether the passkey is backed up/synced

**Returns**: `StoredCredential` with PENDING deployment status

**Throws**:
- `ValidationException`: Invalid inputs
- `CredentialException.AlreadyExists`: Duplicate credential ID
- `StorageException`: Storage write failed

---

#### getAllCredentials

```kotlin
suspend fun getAllCredentials(): List<StoredCredential>
```

Retrieves all stored credentials regardless of deployment status.

**Returns**: List of all credentials (empty if none exist)

**Throws**: `StorageException.ReadFailed` if reading fails

---

#### getPendingCredentials

```kotlin
suspend fun getPendingCredentials(): List<StoredCredential>
```

Retrieves credentials with `PENDING`, `FAILED` or `OCCUPIED` deployment status, whose wallet this device has not verified.

**Returns**: List of pending, failed, and occupied credentials

**Throws**: `StorageException.ReadFailed` if reading fails

---

#### sync

```kotlin
suspend fun sync(credentialId: String): Boolean
```

Checks a credential's wallet on chain, as a passkey connect does, and returns whether the passkey controls it. For the credential of the passkey that created its wallet, it returns true in two cases. Either this device approved the wallet, and its context rule 0 is unexpired and still holds the passkey. Or this device has not approved it, and the wallet's creation verifies with this passkey as its single constructor signer. For the credential of an added passkey, it returns true when the stored context rule is unexpired and holds the passkey; this also approves a passkey added on this device.

A creation that verifies returns an `OCCUPIED` or `FAILED` credential to `PENDING`, not to `DEPLOYED`: sync verifies no passkey assertion, so the next passkey connect approves the wallet. A creation with a build, deployer, constructor signer, or policy map the configuration does not accept marks the credential `OCCUPIED`, and sync returns false. So does a creation whose passkey has another public key than the credential. Any other reason the creation cannot be verified is thrown. An added passkey that this device has not approved is marked `FAILED` when the rule does not hold it and its stored addition transaction failed.

**Parameters**: `credentialId` to check

**Returns**: True if the passkey controls its wallet, false otherwise

**Throws**:
- `CredentialException.NotFound`: Credential does not exist
- `StorageException.ReadFailed`: Storage read failed
- `ValidationException.InvalidInput`: The credential ID is empty or not base64url
- `WalletException.ProvenanceUnverified`, `WalletException.IndexerBehind`: The wallet's creation cannot be verified for another reason than those that mark it `OCCUPIED`; the credential stays unchanged
- `TransactionException.SimulationFailed`: A context rule read failed for another reason than a missing rule; the credential stays unchanged

---

#### syncAll

```kotlin
suspend fun syncAll(): SyncResult

data class SyncResult(
    val deployed: Int,
    val pending: Int,
    val failed: Int,
    val occupied: Int = 0,
    val signerAbsent: Int = 0,
    val notApplicable: Int = 0,
    val outcomes: Map<String, CredentialSyncOutcome> = emptyMap(),
    val errors: Map<String, Exception> = emptyMap()
)
```

Syncs all credentials as `sync` does and reports each credential's outcome in `outcomes`. `deployed` counts the credentials whose sync returned true. `occupied` counts credentials whose address holds a wallet created outside the accepted configuration. `signerAbsent` counts approved credentials whose context rule does not hold the passkey or has expired, or whose wallet is absent. `notApplicable` counts credentials without a context rule ID whose contract is not a derived address of the passkey. A credential whose sync throws is `ERROR` in `outcomes`, with its error in `errors`, and is counted in no count; the other credentials are still synced.

**Returns**: The outcome per credential and the counts per outcome

**Throws**: `StorageException.ReadFailed` if reading fails

---

#### getCredential

```kotlin
suspend fun getCredential(credentialId: String): StoredCredential?
```

Retrieves a single credential by its ID.

**Parameters**: `credentialId` — Base64URL-encoded credential ID

**Returns**: The stored credential, or null if not found

**Throws**: `StorageException.ReadFailed` if reading fails

---

#### getCredentialsByContract

```kotlin
suspend fun getCredentialsByContract(contractId: String): List<StoredCredential>
```

Retrieves all credentials associated with a specific contract address.

**Parameters**: `contractId` — Smart account contract address (C-address)

**Returns**: List of credentials for the contract (empty if none)

**Throws**: `StorageException.ReadFailed` if reading fails

---

#### getForConnectedWallet

```kotlin
suspend fun getForConnectedWallet(): List<StoredCredential>
```

Retrieves credentials associated with the currently connected wallet's contract address. Returns an empty list if no wallet is connected or no credentials are found.

After `createWallet` or `deployPendingCredential` with `autoSubmit = false`, the kit keeps its previous connection, so this returns the credentials of that wallet. Read the new credential with [getCredential](#getcredential) and its credential ID.

**Returns**: List of credentials for the connected wallet (empty if none or not connected)

**Throws**: `StorageException.ReadFailed` if reading fails

---

#### saveCredential

```kotlin
suspend fun saveCredential(
    credentialId: String,
    publicKey: ByteArray,
    nickname: String? = null,
    contractId: String? = null
): StoredCredential
```

Saves a credential directly to storage. Unlike `createPendingCredential`, this does not set deployment metadata (transports, deviceType, backedUp). It replaces a stored credential with the same ID unless that credential records this device's approval of its wallet. Use this for restoring credentials or manual credential management.

**Parameters**:
- `credentialId`: Base64URL-encoded credential ID
- `publicKey`: Uncompressed secp256r1 public key (65 bytes)
- `nickname`: Optional display name
- `contractId`: Optional contract address to associate with (null is stored as an empty string)

**Returns**: The saved `StoredCredential`

**Throws**:
- `ValidationException.InvalidInput`: The credential ID is not base64url (it is stored unpadded), or the public key is not an uncompressed P-256 point on the curve
- `CredentialException.AlreadyExists` (3002): The stored credential records this device's approval of its wallet
- `StorageException.WriteFailed`: Storage write failed

---

#### clearAll

```kotlin
suspend fun clearAll()
```

Clears all credentials and the stored session from storage, ends the kit's connection, and emits `WalletDisconnected` when a wallet was connected. Every step runs even when an earlier one fails; the first failure is thrown afterwards. This operation is irreversible.

**Throws**: `StorageException.WriteFailed` if clearing fails

---

#### updateNickname

```kotlin
suspend fun updateNickname(credentialId: String, nickname: String?)
```

Updates the user-friendly nickname for a credential.

**Throws**: `CredentialException.NotFound`, `StorageException.WriteFailed`

---

#### deleteCredential

```kotlin
suspend fun deleteCredential(credentialId: String)
```

Deletes a credential from storage after checking it as `sync` does. The deletion is refused when the passkey controls its wallet or the check throws. A check that throws `WalletException.ProvenanceUnverified` with a permanent reason (`reason.isPermanent`) allows the deletion.

**Throws**:
- `CredentialException.NotFound`: Credential does not exist
- `CredentialException.Invalid` (3003): The passkey controls its wallet, or the check threw; the check's error is the cause
- `StorageException.ReadFailed`: The stored credential cannot be read; `clearAll()` removes such data
- `StorageException.WriteFailed`: Deletion failed

---

## Signer Management

### OZSignerManager

Manages signers for context rules. All methods accept an optional `selectedSigners` parameter for multi-signer authorization (see [SelectedSigner](#selectedsigner)). When empty (default), uses single-signer auth with the connected passkey. When non-empty, routes through the multi-signer pipeline. Submission follows the [submission route](#submission-route).

```kotlin
val signerMgr = kit.signerManager
```

---

#### addNewPasskeySigner

```kotlin
suspend fun addNewPasskeySigner(
    contextRuleId: UInt,
    userName: String,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): AddPasskeySignerResult
```

Registers a new passkey and adds it as a signer to a context rule in one step. Before the registration prompt, it requires a connection made with a passkey for which this device approved the connected wallet, and an existing rule `contextRuleId`. It then reads the registered public key as [extractPublicKeyFromRegistration](#extractpublickeyfromregistration) does. It saves the new credential as `PENDING` with the rule ID, emits a `CredentialCreated` event, and sends the transaction. If the passkey prompt returns after the app cancels the call, the method saves the credential as `PENDING` before it throws.

The record stays `PENDING` until the rule holds the new signer. A transaction refused before it reached the network marks the record `FAILED`. Once the network reports the transaction, the method reads the rule. The record is then `DEPLOYED` when the rule holds the signer, `FAILED` when the transaction failed and the rule does not, and `PENDING` otherwise. When the outcome stays unknown, a confirmation timeout included, the method returns a failed result, with the transaction hash when one is known, and the record stays `PENDING`. A send or poll request that fails after the transaction left the device throws, and the record stays `PENDING`. A later `sync` or passkey connect approves the record once the rule holds the signer.

**Parameters**:
- `contextRuleId`: Context rule ID (e.g., 0 for Default)
- `userName`: Display name shown during the WebAuthn registration ceremony
- `selectedSigners`: Optional multi-signer authorization (default: single-signer with the connected passkey).
- `forceMethod`: Optional override to force relayer or RPC submission (default: auto-detect based on config).
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `AddPasskeySignerResult` with the new credential ID, public key, and transaction result

**Throws**:
- `WalletException.NotConnected`: Wallet is not connected
- `WalletException.HeadlessConnection` (2004): The kit is connected through `connectToContract`, also with `selectedSigners`; add a passkey whose key you know with `addPasskey`
- `WalletException.OwnershipUnverified` (2007): This device has not approved the connected wallet for the connected passkey
- `WebAuthnException.NotSupported`: No WebAuthn provider configured
- `WebAuthnException.RegistrationFailed`: Passkey registration failed
- `WebAuthnException.Cancelled` (4004): The user dismissed the passkey prompt
- `ValidationException.InvalidInput`: The wallet has no context rule `contextRuleId`, or the registered public key or credential ID is invalid
- `StorageException`: Credential storage failed
- `TransactionException`: Before the registration prompt, for example `SubmissionFailed` for a deployer that cannot source the envelope; no credential is stored. After the prompt and before sending, for example a failed simulation; the record is `FAILED`. After sending, `SubmissionFailed` for a send result without a transaction hash, or `SimulationFailed` for the rule read after the transaction; the record stays `PENDING`. A confirmation timeout returns a failed result and throws no `Timeout`
- The error of the RPC request, such as `SorobanRpcException`: The send request, or every poll request, failed after the transaction left the device; the record stays `PENDING`

**Example**:

```kotlin
val result = kit.signerManager.addNewPasskeySigner(
    contextRuleId = 0u,
    userName = "Alice backup device"
)
println("New passkey credential: ${result.credentialId}")
println("Transaction hash: ${result.transactionResult.hash}")
```

---

#### confirmPasskeySigner

```kotlin
suspend fun confirmPasskeySigner(credentialId: String, contextRuleId: UInt? = null): StoredCredential
```

Confirms on this device a passkey that is already a signer of the connected wallet, and stores the credential as approved. It needs a connection made with a passkey for which this device approved the wallet. It reads rule `contextRuleId`, or the rules with an ID lower than `maxContextRuleScanId` when it is null, then verifies a passkey assertion against the signer's key. It sends no transaction. Call it on each device for a passkey added on another device: until then, that passkey's connect throws `WalletException.NotFound`.

**Returns**: The saved record

**Throws**:
- `ValidationException.InvalidInput`: The credential ID is not base64url, the passkey created the connected wallet, several distinct signers carry its credential ID, the signer has another verifier or an invalid key, the ceremony returned another credential, or the assertion signature is not strict DER
- `SignerException.NotFound`: No rule read holds a signer of the passkey, or none holds it exactly once while unexpired; the message names `maxContextRuleScanId` when the wallet has rules beyond it
- `WalletException.NotConnected`: No wallet is connected
- `WalletException.HeadlessConnection` (2004): The kit is connected without a passkey
- `WalletException.OwnershipUnverified` (2007): This device has not approved the wallet for the connected passkey, or the verifier refuses the assertion
- `TransactionException.SimulationFailed`: A rule read failed for another reason than a missing rule, or the assertion simulation failed
- `WebAuthnException.NotSupported`: No WebAuthn provider is configured
- `WebAuthnException`: The passkey ceremony failed or the user dismissed it
- `StorageException`: The credential cannot be read or stored

---

#### addPasskey

```kotlin
suspend fun addPasskey(
    contextRuleId: UInt,
    publicKey: ByteArray,
    credentialId: ByteArray,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Low-level method that adds a pre-registered WebAuthn passkey signer to a context rule. Use this when you handle WebAuthn registration yourself and have the raw cryptographic materials. For most use cases, prefer `addNewPasskeySigner()`.

**Parameters**:
- `contextRuleId`: Context rule ID (e.g., 0 for Default)
- `publicKey`: Uncompressed secp256r1 public key (65 bytes starting with 0x04)
- `credentialId`: WebAuthn credential ID
- `selectedSigners`: Optional multi-signer authorization (default: single-signer with the connected passkey).
- `forceMethod`: Optional override to force relayer or RPC submission (default: auto-detect based on config).
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Contract limit**: Signer key data (`publicKey` + `credentialId` combined) max 256 bytes.

**Returns**: `TransactionResult` indicating success or failure

**Throws**:
- `WalletException.NotConnected`: Wallet is not connected
- `ValidationException`: Invalid public key size or credential ID
- `TransactionException`: Simulation, signing, or submission failed
- `WebAuthnException`: Biometric authentication failed

**Example**:

```kotlin
val result = kit.signerManager.addPasskey(
    contextRuleId = 0u,
    publicKey = secp256r1PublicKey,   // 65 bytes, uncompressed
    credentialId = credentialIdBytes  // raw WebAuthn credential ID
)
```

---

#### addDelegated

```kotlin
suspend fun addDelegated(
    contextRuleId: UInt,
    address: String,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Adds a delegated signer (a Stellar account) to a context rule.

**Parameters**:
- `contextRuleId`: Context rule ID
- `address`: Stellar account address (G...)
- `selectedSigners`: Optional multi-signer authorization (default: single-signer with the connected passkey).
- `forceMethod`: Optional override to force relayer or RPC submission (default: auto-detect based on config).
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `TransactionResult`

**Throws**:
- `WalletException.NotConnected`: Wallet is not connected
- `ValidationException.InvalidAddress`: Invalid address format, or a contract address
- `ValidationException.InvalidInput`: The wallet itself or the shared default deployer
- `TransactionException`: Simulation, signing, or submission failed
- `WebAuthnException`: Biometric authentication failed

**Example**:

```kotlin
// Single-signer (default)
val result = kit.signerManager.addDelegated(
    contextRuleId = 0u,
    address = "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ"
)

// Multi-signer
val multiResult = kit.signerManager.addDelegated(
    contextRuleId = 0u,
    address = "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ",
    selectedSigners = listOf(
        SelectedSigner.Passkey(credentialId = credIdStr, credentialIdBytes = credIdBytes, keyData = keyData),
        SelectedSigner.Wallet("GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ")
    )
)
```

---

#### addEd25519

```kotlin
suspend fun addEd25519(
    contextRuleId: UInt,
    verifierAddress: String,
    publicKey: ByteArray,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Adds an Ed25519 signer to a context rule.

**Parameters**:
- `contextRuleId`: Context rule ID
- `verifierAddress`: Ed25519 verifier contract address (C-address)
- `publicKey`: Ed25519 public key (32 bytes)
- `selectedSigners`: Optional multi-signer authorization (default: single-signer with the connected passkey).
- `forceMethod`: Optional override to force relayer or RPC submission (default: auto-detect based on config).
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `TransactionResult`

**Throws**:
- `WalletException.NotConnected`: Wallet is not connected
- `ValidationException`: Invalid verifier address or public key size
- `TransactionException`: Simulation, signing, or submission failed
- `WebAuthnException`: Biometric authentication failed

**Example**:

```kotlin
val result = kit.signerManager.addEd25519(
    contextRuleId = 0u,
    verifierAddress = "CED25519VERIFIER...",
    publicKey = ed25519PublicKey  // 32 bytes
)
```

---

#### removeSigner

```kotlin
suspend fun removeSigner(
    contextRuleId: UInt,
    signerId: UInt,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Removes a signer from a context rule by its on-chain signer ID.

**Note**: Cannot remove the last signer unless policies exist.

**Parameters**:
- `contextRuleId`: Context rule ID
- `signerId`: The on-chain ID of the signer to remove
- `selectedSigners`: Optional multi-signer authorization (default: single-signer with the connected passkey).
- `forceMethod`: Optional override to force relayer or RPC submission (default: auto-detect based on config).
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `TransactionResult`

**Throws**:
- `WalletException.NotConnected`: Wallet is not connected
- `TransactionException`: Simulation, signing, or submission failed (including invalid signer ID rejected by contract)
- `WebAuthnException`: Biometric authentication failed

**Example**:

```kotlin
// Get signer IDs from the parsed context rule
val rules = kit.contextRuleManager.listContextRules()
val rule = rules.first { it.id == 1u }
val signerId = rule.signerIds.first()

val result = kit.signerManager.removeSigner(
    contextRuleId = 1u,
    signerId = signerId
)
```

---

#### removeSigner (by signer value)

```kotlin
suspend fun removeSigner(
    contextRuleId: UInt,
    signer: SmartAccountSigner,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Convenience overload that resolves the on-chain signer ID internally. Fetches the context rule, finds the matching signer, and delegates to the ID-based `removeSigner`.

**Parameters**:
- `contextRuleId`: Context rule ID
- `signer`: The signer to remove (matched by equality against the rule's signers)
- `selectedSigners`: Optional list of `SelectedSigner` for multi-signer authorization
- `forceMethod`: Optional submission method override
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `TransactionResult`

**Throws**:
- `WalletException.NotConnected`: Wallet is not connected
- `ValidationException`: Signer not found on the context rule
- `TransactionException`: Simulation, signing, or submission failed
- `WebAuthnException`: Biometric authentication failed

**Example**:

```kotlin
val result = kit.signerManager.removeSigner(
    contextRuleId = 1u,
    signer = DelegatedSigner(address = "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ")
)
```

---

### Result Types

#### AddPasskeySignerResult
```kotlin
data class AddPasskeySignerResult(
    val credentialId: String,
    val publicKey: ByteArray,
    val transactionResult: TransactionResult
)
```

**Fields**:
- `credentialId`: Base64URL-encoded credential ID of the newly registered passkey
- `publicKey`: 65-byte uncompressed secp256r1 public key (starts with 0x04)
- `transactionResult`: Result of the on-chain signer addition transaction

---

## Policy Management

### OZPolicyManager

Manages policies for context rules. Provides both a generic `addPolicy` method for arbitrary policy contracts and convenience methods (`addSimpleThreshold`, `addWeightedThreshold`, `addSpendingLimit`) for common policy types. All methods accept an optional `selectedSigners` parameter for multi-signer authorization. Submission follows the [submission route](#submission-route).

```kotlin
val policyMgr = kit.policyManager
```

---

#### addPolicy

```kotlin
suspend fun addPolicy(
    contextRuleId: UInt,
    policyAddress: String,
    installParams: SCValXdr,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult

suspend fun addPolicy(
    contextRuleId: UInt,
    policyAddress: String,
    installParams: PolicyInstallParams,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Generic method for adding any policy contract to a context rule. The convenience methods (`addSimpleThreshold`, `addWeightedThreshold`, `addSpendingLimit`) delegate to this method.

The typed overload accepts a `PolicyInstallParams` variant and encodes it via `PolicyInstallParams.toScVal()`. Use the `SCValXdr` overload for custom policy contracts not modelled by a built-in variant.

**Parameters**:

| Parameter | Type | Description |
|---|---|---|
| `contextRuleId` | `UInt` | Context rule ID (e.g., 0 for Default) |
| `policyAddress` | `String` | C-address of the policy contract |
| `installParams` | `SCValXdr` | Policy-specific installation parameters |
| `selectedSigners` | `List<SelectedSigner>` | Optional signers for multi-signer auth (default: empty) |
| `forceMethod` | `SubmissionMethod?` | Optional submission method override (default: null, auto-detect) |
| `resolveContextRuleIds` | `ResolveContextRuleIds?` | Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids). |

**Returns**: `TransactionResult`

**Throws**:
- `WalletException.NotConnected`: Wallet is not connected
- `ValidationException`: Invalid policy address
- `TransactionException`: Simulation, signing, or submission failed
- `WebAuthnException`: Biometric authentication failed

**Example**:

```kotlin
// Add a custom policy with manually constructed install parameters
val installParams = Scv.toVec(
    listOf(
        Scv.toUint32(3u),         // custom param 1
        Scv.toBoolean(true)       // custom param 2
    )
)

val result = kit.policyManager.addPolicy(
    contextRuleId = 0u,
    policyAddress = "CAQCCIRDEQSSMJZIFEVCWLBNFYXTAMJSGM2DKNRXHA4TUOZ4HU7D7V6Z",
    installParams = installParams
)

if (result.success) {
    println("Policy added: ${result.hash}")
}
```

---

#### addSimpleThreshold

```kotlin
suspend fun addSimpleThreshold(
    contextRuleId: UInt,
    policyAddress: String,
    threshold: UInt,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Adds a simple threshold policy (M-of-N signers).

**Parameters**:
- `contextRuleId`: Context rule ID
- `policyAddress`: Policy contract address (C-address)
- `threshold`: Number of signers required
- `selectedSigners`: Optional multi-signer authorization (default: single-signer with the connected passkey).
- `forceMethod`: Optional override to force relayer or RPC submission (default: auto-detect based on config).
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `TransactionResult`

**Throws**:
- `WalletException.NotConnected`: Wallet is not connected
- `ValidationException`: Invalid policy address
- `TransactionException`: Simulation, signing, or submission failed
- `WebAuthnException`: Biometric authentication failed

**Example**:

```kotlin
val result = kit.policyManager.addSimpleThreshold(
    contextRuleId = 1u,
    policyAddress = "CAIBAEAQCAIBAEAQCAIBAEAQCAIBAEAQCAIBAEAQCAIBAEAQCAIBAODX",
    threshold = 2u
)
```

---

#### addWeightedThreshold

```kotlin
suspend fun addWeightedThreshold(
    contextRuleId: UInt,
    policyAddress: String,
    signerWeights: Map<SmartAccountSigner, UInt>,
    threshold: UInt,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Adds a weighted threshold policy with configurable signer weights.

**Parameters**:
- `contextRuleId`: Context rule ID
- `policyAddress`: Policy contract address
- `signerWeights`: Map of signers to their weights (vote power)
- `threshold`: Minimum total weight required
- `selectedSigners`: Optional multi-signer authorization (default: single-signer with the connected passkey).
- `forceMethod`: Optional override to force relayer or RPC submission (default: auto-detect based on config).
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `TransactionResult`

**Throws**:
- `WalletException.NotConnected`: Wallet is not connected
- `ValidationException`: Invalid policy address or empty signer weights map
- `TransactionException`: Simulation, signing, or submission failed
- `WebAuthnException`: Biometric authentication failed

**Example**:

```kotlin
val signer1 = DelegatedSigner(address = "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ")
val signer2 = DelegatedSigner(address = "GCVSEBHB6CTMEHUHIUY4DDFMWQ7PJTHFZGOK2JUD5EG2ARNVS6S22E3K")

val result = kit.policyManager.addWeightedThreshold(
    contextRuleId = 1u,
    policyAddress = "CAQCAIBAEAQCAIBAEAQCAIBAEAQCAIBAEAQCAIBAEAQCAIBAEAQCAKAL",
    signerWeights = mapOf(signer1 to 3u, signer2 to 2u),
    threshold = 4u
)
```

---

#### addSpendingLimit

```kotlin
suspend fun addSpendingLimit(
    contextRuleId: UInt,
    policyAddress: String,
    spendingLimit: String,
    periodLedgers: UInt,
    decimals: Int = 7,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Adds a spending limit policy. The amount is supplied as a positive decimal string and converted to the token's base units using `decimals`.

**Parameters**:
- `contextRuleId`: Context rule ID
- `policyAddress`: Policy contract address
- `spendingLimit`: Maximum amount per period as a positive decimal string (e.g., "1000") with up to `decimals` fractional digits
- `periodLedgers`: Period duration in ledgers (17,280 ≈ 1 day)
- `decimals`: Token decimal scale used to convert `spendingLimit` to base units. Defaults to 7 (XLM and SAC-wrapped classic assets). Pass the token's `decimals()` value for tokens with a different scale (see `OZTransactionOperations.fetchTokenDecimals`).
- `selectedSigners`: Optional multi-signer authorization (default: single-signer with the connected passkey).
- `forceMethod`: Optional override to force relayer or RPC submission (default: auto-detect based on config).
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `TransactionResult`

**Throws**:
- `WalletException.NotConnected`: Wallet is not connected
- `ValidationException`: Invalid policy address or invalid spending limit amount
- `TransactionException`: Simulation, signing, or submission failed
- `WebAuthnException`: Biometric authentication failed

**Example**:

```kotlin
// Add 1000 XLM per day limit
val result = kit.policyManager.addSpendingLimit(
    contextRuleId = 0u,
    policyAddress = "CAQCCIRDEQSSMJZIFEVCWLBNFYXTAMJSGM2DKNRXHA4TUOZ4HU7D7V6Z",
    spendingLimit = "1000",
    periodLedgers = 17280u
)
```

---

#### removePolicy

```kotlin
suspend fun removePolicy(
    contextRuleId: UInt,
    policyId: UInt,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Removes a policy from a context rule by its on-chain policy ID.

**Parameters**:
- `contextRuleId`: Context rule ID
- `policyId`: The on-chain ID of the policy to remove
- `selectedSigners`: Optional multi-signer authorization (default: single-signer with the connected passkey).
- `forceMethod`: Optional override to force relayer or RPC submission (default: auto-detect based on config).
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `TransactionResult`

**Throws**:
- `WalletException.NotConnected`: Wallet is not connected
- `TransactionException`: Simulation, signing, or submission failed (including invalid policy ID rejected by contract)
- `WebAuthnException`: Biometric authentication failed

**Example**:

```kotlin
// Get policy IDs from the parsed context rule
val rules = kit.contextRuleManager.listContextRules()
val rule = rules.first { it.id == 1u }
val policyId = rule.policyIds.first()

val result = kit.policyManager.removePolicy(
    contextRuleId = 1u,
    policyId = policyId
)
```

---

#### removePolicy (by policy address)

```kotlin
suspend fun removePolicy(
    contextRuleId: UInt,
    policyAddress: String,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Convenience overload that resolves the on-chain policy ID internally. Fetches the specified context rule (single RPC call), finds the policy matching the given address, and delegates to the ID-based `removePolicy`.

**Parameters**:
- `contextRuleId`: Context rule ID
- `policyAddress`: The policy contract address (C-address) to remove
- `selectedSigners`: Optional list of `SelectedSigner` for multi-signer authorization
- `forceMethod`: Optional submission method override
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `TransactionResult`

**Throws**:
- `WalletException.NotConnected`: Wallet is not connected
- `ValidationException`: Policy address not found on the context rule
- `TransactionException`: Simulation, signing, or submission failed
- `WebAuthnException`: Biometric authentication failed

**Example**:

```kotlin
val result = kit.policyManager.removePolicy(
    contextRuleId = 1u,
    policyAddress = "CAQCCIRDEQSSMJZIFEVCWLBNFYXTAMJSGM2DKNRXHA4TUOZ4HU7D7V6Z"
)
```

---

## Context Rule Management

### OZContextRuleManager

Manages authorization rules that determine which signers and policies apply. Methods that modify rules accept an optional `selectedSigners` parameter for multi-signer authorization. Submission follows the [submission route](#submission-route).

```kotlin
val ruleMgr = kit.contextRuleManager
```

---

#### addContextRule

```kotlin
suspend fun addContextRule(
    contextType: ContextRuleType,
    name: String,
    validUntil: UInt? = null,
    signers: List<SmartAccountSigner>,
    policies: Map<String, SCValXdr> = emptyMap(),
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

| Parameter | Type | Description |
|-----------|------|-------------|
| `contextType` | `ContextRuleType` | Rule scope: `Default`, `CallContract(address)`, `CreateContract(wasmHash)`, or `CreateContractExternalRef(owner, tag)` |
| `name` | `String` | Human-readable name stored on-chain |
| `validUntil` | `UInt?` | Optional expiry ledger number (null = no expiry) |
| `signers` | `List<SmartAccountSigner>` | Signers who can authorize operations matching this context |
| `policies` | `Map<String, SCValXdr>` | Policy contract addresses mapped to their installation parameters |
| `selectedSigners` | `List<SelectedSigner>` | Optional signers for multi-signer authorization. When empty (default), uses single-signer auth with the connected passkey. |
| `forceMethod` | `SubmissionMethod?` | Optional submission method override (default: null, auto-detect) |
| `resolveContextRuleIds` | `ResolveContextRuleIds?` | Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids). |

**Validation**: At least one signer or one policy is required.

**Contract limits**:
- Max 15 signers per rule
- Max 5 policies per rule
- Name max 20 UTF-8 bytes
- External signer key data max 256 bytes

**Returns**: `TransactionResult`

**Throws**: `WalletException.NotConnected` if no wallet is connected. `ValidationException` if name is empty, signer/policy count exceeds limits, policy address is invalid, or a Delegated signer is not a Stellar account (G...) other than the shared default deployer. `TransactionException` if submission fails.

**Example**:

```kotlin
val result = kit.contextRuleManager.addContextRule(
    contextType = ContextRuleType.CallContract("CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC"),
    name = "TokenTransfers",
    validUntil = null,
    signers = listOf(
        ExternalSigner.webAuthn(verifier, pubkey, credId),
        DelegatedSigner("GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ")
    ),
    policies = mapOf(
        "CAQCCIRDEQSSMJZIFEVCWLBNFYXTAMJSGM2DKNRXHA4TUOZ4HU7D7V6Z" to policyParams
    )
)
```

---

#### getContextRule

```kotlin
suspend fun getContextRule(id: UInt): SCValXdr
```

Retrieves a single context rule by ID as a raw ScVal. Query operation (read-only, no authorization required).

**Parameters**:
- `id`: Context rule ID

**Returns**: Raw SCValXdr containing the rule data.

**Throws**: `WalletException.NotConnected` if no wallet is connected. `TransactionException` if simulation fails or the rule does not exist.

---

#### getContextRulesCount

```kotlin
suspend fun getContextRulesCount(): UInt
```

Retrieves the total number of context rules, including expired ones. Query operation (read-only, no authorization required).

**Returns**: Total rule count.

**Throws**: `WalletException.NotConnected` if no wallet is connected. `TransactionException` if simulation fails. `ValidationException` if the contract returns a non-U32 result.

---

#### getAllContextRules

```kotlin
suspend fun getAllContextRules(maxScanId: UInt = config.maxContextRuleScanId): List<SCValXdr>
```

Retrieves all context rules as raw ScVal objects. Iterates rule IDs from 0 upward, skipping gaps from removed rules, until all rules are found or `maxScanId` is reached.

**Parameters**:
- `maxScanId`: Upper bound on rule IDs to scan. Defaults to `OZSmartAccountConfig.maxContextRuleScanId`.

**Returns**: List of raw ScVal objects, one per context rule.

**Throws**: `WalletException.NotConnected` if no wallet is connected. `TransactionException` if simulation fails. `ValidationException` if the rule count cannot be parsed.

---

#### listContextRules

```kotlin
suspend fun listContextRules(maxScanId: UInt = config.maxContextRuleScanId): List<ParsedContextRule>
```

Lists the context rules with an ID lower than `maxScanId` as parsed objects, including expired ones. This is the primary method for rule discovery.

**Parameters**:
- `maxScanId`: Upper bound on rule IDs to scan. Defaults to `OZSmartAccountConfig.maxContextRuleScanId`.

**Returns**: List of `ParsedContextRule` objects.

**Throws**: `ValidationException` if a rule cannot be parsed. `TransactionException` if simulation fails.

**Example**:

```kotlin
val rules = kit.contextRuleManager.listContextRules()
for (rule in rules) {
    println("Rule ${rule.id}: ${rule.name} (${rule.signers.size} signers, ${rule.policies.size} policies)")
}
```

---

#### updateName

```kotlin
suspend fun updateName(
    id: UInt,
    name: String,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Updates the name of a context rule.

**Parameters**:
- `id`: Context rule ID
- `name`: New rule name (must not be empty; max 20 UTF-8 bytes)
- `selectedSigners`: Optional multi-signer authorization (default: single-signer with the connected passkey).
- `forceMethod`: Optional override to force relayer or RPC submission (default: auto-detect based on config).
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `TransactionResult`

---

#### updateValidUntil

```kotlin
suspend fun updateValidUntil(
    id: UInt,
    validUntil: UInt?,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Updates the expiration ledger of a context rule.

**Parameters**:
- `id`: Context rule ID
- `validUntil`: New expiration ledger, or null to remove expiration
- `selectedSigners`: Optional multi-signer authorization (default: single-signer with the connected passkey).
- `forceMethod`: Optional override to force relayer or RPC submission (default: auto-detect based on config).
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `TransactionResult`

---

#### removeContextRule

```kotlin
suspend fun removeContextRule(
    id: UInt,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Removes a context rule.

**Parameters**:
- `id`: Context rule ID
- `selectedSigners`: Optional multi-signer authorization (default: single-signer with the connected passkey).
- `forceMethod`: Optional override to force relayer or RPC submission (default: auto-detect based on config).
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `TransactionResult`

---

### ParsedContextRule

Parsed representation of a context rule from on-chain data. Returned by `listContextRules()`.

```kotlin
data class ParsedContextRule(
    val id: UInt,
    val contextType: ContextRuleType,
    val name: String,
    val signers: List<SmartAccountSigner>,
    val signerIds: List<UInt>,
    val policies: List<String>,
    val policyIds: List<UInt>,
    val validUntil: UInt?
)
```

| Property | Type | Description |
|----------|------|-------------|
| `id` | `UInt` | Unique identifier of this context rule |
| `contextType` | `ContextRuleType` | Operations this rule applies to |
| `name` | `String` | Human-readable name |
| `signers` | `List<SmartAccountSigner>` | Signers who can authorize matching operations |
| `signerIds` | `List<UInt>` | On-chain signer IDs, positionally aligned with `signers` |
| `policies` | `List<String>` | Policy contract addresses (C-addresses) |
| `policyIds` | `List<UInt>` | On-chain policy IDs, positionally aligned with `policies` |
| `validUntil` | `UInt?` | Expiry ledger number, or null if no expiration |

---

### ContextRuleType

```kotlin
sealed class ContextRuleType {
    object Default : ContextRuleType()
    data class CallContract(val contractAddress: String) : ContextRuleType()
    data class CreateContract(val wasmHash: ByteArray) : ContextRuleType()
    data class CreateContractExternalRef(val owner: String, val tag: String) : ContextRuleType()
}
```

**Usage**:

```kotlin
// Default: applies to all operations
ContextRuleType.Default

// Specific contract: applies to calls to this contract
ContextRuleType.CallContract("CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC")

// Deployment: applies to contract deployments with this WASM hash
ContextRuleType.CreateContract(wasmHashBytes)
```

A `ContextRuleType` value prints as `Default`, `CallContract:<contract address>`, `CreateContract:<WASM hash in lowercase hex>`, or `CreateContractExternalRef:<owner>:<tag>`. The [resolution errors](#resolvecontextruleids) name the context in this form.

Automatic context-rule resolution matches a create-contract invocation whose executable is a CAP-85 external reference to a `CreateContractExternalRef` rule with the same owner and tag, or to a Default rule. It throws a `ValidationException` for a Stellar Asset Contract executable, which carries neither a WASM hash nor a reference to match. Authorize such deployments by supplying explicit rule IDs through the [`resolveContextRuleIds`](#resolvecontextruleids) callback.

---

## Builder Helpers

### OZBuilders

Type-safe constructors for context rule types and signer utilities. Use these instead of constructing `ContextRuleType` directly to get input validation.

```kotlin
val builders = OZBuilders
```

#### createDefaultContextType

```kotlin
fun createDefaultContextType(): ContextRuleType
```

Creates a Default context rule type that matches any operation.

#### createCallContractContextType

```kotlin
fun createCallContractContextType(contractAddress: String): ContextRuleType
```

Creates a CallContract context rule type for a specific contract.

**Parameters**:
- `contractAddress`: The contract address (C-address, validated)

**Throws**: `ValidationException.InvalidAddress` if the address is not a valid C-address

**Example**:

```kotlin
val contextType = OZBuilders.createCallContractContextType("CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC")
val result = kit.contextRuleManager.addContextRule(
    contextType = contextType,
    name = "Token operations",
    signers = signerList,
    policies = policyMap
)
```

#### createCreateContractContextType

```kotlin
fun createCreateContractContextType(wasmHashHex: String): ContextRuleType
fun createCreateContractContextType(wasmHash: ByteArray): ContextRuleType
```

Creates a CreateContract context rule type for a specific WASM hash.

**Parameters**:
- `wasmHashHex`: 64-character hex string (with optional "0x" prefix), or
- `wasmHash`: 32-byte array

**Throws**: `ValidationException.InvalidInput` if the hash length is incorrect, or a 64-character hash holds a character outside 0-9, a-f and A-F

#### createCreateContractExternalRefContextType

```kotlin
fun createCreateContractExternalRefContextType(owner: String, tag: String): ContextRuleType
```

Creates a CreateContractExternalRef context rule type for contracts deployed from the executable reference that the `owner` contract (C-address, validated) stores under `tag` (CAP-85).

**Throws**: `ValidationException.InvalidAddress` if the owner is not a valid C-address

#### Deprecated context-type builder names

`createDefaultContext`, `createCallContractContext`, and `createCreateContractContext` (both overloads) are deprecated aliases of the `create*ContextType` builders above and delegate to them. They are scheduled for removal in the next major release.

#### collectUniqueSignersFromRules

```kotlin
fun collectUniqueSignersFromRules(rules: List<ParsedContextRule>): List<SmartAccountSigner>
```

Collects unique signers from all context rules, removing duplicates across rules.

---

### SmartAccountBuilders

Protocol-agnostic type-safe constructors for signers, plus signer inspection, matching, and deduplication helpers. Use these instead of constructing signer types directly to get input validation.

```kotlin
val builders = SmartAccountBuilders
```

#### Signer constructors

```kotlin
fun createDelegatedSigner(publicKey: String): DelegatedSigner
fun createExternalSigner(verifierAddress: String, keyData: ByteArray): ExternalSigner
fun createWebAuthnSigner(webauthnVerifierAddress: String, publicKey: ByteArray, credentialId: ByteArray): ExternalSigner
fun createEd25519Signer(ed25519VerifierAddress: String, publicKey: ByteArray): ExternalSigner
```

- `createDelegatedSigner`: creates a delegated signer (native Stellar account or contract address) that uses Soroban `require_auth()`; no verifier contract needed. Throws `ValidationException.InvalidAddress` for an invalid address.
- `createExternalSigner`: creates an external signer backed by a verifier contract. `keyData` format depends on the verifier type. Throws `ValidationException.InvalidAddress` or `ValidationException.InvalidInput`.
- `createWebAuthnSigner`: convenience wrapper around `createExternalSigner` that builds the WebAuthn `keyData` (65-byte secp256r1 uncompressed public key + credential ID). Throws on an invalid verifier address, public key, or empty credential ID.
- `createEd25519Signer`: external signer for a 32-byte Ed25519 public key verified by a verifier contract. Throws if the public key is not 32 bytes.

#### Signer inspection

```kotlin
fun getCredentialIdFromSigner(signer: SmartAccountSigner): ByteArray?
fun getCredentialIdStringFromSigner(signer: SmartAccountSigner): String?
fun getPublicKeyFromSigner(signer: SmartAccountSigner): ByteArray?
fun isDelegatedSigner(signer: SmartAccountSigner): Boolean
fun isExternalSigner(signer: SmartAccountSigner): Boolean
fun describeSignerType(signer: SmartAccountSigner): String
```

- `getCredentialIdFromSigner`: extracts the WebAuthn credential ID from a signer's key data, or `null` if it is not a WebAuthn signer.
- `getCredentialIdStringFromSigner`: same as above, Base64URL-encoded, or `null`.
- `getPublicKeyFromSigner`: extracts the 65-byte uncompressed secp256r1 public key from a WebAuthn signer's key data, or `null` if it is not a WebAuthn signer.
- `isDelegatedSigner` / `isExternalSigner`: type checks for `DelegatedSigner` / `ExternalSigner`.
- `describeSignerType` (deprecated): human-readable label such as `"Stellar Account"`, `"Passkey (WebAuthn)"`, `"Ed25519"`, or `"External Verifier"`. Map signer types to display labels in your app instead. Scheduled for removal in the next major release.

#### Signer matching

```kotlin
fun signerMatchesCredential(signer: SmartAccountSigner, credentialId: ByteArray): Boolean
fun signerMatchesCredentialId(signer: SmartAccountSigner, credentialId: String): Boolean
fun signerMatchesAddress(signer: SmartAccountSigner, address: String): Boolean
```

- `signerMatchesCredential`: true if the signer is a WebAuthn signer whose credential ID matches the given raw bytes.
- `signerMatchesCredentialId`: same match against a Base64URL-encoded credential ID string.
- `signerMatchesAddress`: true if the signer is a `DelegatedSigner` with the given G-address or C-address.

#### Comparison and deduplication

```kotlin
fun signersEqual(a: SmartAccountSigner, b: SmartAccountSigner): Boolean
fun getSignerKey(signer: SmartAccountSigner): String
fun collectUniqueSigners(signers: List<SmartAccountSigner>): List<SmartAccountSigner>
```

- `signersEqual`: compares two signers by type and field values (delegated by address; external by verifier address and key data).
- `getSignerKey`: unique string key for a signer suitable for `Map`/`Set` keys (`"delegated:<address>"` or `"external:<verifierAddress>:<keyDataHex>"`); equivalent to `SmartAccountSigner.uniqueKey`.
- `collectUniqueSigners`: removes duplicates from a list using `getSignerKey`, keeping the first occurrence and preserving order.

---

## Utilities

### SmartAccountUtils

Protocol-agnostic cryptographic utilities for WebAuthn signature processing, public key extraction, and deterministic contract address derivation.

```kotlin
val utils = SmartAccountUtils
```

#### normalizeSignature

```kotlin
fun normalizeSignature(derSignature: ByteArray): ByteArray
```

Converts a DER-encoded ECDSA (secp256r1) signature to the compact 64-byte form (32-byte R || 32-byte S) with low-S normalization, as required by the on-chain verifier.

**Parameters**:
- `derSignature`: DER-encoded signature bytes

**Returns**: Compact 64-byte signature

**Throws**: `ValidationException.InvalidInput` if the DER structure is malformed or the R/S values violate secp256r1 constraints

#### extractPublicKeyFromRegistration

```kotlin
fun extractPublicKeyFromRegistration(
    publicKey: ByteArray? = null,
    authenticatorData: ByteArray? = null,
    attestationObject: ByteArray? = null
): ByteArray
```

Extracts the canonical uncompressed 65-byte secp256r1 public key (0x04 prefix + X + Y) from a WebAuthn registration response. The first source given decides, and an empty `publicKey` counts as not given:

1. `publicKey`: a raw 65-byte key or a P-256 SubjectPublicKeyInfo
2. `authenticatorData`: its COSE key
3. `attestationObject`: the COSE key in its `authData`

A COSE key must be an ES256 key on P-256, and the key must lie on the curve. `createWallet`, `addNewPasskeySigner` and the built-in WebAuthn providers read keys this way.

**Returns**: Uncompressed secp256r1 public key (65 bytes)

**Throws**: `ValidationException.InvalidInput` if no source is given, or the first source given holds no valid secp256r1 key

#### getContractSalt

```kotlin
suspend fun getContractSalt(credentialId: ByteArray): ByteArray
```

Returns the SHA-256 of the credential identifier, matching the salt used during deployment.

**Parameters**:
- `credentialId`: WebAuthn credential ID

**Returns**: SHA-256 hash of the credential ID (32 bytes)

#### deriveContractAddress

```kotlin
suspend fun deriveContractAddress(
    credentialId: ByteArray,
    deployerPublicKey: String,
    networkPassphrase: String
): String
```

Derives the deterministic smart-account contract address from the credential ID, the deployer's G-address, and the network passphrase. Used by wallet creation to compute the address without an RPC round trip.

**Parameters**:
- `credentialId`: WebAuthn credential ID used to generate the salt
- `deployerPublicKey`: Stellar account ID (G-address) of the deployer
- `networkPassphrase`: Network passphrase (e.g., `"Test SDF Network ; September 2015"`)

**Returns**: Contract address as a C-address (StrKey encoded)

**Throws**: `ValidationException.InvalidAddress` if the deployer public key is invalid; `ValidationException.InvalidInput` if contract ID encoding fails; `TransactionException.SigningFailed` if hash computation fails

---

## Multi-Signer Operations

### OZMultiSignerManager

Manages multi-signature operations including token transfers and arbitrary contract calls. The caller is responsible for discovering signers from context rules and passing complete signer data via `SelectedSigner`. Submission follows the [submission route](#submission-route).

All three signer kinds — `SelectedSigner.Passkey`, `SelectedSigner.Wallet`, and `SelectedSigner.Ed25519` — may appear in the same `selectedSigners` list. For each auth entry, the passkey and Ed25519 signers sign first in list order, then the wallet signers in list order. Passkey entries trigger WebAuthn prompts, while wallet and Ed25519 entries are signed through the kit-owned `kit.externalSigners` manager.

Note: The `selectedSigners` parameter is also available on individual manager methods (`signerManager`, `policyManager`, `contextRuleManager`). Use those methods for signer, policy, or rule changes with multi-signer authorization. The SDK handles argument encoding and routing internally.

```kotlin
val multiMgr = kit.multiSignerManager
```

---

#### multiSignerTransfer

```kotlin
suspend fun multiSignerTransfer(
    tokenContract: String,
    recipient: String,
    amount: String,
    decimals: Int? = null,
    selectedSigners: List<SelectedSigner>,
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Executes a multi-signature token transfer. The amount is a decimal string (e.g., "100" or "10.5") converted to the token's base units: `decimals` is used when supplied, otherwise the token's on-chain `decimals()` is fetched via `OZTransactionOperations.fetchTokenDecimals`.

The caller explicitly lists every signer. There is no implicit connected passkey: include a `SelectedSigner.Passkey` with its `keyData` if the connected passkey should sign. For each auth entry, the `Passkey` and `Ed25519` entries sign first in list order, then the `Wallet` entries in list order. Each `Passkey` entry triggers one OS WebAuthn prompt; each `Wallet` and `Ed25519` entry signs through the kit-owned `kit.externalSigners` manager.

**Parameters**:
- `tokenContract`: Token contract address (C-address)
- `recipient`: Recipient address (G-address or C-address)
- `amount`: Decimal amount to transfer (e.g., "100" or "10.5")
- `decimals`: Token decimal scale used to convert `amount`. When null (default), the token's on-chain `decimals()` is fetched automatically. Supply it to skip the extra simulation round-trip (XLM and SAC-wrapped classic assets use 7).
- `selectedSigners`: All signers that must sign
- `forceMethod`: Optional override for the submission method. When null (default), the SDK auto-detects whether to use the relayer or direct submission.
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `TransactionResult`

**Example**:

```kotlin
// Signers are obtained from context rule discovery (client-side).
// All three signer kinds may appear in the same list.
val result = kit.multiSignerManager.multiSignerTransfer(
    tokenContract = "CCJZ5DGASBWQXR5MPFCJXMBI333XE5U3FSJTNQU7RIKE3P5GN2K2WYD5",
    recipient = "GCVSEBHB6CTMEHUHIUY4DDFMWQ7PJTHFZGOK2JUD5EG2ARNVS6S22E3K",
    amount = "50",
    selectedSigners = listOf(
        SelectedSigner.Passkey(
            credentialId = credIdStr,
            credentialIdBytes = credIdBytes,
            keyData = signer.keyData
        ),
        SelectedSigner.Wallet("GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ"),
        SelectedSigner.Ed25519(
            verifierAddress = "CAYDAMBQGAYDAMBQGAYDAMBQGAYDAMBQGAYDAMBQGAYDAMBQGAYDBWBA",
            publicKey = ed25519PublicKeyBytes   // 32 bytes
        )
    )
)
```

---

#### multiSignerContractCall

```kotlin
suspend fun multiSignerContractCall(
    target: String,
    targetFn: String,
    targetArgs: List<SCValXdr> = emptyList(),
    selectedSigners: List<SelectedSigner>,
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Calls an arbitrary function on an external contract directly with multi-signer authorization. The host function invokes `target.targetFn(targetArgs)` without going through the smart account's `execute()` entry point. Context rules of type `CallContract(target)` and Default rules are matched, allowing contract-specific multi-signer rules to apply.

This is the multi-signer counterpart to [contractCall](#contractcall).

The method refuses wallet changes, including changes nested in the simulated authorization tree. Submit the wallet function directly through [multiSignerAdminContractCall](#multisigneradmincontractcall), under its admin signing rules.

**Parameters**:
- `target`: Contract address to call (C-address)
- `targetFn`: Function name to invoke on the target contract (must not be blank)
- `targetArgs`: Arguments for the target function as XDR values (use `Scv` helpers)
- `selectedSigners`: All signers that must sign (must not be empty)
- `forceMethod`: Optional submission method override
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `TransactionResult`

**Throws**: `ValidationException` if `target` is not a valid C-address, `targetFn` is blank, or `selectedSigners` is empty. `ValidationException.InvalidInput` (7003) if the call or its simulation holds a wallet change; see [adminContractCall](#admincontractcall). `SmartAccountException` if signing or submission fails.

**Example**:

```kotlin
// Multi-signer token approve using a CallContract rule with threshold 2-of-3
val result = kit.multiSignerManager.multiSignerContractCall(
    target = tokenContractId,
    targetFn = "approve",
    targetArgs = listOf(
        Scv.toAddress(Address(smartAccountAddress).toSCAddress()),
        Scv.toAddress(Address(spenderAddress).toSCAddress()),
        Scv.toInt128(OZTransactionOperations.amountToBaseUnits("100", decimals = 7)),
        Scv.toUint32(expirationLedger)
    ),
    selectedSigners = listOf(
        SelectedSigner.Passkey(
            credentialId = credIdStr,
            credentialIdBytes = credIdBytes,
            keyData = signer.keyData
        ),
        SelectedSigner.Wallet("GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ")
    )
)
```

---

#### multiSignerAdminContractCall

```kotlin
suspend fun multiSignerAdminContractCall(
    target: String,
    targetFn: String,
    targetArgs: List<SCValXdr> = emptyList(),
    selectedSigners: List<SelectedSigner>,
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

The multi-signer form of [adminContractCall](#admincontractcall): it signs a wallet change under the same rules. `selectedSigners` lists every signer that must sign, as for [multiSignerContractCall](#multisignercontractcall).

**Throws**: `ValidationException` if `target` is not a valid C-address, `targetFn` is blank, or `selectedSigners` is empty. `ValidationException.InvalidInput` (7003) for a nested or repeated wallet change, a root that differs from the submitted call, or a refused `upgrade`, as for [adminContractCall](#admincontractcall). `SmartAccountException` if signing or submission fails.

---

#### multiSignerExecuteAndSubmit

```kotlin
suspend fun multiSignerExecuteAndSubmit(
    target: String,
    targetFn: String,
    targetArgs: List<SCValXdr> = emptyList(),
    selectedSigners: List<SelectedSigner>,
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Executes an arbitrary contract function through the smart account's `execute` entry point with multi-signer authorization. This is the multi-signer counterpart to `executeAndSubmit()`. Use it when a contract call must be authorized by more than one signer -- for example, a governance vote, a multisig swap, or any operation gated by a multi-signer context rule.

For standard signer, policy, and context rule operations, pass `selectedSigners` directly to the respective manager methods (see the note in the section intro).

The method routes the call through the smart account contract's `execute(target, target_fn, target_args)` entry point and collects signatures from all `selectedSigners` before submission.

The method signs on the admin path with `execute` as the one wallet change of the authorization entry; see [adminContractCall](#admincontractcall). Passing the connected wallet as `target` fails simulation with `TransactionException.SimulationFailed` (5001), because Soroban prohibits contract re-entry. Use the matching manager method with `selectedSigners`, or submit the wallet function directly through `multiSignerAdminContractCall`.

**Parameters**:
- `target`: Target contract address (C-address)
- `targetFn`: Function name to invoke on the target contract
- `targetArgs`: Pre-encoded arguments as `SCValXdr` list. Use `Scv` helpers (e.g., `Scv.toUint32`, `Scv.toBoolean`, `Scv.toAddress`) to encode each argument. Defaults to empty.
- `selectedSigners`: All signers that must sign
- `forceMethod`: Optional override for the submission method. When null (default), the SDK auto-detects whether to use the relayer or direct submission.
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry. See [ResolveContextRuleIds](#resolvecontextruleids).

**Returns**: `TransactionResult`

**Example**:

```kotlin
val result = kit.multiSignerManager.multiSignerExecuteAndSubmit(
    target = "CDAO_CONTRACT...",
    targetFn = "vote",
    targetArgs = listOf(
        Scv.toUint32(proposalId),
        Scv.toBoolean(true)
    ),
    selectedSigners = listOf(
        SelectedSigner.Passkey(
            credentialId = credIdStr,
            credentialIdBytes = credIdBytes,
            keyData = signer.keyData
        ),
        SelectedSigner.Wallet("GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ")
    )
)
```

---

#### submitWithMultipleSigners

```kotlin
suspend fun submitWithMultipleSigners(
    hostFunction: HostFunctionXdr,
    selectedSigners: List<SelectedSigner>,
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Low-level multi-signer submission pipeline. Accepts a pre-built `HostFunctionXdr` and handles the full lifecycle: simulation, auth entry extraction, multi-signer signing (passkey, wallet, and Ed25519), re-simulation, and submission.

`submitWithMultipleSigners` signs on the generic path that `multiSignerTransfer` and `multiSignerContractCall` use, so it refuses a wallet change; see [multiSignerAdminContractCall](#multisigneradmincontractcall). Use it for a host function that the higher-level methods do not build.

**Parameters**:
- `hostFunction`: Pre-built host function to invoke
- `selectedSigners`: All signers that must sign
- `forceMethod`: Optional submission method override
- `resolveContextRuleIds`: Optional callback that returns context rule IDs for each authorization entry

**Returns**: `TransactionResult`

**Throws**: `ValidationException` if `kit.externalSigners` has no signing source for a given wallet or Ed25519 signer (no in-memory key registered and no configured adapter that can sign for it). `ValidationException.InvalidInput` (7003) if the simulation of `hostFunction` holds a wallet change; see [adminContractCall](#admincontractcall). `SmartAccountException` if signing or submission fails.

---
## External Signer Management

### OZExternalSignerManager

The kit-owned manager for external (non-passkey) signers, accessed as `kit.externalSigners`. It is the single front door through which the multi-signer pipeline resolves and signs `SelectedSigner.Wallet` (G-address) and `SelectedSigner.Ed25519` entries.

The manager handles two signer kinds, each with two custody models:

1. **Wallet (G-address) signers** — sign auth entries for `SelectedSigner.Wallet` entries.
   - In-memory: register a secret seed at runtime via `kit.externalSigners.addFromSecret("S...")`. The SDK holds the key in memory.
   - Adapter: supply an `ExternalWalletAdapter` via `OZSmartAccountConfig.externalWallet` at kit construction (Freighter, hardware, remote). The SDK never sees the key.
   - Resolution precedence: for a wallet address the manager tries the in-memory keypair first, then the adapter.
2. **Ed25519 external signers** — sign auth digests for `SelectedSigner.Ed25519` entries. The registry key is the tuple `(verifierAddress, publicKey)`, matching the on-chain `External(verifier, keyData)` signer slot.
   - In-memory: register a raw 32-byte seed at runtime via `kit.externalSigners.addEd25519FromRawKey(rawBytes, verifierAddress)`. The SDK holds the key in memory.
   - Adapter: supply an `OZExternalEd25519SignerAdapter` via `OZSmartAccountConfig.externalEd25519Adapter` at kit construction (hardware wallet, HSM, remote signing service). The SDK never sees the key.
   - Resolution precedence: for an Ed25519 slot the manager tries the adapter first, then the in-memory key.


The four registration paths:

```kotlin
val config = OZSmartAccountConfig.builder(rpcUrl, networkPassphrase, wasmHash, verifier)
    // Wallet adapter custody model
    .externalWallet(myWalletAdapter)
    // Ed25519 adapter custody model
    .externalEd25519Adapter(myHardwareAdapter)
    .build()
val kit = OZSmartAccountKit.create(config)

// Wallet in-memory custody model: register a secret seed at runtime
val walletAddress = kit.externalSigners.addFromSecret("SCZANGBA5YHTNYVVV4C3U252E2B6P6F5T3U6MM63WBSBZATAQI3EBTQ4")

// Ed25519 in-memory custody model: register a raw 32-byte seed at runtime
val ed25519PublicKey = kit.externalSigners.addEd25519FromRawKey(
    secretKeyBytes = rawSeedBytes,   // exactly 32 bytes
    verifierAddress = "CAYDAMBQGAYDAMBQGAYDAMBQGAYDAMBQGAYDAMBQGAYDAMBQGAYDBWBA"
)
```

For a concrete `ExternalWalletAdapter` implementation, see the example implementation in the smart account demo. See also [SelectedSigner.Ed25519](#selectedsigner).

#### Standalone construction (advanced)

The multi-signer pipeline always uses the kit-owned `kit.externalSigners`. Constructing a manager directly is an advanced, optional path for using the signer registry outside a kit.

```kotlin
val manager = OZExternalSignerManager(
    networkPassphrase = "Test SDF Network ; September 2015",
    walletAdapter = myWalletAdapter,
    ed25519Adapter = myHardwareAdapter
)
```

**Constructor Parameters**:
- `networkPassphrase`: Stellar network passphrase (e.g., `"Test SDF Network ; September 2015"`)
- `walletAdapter`: Optional `ExternalWalletAdapter` for external wallet connections (e.g., Freighter, LOBSTR).
- `ed25519Adapter`: Optional `OZExternalEd25519SignerAdapter` backing the Ed25519 adapter custody model. Consulted before the in-memory Ed25519 registry (adapter-first precedence).

---

#### hasWalletAdapter

```kotlin
val hasWalletAdapter: Boolean
```

Whether an external wallet adapter is configured. Returns true if the manager was initialized with a non-null `ExternalWalletAdapter`.

---

#### addFromSecret

```kotlin
suspend fun addFromSecret(secretKey: String): String
```

Adds an Ed25519 keypair from a secret key (memory-only, not persisted).

**Parameters**: `secretKey` - Stellar secret key (S...)

**Returns**: Derived G-address

**Throws**: `SignerException.Invalid` if key is invalid

---

#### canSignFor

```kotlin
suspend fun canSignFor(address: String): Boolean
```

Checks if any managed signer can sign for the given address.

**Parameters**: `address` - G-address to check

**Returns**: True if a keypair or connected wallet can sign

---

#### get

```kotlin
suspend fun get(address: String): ExternalSignerInfo?
```

Returns the signer info for the given address. Checks keypair signers first (takes precedence), then wallet signers.

**Parameters**: `address` - G-address to look up

**Returns**: The signer info, or null if no signer exists for this address

---

#### getAll

```kotlin
suspend fun getAll(): List<ExternalSignerInfo>

data class ExternalSignerInfo(
    val address: String,
    val type: ExternalSignerType,
    val walletName: String? = null,
    val walletId: String? = null
)

enum class ExternalSignerType {
    KEYPAIR,
    WALLET
}
```

Lists all managed external signers (keypair and wallet).

**Returns**: List of signer information

---

#### hasSigners

```kotlin
suspend fun hasSigners(): Boolean
```

Checks if any external signers are registered (keypair or wallet).

**Returns**: True if at least one signer is managed

---

#### signAuthEntry

```kotlin
suspend fun signAuthEntry(
    address: String,
    authEntry: String
): SignAuthEntryResult
```

Signs an authorization entry preimage with the appropriate signer. It does not check whether the entry changes the smart account; the signing pipelines of the kit make that check (see [adminContractCall](#admincontractcall)).

**Parameters**:
- `address`: G-address identifying the signer
- `authEntry`: Base64-encoded HashIdPreimage XDR

**Returns**: [SignAuthEntryResult](#signauthentryresult) with the base64-encoded raw 64-byte Ed25519 signature and the signer address

**Throws**: `SignerException.NotFound`, `TransactionException.SigningFailed`

---

#### remove

```kotlin
suspend fun remove(address: String)
```

Removes a signer by address.

**Parameters**: `address` - G-address of signer to remove

---

#### removeAll

```kotlin
suspend fun removeAll()
```

Removes all managed signers and disconnects external wallets. Also clears all Ed25519 registrations from the in-memory registry. The configured Ed25519 adapter is not affected.

---

#### addEd25519FromRawKey

```kotlin
suspend fun addEd25519FromRawKey(secretKeyBytes: ByteArray, verifierAddress: String): ByteArray
```

Registers an Ed25519 signing keypair derived from a raw 32-byte secret key seed. The keypair is held in memory only and is never persisted to storage. Registration is keyed by the tuple `(verifierAddress, publicKey)`, so the same 32-byte seed registered under two different verifier addresses is stored as two independent entries.

**Parameters**:
- `secretKeyBytes`: Raw 32-byte Ed25519 seed (not an S-strkey). For sources that emit raw bytes (hardware tokens, HSMs), pass the bytes directly without encoding.
- `verifierAddress`: C-strkey of the Ed25519 verifier contract under which the signer is registered on-chain.

**Returns**: The derived 32-byte Ed25519 public key.

**Throws**:
- `ValidationException.InvalidInput` when `secretKeyBytes` is not exactly 32 bytes.
- `SignerException.Invalid` when keypair construction fails.

```kotlin
// Decode a hex-encoded 32-byte seed and register it
val seedHex = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
val seedBytes = seedHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
val derivedPublicKey = kit.externalSigners.addEd25519FromRawKey(
    secretKeyBytes = seedBytes,
    verifierAddress = "CAYDAMBQGAYDAMBQGAYDAMBQGAYDAMBQGAYDAMBQGAYDAMBQGAYDBWBA"
)
// derivedPublicKey is 32 bytes — verify it matches the on-chain signer's publicKey
```

---

#### canSignEd25519For

```kotlin
fun canSignEd25519For(verifierAddress: String, publicKey: ByteArray): Boolean
```

Returns whether a signing source is available for the given `(verifierAddress, publicKey)` pair. Checks the adapter first (adapter-first precedence), then the in-memory keypair registry. Not a `suspend` function.

**Parameters**:
- `verifierAddress`: C-strkey of the Ed25519 verifier contract.
- `publicKey`: 32-byte Ed25519 public key identifying the signer slot.

**Returns**: `true` when a signing source is available.

```kotlin
val canSign = kit.externalSigners.canSignEd25519For(verifierAddress, publicKey)
if (canSign) {
    println("Ready to sign for this signer slot")
}
```

---

#### signEd25519AuthDigest

```kotlin
suspend fun signEd25519AuthDigest(
    verifierAddress: String,
    publicKey: ByteArray,
    authDigest: ByteArray
): ByteArray
```

Produces a 64-byte Ed25519 signature over `authDigest`. Resolves the signing source using adapter-first precedence: the adapter is checked first; if it declines, the in-memory registry is used. Throws when neither source is available.

It does not check whether the authorization entry behind `authDigest` changes the smart account; the signing pipelines of the kit make that check (see [adminContractCall](#admincontractcall)).

Adapter calls may take arbitrarily long (e.g., user confirmation on a hardware device) and may safely call back into the manager without deadlock.

**Parameters**:
- `verifierAddress`: C-strkey of the Ed25519 verifier contract.
- `publicKey`: 32-byte Ed25519 public key identifying the signer slot.
- `authDigest`: 32-byte auth digest to sign.

**Returns**: 64-byte raw Ed25519 signature.

**Throws**:
- `ValidationException.InvalidInput` when no signing source is registered for the given tuple.
- `TransactionException.SigningFailed` when the adapter or keypair signing call fails.

---

#### removeEd25519

```kotlin
suspend fun removeEd25519(verifierAddress: String, publicKey: ByteArray)
```

Removes a registered Ed25519 signer from the in-memory registry. No-op when no keypair is registered for `(verifierAddress, publicKey)`. The configured Ed25519 adapter is not affected.

**Parameters**:
- `verifierAddress`: C-strkey of the Ed25519 verifier contract.
- `publicKey`: 32-byte Ed25519 public key identifying the signer slot to remove.

```kotlin
kit.externalSigners.removeEd25519(verifierAddress, publicKey)
```

---

### OZExternalEd25519SignerAdapter

Adapter interface for out-of-process Ed25519 signing sources. Implement this interface to route Ed25519 signing through a hardware wallet, HSM, or remote signing service, and supply it via `OZSmartAccountConfig.externalEd25519Adapter` at kit construction.

```kotlin
interface OZExternalEd25519SignerAdapter {
    fun canSignFor(verifierAddress: String, publicKey: ByteArray): Boolean
    suspend fun signAuthDigest(authDigest: ByteArray, publicKey: ByteArray): ByteArray
}
```

**`canSignFor`**: Called before the in-memory registry is consulted. When this returns `true`, the adapter must be able to fulfill a subsequent `signAuthDigest` call for the same key without error.

**`signAuthDigest`**: Produces a 64-byte Ed25519 signature over `authDigest`. The pipeline locally verifies the returned signature before incorporating it into the authorization payload.

**Parameters**:
- `verifierAddress`: C-strkey of the Ed25519 verifier contract identifying the on-chain signer slot.
- `publicKey`: 32-byte Ed25519 public key identifying the signer slot.
- `authDigest`: 32-byte digest to sign, of the wallet's `AuthDigestScheme`: `SHA-256(signaturePayload || contextRuleIds.toXDR())` for stellar-accounts 0.7, `SHA-256(XDR(AuthDigestPreimage))` for 0.8.0.

```kotlin
class MyHardwareAdapter : OZExternalEd25519SignerAdapter {
    override fun canSignFor(verifierAddress: String, publicKey: ByteArray): Boolean =
        hardwareDevice.hasSigner(publicKey)

    override suspend fun signAuthDigest(authDigest: ByteArray, publicKey: ByteArray): ByteArray =
        hardwareDevice.sign(authDigest, publicKey)  // blocks until user confirms on device
}

val config = OZSmartAccountConfig.builder(rpcUrl, networkPassphrase, wasmHash, verifier)
    .externalEd25519Adapter(MyHardwareAdapter())
    .build()
val kit = OZSmartAccountKit.create(config)
```

---

## Indexer Client

The SDK includes an indexer client for reverse lookups from signer credentials to smart account contracts. The indexer is auto-configured for testnet and mainnet when no explicit URL is provided.

### Using via OZSmartAccountKit (Recommended)

```kotlin
val kit = OZSmartAccountKit.create(config)

val credentialId = "Xk3vR8pLq2Tz0bNcY7mWdA"
// Unverified candidates: every wallet that holds the passkey as a signer
val contracts = kit.indexerClient?.lookupByCredentialId(credentialId)

// Discover contracts by signer address
val contractsByAddress = kit.indexerClient?.lookupByAddress("GDAT5HWTGIU4TSSZ4752OUC4SABDLTLZFRPZUJ3D6LKBNEPA7V2CIG54")

// Get full contract details (rules, signers, policies)
val details = kit.indexerClient?.getContract("CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC")

// Health and stats
val healthy = kit.indexerClient?.isHealthy()
val stats = kit.indexerClient?.getStats()
```

### Using OZIndexerClient Directly

```kotlin
// Create client for a specific network (uses default indexer URL)
val indexer = OZIndexerClient.forNetwork("Test SDF Network ; September 2015")

// Or with a custom URL
val customIndexer = OZIndexerClient(
    indexerUrl = "https://testnet.mercurydata.app/rest/smart-account-indexer",
    timeoutMs = 10000
)
```

### Constructor

```kotlin
class OZIndexerClient(
    indexerUrl: String,
    timeoutMs: Long = OZConstants.DEFAULT_INDEXER_TIMEOUT_MS,
    injectedClient: HttpClient? = null
)
```

| Parameter | Type | Description |
|-----------|------|-------------|
| `indexerUrl` | `String` | Indexer service URL (must use HTTPS, or http://localhost for development, and include a host) |
| `timeoutMs` | `Long` | Request timeout in milliseconds (default: `OZConstants.DEFAULT_INDEXER_TIMEOUT_MS`) |
| `injectedClient` | `HttpClient?` | Optional custom HTTP client for testing (default: null). When supplied, it is not closed by `close()`. |

**Throws**: `ConfigurationException.InvalidConfig` if `indexerUrl` is blank, not HTTPS (http://localhost permitted), or has no host.

### Factory Methods

#### forNetwork

```kotlin
companion object {
    fun forNetwork(
        networkPassphrase: String,
        timeoutMs: Long = OZConstants.DEFAULT_INDEXER_TIMEOUT_MS
    ): OZIndexerClient?
}
```

Creates an `OZIndexerClient` using the default indexer URL for a known network. Returns null if no default URL is configured for the network.

#### getDefaultUrl

```kotlin
fun getDefaultUrl(networkPassphrase: String): String?
```

Returns the default indexer URL for a given network passphrase, or null if unknown.

### Methods

#### lookupByCredentialId

```kotlin
suspend fun lookupByCredentialId(credentialId: String): CredentialLookupResponse
```

Finds all smart account contracts where the given credential is registered as a signer. The listed contracts are unverified candidates. The credential ID must be Base64URL-encoded (RFC 4648, no padding). The SDK converts it to hex internally before calling the indexer API.

**Returns**: `CredentialLookupResponse`

**Throws**: `ValidationException` if the credential ID is not valid base64url. `IndexerException` if the request fails or times out. `IndexerException.RequestFailed` also for an answer that fails the kit's checks. The answer needs schema version 2, a boolean `complete`, an `indexedThroughLedger` of at least 1, and the requested credential ID. Its `count` must equal the number of contracts, and its incomplete reasons must be known ones.

---

#### lookupByAddress

```kotlin
suspend fun lookupByAddress(address: String): AddressLookupResponse
```

Finds all smart account contracts where the given address is registered as a signer. Accepts both G-addresses (Stellar accounts) and C-addresses (contracts).

**Returns**: `AddressLookupResponse`

**Throws**: `ValidationException` if the address format is invalid. `IndexerException` if the request fails or times out.

---

#### getContract

```kotlin
suspend fun getContract(contractId: String): ContractDetailsResponse
```

Retrieves full details for a smart account contract including all context rules, signers, and policies.

**Returns**: `ContractDetailsResponse`

**Throws**: `ValidationException` if the contract ID format is invalid. `IndexerException` if the request fails or times out.

---

#### getStats

```kotlin
suspend fun getStats(): IndexerStatsResponse
```

Returns indexer service statistics (total contracts indexed, credentials, ledger range, event type breakdown).

**Throws**: `IndexerException` if the request fails or times out.

---

#### isHealthy

```kotlin
suspend fun isHealthy(): Boolean
```

Returns true if the indexer service is reachable and healthy, false on errors.

---

#### close

```kotlin
fun close()
```

Closes the HTTP client. The client must not be used after calling this. When using via `kit.indexerClient`, the kit's `close()` handles this automatically.

---

### Response Types

#### CredentialLookupResponse

```kotlin
data class CredentialLookupResponse(
    val credentialId: String,
    val contracts: List<IndexedContractSummary>,
    val count: Int,
    val schema: Int,
    val complete: Boolean,
    val indexedThroughLedger: Long,
    val incompleteReasons: List<String>? = null
)
```

`schema` is the answer's schema version, 2. `complete` tells whether the indexer scanned completely and confirmed every candidate. `indexedThroughLedger` is the latest ledger the answer reflects. `incompleteReasons` names why an answer is incomplete (`reducer_errors`, `index_behind`).

#### AddressLookupResponse

```kotlin
data class AddressLookupResponse(
    val signerAddress: String,
    val contracts: List<IndexedContractSummary>,
    val count: Int
)
```

#### ContractDetailsResponse

```kotlin
data class ContractDetailsResponse(
    val contractId: String,
    val summary: IndexedContractSummary,
    val contextRules: List<IndexedContextRule>
)
```

#### IndexedContractSummary

```kotlin
data class IndexedContractSummary(
    val contractId: String,
    val contextRuleCount: Int,
    val externalSignerCount: Int,
    val delegatedSignerCount: Int,
    val nativeSignerCount: Int,
    val firstSeenLedger: Int,
    val lastSeenLedger: Int,
    val contextRuleIds: List<Int>
)
```

#### IndexedContextRule

```kotlin
data class IndexedContextRule(
    val contextRuleId: Int,
    val signers: List<IndexedSigner>,
    val policies: List<IndexedPolicy>
)
```

#### IndexedSigner

```kotlin
data class IndexedSigner(
    val signerType: String,       // "External", "Delegated", or "Native"
    val signerAddress: String?,   // G-address (Delegated/Native signers)
    val credentialId: String?     // Hex-encoded credential ID (External signers)
)
```

#### IndexedPolicy

```kotlin
data class IndexedPolicy(
    val policyAddress: String,
    val installParams: JsonElement?  // Policy-specific parameters
)
```

#### IndexerStatsResponse

```kotlin
data class IndexerStatsResponse(
    val stats: IndexerStats
)

data class IndexerStats(
    val totalEvents: Long,
    val uniqueContracts: Long,
    val uniqueCredentials: Long,
    val firstLedger: Long,
    val lastLedger: Long,
    val eventTypes: List<EventTypeCount>
)

data class EventTypeCount(
    val eventType: String,
    val count: Long
)
```

---

#### HealthCheckResponse

Raw response from the indexer health endpoint. `isHealthy()` wraps this and returns a `Boolean`.

```kotlin
data class HealthCheckResponse(
    val status: String
)
```

---

## Relayer Client

The SDK includes a relayer client for fee-sponsored transaction submission. When configured, the SDK routes the wallet's transactions through the relayer, so users don't need XLM to pay fees.

### Using via OZSmartAccountKit (Recommended)

The kit picks the route as [Submission route](#submission-route) describes. The example takes a kit that is connected to a wallet and whose config sets `relayerUrl` and your own funded `deployerKeypair`, which the RPC call needs:

```kotlin
suspend fun submitThroughRelayer(
    kit: OZSmartAccountKit,
    tokenContract: String,
    recipient: String,
    transactionEnvelope: TransactionEnvelopeXdr
) {
    // Transactions automatically use the relayer
    kit.transactionOperations.transfer(tokenContract, recipient, "10")

    // Bypass the relayer: the own deployerKeypair sources and pays
    kit.transactionOperations.transfer(
        tokenContract, recipient, "10",
        forceMethod = SubmissionMethod.RPC
    )

    // Access the relayer client directly
    kit.relayerClient?.sendXdr(transactionEnvelope)
}
```

### Constructor

```kotlin
class OZRelayerClient(
    relayerUrl: String,
    timeoutMs: Long = OZConstants.DEFAULT_RELAYER_TIMEOUT_MS,
    injectedClient: HttpClient? = null
)
```

| Parameter | Type | Description |
|-----------|------|-------------|
| `relayerUrl` | `String` | Relayer endpoint URL (must use HTTPS, or http://localhost for development, and include a host) |
| `timeoutMs` | `Long` | Default request timeout in milliseconds (default: 6 minutes for testnet retries) |
| `injectedClient` | `HttpClient?` | Optional custom HTTP client for testing (default: null, the client creates and owns its own HTTP client). When supplied, it is not closed by `close()`. |

**Throws**: `ConfigurationException.InvalidConfig` if `relayerUrl` is blank, not HTTPS (`http://localhost` is permitted for development), or has no host.

### Methods

#### send

```kotlin
suspend fun send(
    hostFunction: HostFunctionXdr,
    authEntries: List<SorobanAuthorizationEntryXdr>,
    perRequestTimeoutMs: Long? = null
): RelayerResponse
```

Submits a host function with signed authorization entries for fee sponsoring. The relayer builds the transaction with its own channel account and pays the fee. XDR encoding to base64 is handled internally.

Returns errors in `RelayerResponse`.

**Parameters**:
- `hostFunction`: Host function XDR to execute
- `authEntries`: Signed authorization entries
- `perRequestTimeoutMs`: Optional per-request timeout override

**Returns**: `RelayerResponse`

---

#### sendXdr

```kotlin
suspend fun sendXdr(
    transactionEnvelope: TransactionEnvelopeXdr,
    perRequestTimeoutMs: Long? = null
): RelayerResponse
```

Submits a complete signed transaction envelope for fee-bumping. Used when the transaction contains source_account auth entries that require the deployer signature. XDR encoding to base64 is handled internally.

Returns errors in `RelayerResponse`.

**Parameters**:
- `transactionEnvelope`: Signed transaction envelope XDR
- `perRequestTimeoutMs`: Optional per-request timeout override

**Returns**: `RelayerResponse`

---

#### close

```kotlin
override fun close()
```

Closes the owned HTTP client and releases its resources. When an injected client was supplied (testing), it is not closed — the caller retains ownership. The client must not be used after `close()`. When using via `kit.relayerClient`, the kit's `close()` handles this automatically.

---

### Response and Error Types

#### RelayerResponse

```kotlin
data class RelayerResponse(
    val success: Boolean,
    val transactionId: String? = null,
    val hash: String? = null,
    val status: String? = null,
    val error: String? = null,
    val errorCode: String? = null,
    val details: JsonElement? = null
)
```

| Property | Type | Description |
|----------|------|-------------|
| `success` | `Boolean` | Whether the transaction was successfully submitted |
| `transactionId` | `String?` | Transaction ID assigned by the relayer |
| `hash` | `String?` | Hash of the transaction the relayer submitted, which for a fee bump is the hash of the fee bump transaction. `createWallet` and `deployPendingCredential` look up their confirmation under this hash. A missing or empty hash fails the deployment with `TransactionException.SubmissionFailed` (5003). The RPC also finds a fee bump under its inner hash, so the inner hash fails the hash check with 5003 too. A hash the network never confirms ends in `TransactionException.Timeout` (5004) |
| `status` | `String?` | Transaction status (e.g., "PENDING", "SUCCESS", "ERROR") |
| `error` | `String?` | Error message if the request failed |
| `errorCode` | `String?` | Error code for programmatic handling (see `RelayerErrorCodes`) |
| `details` | `JsonElement?` | Additional error details from the relayer |

#### RelayerErrorCodes

```kotlin
object RelayerErrorCodes {
    const val INVALID_PARAMS = "INVALID_PARAMS"
    const val INVALID_XDR = "INVALID_XDR"
    const val POOL_CAPACITY = "POOL_CAPACITY"
    const val SIMULATION_FAILED = "SIMULATION_FAILED"
    const val ONCHAIN_FAILED = "ONCHAIN_FAILED"
    const val INVALID_TIME_BOUNDS = "INVALID_TIME_BOUNDS"
    const val FEE_LIMIT_EXCEEDED = "FEE_LIMIT_EXCEEDED"
    const val UNAUTHORIZED = "UNAUTHORIZED"
    const val TIMEOUT = "TIMEOUT"
}
```

---

## Auth Helpers

These helpers are the lower-level building blocks the kit uses internally to construct OpenZeppelin authorization payloads. They are exposed publicly as escape hatches for callers that need to build, sign, or attach authorization entries by hand.

### SmartAccountAuth

```kotlin
enum class AuthDigestScheme { LEGACY_CONCAT, PREIMAGE_V1 }

data class EntryAuthDigest(val signaturePayload: ByteArray, val authDigest: ByteArray, val delegatedAuthArgs: List<SCValXdr>)

object SmartAccountAuth {
    suspend fun computeEntryAuthDigest(
        entry: SorobanAuthorizationEntryXdr,
        expirationLedger: UInt,
        networkPassphrase: String,
        contextRuleIds: List<UInt>,
        scheme: AuthDigestScheme
    ): EntryAuthDigest

    @Deprecated("Computes the stellar-accounts 0.7 digest only. Use computeEntryAuthDigest with the AuthDigestScheme of the code the wallet runs.")
    suspend fun buildAuthDigest(
        signaturePayload: ByteArray,
        contextRuleIds: List<UInt>
    ): ByteArray

    suspend fun buildAuthPayloadHash(
        entry: SorobanAuthorizationEntryXdr,
        expirationLedger: UInt,
        networkPassphrase: String
    ): ByteArray

    suspend fun buildSourceAccountAuthPayloadHash(
        entry: SorobanAuthorizationEntryXdr,
        address: SCAddressXdr,
        nonce: Int64Xdr,
        expirationLedger: UInt,
        networkPassphrase: String,
        useUpgradedAuth: Boolean = true
    ): ByteArray

    suspend fun signAuthEntry(
        entry: SorobanAuthorizationEntryXdr,
        signer: SmartAccountSigner,
        signature: SmartAccountSignature,
        expirationLedger: UInt,
        contextRuleIds: List<UInt> = emptyList()
    ): SorobanAuthorizationEntryXdr

    fun addRawSignatureMapEntry(
        entry: SorobanAuthorizationEntryXdr,
        signerKey: SCValXdr,
        signatureValue: SCValXdr,
        contextRuleIds: List<UInt> = emptyList()
    ): SorobanAuthorizationEntryXdr
}
```

- `computeEntryAuthDigest(entry, expirationLedger, networkPassphrase, contextRuleIds, scheme)`: returns the signature payload of the entry, the digest that External signers sign, and the `__check_auth` arguments that Delegated signers authorize. `scheme` must be the one the wallet's code checks: `LEGACY_CONCAT` for stellar-accounts 0.7, `PREIMAGE_V1` for 0.8.0; the contract rejects a signature over the other digest.
- `buildAuthDigest(signaturePayload, contextRuleIds)`: deprecated, computes the stellar-accounts 0.7 digest `SHA-256(signaturePayload || contextRuleIds.toXDR())` only. Use `computeEntryAuthDigest` with the wallet's scheme.
- `buildAuthPayloadHash(entry, expirationLedger, networkPassphrase)` — computes the `HashIdPreimage::SorobanAuthorization` hash that must be signed to authorize an entry with address credentials.
- `buildSourceAccountAuthPayloadHash(entry, address, nonce, expirationLedger, networkPassphrase, useUpgradedAuth = true)` — variant for source-account credentials, typically used when converting them to address credentials for relayer fee sponsoring. `useUpgradedAuth` selects the arm: true (the default) hashes the ADDRESS_V2 address-bound preimage, false the legacy ADDRESS preimage.
- `signAuthEntry(entry, signer, signature, expirationLedger, contextRuleIds)` — attaches a pre-computed signature to an authorization entry. Does NOT perform cryptographic signing. Returns a fresh entry; when `contextRuleIds` is non-empty it overrides any existing identifiers in the payload.
- `addRawSignatureMapEntry(entry, signerKey, signatureValue, contextRuleIds)` — adds a raw key/value entry to the auth entry's signature map. Used for delegated-signer placeholders where the value is `Bytes` rather than a signature.

Neither `signAuthEntry` nor `addRawSignatureMapEntry` checks whether the entry changes the smart account; the signing pipelines of the kit make that check (see [adminContractCall](#admincontractcall)).

### SmartAccountAuthPayload

```kotlin
data class SmartAccountAuthPayload(
    val signers: MutableMap<SmartAccountSigner, ByteArray>,
    val contextRuleIds: List<UInt>
)
```

In-memory representation of the AuthPayload accepted by the OpenZeppelin smart-account contract: a `Map` with two fields, `context_rule_ids` and `signers`. The `signers` map is mutable so callers and the codec can add or replace entries in place before encoding back to an `SCValXdr`.

### SmartAccountAuthPayloadCodec

```kotlin
object SmartAccountAuthPayloadCodec {
    fun read(signatureScVal: SCValXdr): SmartAccountAuthPayload
    fun write(payload: SmartAccountAuthPayload): SCValXdr
    fun upsertSigner(
        payload: SmartAccountAuthPayload,
        signer: SmartAccountSigner,
        signatureBytes: ByteArray
    )
    fun signerFromScVal(scVal: SCValXdr): SmartAccountSigner
}
```

Codec for reading and writing `SmartAccountAuthPayload` to and from `SCValXdr`. Inner signer entries are sorted in the Soroban host's ScMap key order (content order, length as tiebreaker), matching how the contract materializes the map. Signature bytes are verifier-dependent: WebAuthn and Policy entries are XDR-encoded `SCValXdr`; Ed25519 entries carry the raw 64-byte signature (no XDR wrapper).

- `read(signatureScVal)` — accepts `SCValXdr.Void` (returns an empty payload) or `SCValXdr.Map` (the full payload).
- `write(payload)` — builds the outer map (`context_rule_ids` then `signers`) and sorts the inner signer entries deterministically.
- `upsertSigner(payload, signer, signatureBytes)` — inserts or replaces a signer's entry in the payload.
- `signerFromScVal(scVal)` — decodes a signer-key ScVal back into the matching `SmartAccountSigner`.

---

## Events

> **Scope — SDK lifecycle events only.** `kit.events` emits **kit-level** events (wallet connected/disconnected, credential created/deleted, session expired, transaction signed/submitted). It does **not** emit on-chain smart-account contract events such as `SignerAdded`, `SignerRemoved`, `PolicyInstalled`, `PolicyRemoved`, `ContextRuleAdded`, or `ContextRuleRemoved`. Those are emitted by the OpenZeppelin smart-account contract and must be queried via `SorobanServer.getEvents()` with the account's contract ID as a filter. There are no `SmartAccountEvent` subtypes for these contract events, so they cannot be subscribed to via `kit.events`.
>
> To fetch on-chain contract events (after the wallet is connected):
>
> ```kotlin
> val session = kit.walletOperations.connectWallet() ?: error("not connected")
> val response = sorobanServer.getEvents(
>     GetEventsRequest(
>         startLedger = fromLedger,
>         filters = listOf(
>             GetEventsRequest.EventFilter(
>                 type = GetEventsRequest.EventFilterType.CONTRACT,
>                 contractIds = listOf(session.contractId)
>             )
>         )
>     )
> )
> ```
>
> Inspect `response.events`; each event's `topic` and `value` are base64-XDR-encoded `SCVal` entries that can be parsed with the SDK's XDR utilities.

### SmartAccountEvent

Events emitted by the Smart Account Kit during wallet operations.

```kotlin
sealed class SmartAccountEvent {
    data class WalletConnected(
        val contractId: String,
        val credentialId: String
    ) : SmartAccountEvent()

    data class WalletDisconnected(
        val contractId: String
    ) : SmartAccountEvent()

    data class HeadlessConnected(
        val contractId: String
    ) : SmartAccountEvent()

    data class CredentialCreated(
        val credential: StoredCredential
    ) : SmartAccountEvent()

    data class CredentialDeleted(
        val credentialId: String
    ) : SmartAccountEvent()

    data class SessionExpired(
        val contractId: String,
        val credentialId: String
    ) : SmartAccountEvent()

    data class TransactionSigned(
        val contractId: String,
        val credentialId: String?
    ) : SmartAccountEvent()

    data class TransactionSubmitted(
        val hash: String,
        val success: Boolean
    ) : SmartAccountEvent()
}
```

The kit emits `WalletConnected` each time it connects to a wallet with a passkey credential. Wallet creation emits it only with `autoSubmit = true`, in the order that [createWallet](#createwallet) describes.

### SmartAccountEventEmitter

Accessed via `kit.events`. Manages event subscriptions with thread-safe listener management and error isolation (one failing listener does not affect others).

#### on

```kotlin
inline fun <reified T : SmartAccountEvent> on(listener: (T) -> Unit): () -> Unit
```

Subscribes to events of a specific type. Returns an unsubscribe function.

Note: Uses Kotlin reified generics — not callable from Java or Swift. Use `addListener` for cross-language compatibility.

```kotlin
val unsubscribe = kit.events.on<SmartAccountEvent.WalletConnected> { event ->
    println("Connected to ${event.contractId}")
}

kit.events.on<SmartAccountEvent.TransactionSubmitted> { event ->
    println("Transaction ${event.hash}: ${if (event.success) "success" else "failed"}")
}

// Later: unsubscribe()
```

---

#### once

```kotlin
inline fun <reified T : SmartAccountEvent> once(listener: (T) -> Unit): () -> Unit
```

Subscribes to a single occurrence of an event. The listener is automatically unsubscribed after the first matching event. Returns an unsubscribe function that can cancel the subscription before the event fires.

```kotlin
kit.events.once<SmartAccountEvent.TransactionSubmitted> { event ->
    println("First transaction: ${event.hash}")
}
```

---

#### addListener

```kotlin
fun addListener(listener: SmartAccountEventListener): () -> Unit
```

Subscribes a listener that receives all event types. The listener must dispatch internally using `when` (Kotlin) or `instanceof` (Java) / pattern matching (Swift). Returns an unsubscribe function.

This is the cross-language alternative to `on<T>` — callable from Java and Swift.

```kotlin
val unsubscribe = kit.events.addListener { event ->
    when (event) {
        is SmartAccountEvent.WalletConnected ->
            println("Connected to ${event.contractId}")
        is SmartAccountEvent.TransactionSubmitted ->
            println("Transaction ${event.hash}: success=${event.success}")
        else -> {}
    }
}
// Later: unsubscribe()
```

---

#### removeAllListeners

```kotlin
fun removeAllListeners(eventType: String? = null)
```

Removes all listeners for a specific event type, or all listeners if no type is specified. Global listeners registered via `addListener` are only removed by the no-argument form.

```kotlin
// Remove all WalletConnected listeners
kit.events.removeAllListeners("WalletConnected")

// Remove all listeners for all event types
kit.events.removeAllListeners()
```

---

#### listenerCount

```kotlin
fun listenerCount(eventType: String): Int
```

Returns the number of listeners for a specific event type. Includes both type-specific listeners (via `on`) and global listeners (via `addListener`).

---

#### setErrorHandler

```kotlin
fun setErrorHandler(handler: ((event: SmartAccountEvent, error: Throwable) -> Unit)?)
```

Sets an error handler for listener failures. When a listener throws, the error is caught (other listeners still execute) and passed to this handler. Pass `null` to disable.

```kotlin
kit.events.setErrorHandler { event, error ->
    println("Listener error on $event: ${error.message}")
}
```

---

### SmartAccountEventListener

```kotlin
fun interface SmartAccountEventListener {
    fun onEvent(event: SmartAccountEvent)
}
```

Functional interface for event listeners. Used by `addListener` for cross-language compatibility (Java, Swift).

---

## Errors

Smart Account exceptions extend `SmartAccountException` and include an error code and message. `CancellationException` is outside this hierarchy.

Public suspend calls on the kit, its managers, indexer and relayer throw `CancellationException` when the app cancels their coroutine. Work already started may complete, and submitted transactions stay submitted.

Methods that show a passkey prompt propagate provider `WebAuthnException` types unchanged, including `WebAuthnException.Cancelled` (4004) when the user dismisses the prompt.

### SmartAccountException

Base exception class with code and message.

```kotlin
sealed class SmartAccountException(
    val code: SmartAccountErrorCode,
    override val message: String,
    override val cause: Throwable? = null
) : Exception(message, cause)
```

### SmartAccountErrorCode

> **Two independent namespaces share the 3xxx range.** `SmartAccountErrorCode` is the **SDK** error enum, surfaced via `SmartAccountException.code` when the kit raises a credential/wallet/WebAuthn/etc. error locally. A separate set of error codes — also in the 3xxx range — is defined by the **on-chain** OpenZeppelin smart-account contract and surfaced in transaction simulation/result XDR (typically wrapped in `TransactionException.SimulationFailed`). The two overlap but do not collide at runtime because they arrive through different channels:
>
> | Numeric code | SDK meaning (`SmartAccountErrorCode`) | On-chain meaning (OZ contract) |
> |---|---|---|
> | 3002 | `CREDENTIAL_ALREADY_EXISTS` | `UnvalidatedContext` |
> | 3003 | `CREDENTIAL_INVALID` | `ExternalVerificationFailed` |
>
> When inspecting an error code, first check the exception type to determine which namespace it belongs to. For a contract error, the SDK surfaces the raw `Error(Contract, #NNNN)` message inside the exception; extract the numeric code and pass it to [`ContractErrorCodes.decode`](#contracterrorcodes) to resolve it to its defining contract and variant name (or match it against a constant). The full on-chain enum is defined by the smart-account contract source (see [`SmartAccountError`, `WebAuthnError`, and policy error enums in `OpenZeppelin/stellar-contracts`](https://github.com/OpenZeppelin/stellar-contracts)).

```kotlin
enum class SmartAccountErrorCode(val code: Int) {
    // 1xxx: Configuration
    INVALID_CONFIG(1001),
    MISSING_CONFIG(1002),

    // 2xxx: Wallet state
    WALLET_NOT_CONNECTED(2001),
    WALLET_ALREADY_EXISTS(2002),
    WALLET_NOT_FOUND(2003),
    WALLET_HEADLESS_CONNECTION(2004),
    WALLET_CODE_NOT_ACCEPTED(2005),
    WALLET_PROVENANCE_UNVERIFIED(2006),
    WALLET_OWNERSHIP_UNVERIFIED(2007),
    WALLET_INDEXER_BEHIND(2008),

    // 3xxx: Credential
    CREDENTIAL_NOT_FOUND(3001),
    CREDENTIAL_ALREADY_EXISTS(3002),
    CREDENTIAL_INVALID(3003),
    CREDENTIAL_DEPLOYMENT_FAILED(3004),

    // 4xxx: WebAuthn
    WEBAUTHN_REGISTRATION_FAILED(4001),
    WEBAUTHN_AUTHENTICATION_FAILED(4002),
    WEBAUTHN_NOT_SUPPORTED(4003),
    WEBAUTHN_CANCELLED(4004),

    // 5xxx: Transaction
    TRANSACTION_SIMULATION_FAILED(5001),
    TRANSACTION_SIGNING_FAILED(5002),
    TRANSACTION_SUBMISSION_FAILED(5003),
    TRANSACTION_TIMEOUT(5004),

    // 6xxx: Signer
    SIGNER_NOT_FOUND(6001),
    SIGNER_INVALID(6002),

    // 7xxx: Validation
    INVALID_ADDRESS(7001),
    INVALID_AMOUNT(7002),
    INVALID_INPUT(7003),

    // 8xxx: Storage
    STORAGE_READ_FAILED(8001),
    STORAGE_WRITE_FAILED(8002),

    // 9xxx: Session
    SESSION_EXPIRED(9001),
    SESSION_INVALID(9002),

    // 10xxx: Indexer
    INDEXER_REQUEST_FAILED(10001),
    INDEXER_TIMEOUT(10002)
}
```

---

### ConfigurationException

```kotlin
sealed class ConfigurationException : SmartAccountException {
    class InvalidConfig(message: String, cause: Throwable? = null)
    class MissingConfig(message: String, cause: Throwable? = null)
}
```

**Error Codes**: 1001 (INVALID_CONFIG), 1002 (MISSING_CONFIG)

---

### WalletException

```kotlin
sealed class WalletException : SmartAccountException {
    class NotConnected(message: String = "Wallet is not connected", cause: Throwable? = null)
    class NotFound(message: String, cause: Throwable? = null)
    class AlreadyExists(message: String, cause: Throwable? = null)
    class HeadlessConnection(message: String, cause: Throwable? = null)
    class CodeNotAccepted(
        message: String,
        val contractId: String?,
        val actualWasmHash: String?,
        acceptedWasmHashes: List<String>,
        cause: Throwable? = null
    ) {
        val acceptedWasmHashes: List<String>
        constructor(message: String, cause: Throwable? = null)
    }
    class ProvenanceUnverified(
        message: String,
        val contractId: String?,
        val reason: WalletProvenanceReason?,
        cause: Throwable? = null
    ) {
        constructor(message: String, cause: Throwable? = null)
    }
    class OwnershipUnverified(
        message: String,
        val contractId: String?,
        val credentialId: String?,
        cause: Throwable? = null
    ) {
        constructor(message: String, cause: Throwable? = null)
    }
    class IndexerBehind(
        message: String,
        val contractId: String?,
        val indexedThroughLedger: Long?,
        val latestLedger: Long?,
        cause: Throwable? = null
    ) {
        constructor(message: String, cause: Throwable? = null)
    }
}
```

`HeadlessConnection` is thrown by the single-passkey signing paths when the kit is connected headlessly via `walletOperations.connectToContract()` (no passkey credential). A headless kit must operate through the multi-signer / external-signer pipeline with a non-empty `selectedSigners`.

`CodeNotAccepted` means that a smart account runs code that is not in `acceptedWasmHashes`, or no WASM code. A connect to an existing wallet throws it, and so does every signing operation with an authorization entry of the smart account. Wallet creation and pending deployment throw it with `autoSubmit` and `autoFund`. See [Code Identity](README.md#code-identity). Its properties:
- `contractId`: the refused smart account
- `actualWasmHash`: the WASM hash the account runs, in lowercase hex; `null` when it runs no WASM code
- `acceptedWasmHashes`: the accepted hashes the check applied, in lowercase

The message is `Smart account <contractId> runs code <actualWasmHash> that is not in acceptedWasmHashes. If the account was upgraded on purpose, add this hash to acceptedWasmHashes.`, or `Smart account <contractId> runs no WASM code, so it cannot match acceptedWasmHashes.` An instance made by `SmartAccountException.wrapError` carries no contract ID, no hash, and an empty list.

A refused connect removes the stored session when it names the refused contract. It disconnects the kit and emits `SmartAccountEvent.WalletDisconnected` only when the kit is connected to that contract; a connection to another wallet and its session stay. A storage failure during this cleanup does not replace the error.

`ProvenanceUnverified` means that a passkey connect could not verify the wallet's creation. `reason` names why, and `reason.isPermanent` tells whether checking again can succeed. `OwnershipUnverified` means that a passkey connect, or adding or confirming a passkey, could not verify that the passkey controls the wallet. `IndexerBehind` means that the indexer does not list the wallet yet and has not indexed up to the latest ledger; retry later.

**Error Codes**: 2001 (NOT_CONNECTED), 2002 (ALREADY_EXISTS), 2003 (NOT_FOUND), 2004 (HEADLESS_CONNECTION), 2005 (CODE_NOT_ACCEPTED), 2006 (PROVENANCE_UNVERIFIED), 2007 (OWNERSHIP_UNVERIFIED), 2008 (INDEXER_BEHIND)

---

### CredentialException

```kotlin
sealed class CredentialException : SmartAccountException {
    class NotFound(message: String, cause: Throwable? = null)
    class AlreadyExists(message: String, cause: Throwable? = null)
    class Invalid(message: String, cause: Throwable? = null)
    class DeploymentFailed(message: String, cause: Throwable? = null)
}
```

**Error Codes**: 3001-3004

---

### WebAuthnException

```kotlin
sealed class WebAuthnException : SmartAccountException {
    class RegistrationFailed(message: String, cause: Throwable? = null)
    class AuthenticationFailed(message: String, cause: Throwable? = null)
    class NotSupported(message: String = "WebAuthn is not supported on this platform", cause: Throwable? = null)
    class Cancelled(message: String = "User cancelled WebAuthn operation", cause: Throwable? = null)
}
```

**Error Codes**: 4001-4004

---

### TransactionException

```kotlin
sealed class TransactionException : SmartAccountException {
    class SimulationFailed(message: String, diagnosticEventsXdr: List<String>, reportedContractError: ReportedContractError?, cause: Throwable? = null) : SimulationFailureDetails
    class SigningFailed(message: String, cause: Throwable? = null)
    class SubmissionFailed(message: String, cause: Throwable? = null)
    class Timeout(message: String = "Transaction timed out", cause: Throwable? = null)
}
```

**Error Codes**: 5001-5004

---

### SignerException

```kotlin
sealed class SignerException : SmartAccountException {
    class NotFound(message: String, cause: Throwable? = null)
    class Invalid(message: String, cause: Throwable? = null)
}
```

**Error Codes**: 6001-6002

---

### ValidationException

```kotlin
sealed class ValidationException : SmartAccountException {
    class InvalidAddress(message: String, cause: Throwable? = null)
    class InvalidAmount(message: String, cause: Throwable? = null)
    class InvalidInput(message: String, cause: Throwable? = null)
}
```

**Error Codes**: 7001 (INVALID_ADDRESS), 7002 (INVALID_AMOUNT), 7003 (INVALID_INPUT)

---

### StorageException

```kotlin
sealed class StorageException : SmartAccountException {
    class ReadFailed(message: String, cause: Throwable? = null)
    class WriteFailed(message: String, cause: Throwable? = null)
}
```

**Error Codes**: 8001-8002

---

### SessionException

```kotlin
sealed class SessionException : SmartAccountException {
    class Expired(message: String = "Session has expired", cause: Throwable? = null)
    class Invalid(message: String, cause: Throwable? = null)
}
```

**Error Codes**: 9001-9002

---

### IndexerException

```kotlin
sealed class IndexerException : SmartAccountException {
    class RequestFailed(message: String, cause: Throwable? = null)
    class Timeout(message: String, cause: Throwable? = null)
}
```

**Error Codes**: 10001-10002

---

### ContractErrorCodes

Defined in `smartaccount/core/SmartAccountErrors.kt`. Named constants for the smart-account contract's own error enum (the codes a caller is most likely to branch on), plus `decode(code)`, which resolves any known code of the smart account, WebAuthn, or a policy contract into the contract and variant name that defined it. A failed transaction can surface the raw `Error(Contract, #NNNN)` message inside the exception (typically `TransactionException.SimulationFailed`); extract the code and pass it to `decode`, or match it against a constant. Alternatively, pass a thrown `TransactionException`'s message directly to `decodeFromMessage`, which extracts and decodes the first known marker in one step. `decodeFromSimulationFailure` decodes the `reportedContractError` that a `SimulationFailed` carries. Error code range: 3xxx.

`decode` returns an `OZContractError` (`code`, `contract`, `name`) or `null` for an unknown code. It covers the full on-chain surface: `SmartAccountError` (3000-3018; 3001 unused), `WebAuthnError` (3110-3119), and the policy enums `SimpleThresholdError` (3200-3203), `WeightedThresholdError` (3210-3214), and `SpendingLimitError` (3220-3227). Variant names repeat across the policy enums, so `contract` disambiguates; `code` is globally unique. Several 3xxx values also exist in the SDK-side [`SmartAccountErrorCode`](#smartaccounterrorcode) enum with different meanings; the exception type they arrive through tells the two apart.

```kotlin
data class OZContractError(val code: Int, val contract: String, val name: String)

object ContractErrorCodes {
    // Smart account contract (SmartAccountError, 3000-3018; 3001 unused)
    const val CONTEXT_RULE_NOT_FOUND = 3000
    const val UNVALIDATED_CONTEXT = 3002
    const val EXTERNAL_VERIFICATION_FAILED = 3003
    const val NO_SIGNERS_AND_POLICIES = 3004
    const val PAST_VALID_UNTIL = 3005
    const val SIGNER_NOT_FOUND = 3006
    const val DUPLICATE_SIGNER = 3007
    const val POLICY_NOT_FOUND = 3008
    const val DUPLICATE_POLICY = 3009
    const val TOO_MANY_SIGNERS = 3010
    const val TOO_MANY_POLICIES = 3011
    const val MATH_OVERFLOW = 3012
    const val KEY_DATA_TOO_LARGE = 3013
    const val CONTEXT_RULE_IDS_LENGTH_MISMATCH = 3014
    const val NAME_TOO_LONG = 3015
    const val UNAUTHORIZED_SIGNER = 3016
    const val DELEGATED_SIGNER_IS_CONTEXT_CONTRACT = 3017
    const val SELF_DELEGATED_SIGNER = 3018

    /** Resolves any known contract error code into its contract and variant, or null. */
    fun decode(code: Int): OZContractError?

    /** Extracts and decodes the first known Error(Contract, #NNNN) marker from an error message, or null. */
    fun decodeFromMessage(message: String?): OZContractError?

    /** Decodes the reported contract error of a failed simulation, or null. */
    fun decodeFromSimulationFailure(failure: SimulationFailureDetails): OZContractError?
}
```

---

## Types

### SelectedSigner

Sealed class that specifies which signers should participate in a multi-signature operation. The caller lists every signer explicitly — there is no implicit connected passkey. Three signer kinds are supported and may be mixed in a single list.

```kotlin
sealed class SelectedSigner {
    /**
     * Passkey (WebAuthn) signer. Each instance triggers one OS authentication prompt.
     * keyData is required: without it the call throws ValidationException.InvalidInput before any request.
     */
    data class Passkey(
        val credentialId: String? = null,
        val credentialIdBytes: ByteArray? = null,
        val keyData: ByteArray? = null,
        val transports: List<String>? = null
    ) : SelectedSigner()

    /** Delegated wallet signer identified by its Stellar G-address. */
    data class Wallet(val address: String) : SelectedSigner()

    /**
     * Ed25519 external signer identified by the verifier contract address and 32-byte public key.
     *
     * This case is a pure identifier — it carries no signing material. A signing source
     * must be registered on [OZSmartAccountKit.externalSigners] before including this
     * selector in a multi-signer operation: register an in-memory key at runtime via
     * [OZExternalSignerManager.addEd25519FromRawKey], or supply an
     * [OZExternalEd25519SignerAdapter] via [OZSmartAccountConfig.externalEd25519Adapter]
     * at kit construction.
     */
    data class Ed25519(
        val verifierAddress: String,
        val publicKey: ByteArray
    ) : SelectedSigner()
}
```

**`Passkey` fields**:
- `credentialId`: Base64URL-encoded credential ID for display/logging.
- `credentialIdBytes`: Raw credential ID bytes for the WebAuthn allowCredentials constraint.
- `keyData`: Full key data (secp256r1 public key + credentialId bytes). Required whenever the `Passkey` selector is used in any multi-signer operation. Populated from the signer data obtained during context rule discovery.
- `transports`: Optional transport hints (e.g., `"internal"`, `"hybrid"`). Enables cross-device authentication flows.

**`Ed25519` fields**:
- `verifierAddress`: C-strkey of the Ed25519 verifier contract that is stored as part of the on-chain `External(verifierAddress, publicKey)` signer entry.
- `publicKey`: 32-byte Ed25519 public key identifying the signer slot on the smart account.

**Equality**: `SelectedSigner.Passkey` and `SelectedSigner.Ed25519` override `equals` and `hashCode` using content-based comparison for their byte-array fields, so instances with identical contents are equal regardless of object identity.

See also: [OZExternalSignerManager](#ozexternalsignermanager) for registering Ed25519 signing sources.

---

### SmartAccountSigner

Sealed class hierarchy for transaction signers.

```kotlin
sealed class SmartAccountSigner {
    abstract fun toScVal(): SCValXdr
    abstract val uniqueKey: String
}

data class DelegatedSigner(val address: String) : SmartAccountSigner()

data class ExternalSigner(
    val verifierAddress: String,
    val keyData: ByteArray
) : SmartAccountSigner() {
    companion object {
        fun webAuthn(
            verifierAddress: String,
            publicKey: ByteArray,
            credentialId: ByteArray
        ): ExternalSigner

        fun ed25519(
            verifierAddress: String,
            publicKey: ByteArray
        ): ExternalSigner
    }
}
```

---

### StorageAdapter

Interface for credential persistence. Configured via the `storage` field on `OZSmartAccountConfig` (defaults to `InMemoryStorageAdapter()`).

```kotlin
interface StorageAdapter {
    suspend fun save(credential: StoredCredential)
    suspend fun get(credentialId: String): StoredCredential?
    suspend fun getAll(): List<StoredCredential>
    suspend fun getByContract(contractId: String): List<StoredCredential>
    suspend fun update(credentialId: String, updates: StoredCredentialUpdate)
    suspend fun delete(credentialId: String)
    suspend fun clear()
    suspend fun saveSession(session: StoredSession)
    suspend fun getSession(): StoredSession?
    suspend fun clearSession()
}

class InMemoryStorageAdapter : StorageAdapter
```

---

### WebAuthnProvider

Interface for platform-specific WebAuthn operations.

```kotlin
interface WebAuthnProvider {
    suspend fun register(
        challenge: ByteArray,
        userId: ByteArray,
        userName: String
    ): WebAuthnRegistrationResult

    suspend fun authenticate(
        challenge: ByteArray,
        allowCredentials: List<AllowCredential>? = null
    ): WebAuthnAuthenticationResult
}

data class WebAuthnRegistrationResult(
    val credentialId: ByteArray,
    val publicKey: ByteArray,
    val attestationObject: ByteArray,
    val transports: List<String>? = null,
    val deviceType: String? = null,
    val backedUp: Boolean? = null
)

data class WebAuthnAuthenticationResult(
    val credentialId: ByteArray,
    val authenticatorData: ByteArray,
    val clientDataJSON: ByteArray,
    val signature: ByteArray
)
```

**`authenticate` parameters**:
- `challenge`: The challenge bytes to sign (authorization payload hash, 32 bytes).
- `allowCredentials`: Optional list of `AllowCredential` descriptors. Constrains which passkeys the authenticator offers and indicates how the client can reach the authenticator. When null, discoverable credential selection is used. Including transport hints (e.g., `"hybrid"`) enables cross-device authentication flows such as QR code scanning.

---

### AllowCredential

A credential descriptor pairing a credential ID with optional transport hints. Used in `WebAuthnProvider.authenticate()` to constrain which passkeys the authenticator offers and to indicate how the client can reach the authenticator.

```kotlin
data class AllowCredential(
    val id: ByteArray,
    val transports: List<String>? = null
) {
    companion object {
        fun fromId(id: ByteArray): AllowCredential
        fun fromIds(ids: List<ByteArray>): List<AllowCredential>
    }
}
```

**Properties**:
- `id`: The raw credential ID bytes.
- `transports`: Optional list of transport hints. Recognized values include `"internal"`, `"hybrid"`, `"usb"`, `"ble"`, and `"nfc"`. When null, the authenticator uses its default transport selection. Unknown transport strings are passed through without validation.

**Equality**: `equals()` and `hashCode()` use `contentEquals` / `contentHashCode` for the `id` byte array, ensuring correct comparison and collection behavior.

**Factory methods**:
- `AllowCredential.fromId(id)`: Creates an `AllowCredential` from a raw credential ID with no transport hints.
- `AllowCredential.fromIds(ids)`: Creates a list of `AllowCredential` from raw credential IDs with no transport hints.

---

### ExternalWalletAdapter

Interface for integrating external wallets (Freighter, LOBSTR, etc). Configured via the `externalWallet` field on `OZSmartAccountConfig` (defaults to `null`).

```kotlin
interface ExternalWalletAdapter {
    suspend fun connect(): ConnectedWallet?
    suspend fun disconnect()
    suspend fun disconnectByAddress(address: String) { }  // default no-op
    fun canSignFor(address: String): Boolean
    fun getWalletForAddress(address: String): ConnectedWallet?
    fun getConnectedWallets(): List<ConnectedWallet>
    suspend fun signAuthEntry(
        preimageXdr: String,
        options: SignAuthEntryOptions? = null
    ): SignAuthEntryResult
}

data class SignAuthEntryOptions(
    val networkPassphrase: String? = null,
    val address: String? = null
)
```

---

### OZDeployerSigner

Signs the deployer's authorization entry of a wallet creation for a deployer account whose secret key the app does not hold. Set it as `OZSmartAccountConfig.deployerSigner`. See [Deployer key on your backend](onboarding.md#deployer-key-on-your-backend) for an implementation and the check your backend runs before it signs.

```kotlin
interface OZDeployerSigner {
    val address: String
    suspend fun signAuthEntry(preimageXdr: String, options: SignAuthEntryOptions): SignAuthEntryResult
}
```

- `address`: The deployer account (`G...`)
- `signAuthEntry`: Receives the base64 `HashIDPreimage` XDR of the deployer's authorization entry and options with the network passphrase and `address`. Returns `signedAuthEntry`, the base64 64-byte Ed25519 signature over the SHA-256 hash of the preimage bytes, and `signerAddress`, null or `address`

The kit throws `TransactionException.SigningFailed` when the call throws, when `signedAuthEntry` is not base64 or not 64 bytes, when `signerAddress` names another account, or when the signature does not verify against `address`.

---

### SmartAccountSignature

Sealed base class for all signature variants attached to a smart-account auth payload. Concrete subtypes: [WebAuthnSignature](#webauthnsignature), [Ed25519Signature](#ed25519signature), [PolicySignature](#policysignature).

```kotlin
sealed class SmartAccountSignature {
    abstract fun toScVal(): SCValXdr
    abstract fun toAuthPayloadBytes(): ByteArray
}
```

`toScVal()` returns the variant-specific Soroban value as it appears in the on-wire signature slot. `toAuthPayloadBytes()` returns the byte sequence that is inserted into the signer-payload Map under the signer's key — Map-shaped variants XDR-encode their `toScVal()`; the `Ed25519Signature` variant returns the raw 64-byte signature directly because the Ed25519 verifier contract expects `BytesN<64>` without an XDR envelope.

---

### WebAuthnSignature

```kotlin
data class WebAuthnSignature(
    val authenticatorData: ByteArray,
    val clientData: ByteArray,
    val signature: ByteArray
) : SmartAccountSignature()
```

Represents a WebAuthn signature with authenticator and client data. `toScVal()` returns an `SCValXdr.Map` with three keys in alphabetical order: `authenticator_data`, `client_data`, `signature`. The 64-byte `signature` field is the compact ECDSA signature with normalized S value.

---

### Ed25519Signature

```kotlin
data class Ed25519Signature(
    val publicKey: ByteArray,
    val signature: ByteArray
) : SmartAccountSignature()
```

Represents an Ed25519 signature produced by an Ed25519 external signer (see [SelectedSigner.Ed25519](#selectedsigner) and [OZExternalEd25519SignerAdapter](#ozexternaled25519signeradapter)).

- `publicKey` (32 bytes) is used for local verification before submission and for content-equality. It is NOT transmitted on the wire — the Ed25519 verifier contract reads the public key from the smart account's `External(verifier, key_data)` storage.
- `signature` (64 bytes) is the raw Ed25519 signature.
- `toScVal()` returns `SCValXdr.Bytes` containing the raw 64-byte signature. Not a Map.
- `toAuthPayloadBytes()` returns the raw 64-byte signature directly with no XDR envelope.

---

### PolicySignature

```kotlin
object PolicySignature : SmartAccountSignature()
```

Singleton signaling policy-based authorization. Used when a context rule is satisfied by policy evaluation (e.g. threshold, weighted threshold, spending limit) rather than by an explicit signer signature. `toScVal()` returns an empty `SCValXdr.Map`.

Obtain the canonical instance via `PolicySignature` (no constructor).

---

### PolicyInstallParams

Sealed class for policy installation parameters passed to `addContextRule` and `addPolicy`.

```kotlin
sealed class PolicyInstallParams {
    abstract fun toScVal(): SCValXdr

    data class SimpleThreshold(
        val threshold: UInt
    ) : PolicyInstallParams()

    data class WeightedThreshold(
        val signerWeights: Map<SmartAccountSigner, UInt>,
        val threshold: UInt
    ) : PolicyInstallParams()

    data class SpendingLimit(
        val spendingLimit: BigInteger,
        val periodLedgers: UInt
    ) : PolicyInstallParams()
}
```

`toScVal()` encodes the variant as the SCVal map expected by the policy contract's install entry point — usable directly as the `installParams` of the `SCValXdr`-based `addPolicy` or as a value in `addContextRule`'s policies map.

| Variant | Description |
|---------|-------------|
| `SimpleThreshold` | Requires at least M-of-N signers. All signers have equal weight. `threshold` must be > 0. |
| `WeightedThreshold` | Each signer has a configurable weight. Sum of approving weights must meet the threshold. |
| `SpendingLimit` | Limits spending per ledger period. `spendingLimit` is in the token's base units (as `BigInteger`), `periodLedgers` is the number of ledgers in the period. |

The `addSpendingLimit(...)` convenience method accepts the amount as a decimal `String` and converts it to base units internally using its `decimals` parameter (default 7); when constructing `PolicyInstallParams.SpendingLimit` directly for `addPolicy(...)`, provide base units as a `BigInteger` (see `OZTransactionOperations.amountToBaseUnits`).

---

### StoredCredential

WebAuthn credential with deployment and usage metadata. Returned by credential operations and the `CredentialCreated` event.

```kotlin
data class StoredCredential(
    val credentialId: String,
    val publicKey: ByteArray,
    val contractId: String? = null,
    val deploymentStatus: CredentialDeploymentStatus = CredentialDeploymentStatus.PENDING,
    val deploymentError: String? = null,
    val createdAt: Long = currentTimeMillis(),
    val lastUsedAt: Long? = null,
    val nickname: String? = null,
    val isPrimary: Boolean = false,
    val transports: List<String>? = null,
    val deviceType: String? = null,
    val backedUp: Boolean? = null,
    val deploymentTransactionHash: String? = null,
    val contextRuleId: UInt? = null,
    val birthWasmHash: String? = null
)
```

| Property | Type | Description |
|----------|------|-------------|
| `credentialId` | `String` | Base64URL-encoded WebAuthn credential ID |
| `publicKey` | `ByteArray` | Uncompressed secp256r1 public key (65 bytes, 0x04 prefix) |
| `contractId` | `String?` | Smart account contract address (C-address) |
| `deploymentStatus` | `CredentialDeploymentStatus` | Current deployment status |
| `deploymentError` | `String?` | Error message of the last deployment or passkey addition that failed or was not confirmed, or the reason for `OCCUPIED` |
| `createdAt` | `Long` | Creation timestamp (milliseconds) |
| `lastUsedAt` | `Long?` | Last signing timestamp (milliseconds) |
| `nickname` | `String?` | User-friendly name (e.g., "MacBook Pro Touch ID") |
| `isPrimary` | `Boolean` | Whether this is the default signing credential |
| `transports` | `List<String>?` | Authenticator transport hints ("usb", "nfc", "ble", "internal") |
| `deviceType` | `String?` | "singleDevice" (hardware key) or "multiDevice" (synced passkey) |
| `backedUp` | `Boolean?` | Whether the credential is synced to a cloud provider |
| `deploymentTransactionHash` | `String?` | Transaction hash of the last wallet creation or passkey addition, stored as soon as it is known |
| `contextRuleId` | `UInt?` | Context rule that holds the passkey's signer, for a passkey added to or confirmed on an existing wallet; `null` for the passkey that created the wallet |
| `birthWasmHash` | `String?` | WASM hash, in lowercase hex, the wallet was created with; set once this device verified the wallet |

---

### CredentialDeploymentStatus

```kotlin
enum class CredentialDeploymentStatus {
    PENDING,
    FAILED,
    DEPLOYED,
    OCCUPIED
}
```

| Value | Description |
|-------|-------------|
| `PENDING` | Stored with a new credential, and after a deployment or passkey addition that the network may still complete (see [createWallet](#createwallet)) |
| `FAILED` | Stored when a deployment failed while no contract exists at the credential's address, or when a passkey addition failed |
| `DEPLOYED` | This device verified the credential's wallet; the record holds `birthWasmHash` |
| `OCCUPIED` | The credential's address holds a wallet created with a build, deployer, constructor signer, or policy map the configuration does not accept; a sync with a corrected configuration verifies the address again |

Records stay in storage with every status; see [connectWallet](#connectwallet).

---

### StoredSession

Persisted session record linking a credential to its deployed contract. Written on connect and cleared by `disconnect()`.

```kotlin
data class StoredSession(
    val credentialId: String,
    val contractId: String,
    val connectedAt: Long,
    val expiresAt: Long
) {
    val isExpired: Boolean
}
```

| Property | Type | Description |
|----------|------|-------------|
| `credentialId` | `String` | Base64URL-encoded credential ID of the connected wallet |
| `contractId` | `String` | Smart account contract address (C-address) |
| `connectedAt` | `Long` | Connection timestamp (milliseconds) |
| `expiresAt` | `Long` | Expiry timestamp (milliseconds) |
| `isExpired` | `Boolean` | Computed; true once the current time has passed `expiresAt` |

---

### StoredCredentialUpdate

Partial-update descriptor for an existing `StoredCredential`. Every field is nullable; a null field means "leave unchanged".

```kotlin
data class StoredCredentialUpdate(
    val deploymentStatus: CredentialDeploymentStatus? = null,
    val deploymentError: String? = null,
    val contractId: String? = null,
    val lastUsedAt: Long? = null,
    val nickname: String? = null,
    val isPrimary: Boolean? = null,
    val transports: List<String>? = null,
    val deviceType: String? = null,
    val backedUp: Boolean? = null,
    val deploymentTransactionHash: String? = null
)
```

---

### ConnectedWallet

Returned by `ExternalWalletAdapter.connect()` and `getConnectedWallets()`.

```kotlin
data class ConnectedWallet(
    val address: String,
    val walletId: String,
    val walletName: String
)
```

| Property | Type | Description |
|----------|------|-------------|
| `address` | `String` | Stellar G-address of the connected wallet |
| `walletId` | `String` | Wallet identifier (e.g., "freighter", "lobstr") |
| `walletName` | `String` | Human-readable display name (e.g., "Freighter", "LOBSTR") |

---

### SignAuthEntryResult

Returned by `ExternalWalletAdapter.signAuthEntry()` and `OZDeployerSigner.signAuthEntry()`.

```kotlin
data class SignAuthEntryResult(
    val signedAuthEntry: String,
    val signerAddress: String? = null
)
```

| Property | Type | Description |
|----------|------|-------------|
| `signedAuthEntry` | `String` | Base64-encoded raw Ed25519 signature (64 bytes) |
| `signerAddress` | `String?` | G-address that produced the signature (null if wallet does not report it) |

---

### ResolveContextRuleIds

```kotlin
typealias ResolveContextRuleIds = suspend (
    entry: SorobanAuthorizationEntryXdr,
    index: Int
) -> List<UInt>
```

Callback that resolves context rule IDs for a given authorization entry during transaction signing. Called once for each entry that matches the connected smart account. The `entry` is the authorization entry being signed, and `index` is its position in the authorization list. Return the list of context rule IDs the contract should evaluate for that entry.

`transfer`, `contractCall`, `adminContractCall`, `executeAndSubmit`, `submit`, and the multi-signer methods take the callback as the optional `resolveContextRuleIds` parameter, default `null`. The submitting methods of the signer, policy, and context rule managers take it too. Provide a callback when automatic resolution cannot choose one rule or to bypass auto-resolution.

Without a callback, the SDK resolves one rule for each invocation context of the entry. The contexts are listed root first, then depth-first through the sub-invocations. A context that occurs twice is listed twice. A callback returns one ID per context in this order. The signers that sign are the connected passkey, or the `selectedSigners` of a multi-signer call.

- The SDK leaves out every rule whose `validUntil` lies before the latest ledger. `listContextRules` still returns such rules, and a call that names one through the callback fails in the contract with 3002 `UnvalidatedContext`.
- When exactly one rule for the context remains, the SDK uses it, whatever its signers.
- With several rules for the context, three steps compare the rules with the signers that sign. First, a rule whose signers are exactly those signers. Second, a rule without policies whose signers are all among those signers. In these two steps, a rule for the specific context (a contract call or a contract creation) is preferred over a Default rule. The first of these two steps that leaves exactly one rule decides. Third, when the second step finds no rule and at least one signer signs, the SDK looks at the rules with policies, a Default rule included. It takes the one whose signers include every signer that signs. Its policies decide on chain whether those signers suffice.

Rule matching fails in two ways, both with `ValidationException.InvalidInput`. The message names the context in the printed form of [ContextRuleType](#contextruletype).

- Several rules remain and no step leaves exactly one. Pass the rule IDs through `resolveContextRuleIds`.

  ```text
  Invalid input for contextRuleIds: Unable to resolve a unique context rule for <context>. Pass the rule IDs through resolveContextRuleIds. Matched <n> rules: <ids>.
  ```

- No rule for the context remains. The SDK scans only rule IDs lower than `maxContextRuleScanId` of the configuration, 50 by default. For a rule at or above the bound, raise the bound or pass the rule ID through `resolveContextRuleIds`. Otherwise the callback does not help. When rules for the context were left out as expired, the message names them, as in the second line.

  ```text
  Invalid input for contextRuleIds: No context rule matches <context>. Add a rule for this context type or a Default rule.
  Invalid input for contextRuleIds: No context rule matches <context>. Add a rule for this context type or a Default rule. Automatic resolution left out the rules that expired before ledger <ledger>: <ids>.
  ```

**Usage**:

```kotlin
// Same rule for all entries
resolveContextRuleIds = { _, _ -> listOf(ruleId) }

// Different rules per entry
resolveContextRuleIds = { entry, index ->
    if (index == 0) listOf(1u) else listOf(2u)
}
```

---

### SubmissionMethod

```kotlin
enum class SubmissionMethod {
    RELAYER,
    RPC
}
```

Controls how transactions are submitted (fee-sponsored or direct).

---

## Constants

### SmartAccountConstants

Defined in `smartaccount/core/SmartAccountErrors.kt`. Contains crypto constants used across the core layer.

```kotlin
object SmartAccountConstants {
    const val ED25519_PUBLIC_KEY_SIZE = 32              // Size in bytes of an Ed25519 public key (RFC 8032)
    const val ED25519_SECRET_KEY_SIZE = 32              // Size in bytes of an Ed25519 secret key seed (RFC 8032)
    const val SECP256R1_PUBLIC_KEY_SIZE = 65            // Size in bytes of an uncompressed secp256r1 public key
    const val UNCOMPRESSED_PUBKEY_PREFIX: Byte = 0x04   // Uncompressed point prefix byte as defined in SEC 1
    const val ED25519_SIGNATURE_SIZE = 64               // Ed25519 signature length in bytes (RFC 8032)
    const val ED25519_SECRET_KEY_STRKEY_LENGTH = 56     // Length of a Stellar S-strkey secret seed
    const val ADDRESS_PREFIX_LENGTH = 8                 // Number of characters of an address used in error-message excerpts
}
```

### OZConstants

Defined in `smartaccount/oz/OZConstants.kt`. Contains OZ-specific configuration defaults and contract limits.

```kotlin
object OZConstants {
    const val DEFAULT_SESSION_EXPIRY_MS = 604_800_000L  // 7 days
    const val DEFAULT_INDEXER_TIMEOUT_MS = 10_000L   // 10 seconds
    const val DEFAULT_RELAYER_TIMEOUT_MS = 360_000L  // 6 minutes
    const val WEBAUTHN_TIMEOUT_MS = 60_000L          // 60 seconds
    const val FRIENDBOT_RESERVE_XLM = 5
    const val DEFAULT_TIMEOUT_SECONDS = 30
    const val MAX_SIGNERS = 15
    const val MAX_POLICIES = 5
    const val CLIENT_NAME_HEADER = "X-Client-Name"
    const val CLIENT_VERSION_HEADER = "X-Client-Version"
    const val CLIENT_NAME = "kmp-stellar-sdk"
}
```

---

## Platform-Specific Implementations

Each platform requires a `WebAuthnProvider` (passkey authentication) and a `StorageAdapter` (credential persistence). The SDK provides production-ready implementations for all supported platforms.

### Android

**WebAuthn**: `AndroidWebAuthnProvider` — Uses Android Credential Manager API (requires API 28+).

```kotlin
val webauthnProvider = AndroidWebAuthnProvider(
    context = applicationContext,
    rpId = "example.com",
    rpName = "My App",
    timeout = OZConstants.WEBAUTHN_TIMEOUT_MS,          // optional, default 60s
    authenticatorAttachment = null                       // optional, null = both platform and cross-platform
)
```

**Storage**: `AndroidStorageAdapter` — Uses EncryptedSharedPreferences backed by Android Keystore.

```kotlin
val storage = AndroidStorageAdapter(context = applicationContext)
```

### iOS / macOS

**WebAuthn**: `AppleWebAuthnProvider` — Uses ASAuthorization framework.

```kotlin
val webauthnProvider = AppleWebAuthnProvider(
    rpId = "example.com",
    rpName = "My App",
    timeout = OZConstants.WEBAUTHN_TIMEOUT_MS            // optional, default 60s
)
```

**Storage** (two options):

`UserDefaultsStorageAdapter` — Uses NSUserDefaults. Suitable for non-sensitive credential metadata.

```kotlin
val storage = UserDefaultsStorageAdapter(
    suiteName = "com.soneso.stellar.smartaccount"        // optional, default shown
)
```

`KeychainStorageAdapter` — Uses Apple Keychain Services. Recommended for production (encrypted, hardware-backed).

```kotlin
val storage = KeychainStorageAdapter(
    serviceName = "com.soneso.stellar.smartaccount"      // optional, default shown
)
```

### JavaScript (Browser / Node.js)

**WebAuthn**: `JsWebAuthnProvider` — Uses the Web Authentication API (`navigator.credentials`).

```kotlin
val webauthnProvider = JsWebAuthnProvider(
    rpId = "example.com",
    rpName = "My App",
    timeout = OZConstants.WEBAUTHN_TIMEOUT_MS            // optional, default 60s
)
```

**Storage** (two options):

`IndexedDBStorageAdapter` — Uses IndexedDB. Recommended for browser apps (larger storage, async).

```kotlin
val storage = IndexedDBStorageAdapter(
    dbName = "stellar_smart_account"                     // optional, default shown
)
```

`LocalStorageAdapter` — Uses `window.localStorage`. Simpler alternative for small datasets.

```kotlin
val storage = LocalStorageAdapter(
    keyPrefix = "stellar_sa_"                            // optional, default shown
)
```

### Common (All Platforms)

`InMemoryStorageAdapter` — Non-persistent, used as the default when no storage is configured. Data is lost on app restart.

---

## Error Handling Example

```kotlin
try {
    val wallet = kit.walletOperations.createWallet(
        userName = "Alice",
        autoSubmit = true
    )
    println("Created: ${wallet.contractId}")
} catch (e: WebAuthnException.Cancelled) {
    println("User cancelled authentication")
} catch (e: WebAuthnException.NotSupported) {
    println("WebAuthn not supported on this platform")
} catch (e: TransactionException.SimulationFailed) {
    println("Transaction simulation failed: ${e.message}")
} catch (e: SmartAccountException) {
    println("Error [${e.code.code}]: ${e.message}")
    e.cause?.let { println("Caused by: ${it.message}") }
}
```

---

## License

Stellar SDK Kotlin Multiplatform - Apache License 2.0
