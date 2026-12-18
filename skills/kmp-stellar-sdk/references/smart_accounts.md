# Smart Accounts Reference

Passkey-authenticated smart accounts on Stellar using OpenZeppelin Soroban contracts. Core production API: kit setup, wallet creation, connection, transactions, credentials, events, and error handling.

Standard imports:

Code examples assume a `suspend` calling context and these imports:

```kotlin
import com.soneso.stellar.sdk.*
import com.soneso.stellar.sdk.smartaccount.core.*
import com.soneso.stellar.sdk.smartaccount.oz.*
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.xdr.*
```

```kotlin
import com.soneso.stellar.sdk.smartaccount.oz.*
import com.soneso.stellar.sdk.smartaccount.core.*
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.FriendBot
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.scval.Scv
import kotlinx.coroutines.delay
```

All operations run in a `suspend` context (coroutine).

Related references:

- [WebAuthn Setup](./smart_accounts_webauthn.md) — platform adapters, storage, rpId configuration
- [Context Rules, Policies, and Multi-Signer](./smart_accounts_policies.md) — signer management, context rules, policies, multi-signer operations
- [API Reference](./api_reference.md) — flat signature index for all public classes (smart-account classes are under the "Smart Accounts" section; platform-specific classes are tagged e.g. `(androidMain)`)

## Overview

A smart account is a Soroban contract whose authorization logic lives on-chain. Instead of a classical Stellar account secured by an Ed25519 secret key, the smart account verifies signatures against configured signers and applies context rules and policies.

Supported signer types:

