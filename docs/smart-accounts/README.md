# Smart Account Kit

The Smart Account Kit creates and operates passkey-protected smart accounts on Stellar. A smart account is a Soroban contract, built from OpenZeppelin's smart account contracts, that holds the user's assets and decides who may authorize what. Users approve transactions with a passkey (Face ID, fingerprint, or a security key) instead of a secret key. The kit runs on every KMP target: Android, iOS, macOS, the browser, and the JVM.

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

New to smart accounts? The [onboarding guide](onboarding.md) explains signers, context rules, policies, and the services the kit uses. This page shows how to use the kit; [Trust and deployment](trust-and-deployment.md) covers what to settle before you ship.

## Before you start

You need five things:

- **A supported platform.** Android API 24 or later, and API 28 for passkeys; iOS 16 or macOS 13 for passkeys; a JVM with Java 17 or later; or a browser through Kotlin/JS.
- **A passkey provider and persistent storage for your platform.** Each platform page sets up both: [Android](webauthn-android.md), [iOS and macOS](webauthn-apple.md), [browser](webauthn-web.md). Use the same relying party ID (`rpId`, your domain) on every platform of your app, so that one passkey works on all of them.
- **The network's contract values**: the hash of the smart account code and the address of the WebAuthn verifier contract. See [Network values](#network-values).
- **A submission route.** The kit's default deployer only signs, so wallet creation and every wallet transaction go through a relayer, a service that submits transactions and pays their fees. The other route is a funded deployer account of your own. See [Relayer](onboarding.md#relayer).
- **An app that can call suspend functions.** The kit's operations are `suspend` functions; only `OZSmartAccountKit.create` and `close` are plain functions.

The examples on this page use these imports:

```kotlin
import com.soneso.stellar.sdk.*
import com.soneso.stellar.sdk.smartaccount.core.*
import com.soneso.stellar.sdk.smartaccount.oz.*
```

## Quick start

