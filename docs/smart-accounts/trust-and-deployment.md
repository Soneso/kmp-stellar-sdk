# Before mainnet

This page is for developers who take a smart-account app to mainnet, and for those who change an app that users already hold wallets with. It covers how transactions reach mainnet, which deployer to use, what a new device needs to verify a wallet, and the settings that keep released wallets reachable.

Code examples are `suspend` code and use the imports of the [guide](guide.md).

## Before you ship

1. Choose a [mainnet submission route](#mainnet-submission): a relayer of your own, or a funded deployer.
2. Choose your [deployer](#deployers) and keep it: wallet addresses depend on it.
3. Set `networkPassphrase` to `Network.PUBLIC.networkPassphrase` and the mainnet contract values from [Network values](api-reference.md#network-values). Use your production domain as the `rpId` of the passkey provider on your platform page: passkeys created for another `rpId` do not work with it.
4. List every build your wallets run, as [Code identity](#code-identity) describes.
5. Give every wallet a second signer before it holds real value ([guide](guide.md#add-signers)). Know [which passkey connects where](guide.md#which-passkey-connects-where).
6. Use persistent storage from your platform page; the passkey records it holds let a device reconnect without verifying the wallet's creation again.
7. If your wallets can be older than a year, set a Horizon server with the full history, as [First connect of a new device](#first-connect-of-a-new-device) describes.
8. Limit balances, signer permissions, policy allowances, and relayer permissions, and monitor your wallets. Keep a signer that can authorize an upgrade of the wallet contract, such as the signer of a Default rule: an [upgrade](#code-identity) is how a wallet gets corrected account code.

## Mainnet submission

The smart-account demo app and the relayer proxy it uses work only with testnet. On mainnet, your app needs a submission route of its own. The deployment and every transaction cost XLM for fees and contract storage rent, and the route decides who pays. We recommend a relayer: it pays the fees, so your users need no XLM for them, and no key that pays has to be in your app. Of the two relayer routes, the first needs the least to run.

| Route | What you run | Who pays the fees |
|-------|--------------|-------------------|
| A proxy of your own in front of OpenZeppelin's managed Channels service | The proxy. It keeps your Channels API key on your server and applies your allowlists and rate limits. | The service |
| A self-hosted OpenZeppelin Relayer with the Channels plugin | The relayer and a funded account | Your account |
| No relayer | A funded deployer account, set as `deployerKeypair` | Your deployer account, which also sources the wallet's transactions |

Set `relayerUrl` to your proxy on the first route, and to your relayer on the second. The kit posts each transaction there as JSON and sends no API key, so a service that needs a key sits behind a proxy of yours. On the first route, your proxy forwards to the managed [Channels service](https://docs.openzeppelin.com/relayer/1.10.x/guides/stellar-channels-guide), whose mainnet endpoint is `https://channels.openzeppelin.com`; a [reference proxy](https://github.com/stellar/smart-account-kit/tree/main/relayer-proxy) shows the first route on testnet. The [Channels plugin](https://docs.openzeppelin.com/relayer/plugins/channels) page describes the second.

A relayer that filters deployments must allow your deployer address and your account WASM hash. [Submission route](api-reference.md#submission-route) shows which route each call takes.

## Deployers

The deployer's address and the passkey's credential ID together give the wallet its address. The deployer has no rights over the wallet after the creation.

| Deployer | Config | Sources and pays transactions | Needs a relayer |
|----------|--------|-------------------------------|-----------------|
| Shared default | neither field set, or `deployerKeypair` set to its key | never: anyone can derive its key | yes |
| Your account, key in the app | `deployerKeypair` | yes, on the RPC route | no |
| Your account, key on your backend | `deployerSigner` | never: the kit holds no key | yes |

The shared default deployer needs no setup. With a deployer of your own, your wallets are recognizable on the network by their deployer. For your own deployer we recommend `deployerSigner`: a `deployerKeypair` puts the account's secret key into your app, where it can be extracted.

Your own deployer account must exist on the network with the minimum XLM reserve, also when a relayer pays the fees, and the weights of the deployer's signatures must reach the account's medium threshold. The shared default deployer's account exists on testnet and mainnet. With a `deployerKeypair` of your own, fund the account with XLM for fees; `kit.getDeployer().getAccountId()` returns its address.

### Deployer key on your backend

To create wallets with your own deployer account while its keys stay on your backend, set `deployerSigner` instead of `deployerKeypair`. Its `address` is the deployer's account address (`G...`). A config with both fields, or with another address type, throws `ConfigurationException.InvalidConfig`.

For each deployment, the kit calls the signer's `signAuthEntry` with the deployer's authorization entry as base64 `SorobanAuthorizationEntry` XDR, with nonce and expiration ledger set and without a signature. Your backend returns the signed entry, and the kit sends it as it is. The network checks the signatures, so an account with a disabled master key or with several signers can deploy. If the signer throws or does not return a valid entry, the call throws `TransactionException.SigningFailed`. `deployPendingCredential` tries the deployment again, also after the network refused the signatures.

The signer forwards the entry through `requestSignature`, your app's authenticated request to the backend:

```kotlin
fun createConfig(
    webauthnProvider: WebAuthnProvider,
    storage: StorageAdapter,
    requestSignature: suspend (entryXdr: String) -> String
) = OZSmartAccountConfig(
    rpcUrl = "https://soroban-testnet.stellar.org",
    networkPassphrase = Network.TESTNET.networkPassphrase,
    accountWasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1",
    webauthnVerifierAddress = "CB26VN37RCVNTHJZDEPK6IRO2MMTS3Z2IEO5JD5BINY2OOJ5KKJG7NKY",
    relayerUrl = "https://relayer.example.com",
    webauthnProvider = webauthnProvider,
    storage = storage,
    deployerSigner = object : OZDeployerSigner {
        override val address = "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ"
        override suspend fun signAuthEntry(entryXdr: String) = requestSignature(entryXdr)
    }
)
```

With `autoSubmit = true`, `createWallet` and `deployPendingCredential` send the host function and the signed entry through the relayer, which sources the transaction and pays. Without `relayerUrl`, or with `forceMethod = SubmissionMethod.RPC`, they throw `TransactionException.SubmissionFailed` (5003): `createWallet` before the passkey prompt, `deployPendingCredential` before it builds the transaction. With `autoSubmit = false`, they return the `relayerPayload` and need no relayer.

Your backend must check every entry before it signs it. The entry comes from the app, and an attacker can send your endpoint an entry of their own. A signature on such an entry lets them deploy other code, or a wallet with their signers, under your deployer address.

`signWalletCreation` signs an entry only if all of this holds:

- The entry asks for the signature of your deployer account and holds no sub-invocations.
- It creates one contract from your deployer address, with your account WASM hash.
- The wallet gets exactly one signer: a passkey on your WebAuthn verifier, with a public key that is a point on the secp256r1 curve and key data within the contract's limit of 256 bytes.
- The wallet gets your policies.
- The salt is the SHA-256 hash of the passkey's credential ID, which ties the wallet address to that passkey.

The function signs with one key of the deployer account, which need not be its master key, and with your network passphrase, so the signature holds on that network only. If the account needs several signatures, call `Auth.authorizeEntry` once for each key. The network requires the signatures in ascending order of the raw public keys, which is not always the order of the `G...` addresses, so sign in that order.

```kotlin
import com.soneso.stellar.sdk.crypto.getSha256Crypto
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.xdr.*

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

## First connect of a new device

Before a device trusts a wallet, the kit verifies the transaction that created it, once for each device, as [Device approval](guide.md#device-approval) explains. The kit uses the creation hash stored in the passkey's record, or else the creation transaction the indexer names, and reads that transaction from the RPC, then from Horizon. Testnet and mainnet have a default indexer and a default Horizon server. SDF's public Horizon keeps about one year of history; for older wallets set a full-history server with `horizonUrl = OZHorizonUrl.Custom(url)`. `OZHorizonUrl.Disabled` reads from the RPC only.

## Keep released wallets reachable

Once users hold wallets, a change of the account build, the default policies, or the deployer must leave those wallets reachable. The settings in this section hold the builds, policies, and deployers your earlier releases used.

### Code identity

A smart account is a contract, and the WASM hash in its instance entry names the code it runs. A digest scheme is the way a build computes the value its signers sign. The kit signs with the digest scheme of that code and trusts its `__check_auth`, so an app pins the builds it knows. A connect to an existing wallet that runs other code is refused before the kit connects, and the kit signs no authorization entry for such a wallet.

By default the kit accepts `accountWasmHash` alone. To connect to wallets that run more builds, list their hashes in `acceptedWasmHashes`. A passkey connect also checks the build a wallet was created with against `acceptedBirthWasmHashes`, whose default is `accountWasmHash` alone. Wallets created under an earlier `accountWasmHash` need that hash in `acceptedBirthWasmHashes`, and in `acceptedWasmHashes` while they run it. Each entry has 64 hex characters, in upper or lower case, and both lists contain `accountWasmHash`:

```kotlin
val config = OZSmartAccountConfig(
    rpcUrl = "https://soroban-testnet.stellar.org",
    networkPassphrase = Network.TESTNET.networkPassphrase,
    accountWasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1", // new wallets
    webauthnVerifierAddress = "CB26VN37RCVNTHJZDEPK6IRO2MMTS3Z2IEO5JD5BINY2OOJ5KKJG7NKY",
    relayerUrl = "https://relayer.example.com",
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

Every hash in `acceptedWasmHashes` needs a digest scheme, `accountWasmHash` included; entries of `acceptedBirthWasmHashes` need none. The kit knows the scheme of three builds:

| WASM hash | Build | Digest scheme |
|-----------|-------|---------------|
| `1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a` | stellar-contracts 1e513890 | `AuthDigestScheme.LEGACY_CONCAT` |
| `203e2970d9fed24fb5fca2e0aeebb3c1e4648b76dd6601567178e6474c9fec6f` | stellar-accounts 0.7.3 | `AuthDigestScheme.LEGACY_CONCAT` |
| `c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1` | stellar-accounts 0.8.0 | `AuthDigestScheme.PREIMAGE_V1` |

Map every other build your wallets run, your own builds included, in `authDigestSchemes`: `LEGACY_CONCAT` for the stellar-accounts 0.7 digest, `PREIMAGE_V1` for the 0.8.0 digest. With the wrong scheme the contract rejects every authorization after the signers have signed.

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

A wallet upgrade is a call of the wallet's `upgrade` function through `adminContractCall`. The kit refuses a target hash outside `acceptedWasmHashes`, so list the new build before you upgrade any wallet; [adminContractCall](api-reference.md#admincontractcall) shows the call.

#### Use your own build

To deploy your own build of the smart account, clone the [OpenZeppelin stellar-contracts](https://github.com/OpenZeppelin/stellar-contracts) repository, build the account, and upload it:

```bash
# Build the smart account WASM
stellar contract build --package multisig-account-example

# Upload to testnet with an identity of `stellar keys`, and capture the returned hash
stellar contract upload \
  --network testnet \
  --source <identity> \
  --wasm target/wasm32v1-none/release/multisig_account_example.wasm
```

The command prints a hex string. Use it as `accountWasmHash`, and map it in `authDigestSchemes` with the digest your build implements:

```kotlin
val ownBuild = "7d1e3a5c9b2f4e6081a3c5d7e9f1b3a5c7e9d1f3b5a7c9e1d3f5b7a9c1e3d5f7" // the hash the upload printed

val config = OZSmartAccountConfig(
    rpcUrl = "https://soroban-testnet.stellar.org",
    networkPassphrase = Network.TESTNET.networkPassphrase,
    accountWasmHash = ownBuild,
    webauthnVerifierAddress = "CB26VN37RCVNTHJZDEPK6IRO2MMTS3Z2IEO5JD5BINY2OOJ5KKJG7NKY",
    relayerUrl = "https://relayer.example.com",
    authDigestSchemes = mapOf(ownBuild to AuthDigestScheme.PREIMAGE_V1) // built from the 0.8.0 sources
)
```

### Policy sets

A device that verifies a wallet's creation also checks the policies the creation installed on rule 0. It accepts `defaultPolicies` and each map in `acceptedPolicySets`, and refuses a wallet created with another map. A per-call `policies` map of `createWallet` or `deployPendingCredential` must therefore equal one of them; another map throws `ValidationException.InvalidInput` (7003) before the passkey prompt. When you change `defaultPolicies`, list the earlier map in `acceptedPolicySets` so that wallets created with it stay reachable on new devices.

### Change the deployer

Without a passkey record that names the wallet, a passkey connect looks for it only at the addresses derived from the configured deployer and from each entry of `acceptedDeployers`. Deriving them needs only the deployer's address. When you change the deployer, list the earlier one in `acceptedDeployers` so that its wallets stay reachable.

### Move a deployer key from the app to your backend

When released versions of your app hold the secret key of your own deployer account in `deployerKeypair`, move it without changing a wallet address, which derives from the deployer address. Add a signer whose weight reaches the account's medium threshold, and keep its key on your backend. Release a version with `deployerSigner`. Once your users have updated, set the old master key's weight to 0. Before that, the remaining signers' weights must also reach the high threshold, or nobody can change the account's signers or thresholds again. From then on, older versions of the app can no longer create wallets or pay fees with the old key; connecting to existing wallets keeps working.

## Compatibility flags

Two flags choose between the address-bound authorization format of Protocol 27 and the earlier format. Both default to `true`, the address-bound format. Set one to `false` only for a counterpart that cannot handle that format:

- `useUpgradedAuthForWalletSigners` sets the format of the entries that Stellar account signers (`SelectedSigner.Wallet`) sign. Set it to `false` when the wallet software behind `externalWallet` cannot sign the address-bound preimage.
- `useUpgradedAuth` sets the format of the kit's simulations and of the testnet funding transfer. Set it to `false` when your relayer cannot parse Protocol 27 authorization XDR.

## Security advisories

- The kit adds only Stellar accounts (`G...`) as delegated signers. A contract as delegated signer can let anyone authorize the smart account without a key. The advisory is [GHSA-jpg9-m7w4-c7wc](https://github.com/OpenZeppelin/stellar-contracts/security/advisories/GHSA-jpg9-m7w4-c7wc). `addDelegated`, `addContextRule`, and the signing methods also refuse the wallet itself and the shared default deployer, whose secret key derives from a public string.