- **WebAuthn passkey** (secp256r1) via an on-chain verifier contract
- **Delegated** Stellar account (G-address) using native `require_auth` (see [DelegatedSigner](#delegatedsigner))
- **Ed25519** external signer via a verifier contract

Architecture. `OZSmartAccountKit.create(config)` is the single entry point. The kit exposes seven sub-managers as lazy properties: `walletOperations`, `transactionOperations`, `signerManager`, `contextRuleManager`, `policyManager`, `multiSignerManager`, `credentialManager` (plus `events`). The config takes two platform adapters, `WebAuthnProvider` and `StorageAdapter`, plus two optional external-signer adapters: `ExternalWalletAdapter` (`externalWallet`) and `OZExternalEd25519SignerAdapter` (`externalEd25519Adapter`). Internally the kit owns a `SorobanServer` (RPC), `OZRelayerClient` (fee sponsoring, optional), and `OZIndexerClient` (credential lookup, optional).

External (non-passkey) signers: `kit.externalSigners` — see [External Signer Manager](#external-signer-manager).

```kotlin
// WRONG: kit.walletOperations() — it is a property, not a function
// CORRECT: kit.walletOperations  — property access (no parentheses)
```

---

## Installation

Smart accounts are in the same artifact as the rest of the KMP SDK:

```kotlin
// build.gradle.kts
dependencies {
    implementation("com.soneso.stellar:stellar-sdk:1.20.0")
}
```

Platform targets: JVM (Java 17+), Android (API 24+), iOS, macOS, JavaScript (Browser/Node.js). WebAuthn features require a platform-specific `WebAuthnProvider` implementation — see [smart_accounts_webauthn.md](./smart_accounts_webauthn.md).

Common types live in two packages:

- `com.soneso.stellar.sdk.smartaccount.core` — signer types, exceptions, utilities
- `com.soneso.stellar.sdk.smartaccount.oz` — kit, sub-managers, config, results

```kotlin
// WRONG: com.soneso.stellar.sdk.smartaccount.*  — does NOT cover sub-packages
// CORRECT: import both explicitly
import com.soneso.stellar.sdk.smartaccount.oz.*
import com.soneso.stellar.sdk.smartaccount.core.*
```

---

## Configuration

`OZSmartAccountConfig` is a data class with four required fields and several optional ones. It validates inputs in its `init` block and throws `ConfigurationException` on invalid values.

### Required fields

| Field | Type | Description |
|-------|------|-------------|
| `rpcUrl` | `String` | Soroban RPC endpoint URL |
| `networkPassphrase` | `String` | Stellar network passphrase (testnet or mainnet) |
| `accountWasmHash` | `String` | SHA-256 hash (**hex**, 64 chars) of the smart account WASM |
| `webauthnVerifierAddress` | `String` | C-address of the deployed WebAuthn verifier contract |

```kotlin
// WRONG: accountWasmHash = "YWJjMTIzZGVm..."  — base64 is NOT accepted
// CORRECT: accountWasmHash must be a 64-character hex string
//   Regex is [0-9a-fA-F]{64}. Config init throws ConfigurationException.InvalidConfig otherwise.
// WRONG: webauthnVerifierAddress = "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ"  — must be C-address, not G-address
// CORRECT: webauthnVerifierAddress = "CCJZ5DGASBWQXR5MPFCJXMBI333XE5U3FSJTNQU7RIKE3P5GN2K2WYD5"  — validated via StrKey.isValidContract
```

### Optional fields

| Field | Type | Default | Notes |
|-------|------|---------|-------|
| `deployerKeypair` | `KeyPair?` | `null` | Null without `deployerSigner` means the shared default deployer, which needs `relayerUrl`; see [SubmissionMethod](#submissionmethod) |
| `sessionExpiryMs` | `Long` | `604_800_000` (7 days) | How long `connectWallet()` without `credentialId` can restore the session, counted from the connect or restore that saved it |
| `signatureExpirationLedgers` | `Int` | `720` (`Util.LEDGERS_PER_HOUR`, ~1 hour) | Auth entry expiration, in ledgers (not seconds). **Replay-protection window**: if an attacker intercepts a signed envelope (via a compromised relayer, MITM, or logged XDR) they can resubmit it until this ledger passes. Default ~1 h is long for interactive flows — consider 60–180 (5–15 min) for high-value transfers |
| `timeoutInSeconds` | `Int` | `30` | Transaction `TimeBounds` for transaction operations, in seconds |
| `relayerUrl` | `String?` | `null` | Enables the relayer; required with the shared default deployer. See [Trust model](#relayer-modes) for the security boundary |
| `indexerUrl` | `String?` | `null` | Indexer the kit reads a wallet's creation claim from when it verifies a wallet this device has not approved. `null` uses the default of testnet and mainnet |
| `webauthnProvider` | `WebAuthnProvider?` | `null` | Platform passkey implementation |
| `storage` | `StorageAdapter` | `InMemoryStorageAdapter()` | Credential/session persistence. **DANGER: the default `InMemoryStorageAdapter` is tests-only.** Omit `storage = ...` in production and credentials are lost when the process exits — the on-chain smart account becomes unreachable. Always pass a platform adapter (Android Keystore / iOS Keychain / IndexedDB). See [smart_accounts_webauthn.md](./smart_accounts_webauthn.md) |
| `externalWallet` | `ExternalWalletAdapter?` | `null` | Wallet adapter (Freighter/Lobstr-style) backing the adapter custody model for `SelectedSigner.Wallet` signers. Injected into `kit.externalSigners`. |
| `externalEd25519Adapter` | `OZExternalEd25519SignerAdapter?` | `null` | Ed25519 adapter (hardware wallet, HSM, remote signer) backing the adapter custody model for `SelectedSigner.Ed25519` signers. Injected into `kit.externalSigners`. |
| `maxContextRuleScanId` | `UInt` | `50u` | Highest context rule ID to scan when listing |
| `authDigestSchemes` | `Map<String, AuthDigestScheme>` | `emptyMap()` | Account WASM hash (hex) to the digest its `__check_auth` checks. Entries override the built-in table of three builds. Every accepted hash needs a scheme from one of the two; no hash signs with a default scheme. See [Code identity](#code-identity) |
| `acceptedWasmHashes` | `List<String>?` | `null` (`accountWasmHash` alone) | WASM hashes (hex, 64 chars, any case) of the account builds the kit connects to. An explicit list contains `accountWasmHash`. `resolvedAcceptedWasmHashes` gives the list as the kit applies it: lowercase, duplicates collapsed. See [Code identity](#code-identity) |
| `deployerSigner` | `OZDeployerSigner?` | `null` | Signs the deployment authorization of your own deployer account (G-address) whose keys the app does not hold. Needs `relayerUrl` with `autoSubmit = true`. Throws `ConfigurationException.InvalidConfig` when set with `deployerKeypair` or with a non-G address. See [Deployer key on a backend](#deployer-key-on-a-backend) |
| `acceptedDeployers` | `List<String>` | `emptyList()` | Account (G-address) deployers, beside the configured one, whose wallets a passkey connect finds at the passkey's derived addresses. List a deployer the app used before |
| `acceptedBirthWasmHashes` | `List<String>?` | `null` (`accountWasmHash` alone) | WASM hashes of the builds a wallet may have been created with; a passkey connect refuses another build. An explicit list contains `accountWasmHash`. See [Code identity](#code-identity) |
| `acceptedPolicySets` | `List<Map<String, SCValXdr>>` | `emptyList()` | Constructor policy maps a wallet may have been created with, beside `defaultPolicies`; a device that verifies a creation refuses another map |
| `horizonUrl` | `OZHorizonUrl` | `OZHorizonUrl.NetworkDefault` | Horizon server for a wallet's creation transaction when the RPC does not hold it. The default on testnet and mainnet keeps about one year; set `OZHorizonUrl.Custom` with a full-history server for older wallets |

```kotlin
// WRONG: sessionExpiryMs = 7  — interpreted as 7 milliseconds, expires immediately
// CORRECT: sessionExpiryMs = 7 * 24 * 60 * 60 * 1000L  — milliseconds
// WRONG: signatureExpirationLedgers = 3600  — 3600 ledgers is ~5 hours, not 1 hour
// CORRECT: signatureExpirationLedgers = Util.LEDGERS_PER_HOUR  — 720 ledgers ~1 hour
```

### Data-class construction

```kotlin
fun createConfig(webauthnProvider: WebAuthnProvider, storage: StorageAdapter) = OZSmartAccountConfig(
    rpcUrl = "https://soroban-testnet.stellar.org",
    networkPassphrase = "Test SDF Network ; September 2015",
    accountWasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1",
    webauthnVerifierAddress = "CCJZ5DGASBWQXR5MPFCJXMBI333XE5U3FSJTNQU7RIKE3P5GN2K2WYD5",
    relayerUrl = "https://relayer.example.com",       // required with the shared default deployer
    indexerUrl = "https://indexer.example.com",       // optional
    webauthnProvider = webauthnProvider,              // required for createWallet / transfer
    storage = storage                                 // use platform storage in production
)
```

### Builder pattern

Equivalent builder for codebases that prefer a fluent API:

```kotlin
fun createConfig(
    webauthnProvider: WebAuthnProvider,
    storage: StorageAdapter,
    externalWallet: ExternalWalletAdapter
) = OZSmartAccountConfig.builder(
    rpcUrl = "https://soroban-testnet.stellar.org",
    networkPassphrase = "Test SDF Network ; September 2015",
    accountWasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1",
    webauthnVerifierAddress = "CCJZ5DGASBWQXR5MPFCJXMBI333XE5U3FSJTNQU7RIKE3P5GN2K2WYD5"
)
    .sessionExpiryMs(86_400_000L)               // 1 day
    .signatureExpirationLedgers(1440)           // ~2 hours
    .relayerUrl("https://relayer.example.com")
    .indexerUrl("https://indexer.example.com")
    .webauthnProvider(webauthnProvider)
    .storage(storage)
    .externalWallet(externalWallet)
    .build()
```

### createDefaultDeployer

The deterministic default deployer is available as a companion function:

```kotlin
// Suspend function — uses SHA-256 and Ed25519 seed derivation
val defaultDeployer: KeyPair = OZSmartAccountConfig.createDefaultDeployer()
println(defaultDeployer.getAccountId())  // always the same G-address
```

When neither `deployerKeypair` nor `deployerSigner` is set, this default is used automatically. See [Deployer Details](#deployer-details).

### Code identity

The WASM hash in the instance entry of a smart account names the code it runs. The kit signs with the digest scheme of that code and trusts its `__check_auth`, so a config pins the builds the app knows. A connect to an existing wallet that runs other code is refused before the kit connects, and no signer is asked for such a wallet.

- `acceptedWasmHashes` defaults to `accountWasmHash` alone. An explicit list holds 64-char hex hashes in any case and contains `accountWasmHash`.
- Every accepted hash needs a digest scheme, `accountWasmHash` included. Built in: `1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a` (stellar-contracts 1e513890) and `203e2970d9fed24fb5fca2e0aeebb3c1e4648b76dd6601567178e6474c9fec6f` (stellar-accounts 0.7.3) map to `LEGACY_CONCAT`, `c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1` (stellar-accounts 0.8.0) to `PREIMAGE_V1`. Map every other build in `authDigestSchemes`. No hash signs with a default scheme.
- The config throws `ConfigurationException.InvalidConfig` at construction for an empty list, an entry that is not 64 hex chars, a list without `accountWasmHash`, and an accepted hash without a scheme.

```kotlin
import com.soneso.stellar.sdk.Network

// New wallets deploy the stellar-accounts 0.8.0 build. Wallets created with the 0.7.0 build
// 86b49fe0... connect by passkey with that hash in acceptedBirthWasmHashes, and in
// acceptedWasmHashes while they run it; connectToContract checks only the current code.
// That build is not in the built-in table, so it is mapped to its digest.
val config = OZSmartAccountConfig(
    rpcUrl = "https://soroban-testnet.stellar.org",
    networkPassphrase = Network.TESTNET.networkPassphrase,
    accountWasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1",
    webauthnVerifierAddress = "CCJZ5DGASBWQXR5MPFCJXMBI333XE5U3FSJTNQU7RIKE3P5GN2K2WYD5",
    authDigestSchemes = mapOf(
        "86b49fe03f7df0ad1c2a28bd8361b923ab57096e09f397f92f0c00ae3bd06d28" to AuthDigestScheme.LEGACY_CONCAT
    ),
    acceptedWasmHashes = listOf(
        "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1",
        "86b49fe03f7df0ad1c2a28bd8361b923ab57096e09f397f92f0c00ae3bd06d28"
    ),
    acceptedBirthWasmHashes = listOf(
        "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1",
        "86b49fe03f7df0ad1c2a28bd8361b923ab57096e09f397f92f0c00ae3bd06d28"
    )
)
```

```kotlin
// WRONG: acceptedWasmHashes lists 86b49fe0... without an authDigestSchemes entry
// Result: ConfigurationException.InvalidConfig, "Invalid configuration: acceptedWasmHashes entry <hash>
//   has no digest scheme; add it to authDigestSchemes" (<hash> in lowercase)
// CORRECT: map the hash in authDigestSchemes to the digest its __check_auth checks
```

A refused wallet throws `WalletException.CodeNotAccepted` (code 2005). Do not retry: show the user that the wallet runs code the app does not know. If you upgraded the wallets on purpose, add the hash from `actualWasmHash` to `acceptedWasmHashes`, and map an own build in `authDigestSchemes`:

```kotlin
suspend fun connect(kit: OZSmartAccountKit) {
    try {
        kit.walletOperations.connectToContract("CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC")
    } catch (e: WalletException.CodeNotAccepted) {
        // actualWasmHash is null when the account runs no WASM code.
        println("Wallet ${e.contractId} runs ${e.actualWasmHash}; accepted: ${e.acceptedWasmHashes}")
    }
}
```

---

## Kit Lifecycle

### Create the kit

`OZSmartAccountKit.create(config)` is synchronous — it does not load sessions or make network calls.

```kotlin
val kit: OZSmartAccountKit = OZSmartAccountKit.create(config)
```

### Connection state

Kits expose three volatile read-only properties reflecting in-memory state only:

```kotlin
val connected: Boolean = kit.isConnected
val credId: String?    = kit.credentialId  // Base64URL-encoded, no padding
val contractId: String? = kit.contractId   // C-address (56 chars)
```

```kotlin
// WRONG: kit.credentialId returns hex  — it does NOT; it is Base64URL without padding
// CORRECT: credentialId is Base64URL-encoded (WebAuthn specification)
```

After an app restart, `isConnected` is always false. Call `walletOperations.connectWallet()` to restore the session from storage.

### Disconnect

Clears in-memory state and the stored session. Stored credentials remain so the user can reconnect later.

```kotlin
kit.disconnect()
// Emits SmartAccountEvent.WalletDisconnected with the previously-connected contractId
```

### Close

Releases all resources owned by the kit (HTTP clients, listeners, registered signing keys). Does **not** clear session state — call `disconnect()` first if you want both. The kit must not be used afterwards.

```kotlin
try {
    // use kit
} finally {
    kit.close()
}
```

---

## Creating a Wallet

`walletOperations.createWallet()` runs a WebAuthn registration ceremony, derives a deterministic contract address, and optionally deploys the smart account contract.

> **Account-loss risk — add a backup signer before funding.**
>
> A freshly-created wallet has exactly one signer: the passkey on the device that ran `createWallet`. If that device is lost, wiped, or the OS resets the authenticator (and iCloud/Google passkey sync is disabled or unavailable), the account and any funds it holds are **permanently inaccessible** — no one, including Soneso or OpenZeppelin, can recover it.
>
> Before funding a production smart account, add at least one backup signer via `signerManager.addNewPasskeySigner`, `addDelegated` (a recovery G-address held offline), or `addEd25519`. A backup passkey connects by passkey on another device only after `confirmPasskeySigner` there, which needs a passkey connection that device has approved. After the loss of every confirmed passkey, the wallet stays reachable through `connectToContract` with its address, signing with `selectedSigners`, so keep the wallet address. See [Signer Management in smart_accounts_policies.md](./smart_accounts_policies.md#signer-management). Treat "first, add a backup signer" as the very next step after `createWallet`. The signer manager acts on the connected wallet, so after `createWallet(autoSubmit = false)` that step waits until the network confirms the deployment and `connectWallet` with the new credential ID has connected the kit.

### Signature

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

### CreateWalletResult

```kotlin
data class CreateWalletResult(
    val credentialId: String,         // Base64URL, no padding
    val contractId: String,           // deterministic C-address
    val publicKey: ByteArray,         // 65 bytes uncompressed secp256r1
    val signedTransactionXdr: String? = null, // your own deployerKeypair with its secret key only
    val transactionHash: String? = null,  // null unless autoSubmit succeeded
    val nickname: String? = null,
    val relayerPayload: RelayerDeploymentPayload? = null, // shared default deployer or deployerSigner only: func + auth (base64) for a relayer
    val fundResult: FundWalletResult? = null, // autoSubmit + autoFund only: success, amount, transactionHash, error
    val sessionSaveError: StorageException? = null // autoSubmit only: the WriteFailed the session save threw
)
```

```kotlin
// WRONG: wallet.transactionHash is always set  — it is null when autoSubmit = false
// CORRECT: transactionHash only after autoSubmit
// WRONG: wallet.publicKey.size == 32  — secp256r1, not Ed25519
// CORRECT: wallet.publicKey.size == 65 (0x04 prefix + 32-byte X + 32-byte Y)
```

### autoSubmit vs autoFund

These two flags are distinct and frequently confused:

| Flag | Meaning |
|------|---------|
| `autoSubmit` | Submit the deployment and connect the kit to the new wallet once the network confirms it. `false` only builds and signs it. |
| `autoFund` | After deploy, fund the new smart account using Friendbot (**testnet only**). Requires `autoSubmit = true` and a `nativeTokenContract` C-address. |

When `autoFund = true`, the SDK runs [fundWallet](#fundwallet) after the deploy. A funding error does not throw: check `fundResult.success`, and fund again with `fundWallet`.

With `autoSubmit = true`, `createWallet` checks the transaction that the network confirmed under the hash the relayer or the RPC returned. The transaction must be in a ledger, which the network reports with a number of at least 1, and contain this wallet creation exactly once. Only then does it store the credential as approved, set the connection, emit `WalletConnected`, and save the session. Funding with `autoFund` follows.

With `autoSubmit = false`, `createWallet` returns the signed transaction or the relayer payload and leaves the kit's connection and session as they are. It emits no `WalletConnected`, and the credential stays stored with `deploymentStatus = PENDING`. To deploy the wallet, take one of two ways:

- Submit the returned `signedTransactionXdr` with your own code, or send the `relayerPayload` to a relayer. Once the network confirms it, connect by credential ID as the example shows.
- Call `deployPendingCredential` with the credential ID and the `policies` of the `createWallet` call. It builds and signs a new deployment from the stored credential. See [DeployPendingResult](#deploypendingresult).

In the example, `kit` is your `OZSmartAccountKit` and `wallet` the result of `createWallet(autoSubmit = false)`:

```kotlin
// WRONG: right after your own submission, kit.transactionOperations.fundWallet(...) or
//        connectWallet() without options: both act on the previous connection or session
// CORRECT: once the network confirms the transaction, connect to the new wallet by credential ID
kit.walletOperations.connectWallet(
    OZWalletOperations.ConnectWalletOptions(credentialId = wallet.credentialId)
)
```

### Basic example

```kotlin
// Create and deploy in one call
val wallet = kit.walletOperations.createWallet(
    userName = "Alice",
    autoSubmit = true
)
println("Contract:     ${wallet.contractId}")
println("Credential:   ${wallet.credentialId}")
println("Deploy hash:  ${wallet.transactionHash}")
```

### Create-then-deploy-later

```kotlin
// Step 1: create credential and build the signed deployment without submitting
val wallet = kit.walletOperations.createWallet(
    userName = "Alice",
    autoSubmit = false
)
// wallet.signedTransactionXdr or wallet.relayerPayload is set; wallet.transactionHash is null.
// The credential is stored with deploymentStatus = PENDING.

// Step 2: later, deployPendingCredential builds, signs, and submits a new deployment
// from the stored credential
val deploy: DeployPendingResult = kit.walletOperations.deployPendingCredential(
    credentialId = wallet.credentialId,
    autoSubmit = true
)
println("Deployed: ${deploy.contractId}, tx: ${deploy.transactionHash}")
```

### Create, deploy, and fund on testnet

Your own deployer account, for a `deployerKeypair` or a `deployerSigner`, must
exist on-chain, and the weights of the deployer's signatures must reach the
account's medium threshold: the network checks both when it verifies the
deployer's authorization.
On a fresh testnet (or after a reset), fund it via Friendbot before calling
`createWallet`. The shared default deployer's account exists on testnet and mainnet.

```kotlin
val wallet = kit.walletOperations.createWallet(
    userName = "Alice",
    autoSubmit = true,
    autoFund = true,
    nativeTokenContract = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC"
)
```

### DeployPendingResult

```kotlin
data class DeployPendingResult(
    val contractId: String,
    val signedTransactionXdr: String? = null,
    val transactionHash: String? = null,
    val relayerPayload: RelayerDeploymentPayload? = null,
    val fundResult: FundWalletResult? = null,
    val sessionSaveError: StorageException? = null
)
```

`deployPendingCredential` parameters mirror `createWallet`:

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

The credential must already exist in storage, from a prior `createWallet(autoSubmit = false)` call or a failed deployment. It must be an unapproved record without context rule ID, with a valid uncompressed P-256 `publicKey`. Its `contractId` must be empty or the address the kit derives from the credential ID, the configured deployer, and the network passphrase. Otherwise the call throws `CredentialException.Invalid` (3003) before it builds the transaction. For a differing address, configure the deployer and the network that `createWallet` used for this credential, or delete the credential and create a new wallet.

The call builds and signs a new deployment from the stored credential. It installs the `policies` you pass, or the configured `defaultPolicies` when you pass none, so repeat the `policies` of the `createWallet` call.

`deployPendingCredential` connects as `createWallet` does (see [autoSubmit vs autoFund](#autosubmit-vs-autofund)): with `autoSubmit = true` after the confirmation, with `autoSubmit = false` not at all. A build-only call leaves a `FAILED` credential `FAILED`; once the network confirms your own submission, `connectWallet` with its credential ID connects it (see [Contract lookup order](#contract-lookup-order-for-connectwallet)). The credential record stays in storage.

### Failures

Throws from `WebAuthnException`, `ValidationException`, `TransactionException`, `CredentialException`, or `StorageException`. Throws `CancellationException` when the app cancels the coroutine that runs the call. See [Error Handling](#error-handling).

With `autoSubmit = true`, both methods throw `TransactionException.SubmissionFailed` (5003) in these cases:

- The shared default deployer or a `deployerSigner` has no relayer, or `forceMethod` is `SubmissionMethod.RPC`: `createWallet` throws before the passkey prompt, `deployPendingCredential` before it builds the transaction.
- `forceMethod` is `SubmissionMethod.RELAYER` and no relayer is configured.
- The request to the relayer or the RPC fails, or the relayer reports an error.
- The relayer or the RPC returns no transaction hash or an empty one.
- The RPC answers the send with `TRY_AGAIN_LATER` or `ERROR`. The message names the status and, when the RPC returns it, the result XDR.
- The transaction fails on-chain.
- The transaction confirmed under the returned hash names no ledger number of at least 1, is unavailable, has another hash, or does not contain the built wallet creation exactly once. The credential then stays `PENDING`. A relayer may report a fee bump by its own hash or by its inner transaction's hash; both are accepted.

With either `autoSubmit` value, both methods throw 5003 when the deployer holds no secret key and `deployerSigner` is not set: `createWallet` before the passkey prompt, `deployPendingCredential` before it builds the transaction. A failing `deployerSigner` throws `TransactionException.SigningFailed`; see [Deployer key on a backend](#deployer-key-on-a-backend).

They throw `TransactionException.Timeout` (5004) when the network does not confirm the deployment within 10 status polls, 2 seconds apart. A poll that fails on the network counts as one of them. The method stores the transaction hash in `deploymentTransactionHash` as soon as it knows it. The network may still create the wallet after a failed send request to the RPC. The same holds after a confirmation that times out or a confirmed transaction that fails the check, so these leave the credential `PENDING`. A refusal before the transaction reaches the network, a relayer that gives no answer or no hash, and an on-chain failure mark it `FAILED`. They do so only when no contract exists at its address; otherwise the credential stays unchanged. A deployer refusal that `deployPendingCredential` finds before it builds the transaction leaves the credential unchanged. When a status write fails, the original exception reaches the caller; a call canceled during the write ends with `CancellationException`. The kit keeps its previous connection and session in these cases.

Once the SDK has confirmed and checked the creation, it stores the credential as approved, and the kit holds the new connection. A session save that throws `StorageException.WriteFailed` does not end the call: the result holds that error in `sessionSaveError`, and the next app start may not restore the wallet by itself. A cancellation and any other error of the save throw. A later error leaves that connection and the credential status as they are. A funding error with `autoFund` is in `fundResult`; the credential stays approved. With `autoSubmit = true` and `autoFund = true` both methods read the instance entry of the new wallet and check its code. A refusal throws `WalletException.CodeNotAccepted`, disconnects the kit from the new wallet, and removes its session. See [Code identity](#code-identity).

A call canceled before it starts shows no passkey prompt and reads or stores no credential. If the passkey prompt returns after the app cancels the call, `createWallet` saves the credential as `PENDING` before it throws. A call canceled later does not mark the credential `FAILED` or connect the kit. A call canceled before the approval does not approve the credential. A connection the call has already made stays, unless the code check refuses the wallet. A credential update that has already started may complete, and a submitted transaction stays submitted.

### WebAuthn provider required

```kotlin
// WRONG: calling createWallet() without setting webauthnProvider in config
// Result: throws WebAuthnException.NotSupported
// CORRECT: set config.webauthnProvider to a platform-specific implementation
```

See [smart_accounts_webauthn.md](./smart_accounts_webauthn.md) for platform adapters.

---

## Connecting to a Wallet

`walletOperations.connectWallet(options)` restores a session, prompts WebAuthn, or connects directly with known credentials. It is designed for the two-phase app-launch pattern.

### Signature

```kotlin
// Member of OZWalletOperations. ConnectWalletOptions is nested inside the same class.
suspend fun connectWallet(
    options: ConnectWalletOptions = ConnectWalletOptions()
): ConnectWalletResult?
```

### ConnectWalletOptions

```kotlin
// Nested inside OZWalletOperations. Call site: `OZWalletOperations.ConnectWalletOptions(...)`,
// or add an explicit import:
//   import com.soneso.stellar.sdk.smartaccount.oz.OZWalletOperations.ConnectWalletOptions
data class ConnectWalletOptions(
    val credentialId: String? = null,
    val contractId: String? = null,
    val fresh: Boolean = false,
    val prompt: Boolean = false
)
```

### Decision matrix

| Options | Behavior | Returns |
|---------|----------|---------|
| (default) | Silent session restore | Session or `null` |
| `prompt = true` | Restore session, else WebAuthn | Non-null on success |
| `fresh = true` | Skip session, always WebAuthn | Non-null on success |
| `credentialId` [+ `contractId`] | Skip session restore; WebAuthn unless the record approves the wallet or marks a passkey added on this device; `fresh = true` always prompts | Non-null on success; throws `WalletException.NotFound` if no contract exists there, and `ProvenanceUnverified`, `OwnershipUnverified` or `IndexerBehind` when the wallet cannot be verified |

A verified connect keeps the passkey's `StoredCredential` and stores it as approved (`DEPLOYED` with `birthWasmHash`). Only `deleteCredential` and `clearAll` remove a credential (see [Credential lifecycle](#credential-lifecycle)).

### ConnectWalletResult

A sealed type with two arms. `Connected` means a single contract was resolved and verified (the kit's connected state has been set, and a session has been saved). When the passkey's stored credential approves another wallet, that credential stays unchanged and no session is saved. `Ambiguous` means several addresses derived from the passkey hold a contract, unverified. The connected state has NOT been set, and the caller must let the user pick a contract and reconnect with the chosen `contractId`. That connect verifies the wallet and prompts for the passkey.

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
        val candidates: List<String>   // derived addresses that hold a contract; unverified
    ) : ConnectWalletResult()
}
```

`Ambiguous` is unreachable when `contractId` is supplied to `ConnectWalletOptions`: with a `contractId`, the result on success is `Connected`. That contract must be an address derived from the passkey or the contract its record names.

### Phase 1: silent restore at app launch

```kotlin
val contractId = "CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC"
val kit = OZSmartAccountKit.create(config)

when (val restored = kit.walletOperations.connectWallet()) {
    null -> {
        // Nothing restored: show the Connect button in the UI.
    }
    is ConnectWalletResult.Connected -> {
        println("Reconnected to ${restored.contractId}")
    }
    is ConnectWalletResult.Ambiguous -> { /* unreachable: session supplies contractId */ }
}
```

A silent restore reconnects without a prompt only when the session's credential has a record that approves the session's wallet or marks a passkey added on this device. It still checks the wallet's code, the build stored with the record (`birthWasmHash`) against `acceptedBirthWasmHashes`, and the context rule. A session without such a record stays stored, even when it has expired, and the restore makes no network read. An expired session and a restore refused with `CodeNotAccepted`, `ProvenanceUnverified`, `OwnershipUnverified` or `NotFound` end the session: the kit clears it. Either way the kit ends a connection made with that session's credential and contract, but only while that connection has not changed since the restore began. When that connection changed meanwhile, or the session to clear was replaced, nothing is cleared or emitted. The kit emits `SessionExpired` for an expired session it clears, then `WalletDisconnected` when it ended a connection. Then `connectWallet()` returns `null`, and with `prompt = true` it goes on to the WebAuthn prompt. A failed clear throws the `StorageException`; the connection stays and no event is emitted. A connection the kit holds to another wallet stays.

A connect with a prompt or explicit IDs throws `WalletException.ProvenanceUnverified` when it cannot verify the wallet's creation; `reason` names why, and `reason.isPermanent` whether checking again can succeed. It throws `OwnershipUnverified` when it cannot verify that the passkey controls the wallet, and `CodeNotAccepted` for code outside `acceptedWasmHashes`. These three end the kit's connection to that contract and remove its session. `IndexerBehind` is temporary: retry later.

An unreadable wallet lookup response throws `IllegalArgumentException`. RPC and transport errors propagate as their original types. The stored session stays on these lookup failures.

### Phase 2: user taps Connect

```kotlin
val result = kit.walletOperations.connectWallet(
    OZWalletOperations.ConnectWalletOptions(prompt = true)
)
when (result) {
    null -> { /* unreachable when prompt = true */ }
    is ConnectWalletResult.Connected -> {
        println("Connected: ${result.contractId}")
    }
    is ConnectWalletResult.Ambiguous -> {
        // Show a picker to the user, then call connectWallet again with
        // both credentialId (= result.credentialId) and the chosen contractId.
        showPicker(result.candidates) { chosen ->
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

### Force fresh authentication

Required for sensitive operations (e.g., changing signers):

```kotlin
val fresh = kit.walletOperations.connectWallet(
    OZWalletOperations.ConnectWalletOptions(fresh = true)
)
```

### Direct connect with known credentials

Skips the session restore. The call prompts for the passkey unless the record approves the wallet or marks a passkey added on this device, and always when `fresh = true` is set. The `contractId` must be an address derived from the passkey or the contract its record names. Another address, such as an indexer candidate off those, throws `WalletException.ProvenanceUnverified` (`NOT_DERIVED_ADDRESS`) before any request; a malformed one throws `ValidationException.InvalidAddress`.

```kotlin
val contractId = "CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC"
val direct = kit.walletOperations.connectWallet(
    OZWalletOperations.ConnectWalletOptions(
        credentialId = "Xk3vR8pLq2Tz0bNcY7mWdA",   // Base64URL, no padding
        contractId   = "CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC"
    )
)
// Connected on success. Throws WalletException.NotFound without a contract there, and
// ProvenanceUnverified, OwnershipUnverified or IndexerBehind when the wallet cannot be verified.
```

```kotlin
// WRONG: OZWalletOperations.ConnectWalletOptions(contractId = "CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC")  — contractId alone throws
// CORRECT: contractId must be paired with credentialId
```

### Contract lookup order for connectWallet

When `credentialId` is provided (or after WebAuthn), the SDK resolves and verifies the wallet:

1. **Named or stored contract**. The target is the `contractId` option, else
   the contract the passkey's stored record names. A `contractId` must be an
   address derived from the passkey or that record's contract; another
   throws `WalletException.ProvenanceUnverified` (`NOT_DERIVED_ADDRESS`)
   before any request.
2. **Derived addresses**. Without either, the SDK reads the passkey's derived
   addresses, one for the configured deployer and one for each
   `acceptedDeployers` entry. None holding a contract throws
   `WalletException.NotFound`, one is the target, and several return
   `ConnectWalletResult.Ambiguous(credentialId, candidates)` with those
   addresses, unverified; connection state is NOT set. A passkey added to
   another wallet connects after `confirmPasskeySigner` on this device. RPC /
   network errors propagate as their original types.
3. **Verification**. The SDK checks the target's code and the passkey's
   context rule (rule 0 for the creating passkey), which must be unexpired
   and hold the passkey's signer exactly once. When the record approves the
   wallet or marks a passkey added on this device, the SDK checks the build
   stored with it (`birthWasmHash`) against `acceptedBirthWasmHashes`.
   Otherwise it verifies the wallet's creation, with this passkey as its
   single constructor signer, and a passkey assertion. It reads the creation
   by the stored transaction hash or the creation transaction the indexer
   names, from the RPC, then from Horizon (`horizonUrl`). An assertion from a prompt or `fresh = true` is always
   verified. A `FAILED` record whose contract is not on-chain throws
   `WalletException.NotFound` with a message that suggests
   `deployPendingCredential()` or `deleteCredential()`.
4. **Record**. A verified connect stores the record as approved and saves the
   session. When the passkey's approved record names another wallet, that
   record stays and the connect saves no session.

Every connect checks the code of the contract with the instance entry the on-chain verification read, so the check adds no RPC request. A refusal throws `WalletException.CodeNotAccepted` before the kit connects. It removes the stored session when that session names the refused contract, and disconnects the kit and emits `WalletDisconnected` only when the kit is connected to that contract. See [Code identity](#code-identity).

### Headless connect (no passkey)

`connectToContract(contractId)` binds the kit to an existing smart account by contract address alone — no WebAuthn ceremony, no credential, no persisted session. It validates the C-address, verifies the contract exists on-chain, clears any saved session, sets the connected state with a null credential, and emits `SmartAccountEvent.HeadlessConnected`. Intended for backends and autonomous signers (e.g. a reference agent holding an Ed25519 key) that operate through the multi-signer / external-signer pipeline.

```kotlin
// Member of OZWalletOperations.
suspend fun connectToContract(contractId: String): String   // returns the connected contract id
```

```kotlin
val contractId = kit.walletOperations.connectToContract("CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC")
// kit.isConnected == true, kit.isHeadless == true, kit.credentialId == null
```

A headless connection sets `isHeadless` (`contractId != null && credentialId == null`). Use it to tell a headless connection (`isConnected == true`, no credential) apart from no connection at all; `credentialId` is null in this state.

**Operating boundary.** A headless connection is usable ONLY through the multi-signer / external-signer pipeline — calls made with a non-empty `selectedSigners`. The single-passkey signing paths reject it with `WalletException.HeadlessConnection`, because they need a passkey credential to produce a WebAuthn signature and a headless connection holds none:

- `transactionOperations.submit`, `executeAndSubmit`, `transfer`, `contractCall`, `adminContractCall`
- any manager operation (signer / context-rule / policy) left at the default empty `selectedSigners`

`fundWallet` is the exception: on testnet it signs with a temporary Friendbot keypair and never routes through the single-passkey submit path, so it works headlessly.

```kotlin
// WRONG: after connectToContract(...), kit.transactionOperations.transfer(...)  — throws WalletException.HeadlessConnection
// CORRECT: route through the multi-signer pipeline with a non-empty selectedSigners
//   (see smart_accounts_policies.md → Multi-Signer Operations)
```

Throws `ValidationException.InvalidAddress` if `contractId` is not a valid C-address, `WalletException.NotFound` if no contract instance exists at that address; an unreadable lookup response throws `IllegalArgumentException`. RPC and transport errors propagate as their original types.

`connectToContract` checks the code of the contract with the instance entry of the on-chain check. A refusal throws `WalletException.CodeNotAccepted` before the kit connects, and the saved session of another wallet stays.

---

## Standalone Passkey Authentication

`authenticatePasskey` runs a WebAuthn ceremony without connecting the kit. Use it to sign a challenge of your own and for multi-signer authorization. The result is no proof for `connectWallet`, which runs its own assertion; to connect with one prompt, call `connectWallet(ConnectWalletOptions(prompt = true))`.

```kotlin
// Member of OZWalletOperations. Call via `kit.walletOperations.authenticatePasskey(...)`.
suspend fun authenticatePasskey(
    challenge: ByteArray? = null,
    credentialIds: List<String>? = null
): AuthenticatePasskeyResult
```

```kotlin
data class AuthenticatePasskeyResult(
    val credentialId: String,         // Base64URL, no padding
    val signature: WebAuthnSignature, // normalized (DER decoded to compact r||s, low-S)
    val publicKey: ByteArray          // 65 bytes if credential is in local storage; empty otherwise
)
```

To connect a wallet, call `connectWallet` with `prompt` set. It restores a session without a prompt when it can and prompts otherwise, then verifies the wallet and the passkey. It returns `Ambiguous` only when no stored credential names the wallet and several derived addresses hold one. Those candidates are unverified; the connect with the chosen one prompts again unless this device approved that wallet or added the passkey to it:

```kotlin
val result = kit.walletOperations.connectWallet(
    OZWalletOperations.ConnectWalletOptions(prompt = true)
)
```

---

## Signer Types

Smart-account signers are a sealed hierarchy in `com.soneso.stellar.sdk.smartaccount.core`:

```kotlin
sealed class SmartAccountSigner {
    abstract fun toScVal(): SCValXdr
    abstract val uniqueKey: String
}
```

### DelegatedSigner

A Stellar address that authorizes through Soroban's native `require_auth`. No verifier contract. The type holds a G or C address, so a contract delegate already on a wallet is read as stored. The kit adds only G addresses: `addDelegated`, `addContextRule` and the signing pipelines refuse a contract delegate, because it can let anyone authorize the account (GHSA-jpg9-m7w4-c7wc).

```kotlin
data class DelegatedSigner(val address: String) : SmartAccountSigner()
```

```kotlin
val accountSigner  = DelegatedSigner("GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ")
```

On-chain SCVal representation:

```text
Vec([Symbol("Delegated"), Address(address)])
```

Validation: constructor throws `ValidationException.InvalidAddress` if the address is neither a valid Ed25519 public key nor a valid contract address.

### ExternalSigner

A verifier contract + key-data bytes. Use this for passkeys and Ed25519 keys.

```kotlin
data class ExternalSigner(
    val verifierAddress: String,    // must be a C-address
    val keyData: ByteArray
) : SmartAccountSigner()
```

On-chain SCVal representation:

```text
Vec([Symbol("External"), Address(verifierAddress), Bytes(keyData)])
```

Do not construct `ExternalSigner` directly for passkeys — use the `webAuthn` factory, which assembles `keyData` correctly.

### ExternalSigner.webAuthn (factory)

```kotlin
// Factory on the companion object — NOT a subclass and NOT a constructor
val signer: ExternalSigner = ExternalSigner.webAuthn(
    verifierAddress = "CCJZ5DGASBWQXR5MPFCJXMBI333XE5U3FSJTNQU7RIKE3P5GN2K2WYD5",           // WebAuthn verifier contract
    publicKey = secp256r1PublicKey,            // 65 bytes, uncompressed (0x04 prefix + X + Y)
    credentialId = credentialIdBytes           // raw bytes (NOT Base64URL-encoded here)
)
```

```kotlin
// WRONG: ExternalSigner.WebAuthn(...)  — no such PascalCase variant (not a sealed subclass)
// CORRECT: ExternalSigner.webAuthn(...) — camelCase factory on companion object

// WRONG: publicKey.size == 33  — that is the compressed format, not accepted
// CORRECT: publicKey.size == 65 and publicKey[0] == 0x04.toByte()

// WRONG: credentialId = Util.base64urlDecode(...).let { String(it) }  — NOT a string
// CORRECT: credentialId is the raw ByteArray as returned by the WebAuthn ceremony
```

The factory validates the key size (`SmartAccountConstants.SECP256R1_PUBLIC_KEY_SIZE = 65`) and the uncompressed prefix (`0x04`). The stored `keyData` is `publicKey || credentialId`.

### ExternalSigner.ed25519 (factory)

```kotlin
val signer: ExternalSigner = ExternalSigner.ed25519(
    verifierAddress = "CDEF5678...",  // Ed25519 verifier contract
    publicKey = ed25519PublicKey      // 32 bytes
)
```

The factory validates `publicKey.size == 32` (`SmartAccountConstants.ED25519_PUBLIC_KEY_SIZE`). No credential ID suffix — `keyData` is the 32-byte public key.

### SmartAccountBuilders (factory helpers)

`SmartAccountBuilders` offers the same factories with type-safe names plus inspection helpers:

```kotlin
// wallet: the CreateWalletResult of createWallet. publicKey32: a 32-byte Ed25519 public key,
// from getPublicKey() of a KeyPair. otherSigner and listOfSigners: signers your app holds.
val delegated = SmartAccountBuilders.createDelegatedSigner("GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ")
val passkey   = SmartAccountBuilders.createWebAuthnSigner(
    webauthnVerifierAddress = "CCJZ5DGASBWQXR5MPFCJXMBI333XE5U3FSJTNQU7RIKE3P5GN2K2WYD5",
    publicKey = wallet.publicKey,
    credentialId = Util.base64urlDecode(wallet.credentialId)
)
val ed25519Signer = SmartAccountBuilders.createEd25519Signer("CAQCCIRDEQSSMJZIFEVCWLBNFYXTAMJSGM2DKNRXHA4TUOZ4HU7D7V6Z", publicKey32)

// Inspection
val isPasskey: Boolean = SmartAccountBuilders.isExternalSigner(passkey)
val credId: ByteArray? = SmartAccountBuilders.getCredentialIdFromSigner(passkey)
val credIdStr: String? = SmartAccountBuilders.getCredentialIdStringFromSigner(passkey) // Base64URL
val pubKey: ByteArray? = SmartAccountBuilders.getPublicKeyFromSigner(passkey) // 65B for a WebAuthn signer; null for Ed25519 and delegated signers
// describeSignerType is deprecated: map signer types to display labels in your app

// Matching
val matches = SmartAccountBuilders.signerMatchesCredentialId(passkey, "base64url-id")
val same    = SmartAccountBuilders.signersEqual(passkey, otherSigner)
val unique  = SmartAccountBuilders.collectUniqueSigners(listOfSigners)
```

### Signer constants

```kotlin
SmartAccountConstants.ED25519_PUBLIC_KEY_SIZE     // 32
SmartAccountConstants.SECP256R1_PUBLIC_KEY_SIZE   // 65
SmartAccountConstants.UNCOMPRESSED_PUBKEY_PREFIX  // 0x04.toByte()
```

---

## Transactions

`kit.transactionOperations` handles token transfers and arbitrary contract calls for the connected smart account. Every state-changing operation runs a WebAuthn ceremony to sign authorization entries.

Every signing operation with an authorization entry of the smart account reads the instance entry once and checks the code before the kit asks a signer. The multi-signer methods do the same. An unaccepted hash and an account without WASM code throw `WalletException.CodeNotAccepted`. An instance entry the RPC does not return throws `TransactionException.SigningFailed` with `Transaction signing failed: Smart account <contractId> has no contract instance entry, so its code cannot be checked before signing`. Signing never falls back to the legacy digest.

### TransactionResult

```kotlin
data class TransactionResult(
    val success: Boolean,
    val hash: String? = null,
    val ledger: UInt? = null,
    val error: String? = null
)
```

### transfer

SEP-41 compatible token transfer (XLM via SAC, any Soroban token).

```kotlin
suspend fun transfer(
    tokenContract: String,       // C-address of the token contract
    recipient: String,           // G-address or C-address
    amount: String,              // decimal string — converted to the token's base units
    decimals: Int? = null,       // token scale; null fetches the token's decimals() on-chain
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

```kotlin
val amount = "100"
val result = kit.transactionOperations.transfer(
    tokenContract = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC", // native SAC
    recipient     = "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ",
    amount        = "10.5"
)

if (result.success) {
    println("Hash: ${result.hash}, ledger: ${result.ledger}")
} else {
    println("Failed: ${result.error}")
}
```

```kotlin
// WRONG: amount = 10  — must be a String
// CORRECT: amount = "10"  — decimal string with up to `decimals` fractional places
// WRONG: amount = "10500000"  — that would be 10.5 million XLM, not 10.5 XLM
// CORRECT: amount = "10.5"  — SDK converts to the token's base units automatically
// TIP: pass decimals = 7 for XLM/SAC to skip the on-chain decimals() lookup
// WRONG: transfer to self  — throws ValidationException
// CORRECT: recipient must differ from the smart account's contractId
```

To fetch a token's scale once and reuse it: `kit.transactionOperations.fetchTokenDecimals(tokenContract)` (suspend; throws `TransactionException.SimulationFailed` if the contract does not return a valid u32).

`transfer` throws `WalletException.NotConnected` when no wallet is connected. `ValidationException.InvalidAddress` for bad recipient or token contract, `ValidationException.InvalidAmount` for invalid amount, `ValidationException.InvalidInput` when the simulated token call holds a wallet change (see [adminContractCall](#admincontractcall)), `TransactionException.*` for simulation/submission failures, `WebAuthnException.*` for biometric cancellation.

### contractCall

Calls an arbitrary function on an external contract, authorized by the smart account. The auth context is `CallContract(target)`, which a rule for the target or a Default rule matches.

`contractCall` refuses wallet changes, including changes nested in the simulated authorization tree. Submit the wallet function directly through [adminContractCall](#admincontractcall), under its admin signing rules.

The single-signer methods sign only the connected wallet's authorization entries. A simulated entry for another address, such as a G account that must authorize the call too, throws `ValidationException.InvalidInput` (7003) before any signing prompt.

```kotlin
suspend fun contractCall(
    target: String,                    // C-address of target contract
    targetFn: String,                  // function name
    targetArgs: List<SCValXdr> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Example — approve a token spender:

```kotlin
import com.soneso.stellar.sdk.Address

val args = listOf(
    Scv.toAddress(Address(smartAccountId).toSCAddress()),    // from
    Scv.toAddress(Address(spenderContract).toSCAddress()),   // spender
    // amountToBaseUnits(amount: String, decimals: Int): BigInteger — rejects negative
    // amounts and decimals > 38 (ValidationException.InvalidAmount)
    Scv.toInt128(OZTransactionOperations.amountToBaseUnits("100", decimals = 7)),  // amount as i128
    Scv.toUint32(720u)                                       // expiration ledger
)

val result = kit.transactionOperations.contractCall(
    target = tokenContract,
    targetFn = "approve",
    targetArgs = args
)
```

`ResolveContextRuleIds` is a typealias for `suspend (entry, index) -> List<UInt>`. Used to disambiguate which context rule authorizes an auth entry when multiple match — see [smart_accounts_policies.md](./smart_accounts_policies.md).

### adminContractCall

Signs a wallet change. A wallet change is a call to one of eleven functions of the connected smart account, at any depth of an authorization entry of the smart account. The functions are `execute`, `upgrade`, `add_policy`, `remove_policy`, `add_signer`, `remove_signer`, `add_context_rule`, `remove_context_rule`, `batch_add_signer`, `update_context_rule_name`, `update_context_rule_valid_until`.

```kotlin
suspend fun adminContractCall(
    target: String,                    // C-address; the smart account for a wallet change
    targetFn: String,
    targetArgs: List<SCValXdr> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

The methods of the generic signing path refuse a wallet change: `contractCall`, `transfer`, `submit`, `fundWallet`, `multiSignerContractCall`, `multiSignerTransfer`, and `submitWithMultipleSigners`. The refusal covers a call the app passes and a call the simulation shows inside the submitted call. It comes after the simulation and before the kit signs anything, as `ValidationException.InvalidInput` (code 7003) with this message:

```text
Refusing a smart-account mutation on a generic signing path. Use the dedicated admin signing method.
```

The admin signing path signs a wallet change. Pick the method by the change:

- Signers, policies, context rules: the methods of `kit.signerManager`, `kit.policyManager`, and `kit.contextRuleManager`, with `selectedSigners` for several signers.
- `execute`: `executeAndSubmit`, or `multiSignerExecuteAndSubmit` for several signers. Both sign with `execute` as the one wallet change of the authorization entry. Passing the connected wallet as `target` fails simulation with `TransactionException.SimulationFailed` (5001), because Soroban prohibits contract re-entry. Use the manager method, or submit the wallet function directly through `adminContractCall` or `multiSignerAdminContractCall`.
- A function no manager builds, such as `upgrade` or `batch_add_signer`: `adminContractCall`, or [multiSignerAdminContractCall](./smart_accounts_policies.md#multisigneradmincontractcall) for several signers.

On the admin path, each authorization entry of the smart account holds at most one wallet change, at the root of its invocation tree. That root equals the submitted call byte for byte. The kit signs an entry without a wallet change as on the generic path. A nested or repeated wallet change, and a root that differs from the submitted call, throw `ValidationException.InvalidInput` (7003) with one of these messages:

```text
Refusing nested or multiple smart-account mutations in one authorization tree.
The admin authorization root does not match the transaction host function.
```

The contract function is `upgrade(new_wasm_hash: BytesN<32>, operator: Address)`. `acceptedWasmHashes` must list the hash, and the operator must be the smart account itself. The kit connects only to wallets whose code is in that list ([Code identity](#code-identity)), so another hash throws this message, `<hex>` in lowercase:

```text
newWasmHash <hex> is not in `acceptedWasmHashes`, so the SDK would refuse to connect to the wallet after the upgrade
```

In this example, `kit` has a passkey connection to the wallet. `newWasmHash` is an app-supplied 32-byte `ByteArray` that identifies WASM already uploaded and available on the configured network, and the kit's `acceptedWasmHashes` lists its hexadecimal string:

```kotlin
val walletId = kit.contractId!!
val upgradeArgs = listOf(
    Scv.toBytes(newWasmHash),                          // new_wasm_hash: BytesN<32>
    Scv.toAddress(Address(walletId).toSCAddress())     // operator: the wallet itself
)

// WRONG: kit.transactionOperations.contractCall(target = walletId, targetFn = "upgrade", targetArgs = upgradeArgs)
// Result: ValidationException.InvalidInput (7003) with the generic-path message above
// CORRECT:
val result = kit.transactionOperations.adminContractCall(
    target = walletId,
    targetFn = "upgrade",
    targetArgs = upgradeArgs
)
```

`kit.externalSigners.signAuthEntry` and `signEd25519AuthDigest` produce signatures, and `SmartAccountAuth.signAuthEntry` and `SmartAccountAuth.addRawSignatureMapEntry` attach a supplied signature or map entry. None of the four checks whether the entry changes the smart account; the signing pipelines of the kit make that check.

### executeAndSubmit

Like `contractCall`, but routes through the smart account contract's `execute(target, target_fn, target_args)` entry point. Use this when the target contract should see the smart account as the invoker via `execute`, not via `require_auth`.

```kotlin
suspend fun executeAndSubmit(
    target: String,
    targetFn: String,
    targetArgs: List<SCValXdr> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

`executeAndSubmit` signs on the admin path with `execute` as the one wallet change of the authorization entry; see [adminContractCall](#admincontractcall), which also covers the connected wallet as `target`.

### submit

Escape hatch for arbitrary host functions. `submit` signs on the generic path that `transfer` and `contractCall` use, so it refuses a wallet change (see [adminContractCall](#admincontractcall)). Use `submit` directly when the host function is not `InvokeContract` (e.g., `CreateContract`, `UploadContractWasm`) or when you need to hand-craft auth entries.

```kotlin
suspend fun submit(
    hostFunction: HostFunctionXdr,
    auth: List<SorobanAuthorizationEntryXdr>,
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

The SDK simulates the host function, signs auth entries whose address matches the connected smart account, re-simulates, and submits. `auth` has no default — pass `emptyList()` in most cases; simulation produces the entries. Supplied entries go into the first simulation. The SDK submits the entries the simulation returns and signs those of the connected smart account.

Example — shape of the call for a non-`InvokeContract` host function (CreateContract, UploadWasm):

```kotlin
// submit() accepts any HostFunctionXdr — useful for CreateContract, UploadWasm,
// or hand-crafted InvokeHostFunction that transfer/contractCall don't cover.
val result = kit.transactionOperations.submit(
    hostFunction = myHostFunctionXdr,   // build via InvokeHostFunctionOperation helpers — see xdr.md
    auth = emptyList()                  // or pre-built SorobanAuthorizationEntry list
)
```

See [xdr.md](./xdr.md) for constructing `HostFunctionXdr` values.

### fundWallet

Post-deploy testnet top-up helper. Generates a throw-away keypair, funds it via Friendbot, and transfers the balance (minus `OZConstants.FRIENDBOT_RESERVE_XLM`, currently 5 XLM) to the connected smart account via the native SAC contract. Works only on testnet: on other networks it throws `TransactionException.SubmissionFailed` (5003) before any request. The transfer goes through the RPC even with a relayer configured, and the temporary account pays the fee. `forceMethod = SubmissionMethod.RELAYER` sends it through the relayer, which refuses it when it sponsors only smart account wallet calls.

```kotlin
suspend fun fundWallet(
    nativeTokenContract: String,              // XLM SAC C-address
    forceMethod: SubmissionMethod? = null
): String                                     // returned amount as decimal XLM string
```

Use this after `createWallet(autoSubmit = true, autoFund = false)` when you want to defer funding, or to top up an existing wallet during development. `createWallet(autoFund = true, nativeTokenContract = ...)` internally calls this.

```kotlin
// WRONG: kit.transactionOperations.fundWallet()  — native SAC is required
// CORRECT:
val amount = kit.transactionOperations.fundWallet(
    nativeTokenContract = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC"
)
println("Funded $amount XLM")
```

Throws `WalletException.NotConnected` if no wallet is connected, `ValidationException.InvalidAddress` for an invalid SAC address, `ValidationException.InvalidInput` when the simulated transfer through `nativeTokenContract` holds a wallet change (see [adminContractCall](#admincontractcall)), and `TransactionException.*` for Friendbot or submission failures.

### SubmissionMethod

The kit auto-selects the submission method: relayer if `relayerUrl` is configured, otherwise direct Soroban RPC. Override with `forceMethod`. [fundWallet](#fundwallet) uses the RPC unless forced. The RPC route needs your own funded `deployerKeypair`, which sources and pays the transaction. The shared default deployer (no `deployerKeypair`, or the same keypair set) and a `deployerSigner` never source a transaction. With them, every submitting method apart from `fundWallet` throws `TransactionException.SubmissionFailed` (5003) without a relayer or with `forceMethod = SubmissionMethod.RPC`, before any prompt or request.

```kotlin
enum class SubmissionMethod { RELAYER, RPC }

// Force direct RPC even if relayer is configured (needs an own funded deployerKeypair)
val result = kit.transactionOperations.transfer(
    tokenContract = tokenId,
    recipient = to,
    amount = "10",
    forceMethod = SubmissionMethod.RPC
)

// Force RELAYER when no relayer is configured → throws TransactionException.SubmissionFailed
```

### Relayer modes

When a relayer is configured, the SDK picks between two submission modes based on the auth entries returned by simulation:

- **Mode 1** (host function + auth): used when all auth entries are `Address` credentials. Relayer builds the envelope and pays.
- **Mode 2** (signed XDR): used when any auth entry is `source_account` (Void) credentials. SDK signs the envelope with the deployer keypair, relayer fee-bumps. The shared default deployer and a `deployerSigner` refuse this with 5003 after the simulation, before signing; set your own funded `deployerKeypair`.

A relayer you run must return the hash of the transaction it submits (for a fee bump, of the fee bump transaction): a wallet deployment looks up its confirmation under it. See [Failures](#failures).

**Trust model.** The relayer receives the signed envelope (or host function + auth entries) and submits it on the user's behalf. It **cannot steal funds** because signatures are bound to the auth payload. It **can** see every transaction in plaintext, censor/drop/delay submissions, and reorder relative to other clients. For mainnet:

- Use a relayer you operate or whose operator you trust contractually.
- Require HTTPS with certificate validation; enable pinning where the platform allows.
- Never log or expose the relayer URL in public client code bundled with write access tokens.
- Prefer submission via direct RPC (`forceMethod = SubmissionMethod.RPC`) for high-value transfers when your own funded `deployerKeypair` can pay the fee.

### Transaction lifecycle

Each `transfer` / `contractCall` / `executeAndSubmit` call simulates, prompts WebAuthn once per matching auth entry (usually one per transaction), re-simulates, submits, then polls (30 × 3 s for transaction methods; 10 × 2 s for deploy).

---

## Credential Management

`kit.credentialManager` manages local credential storage. Credentials are WebAuthn passkeys with metadata about deployment state and usage.

### StoredCredential

```kotlin
data class StoredCredential(
    val credentialId: String,                // Base64URL, no padding
    val publicKey: ByteArray,                // 65 bytes (uncompressed secp256r1)
    val contractId: String? = null,
    val deploymentStatus: CredentialDeploymentStatus = CredentialDeploymentStatus.PENDING,
    val deploymentError: String? = null,
    val createdAt: Long = currentTimeMillis(),
    val lastUsedAt: Long? = null,
    val nickname: String? = null,
    val isPrimary: Boolean = false,
    val transports: List<String>? = null,    // "usb" | "nfc" | "ble" | "internal" | "hybrid"
    val deviceType: String? = null,          // "singleDevice" | "multiDevice"
    val backedUp: Boolean? = null,
    val deploymentTransactionHash: String? = null, // creation or addition hash, stored as soon as known
    val contextRuleId: UInt? = null,  // rule holding an added or confirmed passkey; null for the creating one
    val birthWasmHash: String? = null // build the wallet was created with; set once this device verified it
)
```

```kotlin
enum class CredentialDeploymentStatus { PENDING, FAILED, DEPLOYED, OCCUPIED }
// DEPLOYED: this device verified the wallet; the record holds birthWasmHash.
// OCCUPIED: the address holds a wallet created with a build, deployer, constructor signer or
//           policy map the config does not accept.
```

### Credential lifecycle

```text
pending  --[confirmed creation, verified connect, or the signer of an added passkey found]--> deployed (approved)
pending  --[failure before sending, or on-chain failure at an empty address or without the added signer]--> failed
pending  --[sent creation or addition with unknown outcome]--> pending (deploymentTransactionHash set)
pending  --[sync finds a creation the config does not accept at the address]--> occupied (deploymentError set)
occupied --[sync verifies the creation and reads context rule 0]--> pending
failed   --[sync verifies the creation and reads context rule 0]--> pending
failed   --[the signer of an added passkey found]--> deployed
any      --[confirmPasskeySigner]--> deployed
any      --[deleteCredential, when sync returns false or birth is permanently uncheckable]--> deleted from storage
```

`createWallet` must store the new credential: when that write fails, the call throws before it builds the transaction. Recording a failed or unknown deployment outcome is best effort, so a `FAILED` credential can belong to a deployed wallet. A transaction you submit yourself changes nothing in storage: the credential keeps its status until a `connectWallet` call for its credential ID, or `sync`, verifies the wallet. Reconnection is via sessions (short-term) or a passkey connect, which finds the wallet at the passkey's derived addresses and verifies it. The public key stays on-chain as part of the context rule signers.

### Common operations

```kotlin
val contractId = "CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC"
// Save or replace (no deployment metadata). Throws CredentialException.AlreadyExists for an
// approved record. The ID must be base64url (stored unpadded), the key a P-256 point on the curve.
// publicKey65: the 65-byte uncompressed secp256r1 public key from the passkey registration
val cred: StoredCredential = kit.credentialManager.saveCredential(
    credentialId = "Xk3vR8pLq2Tz0bNcY7mWdA",
    publicKey    = publicKey65,
    nickname     = "MacBook Touch ID",
    contractId   = "CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC"
)

// Lookup. Read a credential from createWallet or deployPendingCredential with autoSubmit = false
// by its ID.
val found: StoredCredential? = kit.credentialManager.getCredential("Xk3vR8pLq2Tz0bNcY7mWdA")
val all:   List<StoredCredential> = kit.credentialManager.getAllCredentials()
val byContract: List<StoredCredential> =
    kit.credentialManager.getCredentialsByContract("CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC")
// Credentials of the wallet the kit is connected to: after a call with autoSubmit = false,
// that is still the previous wallet, not the new one.
val forCurrent: List<StoredCredential> = kit.credentialManager.getForConnectedWallet()
val pending:    List<StoredCredential> = kit.credentialManager.getPendingCredentials()

// Update
kit.credentialManager.updateNickname("Xk3vR8pLq2Tz0bNcY7mWdA", "MacBook Pro Touch ID")

// Delete. Refuses with CredentialException.Invalid (cause: the check's error) when sync returns
// true, or when the check throws anything but ProvenanceUnverified with a permanent reason
// (reason.isPermanent). A false result permits deletion; it does not prove that the passkey
// has no authority over the wallet.
// An unreadable record throws StorageException.ReadFailed; clearAll() removes it.
kit.credentialManager.deleteCredential("Xk3vR8pLq2Tz0bNcY7mWdA")

// Bulk clear (irreversible)
kit.credentialManager.clearAll()
```

### Syncing with on-chain state

`sync` and `syncAll` reconcile local storage against the chain. Essential for apps that may be killed mid-deployment:

```kotlin
val deployed: Boolean = kit.credentialManager.sync("Xk3vR8pLq2Tz0bNcY7mWdA")
// true  -> the passkey controls its wallet: for the creating passkey, rule 0 holds it, and an
//          unapproved record's creation verifies first; for an added passkey, its stored rule
//          holds it, which approves the record
// false -> otherwise; sync may mark the record OCCUPIED or FAILED. The record stays. A false
//          result permits deletion; it does not prove that the passkey has no authority over
//          the wallet.
// Once an unapproved record's creation verifies and rule 0 is read, an OCCUPIED or FAILED
// record returns to PENDING, also when sync returns false.
// Throws ProvenanceUnverified, IndexerBehind, SimulationFailed or ValidationException; the
// record stays unchanged.

val summary: SyncResult = kit.credentialManager.syncAll()
println("Deployed: ${summary.deployed}, pending: ${summary.pending}, failed: ${summary.failed}")
// A credential whose sync throws is ERROR in summary.outcomes, with its error in summary.errors,
// and is counted in no count.
```

```kotlin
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

`occupied` counts credentials whose address holds a wallet created outside the accepted configuration. `signerAbsent` counts `DEPLOYED` credentials whose context rule does not hold the passkey or has expired, or whose wallet is absent. `notApplicable` counts credentials without a context rule ID whose contract is no derived address of the passkey.

### Storage adapter

`config.storage` defaults to `InMemoryStorageAdapter` (non-persistent). Production apps implement `StorageAdapter` using platform storage — see [smart_accounts_webauthn.md](./smart_accounts_webauthn.md) for Keychain, SharedPreferences, localStorage patterns.

---

## External Signer Manager

`OZExternalSignerManager` is the kit-owned front door for all external (non-passkey) signers, accessed as `kit.externalSigners` (always non-null). The multi-signer pipeline routes every `SelectedSigner.Wallet` (G-address) and `SelectedSigner.Ed25519` signing through it. It handles two signer kinds, each with two custody models:

| Signer kind | In-memory custody (SDK holds the key) | Adapter custody (SDK never sees the key) |
|---|---|---|
| Wallet / G-address | `kit.externalSigners.addFromSecret("S...")` at runtime | `config.externalWallet` (`ExternalWalletAdapter`) at kit construction |
| Ed25519 external | `kit.externalSigners.addEd25519FromRawKey(rawBytes, verifierAddress)` at runtime | `config.externalEd25519Adapter` (`OZExternalEd25519SignerAdapter`) at kit construction |

Resolution precedence differs by kind: a wallet (G-address) slot resolves to the in-memory keypair first, then the adapter; an Ed25519 slot resolves to the adapter first, then the in-memory key. A slot registered under both models follows this per-kind order.

```kotlin
// WRONG: kit.externalSignerManager  — no such property
// CORRECT: kit.externalSigners  — non-null, kit-owned
val mgr = kit.externalSigners
```

The four registration paths:

```kotlin
val config = OZSmartAccountConfig.builder(rpcUrl, networkPassphrase, wasmHash, verifier)
    .externalWallet(myWalletAdapter)           // wallet adapter custody (model 1)
    .externalEd25519Adapter(myHardwareAdapter) // Ed25519 adapter custody (model 1)
    .build()
val kit = OZSmartAccountKit.create(config)

// Wallet in-memory custody (model 2): register a secret seed at runtime
val gAddress = kit.externalSigners.addFromSecret("SCZANGBA5YHTNYVVV4C3U252E2B6P6F5T3U6MM63WBSBZATAQI3EBTQ4")

// Ed25519 in-memory custody (model 2): register a raw 32-byte seed at runtime
val ed25519PublicKey = kit.externalSigners.addEd25519FromRawKey(
    secretKeyBytes = rawSeedBytes,   // exactly 32 bytes
    verifierAddress = "CAYDAMBQGAYDAMBQGAYDAMBQGAYDAMBQGAYDAMBQGAYDAMBQGAYDBWBA"
)
```

Relationship to `ExternalWalletAdapter`: the adapter is the *interface* a wallet provider implements (connect / signAuthEntry / canSignFor). The kit-owned manager composes the adapter supplied via `config.externalWallet`; it does not implement the interface. The adapter discussion under [Multi-Signer Operations in smart_accounts_policies.md](./smart_accounts_policies.md#multi-signer-operations) covers the interface itself.

### Standalone construction (advanced)

The multi-signer pipeline always uses `kit.externalSigners`. Construct a manager directly only for advanced use outside a kit.

```kotlin
class OZExternalSignerManager(
    private val networkPassphrase: String,
    private val walletAdapter: ExternalWalletAdapter? = null,
    private val ed25519Adapter: OZExternalEd25519SignerAdapter? = null
)
```

- `networkPassphrase` — forwarded to the adapter's `signAuthEntry` via `SignAuthEntryOptions.networkPassphrase`.
- `walletAdapter` — backs the wallet (G-address) custody model. When null, only keypair signers are supported.
- `ed25519Adapter` — backs the Ed25519 adapter custody model.

### ExternalSignerInfo and ExternalSignerType

```kotlin
data class ExternalSignerInfo(
    val address: String,                     // G-address
    val type: ExternalSignerType,
    val walletName: String? = null,          // only for WALLET
    val walletId: String? = null             // only for WALLET
)

enum class ExternalSignerType { KEYPAIR, WALLET }
```

### addFromSecret

Adds an Ed25519 secret key as an in-memory signer. The `KeyPair` is never persisted — it lives only for the life of the manager.

```kotlin
suspend fun addFromSecret(secretKey: String): String    // returns derived G-address
```

```kotlin
val address = kit.externalSigners.addFromSecret("SCZANGBA5YHTNYVVV4C3U252E2B6P6F5T3U6MM63WBSBZATAQI3EBTQ4")
```

```kotlin
// WRONG: addFromSecret("GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ")  — secret keys are S-addresses, not G-addresses
// CORRECT: addFromSecret("S...")  — Stellar secret seed
```

Keypair signers take precedence over wallet signers with the same G-address. Throws `SignerException.Invalid` on an invalid seed.

### canSignFor / get / getAll / hasSigners

Query methods. `canSignFor` checks keypair signers first (O(1)), then delegates to `walletAdapter.canSignFor`. `getAll` returns keypair signers followed by wallet signers, deduplicated by address (keypair wins).

```kotlin
suspend fun canSignFor(address: String): Boolean
suspend fun get(address: String): ExternalSignerInfo?   // null if no signer for the address
suspend fun getAll(): List<ExternalSignerInfo>
suspend fun hasSigners(): Boolean                       // any keypair or connected wallet
val hasWalletAdapter: Boolean
```

```kotlin
if (kit.externalSigners.canSignFor("GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ")) {
    val info = kit.externalSigners.getAll().first { it.address == "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ" }
    println("Type: ${info.type}, wallet: ${info.walletName ?: "n/a"}")
}
```

### signAuthEntry

Signs a Base64-encoded `HashIDPreimage::SorobanAuthorization` XDR with the signer for `address`. Keypair signers sign locally (SHA-256 hash the preimage, Ed25519-sign); wallet signers delegate to `ExternalWalletAdapter.signAuthEntry`.

```kotlin
suspend fun signAuthEntry(
    address: String,
    authEntry: String                                    // Base64 HashIDPreimage XDR
): SignAuthEntryResult

data class SignAuthEntryResult(
    val signedAuthEntry: String,                         // Base64 raw 64-byte Ed25519 signature
    val signerAddress: String? = null
)
```

```kotlin
// WRONG: authEntry = hexPreimage  — must be Base64, not hex
// CORRECT: authEntry = base64 of the HashIDPreimage::SorobanAuthorization XDR
// WRONG: signedAuthEntry is DER  — it is a raw 64-byte Ed25519 signature, Base64-encoded
// CORRECT: decode with Base64 and you get the 64-byte r||s signature
```

Throws `SignerException.NotFound` if no signer matches the address, or `TransactionException.SigningFailed` on a signing error.

### Ed25519 methods

Ed25519 external signers are keyed by the tuple `(verifierAddress, publicKey)`, matching the on-chain `External(verifier, keyData)` signer slot.

```kotlin
// Register an in-memory key (raw 32-byte seed, NOT an S-strkey). Returns the derived public key.
suspend fun addEd25519FromRawKey(secretKeyBytes: ByteArray, verifierAddress: String): ByteArray

// Pure getter: true when the adapter OR the in-memory registry can sign for the slot.
fun canSignEd25519For(verifierAddress: String, publicKey: ByteArray): Boolean

// Produces a 64-byte raw Ed25519 signature over the 32-byte authDigest (adapter-first).
suspend fun signEd25519AuthDigest(verifierAddress: String, publicKey: ByteArray, authDigest: ByteArray): ByteArray

// Removes the in-memory key for the slot. No-op if absent. Does not affect the adapter.
suspend fun removeEd25519(verifierAddress: String, publicKey: ByteArray)
```

```kotlin
// WRONG: addEd25519FromRawKey("S...".toByteArray(), verifier)  — must be the raw 32-byte seed
// CORRECT: pass the raw 32-byte Ed25519 seed bytes directly
val publicKey = kit.externalSigners.addEd25519FromRawKey(rawSeedBytes, verifierAddress)
// Assert publicKey matches the on-chain signer slot before building SelectedSigner.Ed25519
```

`addEd25519FromRawKey` throws `ValidationException.InvalidInput` when `secretKeyBytes` is not exactly 32 bytes. For hardware wallets, HSMs, or remote signers, supply `config.externalEd25519Adapter` instead so the raw seed never enters process memory. `OZExternalEd25519SignerAdapter` has two methods:

```kotlin
interface OZExternalEd25519SignerAdapter {
    fun canSignFor(verifierAddress: String, publicKey: ByteArray): Boolean
    suspend fun signAuthDigest(authDigest: ByteArray, publicKey: ByteArray): ByteArray
}
```

### remove / removeAll

```kotlin
suspend fun remove(address: String)      // clears keypair + disconnects wallet
suspend fun removeAll()                  // clears every signer, disconnects all wallets
```

`remove` is safe to call for an unknown address — it is a no-op. `removeAll` clears the keypair and Ed25519 registries and calls `walletAdapter.disconnect()`.

---

## Events

`kit.events` is a `SmartAccountEventEmitter`. Subscribe to typed events via `on<T>` (Kotlin-only, reified) or to all events via `addListener` (cross-language).

### Event types

```kotlin
sealed class SmartAccountEvent {
    data class WalletConnected(val contractId: String, val credentialId: String) : SmartAccountEvent()
    data class WalletDisconnected(val contractId: String) : SmartAccountEvent()
    data class HeadlessConnected(val contractId: String) : SmartAccountEvent()  // connectToContract: no passkey credential
    data class CredentialCreated(val credential: StoredCredential) : SmartAccountEvent()
    data class CredentialDeleted(val credentialId: String) : SmartAccountEvent()
    data class SessionExpired(val contractId: String, val credentialId: String) : SmartAccountEvent()
    data class TransactionSigned(val contractId: String, val credentialId: String?) : SmartAccountEvent()
    data class TransactionSubmitted(val hash: String, val success: Boolean) : SmartAccountEvent()
}
```

`WalletConnected` fires each time the kit connects with a passkey credential. It fires on `connectWallet`, also for a session restore. `createWallet` and `deployPendingCredential` emit it only with `autoSubmit = true`, in the order that [autoSubmit vs autoFund](#autosubmit-vs-autofund) describes. In `createWallet`, `CredentialCreated` fires once the kit stores the new credential, before it builds the transaction, so it says nothing about the deployment or the connection.

### Type-safe subscription

```kotlin
val unsub: () -> Unit = kit.events.on<SmartAccountEvent.WalletConnected> { event ->
    println("Connected to ${event.contractId}")
}
// Later:
unsub()
```

### One-shot subscription

```kotlin
kit.events.once<SmartAccountEvent.TransactionSubmitted> { event ->
    println("First tx: ${event.hash}, ok=${event.success}")
}
```

### Cross-language subscription

```kotlin
val unsub = kit.events.addListener { event ->
    when (event) {
        is SmartAccountEvent.WalletConnected ->
            println("Connected: ${event.contractId}")
        is SmartAccountEvent.TransactionSubmitted ->
            println("Tx ${event.hash}: success=${event.success}")
        else -> { }
    }
}
```

### Error handler

Listener exceptions are swallowed by default to protect other listeners. Install an error handler for debugging:

```kotlin
kit.events.setErrorHandler { event, err ->
    println("Listener failed on ${event::class.simpleName}: ${err.message}")
}
```

### Other API

```kotlin
kit.events.removeAllListeners("WalletConnected")  // by event type name
kit.events.removeAllListeners()                   // everything
val n = kit.events.listenerCount("WalletConnected")
```

### TransactionSubmitted semantics

`success = true` means the network accepted the transaction for inclusion — **not** that it was confirmed in a ledger. Use `TransactionResult.success` (from `transfer`/`contractCall`) for confirmed state.

---

## Indexer

`OZIndexerClient` queries an off-chain index of smart-account contracts keyed by credential ID and signer address. Use it to list the wallets that hold a passkey and to fetch on-chain state without iterating context rules by hand. Lookup results are unverified candidates; the kit itself uses the indexer's creation claim to verify a wallet this device has not approved.

`kit.indexerClient` is populated when `config.indexerUrl` is set, **or** when `OZIndexerClient.DEFAULT_INDEXER_URLS` has a default URL for `config.networkPassphrase` (testnet and mainnet are covered). It is `null` only for custom networks with no explicit `indexerUrl`.

```kotlin
// WRONG: kit.indexerClient!!.lookupByCredentialId(id)  — null-unsafe; guard instead
// CORRECT: kit.indexerClient?.lookupByCredentialId(id)  — null when no indexer is configured
```

### Construction

```kotlin
class OZIndexerClient(
    indexerUrl: String,                                                     // https:// or http://localhost, with a host
    timeoutMs: Long = OZConstants.DEFAULT_INDEXER_TIMEOUT_MS                // 10_000
)

companion object {
    val DEFAULT_INDEXER_URLS: Map<String, String>                           // testnet + mainnet
    fun getDefaultUrl(networkPassphrase: String): String?
    fun forNetwork(networkPassphrase: String, timeoutMs: Long = OZConstants.DEFAULT_INDEXER_TIMEOUT_MS): OZIndexerClient?
}
```

Direct construction (standalone use, outside the kit):

```kotlin
val indexer = OZIndexerClient.forNetwork("Test SDF Network ; September 2015")
    ?: error("No default indexer URL for this network")
```

Constructor throws `ConfigurationException.InvalidConfig` for a blank URL, a non-HTTPS URL (except `http://localhost`), or a URL without a host. `close()` releases the underlying HTTP client; the kit handles this automatically when used through `kit.indexerClient`.

### lookupByCredentialId

Finds contracts where a WebAuthn credential is registered as a signer. Accepts the Base64URL-encoded credential ID (the SDK's internal format); the client converts it to hex for the HTTP call.

```kotlin
suspend fun lookupByCredentialId(credentialId: String): CredentialLookupResponse
```

```kotlin
val response = kit.indexerClient?.lookupByCredentialId(auth.credentialId)
response?.contracts?.forEach { println("${it.contractId} (${it.contextRuleCount} rules)") }
```

Throws `ValidationException.InvalidInput` if `credentialId` is not valid Base64URL, `IndexerException.RequestFailed` on HTTP errors and for an answer that is not a valid schema-2 answer, `IndexerException.Timeout` on timeout.

### lookupByAddress

Finds contracts where an address is a delegated or native signer. Accepts both G-addresses and C-addresses.

```kotlin
suspend fun lookupByAddress(address: String): AddressLookupResponse
```

```kotlin
val contracts = kit.indexerClient?.lookupByAddress("GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ")?.contracts ?: emptyList()
```

Throws `ValidationException.InvalidAddress` on bad format, `IndexerException.*` on request failure.

### getContract

Full details for a specific smart account contract — summary counts plus every context rule with its signers and policies.

```kotlin
suspend fun getContract(contractId: String): ContractDetailsResponse
```

```kotlin
val details = kit.indexerClient?.getContract("CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC")
details?.contextRules?.forEach { rule ->
    println("Rule ${rule.contextRuleId}: ${rule.signers.size} signers, ${rule.policies.size} policies")
}
```

Throws `ValidationException.InvalidAddress` for a non-contract address, `IndexerException.*` on request failure.

### getStats

Aggregate indexer statistics. Useful for health dashboards.

```kotlin
suspend fun getStats(): IndexerStatsResponse
```

```kotlin
val stats = kit.indexerClient?.getStats()?.stats
println("Indexed ${stats?.uniqueContracts} contracts, ${stats?.uniqueCredentials} credentials")
```

### isHealthy

Returns `false` on network failure, timeout or non-"ok" status.

```kotlin
suspend fun isHealthy(): Boolean
```

```kotlin
if (kit.indexerClient?.isHealthy() != true) {
    // The kit always derives the wallet address. Without a reachable indexer, the first connect
    // to a wallet this device has not approved throws IndexerException or ProvenanceUnverified.
}
```

### Response types

```kotlin
@Serializable
data class CredentialLookupResponse(
    val credentialId: String,                           // hex, as the indexer answered
    val contracts: List<IndexedContractSummary>,        // unverified candidates
    val count: Int,
    val schema: Int,                                    // 2
    val complete: Boolean,
    @SerialName("indexed_through_ledger")
    val indexedThroughLedger: Long,
    val incompleteReasons: List<String>? = null
)

@Serializable
data class AddressLookupResponse(
    val signerAddress: String,
    val contracts: List<IndexedContractSummary>,
    val count: Int
)

@Serializable
data class ContractDetailsResponse(
    val contractId: String,
    val summary: IndexedContractSummary,
    val contextRules: List<IndexedContextRule>
)

@Serializable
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

@Serializable
data class IndexedContextRule(
    val contextRuleId: Int,
    val signers: List<IndexedSigner>,
    val policies: List<IndexedPolicy>
)

@Serializable
data class IndexedSigner(
    val signerType: String,                             // "External" | "Delegated" | "Native"
    val signerAddress: String? = null,                  // populated for Delegated/Native
    val credentialId: String? = null                    // hex, populated for External
)

@Serializable
data class IndexedPolicy(
    val policyAddress: String,
    val installParams: JsonElement? = null              // policy-specific JSON
)

// getStats returns IndexerStatsResponse(stats: IndexerStats(totalEvents,
// uniqueContracts, uniqueCredentials, firstLedger, lastLedger,
// eventTypes: List<EventTypeCount(eventType, count)>))
```

```kotlin
// WRONG: IndexedSigner.credentialId is Base64URL  — indexer returns HEX here
// CORRECT: hex-encoded (no 0x prefix). Convert to Base64URL before matching against the
//          SDK's internal credential IDs. Util.hexToBytes is internal; use Kotlin's
//          stdlib String.hexToByteArray() plus the public Util.base64urlEncode:
//            val base64url = Util.base64urlEncode(indexedSigner.credentialId.hexToByteArray())
```

---

## Deterministic Address Derivation

The contract address for a smart account is deterministic given the same credential ID, deployer, and network passphrase. This property comes directly from how Soroban computes contract IDs.

```kotlin
// Members of `object SmartAccountUtils`:
suspend fun deriveContractAddress(
    credentialId: ByteArray,        // raw bytes (NOT Base64URL)
    deployerPublicKey: String,      // G-address of deployer
    networkPassphrase: String
): String                           // C-address
```

Algorithm:

```text
salt         = SHA-256(credentialId)
deployerAddr = SCAddress::Account(deployerPublicKey)
networkId    = SHA-256(networkPassphrase as UTF-8)

preimage     = HashIdPreimage::ContractID {
                 networkId,
                 contractIdPreimage: ContractIdPreimage::FromAddress {
                   address: deployerAddr,
                   salt:    Uint256(salt)
                 }
               }

contractBytes = SHA-256(XDR_encode(preimage))
contractId    = StrKey.encodeContract(contractBytes)
```

Example:

```kotlin
val derived: String = SmartAccountUtils.deriveContractAddress(
    credentialId     = Util.base64urlDecode(walletResult.credentialId),
    deployerPublicKey = deployer.getAccountId(),
    networkPassphrase = "Test SDF Network ; September 2015"
)
```

Use this for wallet discovery without an indexer: derive the address, then verify it exists via `SorobanServer.getContractData` with the contract instance ledger key.

### Also exposed

```kotlin
suspend fun getContractSalt(credentialId: ByteArray): ByteArray
fun normalizeSignature(derSignature: ByteArray): ByteArray
fun extractPublicKeyFromRegistration(
    publicKey: ByteArray? = null,
    authenticatorData: ByteArray? = null,
    attestationObject: ByteArray? = null
): ByteArray
```

`normalizeSignature` converts a DER-encoded secp256r1 signature to 64-byte compact `r || s` format with low-S normalization — required for Soroban signature verification.

---

## Deployer Details

The deployer is the Stellar keypair that signs the deployment. Its public key participates in contract address derivation, so the contract address is deterministic per deployer + credential.

### Default deployer

```kotlin
// Internally: KeyPair.fromSecretSeed(SHA256("openzeppelin-smart-account-kit"))
val default: KeyPair = OZSmartAccountConfig.createDefaultDeployer()
```

All compatible OZ Smart Account SDKs use the same derivation, so addresses derived from the same credential match across SDK implementations.

The default deployer's secret seed is **publicly derivable** — anyone who knows the SDK can reconstruct the keypair. This is safe by design because the deployer has **no post-deploy authority**: after the smart account is deployed, only the configured signers (passkeys, delegated, Ed25519) can authorize operations. The deployer is not a signer, not an admin, and cannot move funds or change policies.

What the publicly-derivable default does mean:

- **Shared G-address on-chain.** Every app using the default deployer shows the same deployer public key on each deploy transaction — no attribution, no way to distinguish contracts deployed by different wallet providers.
- **The kit never lets it source a transaction.** It needs a relayer (see [SubmissionMethod](#submissionmethod)). Its account exists on testnet and mainnet. Anyone who knows the derivation can spend any XLM on it.

Set `deployerKeypair` to a keypair you control for mainnet attribution (wallet-provider identity on-chain) and to avoid the shared-address concerns above.

### Custom deployer

Production wallet providers typically set a custom deployer:

```kotlin
val myDeployer = KeyPair.fromSecretSeed(secretSeedCharArray)

val config = OZSmartAccountConfig(
    rpcUrl = rpcUrl,
    networkPassphrase = passphrase,
    accountWasmHash = wasmHash,
    webauthnVerifierAddress = verifier,
    deployerKeypair = myDeployer       // <<<
)
```

A passkey connect looks for a wallet only at the addresses derived from the configured deployer and from each entry of `acceptedDeployers`. Deriving them needs only the deployer's address. When you change the deployer, list the earlier one in `acceptedDeployers` so its wallets stay reachable. The indexer serves the verification of a wallet's creation.

### Deployer key on a backend

To deploy from your own deployer account while its keys stay on your backend, set `deployerSigner` (`OZDeployerSigner`) instead of `deployerKeypair`. `getDeployer()` then returns the keypair of the signer's `address`, without a secret key.

- **Signer contract.** For each deployment the kit calls `signAuthEntry(entryXdr)` with the deployer's authorization entry as base64 `SorobanAuthorizationEntry` XDR: nonce and expiration ledger set, no signature. Return the signed entry as base64 XDR; the kit sends it as it is, and the network checks its signatures against the account's signers and medium threshold. A master key of weight 0 and several signers work.
- **Failures.** If the signer throws or does not return a valid entry, the call throws `TransactionException.SigningFailed`. `deployPendingCredential` tries the deployment again, also after the network refused the signatures.
- **Deployment route.** With `autoSubmit = true`, the relayer submits the host function and the signed entry, and pays. Without `relayerUrl` or with `forceMethod = SubmissionMethod.RPC`, the call throws 5003: `createWallet` before the passkey prompt, `deployPendingCredential` before it builds the transaction. With `autoSubmit = false`, it returns `relayerPayload` and needs no relayer. A relayer that filters deployments must allow the deployer address and the account WASM hash.
- **Addresses.** A wallet address derives from the deployer address, the credential ID, and the network. To move a released `deployerKeypair` of your own deployer account to the backend without changing an address, add a signer whose weight reaches the account's medium threshold, and keep its key on the backend. Release with `deployerSigner`, and set the old master key's weight to 0 once users have updated. Before that, the remaining signers' weights must also reach the high threshold, or nobody can change the account's signers or thresholds again. Older app versions then can no longer create wallets or pay fees with the old key; connecting keeps working.
- **Wallet transactions.** Only the relayer host-function route works. The RPC route and a missing relayer throw 5003 before any prompt; a simulation with a source-account entry throws 5003 after the simulation, before authorization signing.

```kotlin
// App side: requestSignature is the app's authenticated request to its signing backend
fun createConfig(
    webauthnProvider: WebAuthnProvider,
    storage: StorageAdapter,
    requestSignature: suspend (entryXdr: String) -> String
) = OZSmartAccountConfig(
    rpcUrl = "https://soroban-testnet.stellar.org",
    networkPassphrase = Network.TESTNET.networkPassphrase,
    accountWasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1",
    webauthnVerifierAddress = "CCJZ5DGASBWQXR5MPFCJXMBI333XE5U3FSJTNQU7RIKE3P5GN2K2WYD5",
    relayerUrl = "https://relayer.example.com",
    webauthnProvider = webauthnProvider,
    storage = storage,
    deployerSigner = object : OZDeployerSigner {
        override val address = "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ"
        override suspend fun signAuthEntry(entryXdr: String) = requestSignature(entryXdr)
    }
)
```

Sign only creations you have checked. A signature on any other entry lets its holder deploy other code, or wallets with other signers, under your deployer address. This function signs an entry only for your deployer address and only for one creation of your account WASM from that address, without sub-invocations. The creation must hold one passkey signer on your verifier whose public key is a point on the secp256r1 curve and whose key data fits the contract's 256-byte limit, your policies, and a salt equal to SHA-256 of the credential ID. It signs with one key of the deployer account, which need not be its master key; signing with your network passphrase binds the signature to that network. With several keys, call `Auth.authorizeEntry` once per key in ascending order of the raw public keys, which is not always the text order of their G-addresses: it appends each signature, and the network requires that order.

```kotlin
import com.soneso.stellar.sdk.crypto.getSha256Crypto

/** Signs the deployer's authorization entry of one wallet creation for an authenticated user. */
suspend fun signWalletCreation(
    entryXdr: String,
    deployerAddress: String,             // the deployer account (G...)
    signingKey: KeyPair,                 // a signer of that account with its secret key, held only by the backend
    networkPassphrase: String,           // the values of the app's OZSmartAccountConfig
    accountWasmHash: String,
    webauthnVerifierAddress: String,
    defaultPolicies: Map<String, SCValXdr>
): String {
    val entry = SorobanAuthorizationEntryXdr.fromXdrBase64(entryXdr)
    val credentials = (entry.credentials as? SorobanCredentialsXdr.Address)?.value
        ?: throw IllegalArgumentException("Not signed by an address")
    require(Address.fromSCAddress(credentials.address).toString() == deployerAddress) { "Other signing account" }
    require(entry.rootInvocation.subInvocations.isEmpty()) { "Sub-invocations" }

    val args = (entry.rootInvocation.function as? SorobanAuthorizedFunctionXdr.CreateContractV2HostFn)?.value
        ?: throw IllegalArgumentException("Not a contract creation")
    val fromAddress = (args.contractIdPreimage as? ContractIDPreimageXdr.FromAddress)?.value
        ?: throw IllegalArgumentException("Not an address-based contract ID")
    require(Address.fromSCAddress(fromAddress.address).toString() == deployerAddress) { "Other deployer" }
    val wasmHash = (args.executable as? ContractExecutableXdr.WasmHash)?.value?.value
    require(wasmHash != null && wasmHash.contentEquals(accountWasmHash.hexToByteArray())) { "Other account code" }

    // Constructor arguments: the signers, then the policies of the Default context rule
    require(args.constructorArgs.size == 2) { "Other constructor arguments" }
    val signers = Scv.fromVec(args.constructorArgs[0])
    require(signers.size == 1) { "Not exactly one signer" }
    val signer = Scv.fromVec(signers[0])
    require(signer.size == 3 && Scv.fromSymbol(signer[0]) == "External") { "Not an External signer" }
    require(Address.fromSCAddress(Scv.fromAddress(signer[1])).toString() == webauthnVerifierAddress) { "Other verifier" }
    val keyData = Scv.fromBytes(signer[2])
    require(keyData.size > 65) { "No public key followed by a credential ID" }
    require(keyData.size <= OZConstants.MAX_EXTERNAL_KEY_SIZE) { "Key data over the contract's limit" }
    // Throws ValidationException.InvalidInput unless the key is an uncompressed P-256 point
    SmartAccountUtils.extractPublicKeyFromRegistration(publicKey = keyData.copyOfRange(0, 65))
    val expectedPolicies = Scv.toMap(LinkedHashMap(defaultPolicies.mapKeys { Scv.toAddress(Address(it.key).toSCAddress()) }))
    require(args.constructorArgs[1].toXdrJson() == expectedPolicies.toXdrJson()) { "Other policies" }

    // The salt binds the wallet address to the credential ID
    val credentialId = keyData.copyOfRange(65, keyData.size)
    require(fromAddress.salt.value.contentEquals(getSha256Crypto().hash(credentialId))) { "Salt is not SHA-256 of the credential ID" }

    val expiration = credentials.signatureExpirationLedger.value.toLong()
    return Auth.authorizeEntry(entry, signingKey, expiration, Network(networkPassphrase)).toXdrBase64()
}
```

### Fee payment summary

| Setup | Who pays deployment fees |
|-------|---------------------|
| Relayer, default deployer or `deployerSigner` | Relayer |
| Relayer, custom `deployerKeypair` | Relayer, through a fee bump of the envelope your deployer sources |
| No relayer, default deployer or `deployerSigner` | Nobody: the kit throws 5003 |
| No relayer, custom `deployerKeypair` | Your custom deployer G-address (must be funded) |

### Going to mainnet

Testnet examples throughout this file assume `Network.TESTNET.networkPassphrase` and FriendBot. Before switching to mainnet:

- Set `networkPassphrase = Network.PUBLIC.networkPassphrase` in `OZSmartAccountConfig`.
- Point `rpcUrl` at a mainnet Soroban RPC (not `https://soroban-testnet.stellar.org`).
- Stop using FriendBot. `FriendBot.fundTestnetAccount(...)` does NOT throw on mainnet — it hard-codes the testnet friendbot URL and silently sends the request against testnet regardless of your network passphrase, so mainnet accounts never get funded and the call appears to succeed or fail against the wrong network. Fund mainnet accounts out-of-band with real XLM instead.
- Set `autoFund = false` on `createWallet(...)` and `deployPendingCredential(...)`. `autoFund` runs [fundWallet](#fundwallet), which works only on testnet: on mainnet the call returns the deployed wallet unfunded, with the error in `fundResult`. Fund mainnet wallets out-of-band.
- Replace the default deployer with a custom `deployerKeypair` (see Custom deployer above), or with a `deployerSigner` to keep its secret key on your backend. If you keep the default deployer, configure a relayer; the kit never lets it source or pay a transaction.
- Use a mainnet relayer you operate or contractually trust. Every sponsored transaction costs real XLM; plan the operational budget.
- Evaluate the default mainnet indexer. `OZIndexerClient.DEFAULT_INDEXER_URLS` ships with a mainnet entry (a Mercury-hosted `mercurydata.app` endpoint). The default works, but it is a third-party dependency in your data path. For production wallets with privacy or availability requirements, set `indexerUrl` to your own deployment. `indexerUrl = null` uses the network default. Without any indexer, a passkey connect needs a stored creation transaction hash for a wallet that this device neither approved nor added the passkey to. The connect verifies that transaction through the RPC and Horizon. Without a stored hash it throws `ProvenanceUnverified` with `CREATION_HASH_UNKNOWN`. With a hash that neither the RPC nor Horizon holds, it throws `CREATION_HISTORY_UNAVAILABLE`.
- Replace any testnet-only contract addresses (WASM hash, WebAuthn verifier, policy contracts) with the corresponding mainnet values. Cross-check against the network passphrase before deploying.
- Shorten `signatureExpirationLedgers` from the default 720 (~1 h) for high-value flows — see the Configuration table.
- Audit the `storage` adapter — `InMemoryStorageAdapter` will silently lose credentials on process exit, permanently locking users out of mainnet funds.

---

## Error Handling

Smart-account exceptions extend `SmartAccountException` and carry a `code: SmartAccountErrorCode` plus a `message: String`. `CancellationException` is outside this hierarchy.

Public suspend calls on the kit, its managers, indexer and relayer throw `CancellationException` when the app cancels their coroutine. Work already started may complete, and submitted transactions stay submitted. For wallet creation see [Failures](#failures).

Methods that show a passkey prompt propagate provider `WebAuthnException` types unchanged, including `WebAuthnException.Cancelled` (4004) when the user dismisses the prompt.

```kotlin
sealed class SmartAccountException(
    val code: SmartAccountErrorCode,
    override val message: String,
    override val cause: Throwable? = null
) : Exception(message, cause)
```

### Exception hierarchy

| Base | Codes | Variants |
|------|-------|----------|
| `ConfigurationException` | 1001-1002 | `InvalidConfig`, `MissingConfig` |
| `WalletException` | 2001-2008 | `NotConnected`, `AlreadyExists`, `NotFound`, `HeadlessConnection`, `CodeNotAccepted`, `ProvenanceUnverified`, `OwnershipUnverified`, `IndexerBehind` |
| `CredentialException` | 3001-3004 | `NotFound`, `AlreadyExists`, `Invalid`, `DeploymentFailed` |
| `WebAuthnException` | 4001-4004 | `RegistrationFailed`, `AuthenticationFailed`, `NotSupported`, `Cancelled` |
| `TransactionException` | 5001-5004 | `SimulationFailed`, `SigningFailed`, `SubmissionFailed`, `Timeout` |
| `SignerException` | 6001-6002 | `NotFound`, `Invalid` |
| `ValidationException` | 7001-7003 | `InvalidAddress`, `InvalidAmount`, `InvalidInput` |
| `StorageException` | 8001-8002 | `ReadFailed`, `WriteFailed` |
| `SessionException` | 9001-9002 | `Expired`, `Invalid` |
| `IndexerException` | 10001-10002 | `RequestFailed`, `Timeout` |

`WalletException.CodeNotAccepted` has `contractId: String?`, `actualWasmHash: String?` (lowercase hex, null when the account runs no WASM code) and `acceptedWasmHashes: List<String>` (the list the check applied, lowercase). Its message is `Smart account <contractId> runs code <actualWasmHash> that is not in acceptedWasmHashes. If the account was upgraded on purpose, add this hash to acceptedWasmHashes.` or `Smart account <contractId> runs no WASM code, so it cannot match acceptedWasmHashes.` An instance made by `wrapError` carries no contract ID, no hash, and an empty list.

### Handling pattern

```kotlin
try {
    val wallet = kit.walletOperations.createWallet(userName = "Alice", autoSubmit = true)
    println("Created: ${wallet.contractId}")
} catch (e: SmartAccountException) {
    when (e) {
        is WebAuthnException.Cancelled ->
            // The sole branch for "user dismissed the prompt" on all platforms.
            println("User cancelled biometric prompt")
        is WebAuthnException.RegistrationFailed ->
            // Non-cancellation failures: rpId mismatch, authenticator error, timeout.
            println("Passkey registration failed: ${e.message}")
        is WebAuthnException.NotSupported ->
            println("WebAuthn not configured: ${e.message}")
        is ConfigurationException.MissingConfig ->
            println("Missing configuration: ${e.message}")
        is TransactionException.SimulationFailed ->
            println("Simulation failed: ${e.message}")
        is TransactionException.SubmissionFailed ->
            println("Submission failed: ${e.message}")
        is WalletException.NotFound ->
            println("Wallet not found on-chain")
        is CredentialException.DeploymentFailed ->
            println("Deployment failed: ${e.message}")
        else ->
            println("Error [${e.code.code}]: ${e.message}")
    }
}
```

### wrapError (internal utility)

```kotlin
val wrapped = SmartAccountException.wrapError(
    someThrowable,
    defaultCode = SmartAccountErrorCode.INVALID_INPUT
)
```

Wraps a non-SDK throwable into the appropriate `SmartAccountException` subclass. Pass-through for existing `SmartAccountException`s.

### Contract error codes

Contract error codes and their meanings live in [smart_accounts_policies.md: Contract Error Codes](./smart_accounts_policies.md#contract-error-codes). The SDK's `ContractErrorCodes` object (`com.soneso.stellar.sdk.smartaccount.core`) exposes the smart-account error enum (3000-3018) as named constants and `decode(code)`, which resolves any known code of the smart account, WebAuthn (3110-3119), or a policy contract (3200-3227) into an `OZContractError(code, contract, name)`, or null if the code is unknown.

---

## Limits and Defaults

Contract limits (enforced client-side in `OZConstants` and on-chain) and the kit
defaults not stated elsewhere in this page:

| Constant | Value |
|----------|-------|
| `OZConstants.MAX_SIGNERS` (per context rule) | 15 |
| `OZConstants.MAX_POLICIES` (per context rule) | 5 |
| `OZConstants.MAX_NAME_SIZE` (context rule name, UTF-8 bytes) | 20 |
| `OZConstants.MAX_EXTERNAL_KEY_SIZE` (external signer key data, bytes) | 256 |
| `OZConstants.WEBAUTHN_TIMEOUT_MS` | 60_000 |
| `OZConstants.DEFAULT_RELAYER_TIMEOUT_MS` | 360_000 (6 min) |

See [smart_accounts_policies.md](./smart_accounts_policies.md) for adding signers and policies under these limits.
