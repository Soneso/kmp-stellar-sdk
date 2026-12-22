# Smart accounts API reference

This page lists the public types of the smart-account packages of the KMP Stellar SDK with their members, parameters, return values, and errors, and the [network values](#network-values). Read it to look up a call. The [guide](guide.md) shows the tasks end to end, the [onboarding guide](onboarding.md) explains the concepts, [Before mainnet](trust-and-deployment.md) covers the decisions for a release, and the platform pages for [Android](webauthn-android.md), [iOS and macOS](webauthn-apple.md), and the [browser](webauthn-web.md) cover the platform setup.

The types live in three packages; [Support another smart-account contract](#support-another-smart-account-contract) explains the layers:

- `com.soneso.stellar.sdk.smartaccount.core`: the signer, signature, auth digest and payload, error, builder, and utility types.
- `com.soneso.stellar.sdk.smartaccount.oz`: the kit with its configuration, operations, managers, events, and indexer and relayer clients; the provider and storage interfaces; the stored types.
- `com.soneso.stellar.sdk.smartaccount`: the platform providers and storage adapters.

## Contents

- [Conventions](#conventions)
- [OZSmartAccountKit](#ozsmartaccountkit)
- [OZSmartAccountConfig](#ozsmartaccountconfig)
- [Network values](#network-values)
- [Wallet operations](#wallet-operations)
- [Transaction operations](#transaction-operations)
- [Credential management](#credential-management)
- [Signer management](#signer-management)
- [Context rule management](#context-rule-management)
- [Policy management](#policy-management)
- [Multi-signer operations](#multi-signer-operations)
- [External signer management](#external-signer-management)
- [Events](#events)
- [Errors](#errors)
- [Constants](#constants)
- [WebAuthn provider](#webauthn-provider)
- [Storage and adapters](#storage-and-adapters)
- [Indexer client](#indexer-client)
- [Relayer client](#relayer-client)
- [Support another smart-account contract](#support-another-smart-account-contract)
- [Auth helpers](#auth-helpers)
- [Builders](#builders)
- [Utilities](#utilities)
- [Signer and signature types](#signer-and-signature-types)

## Conventions

These rules hold for every method that names the parameter or behavior. The method entries do not repeat them.

### Signer selection

The signer, policy, and context rule managers take `selectedSigners: List<SelectedSigner>`, default empty. The multi-signer methods other than `submitWithMultipleSigners` require a non-empty list.

| `selectedSigners` | Who signs | Requirements |
|---|---|---|
| Empty | The connected passkey alone. `transfer`, `contractCall`, `adminContractCall`, `executeAndSubmit`, and `submit` always sign this way. | A connection made with a passkey: a connection from `connectToContract` throws `WalletException.HeadlessConnection` (2004). A missing `webauthnProvider` throws `ValidationException.InvalidInput` when the wallet has an entry to sign. A simulated authorization entry of another address throws `InvalidInput` before the prompt. |
| Not empty | Exactly the listed signers, through the pipeline of [submitWithMultipleSigners](#submitwithmultiplesigners). The connected passkey signs only when it is listed. | Each signing source available, as [SelectedSigner](#selectedsigner) describes. |

### Credential IDs

The kit stores a credential ID as unpadded Base64URL. The wallet operations, the credential manager, `confirmPasskeySigner`, and `lookupByCredentialId` take a credential ID as a `String` in Base64URL or standard Base64, padded or unpadded, and read the bytes it encodes. An empty ID, padding that does not fill the last group of four characters, or another invalid encoding throws `ValidationException.InvalidInput` (7003) before any request or prompt. [signerMatchesCredentialId](#smartaccountbuilders) returns `false` for such an ID.

### Submission route

`forceMethod: SubmissionMethod?` overrides the route of one call. With `null`, the default, a call goes through the relayer when `relayerUrl` is set, and through the RPC otherwise; [fundWallet](#fundwallet) uses the RPC also with a relayer.

```kotlin
enum class SubmissionMethod { RELAYER, RPC }
```

| Route | Who sources and pays the transaction |
|---|---|
| Relayer, simulation without a source-account authorization entry | The relayer's account. The kit sends the host function and the signed entries; the deployer needs no account. |
| Relayer, simulation with a source-account entry | The deployer sources and signs the envelope; the relayer pays through a fee bump. |
| RPC | The deployer sources and pays. |

The shared default deployer, a `deployerSigner` deployer, and a `deployerKeypair` without a secret key never source a transaction. A call that would need them as source throws `TransactionException.SubmissionFailed` (5003). Without a relayer or with `SubmissionMethod.RPC`, it throws after its input checks and before any prompt or request. For a source-account entry, it throws after the simulation and before signing. A custom `deployerKeypair` whose account does not exist throws `SubmissionFailed` with `AccountNotFoundException` as the cause: a deployment before its simulation, any other call after signing. `SubmissionMethod.RELAYER` without a relayer throws `SubmissionFailed`. [Deployers](trust-and-deployment.md#deployers) compares the deployer choices.

### Context rule resolution

Every signature names the context rule it uses; [Context rules](onboarding.md#context-rules) explains the concept. Methods that sign take `resolveContextRuleIds: ResolveContextRuleIds?`, default `null`, to supply the rule IDs yourself.

```kotlin
typealias ResolveContextRuleIds = suspend (
    entry: SorobanAuthorizationEntryXdr,
    index: Int
) -> List<UInt>
```

The kit calls the callback once for each authorization entry that the connected smart account signs, with the entry and its position in the list of entries. Return the ID of the rule that the call must use, as a list. The IDs you return replace the automatic choice for that entry.

The list has one ID for each call inside the entry. A simple operation, such as a token transfer, is one call, so the list has one ID:

```kotlin
// ruleId: the ID of the rule that the call must use
fun useRule(ruleId: UInt): ResolveContextRuleIds = { _, _ -> listOf(ruleId) }

suspend fun payWithRule(kit: OZSmartAccountKit, tokenContract: String, recipient: String, ruleId: UInt) =
    kit.transactionOperations.transfer(tokenContract, recipient, "10", resolveContextRuleIds = useRule(ruleId))
```

If the called contract calls further contracts that also need the wallet's authorization, the entry holds these calls as sub-invocations, and the list needs one ID for each of them too. Give the ID of the outer call first, then the IDs of its sub-invocations in the order of the entry, each followed by the IDs of its own sub-invocations. A call that appears twice needs its ID twice.

Automatic resolution reads the rules with an ID lower than `maxContextRuleScanId` and leaves out a rule whose `validUntil` lies before the latest ledger. The signers that sign are the connected passkey, or the `selectedSigners` of the call. When one rule for the context remains, it takes that rule. Among several, three steps compare each rule with the signers that sign; the first step that leaves exactly one rule decides:

1. A rule whose signers are exactly the signers that sign.
2. A rule without policies whose signers all sign.
3. When step 2 finds no rule and at least one signer signs: the one rule with policies whose signers include every signer that signs. Its policies decide on chain.

A Default rule matches any operation. Steps 1 and 2 prefer a rule for the specific context over a Default rule that qualifies in the same step. A create-contract invocation from a CAP-85 executable reference matches a Default rule, or a `CreateContractExternalRef` rule with the same owner whose `tag` is the UTF-8 text of the reference's tag bytes. A tag that is not valid UTF-8 matches only a Default rule. One from a Stellar Asset Contract executable matches no rule; pass its rule ID through the callback.

Resolution throws `ValidationException.InvalidInput`, naming the context in the printed form of [ContextRuleType](#contextruletype), in two cases:

- No rule for the context remains. Add an unexpired rule for the context or a Default rule, raise `maxContextRuleScanId`, or pass the rule ID through the callback. The message lists the rules left out as expired.
- Several rules remain after the three steps. Pass the rule IDs through the callback. The message lists the matching rules.

A rule ID passed through the callback for an expired rule fails in the contract with 3002 `UnvalidatedContext`.

### Wallet changes

A wallet change is a call to one of the wallet's own functions. These functions change its signers, policies, context rules, or code, or run a call through the wallet: `execute`, `upgrade`, `add_policy`, `remove_policy`, `add_signer`, `remove_signer`, `add_context_rule`, `remove_context_rule`, `batch_add_signer`, `update_context_rule_name`, and `update_context_rule_valid_until`.

The kit signs a wallet change only when your app asks for exactly that change. A contract that your app calls can ask the wallet to authorize further calls, and one of them could be a wallet change, for example `add_signer` with a signer of someone else. The kit therefore reads every authorization entry of the connected smart account after the simulation, before it asks any signer. What it does with a wallet change depends on the method your app called:

| Path | Methods | A wallet change |
|---|---|---|
| Generic: ordinary calls | `transfer`, `contractCall`, `submit`, `fundWallet`, `multiSignerTransfer`, `multiSignerContractCall`, `submitWithMultipleSigners` | Never signed. The method throws `ValidationException.InvalidInput` (7003). |
| Admin: calls that change the wallet | The methods of `kit.signerManager`, `kit.policyManager`, and `kit.contextRuleManager`; `executeAndSubmit`, `multiSignerExecuteAndSubmit`, `adminContractCall`, `multiSignerAdminContractCall` | Signed when it is the call that the method submits, and the only wallet change in the entry. The method throws `InvalidInput` for a second wallet change, for a wallet change inside another call, and for one that differs from the submitted call. |

A call without a wallet change passes on both paths. To call a wallet function that no manager method covers, such as `upgrade`, use [adminContractCall](#admincontractcall).

On the admin path the kit also checks:

- An `upgrade` root: the first argument is a 32-byte WASM hash listed in `acceptedWasmHashes`, the second is the smart account itself. Otherwise `InvalidInput`.
- The signers that `add_signer`, `batch_add_signer`, or `add_context_rule` adds. A Delegated signer that [addDelegated](#adddelegated) refuses, and a muxed contract address (`W...`), throw `ValidationException`. A signer value that is no valid signer throws `TransactionException.SigningFailed`.

The signing helpers [OZExternalSignerManager.signAuthEntry](#signauthentry), [signEd25519AuthDigest](#signed25519authdigest), and the [SmartAccountAuth](#smartaccountauth) functions `signAuthEntry` and `addRawSignatureMapEntry` make no wallet-change check.

### Account code check

Before it asks a signer for an authorization entry of the smart account, the kit reads the account's instance entry once. Code that `acceptedWasmHashes` does not list, or no WASM code, throws `WalletException.CodeNotAccepted`. A missing instance entry throws `TransactionException.SigningFailed`. [Code identity](trust-and-deployment.md#code-identity) explains the lists.

### Common errors

Every method that signs and submits a wallet transaction can throw these; the method entries list only what is specific to them:

- `WalletException.NotConnected` (2001): no wallet is connected.
- `WalletException.HeadlessConnection` (2004): see [Signer selection](#signer-selection).
- `WalletException.CodeNotAccepted` (2005): see [Account code check](#account-code-check).
- `ValidationException`: an invalid argument, a refused wallet change, or a failed rule resolution.
- `TransactionException`: `SimulationFailed` (5001), `SigningFailed` (5002), `SubmissionFailed` (5003).
- `WebAuthnException`: a passkey prompt failed. A `WebAuthnException` of the provider reaches the caller unchanged, such as `Cancelled` (4004) when the user dismissed the prompt. During authentication, any other exception of the provider except a `CancellationException` arrives as `AuthenticationFailed` (4002) with it as the cause.
- `CancellationException`: see [Cancellation](#cancellation).

A method that registers or asserts a passkey (`createWallet`, `connectWallet` when it prompts, `authenticatePasskey`, `addNewPasskeySigner`, `confirmPasskeySigner`) throws `WebAuthnException.NotSupported` (4003) without a `webauthnProvider`.

### Cancellation

The `suspend` functions of the kit, its operations and managers, and the indexer and relayer clients throw `CancellationException` when the app cancels their coroutine. Work already started may complete, and a submitted transaction stays submitted. `CancellationException` is not a `SmartAccountException`.

### Deployment outcomes

`createWallet` and `deployPendingCredential` with `autoSubmit = true` send the deployment and wait for it. The kit stores the transaction hash in `deploymentTransactionHash` as soon as it knows it. The outcome decides the result and the stored credential:

| Outcome | Call | Stored credential | Kit connection and session |
|---|---|---|---|
| The network confirms, in a ledger numbered 1 or higher, a transaction under the returned hash that contains this wallet creation exactly once | Returns | Approved: `DEPLOYED` with `birthWasmHash` ([CredentialDeploymentStatus](#credentialdeploymentstatus)) | Connected to the new wallet, `WalletConnected` emitted, session saved, or its write error in `sessionSaveError`; `autoFund` funds after this |
| The send request to the RPC fails, or the confirmed transaction is unavailable, has another hash, or does not contain the creation exactly once | Throws `TransactionException.SubmissionFailed` | `PENDING` with the hash | Unchanged |
| No confirmation within 10 polls, 2 seconds apart | Throws `TransactionException.Timeout` (5004) | `PENDING` with the hash | Unchanged |
| The relayer or the RPC refuses the deployment (for the RPC, a send status other than `PENDING` or `DUPLICATE`), the relayer gives no answer or no hash, or the transaction fails on chain | Throws `SubmissionFailed` | `FAILED`, unless a contract exists at the address | Unchanged |

After the confirmation, a storage error while the kit approves the credential throws `StorageException`; the wallet exists on chain. When the session save throws `StorageException.WriteFailed`, the result holds that error in `sessionSaveError`: the kit stays connected and usable in this process, and `autoFund` funds the wallet. The next app start may not restore that wallet by itself. A cancellation and any other error of the session save throw. The kit stores `PENDING` and `FAILED` on a best-effort basis and drops their storage errors. A contract read that fails counts as no contract, so a credential can be `FAILED` beside a deployed wallet.

#### After a call that throws

A `TransactionException` or a `StorageException` can come after the network received the creation, so the wallet may exist or still appear. Offering the creation again then gives the user a second passkey and possibly a second wallet; funds the user holds stay in the first. To finish the open creation while your app keeps running:

1. Before `createWallet`, keep the credential IDs that `kit.credentialManager.getAllCredentials()` returns. After the call threw, the record with a new `credentialId` is this call's; that ID is `id`. This holds while your app writes no other credential during the call: it creates one wallet at a time and adds no passkey. Without a new record, the kit sent nothing; offer the creation again.
2. Call `kit.walletOperations.connectWallet(ConnectWalletOptions(credentialId = id))`. The kit checks an existing wallet and connects, usually after one passkey prompt; without one, the call throws `WalletException.NotFound` without a prompt.
3. After `NotFound`, call `deployPendingCredential(id)` with the `policies` of the call that threw. After a `TransactionException`, or a `CredentialException.Invalid` for a creation the network already confirmed, repeat step 2 later.

## OZSmartAccountKit

```kotlin
class OZSmartAccountKit private constructor(...)
```

The entry point. It holds the configuration, the managers, the connection state, and the HTTP clients.

#### create

```kotlin
companion object {
    fun create(config: OZSmartAccountConfig): OZSmartAccountKit
}
```

Creates a kit for the configuration. It sends no request and loads no session; call [connectWallet](#connectwallet) to restore one.

Throws:

- `ConfigurationException.InvalidConfig`: `relayerUrl` or the resolved indexer URL is blank, uses neither HTTPS nor `http://localhost`, or has no host.

### Properties

| Property | Type | Description |
|---|---|---|
| `config` | `OZSmartAccountConfig` | The configuration. |
| `events` | `SmartAccountEventEmitter` | The [event emitter](#events). |
| `isConnected` | `Boolean` | `true` while the kit is connected to a contract, with or without a passkey. In-memory state only. |
| `isHeadless` | `Boolean` | `true` for a connection from `connectToContract`, which holds no passkey. |
| `credentialId` | `String?` | Base64URL credential ID of the connected passkey; `null` when not connected and for a headless connection. |
| `contractId` | `String?` | Address (`C...`) of the connected smart account; `null` when not connected. |
| `walletOperations` | `OZWalletOperations` | [Wallet operations](#wallet-operations). |
| `transactionOperations` | `OZTransactionOperations` | [Transaction operations](#transaction-operations). |
| `signerManager` | `OZSignerManager` | [Signer management](#signer-management). |
| `contextRuleManager` | `OZContextRuleManager` | [Context rule management](#context-rule-management). |
| `policyManager` | `OZPolicyManager` | [Policy management](#policy-management). |
| `credentialManager` | `OZCredentialManager` | [Credential management](#credential-management). |
| `multiSignerManager` | `OZMultiSignerManager` | [Multi-signer operations](#multi-signer-operations). |
| `externalSigners` | `OZExternalSignerManager` | [External signer management](#external-signer-management), built from `config.externalWallet` and `config.externalEd25519Adapter`. |
| `indexerClient` | `OZIndexerClient?` | [Indexer client](#indexer-client) for `config.effectiveIndexerUrl()`; `null` when there is none. |
| `relayerClient` | `OZRelayerClient?` | [Relayer client](#relayer-client) for `config.relayerUrl`; `null` without a relayer. |

#### disconnect

```kotlin
suspend fun disconnect()
```

Ends the connection, clears the stored session, and emits `WalletDisconnected` when a wallet was connected. When clearing the session throws, the kit is already disconnected and emits no event. Stored credentials stay. Safe to call when no wallet is connected.

Throws:

- `StorageException`: the storage adapter cannot clear the session. The connection has already ended; the saved session may remain, and no `WalletDisconnected` is emitted.

#### close

```kotlin
fun close()
```

Releases the RPC, Horizon, indexer, and relayer HTTP clients, the event listeners, and the in-memory keys of `externalSigners`. It keeps the connection state and the stored session; call `disconnect()` first to end the session. Do not use the kit after `close()`.

#### getDeployer

```kotlin
suspend fun getDeployer(): KeyPair
```

Returns the deployer keypair, as [effectiveDeployer](#effectivedeployer) does.

## OZSmartAccountConfig

```kotlin
data class OZSmartAccountConfig(
    val rpcUrl: String,
    val networkPassphrase: String,
    val accountWasmHash: String,
    val webauthnVerifierAddress: String,
    val deployerKeypair: KeyPair? = null,
    val sessionExpiryMs: Long = OZConstants.DEFAULT_SESSION_EXPIRY_MS,
    val signatureExpirationLedgers: Int = Util.LEDGERS_PER_HOUR,
    val timeoutInSeconds: Int = OZConstants.DEFAULT_TIMEOUT_SECONDS,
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

The configuration of a kit. The constructor throws `ConfigurationException` for a blank required field, an invalid hash, address, or policy map, and the field combinations the table names. It does not check the numeric fields; [create](#create) checks the relayer and indexer URLs. [Network values](#network-values) lists the testnet and mainnet contracts.

| Field | Description |
|---|---|
| `rpcUrl` | Soroban RPC URL. Required. |
| `networkPassphrase` | Network passphrase. Required. |
| `accountWasmHash` | WASM hash (64 hex characters) of the account code new wallets deploy. Required. |
| `webauthnVerifierAddress` | WebAuthn verifier contract (`C...`). Required. |
| `deployerKeypair` | Your own deployer, which signs deployments and sources RPC transactions. `null` uses the shared default deployer, unless `deployerSigner` is set. |
| `deployerSigner` | A deployer whose keys stay on your backend; see [OZDeployerSigner](#ozdeployersigner). Not together with `deployerKeypair`; its `address` must be an account (`G...`). |
| `sessionExpiryMs` | How long a `connectWallet()` without `credentialId` can restore the saved session, counted from the connect or restore that saved it; 7 days by default. |
| `signatureExpirationLedgers` | Ledgers a signature of the wallet's signers stays valid, 720 (about one hour) by default. The deployer's signature of a wallet creation and the funding transfer always use 720. |
| `timeoutInSeconds` | Time bounds of each transaction: `max_time = now + timeoutInSeconds`; `0` sets no upper bound. |
| `relayerUrl` | Relayer that submits and sponsors transactions; see [Submission route](#submission-route). |
| `indexerUrl` | Indexer a device reads a wallet's creation transaction from; `null` uses the network default ([effectiveIndexerUrl](#effectiveindexerurl)). |
| `webauthnProvider` | Platform passkey provider; see [WebAuthn provider](#webauthn-provider). |
| `storage` | Credential and session storage; the in-memory default keeps nothing across restarts. |
| `externalWallet` | Adapter that signs for `SelectedSigner.Wallet` signers; see [ExternalWalletAdapter](#externalwalletadapter). |
| `externalEd25519Adapter` | Adapter that signs for `SelectedSigner.Ed25519` signers; see [OZExternalEd25519SignerAdapter](#ozexternaled25519signeradapter). |
| `maxContextRuleScanId` | Rule scans and [Context rule resolution](#context-rule-resolution) read the rule IDs lower than this bound. |
| `defaultPolicies` | Policies the constructor of a new wallet installs on rule 0, keyed by policy contract (`C...`), at most 5; values from [PolicyInstallParams](#policyinstallparams)`.toScVal()`. |
| `useUpgradedAuthForWalletSigners`, `useUpgradedAuth` | Authorization formats; see [Compatibility flags](trust-and-deployment.md#compatibility-flags). |
| `authDigestSchemes` | Digest scheme per WASM hash, beside the built-in table of three builds; see [Code identity](trust-and-deployment.md#code-identity). |
| `acceptedWasmHashes` | Account code the kit connects to and signs for. `null` accepts `accountWasmHash` alone; a list must contain it, and every entry needs a digest scheme. |
| `acceptedDeployers` | Further deployer accounts (`G...`) whose derived addresses a passkey connect searches. |
| `acceptedBirthWasmHashes` | Account code a wallet may have been created with. `null` accepts `accountWasmHash` alone; a list must contain it. |
| `acceptedPolicySets` | Further constructor policy maps a wallet's creation may carry; each at most 5 entries keyed by contract addresses. See [Policy sets](trust-and-deployment.md#policy-sets). |
| `horizonUrl` | Horizon server for creation transactions the RPC does not hold; see [OZHorizonUrl](#ozhorizonurl). |

A list in `acceptedWasmHashes` or `acceptedBirthWasmHashes` throws `ConfigurationException.InvalidConfig` when it is empty, holds an entry that is not 64 hex characters, or lacks `accountWasmHash`. An `acceptedWasmHashes` entry without a digest scheme throws it too.

| Read-only property | Description |
|---|---|
| `resolvedAcceptedWasmHashes: List<String>` | The accepted account code as the kit applies it: lowercase, without duplicates. |
| `resolvedAcceptedBirthWasmHashes: List<String>` | The accepted creation code as the kit applies it. |

### Builder

```kotlin
companion object {
    fun builder(
        rpcUrl: String,
        networkPassphrase: String,
        accountWasmHash: String,
        webauthnVerifierAddress: String
    ): Builder
}
```

Returns a builder with one setter per optional field, named after the field, such as `relayerUrl(value)`; `build()` calls the constructor. `acceptedWasmHashes(value)` takes a list; without the call the default applies. `OZSmartAccountConfig.Builder(...)` with the same four parameters creates the same builder.

```kotlin
val config = OZSmartAccountConfig.builder(
    rpcUrl = "https://soroban-testnet.stellar.org",
    networkPassphrase = Network.TESTNET.networkPassphrase,
    accountWasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1",
    webauthnVerifierAddress = "CB26VN37RCVNTHJZDEPK6IRO2MMTS3Z2IEO5JD5BINY2OOJ5KKJG7NKY"
)
    .relayerUrl("https://smart-account-relayer-proxy-next.soneso.workers.dev")
    .webauthnProvider(provider)
    .storage(storage)
    .build()
```

#### createDefaultDeployer

```kotlin
companion object {
    suspend fun createDefaultDeployer(): KeyPair
}
```

Returns the shared default deployer, derived from `SHA-256("openzeppelin-smart-account-kit")`. Anyone can derive its key, so it only signs deployment authorizations and never sources a transaction.

#### effectiveDeployer

```kotlin
suspend fun effectiveDeployer(): KeyPair
```

Returns `deployerKeypair` when set; with `deployerSigner`, a keypair of its address without a secret key; otherwise the shared default deployer.

Throws:

- `ConfigurationException.InvalidConfig`: the default deployer cannot be derived.

#### effectiveIndexerUrl

```kotlin
fun effectiveIndexerUrl(): String?
```

Returns `indexerUrl`, or the default indexer of the network for testnet and mainnet; `null` for another network without `indexerUrl`.

#### effectiveHorizonUrl

```kotlin
fun effectiveHorizonUrl(): String?
```

Returns the Horizon URL that `horizonUrl` resolves to: SDF's Horizon on testnet and mainnet for `NetworkDefault`, the URL of `Custom` on any network, and `null` for `Disabled` and for `NetworkDefault` on another network.

### OZHorizonUrl

```kotlin
sealed interface OZHorizonUrl {
    data object NetworkDefault : OZHorizonUrl
    data object Disabled : OZHorizonUrl
    data class Custom(val url: String) : OZHorizonUrl
}
```

Where a device reads a wallet's creation transaction when the RPC does not hold it. SDF's Horizon keeps about one year of history; set `Custom` with a full-history server for older wallets. `Disabled` reads from the RPC only. A `Custom` URL that is blank, uses neither HTTPS nor `http://localhost`, or has no host throws `ConfigurationException.InvalidConfig`.

## Network values

The testnet values can change when the contracts are upgraded or testnet is reset, and a WASM entry can expire when its TTL is not extended; an expired entry can be restored. For a local network, deploy the contracts yourself from the [OpenZeppelin stellar-contracts](https://github.com/OpenZeppelin/stellar-contracts) repository.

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

## Wallet operations

```kotlin
class OZWalletOperations
```

Creates, deploys, and connects wallets. Reach it as `kit.walletOperations`.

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

Registers a passkey, stores its credential as `PENDING`, and builds the deployment of a new wallet at the address derived from the passkey and the deployer.

- `userName`: name shown in the passkey prompt and stored as the credential's nickname.
- `autoSubmit`: `true` sends the deployment and waits for it, with the results of [Deployment outcomes](#deployment-outcomes). `false` returns the signed transaction, or the relayer payload for the shared default deployer or a `deployerSigner`, and leaves the kit's connection and session as they are.
- `autoFund`: with `autoSubmit`, funds the new wallet through [fundWallet](#fundwallet) on testnet. A funding error does not throw; it is in `fundResult`.
- `nativeTokenContract`: the token contract of XLM; required with `autoFund`.
- `policies`: constructor policies for rule 0, the Default rule whose only signer is the new passkey. `null` uses `defaultPolicies`; a map must equal `defaultPolicies` or an entry of `acceptedPolicySets` ([Policy sets](trust-and-deployment.md#policy-sets)). A spending limit cannot install on rule 0, since it needs a CallContract rule. A simple threshold greater than 1 exceeds the signer count and does not install. A weighted threshold installs when the weights in its map add up to at least the threshold, whichever signers the map names; the passkey alone authorizes only when its own weight reaches the threshold.

To deploy a wallet created with `autoSubmit = false`, submit the returned transaction or payload yourself and then connect with `connectWallet(ConnectWalletOptions(credentialId = result.credentialId))`, or call [deployPendingCredential](#deploypendingcredential).

When the app cancels the call after the passkey prompt has returned, the call saves the credential as `PENDING` before it throws. A call canceled before the kit approves the credential does not mark it `FAILED`, approve it, or connect the kit. A later cancellation keeps the approval, and once the kit has connected, also the connection and any saved session.

Returns a [CreateWalletResult](#createwalletresult).

Throws:

- `WebAuthnException.RegistrationFailed` (4001): the passkey registration failed.
- `ValidationException.InvalidInput` (7003), before the prompt: `policies` equal neither `defaultPolicies` nor an entry of `acceptedPolicySets`. After it: the credential ID makes the signer key data longer than 256 bytes.
- `ValidationException`: `autoFund` without `nativeTokenContract`.
- `TransactionException.SubmissionFailed` (5003), before the prompt: the deployer holds no secret key and is no `deployerSigner`; or, with `autoSubmit`, the deployer cannot take the [route](#submission-route). Later: see [Deployment outcomes](#deployment-outcomes).
- `TransactionException.Timeout` (5004): see [Deployment outcomes](#deployment-outcomes).
- `TransactionException.SimulationFailed` (5001): the simulation of the deployment failed, also with `autoSubmit = false`.
- `TransactionException.SigningFailed` (5002): the `deployerSigner` threw or did not return a valid entry.
- `WalletException.CodeNotAccepted`: with `autoSubmit` and `autoFund`, the new wallet runs code outside `acceptedWasmHashes`; the kit disconnects from it and removes its session.
- `StorageException`: the credential cannot be stored.

```kotlin
val created = kit.walletOperations.createWallet(
    userName = "Alice",
    autoSubmit = true,
    autoFund = true,
    nativeTokenContract = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC"
)
println("Wallet ${created.contractId}, funded: ${created.fundResult?.success}")
```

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

Restores a saved session, or connects a passkey to its wallet. `ConnectWalletOptions` is nested in `OZWalletOperations`.

| Options | Behavior |
|---|---|
| Default | Restores the saved session without a prompt; returns `null` when none restores. |
| `prompt = true` | Restores the session; when none restores, prompts for a passkey. |
| `credentialId`, optionally `contractId` | Skips the session and connects this passkey. It prompts unless this device approved the wallet for the passkey or added the passkey to it. |
| `fresh = true` | Skips the session and always prompts; takes priority over `prompt`. |

A session restore succeeds without a prompt only when this device approved the session's wallet for its passkey, or added the passkey to it. It still checks the wallet's code, the build stored with the credential, and the passkey's context rule. The restore does not connect in these cases:

| Case | Events | Then |
|---|---|---|
| The session's wallet is not approved, even when the session has expired | `WalletDisconnected` when the kit was connected through it | Keeps the session; returns `null`, or prompts with `prompt = true` |
| The session of an approved wallet has expired | `SessionExpired`, then `WalletDisconnected` when the kit was connected through it | Ends the session; returns `null`, or prompts with `prompt = true` |
| The restore fails with `CodeNotAccepted`, `ProvenanceUnverified`, `OwnershipUnverified`, or `NotFound` | `WalletDisconnected` when the kit was connected through it | Ends the session; returns `null`, or prompts with `prompt = true` |

The kit clears only a session and a connection that did not change while the restore ran. A failed clear throws its `StorageException`, keeps the connection, and emits nothing. Other errors, such as a transport error, reach the caller and keep the session.

A connect with a passkey finds its wallet in three steps:

1. The target is `contractId`, else the contract the passkey's stored record names. A `contractId` must be an address derived from the passkey or that record's contract.
2. Without either, the kit reads the passkey's derived addresses, one for the configured deployer and one for each entry of `acceptedDeployers`. None with a contract throws `WalletException.NotFound`; exactly one is the target; several return `ConnectWalletResult.Ambiguous` with the unverified candidates.
3. The kit checks the target's code and the passkey's context rule, which must be unexpired and hold the passkey's signer exactly once. For a wallet this device approved, it checks the stored build against `acceptedBirthWasmHashes`; otherwise it verifies the wallet's creation ([Device approval](guide.md#device-approval)). Every passkey assertion the connect obtains, `fresh = true` included, must pass the WebAuthn verifier; a connect to a wallet this device has not approved always obtains one.

A verified connect stores the credential as approved (`DEPLOYED` with `birthWasmHash`), saves the session, connects the kit, and emits `WalletConnected`. When the passkey's record holds this device's approval of another wallet, the record stays unchanged and no session is saved. A refused connect keeps a connection the kit holds to another wallet.

Returns `null`, a `Connected` result, or an `Ambiguous` result; see [ConnectWalletResult](#connectwalletresult). After `Ambiguous`, let the user pick a candidate and connect again with the result's `credentialId` and the chosen `contractId`; that connect verifies the wallet and prompts.

Throws:

- `WalletException.NotFound` (2003): no contract at the target or at any derived address. For a `FAILED` credential whose contract is not on chain, retry the deployment with `deployPendingCredential` or remove the credential with `deleteCredential`.
- `WalletException.CodeNotAccepted` (2005): the contract runs code outside `acceptedWasmHashes`, or no WASM code.
- `WalletException.ProvenanceUnverified` (2006): the wallet's creation cannot be verified, or `contractId` is neither a derived address of the passkey nor its record's contract (reason `NOT_DERIVED_ADDRESS`, before any request). See [WalletProvenanceReason](#walletprovenancereason).
- `WalletException.OwnershipUnverified` (2007): the passkey neither created the wallet nor is an added passkey this device approved, its context rule does not hold it, or the verifier refuses its assertion.
- `WalletException.IndexerBehind` (2008): the indexer has not reached the wallet yet; retry later.
- `ValidationException.InvalidAddress` (7001): a malformed `contractId`.
- `ValidationException.InvalidInput` (7003): `contractId` without `credentialId`, an empty or malformed `credentialId`, or a prompt that returned another passkey than the requested one.
- `TransactionException.SubmissionFailed` (5003): the contract instance entry cannot be decoded.
- `TransactionException.SimulationFailed` (5001): the context rule read or the assertion check failed for another reason than a refusal.
- `StorageException`: the session or a credential cannot be read or saved. When the session cannot be saved, the kit keeps its previous connection and emits no `WalletConnected`.
- `IndexerException`: the indexer request failed.
- `SorobanRpcException`, `IllegalArgumentException`: an RPC request failed on the server, or its answer cannot be parsed; the session stays. A transport failure reaches the caller as its own type.
- `WebAuthnException`: the prompt failed.

```kotlin
// At app start: restore without a prompt
val restored = kit.walletOperations.connectWallet()

// On "Connect": prompt when no session exists
when (val result = kit.walletOperations.connectWallet(OZWalletOperations.ConnectWalletOptions(prompt = true))) {
    is ConnectWalletResult.Connected -> println("Connected to ${result.contractId}")
    is ConnectWalletResult.Ambiguous -> kit.walletOperations.connectWallet(
        OZWalletOperations.ConnectWalletOptions(
            credentialId = result.credentialId,
            contractId = pickWallet(result.candidates)
        )
    )
    null -> Unit // not reached with prompt = true
}
```

#### connectToContract

```kotlin
suspend fun connectToContract(contractId: String): String
```

Attaches the kit to a smart account by its address, without a passkey. The call checks that the contract exists and runs accepted code, then clears a saved session, sets the connection without a credential, and emits `HeadlessConnected`. A storage error while clearing the session is ignored; a later `connectWallet()` may then restore that session. It verifies neither the wallet's creation nor any signer; [Connect by address without a passkey](guide.md#connect-by-address-without-a-passkey) explains the limits. Signing on this connection goes through `selectedSigners`; `fundWallet` also works.

Returns `contractId`.

Throws:

- `ValidationException.InvalidAddress` (7001): `contractId` is not a contract address.
- `WalletException.NotFound` (2003): no contract instance exists at `contractId`.
- `WalletException.CodeNotAccepted` (2005): the contract runs code outside `acceptedWasmHashes`, or no WASM code. The kit does not connect; [CodeNotAccepted](#walletexception-properties) says what it clears.
- `TransactionException.SubmissionFailed` (5003): the contract instance entry cannot be decoded.
- `SorobanRpcException`, `IllegalArgumentException`: the existence check failed on the server, or its answer cannot be parsed.

```kotlin
val walletAddress = kit.walletOperations.connectToContract("CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC")

// Sign with an Ed25519 key registered on the kit
val verifier = "CAW2Z46INPO5VIJEILMYSSEOLBVJIIII5GOE3TN5EUURSRM2FJCF7AJ6"
val publicKey = kit.externalSigners.addEd25519FromRawKey(seedBytes, verifier)
kit.multiSignerManager.multiSignerTransfer(
    tokenContract = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC",
    recipient = "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ",
    amount = "10",
    decimals = 7,
    selectedSigners = listOf(SelectedSigner.Ed25519(verifierAddress = verifier, publicKey = publicKey))
)
```

#### authenticatePasskey

```kotlin
suspend fun authenticatePasskey(
    challenge: ByteArray? = null,
    credentialIds: List<String>? = null
): AuthenticatePasskeyResult
```

Signs a challenge with a passkey without connecting. The result proves nothing to `connectWallet`, which runs its own assertion.

- `challenge`: bytes to sign; `null` uses 32 random bytes.
- `credentialIds`: the [credential IDs](#credential-ids) the prompt offers; `null` offers every passkey of the relying party.

Returns an [AuthenticatePasskeyResult](#authenticatepasskeyresult).

Throws:

- `ValidationException.InvalidInput` (7003): an invalid credential ID, before the prompt; or a signature that is not strict DER.
- `WebAuthnException`: the provider's `WebAuthnException` unchanged; any other exception of the provider except a `CancellationException` as `AuthenticationFailed` (4002).
- `StorageException.ReadFailed` (8001): a stored credential cannot be read.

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

Builds and signs a new deployment from a stored credential, to deploy a wallet created with `autoSubmit = false` or to retry a failed deployment. The parameters behave as in [createWallet](#createwallet); pass the `policies` that `createWallet` used. The credential must not record an approved wallet or a context rule ID, and must hold a valid uncompressed P-256 key. Its `contractId` must be empty or the address derived from the credential ID, the configured deployer, and the network.

With `autoSubmit = false`, the call leaves the connection and the session as they are, and, for a signed transaction, stores its hash and the derived `contractId` with the credential. A deployment that fails to build marks the credential `FAILED`, unless a contract exists at its address. After you submit the result and the network confirms it, connect with `connectWallet(ConnectWalletOptions(credentialId = credentialId))`.

Returns a [DeployPendingResult](#deploypendingresult).

Throws:

- `CredentialException.NotFound` (3001): no stored credential with this ID.
- `CredentialException.Invalid` (3003), before any transaction: the credential records an approved wallet or a context rule ID, holds an invalid key, or names another address. A differing address means another deployer or network than the one `createWallet` used.
- `ValidationException`: `autoFund` without `nativeTokenContract`; `policies` outside the accepted maps; key data longer than 256 bytes.
- `TransactionException.SimulationFailed`, `SubmissionFailed`, `Timeout`, `SigningFailed`, `WalletException.CodeNotAccepted`: as for [createWallet](#createwallet). The deployer refusals come before the transaction is built and leave the credential unchanged.
- `StorageException`: the credential cannot be read or stored.

### Result types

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
    val fundResult: FundWalletResult? = null,
    val sessionSaveError: StorageException? = null
)
```

| Field | Description |
|---|---|
| `credentialId` | Base64URL credential ID of the new passkey. |
| `contractId` | Address of the wallet (`C...`). |
| `publicKey` | Uncompressed P-256 public key, 65 bytes. |
| `signedTransactionXdr` | Deployment transaction signed by your own `deployerKeypair`; `null` for the shared default deployer and a `deployerSigner`. |
| `transactionHash` | Hash of the confirmed deployment with `autoSubmit`; otherwise `null`. |
| `nickname` | The `userName`. |
| `relayerPayload` | The deployment for a relayer, for the shared default deployer and a `deployerSigner`; otherwise `null`. |
| `fundResult` | The funding outcome with `autoSubmit` and `autoFund`; otherwise `null`. |
| `sessionSaveError` | The `StorageException.WriteFailed` the session save threw after the confirmed creation; `null` when the save returned or without `autoSubmit`. When it is set, the kit is connected to the confirmed wallet in this process, but the session was not confirmed as saved, so the next app start may not restore the wallet by itself. |

#### DeployPendingResult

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

The fields of [CreateWalletResult](#createwalletresult) with the same names.

#### RelayerDeploymentPayload

```kotlin
data class RelayerDeploymentPayload(val func: String, val auth: List<String>)
```

The deployment of a wallet in the form a relayer takes. `createWallet` and `deployPendingCredential` return it with `autoSubmit = false` when your config uses the shared default deployer or a `deployerSigner`.

| Field | Description |
|---|---|
| `func` | The host function that creates the wallet, as base64 XDR. |
| `auth` | The deployer's signed authorization entry, as base64 XDR. |

To send the deployment yourself, pass both values to a relayer as the `func` and `auth` fields of its request body. The relayer builds the transaction with its own account and pays the fee. From your app, `kit.relayerClient` sends them:

```kotlin
import com.soneso.stellar.sdk.xdr.*

suspend fun sendDeployment(kit: OZSmartAccountKit, payload: RelayerDeploymentPayload): RelayerResponse =
    checkNotNull(kit.relayerClient).send(
        hostFunction = HostFunctionXdr.fromXdrBase64(payload.func),
        authEntries = payload.auth.map { SorobanAuthorizationEntryXdr.fromXdrBase64(it) }
    )
```

Once the network has confirmed the transaction, connect to the wallet with `connectWallet(ConnectWalletOptions(credentialId = result.credentialId))`.

#### FundWalletResult

```kotlin
data class FundWalletResult(
    val success: Boolean,
    val amount: String? = null,
    val transactionHash: String? = null,
    val error: SmartAccountException? = null
)
```

`amount` is the funded XLM on success, `transactionHash` the funding transaction when its submission returned one, and `error` the funding error on failure; retry with [fundWallet](#fundwallet).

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

`Connected` reports the connected wallet; `restoredFromSession` is `true` for a restore without a prompt. `Ambiguous` lists the derived addresses of the passkey that hold a contract, unverified; the kit's connection stays as it was. `Ambiguous` does not occur when `contractId` is set or the passkey's record names a contract. Only `Connected` has `contractId`.

#### AuthenticatePasskeyResult

```kotlin
data class AuthenticatePasskeyResult(
    val credentialId: String,
    val signature: WebAuthnSignature,
    val publicKey: ByteArray
)
```

The Base64URL credential ID, the normalized signature (compact, low-S), and the 65-byte public key when the credential is stored on this device, otherwise an empty array.

## Transaction operations

```kotlin
class OZTransactionOperations
```

Signs with the connected passkey and submits; [Multi-signer operations](#multi-signer-operations) sign with the signers you list. Reach it as `kit.transactionOperations`. The signing methods follow the [Conventions](#conventions) and throw the [Common errors](#common-errors).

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

Transfers a SEP-41 token from the smart account.

- `tokenContract`: the token contract (`C...`), such as the Stellar Asset Contract of XLM.
- `recipient`: an account (`G...`) or contract (`C...`).
- `amount`: a positive decimal string, such as `"10.5"`.
- `decimals`: the token's scale; `null` reads it with [fetchTokenDecimals](#fetchtokendecimals). XLM and wrapped classic assets use 7.

Returns a [TransactionResult](#transactionresult).

Throws:

- `ValidationException.InvalidAddress` (7001): an invalid token or recipient address.
- `ValidationException.InvalidInput` (7003): the recipient is the wallet itself.
- `ValidationException.InvalidAmount` (7002): an invalid amount, more fractional digits than `decimals` allows, `decimals` outside 0 to 38, or an amount in base units beyond the range of an `i128`.

#### fetchTokenDecimals

```kotlin
suspend fun fetchTokenDecimals(tokenContract: String): Int
```

Simulates the token's `decimals()` and returns its scale.

Throws:

- `ValidationException.InvalidAddress` (7001): `tokenContract` is not a contract address.
- `TransactionException.SimulationFailed` (5001): the simulation failed or returned no `u32`.

#### amountToBaseUnits

```kotlin
companion object {
    const val MAX_TOKEN_DECIMALS: Int = 38
    fun amountToBaseUnits(amount: String, decimals: Int): BigInteger
}
```

Converts a positive decimal string to base units with `decimals` places, in `0..MAX_TOKEN_DECIMALS`.

Throws:

- `ValidationException.InvalidAmount` (7002): scientific notation, an empty or non-numeric string, a value of zero or less, more fractional digits than `decimals`, or `decimals` out of range.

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

Calls `target.targetFn(targetArgs)` directly, with the smart account as the authorizing address, so a `CallContract(target)` rule or a Default rule applies. It signs on the generic path and refuses a [wallet change](#wallet-changes). `targetFn` holds at most 32 UTF-8 bytes, the size limit of a contract symbol; a longer or blank name throws `ValidationException.InvalidInput`, also in `adminContractCall` and `executeAndSubmit`.

```kotlin
// Approve a spender on a token; the expiration is an absolute ledger number
val result = kit.transactionOperations.contractCall(
    target = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC",
    targetFn = "approve",
    targetArgs = listOf(
        Scv.toAddress(Address(kit.contractId!!).toSCAddress()),
        Scv.toAddress(Address("GBVPKXWMAB3FIUJB6T7LF66DABKKA2ZHRHDOQZ25GBAEFZVHTBPJNOJI").toSCAddress()),
        Scv.toInt128(OZTransactionOperations.amountToBaseUnits("100", decimals = 7)),
        Scv.toUint32(expirationLedger)
    )
)
```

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

Calls `target.targetFn(targetArgs)` as `contractCall` does, on the admin path of [Wallet changes](#wallet-changes). Use it for a wallet function no manager builds, such as `upgrade` or `batch_add_signer`; use the managers for signers, policies, and rules, and `executeAndSubmit` for `execute`.

```kotlin
// Upgrade the wallet to a build listed in acceptedWasmHashes; the wallet is target and operator
val walletAddress = kit.contractId!!
kit.transactionOperations.adminContractCall(
    target = walletAddress,
    targetFn = "upgrade",
    targetArgs = listOf(
        Scv.toBytes(newWasmHash), // 32 bytes of uploaded WASM
        Scv.toAddress(Address(walletAddress).toSCAddress())
    )
)
```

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

Calls `target.targetFn(targetArgs)` through the smart account's `execute` function, so the smart account is the direct caller; a contract that checks its invoker, such as a policy, needs this. The authorization context is a call of the smart account itself, which a Default rule or a rule for the smart account's address matches. It signs on the admin path with `execute` as the wallet change. A `target` equal to the connected wallet fails the simulation with `SimulationFailed` (5001), because a contract cannot call itself.

```kotlin
// Raise the threshold of a simple threshold policy on rule 1
kit.transactionOperations.executeAndSubmit(
    target = "CAZ2WFUDXGX265LOEARFEOYYUL6F4BYWXZLGUAWZNJY3MRFPNLSZVS4S",
    targetFn = "set_threshold",
    targetArgs = listOf(
        Scv.toUint32(3u),
        kit.contextRuleManager.getContextRule(1u),
        Address(kit.contractId!!).toSCVal()
    )
)
```

#### submit

```kotlin
suspend fun submit(
    hostFunction: HostFunctionXdr,
    auth: List<SorobanAuthorizationEntryXdr>,
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Simulates, signs, and submits a host function the other methods do not build. `auth` holds initial entries and is usually empty; the simulation supplies them. It signs on the generic path and refuses a [wallet change](#wallet-changes).

#### fundWallet

```kotlin
suspend fun fundWallet(
    nativeTokenContract: String,
    forceMethod: SubmissionMethod? = null
): String
```

Funds the connected wallet on testnet: it funds a temporary account through Friendbot and transfers its balance, less the estimated fee of the transfer and 5 XLM, to the wallet. The temporary account signs and pays through the RPC, also with a relayer configured and on a headless connection; `SubmissionMethod.RELAYER` sends it through the relayer, which may refuse it. The transfer refuses a [wallet change](#wallet-changes).

Returns the funded amount in XLM as a decimal string.

Throws:

- `TransactionException.SubmissionFailed` (5003): the network is not testnet, before any request.
- `TransactionException`: a funding step failed.

### Result types

#### TransactionResult

```kotlin
data class TransactionResult(
    val success: Boolean,
    val hash: String? = null,
    val ledger: UInt? = null,
    val error: String? = null
)
```

The outcome of a submitted transaction. `success` is `true` only when the network reports the transaction successful. `hash` is set whenever the kit knows the hash: for a transaction the network reports, one the RPC refused, and one whose outcome is unknown. It is `null` after a relayer refusal. `ledger` is the ledger of a transaction the network reports. `error` holds the reason when `success` is `false`: the result XDR of a transaction that failed on chain, or why it was refused or its outcome is unknown. After a submission, the kit asks the RPC for the transaction up to 30 times, 3 seconds apart; `timeoutInSeconds` does not change this wait.

## Credential management

```kotlin
class OZCredentialManager
```

Reads and maintains the stored passkey credentials. Reach it as `kit.credentialManager`. A read failure throws `StorageException.ReadFailed` (8001) and a write failure `StorageException.WriteFailed` (8002); the entries do not repeat them. [StoredCredential](#storedcredential) describes the record.

| Method | Description |
|---|---|
| `suspend fun getCredential(credentialId: String): StoredCredential?` | The credential with this ID, or `null`. |
| `suspend fun getAllCredentials(): List<StoredCredential>` | Every stored credential. |
| `suspend fun getCredentialsByContract(contractId: String): List<StoredCredential>` | The credentials of one wallet. |
| `suspend fun getForConnectedWallet(): List<StoredCredential>` | The credentials of the connected wallet; empty when not connected. After a `createWallet` without `autoSubmit`, the kit is still on its previous wallet. |
| `suspend fun getPendingCredentials(): List<StoredCredential>` | The `PENDING`, `FAILED`, and `OCCUPIED` credentials. |
| `suspend fun updateNickname(credentialId: String, nickname: String?)` | Changes the nickname; `null` keeps it. Throws `CredentialException.NotFound` for an unknown ID. |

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

Stores a new `PENDING` credential for a passkey you registered yourself. `transports` holds authenticator hints such as `"internal"`; `deviceType` and `backedUp` take the registration's values, as [StoredCredential](#storedcredential) describes.

Throws:

- `CredentialException.AlreadyExists` (3002): a credential with this ID exists.
- `ValidationException`: an invalid ID or key.

#### saveCredential

```kotlin
suspend fun saveCredential(
    credentialId: String,
    publicKey: ByteArray,
    nickname: String? = null,
    contractId: String? = null
): StoredCredential
```

Stores a credential without deployment metadata and replaces a stored one with the same ID. A `null` `contractId` is stored as an empty string.

Throws:

- `ValidationException.InvalidInput` (7003): an invalid credential ID, or a key that is not an uncompressed P-256 point on the curve.
- `CredentialException.AlreadyExists` (3002): the stored credential records this device's approval of its wallet.

#### sync

```kotlin
suspend fun sync(credentialId: String): Boolean
```

Checks the credential's wallet on chain and returns whether the passkey controls it, as the table shows. A `false` result permits deletion; it does not prove that the passkey has no authority over the wallet. It does not check the wallet's current code, or the stored build of an approved wallet.

| Credential | Returns `true` when | Status change |
|---|---|---|
| Creating passkey, wallet approved | Rule 0 is unexpired and holds the passkey | None |
| Creating passkey, wallet not approved | The creation verifies with this passkey as its single constructor signer, and rule 0 is unexpired and holds the passkey | `OCCUPIED` or `FAILED` back to `PENDING` once the creation verifies and rule 0 is read, also when `sync` returns `false`; the next passkey connect approves |
| Creating passkey, creation outside the accepted configuration or with another public key | Never | `OCCUPIED` |
| Added passkey | The stored rule is unexpired and holds the passkey | Approved when added on this device; `FAILED` when the rule does not hold it and its addition transaction failed |

Throws:

- `CredentialException.NotFound` (3001): no credential with this ID.
- `ValidationException.InvalidInput` (7003): an invalid credential ID.
- `WalletException.ProvenanceUnverified`, `WalletException.IndexerBehind`: the creation cannot be verified for a reason that does not mark `OCCUPIED`; the credential stays unchanged.
- `TransactionException.SimulationFailed` (5001): a rule read failed for another reason than a missing rule.

#### syncAll

```kotlin
suspend fun syncAll(): SyncResult
```

Runs `sync` for every credential and reports each outcome. A credential whose sync throws does not stop the others.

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

enum class CredentialSyncOutcome {
    DEPLOYED, PENDING, FAILED, OCCUPIED, SIGNER_ABSENT, NOT_APPLICABLE, ERROR
}
```

`outcomes` maps each credential ID to its outcome, and each count field counts one outcome. `errors` holds the error of each `ERROR` outcome, which no count includes.

| Outcome | Meaning |
|---|---|
| `DEPLOYED` | `sync` returned `true`. |
| `PENDING`, `FAILED` | `sync` returned `false`; the credential has this status. |
| `OCCUPIED` | The address holds a wallet created outside the accepted configuration. |
| `SIGNER_ABSENT` | A `DEPLOYED` credential whose rule does not hold the passkey or has expired, or whose wallet is absent. |
| `NOT_APPLICABLE` | No context rule ID and a contract that is no derived address of the passkey. |
| `ERROR` | `sync` threw. |

#### deleteCredential

```kotlin
suspend fun deleteCredential(credentialId: String)
```

Checks the credential as `sync` does. Deletion is refused when `sync` returns `true` or throws, except when it throws `ProvenanceUnverified` with a permanent reason. A `false` result permits deletion; it does not prove that the passkey has no authority over the wallet.

Throws:

- `CredentialException.NotFound` (3001): no credential with this ID.
- `CredentialException.Invalid` (3003): `sync` returned `true`, or the check threw; the check's error is the cause.
- `StorageException.ReadFailed` (8001): the stored credential cannot be read; `clearAll()` removes such data.

#### clearAll

```kotlin
suspend fun clearAll()
```

Deletes every credential and the session, ends the connection, and emits `WalletDisconnected` when a wallet was connected. Each step runs even when an earlier one fails; the first failure is thrown at the end.

## Signer management

```kotlin
class OZSignerManager
```

Adds and removes the signers of a context rule. Reach it as `kit.signerManager`. Every method except `confirmPasskeySigner` signs on the admin path; the [Conventions](#conventions) for `selectedSigners`, `forceMethod`, and `resolveContextRuleIds` and the [Common errors](#common-errors) apply. The methods return a [TransactionResult](#transactionresult) unless noted. A rule without policies needs every one of its signers: once a signer is added to such a rule, every call the rule authorizes needs its signature too. [Add signers](guide.md#add-signers) shows an example.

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

Registers a new passkey and adds it to rule `contextRuleId` in one transaction. It needs a passkey connection to a wallet this device approved for that passkey, and an existing rule. After the prompt, it saves the new credential as `PENDING` with the rule ID and emits `CredentialCreated`. A call that the app cancels after the prompt has returned saves the credential before it throws.

- `userName`: name shown in the registration prompt.

| Outcome | Stored credential | Call |
|---|---|---|
| The network reports the transaction, and the rule holds the new signer | Approved: `DEPLOYED` | Returns the transaction's result |
| The network reports a failed transaction, and the rule does not hold the signer | `FAILED` | Returns a failed result |
| The network reports a successful transaction, and the rule does not hold the signer | `PENDING` | Returns the transaction's result |
| The relayer or the RPC refuses the transaction | `FAILED` | Returns a failed result |
| An error before the transaction leaves the device, such as a failed simulation | `FAILED` | Throws |
| Outcome unknown, a confirmation timeout included | `PENDING` | Returns a failed result with the hash when known |
| A send or poll request fails after the transaction left the device, or the rule read after it fails | `PENDING` | Throws |

A later `sync` or passkey connect approves a `PENDING` record once the rule holds the signer.

Returns an [AddPasskeySignerResult](#addpasskeysignerresult).

Throws:

- `WalletException.HeadlessConnection` (2004): the connection holds no passkey, also with `selectedSigners`; add a known key with `addPasskey`.
- `WalletException.OwnershipUnverified` (2007): this device has not approved the connected wallet for the connected passkey.
- `ValidationException.InvalidInput` (7003): no rule `contextRuleId`, or the registered key or credential ID is invalid.
- `CredentialException.AlreadyExists` (3002): a record of the registered credential exists.
- `TransactionException.SimulationFailed` (5001): the rule read after the transaction failed; the record stays `PENDING`.
- `WebAuthnException.RegistrationFailed` (4001): the registration failed.
- `StorageException`: a credential cannot be read or stored.

#### confirmPasskeySigner

```kotlin
suspend fun confirmPasskeySigner(credentialId: String, contextRuleId: UInt? = null): StoredCredential
```

Confirms on this device a passkey that is already a signer of the connected wallet, for example one added on another device, and stores its credential as approved. It needs a passkey connection to a wallet this device approved. It reads rule `contextRuleId`, or the rules with an ID lower than `maxContextRuleScanId` when `null`, and verifies a passkey assertion against the signer's key. It sends no transaction.

Returns the stored credential.

Throws:

- `ValidationException.InvalidInput` (7003): an invalid credential ID, or the passkey created the connected wallet. Also when several distinct signers carry its credential ID, or the signer has another verifier or an invalid key. Also when the prompt returned another credential, or the signature is not strict DER.
- `SignerException.NotFound` (6001): no rule read holds the passkey's signer exactly once while unexpired; the message names `maxContextRuleScanId` when the wallet has rules beyond it.
- `WalletException.HeadlessConnection` (2004), `WalletException.OwnershipUnverified` (2007): as for `addNewPasskeySigner`; `OwnershipUnverified` also when the verifier refuses the assertion.
- `TransactionException.SimulationFailed` (5001): a rule read failed for another reason than a missing rule, or the assertion check failed.
- `StorageException`: the credential cannot be read or stored.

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

Adds a passkey you registered yourself to a rule; it stores no credential. `publicKey` is the 65-byte uncompressed P-256 key, and `credentialId` the raw credential ID; together at most 256 bytes.

Throws:

- `ValidationException`: an invalid key size or credential ID.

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

Adds a Stellar account (`G...`) as a Delegated signer. [Security advisories](trust-and-deployment.md#security-advisories) explains why the kit adds no contract. The account signs as a [SelectedSigner](#selectedsigner)`.Wallet` entry, through a key registered with [addFromSecret](#wallet-signers) or the `externalWallet` adapter.

Throws:

- `ValidationException.InvalidAddress` (7001): no account address, a contract address included.
- `ValidationException.InvalidInput` (7003): the wallet itself or the shared default deployer.

```kotlin
kit.signerManager.addDelegated(
    contextRuleId = 1u,
    address = "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ"
)
```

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

Adds an Ed25519 key, checked by the Ed25519 verifier contract `verifierAddress` ([Network values](#network-values)). `publicKey` has 32 bytes.

Throws:

- `ValidationException`: an invalid verifier address or key size.

#### removeSigner

```kotlin
suspend fun removeSigner(
    contextRuleId: UInt,
    signerId: UInt,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult

suspend fun removeSigner(
    contextRuleId: UInt,
    signer: SmartAccountSigner,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Removes a signer from a rule, by its on-chain ID from [ParsedContextRule](#parsedcontextrule)`.signerIds`, or by value. For a rule without policies, the contract refuses to remove the last signer.

The call changes only the rule on chain. A key the kit holds in memory stays until [remove](#wallet-signers) or [removeEd25519](#removeed25519), and a stored passkey credential until [deleteCredential](#deletecredential).

Throws:

- `ValidationException`: the rule does not hold `signer`.

```kotlin
kit.signerManager.removeSigner(
    contextRuleId = 1u,
    signer = DelegatedSigner("GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ")
)
```

#### AddPasskeySignerResult

```kotlin
data class AddPasskeySignerResult(
    val credentialId: String,
    val publicKey: ByteArray,
    val transactionResult: TransactionResult
)
```

The Base64URL credential ID and the 65-byte public key of the new passkey, and the result of the addition.

## Context rule management

```kotlin
class OZContextRuleManager
```

Reads, adds, changes, and removes context rules. Reach it as `kit.contextRuleManager`. The changing methods sign on the admin path and return a [TransactionResult](#transactionresult); the [Conventions](#conventions) and [Common errors](#common-errors) apply. The reading methods need a connected wallet and sign nothing.

| Read method | Description |
|---|---|
| `suspend fun getContextRule(id: UInt): SCValXdr` | One rule as its raw value; throws `TransactionException` when the rule does not exist. |
| `suspend fun getContextRulesCount(): UInt` | The number of rules, expired ones included. |
| `suspend fun getAllContextRules(maxScanId: UInt = kit.config.maxContextRuleScanId): List<SCValXdr>` | The rules with an ID lower than `maxScanId` as raw values, expired ones included. |
| `suspend fun listContextRules(maxScanId: UInt = kit.config.maxContextRuleScanId): List<ParsedContextRule>` | The same rules as [ParsedContextRule](#parsedcontextrule) values. |

Removed rules leave gaps, since IDs are never reused; the scans skip them and stop at `maxScanId`. A read that fails for another reason than a missing rule throws `TransactionException`, and an unparsable result `ValidationException`.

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

Adds a rule.

- `contextType`: the operations the rule covers; see [ContextRuleType](#contextruletype).
- `name`: 1 to 20 UTF-8 bytes.
- `validUntil`: the last ledger the rule is valid; `null` never expires.
- `signers`: at most 15; at least one signer or one policy.
- `policies`: at most 5, keyed by policy contract (`C...`); values from [PolicyInstallParams](#policyinstallparams)`.toScVal()`.

Throws:

- `ValidationException`: an invalid name, too many signers or policies, or neither a signer nor a policy. Also an invalid policy address, or a Delegated signer that [addDelegated](#adddelegated) refuses.

```kotlin
// A rule for one token contract, signed by a passkey and an account
kit.contextRuleManager.addContextRule(
    contextType = ContextRuleType.CallContract("CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC"),
    name = "Token transfers",
    signers = listOf(
        ExternalSigner.webAuthn(kit.config.webauthnVerifierAddress, passkeyPublicKey, credentialIdBytes),
        DelegatedSigner("GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ")
    )
)
```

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

Renames rule `id`. `name` has 1 to 20 UTF-8 bytes; another length throws `ValidationException.InvalidInput`.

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

Sets the last valid ledger of rule `id`; `null` removes the expiration.

#### removeContextRule

```kotlin
suspend fun removeContextRule(
    id: UInt,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Removes rule `id`.

### ParsedContextRule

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

A rule as `listContextRules` returns it. `signerIds` and `policyIds` hold the on-chain IDs in the order of `signers` and `policies` (policy contract addresses); `validUntil` is `null` for a rule that never expires.

### ContextRuleType

```kotlin
sealed class ContextRuleType {
    object Default : ContextRuleType()
    data class CallContract(val contractAddress: String) : ContextRuleType()
    data class CreateContract(val wasmHash: ByteArray) : ContextRuleType()
    data class CreateContractExternalRef(val owner: String, val tag: String) : ContextRuleType()

    fun toScVal(): SCValXdr
}
```

The operations a rule covers: any operation, calls to one contract, deployments of one WASM hash, or deployments from the CAP-85 executable reference that contract `owner` stores under `tag`. The [OZBuilders](#ozbuilders) functions build the types with input checks. A value prints as `Default`, `CallContract:<address>`, `CreateContract:<lowercase hex hash>`, or `CreateContractExternalRef:<owner>:<tag>`; resolution errors name the context this way. They name a deployment from a reference whose tag is not valid UTF-8 as `CreateContractExternalRef:<owner>:invalid UTF-8 tag <tag bytes in lowercase hex>`; only a Default rule matches it.

## Policy management

```kotlin
class OZPolicyManager
```

Installs and removes the policies of a context rule. Reach it as `kit.policyManager`. The methods sign on the admin path and return a [TransactionResult](#transactionresult); the [Conventions](#conventions) and [Common errors](#common-errors) apply, and an invalid policy address throws `ValidationException`. The policy contract addresses are in [Network values](#network-values). A policy limits only the rule it sits on; [Policy scope](onboarding.md#policy-scope) explains why a limit beside an unrestricted Default rule limits nothing.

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

Installs any policy contract on a rule, with raw install parameters for a custom policy or a [PolicyInstallParams](#policyinstallparams) value for a built-in one. [addSimpleThreshold](#addsimplethreshold), [addWeightedThreshold](#addweightedthreshold), and [addSpendingLimit](#addspendinglimit) build the parameters for you.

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

Installs the simple threshold policy: `threshold` of the rule's signers must sign. A threshold of 0 throws `ValidationException.InvalidInput`.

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

Installs the weighted threshold policy: the weights of the signers that sign must add up to at least `threshold`. An empty `signerWeights` or a threshold of 0 throws `ValidationException`.

```kotlin
// 50 + 30 meets 80; 50 + 20 does not
kit.policyManager.addWeightedThreshold(
    contextRuleId = 1u,
    policyAddress = "CDBYLFLUNPAYGE3AHZSMB4TFWECFCCHX6CJFMFO6HRPKK2W5PFU2LCKE",
    signerWeights = mapOf(signerA to 50u, signerB to 30u, signerC to 20u),
    threshold = 80u
)
```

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

Installs the spending limit policy: transfers within the last `periodLedgers` ledgers may add up to `spendingLimit`. The policy installs only on a `CallContract` rule for the token; on another rule the contract fails with 3227 `OnlyCallContractAllowed`.

- `spendingLimit`: a positive decimal string with up to `decimals` fractional digits.
- `periodLedgers`: the window in ledgers; 17,280 ledgers are about one day.
- `decimals`: the token's scale, 7 for XLM and wrapped classic assets.

Throws:

- `ValidationException`: an invalid amount or period.

```kotlin
// Rule 1 is a CallContract rule for the XLM token contract
kit.policyManager.addSpendingLimit(
    contextRuleId = 1u,
    policyAddress = "CC3CEYQAP6NPNFIYSWL5MVZRCPJZGWX4XO7WDEJOUVGO2FZX5OONYPA5",
    spendingLimit = "1000",
    periodLedgers = 17_280u
)
```

#### removePolicy

```kotlin
suspend fun removePolicy(
    contextRuleId: UInt,
    policyId: UInt,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult

suspend fun removePolicy(
    contextRuleId: UInt,
    policyAddress: String,
    selectedSigners: List<SelectedSigner> = emptyList(),
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

Removes a policy from a rule, by its on-chain ID from [ParsedContextRule](#parsedcontextrule)`.policyIds`, or by its contract address.

Throws:

- `ValidationException`: the rule does not hold `policyAddress`.

#### sortMapByKeyXdr

```kotlin
companion object {
    fun sortMapByKeyXdr(map: LinkedHashMap<SCValXdr, SCValXdr>): LinkedHashMap<SCValXdr, SCValXdr>
}
```

Returns the entries in the key order of the Soroban host, which refuses a map argument with keys out of that order. Use it for the install parameters of a policy that `PolicyInstallParams` does not cover.

### PolicyInstallParams

```kotlin
sealed class PolicyInstallParams {
    abstract fun toScVal(): SCValXdr

    data class SimpleThreshold(val threshold: UInt) : PolicyInstallParams()
    data class WeightedThreshold(
        val signerWeights: Map<SmartAccountSigner, UInt>,
        val threshold: UInt
    ) : PolicyInstallParams()
    data class SpendingLimit(val spendingLimit: BigInteger, val periodLedgers: UInt) : PolicyInstallParams()
}
```

The install parameters of the built-in policies. `toScVal()` encodes them for `addPolicy`, for the `policies` of `addContextRule`, and for `defaultPolicies`, and throws `ValidationException` for invalid values such as a threshold of 0 or a spending limit beyond the range of an `i128`. `SpendingLimit.spendingLimit` is in base units; [amountToBaseUnits](#amounttobaseunits) converts a decimal amount.

## Multi-signer operations

```kotlin
class OZMultiSignerManager
```

Signs with the signers you list in `selectedSigners`. Reach it as `kit.multiSignerManager`. Each method returns a [TransactionResult](#transactionresult); the [Conventions](#conventions) and [Common errors](#common-errors) apply. For signer, policy, and rule changes, pass `selectedSigners` to the manager methods instead. [Sign with several signers](guide.md#sign-with-several-signers) shows how to read the signers from the rules.

| Method | Path | Single-signer twin |
|---|---|---|
| `multiSignerTransfer` | Generic | [transfer](#transfer) |
| `multiSignerContractCall` | Generic | [contractCall](#contractcall) |
| `multiSignerAdminContractCall` | Admin | [adminContractCall](#admincontractcall) |
| `multiSignerExecuteAndSubmit` | Admin | [executeAndSubmit](#executeandsubmit) |
| `submitWithMultipleSigners` | Generic | [submit](#submit) |

The parameters behave as in the twin. `multiSignerTransfer` and the three call methods throw `ValidationException` for an empty `selectedSigners`; the call methods also for a `target` that is no contract address or a blank or too long `targetFn`.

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

```kotlin
val result = kit.multiSignerManager.multiSignerTransfer(
    tokenContract = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC",
    recipient = "GCVSEBHB6CTMEHUHIUY4DDFMWQ7PJTHFZGOK2JUD5EG2ARNVS6S22E3K",
    amount = "50",
    decimals = 7,
    selectedSigners = listOf(
        SelectedSigner.Passkey(credentialId = credentialId, credentialIdBytes = credentialIdBytes, keyData = passkeySigner.keyData),
        SelectedSigner.Wallet("GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ")
    )
)
```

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

#### submitWithMultipleSigners

```kotlin
suspend fun submitWithMultipleSigners(
    hostFunction: HostFunctionXdr,
    selectedSigners: List<SelectedSigner>,
    forceMethod: SubmissionMethod? = null,
    resolveContextRuleIds: ResolveContextRuleIds? = null
): TransactionResult
```

The pipeline the other methods use: simulate, resolve the rules, collect the signatures of every listed signer, simulate again, and submit.

Throws:

- `ValidationException`: `kit.externalSigners` has no signing source for a `Wallet` or `Ed25519` entry, or a `Passkey` entry lacks `keyData`.
- `TransactionException.SigningFailed` (5002), before the simulation: the adapter of a `Wallet` or `Ed25519` entry threw in `canSignFor`.

### SelectedSigner

```kotlin
sealed class SelectedSigner {
    data class Passkey(
        val credentialId: String? = null,
        val credentialIdBytes: ByteArray? = null,
        val keyData: ByteArray? = null,
        val transports: List<String>? = null
    ) : SelectedSigner()

    data class Wallet(val address: String) : SelectedSigner()

    data class Ed25519(
        val verifierAddress: String,
        val publicKey: ByteArray,
    ) : SelectedSigner()
}
```

One signer of a multi-signer operation. The three kinds may be mixed in one list. `Passkey` and `Ed25519` compare their byte arrays by content.

| Kind | Signs through | Fields |
|---|---|---|
| `Passkey` | One prompt for each listed passkey and each authorization entry of the wallet | `keyData`: the signer's key data from its rule (65-byte public key and credential ID), required. `credentialIdBytes`: the raw credential ID the prompt offers; with `null`, the prompt offers every passkey of the relying party. `credentialId`: the Base64URL form, for display. `transports`: hints such as `"internal"` or `"hybrid"`; `"hybrid"` allows a passkey on another device. The Apple provider ignores the hints; the system chooses the transport. |
| `Wallet` | `kit.externalSigners`: an in-memory key from `addFromSecret`, else the `externalWallet` adapter | `address`: the Delegated signer's account (`G...`). |
| `Ed25519` | `kit.externalSigners`: the `externalEd25519Adapter`, else an in-memory key from `addEd25519FromRawKey` | `verifierAddress` and the 32-byte `publicKey` of the External signer. |

## External signer management

```kotlin
class OZExternalSignerManager(
    networkPassphrase: String,
    walletAdapter: ExternalWalletAdapter? = null,
    ed25519Adapter: OZExternalEd25519SignerAdapter? = null,
)
```

Holds the signing sources for `SelectedSigner.Wallet` and `SelectedSigner.Ed25519` entries. The kit builds one from its configuration as `kit.externalSigners`, which the multi-signer pipeline uses; construct one yourself only to sign outside a kit. In-memory keys are never stored, and `kit.close()` clears them. An exception that an adapter throws in `canSignFor` or in a signing call arrives as `TransactionException.SigningFailed` (5002) with it as the cause; a `CancellationException` passes unchanged.

| Signer | In-memory key | Adapter | Checked first |
|---|---|---|---|
| Wallet (`G...`) | `addFromSecret` | `externalWallet` ([ExternalWalletAdapter](#externalwalletadapter)) | In-memory key |
| Ed25519, keyed by verifier and public key | `addEd25519FromRawKey` | `externalEd25519Adapter` ([OZExternalEd25519SignerAdapter](#ozexternaled25519signeradapter)) | Adapter |

### Wallet signers

| Member | Description |
|---|---|
| `val hasWalletAdapter: Boolean` | `true` when a wallet adapter is set. |
| `suspend fun addFromSecret(secretKey: String): String` | Registers an account key from its secret seed (`S...`) and returns its address; an invalid seed throws `SignerException.Invalid` (6002). |
| `suspend fun canSignFor(address: String): Boolean` | Whether an in-memory key or the adapter can sign for the address; throws `SigningFailed` when the adapter throws. |
| `suspend fun get(address: String): ExternalSignerInfo?` | The signer for the address, in-memory key first. |
| `suspend fun getAll(): List<ExternalSignerInfo>` | Every in-memory key and connected wallet. |
| `suspend fun hasSigners(): Boolean` | Whether an in-memory key or a connected wallet exists. |
| `suspend fun remove(address: String)` | Removes the in-memory key of the address and disconnects the address from the adapter. |
| `suspend fun removeAll()` | Removes every in-memory key, Ed25519 keys included, and disconnects the adapter's wallets; the Ed25519 adapter stays. |

```kotlin
data class ExternalSignerInfo(
    val address: String,
    val type: ExternalSignerType,
    val walletName: String? = null,
    val walletId: String? = null
)

enum class ExternalSignerType { KEYPAIR, WALLET }
```

#### signAuthEntry

```kotlin
suspend fun signAuthEntry(address: String, authEntry: String): SignAuthEntryResult
```

Signs a base64 `HashIdPreimage` XDR with the signer of `address` and returns the base64 64-byte Ed25519 signature in a [SignAuthEntryResult](#signauthentryoptions-and-signauthentryresult). It makes no wallet-change check.

Throws:

- `SignerException.NotFound` (6001): no signer for the address.
- `TransactionException.SigningFailed` (5002): the signing failed, or the adapter threw.

### Ed25519 signers

#### addEd25519FromRawKey

```kotlin
suspend fun addEd25519FromRawKey(secretKeyBytes: ByteArray, verifierAddress: String): ByteArray
```

Registers an Ed25519 key from its raw 32-byte seed for the verifier `verifierAddress`, and returns the 32-byte public key. The same seed under two verifiers counts as two signers.

Throws:

- `ValidationException.InvalidInput` (7003): the seed does not have 32 bytes.
- `SignerException.Invalid` (6002): the key cannot be built.

#### canSignEd25519For

```kotlin
fun canSignEd25519For(verifierAddress: String, publicKey: ByteArray): Boolean
```

Whether the adapter or an in-memory key can sign for the signer; throws `SigningFailed` when the adapter throws.

#### signEd25519AuthDigest

```kotlin
suspend fun signEd25519AuthDigest(
    verifierAddress: String,
    publicKey: ByteArray,
    authDigest: ByteArray,
): ByteArray
```

Returns the 64-byte Ed25519 signature over the 32-byte `authDigest`, from the adapter or else the in-memory key. It makes no wallet-change check.

Throws:

- `ValidationException.InvalidInput` (7003): `authDigest` does not have 32 bytes, before the adapter is called; or no signing source for the signer.
- `TransactionException.SigningFailed` (5002): the in-memory key failed, the adapter threw, or the adapter returned a signature that does not have 64 bytes.

#### removeEd25519

```kotlin
suspend fun removeEd25519(verifierAddress: String, publicKey: ByteArray)
```

Removes the in-memory key of the signer, if any; the adapter stays.

### OZExternalEd25519SignerAdapter

```kotlin
interface OZExternalEd25519SignerAdapter {
    fun canSignFor(verifierAddress: String, publicKey: ByteArray): Boolean
    suspend fun signAuthDigest(authDigest: ByteArray, publicKey: ByteArray): ByteArray
}
```

Implement it to sign Ed25519 entries with a hardware wallet, an HSM, or a remote service. When `canSignFor` returns `true`, a following `signAuthDigest` for the same key must succeed. `signAuthDigest` returns the 64-byte signature over the 32-byte digest of the wallet's [AuthDigestScheme](#smartaccountauth); the kit verifies it before use. The call may take long, for example for a confirmation on a device, and may call back into the manager.

```kotlin
class HardwareSigner(private val device: SigningDevice) : OZExternalEd25519SignerAdapter {
    override fun canSignFor(verifierAddress: String, publicKey: ByteArray) = device.holds(publicKey)
    override suspend fun signAuthDigest(authDigest: ByteArray, publicKey: ByteArray) = device.sign(authDigest, publicKey)
}
```

## Events

`kit.events` is a `SmartAccountEventEmitter` that reports what the kit does. It does not report the smart account contract's own events, such as an added signer. Read those from the RPC with a `SorobanServer` of your own:

```kotlin
// rpcUrl: your Soroban RPC endpoint; fromLedger: the first ledger to read.
val server = SorobanServer(rpcUrl)
val filter = GetEventsRequest.EventFilter(
    type = GetEventsRequest.EventFilterType.CONTRACT,
    contractIds = listOf(kit.contractId!!)
)
val response = server.getEvents(GetEventsRequest(startLedger = fromLedger, filters = listOf(filter)))
```

The wallet contract emits these events. The first topic is the event name as a `Symbol`, the second a `u32` ID; the data is a map from field name to value.

| Event | ID topic | Data fields |
|---|---|---|
| `context_rule_added` | Rule ID | `name`, `context_type`, `valid_until` (only with an expiry), `signer_ids`, `policy_ids` |
| `context_rule_meta_updated` | Rule ID | `name`, `valid_until` (only with an expiry) |
| `context_rule_removed` | Rule ID | None |
| `signer_added`, `signer_removed` | Rule ID | `signer_id` |
| `policy_added`, `policy_removed` | Rule ID | `policy_id` |
| `signer_registered` | Signer ID | `signer` |
| `signer_deregistered` | Signer ID | None |
| `policy_registered` | Policy ID | `policy` (contract address) |
| `policy_deregistered` | Policy ID | None |

The kit's own events:

```kotlin
sealed class SmartAccountEvent {
    data class WalletConnected(val contractId: String, val credentialId: String) : SmartAccountEvent()
    data class WalletDisconnected(val contractId: String) : SmartAccountEvent()
    data class HeadlessConnected(val contractId: String) : SmartAccountEvent()
    data class CredentialCreated(val credential: StoredCredential) : SmartAccountEvent()
    data class CredentialDeleted(val credentialId: String) : SmartAccountEvent()
    data class SessionExpired(val contractId: String, val credentialId: String) : SmartAccountEvent()
    data class TransactionSigned(val contractId: String, val credentialId: String?) : SmartAccountEvent()
    data class TransactionSubmitted(val hash: String, val success: Boolean) : SmartAccountEvent()
}
```

| Event | Emitted when |
|---|---|
| `WalletConnected` | The kit connects to a wallet with a passkey: a connect, a session restore, or a deployment with `autoSubmit`. |
| `WalletDisconnected` | A connection ends: `disconnect`, `clearAll`, or a connect or restore that ends it. |
| `HeadlessConnected` | `connectToContract` connects. |
| `CredentialCreated` | `createWallet` or `addNewPasskeySigner` stores a new credential. |
| `CredentialDeleted` | `deleteCredential` deletes a credential. |
| `SessionExpired` | A restore ends the expired session of an approved wallet. |
| `TransactionSigned` | A single-signer method has signed; `credentialId` is `null` when the passkey signed no entry. |
| `TransactionSubmitted` | The relayer or the RPC took a transaction of a signing method; `success` is its answer to the submission, not the result on chain. Deployments and `fundWallet` emit none. |

### SmartAccountEventEmitter

Listener registration and removal are synchronized.

| Member | Description |
|---|---|
| `inline fun <reified T : SmartAccountEvent> on(crossinline listener: (T) -> Unit): () -> Unit` | Subscribes to one event type; returns the function that unsubscribes. Kotlin only. |
| `inline fun <reified T : SmartAccountEvent> once(crossinline listener: (T) -> Unit): () -> Unit` | As `on`, for the next event of the type only. |
| `fun addListener(listener: SmartAccountEventListener): () -> Unit` | Subscribes to every event; callable from Java and Swift. |
| `fun removeAllListeners(eventType: String? = null)` | Removes the `on` and `once` listeners of the event class named `eventType`, such as `"WalletConnected"`; `null` removes every listener, `addListener` ones included. |
| `fun listenerCount(eventType: String): Int` | The listeners of the event class, `addListener` ones included. |
| `fun setErrorHandler(handler: ((event: SmartAccountEvent, error: Throwable) -> Unit)?)` | Receives the error a listener throws; the other listeners still run. An error the handler throws is dropped. `null` removes the handler. |

```kotlin
fun interface SmartAccountEventListener {
    fun onEvent(event: SmartAccountEvent)
}
```

```kotlin
val unsubscribe = kit.events.on<SmartAccountEvent.WalletConnected> { event ->
    println("Connected to ${event.contractId}")
}
```

## Errors

Every error of the kit is a `SmartAccountException` with a numeric `code`. The exceptions are `CancellationException` ([Cancellation](#cancellation)) and errors of the RPC client and the platform, such as `SorobanRpcException`, which reach the caller unchanged.

```kotlin
sealed class SmartAccountException(
    val code: SmartAccountErrorCode,
    override val message: String,
    override val cause: Throwable? = null
) : Exception(message, cause)

enum class SmartAccountErrorCode(val code: Int)
```

`SmartAccountException.wrapError(err, defaultCode)` in the companion returns `err` when it is a `SmartAccountException`, and otherwise wraps it in the subclass for `defaultCode`, `INVALID_INPUT` by default.

| Code | Exception | `SmartAccountErrorCode` |
|---|---|---|
| 1001 | `ConfigurationException.InvalidConfig` | `INVALID_CONFIG` |
| 1002 | `ConfigurationException.MissingConfig` | `MISSING_CONFIG` |
| 2001 | `WalletException.NotConnected` | `WALLET_NOT_CONNECTED` |
| 2002 | `WalletException.AlreadyExists` | `WALLET_ALREADY_EXISTS` |
| 2003 | `WalletException.NotFound` | `WALLET_NOT_FOUND` |
| 2004 | `WalletException.HeadlessConnection` | `WALLET_HEADLESS_CONNECTION` |
| 2005 | `WalletException.CodeNotAccepted` | `WALLET_CODE_NOT_ACCEPTED` |
| 2006 | `WalletException.ProvenanceUnverified` | `WALLET_PROVENANCE_UNVERIFIED` |
| 2007 | `WalletException.OwnershipUnverified` | `WALLET_OWNERSHIP_UNVERIFIED` |
| 2008 | `WalletException.IndexerBehind` | `WALLET_INDEXER_BEHIND` |
| 3001 | `CredentialException.NotFound` | `CREDENTIAL_NOT_FOUND` |
| 3002 | `CredentialException.AlreadyExists` | `CREDENTIAL_ALREADY_EXISTS` |
| 3003 | `CredentialException.Invalid` | `CREDENTIAL_INVALID` |
| 3004 | `CredentialException.DeploymentFailed` | `CREDENTIAL_DEPLOYMENT_FAILED` |
| 4001 | `WebAuthnException.RegistrationFailed` | `WEBAUTHN_REGISTRATION_FAILED` |
| 4002 | `WebAuthnException.AuthenticationFailed` | `WEBAUTHN_AUTHENTICATION_FAILED` |
| 4003 | `WebAuthnException.NotSupported` | `WEBAUTHN_NOT_SUPPORTED` |
| 4004 | `WebAuthnException.Cancelled` | `WEBAUTHN_CANCELLED` |
| 5001 | `TransactionException.SimulationFailed` | `TRANSACTION_SIMULATION_FAILED` |
| 5002 | `TransactionException.SigningFailed` | `TRANSACTION_SIGNING_FAILED` |
| 5003 | `TransactionException.SubmissionFailed` | `TRANSACTION_SUBMISSION_FAILED` |
| 5004 | `TransactionException.Timeout` | `TRANSACTION_TIMEOUT` |
| 6001 | `SignerException.NotFound` | `SIGNER_NOT_FOUND` |
| 6002 | `SignerException.Invalid` | `SIGNER_INVALID` |
| 7001 | `ValidationException.InvalidAddress` | `INVALID_ADDRESS` |
| 7002 | `ValidationException.InvalidAmount` | `INVALID_AMOUNT` |
| 7003 | `ValidationException.InvalidInput` | `INVALID_INPUT` |
| 8001 | `StorageException.ReadFailed` | `STORAGE_READ_FAILED` |
| 8002 | `StorageException.WriteFailed` | `STORAGE_WRITE_FAILED` |
| 9001 | `SessionException.Expired` | `SESSION_EXPIRED` |
| 9002 | `SessionException.Invalid` | `SESSION_INVALID` |
| 10001 | `IndexerException.RequestFailed` | `INDEXER_REQUEST_FAILED` |
| 10002 | `IndexerException.Timeout` | `INDEXER_TIMEOUT` |

No kit call throws 3004, 9001, or 9002: a deployment fails with a `TransactionException`, and a restore handles an expired session as [connectWallet](#connectwallet) describes. `wrapError` and the exception factories can create them.

Each subclass takes `(message: String, cause: Throwable? = null)`; `WalletException.NotConnected`, `WebAuthnException.NotSupported`, `WebAuthnException.Cancelled`, `TransactionException.Timeout`, and `SessionException.Expired` also default `message`. [WalletException properties](#walletexception-properties) and [SimulationFailed](#simulationfailed) list the subclasses with more properties. The codes 3002 to 3004 of `CredentialException` also exist as contract error codes with other meanings; the exception type tells them apart ([ContractErrorCodes](#contracterrorcodes)).

The companion of each exception class has factories that build a subclass with a composed message, for an adapter or a test that raises the kit's errors. Each also takes `cause: Throwable? = null` last.

| Companion | Factories |
|---|---|
| `ConfigurationException` | `invalidConfig(details)`, `missingConfig(param)` |
| `WalletException` | `notConnected(details?)`, `alreadyExists(identifier)`, `notFound(identifier)`, `headlessConnection()`, `codeNotAccepted(contractId, actualWasmHash, acceptedWasmHashes)`, `provenanceUnverified(contractId, reason, details)`, `ownershipUnverified(contractId, credentialId, details)`, `indexerBehind(contractId, indexedThroughLedger, latestLedger)` |
| `CredentialException` | `notFound(credentialId)`, `alreadyExists(credentialId)`, `invalid(reason)`, `deploymentFailed(reason)` |
| `WebAuthnException` | `registrationFailed(reason)`, `authenticationFailed(reason)`, `notSupported(details?)`, `cancelled()` |
| `TransactionException` | `simulationFailed(reason)`, `simulationFailed(reason, diagnosticEventsXdr, reportedContractError)`, `signingFailed(reason)`, `submissionFailed(reason)`, `timeout(details?)` |
| `SignerException` | `notFound(signerId)`, `invalid(reason)` |
| `ValidationException` | `invalidAddress(address)`, `invalidAmount(amount, reason?)`, `invalidInput(field, reason)` |
| `StorageException` | `readFailed(key)`, `writeFailed(key)` |
| `SessionException` | `expired(sessionId?)`, `invalid(reason)` |
| `IndexerException` | `requestFailed(reason)`, `timeout(url)` |

### WalletException properties

```kotlin
class CodeNotAccepted(
    message: String,
    val contractId: String?,
    val actualWasmHash: String?,
    acceptedWasmHashes: List<String>,
    cause: Throwable? = null
) : WalletException { val acceptedWasmHashes: List<String> }

class ProvenanceUnverified(message: String, val contractId: String?, val reason: WalletProvenanceReason?, cause: Throwable? = null)
class OwnershipUnverified(message: String, val contractId: String?, val credentialId: String?, cause: Throwable? = null)
class IndexerBehind(message: String, val contractId: String?, val indexedThroughLedger: Long?, val latestLedger: Long?, cause: Throwable? = null)
```

Each also has a `(message: String, cause: Throwable? = null)` constructor that leaves the properties `null` and the list empty.

- `CodeNotAccepted`: the refused wallet, the WASM hash it runs in lowercase hex (`null` for no WASM code), and the accepted hashes the check applied. A refused connect removes the stored session when it names that wallet, ignoring a storage error of that removal, and disconnects the kit only when it is connected to that wallet.
- `ProvenanceUnverified`: the wallet and the reason its creation could not be verified.
- `OwnershipUnverified`: the wallet and the passkey that could not be verified as its signer.
- `IndexerBehind`: the wallet, the last ledger the indexer has processed, and the latest ledger; retry later.

### WalletProvenanceReason

```kotlin
enum class WalletProvenanceReason(val isPermanent: Boolean)
```

Why a wallet's creation could not be verified. Log it: most causes lie in your configuration or in a server, and the user cannot remove them.

| `NOT_DERIVED_ADDRESS` | The named wallet is neither derived from the passkey and an accepted deployer nor the wallet of its record. The passkey was added later, or a deployer is missing in `acceptedDeployers`. | List the deployer ([Change the deployer](trust-and-deployment.md#change-the-deployer)). For an added passkey, see [Which passkey connects where](guide.md#which-passkey-connects-where). |
| `BIRTH_BUILD_NOT_ACCEPTED` | The wallet was created with code outside `acceptedBirthWasmHashes`. | If your app created wallets with this build, list it ([Code identity](trust-and-deployment.md#code-identity)). |
| `BIRTH_PROFILE_MISMATCH` | The creation used a deployer, salt, signer, or policy map the configuration does not accept. | List the deployer in `acceptedDeployers` or the policy map in `acceptedPolicySets`. A wallet created with other signers than one passkey opens only [by its address](guide.md#connect-by-address-without-a-passkey). |
| `CREATION_HASH_UNKNOWN` | No creation hash is stored and no indexer is configured. | Set `indexerUrl`. |
| `CREATION_HISTORY_UNAVAILABLE` | Neither the RPC nor the Horizon server holds the creation transaction. | Set `horizonUrl` to a server with the full history. |
| `NOT_TOP_LEVEL_CREATION` | The named transaction holds no top-level creation of the wallet, for example because a contract call created it, so it cannot prove the creation. | Open the wallet [by its address](guide.md#connect-by-address-without-a-passkey). |
| `INDEXER_MALFORMED` | The indexer's answer is invalid. | Use an indexer that answers in the schema the kit reads, or report it to the indexer's operator. |
| `INDEXER_REDUCER_ERRORS` | The indexer reports errors in its own processing and does not list the wallet, without being behind. | Report it to the operator of that server, or use another server. |
| `INDEXER_TARGET_INCOMPLETE` | The indexer lists the wallet as incomplete, or created after its indexed range. | As above. |
| `INDEXER_TARGET_DUPLICATE` | The indexer lists the wallet more than once. | As above. |
| `INDEXER_TARGET_MISSING` | An indexer that is current does not list the wallet. | As above. |
| `CLAIM_MISMATCH` | The history returned another transaction for the creation hash, which this device stored or the indexer named, or that transaction creates the wallet more than once. | As above. |
| `HISTORY_UNDECODABLE` | The creation transaction could not be decoded. | As above. |

`reason.isPermanent` is true for `NOT_TOP_LEVEL_CREATION`, `CREATION_HASH_UNKNOWN`, `CREATION_HISTORY_UNAVAILABLE`, and `INDEXER_TARGET_MISSING`: with this device's records and the configured sources, another try gives the same result. A changed configuration, such as a full-history `horizonUrl` for `CREATION_HISTORY_UNAVAILABLE`, can change it. For the other reasons, another try can succeed once the cause in the table is removed.

### SimulationFailed

```kotlin
class SimulationFailed(
    message: String,
    diagnosticEventsXdr: List<String>,
    override val reportedContractError: ReportedContractError?,
    cause: Throwable? = null
) : TransactionException, SimulationFailureDetails {
    override val diagnosticEventsXdr: List<String>
}
```

A failed simulation with its data: `diagnosticEventsXdr` holds the base64 diagnostic events, and `reportedContractError` the contract error the simulation reports, or `null`. `ReportedContractError` (package `com.soneso.stellar.sdk.rpc.responses`) has the error `code: UInt` and its `provenance`. The interface `SimulationFailureDetails` lets one handler read the same two properties from the RPC client's simulation exceptions. A `SimulationFailed` built with the two-argument constructor carries an empty list and `null`.

### ContractErrorCodes

```kotlin
data class OZContractError(val code: Int, val contract: String, val name: String)

object ContractErrorCodes {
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

    fun decode(code: Int): OZContractError?
    fun decodeFromMessage(message: String?): OZContractError?
    fun decodeFromSimulationFailure(failure: SimulationFailureDetails): OZContractError?
}
```

The error codes of the on-chain contracts, which arrive inside a `TransactionException`, mostly `SimulationFailed`. The constants name the smart account's own codes. `decode` resolves any known code to its contract and variant name, and returns `null` for another code. It knows the codes of the smart account (3000 to 3018, 3001 unused) and the WebAuthn verifier (3110 to 3119). It also knows those of the simple threshold (3200 to 3203), weighted threshold (3210 to 3214), and spending limit (3220 to 3227) policies. `decodeFromMessage` decodes the first known `Error(Contract, #N)` in a message, and `decodeFromSimulationFailure` the `reportedContractError` of a failure.

```kotlin
try {
    kit.policyManager.addSimpleThreshold(1u, policyAddress, 2u)
} catch (e: TransactionException.SimulationFailed) {
    val error = ContractErrorCodes.decodeFromSimulationFailure(e)
    println("${error?.contract} ${error?.name}")
}
```

## Constants

```kotlin
object OZConstants {
    const val DEFAULT_SESSION_EXPIRY_MS = 604_800_000L  // 7 days
    const val DEFAULT_INDEXER_TIMEOUT_MS = 10_000L
    const val DEFAULT_RELAYER_TIMEOUT_MS = 360_000L     // 6 minutes
    const val WEBAUTHN_TIMEOUT_MS = 60_000L
    const val FRIENDBOT_RESERVE_XLM = 5                 // kept by fundWallet's temporary account
    const val RPC_VISIBILITY_POLL_INTERVAL_MS = 1_500L
    const val RPC_VISIBILITY_TIMEOUT_SECONDS = 45        // wait for a new contract or account to show on the RPC
    const val DEFAULT_TIMEOUT_SECONDS = 30
    const val MAX_SIGNERS = 15                          // per context rule
    const val MAX_POLICIES = 5                          // per context rule
    const val MAX_NAME_SIZE = 20                        // context rule name, UTF-8 bytes
    const val MAX_EXTERNAL_KEY_SIZE = 256               // key data of an External signer, bytes
    const val CLIENT_NAME_HEADER = "X-Client-Name"
    const val CLIENT_VERSION_HEADER = "X-Client-Version"
    const val CLIENT_NAME = "kmp-stellar-sdk"
}

object SmartAccountConstants {
    const val ED25519_PUBLIC_KEY_SIZE = 32
    const val ED25519_SECRET_KEY_SIZE = 32
    const val SECP256R1_PUBLIC_KEY_SIZE = 65
    const val UNCOMPRESSED_PUBKEY_PREFIX: Byte = 0x04
    const val ED25519_SIGNATURE_SIZE = 64
    const val ED25519_SECRET_KEY_STRKEY_LENGTH = 56
    const val ADDRESS_PREFIX_LENGTH = 8                 // address characters shown in error messages
}
```

The relayer client sends the two client headers with its requests, unless you construct it with an HTTP client of your own.

## WebAuthn provider

```kotlin
interface WebAuthnProvider {
    suspend fun register(challenge: ByteArray, userId: ByteArray, userName: String): WebAuthnRegistrationResult
    suspend fun authenticate(
        challenge: ByteArray,
        allowCredentials: List<AllowCredential>? = null
    ): WebAuthnAuthenticationResult
}
```

Creates and uses passkeys for the kit. `register` creates a passkey. `authenticate` signs `challenge` with one of the `allowCredentials`, or with any passkey of the relying party when the list is `null` or empty; for a transaction, `challenge` is the 32-byte digest of an authorization entry. The SDK provides one for Android, Apple platforms, and the browser; on the JVM and for another authenticator, implement the interface. `webauthnProvider` is `null` by default on every platform.

| Platform | Class | Constructor | Setup |
|---|---|---|---|
| Android | `AndroidWebAuthnProvider` | `(context: Context, rpId: String, rpName: String, timeout: Long = OZConstants.WEBAUTHN_TIMEOUT_MS, authenticatorAttachment: String? = null)`; `context` must be an Activity. The constructor throws `WebAuthnException.NotSupported` below Android 9 (API 28) | [Android](webauthn-android.md) |
| iOS, macOS | `AppleWebAuthnProvider` | `(rpId: String, rpName: String, timeout: Long = OZConstants.WEBAUTHN_TIMEOUT_MS)`; the companion's `create` takes the same parameters. On macOS, set its property `presentationContextProvider` to the provider of the window that shows the passkey sheet, as [macOS](webauthn-apple.md#macos) describes | [iOS and macOS](webauthn-apple.md) |
| Browser | `JsWebAuthnProvider` | `(rpId: String, rpName: String, timeout: Long = OZConstants.WEBAUTHN_TIMEOUT_MS)` | [Browser](webauthn-web.md) |

```kotlin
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

A registration returns the raw credential ID, the public key (65-byte uncompressed or SubjectPublicKeyInfo; the kit reads it as [extractPublicKeyFromRegistration](#extractpublickeyfromregistration) does), the attestation object, and optional authenticator hints. An authentication returns the WebAuthn assertion with its DER signature.

### AllowCredential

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

A passkey the authenticator may offer: the raw credential ID and optional transport hints (`"internal"`, `"hybrid"`, `"usb"`, `"ble"`, `"nfc"`), passed on unchecked; the Apple provider ignores them. The factories build entries without hints. `id` compares by content.

## Storage and adapters

### StorageAdapter

```kotlin
interface StorageAdapter {
    suspend fun save(credential: StoredCredential)
    suspend fun get(credentialId: String): StoredCredential?
    suspend fun getByContract(contractId: String): List<StoredCredential>
    suspend fun getAll(): List<StoredCredential>
    suspend fun delete(credentialId: String)
    suspend fun update(credentialId: String, updates: StoredCredentialUpdate)
    suspend fun clear()
    suspend fun saveSession(session: StoredSession)
    suspend fun getSession(): StoredSession?
    suspend fun clearSession()
}
```

Stores the credentials and the one session of a kit. The records let a device reconnect without verifying a wallet's creation again, so production apps use persistent storage.

| Platform | Class | Constructor | Setup |
|---|---|---|---|
| All | `InMemoryStorageAdapter` | `()`; keeps nothing across restarts, the default | |
| Android | `AndroidStorageAdapter` | `(context: Context)` | [Android](webauthn-android.md#choose-the-storage) |
| iOS, macOS | `KeychainStorageAdapter` | `(serviceName: String = DEFAULT_SERVICE_NAME)`, `"com.soneso.stellar.smartaccount"` | [iOS and macOS](webauthn-apple.md#choose-the-storage) |
| iOS, macOS | `UserDefaultsStorageAdapter` | `(suiteName: String = DEFAULT_SUITE_NAME)`, `"com.soneso.stellar.smartaccount"` | [iOS and macOS](webauthn-apple.md#choose-the-storage) |
| Browser | `IndexedDBStorageAdapter` | `(dbName: String = DEFAULT_DB_NAME)`, `"stellar_smart_account"` | [Browser](webauthn-web.md#choose-the-storage) |
| Browser | `LocalStorageAdapter` | `(keyPrefix: String = DEFAULT_KEY_PREFIX)`, `"stellar_sa_"` | [Browser](webauthn-web.md#choose-the-storage) |

The default names are constants in each adapter's companion. `IndexedDBStorageAdapter` also has `suspend fun close()`, which closes the database until its next use. Its `suspend fun deleteDatabase(name: String = dbName)` deletes the database with every credential and the session, and its companion's `DB_VERSION` is the schema version.

An adapter of your own must:

- Allow concurrent calls.
- Return every field of a `StoredCredential` as it was saved, `deploymentStatus`, `contextRuleId`, and `birthWasmHash` included; a record without `DEPLOYED` and `birthWasmHash` reads as unapproved.
- Throw `StorageException.ReadFailed` for stored data it cannot decode, and never report such a record or session as absent.
- In `save`, replace a credential with the same ID. In `update`, apply only the non-null fields, and throw `CredentialException.NotFound` for an unknown ID.
- In `getSession`, return the stored session, an expired one included, without clearing it; the restore handles the expiry.
- In `clear`, remove the credentials and the session.

### StoredCredential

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

| Field | Description |
|---|---|
| `credentialId` | Base64URL credential ID. |
| `publicKey` | 65-byte uncompressed P-256 public key. |
| `contractId` | The passkey's wallet. |
| `deploymentStatus` | See [CredentialDeploymentStatus](#credentialdeploymentstatus). |
| `deploymentError` | Why the last deployment or passkey addition failed or was not confirmed, or why the credential is `OCCUPIED`. |
| `createdAt`, `lastUsedAt` | Creation and last signing time, in milliseconds. |
| `nickname` | Display name. |
| `isPrimary` | Set by the kit when it approves a credential: `true` for the passkey that created the wallet, `false` for an added one. |
| `transports`, `deviceType`, `backedUp` | From the registration, `null` when unknown: the authenticator's transport hints; `"singleDevice"` for a device-bound passkey or `"multiDevice"` for one eligible for backup; whether the passkey was backed up at registration. |
| `deploymentTransactionHash` | The last wallet creation or passkey addition, stored as soon as it is known. |
| `contextRuleId` | The rule of an added or confirmed passkey; `null` for the passkey that created the wallet. |
| `birthWasmHash` | The code the wallet was created with, in lowercase hex; set once this device verified the wallet. |

### CredentialDeploymentStatus

```kotlin
enum class CredentialDeploymentStatus { PENDING, FAILED, DEPLOYED, OCCUPIED }
```

| Value | Meaning |
|---|---|
| `PENDING` | New, or after a deployment or addition the network may still complete. |
| `FAILED` | A deployment failed while no contract exists at the address, or a passkey addition failed. |
| `DEPLOYED` | This device verified the wallet; together with `birthWasmHash`, the device's approval. |
| `OCCUPIED` | The address holds a wallet created outside the accepted configuration; a `sync` with a corrected configuration checks it again. |

Only `deleteCredential` and `clearAll` remove a credential.

### StoredSession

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

The saved connection: the passkey, the wallet, and the connect and expiry times in milliseconds. `isExpired` is `true` once the current time reaches `expiresAt`.

### StoredCredentialUpdate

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

fun StoredCredential.applyUpdate(updates: StoredCredentialUpdate): StoredCredential
```

A partial update for `StorageAdapter.update`; a `null` field stays unchanged. `applyUpdate` returns the credential with the non-null fields applied, for your own adapter.

### ExternalWalletAdapter

```kotlin
interface ExternalWalletAdapter {
    suspend fun connect(): ConnectedWallet?
    suspend fun disconnect()
    suspend fun disconnectByAddress(address: String)
    suspend fun signAuthEntry(preimageXdr: String, options: SignAuthEntryOptions? = null): SignAuthEntryResult
    fun getConnectedWallets(): List<ConnectedWallet>
    fun canSignFor(address: String): Boolean
    fun getWalletForAddress(address: String): ConnectedWallet?
}

data class ConnectedWallet(val address: String, val walletId: String, val walletName: String)
```

Connects external Stellar wallets that sign for `SelectedSigner.Wallet` entries; set it as `externalWallet`. `signAuthEntry` receives the base64 `HashIdPreimage` XDR of the entry and returns the signature. `disconnectByAddress` has an empty default implementation, and `getWalletForAddress` one that returns `null`. A `ConnectedWallet` names the account, a wallet identifier, and a display name. The demo app's [ExternalSignerManagerAdapter.kt](../../smart-account-demo/shared/src/commonMain/kotlin/com/soneso/smartdemo/util/ExternalSignerManagerAdapter.kt) implements the interface.

### SignAuthEntryOptions and SignAuthEntryResult

```kotlin
data class SignAuthEntryOptions(
    val networkPassphrase: String? = null,
    val address: String? = null
)

data class SignAuthEntryResult(
    val signedAuthEntry: String,
    val signerAddress: String? = null
)
```

The options give the network and the account that must sign. The result holds the base64 raw 64-byte Ed25519 signature and the account that produced it, or `null` when the wallet does not report it.

### OZDeployerSigner

```kotlin
interface OZDeployerSigner {
    val address: String
    suspend fun signAuthEntry(entryXdr: String): String
}
```

Signs the deployer's authorization of each wallet creation for a deployer account (`G...`) whose keys the app does not hold; set it as `deployerSigner`. `signAuthEntry` receives the entry as base64 `SorobanAuthorizationEntry` XDR, with nonce and expiration ledger set and without a signature, and returns it signed. The kit sends the returned entry as it is, and the network checks its signatures against the account's signers and medium threshold. If the signer throws or does not return a valid entry, the call throws `TransactionException.SigningFailed` (5002). `deployPendingCredential` tries the deployment again, also after the network refused the signatures. When the app cancels the call, it throws `CancellationException`. [Deployer key on your backend](trust-and-deployment.md#deployer-key-on-your-backend) shows an implementation.

## Indexer client

```kotlin
class OZIndexerClient(
    indexerUrl: String,
    timeoutMs: Long = OZConstants.DEFAULT_INDEXER_TIMEOUT_MS,
    injectedClient: HttpClient? = null
) : AutoCloseable
```

Reads the smart-account indexer, which maps signers to the wallets that hold them. The kit creates one as `kit.indexerClient` and closes it in `kit.close()`. `indexerUrl` must use HTTPS or `http://localhost` and have a host; otherwise the constructor throws `ConfigurationException.InvalidConfig`. An `injectedClient` replaces the HTTP client and stays open after `close()`.

| Member | Description |
|---|---|
| `val DEFAULT_INDEXER_URLS: Map<String, String>` | Companion: the default indexer URLs of testnet and mainnet, keyed by network passphrase. |
| `fun getDefaultUrl(networkPassphrase: String): String?` | Companion: the default indexer of testnet or mainnet, else `null`. |
| `fun forNetwork(networkPassphrase: String, timeoutMs: Long = OZConstants.DEFAULT_INDEXER_TIMEOUT_MS): OZIndexerClient?` | Companion: a client for the default indexer, else `null`. |
| `suspend fun lookupByCredentialId(credentialId: String): CredentialLookupResponse` | The wallets that hold the passkey as a signer, unverified. |
| `suspend fun lookupByAddress(address: String): AddressLookupResponse` | The wallets that hold the account or contract as a signer. |
| `suspend fun getContract(contractId: String): ContractDetailsResponse` | A wallet with its rules, signers, and policies. |
| `suspend fun getStats(): IndexerStatsResponse` | Counts and the ledger range of the indexer. |
| `suspend fun isHealthy(): Boolean` | `true` when the indexer answers as healthy; `false` on any error. |
| `override fun close()` | Closes the client's own HTTP client. |

The lookups throw `ValidationException` for an invalid [credential ID](#credential-ids) or address. The lookups and `getStats` throw `IndexerException.RequestFailed` (10001) for a failed request and `IndexerException.Timeout` (10002). `lookupByCredentialId` also throws `RequestFailed` for an answer that fails the kit's checks. The answer needs schema version 2, a boolean `complete`, an `indexedThroughLedger` of 1 or higher, and the requested credential ID. Its `count` must equal the number of contracts, and its incomplete reasons must be known ones.

### Response types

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

data class AddressLookupResponse(
    val signerAddress: String,
    val contracts: List<IndexedContractSummary>,
    val count: Int
)

data class ContractDetailsResponse(
    val contractId: String,
    val summary: IndexedContractSummary,
    val contextRules: List<IndexedContextRule>
)
```

A credential lookup reports the credential ID in hex, as the indexer spells it, its `schema` version, whether the indexer scanned completely (`complete`), the last ledger it reflects, and why it is incomplete (`reducer_errors`, `index_behind`).

```kotlin
data class IndexedContractSummary(
    val contractId: String,
    val contextRuleCount: Int,
    val externalSignerCount: Int,
    val delegatedSignerCount: Int,
    val nativeSignerCount: Int,
    val firstSeenLedger: Int,
    val lastSeenLedger: Int,
    val contextRuleIds: List<Int>,
    val birthWasmHash: String? = null,
    val creationTransactionHash: String? = null,
    val creationLedger: Long? = null,
    val currentWasmHash: String? = null,
    val derivedAddress: Boolean? = null,
    val collision: Boolean? = null,
    val incomplete: Boolean? = null,
    val incompleteReasons: List<String>? = null
)
```

The counts, ledger range, and rule IDs of a wallet. A credential lookup adds the creation facts, each `null` when the indexer does not report it:

- `birthWasmHash`, `creationTransactionHash`, `creationLedger`: the code of the creation, and the hash and ledger of the creation transaction.
- `currentWasmHash`: the code the wallet runs, as the indexer confirmed it.
- `derivedAddress`: whether the address derives from the indexer's deployer and the credential.
- `collision`: whether derived and other candidates appear in the same answer.
- `incomplete`, `incompleteReasons`: whether a fact about the candidate is missing, and why.

```kotlin
data class IndexedContextRule(val contextRuleId: Int, val signers: List<IndexedSigner>, val policies: List<IndexedPolicy>)
data class IndexedSigner(val signerType: String, val signerAddress: String? = null, val credentialId: String? = null)
data class IndexedPolicy(val policyAddress: String, val installParams: JsonElement? = null)
```

`signerType` is `"External"`, `"Delegated"`, or `"Native"`; `signerAddress` is set for the last two, and `credentialId`, in hex, for a passkey.

```kotlin
data class IndexerStatsResponse(val stats: IndexerStats)
data class IndexerStats(
    val totalEvents: Long,
    val uniqueContracts: Long,
    val uniqueCredentials: Long,
    val firstLedger: Long,
    val lastLedger: Long,
    val eventTypes: List<EventTypeCount>
)
data class EventTypeCount(val eventType: String, val count: Long)
data class HealthCheckResponse(val status: String)
```

## Relayer client

```kotlin
class OZRelayerClient(
    relayerUrl: String,
    timeoutMs: Long = OZConstants.DEFAULT_RELAYER_TIMEOUT_MS,
    injectedClient: HttpClient? = null
) : AutoCloseable
```

Sends transactions to a relayer that sponsors their fees. The kit creates one as `kit.relayerClient`, uses it as [Submission route](#submission-route) describes, and closes it in `kit.close()`. `relayerUrl` must use HTTPS or `http://localhost` and have a host; otherwise the constructor throws `ConfigurationException.InvalidConfig`. An `injectedClient` replaces the HTTP client and stays open after `close()`. Both methods report errors in the response and take an optional `perRequestTimeoutMs`.

#### send

```kotlin
suspend fun send(
    hostFunction: HostFunctionXdr,
    authEntries: List<SorobanAuthorizationEntryXdr>,
    perRequestTimeoutMs: Long? = null
): RelayerResponse
```

Sends a host function with its signed authorization entries; the relayer builds the transaction with its own account and pays.

#### sendXdr

```kotlin
suspend fun sendXdr(
    transactionEnvelope: TransactionEnvelopeXdr,
    perRequestTimeoutMs: Long? = null
): RelayerResponse
```

Sends a signed transaction, which the relayer wraps in a fee bump.

### RelayerResponse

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

Whether the relayer accepted the transaction, its relayer ID, `hash`, and `status`, and on failure the message, an `errorCode`, and details; both can be `null`. `RelayerErrorCodes` names the known codes, and a relayer can send others. The kit confirms a deployment under `hash`, as [Deployment outcomes](#deployment-outcomes) describes.

## Support another smart-account contract

The library ships two layers. The kit on this page is the `oz` layer (`com.soneso.stellar.sdk.smartaccount.oz`): `OZSmartAccountKit` and its managers implement the OpenZeppelin smart account. An implementation for another smart account contract builds on the `core` layer (`com.soneso.stellar.sdk.smartaccount.core`), which holds:

- `SmartAccountUtils`: signature normalization, public key extraction, deployment salt, and address derivation.
- The error catalog: `SmartAccountException` and its codes in `SmartAccountErrorCode`.
- The Soroban auth payload hashes `SmartAccountAuth.buildAuthPayloadHash` and `buildSourceAccountAuthPayloadHash`.

The signer, signature, auth payload, and digest types in `core` follow the formats of the OpenZeppelin contracts. Use them only when your contract accepts those formats; otherwise define types for your contract. The passkey prompt `WebAuthnProvider` (package `oz`) and the platform providers (package `com.soneso.stellar.sdk.smartaccount`) work for any implementation.

`SmartAccountException` is `sealed`. Report errors with its concrete classes, built through the factories of their companions such as `ValidationException.invalidInput(field, reason)`, or with exception types of your own. `SmartAccountException.wrapError` wraps a foreign error in the class of an error code.

## Auth helpers

The building blocks the kit uses to sign authorization entries of a smart account, for code that builds or signs entries by hand. None of them checks for a [wallet change](#wallet-changes).

### SmartAccountAuth

```kotlin
enum class AuthDigestScheme { LEGACY_CONCAT, PREIMAGE_V1 }

data class EntryAuthDigest(
    val signaturePayload: ByteArray,
    val authDigest: ByteArray,
    val delegatedAuthArgs: List<SCValXdr>
)

object SmartAccountAuth {
    suspend fun computeEntryAuthDigest(
        entry: SorobanAuthorizationEntryXdr,
        expirationLedger: UInt,
        networkPassphrase: String,
        contextRuleIds: List<UInt>,
        scheme: AuthDigestScheme
    ): EntryAuthDigest

    @Deprecated("Computes the stellar-accounts 0.7 digest only. Use computeEntryAuthDigest with the AuthDigestScheme of the code the wallet runs.")
    suspend fun buildAuthDigest(signaturePayload: ByteArray, contextRuleIds: List<UInt>): ByteArray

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

| Function | Returns |
|---|---|
| `computeEntryAuthDigest` | The entry's signature payload, the digest External signers sign, and the `__check_auth` arguments Delegated signers authorize. `scheme` must match the wallet's code ([Code identity](trust-and-deployment.md#code-identity)): `LEGACY_CONCAT` for stellar-accounts 0.7, `PREIMAGE_V1` for 0.8.0. |
| `buildAuthDigest` | Deprecated: the 0.7 digest `SHA-256(signaturePayload || contextRuleIds.toXDR())` only. |
| `buildAuthPayloadHash` | The `HashIdPreimage` hash to sign for an entry with address credentials. |
| `buildSourceAccountAuthPayloadHash` | The same hash for an entry with source-account credentials, for its conversion to address credentials; `useUpgradedAuth` selects the address-bound preimage (default) or the earlier one. |
| `signAuthEntry` | A copy of the entry with a signature you computed attached for `signer`; non-empty `contextRuleIds` replace those in the entry. It computes no signature; it throws `TransactionException.SigningFailed` for an entry it cannot encode. |
| `addRawSignatureMapEntry` | A copy of the entry with a raw key and value added to its signature map, such as a Delegated signer's empty placeholder. |

### SmartAccountAuthPayload

```kotlin
data class SmartAccountAuthPayload(
    val signers: MutableMap<SmartAccountSigner, ByteArray>,
    val contextRuleIds: List<UInt>
)

object SmartAccountAuthPayloadCodec {
    fun read(signatureScVal: SCValXdr): SmartAccountAuthPayload
    fun write(payload: SmartAccountAuthPayload): SCValXdr
    fun upsertSigner(payload: SmartAccountAuthPayload, signer: SmartAccountSigner, signatureBytes: ByteArray)
    fun signerFromScVal(scVal: SCValXdr): SmartAccountSigner
}
```

The signature value of a smart account entry: a map of `context_rule_ids` and `signers`. `read` accepts a void value (empty payload) or the map, and `write` encodes it with the signers in the host's map key order. `upsertSigner` adds or replaces a signer's signature, and `signerFromScVal` decodes a signer key. The signature bytes of a passkey or policy signer are an XDR-encoded value, those of an Ed25519 signer the raw 64-byte signature.

## Builders

### OZBuilders

```kotlin
object OZBuilders {
    fun createDefaultContextType(): ContextRuleType
    fun createCallContractContextType(contractAddress: String): ContextRuleType
    fun createCreateContractContextType(wasmHashHex: String): ContextRuleType
    fun createCreateContractContextType(wasmHash: ByteArray): ContextRuleType
    fun createCreateContractExternalRefContextType(owner: String, tag: String): ContextRuleType
    fun collectUniqueSignersFromRules(rules: List<ParsedContextRule>): List<SmartAccountSigner>
}
```

Builds [ContextRuleType](#contextruletype) values with input checks. `contractAddress` and `owner` must be contract addresses (`C...`), else `ValidationException.InvalidAddress`. A hash must have 32 bytes, or 64 hex characters with an optional `0x`, else `ValidationException.InvalidInput`. `collectUniqueSignersFromRules` returns the signers of several rules without duplicates. `createDefaultContext`, `createCallContractContext`, and `createCreateContractContext` are deprecated names of the same builders.

### SmartAccountBuilders

```kotlin
object SmartAccountBuilders {
    fun createDelegatedSigner(publicKey: String): DelegatedSigner
    fun createExternalSigner(verifierAddress: String, keyData: ByteArray): ExternalSigner
    fun createWebAuthnSigner(webauthnVerifierAddress: String, publicKey: ByteArray, credentialId: ByteArray): ExternalSigner
    fun createEd25519Signer(ed25519VerifierAddress: String, publicKey: ByteArray): ExternalSigner

    fun getCredentialIdFromSigner(signer: SmartAccountSigner): ByteArray?
    fun getCredentialIdStringFromSigner(signer: SmartAccountSigner): String?
    fun getPublicKeyFromSigner(signer: SmartAccountSigner): ByteArray?
    fun isDelegatedSigner(signer: SmartAccountSigner): Boolean
    fun isExternalSigner(signer: SmartAccountSigner): Boolean
    fun describeSignerType(signer: SmartAccountSigner): String

    fun signerMatchesCredential(signer: SmartAccountSigner, credentialId: ByteArray): Boolean
    fun signerMatchesCredentialId(signer: SmartAccountSigner, credentialId: String): Boolean
    fun signerMatchesAddress(signer: SmartAccountSigner, address: String): Boolean

    fun signersEqual(a: SmartAccountSigner, b: SmartAccountSigner): Boolean
    fun getSignerKey(signer: SmartAccountSigner): String
    fun collectUniqueSigners(signers: List<SmartAccountSigner>): List<SmartAccountSigner>
}
```

| Group | Functions |
|---|---|
| Construction | Build signers with input checks and throw `ValidationException` for an invalid address or key. A passkey signer's key data is the 65-byte public key followed by the credential ID; an Ed25519 key has 32 bytes. |
| Inspection | Read the credential ID (raw or Base64URL) and the public key of a passkey signer, `null` for other signers; test the signer type. `describeSignerType` is deprecated; map the types to labels in your app. |
| Matching | Test whether a signer is the passkey with this credential ID, or the Delegated signer with this address. |
| Comparison | Compare signers by type and fields; `getSignerKey` returns the signer's `uniqueKey`; `collectUniqueSigners` keeps the first of each signer, in order. |

## Utilities

```kotlin
object SmartAccountUtils
```

#### normalizeSignature

```kotlin
fun normalizeSignature(derSignature: ByteArray): ByteArray
```

Converts a DER P-256 signature to the 64-byte compact form with a low S, as the verifier requires. A malformed signature throws `ValidationException.InvalidInput`.

#### extractPublicKeyFromRegistration

```kotlin
fun extractPublicKeyFromRegistration(
    publicKey: ByteArray? = null,
    authenticatorData: ByteArray? = null,
    attestationObject: ByteArray? = null
): ByteArray
```

Returns the 65-byte uncompressed P-256 key of a registration from the first source given; an empty `publicKey` counts as not given. The sources, in order: `publicKey` as a raw key or SubjectPublicKeyInfo, the COSE key of `authenticatorData`, and that of `attestationObject`. A COSE key must be an ES256 key, and the point must lie on the curve. No source, or a first source without a valid key, throws `ValidationException.InvalidInput`.

#### getContractSalt

```kotlin
suspend fun getContractSalt(credentialId: ByteArray): ByteArray
```

Returns the deployment salt of a credential: the SHA-256 of its raw ID.

#### deriveContractAddress

```kotlin
suspend fun deriveContractAddress(
    credentialId: ByteArray,
    deployerPublicKey: String,
    networkPassphrase: String
): String
```

Returns the wallet address (`C...`) that a deployment from this credential and deployer account gets on this network, without a request.

Throws:

- `ValidationException.InvalidAddress` (7001): the deployer is no valid account.
- `ValidationException.InvalidInput` (7003), `TransactionException.SigningFailed` (5002): the address cannot be encoded or the hash computed.

## Signer and signature types

### SmartAccountSigner

```kotlin
sealed class SmartAccountSigner {
    abstract fun toScVal(): SCValXdr
    abstract val uniqueKey: String
}

data class DelegatedSigner(val address: String) : SmartAccountSigner()

data class ExternalSigner(val verifierAddress: String, val keyData: ByteArray) : SmartAccountSigner() {
    companion object {
        fun webAuthn(verifierAddress: String, publicKey: ByteArray, credentialId: ByteArray): ExternalSigner
        fun ed25519(verifierAddress: String, publicKey: ByteArray): ExternalSigner
    }
}
```

A signer of a context rule. The constructors and factories throw `ValidationException` for an invalid address, empty key data, or a key of the wrong size. A `DelegatedSigner` is an account (`G...`) or contract (`C...`) that authorizes through Soroban's `require_auth`; [addDelegated](#adddelegated) and the kit's wallet-change check admit accounts only. An `ExternalSigner` is a key that the verifier contract checks: a passkey (`webAuthn`) or an Ed25519 key (`ed25519`). `uniqueKey` is `delegated:<address>` or `external:<verifier>:<key data in hex>`, usable as a map key; `ExternalSigner` compares `keyData` by content.

### SmartAccountSignature

```kotlin
sealed class SmartAccountSignature {
    abstract fun toScVal(): SCValXdr
    abstract fun toAuthPayloadBytes(): ByteArray
}

data class WebAuthnSignature(
    val authenticatorData: ByteArray,
    val clientData: ByteArray,
    val signature: ByteArray
) : SmartAccountSignature()

data class Ed25519Signature(val publicKey: ByteArray, val signature: ByteArray) : SmartAccountSignature()

object PolicySignature : SmartAccountSignature()
```

A signature for [SmartAccountAuth](#smartaccountauth)`.signAuthEntry`. The constructors throw `ValidationException.InvalidInput` for a signature that does not have 64 bytes or an Ed25519 public key that does not have 32. `toAuthPayloadBytes()` returns the bytes that `signAuthEntry` stores for the signer in the entry's signature map, and `toScVal()` the signature as a contract value.

| Type | Value |
|---|---|
| `WebAuthnSignature` | A passkey assertion with the 64-byte compact, low-S signature; a map of `authenticator_data`, `client_data`, and `signature`, XDR-encoded in the payload. |
| `Ed25519Signature` | The raw 64-byte signature, as bytes in both forms; `publicKey` is not sent. |
| `PolicySignature` | An empty map, for a rule whose policies authorize without a signer. |