This example runs on testnet with the values of [Network values](#network-values). It configures the kit, creates and funds a wallet, and sends 10 XLM.

```kotlin
const val XLM_TESTNET = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC" // native XLM token contract

suspend fun quickStart(webauthnProvider: WebAuthnProvider, storage: StorageAdapter) {
    val config = OZSmartAccountConfig(
        rpcUrl = "https://soroban-testnet.stellar.org",
        networkPassphrase = Network.TESTNET.networkPassphrase,
        accountWasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1",
        webauthnVerifierAddress = "CB26VN37RCVNTHJZDEPK6IRO2MMTS3Z2IEO5JD5BINY2OOJ5KKJG7NKY",
        relayerUrl = "https://smart-account-relayer-proxy-next.soneso.workers.dev",
        webauthnProvider = webauthnProvider, // from your platform page
        storage = storage                    // from your platform page
    )
    val kit = OZSmartAccountKit.create(config)

    // Creates a passkey (one biometric prompt), deploys the wallet through the relayer,
    // connects the kit, and funds the wallet from Friendbot (testnet only).
    val wallet = kit.walletOperations.createWallet(
        userName = "Alice",
        autoSubmit = true,
        autoFund = true,
        nativeTokenContract = XLM_TESTNET
    )
    println("Wallet ${wallet.contractId}, funded: ${wallet.fundResult?.success}")

    // Signs with the passkey (one biometric prompt); the relayer pays the fee.
    val result = kit.transactionOperations.transfer(
        tokenContract = XLM_TESTNET,
        recipient = "GCZJM35NKGVK47BB4SPBDV25477PZYIYPVVG453LPYFNXLS3FGHDXOCM",
        amount = "10"
    )
    println(if (result.success) "Sent: ${result.hash}" else "Failed: ${result.error}")

    kit.disconnect() // ends the session; the stored passkey record stays
    kit.close()      // releases the HTTP clients and in-memory keys
}
```

`createWallet` returns a `CreateWalletResult` with the passkey's `credentialId`, the wallet address `contractId`, and the deployment `transactionHash`. A failed funding does not throw: `fundResult` reports it, and the wallet stays created and connected. The exception is `WalletException.CodeNotAccepted`, for a deployed wallet whose code the kit does not accept; the kit then disconnects.

`transfer` takes a decimal amount and converts it with the token's decimals. It returns a `TransactionResult`: `success` is true only when the network confirmed the transaction as successful. Otherwise `error` holds the reason: the transaction was not sent, failed, or was not confirmed in time.

The kit exposes its operations through these properties:

| Property | Use it to |
|----------|-----------|
| `walletOperations` | create, deploy, and connect wallets |
| `transactionOperations` | transfer tokens, call contracts, fund on testnet |
| `signerManager` | add and remove signers |
| `contextRuleManager` | add, read, and remove context rules |
| `policyManager` | add and remove policies |
| `multiSignerManager` | sign one operation with several signers |
| `externalSigners` | register keys and adapters for non-passkey signers |
| `credentialManager` | read and maintain the stored passkey records |
| `events` | listen to connection and transaction events |

The [API reference](api-reference.md) documents every method.

## Reconnect at app start

Reconnect in two steps. At app start, restore the saved session without a prompt. When that returns `null`, show a Connect button that prompts for the passkey.

```kotlin
// At app start: no prompt.
suspend fun restore(kit: OZSmartAccountKit): Boolean =
    kit.walletOperations.connectWallet() is ConnectWalletResult.Connected

// When the user taps Connect: prompts for the passkey.
suspend fun connect(
    kit: OZSmartAccountKit,
    pickWallet: suspend (candidates: List<String>) -> String // your picker UI
) {
    val options = OZWalletOperations.ConnectWalletOptions(prompt = true)
    when (val result = kit.walletOperations.connectWallet(options)) {
        is ConnectWalletResult.Connected -> println("Connected to ${result.contractId}")
        is ConnectWalletResult.Ambiguous -> {
            // Several addresses derived from this passkey hold a contract. The kit is not
            // connected; connect with the address the user picks. That call prompts again.
            val chosen = pickWallet(result.candidates)
            kit.walletOperations.connectWallet(
                OZWalletOperations.ConnectWalletOptions(credentialId = result.credentialId, contractId = chosen)
            )
        }
        null -> Unit // returned only when prompt is false
    }
}
```

A session lasts 7 days (`sessionExpiryMs`) from the connect or restore that saved it, so each restore starts the 7 days again. The silent restore works only for a wallet this device has verified before; for another wallet it keeps the session and returns `null`, and the app prompts. The session expiry does not limit a connect with `credentialId`: to a wallet this device has verified, it prompts only with `fresh = true`. [Device approval](trust-and-deployment.md#device-approval) explains when a device has verified a wallet and which errors a connect throws.

Other connect options:

| Option | Effect |
|--------|--------|
| `fresh = true` | Skips the session and always prompts, for example before a sensitive operation. |
| `credentialId` | Connects with this passkey. Prompts unless this device has verified the wallet. |
| `credentialId` and `contractId` | Connects this passkey to this wallet. The address must be derived from the passkey or be the wallet its stored record names. |

## Handle errors

Kit operations throw subclasses of `SmartAccountException`, grouped by area: `WebAuthnException`, `WalletException`, `TransactionException`, `ValidationException`, `SignerException`, `CredentialException`, `StorageException`, `SessionException`, `IndexerException`, and `ConfigurationException`.

```kotlin
try {
    kit.walletOperations.createWallet(userName = "Alice", autoSubmit = true)
} catch (e: SmartAccountException) {
    when (e) {
        is WebAuthnException.Cancelled -> println("The user closed the passkey prompt")
        is TransactionException.SimulationFailed -> println("The contract refused: ${e.message}")
        is TransactionException.SubmissionFailed -> println("Not submitted: ${e.message}")
        else -> println("Error ${e.code.code}: ${e.message}")
    }
}
```

When the app cancels the coroutine, the call throws `CancellationException`, which this `catch` lets through. The [API reference](api-reference.md#errors) lists every error and its code.

## Add signers and a backup

A wallet starts with one signer, the passkey that created it, on context rule 0 (the Default rule, which matches every operation). A rule without policies needs every one of its signers. A second signer added to rule 0 therefore makes every operation need both signers.

To add a signer that can act alone, give it its own rule. In this example the backup is a delegated signer, a Stellar account that signs with its own key. Its rule holds only the backup, so the backup can authorize any operation on its own, including the recovery of a lost passkey. The connected passkey authorizes the creation of the rule:

```kotlin
val backupAddress = "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ" // an account the user controls

val result = kit.contextRuleManager.addContextRule(
    contextType = ContextRuleType.Default,
    name = "backup",
    signers = listOf(DelegatedSigner(backupAddress))
)
check(result.success) { result.error ?: "add_context_rule failed" }
```

The backup can do everything the passkey can do, so keep its key as safe as the passkey. Keep the wallet address and the passkey's credential ID (`kit.credentialId`) with it: a [recovery](#recover-after-a-lost-passkey) on a new device needs both.

### Rotate a passkey

To move to a new passkey on the same device, add the new passkey first, connect with it, then remove the old one. After the first step, rule 0 holds two passkeys and needs both, so the backup rule authorizes the removal. The backup's key must be registered with the kit:

```kotlin
suspend fun rotatePasskey(kit: OZSmartAccountKit, backupSecretSeed: String) {
    val backup = SelectedSigner.Wallet(kit.externalSigners.addFromSecret(backupSecretSeed))
    val oldCredentialId = checkNotNull(kit.credentialId)

    // 1. Create the new passkey and add it to rule 0. The connected passkey authorizes.
    val added = kit.signerManager.addNewPasskeySigner(contextRuleId = 0u, userName = "Alice, new passkey")
    check(added.transactionResult.success) { added.transactionResult.error ?: "add_signer failed" }

    // 2. Connect with the new passkey. This device stored its record in step 1.
    kit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(credentialId = added.credentialId))

    // 3. Remove the old passkey. The backup authorizes.
    val rule0 = kit.contextRuleManager.listContextRules().first { it.id == 0u }
    val oldSigner = rule0.signers.first { SmartAccountBuilders.signerMatchesCredentialId(it, oldCredentialId) }
    val removed = kit.signerManager.removeSigner(contextRuleId = 0u, signer = oldSigner, selectedSigners = listOf(backup))
    check(removed.success) { removed.error ?: "remove_signer failed" }
}
```

Always add before you remove. The contract refuses a change that leaves a rule without signers and policies.

Instead of `addFromSecret`, the backup key can stay in a wallet app or a hardware signer behind `externalWallet`; see [Sign with several signers](#sign-with-several-signers).

### Recover after a lost passkey

On a new device, the backup adds a new passkey and removes the lost one. Your app needs the wallet address and the lost passkey's credential ID from its own records, because the new passkey cannot find the wallet:

```kotlin
suspend fun recover(
    kit: OZSmartAccountKit,
    walletAddress: String,
    lostCredentialId: String,
    backupSecretSeed: String
) {
    val backup = SelectedSigner.Wallet(kit.externalSigners.addFromSecret(backupSecretSeed))

    // 1. Create a passkey on this device. secureRandomBytes is in com.soneso.stellar.sdk.
    val registration = checkNotNull(kit.config.webauthnProvider).register(
        challenge = secureRandomBytes(32),
        userId = secureRandomBytes(32),
        userName = "Alice, recovered"
    )

    // 2. Attach to the wallet by address, without a passkey.
    kit.walletOperations.connectToContract(walletAddress)

    // 3. Add the new passkey to rule 0, then remove the lost one. The backup authorizes both.
    val added = kit.signerManager.addPasskey(
        contextRuleId = 0u,
        publicKey = registration.publicKey,
        credentialId = registration.credentialId,
        selectedSigners = listOf(backup)
    )
    check(added.success) { added.error ?: "add_signer failed" }
    val rule0 = kit.contextRuleManager.listContextRules().first { it.id == 0u }
    val lost = rule0.signers.first { SmartAccountBuilders.signerMatchesCredentialId(it, lostCredentialId) }
    val removed = kit.signerManager.removeSigner(contextRuleId = 0u, signer = lost, selectedSigners = listOf(backup))
    check(removed.success) { removed.error ?: "remove_signer failed" }
}
```

Take `walletAddress` from your own records: `connectToContract` verifies neither the wallet's creation nor its signers. From then on, the recovered passkey signs on a `connectToContract` connection, as a `SelectedSigner.Passkey` entry of `selectedSigners`. It does not connect with `connectWallet`; [Which passkey connects where](trust-and-deployment.md#which-passkey-connects-where) explains why.

## Limit what a signer can do

A policy is a contract that adds a condition to a rule: a threshold of signers, or a spending limit. The OpenZeppelin stellar-accounts 0.8.0 release provides three policy contracts, each with a helper on `policyManager`:

| Policy | Helper | Condition |
|--------|--------|-----------|
| Simple threshold | `addSimpleThreshold` | at least M of the rule's signers sign |
| Weighted threshold | `addWeightedThreshold` | the weights of the signers who sign reach a threshold |
| Spending limit | `addSpendingLimit` | transfers of one token stay under an amount per period |

A spending limit works only on a rule for one token contract. This example gives a second key a rule for XLM transfers of at most 100 XLM per day. The rule is created with the policy in one call, which the connected passkey authorizes:

```kotlin
import com.ionspin.kotlin.bignum.integer.BigInteger

val spendingLimitPolicy = "CC3CEYQAP6NPNFIYSWL5MVZRCPJZGWX4XO7WDEJOUVGO2FZX5OONYPA5" // testnet

val result = kit.contextRuleManager.addContextRule(
    contextType = ContextRuleType.CallContract(XLM_TESTNET),
    name = "daily-xlm",
    signers = listOf(DelegatedSigner("GDAT5HWTGIU4TSSZ4752OUC4SABDLTLZFRPZUJ3D6LKBNEPA7V2CIG54")),
    policies = mapOf(
        spendingLimitPolicy to PolicyInstallParams.SpendingLimit(
            spendingLimit = BigInteger.fromLong(1_000_000_000L), // 100 XLM in stroops
            periodLedgers = Util.LEDGERS_PER_DAY.toUInt()
        ).toScVal()
    )
)
```

Under this rule the key can call `transfer` on the XLM contract and nothing else. A policy limits only the rule it is installed on: keep the limited key off every other rule, or it can transfer without the limit. [Policy scope](onboarding.md#policy-scope) explains how the contract picks the rule.

The key then signs its transfers through the multi-signer methods, for example `multiSignerTransfer` with `selectedSigners = listOf(SelectedSigner.Wallet("GDAT5..."))`, once its key is registered as [Sign with several signers](#sign-with-several-signers) shows. For a custom policy contract, use `addPolicy` with the install parameters that contract defines.

## Sign with several signers

`kit.multiSignerManager` signs one operation with several signers: `multiSignerTransfer`, `multiSignerContractCall`, and `multiSignerExecuteAndSubmit`. The managers that change signers, rules, and policies take the same `selectedSigners` parameter; there an empty list, the default, signs with the connected passkey alone. These three methods need at least one entry. A non-empty list signs with exactly the listed signers, so list the connected passkey too when it must sign. Each entry names one signer:

| Signer | Entry | Signing key |
|--------|-------|-------------|
| Passkey | `SelectedSigner.Passkey` | the passkey on the device |
| Stellar account | `SelectedSigner.Wallet(address)` | `kit.externalSigners.addFromSecret(...)` or the `externalWallet` adapter |
| Ed25519 key | `SelectedSigner.Ed25519(verifierAddress, publicKey)` | `kit.externalSigners.addEd25519FromRawKey(...)` or the `externalEd25519Adapter` |

The kit picks the context rule that matches the operation and the signers. When it cannot choose one rule, the call throws `ValidationException.InvalidInput`; name the rules through `resolveContextRuleIds`, as [Context rule resolution](api-reference.md#context-rule-resolution) describes. [Multi-signer operations](api-reference.md#multi-signer-operations) has the signatures and examples.

## Deploy a wallet later

With `autoSubmit = false`, `createWallet` creates the passkey and returns the signed deployment without sending it: `signedTransactionXdr` with a `deployerKeypair` of your own, or `relayerPayload` for a relayer with the shared default deployer or `deployerSigner`. The kit keeps its current connection and session; once the deployment is confirmed, the app connects with `ConnectWalletOptions(credentialId = wallet.credentialId)`. When a deployment fails, `deployPendingCredential` builds and sends a new one from the stored passkey record:

```kotlin
val wallet = kit.walletOperations.createWallet(userName = "Alice", autoSubmit = false)
// ... the deployment of wallet.signedTransactionXdr or wallet.relayerPayload fails ...
val retry = kit.walletOperations.deployPendingCredential(credentialId = wallet.credentialId, autoSubmit = true)
println("Deployed ${retry.contractId} in ${retry.transactionHash}")
```

Pass the same `policies` that you passed to `createWallet`. [createWallet](api-reference.md#createwallet) describes the states a deployment leaves behind.

## Configuration reference

When it is constructed, `OZSmartAccountConfig` throws `ConfigurationException` for a blank required field, an invalid hash, address, policy map, or Horizon URL, and a refused field combination. It does not check the numeric fields. `OZSmartAccountKit.create` throws `ConfigurationException` for an invalid relayer or indexer URL. Relayer, indexer, and Horizon URLs must use HTTPS, or `http://localhost` during development.

| Field | Default | Purpose |
|-------|---------|---------|
| `rpcUrl` | required | Soroban RPC endpoint. |
| `networkPassphrase` | required | `Network.TESTNET.networkPassphrase` or `Network.PUBLIC.networkPassphrase`. |
| `accountWasmHash` | required | Hash (64 hex characters) of the smart account code that new wallets run. |
| `webauthnVerifierAddress` | required | Address (`C...`) of the WebAuthn verifier contract that checks passkey signatures. |
| `relayerUrl` | `null` | Relayer that submits and pays the wallet's transactions. Needed with the default deployer and with `deployerSigner`. |
| `deployerKeypair` | `null` | Your own deployer account, with its secret key. It sources and pays transactions sent through the RPC. `null` uses `deployerSigner` when set, otherwise the shared default deployer. |
| `deployerSigner` | `null` | Your own deployer account, signed on your backend. Not together with `deployerKeypair`. See [Deployer key on your backend](trust-and-deployment.md#deployer-key-on-your-backend). |
| `indexerUrl` | `null` | Indexer for a device's first connect to a wallet. `null` uses the default indexer of testnet and mainnet. |
| `horizonUrl` | `OZHorizonUrl.NetworkDefault` | Horizon server for old creation transactions. See [Device approval](trust-and-deployment.md#device-approval). |
| `webauthnProvider` | `null` | Passkey provider of your platform. Needed for every passkey prompt. |
| `storage` | `InMemoryStorageAdapter()` | Where passkey records and the session persist. Use a platform adapter in an app. |
| `sessionExpiryMs` | `604800000` (7 days) | How long a `connectWallet()` without `credentialId` can restore the session, counted from the connect or restore that saved it. |
| `signatureExpirationLedgers` | `720` (about 1 hour) | How many ledgers a signature stays valid. |
| `timeoutInSeconds` | `30` | How long a built transaction stays valid for submission. |
| `externalWallet` | `null` | Adapter that signs for Stellar account signers (`SelectedSigner.Wallet`). |
| `externalEd25519Adapter` | `null` | Adapter that signs for Ed25519 signers (`SelectedSigner.Ed25519`). |
| `maxContextRuleScanId` | `50` | The kit reads rule IDs lower than this bound when it lists rules. Raise it for a wallet with many removed rules. |
| `defaultPolicies` | empty | Policies installed on rule 0 of every new wallet. See [Policies](onboarding.md#policies). |
| `acceptedWasmHashes` | `accountWasmHash` alone | Code the kit accepts in existing wallets. See [Code identity](trust-and-deployment.md#code-identity). |
| `acceptedBirthWasmHashes` | `accountWasmHash` alone | Code a wallet may have been created with. |
| `authDigestSchemes` | empty | Signature digest of code outside the built-in table. |
| `acceptedDeployers` | empty | Earlier deployers whose wallets a passkey connect finds. See [Change the deployer](trust-and-deployment.md#change-the-deployer). |
| `acceptedPolicySets` | empty | Earlier `defaultPolicies` maps that a wallet may have been created with. |
| `useUpgradedAuth` | `true` | Authorization format of simulations and testnet funding. See [Compatibility flags](trust-and-deployment.md#compatibility-flags). |
| `useUpgradedAuthForWalletSigners` | `true` | Authorization format for Stellar account signers. |

For many optional fields, the builder reads better:

```kotlin
val config = OZSmartAccountConfig.builder(
    rpcUrl = "https://soroban-testnet.stellar.org",
    networkPassphrase = Network.TESTNET.networkPassphrase,
    accountWasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1",
    webauthnVerifierAddress = "CB26VN37RCVNTHJZDEPK6IRO2MMTS3Z2IEO5JD5BINY2OOJ5KKJG7NKY"
)
    .relayerUrl("https://smart-account-relayer-proxy-next.soneso.workers.dev")
    .webauthnProvider(webauthnProvider)
    .storage(storage)
    .sessionExpiryMs(86_400_000L) // 1 day
    .build()
```

## Network values

| Value | Config field | Testnet | Mainnet |
|-------|--------------|---------|---------|
| Smart account code (stellar-accounts 0.8.0) | `accountWasmHash` | `c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1` | the same hash |
| WebAuthn verifier | `webauthnVerifierAddress` | `CB26VN37RCVNTHJZDEPK6IRO2MMTS3Z2IEO5JD5BINY2OOJ5KKJG7NKY` | `CB7HENHJ7NF34I5FFXQK7D5I3WWQRGB5O5XO77D3NXMT7LM7LOKRQ5YR` |
| Ed25519 verifier | `verifierAddress` of `addEd25519` | `CAW2Z46INPO5VIJEILMYSSEOLBVJIIII5GOE3TN5EUURSRM2FJCF7AJ6` | `CBOOZV2BK5OETGL4Q4KGEBESPRLJFN7DOFWDT7OZGLD7EQEZUVOWUEMC` |
| Relayer | `relayerUrl` | `https://smart-account-relayer-proxy-next.soneso.workers.dev` | your app sets it; see [Mainnet submission](trust-and-deployment.md#mainnet-submission) |
| Native XLM token | `tokenContract` of `transfer` | `CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC` | `CAS3J7GYLGXMF6TDJBBYYSE3HQ6BBSMLNUQ34T6TZMYMW2EVH34XOWMA` |
| Simple threshold policy | `policyAddress` | `CAZ2WFUDXGX265LOEARFEOYYUL6F4BYWXZLGUAWZNJY3MRFPNLSZVS4S` | `CA5YFFXY2ZKR3676EYNKEH6T7QEMWVGGPV7J2POZ27FNHCQGFKD6AIEN` |
| Weighted threshold policy | `policyAddress` | `CDBYLFLUNPAYGE3AHZSMB4TFWECFCCHX6CJFMFO6HRPKK2W5PFU2LCKE` | `CD4U2LCISSOJ4JL3OKQDD7F732D67BG3CGHIOSTPWKUNLCYKE4G4MFOT` |
| Spending limit policy | `policyAddress` | `CC3CEYQAP6NPNFIYSWL5MVZRCPJZGWX4XO7WDEJOUVGO2FZX5OONYPA5` | `CDB2CVES2QMAL73US4EEAM43B4V3MBEP4K6I2UM7XZ25O4GGQE5CY3UG` |

The testnet values are those of the KMP demo app, kept current in [DemoConfig.kt](../../smart-account-demo/shared/src/commonMain/kotlin/com/soneso/smartdemo/config/DemoConfig.kt); testnet resets can change them. The mainnet account code, verifiers, and policies come from the deployment records of the reference smart-account-kit: [stellar-accounts 0.8](https://github.com/stellar/smart-account-kit/blob/main/docs/deployments-stellar-accounts-0.8-2026-10-25.md) for the account code and the policies, and [Protocol 27](https://github.com/stellar/smart-account-kit/blob/main/docs/deployments-protocol-27-2026-07-09.md) for the verifiers.

## Support another smart-account contract

The library ships two layers. The kit on this page is the `oz` layer (`com.soneso.stellar.sdk.smartaccount.oz`): `OZSmartAccountKit` and its managers implement the OpenZeppelin smart account. An implementation for another smart account contract builds on the `core` layer (`com.soneso.stellar.sdk.smartaccount.core`), which holds:

- `SmartAccountUtils`: signature normalization, public key extraction, deployment salt, and address derivation.
- The error catalog: `SmartAccountException` and its codes in `SmartAccountErrorCode`.
- The Soroban auth payload hashes `SmartAccountAuth.buildAuthPayloadHash` and `buildSourceAccountAuthPayloadHash`.

The signer, signature, auth payload, and digest types in `core` follow the formats of the OpenZeppelin contracts. Use them only when your contract accepts those formats; otherwise define types for your contract. The passkey prompt `WebAuthnProvider` (package `oz`) and the platform providers (package `com.soneso.stellar.sdk.smartaccount`) work for any implementation.

`SmartAccountException` is `sealed`. Report errors with its concrete classes, built through the factories of their companions such as `ValidationException.invalidInput(field, reason)`, or with exception types of your own. `SmartAccountException.wrapError` wraps a foreign error in the class of an error code.

## Guides

| Guide | Contents |
|-------|----------|
| [Onboarding](onboarding.md) | Smart accounts, passkeys, signers, context rules, policies, the services, the lifecycle |
| [Trust and deployment](trust-and-deployment.md) | Device approval, code identity, deployers, recovery limits, compatibility |
| [Android](webauthn-android.md) | Digital Asset Links, Credential Manager provider, encrypted storage |
| [iOS and macOS](webauthn-apple.md) | Associated domains, AuthenticationServices provider, Keychain storage |
| [Browser](webauthn-web.md) | Relying party ID, browser provider, IndexedDB storage |
| [API reference](api-reference.md) | Every public type and method |
| [Demo app](../../smart-account-demo) | A testnet app for Android, iOS, macOS, and the browser, external-wallet signers included |
