# Smart Account Kit

The Smart Account Kit provides passkey-authenticated smart accounts on Stellar using OpenZeppelin's Soroban contracts. Users authenticate with biometrics (Face ID, fingerprint, security keys) instead of managing secret keys. The SDK handles wallet creation, contract deployment, transaction signing, signer management, and policy enforcement across all KMP targets.

> [!CAUTION]
> This SDK's smart-account support, its smart-account demo app, and the relayer proxy that the demo app uses have not received an independent third-party security audit.
> Defects can cause unauthorized transactions, loss of access, or permanent asset loss.
> The OpenZeppelin Stellar contracts behind the smart accounts have a [separate audit](https://www.openzeppelin.com/news/stellar-contracts-rc-v0.7.0-audit) with a different scope.
> The contract builds in current use come from later source revisions than that audit covers.
> Do not store or control assets you cannot afford to lose.
> Limit balances, signer permissions, policy allowances, and relayer permissions.
> Monitor your wallets and keep a recovery path, such as a backup signer.
> Keep a signer that can authorize an upgrade of the wallet contract.
> You use this software and related services at your own risk.
> It comes without warranty under the [Apache License 2.0](../../LICENSE). See also [SECURITY.md](../../SECURITY.md).

New to smart accounts? Start with the [onboarding guide](onboarding.md) for background on how smart accounts, passkeys, and the on-chain contracts work.

Code examples assume a `suspend` calling context and these imports:

```kotlin
import com.soneso.stellar.sdk.*
import com.soneso.stellar.sdk.smartaccount.core.*
import com.soneso.stellar.sdk.smartaccount.oz.*
import com.soneso.stellar.sdk.scval.Scv
```

## Overview

A smart account is a Soroban contract that replaces traditional Stellar key management with programmable authorization. Each smart account supports:

- **Passkey authentication**: Users sign transactions with WebAuthn (secp256r1) instead of Ed25519 secret keys
- **Multiple signers**: Combine passkeys, delegated Stellar accounts, and Ed25519 keys on a single account. All three signer types support full multi-signer signing through the `OZMultiSignerManager` pipeline.
- **Context rules**: Define different authorization requirements for different operation types
- **Policies**: Enforce authorization constraints such as spending limits and multi-signature thresholds, or add custom policy contracts
- **Fee sponsoring**: Submit transactions through a relayer so users never pay gas fees
- **Wallet discovery**: `connectWallet` finds a passkey's wallet at the addresses derived from the passkey. When this device has not verified the wallet yet, the kit verifies the creation transaction the indexer names. Indexer lookups list unverified candidates.
- **Session management**: Silent reconnection without re-authentication for 7 days (configurable)

The kit wraps the OpenZeppelin smart account contracts deployed on Soroban. The on-chain contract stores signers and policies; the SDK handles WebAuthn ceremonies, transaction assembly, authorization entry signing, and submission.

## Architecture

The kit is split into two layers: a protocol-agnostic `core/` layer (signer types, signature wrappers, the `WebAuthnProvider` interface, and crypto helpers usable by any Soroban `CustomAccountInterface` contract) and an OpenZeppelin-specific `oz/` layer (the kit, managers, relayer/indexer clients, and storage adapters).

```text
+-----------------------------------------------------------------------+
|                         Your Application                              |
+-----------------------------------------------------------------------+
        |
        v
+-----------------------------------------------------------------------+
|                       OZSmartAccountKit                               |
|  Entry point. Created via OZSmartAccountKit.create(config).           |
|  Provides sub-managers as properties:                                 |
|                                                                       |
|  +-----------------------+  +----------------------------+            |
|  | walletOperations      |  | transactionOperations      |            |
|  | (OZWalletOperations)  |  | (OZTransactionOperations)  |            |
|  +-----------------------+  +----------------------------+            |
|  +-----------------------+  +----------------------------+            |
|  | signerManager         |  | contextRuleManager         |            |
|  | (OZSignerManager)     |  | (OZContextRuleManager)     |            |
|  +-----------------------+  +----------------------------+            |
|  +-----------------------+  +----------------------------+            |
|  | policyManager         |  | multiSignerManager         |            |
|  | (OZPolicyManager)     |  | (OZMultiSignerManager)     |            |
|  +-----------------------+  +----------------------------+            |
|  +-----------------------+  +----------------------------+            |
|  | credentialManager     |  | events                     |            |
|  | (OZCredentialManager) |  | (SmartAccountEventEmitter) |            |
|  +-----------------------+  +----------------------------+            |
|  +--------------------------+                                         |
|  | externalSigners          |                                         |
|  | (OZExternalSignerManager)|                                         |
|  +--------------------------+                                         |
+-----------------------------------------------------------------------+
        |                    |                      |
        v                    v                      v
+------------------+  +------------------+  +-----------------------+
| WebAuthnProvider |  | StorageAdapter   |  | ExternalWalletAdapter |
| (platform impl)  |  | (platform impl)  |  | (optional)            |
+------------------+  +------------------+  +-----------------------+

        OZSmartAccountKit also uses:

+----------------+  +------------------+  +---------------------+
| SorobanServer  |  | OZRelayerClient  |  | OZIndexerClient     |
| (Soroban RPC)  |  | (fee sponsoring) |  | (credential lookup) |
+----------------+  +------------------+  +---------------------+
```

**OZSmartAccountKit** is the single entry point. It holds configuration, connection state (`isConnected`, `isHeadless`, `credentialId`, `contractId`), and exposes all operations through sub-managers. Each sub-manager receives a reference to the kit and uses its Soroban server, relayer, indexer, and storage internally.

**WebAuthnProvider** is a platform-specific interface you implement, or use the provided implementation. It triggers the OS-level biometric prompt and returns raw WebAuthn attestation/assertion data.

**StorageAdapter** persists credentials and sessions. The SDK includes an in-memory adapter for testing and platform adapters for production: `KeychainStorageAdapter` and `UserDefaultsStorageAdapter` (Apple), `AndroidStorageAdapter`, `IndexedDBStorageAdapter` and `LocalStorageAdapter` (web). See the platform guides.

**External signing** flows through one kit-owned `OZExternalSignerManager`, exposed as `kit.externalSigners` — the single front door for all external (non-passkey) signers. Supply adapters for external wallet signers (e.g. Freighter or WalletConnect) and for raw Ed25519 signers (e.g. an HSM or remote signing service) via configuration, or register in-memory keypairs at runtime. See the [demo app](../../smart-account-demo) for examples.

## Quick Start

This example creates a smart account, connects to it, and sends a token transfer. All class names, method names, and parameters shown here are from the actual SDK.

```kotlin
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.smartaccount.oz.*
import com.soneso.stellar.sdk.smartaccount.core.*

suspend fun runQuickStart(webauthnProvider: WebAuthnProvider, storage: StorageAdapter) {
    // Step 1: Configure the kit
    //
    // Required fields come from the OpenZeppelin deployment:
    // - rpcUrl: Soroban RPC endpoint
    // - networkPassphrase: Stellar network identifier
    // - accountWasmHash: SHA-256 hash of the smart account WASM (64-char hex)
    // - webauthnVerifierAddress: deployed WebAuthn verifier contract (C-address)
    //
    // Optional fields configure platform adapters and services.

    val config = OZSmartAccountConfig(
        rpcUrl = "https://soroban-testnet.stellar.org",
        networkPassphrase = Network.TESTNET.networkPassphrase,
        accountWasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1", // 64-char hex
        webauthnVerifierAddress = "CCJZ5DGASBWQXR5MPFCJXMBI333XE5U3FSJTNQU7RIKE3P5GN2K2WYD5",
        relayerUrl = "https://relayer.example.com",    // required with the shared default deployer
        indexerUrl = "https://indexer.example.com",     // optional: enables credential lookup
        webauthnProvider = webauthnProvider,             // optional: platform-specific passkey implementation
        storage = storage,                               // optional: defaults to InMemoryStorageAdapter
        externalWallet = null                            // optional: external signer (e.g. Freighter)
    )

    // Step 2: Create the kit

    val kit = OZSmartAccountKit.create(config)

    // Step 3: Create a new wallet
    //
    // Triggers a WebAuthn registration ceremony (biometric prompt), derives a
    // deterministic contract address, deploys the smart account contract, and
    // funds it via Friendbot (testnet).

    val wallet = kit.walletOperations.createWallet(
        userName = "Alice",
        autoSubmit = true,
        autoFund = true,
        nativeTokenContract = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC" // native XLM SAC on testnet
    )

    // wallet.credentialId         -- Base64URL-encoded credential ID
    // wallet.contractId           -- Stellar C-address of the deployed contract
    // wallet.publicKey            -- 65-byte uncompressed secp256r1 public key
    // wallet.transactionHash      -- deployment tx hash (set when autoSubmit = true)
    // wallet.fundResult           -- funding outcome; a failed funding does not throw

    // Step 4: Transfer tokens
    //
    // Triggers a WebAuthn authentication ceremony (biometric prompt) to sign the
    // authorization entry. The relayer pays the fee.

    val result = kit.transactionOperations.transfer(
        tokenContract = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC",
        recipient = "GCZJM35NKGVK47BB4SPBDV25477PZYIYPVVG453LPYFNXLS3FGHDXOCM",
        amount = "10"  // decimal amount (converted to the token's base units)
    )

    if (result.success) {
        println("Transfer succeeded. Hash: ${result.hash}")
    } else {
        println("Transfer failed: ${result.error}")
    }

    // Step 5: Disconnect when done
    //
    // Clears in-memory state and stored session.
    // Credentials remain in storage for reconnection.

    kit.disconnect()

    // Call close() when finished with the kit entirely: it releases the HTTP
    // clients and in-memory keys. Call disconnect() first if you also want to
    // end the session.
    kit.close()
}
```

### Reconnecting to an Existing Wallet

On app relaunch, use a two-phase connect pattern. Phase 1 silently restores the session without prompting the user. If no session exists, show a connect button and let the user trigger Phase 2. Both functions take a kit whose config sets `webauthnProvider` and a persistent `storage`.

```kotlin
// Phase 1: Silent restore at app launch (no biometric prompt)
suspend fun restoreOnLaunch(kit: OZSmartAccountKit) {
    when (val result = kit.walletOperations.connectWallet()) {
        null -> {
            // No saved session -- show a "Connect" button in the UI
        }
        is ConnectWalletResult.Connected -> {
            println("Reconnected to ${result.contractId}")
        }
        is ConnectWalletResult.Ambiguous -> {
            // Unreachable for the silent restore path
        }
    }
}

// Phase 2: User taps "Connect" -- triggers WebAuthn if no session
suspend fun connectOnTap(
    kit: OZSmartAccountKit,
    showContractPicker: suspend (candidates: List<String>) -> String // your picker UI
) {
    val result = kit.walletOperations.connectWallet(
        OZWalletOperations.ConnectWalletOptions(prompt = true)
    )
    when (result) {
        null -> { /* unreachable when prompt = true */ }
        is ConnectWalletResult.Connected -> println("Connected to ${result.contractId}")
        is ConnectWalletResult.Ambiguous -> {
            // Several addresses derived from this passkey hold a contract. They are
            // unverified: show a picker and reconnect with the chosen address. That
            // connect verifies the wallet and prompts for the passkey again.
            val chosen = showContractPicker(result.candidates)
            kit.walletOperations.connectWallet(
                OZWalletOperations.ConnectWalletOptions(
                    credentialId = result.credentialId,
                    contractId = chosen
                )
            )
        }
    }
}
```

A wallet this device approved for a passkey is one whose stored credential of that passkey records that this device verified the passkey's place in that wallet. A confirmed creation by `createWallet` or `deployPendingCredential`, a verified passkey connect, `confirmPasskeySigner`, and `addNewPasskeySigner` or `sync` once the context rule holds the new signer store this. A silent restore reconnects only a session whose wallet this device approved, or to which this device added the session's passkey. It still checks the wallet's code, its stored build and its context rule. Any other session, and an expired one, ends before any network read. A restore refused with `CodeNotAccepted`, `ProvenanceUnverified`, `OwnershipUnverified` or `NotFound` ends the session too. The kit clears the session and ends a connection made with it, as [connectWallet](api-reference.md#connectwallet) describes. The call then returns `null`. When `prompt = true` is set, it prompts for the passkey instead. Other request errors, such as a transport error, are thrown and keep the session.

A connect with a prompt or with a credential ID throws these errors when it cannot verify the wallet:

- `WalletException.CodeNotAccepted`: the wallet runs code outside `acceptedWasmHashes`. See [Code Identity](#code-identity).
- `WalletException.ProvenanceUnverified`: the kit cannot verify the wallet's creation. Its `reason` names why, and `reason.isPermanent` tells whether checking again can succeed.
- `WalletException.OwnershipUnverified`: the kit cannot verify that the passkey controls the wallet.
- `WalletException.IndexerBehind`: the indexer has not reached the wallet's creation yet. Retry later.

The first three end the kit's connection to that contract and remove its stored session.

Force fresh authentication when needed (e.g., before sensitive operations):

```kotlin
val connection = kit.walletOperations.connectWallet(
    OZWalletOperations.ConnectWalletOptions(fresh = true)
)
```

Connect with a known credential ID, and optionally the wallet's address. The call skips the session restore. It prompts for the passkey unless this device approved the wallet or added the passkey to it, and always when `fresh = true` is set. The `contractId` must be an address derived from the passkey or the contract its stored credential names. Another address throws `WalletException.ProvenanceUnverified` with reason `NOT_DERIVED_ADDRESS` before any request, and a malformed one throws `ValidationException.InvalidAddress`. With a `contractId`, the result on success is `Connected`:

```kotlin
val connection = kit.walletOperations.connectWallet(
    OZWalletOperations.ConnectWalletOptions(
        credentialId = "Xk3vR8pLq2Tz0bNcY7mWdA",
        contractId = "CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC"
    )
)
```

#### Headless connection (no passkey)

Backends and autonomous signers that have no passkey can attach to a smart account by contract address alone. `connectToContract()` runs no WebAuthn ceremony, holds no credential, and leaves `credentialId` null while setting `isHeadless` to `true`:

```kotlin
val contractId = kit.walletOperations.connectToContract("CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC")
```

A headless connection is operable only through the multi-signer / external-signer pipeline (calls with a non-empty `selectedSigners`). The single-passkey signing paths reject it with `WalletException.HeadlessConnection`. See [connectToContract](api-reference.md#connecttocontract) for the operating boundary and a signing example.

`connectToContract()` refuses a smart account whose code is not in `acceptedWasmHashes` with `WalletException.CodeNotAccepted` before it connects, and the saved session of another wallet stays. See [Code Identity](#code-identity).

### Retrying Failed Deployments

When `createWallet(autoSubmit = false)` is used, or if a deployment fails after the credential is created, use `deployPendingCredential()` to build and submit a new deploy transaction from the stored credential. Pass it the `policies` you passed to `createWallet`. The credential must exist in local storage. To submit a deployment yourself, see [createWallet](api-reference.md#createwallet).

```kotlin
val result = kit.walletOperations.deployPendingCredential(
    credentialId = wallet.credentialId,
    autoSubmit = true
)
println("Deployed: ${result.contractId}, tx: ${result.transactionHash}")
```

### Managing Signers

Add additional signers to a context rule so multiple parties can authorize transactions:

```kotlin
// Add a delegated Stellar account as a signer on the Default context rule (ID 0)
val addResult = kit.signerManager.addDelegated(
    contextRuleId = 0u,
    address = "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ"
)

// Add a new passkey signer (handles WebAuthn registration, credential storage,
// and on-chain signer addition in one step)
val passkeyResult = kit.signerManager.addNewPasskeySigner(
    contextRuleId = 0u,
    userName = "Alice backup device"
)
// passkeyResult.credentialId  -- Base64URL-encoded credential ID (no padding)
// passkeyResult.publicKey     -- 65-byte uncompressed secp256r1 public key
// passkeyResult.transactionResult -- on-chain submission result

// Low-level alternative: add a passkey signer with pre-extracted cryptographic materials
val lowLevelResult = kit.signerManager.addPasskey(
    contextRuleId = 0u,
    publicKey = otherPublicKey,       // 65-byte uncompressed secp256r1 key
    credentialId = otherCredentialId  // raw credential ID bytes
)

// Remove a signer by its on-chain signer ID
val removeResult = kit.signerManager.removeSigner(
    contextRuleId = 0u,
    signerId = 1u
)
```

### Adding Policies

Policies enforce constraints on context rules. Each context rule supports up to 5 policies. Built-in helpers cover the three OpenZeppelin policy contracts: `addSimpleThreshold`, `addWeightedThreshold`, and `addSpendingLimit`.

```kotlin
// Require 2-of-3 signers to authorize
val thresholdResult = kit.policyManager.addSimpleThreshold(
    contextRuleId = 0u,
    policyAddress = "CAQCCIRDEQSSMJZIFEVCWLBNFYXTAMJSGM2DKNRXHA4TUOZ4HU7D7V6Z", // simple-threshold policy
    threshold = 2u
)

// Limit spending to 1000 XLM per day
val limitResult = kit.policyManager.addSpendingLimit(
    contextRuleId = 0u,
    policyAddress = "CAQCAIBAEAQCAIBAEAQCAIBAEAQCAIBAEAQCAIBAEAQCAIBAEAQCAKAL", // spending-limit policy
    spendingLimit = "1000",
    periodLedgers = Util.LEDGERS_PER_DAY.toUInt()
)
```

For custom policy contracts beyond the built-in types, use `addPolicy()` with policy-specific install parameters:

```kotlin
val result = kit.policyManager.addPolicy(
    contextRuleId = 0u,
    policyAddress = "CAYDAMBQGAYDAMBQGAYDAMBQGAYDAMBQGAYDAMBQGAYDAMBQGAYDBWBA", // custom policy contract
    installParams = Scv.toMap(linkedMapOf(
        Scv.toSymbol("my_param") to Scv.toUint32(42u)
    ))
)
```

### Multi-Signer Operations

When a context rule requires multiple signers, use `kit.multiSignerManager` to coordinate signatures. `multiSignerTransfer()` handles token transfers; `multiSignerContractCall()` handles arbitrary external contract calls (e.g., governance votes, multisig swaps), authorized through the matching context rule; and `multiSignerExecuteAndSubmit()` routes a call through the smart account's `execute` entry point.

All three signer kinds — passkey (`SelectedSigner.Passkey`), delegated wallet (`SelectedSigner.Wallet`), and Ed25519 external (`SelectedSigner.Ed25519`) — may be mixed in the same `selectedSigners` list. Wallet and Ed25519 signers resolve through the kit-owned `kit.externalSigners` manager: register an in-memory key at runtime (`kit.externalSigners.addFromSecret(...)` / `kit.externalSigners.addEd25519FromRawKey(...)`) or supply an adapter at kit construction (`externalWallet` / `externalEd25519Adapter`).

See the [API Reference](api-reference.md#multi-signer-operations) for `SelectedSigner` types, custody models, and registration examples.

### Error Handling

Operations throw typed exceptions from the `SmartAccountException` hierarchy:

```kotlin
try {
    val wallet = kit.walletOperations.createWallet(userName = "Alice", autoSubmit = true)
} catch (e: SmartAccountException) {
    when (e) {
        is WebAuthnException.Cancelled ->
            println("User cancelled the biometric prompt")
        is WebAuthnException.NotSupported ->
            println("WebAuthn not configured: ${e.message}")
        is TransactionException.SimulationFailed ->
            println("Contract simulation failed: ${e.message}")
        is TransactionException.SubmissionFailed ->
            println("Transaction submission failed: ${e.message}")
        is WalletException.NotFound ->
            println("Wallet not found on-chain")
        else ->
            println("Error [${e.code.code}]: ${e.message}")
    }
}
```

When the app cancels the coroutine that runs `createWallet`, the call throws `CancellationException`, which this catch lets through. See [createWallet](api-reference.md#createwallet) for the state a canceled call leaves.

## Configuration Reference

`OZSmartAccountConfig` holds all parameters. Four fields are required; the rest have defaults. The constructor validates inputs and throws `ConfigurationException` on invalid values.

### Required Fields

| Field | Type | Description |
|-------|------|-------------|
| `rpcUrl` | `String` | Soroban RPC endpoint URL (for example `https://soroban-testnet.stellar.org`). |
| `networkPassphrase` | `String` | Stellar network passphrase. Use `Network.TESTNET.networkPassphrase` for testnet or `Network.PUBLIC.networkPassphrase` for mainnet. |
| `accountWasmHash` | `String` | SHA-256 hash (64 hex characters) of the smart account contract WASM binary. Obtained after uploading the contract to the network. |
| `webauthnVerifierAddress` | `String` | Contract address (C-address, 56 characters) of the deployed WebAuthn signature verifier. Must start with `C`. |

### Optional Fields

| Field | Type | Default | Description |
|-------|------|---------|-------------|
| `deployerKeypair` | `KeyPair?` | `null` (uses default) | Keypair that deploys the contract and sources the wallet's RPC transactions. If `null` and `deployerSigner` is not set, the shared default deployer, which needs `relayerUrl`. See [How Wallet Deployment Works](#how-wallet-deployment-works). |
| `sessionExpiryMs` | `Long` | `604800000` (7 days) | Session duration in milliseconds. Sessions enable reconnection without re-authentication. |
| `signatureExpirationLedgers` | `Int` | `720` (~1 hour) | Auth entry expiration in ledgers (~5 seconds per ledger). Prevents replay attacks. |
| `timeoutInSeconds` | `Int` | `30` | Sets each transaction's TimeBounds (`max_time = now + timeoutInSeconds`; `0` = no expiry), bounding how long a signed transaction stays valid for submission. Must be `>= 0`. |
| `relayerUrl` | `String?` | `null` | Relayer endpoint for fee-sponsored transactions. When set, users do not pay gas fees. Required with the shared default deployer, see [Submission route](api-reference.md#submission-route). |
| `indexerUrl` | `String?` | `null` | Indexer the kit reads a wallet's creation transaction from when it verifies a wallet this device has not approved. When `null`, falls back to the built-in per-network default (testnet/mainnet). |
| `webauthnProvider` | `WebAuthnProvider?` | `null` | Platform-specific WebAuthn implementation. Required for `createWallet`, `connectWallet(prompt = true)`, `authenticatePasskey`, and any passkey-signing flow. |
| `storage` | `StorageAdapter` | `InMemoryStorageAdapter()` | Credential and session persistence. Use a platform-specific adapter (Keychain, SharedPreferences, localStorage) in production. |
| `externalWallet` | `ExternalWalletAdapter?` | `null` | Wallet adapter (e.g., Freighter, Lobstr) backing the adapter custody model for `SelectedSigner.Wallet` signers. The kit injects it into `kit.externalSigners`. |
| `externalEd25519Adapter` | `OZExternalEd25519SignerAdapter?` | `null` | Ed25519 adapter (hardware wallet, HSM, remote signing service) backing the adapter custody model for `SelectedSigner.Ed25519` signers. The kit injects it into `kit.externalSigners`. |
| `maxContextRuleScanId` | `UInt` | `50` | Upper bound on the context-rule IDs scanned when listing rules without an explicit scan limit. |
| `authDigestSchemes` | `Map<String, AuthDigestScheme>` | `emptyMap()` | Account WASM hashes (64 hex characters) mapped to the digest their `__check_auth` checks. Entries override the built-in table. Every accepted hash needs a scheme from one of the two. See [Code Identity](#code-identity). |
| `acceptedWasmHashes` | `List<String>?` | `null` (`accountWasmHash` alone) | WASM hashes (64 hex characters, any case) of the account builds the kit connects to. The list contains `accountWasmHash`. See [Code Identity](#code-identity). |
| `deployerSigner` | `OZDeployerSigner?` | `null` | Your deployer account (`G...`) signs on your backend, so the app never holds its secret key. Needs `relayerUrl` with `autoSubmit = true`. Not with `deployerKeypair`. See [Deployer key on your backend](onboarding.md#deployer-key-on-your-backend). |
| `acceptedDeployers` | `List<String>` | `emptyList()` | Account (`G...`) addresses of further deployers whose wallets a passkey connect finds. List a deployer the app used before. |
| `acceptedBirthWasmHashes` | `List<String>?` | `null` (`accountWasmHash` alone) | WASM hashes of the builds a wallet may have been created with. A device refuses a wallet created with another build. The list contains `accountWasmHash`. See [Code Identity](#code-identity). |
| `acceptedPolicySets` | `List<Map<String, SCValXdr>>` | `emptyList()` | Policy maps a wallet's creation may have installed beside `defaultPolicies`. A device that verifies a wallet's creation refuses another map. |
| `horizonUrl` | `OZHorizonUrl` | `OZHorizonUrl.NetworkDefault` | Horizon server for a wallet's creation transaction when the RPC does not hold it. The default on testnet and mainnet keeps about one year; set a full-history server with `OZHorizonUrl.Custom` for older wallets. |

### Builder Pattern

For configuration with many optional fields, use the builder:

```kotlin
fun createConfig(storage: StorageAdapter, externalWallet: ExternalWalletAdapter) = OZSmartAccountConfig.builder(
    rpcUrl = "https://soroban-testnet.stellar.org",
    networkPassphrase = Network.TESTNET.networkPassphrase,
    accountWasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1", // 64-char hex
    webauthnVerifierAddress = "CCJZ5DGASBWQXR5MPFCJXMBI333XE5U3FSJTNQU7RIKE3P5GN2K2WYD5"
)
    .sessionExpiryMs(86_400_000L)  // 1 day
    .relayerUrl("https://relayer.example.com")
    .indexerUrl("https://indexer.example.com")
    .signatureExpirationLedgers(1440)  // ~2 hours
    .storage(storage)
    .externalWallet(externalWallet)
    .build()
```

### Code Identity

A smart account is a contract, and the WASM hash in its instance entry names the code it runs. The kit signs with the digest scheme of that code and trusts its `__check_auth`, so an app pins the builds it knows. A connect to an existing wallet that runs other code is refused before the kit connects, and no signer is asked for such a wallet.

By default the kit accepts `accountWasmHash` alone. To connect to wallets that run more builds, list their hashes in `acceptedWasmHashes`. A passkey connect also checks the build a wallet was created with against `acceptedBirthWasmHashes`, whose default is `accountWasmHash` alone. Wallets created under an earlier `accountWasmHash` need that hash in `acceptedBirthWasmHashes`, and in `acceptedWasmHashes` while they run it. Each entry has 64 hex characters in any case, and both lists contain `accountWasmHash`:

```kotlin
val config = OZSmartAccountConfig(
    rpcUrl = "https://soroban-testnet.stellar.org",
    networkPassphrase = Network.TESTNET.networkPassphrase,
    accountWasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1", // new wallets
    webauthnVerifierAddress = "CCJZ5DGASBWQXR5MPFCJXMBI333XE5U3FSJTNQU7RIKE3P5GN2K2WYD5",
    acceptedWasmHashes = listOf(
        "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1", // stellar-accounts 0.8.0
        "203e2970d9fed24fb5fca2e0aeebb3c1e4648b76dd6601567178e6474c9fec6f"  // stellar-accounts 0.7.3
    ),
    acceptedBirthWasmHashes = listOf(
        "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1",
        "203e2970d9fed24fb5fca2e0aeebb3c1e4648b76dd6601567178e6474c9fec6f"
    )
)
```

Every accepted hash needs a digest scheme, `accountWasmHash` included. The kit knows the scheme of three builds:

| WASM hash | Build | Digest scheme |
|-----------|-------|---------------|
| `1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a` | stellar-contracts 1e513890 | `AuthDigestScheme.LEGACY_CONCAT` |
| `203e2970d9fed24fb5fca2e0aeebb3c1e4648b76dd6601567178e6474c9fec6f` | stellar-accounts 0.7.3 | `AuthDigestScheme.LEGACY_CONCAT` |
| `c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1` | stellar-accounts 0.8.0 | `AuthDigestScheme.PREIMAGE_V1` |

Map every other build, your own builds included, in `authDigestSchemes`: `LEGACY_CONCAT` for the stellar-accounts 0.7 digest, `PREIMAGE_V1` for the 0.8.0 digest. With the wrong scheme the contract rejects every authorization after the signers have signed. No hash signs with a default scheme. Construction throws `ConfigurationException.InvalidConfig` for an empty list, an entry that is not 64 hex characters, a list without `accountWasmHash`, and an accepted hash without a scheme.

For a wallet that runs other code, a connect throws `WalletException.CodeNotAccepted`, and so does a signing operation with an authorization entry of that wallet. Do not retry: show the user that the wallet runs code the app does not know. If you upgraded the wallets on purpose, add the hash from `actualWasmHash` to `acceptedWasmHashes`, and map an own build in `authDigestSchemes`:

```kotlin
suspend fun connect(kit: OZSmartAccountKit) {
    try {
        kit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(prompt = true))
    } catch (e: WalletException.CodeNotAccepted) {
        // actualWasmHash is null when the account runs no WASM code.
        println("Wallet ${e.contractId} runs code ${e.actualWasmHash} that this app does not know")
    }
}
```

## Testnet Contract Addresses

The SDK needs two values that depend on the network: a WASM hash (`accountWasmHash`) for the uploaded smart account binary, and a verifier contract address (`webauthnVerifierAddress`). Both can change when contracts are upgraded, testnet is reset, or their TTL expires.

Current testnet values are in `DemoConfig.kt` in the demo app:

```text
smart-account-demo/shared/src/commonMain/kotlin/com/soneso/smartdemo/config/DemoConfig.kt
```

### Uploading Your Own WASM

If the testnet hash has expired or you need a custom contract, clone the [OpenZeppelin stellar-contracts](https://github.com/OpenZeppelin/stellar-contracts) repository and build/upload:

```bash
# Build the smart account WASM
stellar contract build --package multisig-account-example

# Upload to testnet and capture the returned hash
stellar contract upload \
  --network testnet \
  --source <deployer-secret> \
  --wasm target/wasm32v1-none/release/multisig_account_example.wasm
```

The command prints a hex string. Use it as `accountWasmHash` in your `OZSmartAccountConfig`. A hash outside the built-in table also needs its digest scheme in `authDigestSchemes`, as [Code Identity](#code-identity) explains.

## How Wallet Deployment Works

When `createWallet()` is called, the SDK builds and signs the deployment of a Soroban smart account contract. With `autoSubmit = true`, the SDK submits it; with the default `autoSubmit = false`, your app submits it. See [Deployer](onboarding.md#deployer) for the deployer's roles, and [createWallet](api-reference.md#createwallet) for the submission and its fees.

## Deterministic Address Derivation

Contract address derivation is deterministic: given the same deployer keypair, credential ID, and network passphrase, `SmartAccountUtils.deriveContractAddress()` always produces the same contract address. This enables wallet discovery without an indexer (derive the address, check if it exists on-chain), consistent address display across applications, and cross-implementation verification.

### Default Deployer

The SDK provides a default deployer derived from `SHA-256("openzeppelin-smart-account-kit")`. This default is suitable for testing and simple deployments. Other OpenZeppelin Smart Account SDK implementations use the same derivation, so all SDKs produce identical results from the same inputs.

```kotlin
val deployer = OZSmartAccountConfig.createDefaultDeployer()
```

The default deployer's secret seed is publicly derivable, so the kit never lets it source or pay a transaction: it needs a relayer (see [Submission route](api-reference.md#submission-route)).

### Custom Deployers

Production wallet applications will typically use a custom deployer for attribution and traceability. The deployer signs the deployment transaction, so its public key is visible on-chain -- a custom deployer gives the wallet provider identity and allows distinguishing deployments by different providers.

Set `deployerKeypair` in the config to use your own deployer:

```kotlin
fun createConfig(deployerKeypair: KeyPair) = OZSmartAccountConfig(
    rpcUrl = "https://soroban-testnet.stellar.org",
    networkPassphrase = Network.TESTNET.networkPassphrase,
    accountWasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1", // 64-char hex
    webauthnVerifierAddress = "CCJZ5DGASBWQXR5MPFCJXMBI333XE5U3FSJTNQU7RIKE3P5GN2K2WYD5",
    deployerKeypair = deployerKeypair // your funded deployer account
)
```

To keep the deployer's secret key on your backend, set `deployerSigner` instead; see [Deployer key on your backend](onboarding.md#deployer-key-on-your-backend).

A passkey connect looks for a wallet only at the addresses derived from the configured deployer and from each entry of `acceptedDeployers`. Deriving them needs only the deployer's address. When you change the deployer, list the earlier one in `acceptedDeployers` so its wallets stay reachable. A device's first connect to a wallet whose creation transaction it has not stored needs an indexer; testnet and mainnet have a default indexer.

## Contract Limits

The OpenZeppelin smart account contract enforces these limits:

| Limit | Value |
|-------|-------|
| Maximum signers per context rule | 15 |
| Maximum policies per context rule | 5 |

These limits are defined in `OZConstants` and validated client-side before submitting transactions.

## Sub-Pages

| Guide | Description |
|-------|-------------|
| [Onboarding Guide](onboarding.md) | Smart account concepts, passkeys, on-chain contract interface, end-to-end lifecycle |
| [WebAuthn Setup: Android](webauthn-android.md) | Android Credential Manager integration, Digital Asset Links setup |
| [WebAuthn Setup: iOS](webauthn-ios.md) | iOS AuthenticationServices integration, apple-app-site-association setup |
| [WebAuthn Setup: macOS](webauthn-macos.md) | macOS AuthenticationServices integration, associated domains setup |
| [WebAuthn Setup: Web](webauthn-web.md) | Browser WebAuthn API, localhost development setup |
| [API Reference](api-reference.md) | Full API reference for all public classes and methods |
