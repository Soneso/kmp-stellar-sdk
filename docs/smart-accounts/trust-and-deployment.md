# Trust and deployment

This guide is for developers who take a smart-account app to production. It covers how transactions reach mainnet, which deployer to use, how the kit decides to trust a wallet, which code it accepts, and the settings that keep older wallets reachable. The [SDK guide](README.md) covers the daily operations; the [onboarding guide](onboarding.md) explains the concepts used here.

Code examples assume a `suspend` calling context and the imports of the [SDK guide](README.md#before-you-start).

## Before you ship

1. Choose a [mainnet submission route](#mainnet-submission): a relayer of your own, or a funded deployer.
2. Choose your [deployer](#deployers) and keep it: wallet addresses depend on it.
3. Set the mainnet contract values from [Network values](README.md#network-values).
4. List every build your wallets run, as [Code identity](#code-identity) describes.
5. Give every wallet a backup signer ([SDK guide](README.md#add-signers-and-a-backup)) and know [which passkey connects where](#which-passkey-connects-where).
6. Use persistent storage from your platform page; the passkey records it holds let a device reconnect without verifying the wallet's creation again.

## Mainnet submission

The smart-account demo app and the relayer proxy it uses work only with testnet; on mainnet, your app submits through its own relayer or a funded deployer of its own. For a relayer, one option is your own proxy in front of `https://channels.openzeppelin.com`, the mainnet endpoint of OpenZeppelin's managed [Channels service](https://docs.openzeppelin.com/relayer/1.10.x/guides/stellar-channels-guide); the service pays the fees. The proxy keeps the Channels API key on your server and applies your own allowlists and rate limits; a [reference proxy](https://github.com/stellar/smart-account-kit/tree/main/relayer-proxy) shows this pattern on testnet. Another option is a self-hosted OpenZeppelin Relayer with the [Channels plugin](https://docs.openzeppelin.com/relayer/plugins/channels), where a funded account of yours pays the fees. Without a relayer, a funded custom `deployerKeypair` sources and pays the wallet's transactions.

A relayer that filters deployments must allow your deployer address and your account WASM hash. [Submission route](api-reference.md#submission-route) shows which route each call takes.

## Deployers

The deployer's address and the passkey's credential ID together give the wallet its address. The deployer has no rights over the wallet after the creation.

| Deployer | Config | Sources and pays transactions | Needs a relayer |
|----------|--------|-------------------------------|-----------------|
| Shared default | neither field set, or `deployerKeypair` set to its key | never: anyone can derive its key | yes |
| Your account, key in the app | `deployerKeypair` | yes, on the RPC route | no |
| Your account, key on your backend | `deployerSigner` | never: the kit holds no key | yes |

Your own deployer account must exist on the network, and the weights of the deployer's signatures must reach the account's medium threshold. The shared default deployer's account exists on testnet and mainnet. With a `deployerKeypair` of your own, fund the account with XLM for fees; `kit.getDeployer().getAccountId()` returns its address.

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

Sign only creations you have checked. A signature on any other entry lets its holder deploy other code, or wallets with other signers, under your deployer address. This function signs an entry only for your deployer address and only for one creation of your account WASM from that address, without sub-invocations. The creation must hold one passkey signer on your verifier whose public key is a point on the secp256r1 curve and whose key data fits the contract's 256-byte limit, your policies, and a salt equal to SHA-256 of the credential ID. It signs with one key of the deployer account, which need not be its master key, and with your network passphrase, so the signature holds on that network only. With several keys, call `Auth.authorizeEntry` once per key in ascending order of the raw public keys, which is not always the text order of their `G...` addresses: it appends each signature, and the network requires that order.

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

### Move a deployer key from the app to your backend

When released versions of your app hold the secret key of your own deployer account in `deployerKeypair`, move it without changing a wallet address, which derives from the deployer address. Add a signer whose weight reaches the account's medium threshold, and keep its key on your backend. Release a version with `deployerSigner`. Once your users have updated, set the old master key's weight to 0. Before that, the remaining signers' weights must also reach the high threshold, or nobody can change the account's signers or thresholds again. From then on, older versions of the app can no longer create wallets or pay fees with the old key; connecting to existing wallets keeps working.

### Change the deployer

Without a passkey record that names the wallet, a passkey connect looks for it only at the addresses derived from the configured deployer and from each entry of `acceptedDeployers`. Deriving them needs only the deployer's address. When you change the deployer, list the earlier one in `acceptedDeployers` so that its wallets stay reachable.

## Device approval

A passkey proves that the user holds a key. It does not prove that the wallet at an address is one your app created, or that the passkey controls it. Before a device trusts a wallet for a passkey, the kit checks:

- the wallet runs code your app accepts ([Code identity](#code-identity));
- for the passkey that created the wallet, the creation transaction matches the way your app creates wallets: an accepted deployer, accepted account code, accepted policies, and this passkey as the single signer;
- the passkey is a signer of its context rule and produces a valid signature.

A device runs the creation check once per passkey and wallet, and stores the result in the passkey's record. That stored result is the device's approval of the wallet. The code and context-rule checks run on every connect. These operations store it:

- a confirmed creation by `createWallet` or `deployPendingCredential` on this device;
- a verified passkey connect;
- `confirmPasskeySigner`;
- `addNewPasskeySigner`, and `credentialManager.sync`, once the context rule holds the new signer.

On an approved wallet, later connects skip the creation check, and a saved session restores without a prompt. A passkey that this device added with `addNewPasskeySigner` counts as approved for the restore while its record waits for the addition to confirm. Every restore still checks the wallet's code, the build stored with the record, and the context rule. The kit keeps the session of a wallet that is not approved. It ends the session when the session has expired and when the restore fails with `NotFound`, `ProvenanceUnverified`, `OwnershipUnverified`, or `CodeNotAccepted` from [First connect on a device](#first-connect-on-a-device). `connectWallet()` then returns `null`, or prompts when `prompt = true` is set. Other errors, such as a transport error, reach the caller and keep the session. [connectWallet](api-reference.md#connectwallet) gives the full sequence and its events.

### First connect on a device

A device that has not approved the wallet reads the transaction that created it. It uses the creation hash stored in the passkey's record, or else the creation transaction the indexer names, and reads that transaction from the RPC, then from Horizon. Testnet and mainnet have a default indexer and a default Horizon server. SDF's public Horizon keeps about one year of history; for older wallets set a full-history server with `horizonUrl = OZHorizonUrl.Custom(url)`. `OZHorizonUrl.Disabled` reads from the RPC only.

A connect that cannot verify the wallet throws one of these errors:

| Error | Meaning | What to do |
|-------|---------|------------|
| `WalletException.CodeNotAccepted` | The wallet runs code outside `acceptedWasmHashes`. | Show that the wallet runs unknown code. See [Code identity](#code-identity). |
| `WalletException.ProvenanceUnverified` | The creation could not be verified; `reason` says why. | Retry only when `reason.isPermanent` is false. |
| `WalletException.OwnershipUnverified` | The passkey is not a verified signer of the wallet, or its signature failed. | Connect with the right passkey, or confirm it with `confirmPasskeySigner`. |
| `WalletException.IndexerBehind` | The indexer has not reached the wallet's creation. | Retry later. |
| `WalletException.NotFound` | No wallet exists at the passkey's addresses. | Create a wallet, or check the deployer settings. |

The first three end the kit's connection to that wallet. The `reason` of `ProvenanceUnverified`:

| Reason | Permanent | Cause |
|--------|-----------|-------|
| `NOT_DERIVED_ADDRESS` | no | The named wallet is neither derived from the passkey and an accepted deployer nor the wallet of its record. |
| `BIRTH_BUILD_NOT_ACCEPTED` | no | The wallet was created with code outside `acceptedBirthWasmHashes`. |
| `BIRTH_PROFILE_MISMATCH` | no | The creation used a deployer, salt, signer, or policy map the configuration does not accept. |
| `CLAIM_MISMATCH` | no | The creation transaction differs from the indexer's claim. |
| `NOT_TOP_LEVEL_CREATION` | yes | The named transaction holds no top-level creation of the wallet, so it cannot prove the creation. |
| `HISTORY_UNDECODABLE` | no | The creation transaction could not be decoded. |
| `CREATION_HASH_UNKNOWN` | yes | No creation hash is stored and no indexer is configured. |
| `CREATION_HISTORY_UNAVAILABLE` | yes | Neither the RPC nor the Horizon server holds the creation transaction. |
| `INDEXER_MALFORMED` | no | The indexer's answer is invalid. |
| `INDEXER_REDUCER_ERRORS` | no | The indexer reports reducer errors and does not list the wallet, without being behind. |
| `INDEXER_TARGET_INCOMPLETE` | no | The indexer lists the wallet as incomplete, or created after its indexed range. |
| `INDEXER_TARGET_DUPLICATE` | no | The indexer lists the wallet more than once. |
| `INDEXER_TARGET_MISSING` | yes | An indexer that is current does not list the wallet. |

A permanent reason holds with this device's records and the configured sources; a changed configuration, such as a full-history `horizonUrl` for `CREATION_HISTORY_UNAVAILABLE`, can change the result.

## Which passkey connects where

| Passkey | How it connects |
|---------|-----------------|
| The passkey that created the wallet | `connectWallet` on any device. The wallet sits at an address derived from the passkey, and a new device verifies its creation. |
| A passkey added on this device with `addNewPasskeySigner` | `connectWallet` on this device. Its record names the wallet and the rule. |
| A passkey added on another device, or synced to this one | `connectWallet` after `confirmPasskeySigner` on this device. That call needs a connection made with a passkey this device has approved. |
| A passkey added with `addPasskey` while attached by `connectToContract`, as in a recovery | Only through `connectToContract`, signing with `selectedSigners`. No device holds an approval it can build on. |

When the app's storage is lost, a device keeps working with the creating passkey: `connectWallet` derives the address and verifies the creation again. An added passkey loses its record; it connects again after `confirmPasskeySigner` from a connection with an approved passkey.

### Connect by address without a passkey

`connectToContract(contractId)` attaches the kit to a wallet by address. It uses no passkey and saves no session. It checks only that the contract exists and runs accepted code. It verifies neither the wallet's creation nor that any passkey controls it, so do not show such a wallet as a verified deposit address. The single-passkey methods throw `WalletException.HeadlessConnection` on this connection; operations go through `selectedSigners`. Backends and agents with their own keys use it, and so does a recovery. [connectToContract](api-reference.md#connecttocontract) has a signing example.

## Code identity

A smart account is a contract, and the WASM hash in its instance entry names the code it runs. The kit signs with the digest scheme of that code and trusts its `__check_auth`, so an app pins the builds it knows. A connect to an existing wallet that runs other code is refused before the kit connects, and the kit signs no authorization entry for such a wallet.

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

Map every other build your wallets run, your own builds included, in `authDigestSchemes`: `LEGACY_CONCAT` for the stellar-accounts 0.7 digest, `PREIMAGE_V1` for the 0.8.0 digest. With the wrong scheme the contract rejects every authorization after the signers have signed. No hash signs with a default scheme. Construction throws `ConfigurationException.InvalidConfig` for an empty list, an entry that is not 64 hex characters, a list without `accountWasmHash`, and an `acceptedWasmHashes` entry without a scheme.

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

### Use your own build

To deploy your own build of the smart account, clone the [OpenZeppelin stellar-contracts](https://github.com/OpenZeppelin/stellar-contracts) repository, build the account, and upload it:

```bash
# Build the smart account WASM
stellar contract build --package multisig-account-example

# Upload to testnet and capture the returned hash
stellar contract upload \
  --network testnet \
  --source <deployer-secret> \
  --wasm target/wasm32v1-none/release/multisig_account_example.wasm
```

The command prints a hex string. Use it as `accountWasmHash`, and map it in `authDigestSchemes` with the digest your build implements.

## Policy sets

A device that verifies a wallet's creation also checks the policies the creation installed on rule 0. It accepts `defaultPolicies` and each map in `acceptedPolicySets`, and refuses a wallet created with another map. A per-call `policies` map of `createWallet` or `deployPendingCredential` must therefore equal one of them; another map throws `ValidationException.InvalidInput` (7003) before the passkey prompt. When you change `defaultPolicies`, list the earlier map in `acceptedPolicySets` so that wallets created with it stay reachable on new devices.

## Compatibility flags

Two flags choose between the address-bound authorization format of Protocol 27 and the earlier format. Both default to `true`, the address-bound format. Set one to `false` only for a counterpart that cannot handle that format:

- `useUpgradedAuthForWalletSigners` sets the format of the entries that Stellar account signers (`SelectedSigner.Wallet`) sign. Set it to `false` when the wallet software behind `externalWallet` cannot sign the address-bound preimage.
- `useUpgradedAuth` sets the format of the kit's simulations and of the testnet funding transfer. Set it to `false` when your relayer cannot parse Protocol 27 authorization XDR.

Each flag changes only its own path.

## Security advisories

- The kit adds only Stellar accounts (`G...`) as delegated signers. A contract as delegated signer can let anyone authorize the smart account without a key. The advisory is [GHSA-jpg9-m7w4-c7wc](https://github.com/OpenZeppelin/stellar-contracts/security/advisories/GHSA-jpg9-m7w4-c7wc). `addDelegated`, `addContextRule`, and the signing methods also refuse the wallet itself and the shared default deployer, whose secret key derives from a public string.
