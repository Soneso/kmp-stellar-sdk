# Build a wallet with the Smart Account Kit

This guide shows the tasks of a wallet app in the order in which an app grows: the first wallet, reconnecting, more signers, more devices, limits, and several signers on one operation. The [onboarding guide](onboarding.md) explains the terms, and the [API reference](api-reference.md) documents every call.

The examples are `suspend` code and use these imports:

```kotlin
import com.soneso.stellar.sdk.*
import com.soneso.stellar.sdk.smartaccount.core.*
import com.soneso.stellar.sdk.smartaccount.oz.*
```

## Set up the kit

Your app works with one object, the kit. You supply the platform parts below it (passkey provider, storage, and optionally an adapter for external wallets), and the kit talks to the Soroban RPC, the relayer, and the indexer. It also reads from Horizon when a device connects to a wallet for the first time:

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

`OZSmartAccountKit` is the single entry point. It holds the configuration and the connection state (`isConnected`, `isHeadless`, `credentialId`, `contractId`) and exposes all operations through its managers.

`WebAuthnProvider` is the interface to the platform's passkeys: it shows the biometric prompt and returns the passkey's data. Use the provider of your platform page, or implement the interface yourself.

`StorageAdapter` persists the passkey records and the session. The SDK brings `KeychainStorageAdapter` and `UserDefaultsStorageAdapter` for Apple platforms, `AndroidStorageAdapter`, `IndexedDBStorageAdapter` and `LocalStorageAdapter` for the browser, and `InMemoryStorageAdapter` for tests.

`kit.externalSigners` is the one place for signers that are not passkeys. Set an adapter for external wallets, such as WalletConnect, or for Ed25519 signers, such as an HSM or a remote signing service, in the config, or register keys at runtime. The [demo app](../../smart-account-demo) has examples.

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

You create the kit once from a configuration. This one runs on testnet:

```kotlin
fun createKit(webauthnProvider: WebAuthnProvider, storage: StorageAdapter): OZSmartAccountKit {
    val config = OZSmartAccountConfig(
        rpcUrl = "https://soroban-testnet.stellar.org",
        networkPassphrase = Network.TESTNET.networkPassphrase,
        accountWasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1",
        webauthnVerifierAddress = "CB26VN37RCVNTHJZDEPK6IRO2MMTS3Z2IEO5JD5BINY2OOJ5KKJG7NKY",
        relayerUrl = "https://smart-account-relayer-proxy-next.soneso.workers.dev",
        webauthnProvider = webauthnProvider,
        storage = storage
    )
    return OZSmartAccountKit.create(config)
}
```

The passkey provider and the storage differ by platform. The page for your platform shows how to create both and what the platform needs for passkeys; its `createKit` builds this configuration with the platform's provider and storage: [Android](webauthn-android.md), [iOS and macOS](webauthn-apple.md), [browser](webauthn-web.md). [OZSmartAccountConfig](api-reference.md#ozsmartaccountconfig) describes every field, and [Network values](api-reference.md#network-values) lists the contract values for testnet and mainnet.

Keep the kit and use it for every call. When you discard it, for example with its Android Activity, call [close](api-reference.md#close).

## Create a wallet and send a transfer

This example runs on testnet. It creates and funds a wallet and sends 10 XLM.

```kotlin
const val XLM_TESTNET = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC" // native XLM token contract

// recipient: an account that exists on testnet (G...) or a contract (C...)
suspend fun quickStart(kit: OZSmartAccountKit, recipient: String) {
    // Creates a passkey (one biometric prompt), deploys the wallet through the relayer,
    // connects the kit, and funds the wallet with XLM that a temporary Friendbot
    // account transfers to it (testnet only).
    val wallet = kit.walletOperations.createWallet(
        userName = "Alice",
        autoSubmit = true,
        autoFund = true,
        nativeTokenContract = XLM_TESTNET
    )
    println("Wallet ${wallet.contractId}")
    if (wallet.fundResult?.success != true) {
        println("Not funded: ${wallet.fundResult?.error?.message}")
        return
    }

    // Signs with the passkey (one biometric prompt); the relayer pays the fee.
    val result = kit.transactionOperations.transfer(
        tokenContract = XLM_TESTNET,
        recipient = recipient,
        amount = "10"
    )
    println(if (result.success) "Sent: ${result.hash}" else "Failed: ${result.error}")
}
```

`createWallet` returns a `CreateWalletResult` with the passkey's `credentialId`, the wallet address `contractId`, and the deployment `transactionHash`. A failed funding does not throw: `fundResult` reports it, and the wallet stays created and connected.

`transfer` takes a decimal amount and converts it with the token's decimals. It returns a `TransactionResult`: `success` is true only when the network confirmed the transaction as successful. Otherwise `error` holds the reason: the transaction was not sent, failed, or was not confirmed in time. `contractCall` calls a function of any contract the same way; [contractCall](api-reference.md#contractcall) has an example.

`kit.disconnect()` logs the user out: it ends the connection and removes the saved session.

## Handle errors

Kit operations throw subclasses of `SmartAccountException`:

```kotlin
try {
    kit.walletOperations.createWallet(userName = "Alice", autoSubmit = true)
} catch (e: SmartAccountException) {
    when (e) {
        is WebAuthnException.Cancelled -> println("The user closed the passkey prompt")
        is TransactionException.SimulationFailed -> println("The contract refused: ${e.message}")
        is TransactionException.SubmissionFailed -> println("Submission failed: ${e.message}")
        else -> println("Error ${e.code.code}: ${e.message}")
    }
}
```

The [API reference](api-reference.md#errors) lists every error and its code. When `createWallet` throws after the passkey prompt, the passkey exists already: [Deployment outcomes](api-reference.md#deployment-outcomes) says how to go on with it.

## Reconnect at app start

Reconnect in two steps. At app start, restore the saved session without a prompt. When no session restores, show a Connect button that prompts for the passkey. `connectWallet` returns a [ConnectWalletResult](api-reference.md#connectwalletresult), or `null` when it did not connect.

```kotlin
// At app start: no prompt. Returns false when the app must show the Connect button.
suspend fun restore(kit: OZSmartAccountKit): Boolean =
    kit.walletOperations.connectWallet() is ConnectWalletResult.Connected

// When the user taps Connect: prompts for the passkey.
suspend fun connect(
    kit: OZSmartAccountKit,
    pickWallet: suspend (candidates: List<String>) -> String // your picker UI
): ConnectWalletResult? {
    val options = OZWalletOperations.ConnectWalletOptions(prompt = true)
    val result = kit.walletOperations.connectWallet(options)
    if (result !is ConnectWalletResult.Ambiguous) return result
    // Several addresses derived from this passkey hold a contract. The kit did not
    // connect; connect with the address the user picks. That call prompts again.
    val chosen = pickWallet(result.candidates)
    return kit.walletOperations.connectWallet(
        OZWalletOperations.ConnectWalletOptions(credentialId = result.credentialId, contractId = chosen)
    )
}
```

A network error during the restore throws and keeps the session, so the app can try again. A session lasts 7 days (`sessionExpiryMs`). Every connect and every restore saves it again, so the 7 days start again each time.

The restore without a prompt works only for a wallet this device has verified before. When the saved session belongs to a wallet this device has not verified, `connectWallet()` returns `null`, and the app shows the Connect button. [Device approval](#device-approval) explains when a device has verified a wallet, and [When a connect fails](#when-a-connect-fails) lists the errors of a connect.

With `fresh = true`, the connect skips the session and always prompts, for example before a sensitive operation. [connectWallet](api-reference.md#connectwallet) lists every option.

## Add signers

A wallet starts with one signer, the passkey that created it, on context rule 0 (the Default rule, which matches every operation). With that passkey alone, the wallet is lost when the passkey is lost. A rule without policies needs every one of its signers, so a second passkey that can sign on its own needs a threshold of 1 on the rule. The threshold is a [policy](onboarding.md#policies), a contract that adds a condition to a rule. Install the threshold first, then add the passkey. The connected passkey authorizes both steps:

```kotlin
const val THRESHOLD_POLICY_TESTNET = "CAZ2WFUDXGX265LOEARFEOYYUL6F4BYWXZLGUAWZNJY3MRFPNLSZVS4S" // simple threshold policy

suspend fun addSecondPasskey(kit: OZSmartAccountKit): String {
    // 1. One signer of rule 0 is enough from now on.
    val policy = kit.policyManager.addSimpleThreshold(
        contextRuleId = 0u,
        policyAddress = THRESHOLD_POLICY_TESTNET,
        threshold = 1u
    )
    check(policy.success) { policy.error ?: "add_policy failed" }

    // 2. Create the second passkey (one prompt) and add it to rule 0.
    val added = kit.signerManager.addNewPasskeySigner(contextRuleId = 0u, userName = "Alice, second passkey")
    check(added.transactionResult.success) { added.transactionResult.error ?: "add_signer failed" }
    return added.credentialId
}
```

Each of the two passkeys now signs alone: a kit connected with either one calls `transfer` as before. On this device, the new passkey connects with `connectWallet(OZWalletOperations.ConnectWalletOptions(credentialId = ...))` and the credential ID that `addSecondPasskey` returned. [Connect on another device](#connect-on-another-device) shows how it connects elsewhere.

Without the threshold, rule 0 needs both passkeys. A call signed by only one of them throws `TransactionException.SimulationFailed`, and both sign together as [Sign with several signers](#sign-with-several-signers) shows. Installing the threshold afterwards needs both signatures too. A signer that should act under conditions of its own gets a rule of its own, as [Limit what a signer can do](#limit-what-a-signer-can-do) shows.

## Connect on another device

The user's passkeys reach their other devices through the passkey provider, such as iCloud Keychain or Google Password Manager. The kit's records stay on the device that wrote them.

### Device approval

A passkey proves that the user holds a key. It does not prove that the wallet at an address is one your app created, or that the passkey controls it. Before a device trusts a wallet for a passkey, the kit checks:

- the wallet runs code your app accepts ([Code identity](trust-and-deployment.md#code-identity));
- for the passkey that created the wallet, the creation transaction matches the way your app creates wallets: an [accepted deployer](trust-and-deployment.md#change-the-deployer), accepted account code, [accepted policies](trust-and-deployment.md#policy-sets), and this passkey as the single signer;
- the passkey is a signer of its context rule and produces a valid signature.

A device runs the creation check once per passkey and wallet and stores the result in the passkey's record. That stored result is the device's approval of the wallet. On an approved wallet, a saved session restores without a prompt. The code and context-rule checks run on every connect.

### Which passkey connects where

| Passkey | How it connects |
|---------|-----------------|
| The passkey that created the wallet | `connectWallet` on any device. The wallet sits at an address derived from the passkey, and a new device verifies its creation. |
| A passkey added on this device with `addNewPasskeySigner` | `connectWallet` on this device. Its record names the wallet and the rule. |
| A passkey added on another device, or synced to this one | `connectWallet` after `confirmPasskeySigner` on this device. That call needs a connection made with a passkey this device has approved. |
| A passkey that the app registered itself and added with [addPasskey](api-reference.md#addpasskey) while attached by `connectToContract` | Only through `connectToContract`, signing with `selectedSigners`. No device holds an approval it can build on. |

When the app's storage is lost, a device keeps working with the creating passkey: `connectWallet` derives the address and verifies the creation again. An added passkey loses its record; it connects again after `confirmPasskeySigner` from a connection with an approved passkey.

### Connect an added passkey on another device

A passkey that was added on another device, or synced to this one, connects after this device has learned once that it belongs to the wallet:

1. Connect with the passkey that created the wallet. The kit can verify the wallet with it.
2. Call `confirmPasskeySigner` with the credential ID of the added passkey. The user confirms with the added passkey, and the kit stores its record on this device.
3. Connect with the added passkey.

```kotlin
suspend fun connectAdded(kit: OZSmartAccountKit, addedCredentialId: String?): ConnectWalletResult? {
    val creator = kit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(fresh = true))
    if (creator !is ConnectWalletResult.Connected) return creator
    val addedId = addedCredentialId ?: kit.walletOperations.authenticatePasskey().credentialId
    kit.signerManager.confirmPasskeySigner(addedId)
    return kit.walletOperations.connectWallet(
        OZWalletOperations.ConnectWalletOptions(credentialId = addedId, contractId = creator.contractId)
    )
}
```

The user sees several passkey prompts, so tell them which passkey to pick in each: first the creating one, then the added one. Pass the credential ID of the added passkey if your app has it in its own records; with `null`, [authenticatePasskey](api-reference.md#authenticatepasskey) shows a prompt in which the user picks the added passkey, and returns its credential ID.

When the user cannot use the creating passkey on this device, or it is no longer a signer of rule 0, this device cannot approve the added passkey. The app then opens the wallet by its address, as the next section describes.

### Connect by address without a passkey

`connectToContract(contractId)` attaches the kit to a wallet by address. It uses no passkey, removes a saved session, and saves none. It checks only that the contract exists and runs accepted code. It verifies neither the wallet's creation nor that any passkey controls it, so do not show such a wallet as a verified deposit address. The single-passkey methods throw `WalletException.HeadlessConnection` on this connection; operations go through `selectedSigners`. Backends and agents with their own keys use it. [connectToContract](api-reference.md#connecttocontract) has a signing example.

### When a connect fails

A connect that cannot verify the wallet throws one of these errors:

| Error | Meaning | What to do |
|-------|---------|------------|
| `WalletException.CodeNotAccepted` | The wallet runs code outside `acceptedWasmHashes`. | Show that the wallet runs unknown code. See [Code identity](trust-and-deployment.md#code-identity). |
| `WalletException.ProvenanceUnverified` | The creation could not be verified; `reason` says why. | Depends on the `reason`; [WalletProvenanceReason](api-reference.md#walletprovenancereason) lists each with what to do. |
| `WalletException.OwnershipUnverified` | The passkey is not a verified signer of the wallet, or its signature failed. | Connect with the right passkey, or confirm it with `confirmPasskeySigner`. |
| `WalletException.IndexerBehind` | The indexer has not reached the wallet's creation. | Retry later. |
| `WalletException.NotFound` | No wallet exists at the passkey's addresses. | Create a wallet, or check the deployer settings. |

The first three end the kit's connection to that wallet. Log the `reason` of `ProvenanceUnverified`: most causes lie in your config or in a server, and the user cannot remove them.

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

Under this rule the key can call `transfer` on the XLM contract and nothing else, because the spending limit accepts only transfers. A policy limits only the rule it is installed on: keep the limited key off every other rule, or it can transfer without the limit. [Policy scope](onboarding.md#policy-scope) explains how the contract picks the rule.

The key then signs its transfers through the multi-signer methods, for example `multiSignerTransfer` with `selectedSigners = listOf(SelectedSigner.Wallet("GDAT5..."))`, once its key is registered, as [Sign with several signers](#sign-with-several-signers) shows. For a custom policy contract, use `addPolicy` with the install parameters that contract defines.

## Sign with several signers

`kit.multiSignerManager` signs one operation with several signers: `multiSignerTransfer`, `multiSignerContractCall`, and `multiSignerExecuteAndSubmit`. The managers that change signers, rules, and policies take the same `selectedSigners` parameter; there an empty list, the default, signs with the connected passkey alone. The multi-signer methods need at least one entry. A non-empty list signs with exactly the listed signers, so list the connected passkey too when it must sign. Each entry names one signer:

| Signer | Entry | Signing key |
|--------|-------|-------------|
| Passkey | `SelectedSigner.Passkey` | the passkey on the device |
| Stellar account | `SelectedSigner.Wallet(address)` | `kit.externalSigners.addFromSecret(...)` or the `externalWallet` adapter |
| Ed25519 key | `SelectedSigner.Ed25519(verifierAddress, publicKey)` | `kit.externalSigners.addEd25519FromRawKey(...)` or the `externalEd25519Adapter` |

The wallet's rules say who may sign. The kit can sign for a Stellar account or an Ed25519 key only after you registered its key with `kit.externalSigners`, or set an adapter in the config. A passkey entry needs the passkey's key data, which the wallet's rules hold. This example sends a transfer that a passkey and a Stellar account sign together:

```kotlin
suspend fun passkeyEntry(kit: OZSmartAccountKit, credentialId: String): SelectedSigner.Passkey {
    val signer = kit.contextRuleManager.listContextRules()
        .flatMap { it.signers }
        .filterIsInstance<ExternalSigner>()
        .first {
            it.verifierAddress == kit.config.webauthnVerifierAddress &&
                SmartAccountBuilders.signerMatchesCredentialId(it, credentialId)
        }
    return SelectedSigner.Passkey(
        credentialId = credentialId,
        credentialIdBytes = Util.base64urlDecode(credentialId),
        keyData = signer.keyData
    )
}

suspend fun sendWithBoth(
    kit: OZSmartAccountKit,
    credentialId: String,
    accountSecretSeed: String,
    recipient: String
): TransactionResult {
    val account = SelectedSigner.Wallet(kit.externalSigners.addFromSecret(accountSecretSeed))
    return kit.multiSignerManager.multiSignerTransfer(
        tokenContract = XLM_TESTNET,
        recipient = recipient,
        amount = "10",
        selectedSigners = listOf(passkeyEntry(kit, credentialId), account)
    )
}
```

For the connected passkey, pass `kit.credentialId`. On a wallet opened with `connectToContract`, pass the credential ID from your own records, and list only the signers the rule needs.

The kit picks the context rule that matches the operation and the signers. When it cannot choose one rule, the call throws `ValidationException.InvalidInput`; name the rules through `resolveContextRuleIds`, as [Context rule resolution](api-reference.md#context-rule-resolution) describes. [Multi-signer operations](api-reference.md#multi-signer-operations) has the signatures and examples.

## Deploy a wallet later

With `autoSubmit = false`, `createWallet` creates the passkey and signs the deployment without sending it. The kit keeps its current connection and session. To deploy the wallet later, call `deployPendingCredential` with the passkey's credential ID. It builds a new deployment from the stored passkey record, sends it, and connects the kit to the wallet:

```kotlin
val wallet = kit.walletOperations.createWallet(userName = "Alice", autoSubmit = false)
// Later, for example when the user has finished your sign-up:
val deployed = kit.walletOperations.deployPendingCredential(credentialId = wallet.credentialId, autoSubmit = true)
println("Deployed ${deployed.contractId} in ${deployed.transactionHash}")
```

If you passed `policies` to `createWallet`, pass the same map here. The same call retries a deployment that failed.

To send the deployment yourself, take it from the result of `createWallet`. The field depends on your deployer:

- With a `deployerKeypair` of your own, `signedTransactionXdr` holds the signed deployment transaction.
- With the shared default deployer or a `deployerSigner`, `relayerPayload` holds what a relayer needs; [RelayerDeploymentPayload](api-reference.md#relayerdeploymentpayload) shows how to send it.

Once the network has confirmed the deployment, connect with `ConnectWalletOptions(credentialId = wallet.credentialId)`. [createWallet](api-reference.md#createwallet) describes the states a deployment leaves behind.

## Go to mainnet

Every example in this guide runs on testnet. [Before mainnet](trust-and-deployment.md) lists what to settle before your app ships: the submission route, the deployer, and the settings that keep released wallets reachable.
