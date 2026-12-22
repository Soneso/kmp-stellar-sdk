# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added
- `OZTransactionOperations.transfer` and the methods of `OZSignerManager`, `OZPolicyManager` and `OZContextRuleManager` that submit a transaction take the optional `resolveContextRuleIds` callback that `contractCall` takes. The callback supplies the context rule IDs for each auth entry and replaces the automatic resolution. Kotlin calls compile unchanged.
- `OZSmartAccountConfig.acceptedWasmHashes` lists the account builds a kit connects to, as WASM hashes. The default is `accountWasmHash` alone. A list that is empty or lacks `accountWasmHash` throws `ConfigurationException.InvalidConfig`. `resolvedAcceptedWasmHashes` gives the list as the kit applies it. The built-in digest scheme table also maps the builds `1b5f4534...` (stellar-contracts 1e513890) and `203e2970...` (stellar-accounts 0.7.3) to the legacy digest.
- `OZTransactionOperations.adminContractCall` and `OZMultiSignerManager.multiSignerAdminContractCall` sign a wallet-changing call: a call to `execute`, `upgrade` or a function that adds or removes a signer or policy or adds, removes or updates a context rule on the connected smart account. Apart from that they work as `contractCall` and `multiSignerContractCall` do. An `upgrade` call needs a target hash from `acceptedWasmHashes` and the smart account as operator.
- `OZSmartAccountConfig.deployerSigner` (`OZDeployerSigner`) lets an app create wallets with its own deployer account while the deployer's keys stay outside the app, for example on its backend. Its `signAuthEntry` receives the deployer's unsigned authorization entry of the wallet creation as base64 XDR and returns it signed. `createWallet` and `deployPendingCredential` send the returned entry with the host function through the relayer, as for the shared default deployer. The network checks the signatures against the signers and the medium threshold of the deployer account, so an account with a disabled master key or several signers can deploy. `getDeployer()` then returns the keypair of the signer's address without a secret key. Setting both `deployerKeypair` and `deployerSigner` throws `ConfigurationException.InvalidConfig`, and so does a signer address that is not an account (G...) address.

- `OZSignerManager.confirmPasskeySigner(credentialId, contextRuleId)` confirms on this device a passkey that is already a signer of the connected wallet, for example one added on another device, and saves its approved record, so the passkey connects to the wallet. It needs a connection made with a passkey whose record approves the wallet. It reads the given context rule or the rules below `maxContextRuleScanId`, requires one signer of the configured WebAuthn verifier held exactly once by an unexpired rule, and verifies a passkey assertion against that signer's key. It sends no transaction.

### Changed
- Breaking: `createWallet` and `deployPendingCredential` with `autoSubmit = true` send the deployment through a relayer when they use the shared default deployer or a `deployerSigner`. The kit uses the shared default deployer when neither `deployerKeypair` nor `deployerSigner` is set, or when `deployerKeypair` holds that same keypair. Anyone can derive its secret key, so it only signs the authorization of the wallet creation, and the relayer submits and pays. Without a configured `relayerUrl`, or with `forceMethod = SubmissionMethod.RPC`, both methods throw `TransactionException.SubmissionFailed` (code 5003): `createWallet` before the passkey prompt, `deployPendingCredential` before it builds the transaction and without changing the stored credential. Such code must configure `relayerUrl`, or set its own funded `deployerKeypair`. With an own deployer, new wallets get other contract addresses, because a wallet's address derives from the deployer and the passkey credential. In 1.20.0, without a relayer both methods sent the deployment through the RPC with the shared deployer as source account and fee payer.
- Breaking: with the shared default deployer or a `deployerSigner`, `transfer`, `contractCall`, `adminContractCall`, `executeAndSubmit`, `submit`, their multi-signer forms in `OZMultiSignerManager` and the submitting methods of `OZSignerManager`, `OZPolicyManager` and `OZContextRuleManager` send their transactions only through a relayer. Without a configured `relayerUrl`, whatever `forceMethod` says, or with `forceMethod = SubmissionMethod.RPC`, they throw `TransactionException.SubmissionFailed` (code 5003) after their local input checks, before any passkey or external signer is asked and before any request. Such code must configure `relayerUrl`, or set its own funded `deployerKeypair`. In 1.20.0, the RPC route sent these transactions with the shared deployer, whose secret key anyone can derive, as source account and fee payer.
- Breaking: `CreateWalletResult.signedTransactionXdr` and `DeployPendingResult.signedTransactionXdr` are nullable, and both results have the new `relayerPayload` (`RelayerDeploymentPayload`). With the shared default deployer or a `deployerSigner`, `signedTransactionXdr` is null. `relayerPayload` then holds, as base64 XDR in `func` and `auth`, the host function and the signed authorization entry that the relayer's `send` call takes. With an own `deployerKeypair`, `signedTransactionXdr` holds the signed transaction and `relayerPayload` is null. Code that reads `signedTransactionXdr` must handle null, and code that submits the deployment itself after `autoSubmit = false` must send `relayerPayload` to a relayer for these deployers. In 1.20.0, `signedTransactionXdr` always held the transaction signed by the deployer.
- Breaking: `createWallet` and `deployPendingCredential` store the transaction hash of the wallet creation in the new `StoredCredential.deploymentTransactionHash` as soon as they know it: before they send the transaction to the RPC, when the relayer returns it, and for a signed transaction they return with `autoSubmit = false`. When the call throws after the network may have received the creation, such as `TransactionException.Timeout` (code 5004), the credential is `PENDING` with that hash, because the network may still create the wallet. A deployment that does not reach the network or fails on chain marks the credential `FAILED` when no contract exists at its address; otherwise the credential stays unchanged. Code that handles only `FAILED` credentials after a deployment error must handle these `PENDING` ones too. `connectWallet` with the credential ID connects when the wallet exists on chain and its creation verifies; otherwise `deployPendingCredential` retries the deployment. In 1.20.0, a timeout marked the credential `FAILED` and stored no hash.
- Breaking: `createWallet` and `deployPendingCredential` with `autoFund = true` return the created wallet also when its funding fails, including when the new wallet does not become visible to the RPC in time. `CreateWalletResult.fundResult` and `DeployPendingResult.fundResult` (`FundWalletResult`) hold `success`, the funded `amount`, the funding `transactionHash` when the submission returned one, and the `error`. The kit stays connected to the new wallet, and the stored credential stays approved. A cancellation and `WalletException.CodeNotAccepted` end the call with an exception. Code that catches a funding error from these methods must check `fundResult.success` and can fund again with `fundWallet`. In 1.20.0, both methods threw the funding error after they created and connected the wallet.
- Breaking: automatic context rule resolution throws `ValidationException.InvalidInput` when its second tier leaves two or more rules for one context. Among several rules for one context, the first tier takes the rule whose signers are exactly the selected signers, and the second the rules without policies whose signers are all selected. The second tier leaves two or more rules when the selected signers hold all signers of several rules without policies for the exact context or, without such a rule, of several such Default rules. Code that signs for such an account without `resolveContextRuleIds` must pass the rule IDs through it. When the second tier leaves none and at least one signer is selected, the third takes the one rule with at least one policy whose signers include every selected signer. In 1.20.0, the third tier also ran after a tie in the second and could pick a rule without policies, which the contract accepts only with all its signers. The error reads "Unable to resolve a unique context rule" and lists the rules for the context, where 1.20.0 threw "Selected signers match multiple context rules" or "No context rule contains all selected signers".
- Breaking: the `resolveContextRuleIds` parameter changes the signatures of `OZTransactionOperations.transfer` and of the submitting methods of `OZSignerManager`, `OZPolicyManager` and `OZContextRuleManager`. Swift and Objective-C code that calls one of these methods on the Apple framework must pass the new argument, `nil` for automatic resolution, because the framework exports one signature per method. JVM code compiled against an earlier version must be recompiled.
- A `deployerKeypair` without a secret key and without `deployerSigner` makes `createWallet` and `deployPendingCredential` throw `TransactionException.SubmissionFailed` (code 5003) that names `deployerSigner`, before any passkey prompt or build and without changing a stored credential. For deployment, set `deployerSigner` and use a relayer, or set a `deployerKeypair` with its secret key. The submitting wallet methods refuse a keyless deployer on every route that needs the deployer's envelope signature, before a passkey or external signer signs; such a deployer uses the relayer's host-function route.
- `ContextRuleType` values print as `Default`, `CallContract:<contract address>`, `CreateContract:<WASM hash in lowercase hex>` and `CreateContractExternalRef:<owner>:<tag>`. The context rule resolution errors name the context in this form.
- Breaking: a kit connects only to a smart account whose code is listed in `acceptedWasmHashes`. Every connect to an existing wallet reads the WASM hash the account runs, and so does every signing operation with an authorization entry of the smart account. The kit throws `WalletException.CodeNotAccepted` (code 2005) for a hash that is not listed and for an account without WASM code. A refused connect also ends the connection to that wallet and removes its stored session. A session restore does not throw in that case: it clears the stored session and returns null, or prompts for a passkey with `prompt = true`. An app whose wallets run other builds lists their hashes. `WalletException` is a sealed class and `SmartAccountErrorCode` an enum: an exhaustive `when` over either needs the new branch.
- Breaking: signing does not fall back to the legacy digest. A smart account whose instance entry the RPC does not return fails with `TransactionException.SigningFailed` before a signer is asked.
- Breaking: `OZSmartAccountConfig` requires a digest scheme for every hash in `acceptedWasmHashes`, `accountWasmHash` included, and throws `ConfigurationException.InvalidConfig` that names a hash without one. Map an own build in `authDigestSchemes`.
- Breaking: the `acceptedWasmHashes`, `deployerSigner`, `acceptedDeployers`, `acceptedBirthWasmHashes`, `acceptedPolicySets` and `horizonUrl` parameters change the signatures of the `OZSmartAccountConfig` constructor and of `copy()`. Swift and Objective-C code that calls the initializer or `doCopy` on the Apple framework must pass the new arguments, the defaults being `nil` for `acceptedWasmHashes`, `deployerSigner` and `acceptedBirthWasmHashes`, empty lists for `acceptedDeployers` and `acceptedPolicySets`, and `OZHorizonUrl.NetworkDefault` for `horizonUrl`. JVM code compiled against an earlier version must be recompiled.
- Breaking, only for callers who send a wallet-changing call through the low-level call methods `contractCall`, `submit` or their multi-signer forms: these methods, `transfer`, `multiSignerTransfer` and `fundWallet` refuse an authorization entry of the smart account that holds such a call, even nested, with `ValidationException.InvalidInput` (code 7003) before a signer is asked. Send the call directly with `adminContractCall` or `multiSignerAdminContractCall`. Code that uses `OZSignerManager`, `OZPolicyManager`, `OZContextRuleManager`, `executeAndSubmit` or `multiSignerExecuteAndSubmit` is not affected by this refusal.
- `executeAndSubmit`, `multiSignerExecuteAndSubmit` and the submitting methods of `OZSignerManager`, `OZPolicyManager` and `OZContextRuleManager` check the simulated authorization entry of the smart account before signing. They refuse an entry that nests or repeats a wallet-changing call, or whose root wallet-changing call differs from the submitted call, with error code 7003.
- Breaking: the submitting methods of the smart account and `fundWallet` refuse an authorization entry whose credential address is neither an account nor a contract address, with `ValidationException.InvalidInput` (code 7003). An entry of the smart account whose contract call targets such an address is refused too. The network accepts no other address type in these positions.
- Breaking: `createWallet` and `deployPendingCredential` called with `autoSubmit = false`, the default of `createWallet`, return the signed transaction, or the relayer payload for the shared default deployer or a `deployerSigner`, without connecting the kit to the new wallet. The kit keeps its previous connection and session. This affects code that submits the deployment itself and then calls `fundWallet` or `connectWallet()` without options, or waits for the `WalletConnected` event. Once the network confirms the transaction, that code must call `connectWallet(OZWalletOperations.ConnectWalletOptions(credentialId = credentialId))` with the new wallet's credential ID, which verifies the creation and prompts for the passkey. In 1.20.0, both methods connected the kit to the new wallet, emitted `WalletConnected`, and saved its session before they built the transaction.
- Breaking: `credentialManager.getForConnectedWallet()` called after `createWallet` or `deployPendingCredential` with `autoSubmit = false` returns the stored credentials of the wallet the kit stays connected to, if any. Code that reads the new wallet's credential this way must call `credentialManager.getCredential(credentialId)` instead. In 1.20.0, `getForConnectedWallet()` returned the new wallet's credential after these calls.
- Breaking: `createWallet` and `deployPendingCredential` with `autoSubmit = true`, the default of `deployPendingCredential`, connect the kit, emit `WalletConnected` and save the session once the network confirms the creation; a call that fails or is canceled before that keeps the previous connection and session. When the session save then throws `StorageException.WriteFailed`, the call still returns its result, with the error in the new field `sessionSaveError` of `CreateWalletResult` and `DeployPendingResult`. Code that catches a `StorageException` from these methods to detect a failed session save checks that field instead. In 1.20.0, both methods connected the kit, emitted the event and saved the session before they built the transaction, and a failed save threw with nothing sent.
- Breaking: before they connect, `createWallet` and `deployPendingCredential` check the transaction that the network confirmed under the hash the relayer returned or the signed transaction has. That transaction must be in a ledger of at least 1 and contain the wallet creation the call built, exactly once. Then the call stores the credential as approved, before it connects the kit or funds the wallet. Otherwise the credential stays `PENDING` with the hash in `deploymentTransactionHash`, and the call throws `TransactionException.SubmissionFailed` (code 5003). A relayer may report a fee bump by its own hash or by the hash of its inner transaction. This affects apps with their own relayer that reports a hash under which the network holds another transaction. In 1.20.0, a successful transaction under the returned hash counted as the confirmation.
- `connectWallet` connects to the wallet of a stored credential whose deployment failed when that wallet exists on chain. As for a pending credential, the connect requires wallet code whose hash is in `acceptedWasmHashes`, or matches `accountWasmHash` when that list is omitted, verifies the wallet's creation, and stores the credential as approved. An app that retries a failed deployment with `deployPendingCredential(autoSubmit = false)` and submits the transaction itself connects this way after the confirmation. A connect throws `WalletException.NotFound` when the wallet of a failed credential is not on chain. Its message suggests retrying the deployment or deleting the credential. In 1.20.0, these connects threw this exception for every failed credential.
- Breaking: a passkey prompt that the user dismisses throws `WebAuthnException.Cancelled` (4004) from `createWallet`, `connectWallet`, `authenticatePasskey`, `OZSignerManager.addNewPasskeySigner` and the passkey signing of `OZMultiSignerManager`. Code that caught `WebAuthnException.RegistrationFailed` or `WebAuthnException.AuthenticationFailed` from these methods for a dismissed prompt must catch `WebAuthnException.Cancelled`.
- Breaking: `CredentialDeploymentStatus` has the values `DEPLOYED`, for a credential whose wallet this device has verified, and `OCCUPIED`, for a credential whose address holds a wallet created outside the configured birth profile. `credentialManager.getPendingCredentials()` returns `OCCUPIED` credentials beside `PENDING` and `FAILED` ones. An exhaustive `when` over the status needs the two new branches. In 1.20.0, the status had the values `PENDING` and `FAILED` only.
- Breaking: `WalletException` has the subtypes `ProvenanceUnverified` (code 2006), `OwnershipUnverified` (2007) and `IndexerBehind` (2008), and `SmartAccountErrorCode` the matching values. `ProvenanceUnverified.reason` (`WalletProvenanceReason`) names why a wallet's creation could not be verified, and its `isPermanent` whether checking again can succeed. An exhaustive `when` over `WalletException` or `SmartAccountErrorCode` needs the new branches. In 1.20.0, these subtypes and codes did not exist.
- Breaking: `getSession()` of `InMemoryStorageAdapter`, `AndroidStorageAdapter`, `LocalStorageAdapter`, `IndexedDBStorageAdapter`, `UserDefaultsStorageAdapter` and `KeychainStorageAdapter` returns an expired session instead of removing it, so a session restore clears it and emits `SmartAccountEvent.SessionExpired` when the session's credential has an approved record or the record of a passkey added on this device. Code that calls `getSession()` itself must check `isExpired`. A custom `StorageAdapter` that returns null for an expired session keeps working, without the event. In 1.20.0, these adapters removed an expired session and returned null, so `SessionExpired` never fired with them.
- Breaking: `StoredCredential` has the fields `contextRuleId` and `birthWasmHash`, which hold this device's approval of a wallet together with the status. A custom `StorageAdapter` must store and return both fields and every status value unchanged; an adapter that drops them loses the approval. `StoredCredentialUpdate` has the new field `deploymentTransactionHash`, which the adapter's `update` must store too. After a downgrade to 1.20.0 or earlier, a credential with the status `DEPLOYED` or `OCCUPIED` cannot be read: those versions fail to decode it, and depending on the adapter a read throws or skips the credential.
- `OZSmartAccountConfig` checks `defaultPolicies` and `acceptedPolicySets` at construction and throws `ConfigurationException.InvalidConfig` naming the map for more than five policies or a key that is not a contract address. In 1.20.0, an invalid `defaultPolicies` failed only when `createWallet` or `deployPendingCredential` used it.
- `SmartAccountUtils.extractPublicKeyFromRegistration`, and so `createWallet` and the built-in WebAuthn providers, accept a public key as a raw uncompressed P-256 key or a P-256 SubjectPublicKeyInfo, and read a COSE key by its CBOR structure as an ES256 key on P-256. The first source given decides: a `publicKey` in another form throws `ValidationException.InvalidInput` without falling back to the attestation object. `saveCredential` and `createPendingCredential` check the key as `createWallet` does, the curve included. In 1.20.0, extraction took the last 65 bytes of a longer key and matched a COSE byte pattern anywhere in an attestation object, and the two writers checked only the key length.
- Passkey signatures are parsed as strict DER: each integer is non-negative and minimally encoded, and r and s lie between 1 and the curve order minus 1. A signature with a superfluous leading zero byte throws `ValidationException.InvalidInput`. In 1.20.0, leading zero bytes were stripped without a check.
- The built-in storage adapters throw `StorageException.ReadFailed` when stored data cannot be decoded: `AndroidStorageAdapter` for a credential or the session, `LocalStorageAdapter` for a credential in a list read and for the credential index, and `IndexedDBStorageAdapter` for a credential or the session. `clear()` of `LocalStorageAdapter`, `UserDefaultsStorageAdapter` and `KeychainStorageAdapter` removes the adapter's entries without decoding them, so it also clears unreadable data. In 1.20.0, these reads skipped such data or reported it as absent, `IndexedDBStorageAdapter` threw an untyped exception, and `clear()` failed on an unreadable credential index.
- `OZCredentialManager` stores and looks up credential IDs in unpadded base64url. An ID with `=` padding or in the standard base64 alphabet names the same credential, and a credential stored under its padded ID moves to the unpadded ID at its next write. A credential ID that is empty, carries padding that does not fill its last group of four characters, or is neither base64url nor base64 throws `ValidationException.InvalidInput`. In 1.20.0, the manager used the ID as given, so a padded and an unpadded spelling named two credentials.
- `credentialManager.saveCredential` throws `CredentialException.AlreadyExists` (code 3002) for a credential whose stored record has the status `DEPLOYED` with a `birthWasmHash`, so it keeps this device's approval of the wallet; it replaces other records as before.
- Breaking: `createWallet` and `deployPendingCredential` throw `ValidationException.InvalidInput` (code 7003) for `policies` that equal neither `defaultPolicies` nor an entry of `acceptedPolicySets`, before the passkey prompt or any request, because every device verifies a wallet's creation against these maps. They also throw it for a passkey whose credential ID makes the signer key data longer than 256 bytes, the contract's limit. An app that passes per-call policies lists them in `acceptedPolicySets` or installs per-user values after the creation. In 1.20.0, both methods installed any valid policy map.
- Breaking: `OZIndexerClient.lookupByCredentialId` checks the answer: schema 2, a boolean `complete`, an `indexed_through_ledger` of at least 1, the requested credential ID, a `count` equal to the number of contracts, and incomplete reasons from the schema's lists. Another answer throws `IndexerException.RequestFailed`. `CredentialLookupResponse` has the required `schema`, `complete` and `indexedThroughLedger` and the optional `incompleteReasons`; `IndexedContractSummary` has the optional creation facts of a candidate. The listed contracts are unverified candidates, since every wallet that holds the passkey as a signer is listed. Code that constructs `CredentialLookupResponse` must pass the new fields. In 1.20.0, the method decoded any answer of that shape.
- Breaking: every passkey connect of `connectWallet` verifies the wallet. A wallet this device has not approved must have a creation that fits the configured deployers, builds and policy sets, with the connecting passkey as its single constructor signer; the connect reads that creation by the stored transaction hash or the indexer's claim, from the RPC, then from Horizon (`horizonUrl`). The passkey's context rule must be unexpired and hold its signer exactly once, and without an approved record a fresh passkey assertion must pass the configured WebAuthn verifier. With `credentialId`, the call prompts for the passkey unless its record is approved or marks a passkey added on this device, and always with `fresh = true`. A `contractId` must be a derived address of the passkey or the contract its record names, and a malformed one throws `ValidationException.InvalidAddress`. A failed verification throws `WalletException.ProvenanceUnverified`, `OwnershipUnverified` or `IndexerBehind`. Code that connects with explicit IDs must expect the prompt and handle these exceptions. In 1.20.0, a connect with explicit IDs never prompted, `fresh` had no effect on it, an invalid `contractId` threw `WalletException.NotFound`, and every connect checked only that a contract with accepted code exists.
- Breaking: a session restore (`connectWallet` without `fresh`) reconnects without a prompt only when the session's credential has an approved record for the session's contract or the record of a passkey added on this device. Otherwise it keeps the session, makes no request and returns null, or prompts with `prompt = true`. A restore that ends with `ProvenanceUnverified`, `OwnershipUnverified`, `CodeNotAccepted` or `NotFound` clears the session and returns null, or prompts; a transport error is thrown and keeps the session. When clearing the session fails, a refused restore throws the storage error, as an expired session already did; an app that expects a refused restore to return null handles that error. In 1.20.0, a refused restore ignored the failed clear. In 1.20.0, a restore reconnected every session whose contract existed with accepted code.
- Breaking: `credentialManager.sync` checks a credential as a passkey connect does and keeps the record. For the record of a wallet's creating passkey, it returns true when the wallet's context rule 0 holds the passkey; an unapproved record's wallet creation must verify first. A creation whose WASM, constructor signer, policies or kind contradicts the configured birth profile or accepted builds marks the record `OCCUPIED`. For the record of an added passkey, it returns true when the stored context rule holds the passkey, which approves a passkey added on this device, and marks a failed addition `FAILED`. When the wallet's creation cannot be verified or a request fails, it throws and leaves the record unchanged. Code that read false as "not deployed yet" must handle these exceptions. In 1.20.0, `sync` returned true and deleted the record whenever a contract existed at the record's address, and returned false on every error.
- Breaking: `credentialManager.syncAll` reports each credential's outcome in `SyncResult.outcomes` (`CredentialSyncOutcome`), counts `occupied`, `signerAbsent` and `notApplicable` credentials beside `deployed`, `pending` and `failed`, and collects the error of each credential whose sync throws in `SyncResult.errors` while it syncs the others. `deployed` counts the credentials whose sync returned true. Code that reads the counts must read `errors` too, since a credential whose sync throws is counted in none of them. In 1.20.0, `syncAll` counted deleted, pending and failed credentials only and counted a failed sync as pending.
- Breaking: `credentialManager.deleteCredential` throws `CredentialException.Invalid` (code 3003) for a credential whose passkey controls its wallet or whose check throws, with the check's error as the cause. It deletes a credential whose check returns false or whose wallet's creation stays unverifiable, which `WalletProvenanceReason.isPermanent` marks. A credential that cannot be read throws `StorageException.ReadFailed` naming `clearAll()`. In 1.20.0, the method refused only when a contract existed at the record's address and deleted the credential after a failed check.
- Breaking: `OZSignerManager.addNewPasskeySigner` requires a connection made with a passkey, this device's approved record of that passkey for the connected wallet, and context rule `contextRuleId` on the wallet, and checks them before the registration prompt. It throws `WalletException.HeadlessConnection` (code 2004) on a `connectToContract` connection, also with `selectedSigners`, `WalletException.OwnershipUnverified` (code 2007) without the record, and `ValidationException.InvalidInput` for a missing rule. On a connection without passkey, add a passkey whose key you know with `addPasskey`. The registered public key is checked as `createWallet` checks it. The new record carries the rule ID and stays `PENDING` until the context rule holds the new signer, which approves it. The method reads the rule once the network reports the transaction, and a later `sync` or passkey connect reads it again. A transaction refused before it reached the network marks the record `FAILED`. When the outcome of a sent transaction is unknown, a confirmation timeout included, the record stays `PENDING` and the method returns a failed result that carries the transaction hash, when known, and the error. A send or poll request that fails after the transaction left the device throws its error, and the record stays `PENDING`. In 1.20.0, the method added passkeys on any connection and stored the record without rule ID.
- Breaking: `OZContextRuleManager.getAllContextRules` and `listContextRules` skip only the IDs without a rule (contract error #3000) and throw `TransactionException.SimulationFailed` for every other failed rule read. So do the automatic context rule resolution and the key lookup of a passkey without a stored credential, which read the rules this way. In 1.20.0, these methods skipped every failed read.
- `credentialManager.clearAll` also clears the stored session and ends the kit's connection, and emits `WalletDisconnected` when a wallet was connected. Each step runs when an earlier one fails, and the first failure is thrown afterwards. In 1.20.0, `clearAll` called only the adapter's `clear()`, so a custom adapter whose `clear()` keeps the session kept it, and the kit stayed connected.
- `createWallet`, `deployPendingCredential` and `connectWallet` keep the credential record. A confirmed creation and a verified connect store it as approved (`DEPLOYED` with `birthWasmHash`), so later connects on this device read no creation history. A verified connect with the wallet's creating passkey saves the full record with `isPrimary` set and keeps the app's metadata; it never replaces the approved record of another wallet, and then saves no session. `createWallet` writes its record with `isPrimary` set in one write. In 1.20.0, these methods deleted the record.
- `connectWallet` without a contract and without a record that names one looks for the wallet at the passkey's derived addresses, one for the configured deployer and one for each entry of `acceptedDeployers`. No contract there throws `WalletException.NotFound`, one is the target, and several give `ConnectWalletResult.Ambiguous` with those addresses. In 1.20.0, the indexer's list of every wallet that holds the passkey supplied the candidates.
- A `connectWallet` call with a prompt or explicit IDs that ends with `ProvenanceUnverified`, `OwnershipUnverified` or `CodeNotAccepted` ends the kit's connection to that contract and removes its stored session; a connection to another contract stays. In 1.20.0, only `CodeNotAccepted` did so.
- `listContextRules`, the automatic context rule resolution and the rule check of `connectWallet` decode a context rule strictly: `signers`, `policies` and `valid_until` are required, and a key that is not a field of the rule or appears twice throws `ValidationException.InvalidInput`. `signer_ids` and `policy_ids` read as empty when the account build lacks them. In 1.20.0, missing `signers` and `policies` read as empty, a missing `valid_until` as unlimited, and other keys were skipped.
- `connectWallet` and `authenticatePasskey` throw `StorageException.ReadFailed` when they cannot read the stored session or a stored credential. An empty `publicKey` in the result of `authenticatePasskey` means that no credential is stored. In 1.20.0, these methods treated a failed read as no session or no credential.
- After the update every stored session stays stored but no longer reconnects without a prompt, and each device's first passkey connect to a wallet reads the indexer and the wallet's creation transaction, because 1.20.0 stored no creation hash and deleted the credential record after creation and connect. Records stored by 1.20.0 read as unapproved.
- The update can refuse passkey connects that worked with 1.20.0, as the following entries describe; such a wallet connects through `connectToContract` with its address.
- A passkey connect refuses a wallet whose current code is outside `acceptedWasmHashes`, whose creation installed a build outside `acceptedBirthWasmHashes`, or whose creation carried a policy map the app does not list as `defaultPolicies` or in `acceptedPolicySets`. Wallets created with the builds `1b5f4534...` and `203e2970...` need those hashes in `acceptedBirthWasmHashes`, and in `acceptedWasmHashes` while they run that code.
- A passkey connect refuses a wallet created by a deployer that the app no longer configures and does not list in `acceptedDeployers`.
- A passkey added with 1.20.0 usually has no record on a device, because 1.20.0 deleted it on connect and sync, so its connect throws `WalletException.NotFound`; a remaining record without context rule ID is refused. The passkey connects after `confirmPasskeySigner` on each device. A user whose only passkey of the wallet is such a passkey cannot confirm it and connects only through `connectToContract` with the address the app kept.
- A passkey connect throws `WalletException.OwnershipUnverified` for a wallet whose context rule 0 no longer holds its creating passkey or has expired. The silent restore keeps the session and with it the wallet's address; a passkey connect refused for the wallet removes the session, and the exception carries the address as `contractId`. The results of `lookupByCredentialId` are unverified candidates, not a source for that address.
- A passkey connect refuses a wallet created outside the birth profile: with several constructor signers, another signer type or verifier, or a creation inside a contract call.
- On a network without an indexer, a passkey connect refuses every wallet that this device has not approved, since no creation hash is known (`WalletProvenanceReason.CREATION_HASH_UNKNOWN`).
- A passkey used on two networks with one storage keeps one record, which names the wallet of the network it last connected on; a connect on the other network without a `contractId` does not find that network's wallet. Use a passkey per network.
- Operations that need a connected wallet throw `WalletException.NotConnected` with the message "No wallet connected. Call connectWallet() first." In 1.20.0, the message read "No wallet connected. Call createWallet() or connectWallet() first."
- When `connectWallet` saves a session, it saves it before it connects the kit and emits `SmartAccountEvent.WalletConnected`. When the session write fails, the call throws the storage error, and the kit keeps its previous connection and emits no `WalletConnected`. In 1.20.0, the kit was already connected and had emitted `WalletConnected` when the write failed.
- `contractCall`, `adminContractCall`, `executeAndSubmit`, `multiSignerContractCall`, `multiSignerAdminContractCall` and `multiSignerExecuteAndSubmit` throw `ValidationException.InvalidInput` (code 7003) before any request when `targetFn` is longer than 32 UTF-8 bytes, the size limit of a contract symbol. In 1.20.0, `contractCall`, `executeAndSubmit` and their multi-signer forms threw `IllegalArgumentException` when the SDK encoded the call.
- `PolicyInstallParams.SpendingLimit.toScVal()`, and with it `OZPolicyManager.addSpendingLimit` and `addPolicy` with these parameters, throw `ValidationException.InvalidInput` (code 7003) for a spending limit above the i128 maximum of 2^127 - 1 base units. In 1.20.0, they threw `IllegalArgumentException`.
- `OZExternalSignerManager.signEd25519AuthDigest`, the funding transfer of `fundWallet` and the deployer's signature of a transaction envelope throw `TransactionException.SigningFailed` (code 5002) with the original exception as cause when an in-memory key fails to sign; a `CancellationException` passes through unchanged. In 1.20.0, the exception of the key reached the caller as thrown.

### Fixed
- Smart account reads (token decimals, context rules) and relayer submissions that send `func` and `auth` run without the deployer account. They work where it does not exist, for example the shared default deployer on mainnet. A transaction sent through the RPC or as a signed envelope still needs a funded own `deployerKeypair`. In 1.20.0, each of these calls fetched the deployer account first and threw `AccountNotFoundException` when it was missing.
- A transaction sent through the RPC or as a signed envelope with a `deployerKeypair` whose account does not exist throws `TransactionException.SubmissionFailed` (code 5003) after signing, with "Transaction submission failed: The transaction's source account G... must exist on-chain", followed by the remedy, and the `AccountNotFoundException` as cause. In 1.20.0, the call threw the `AccountNotFoundException` before the passkey prompt.
- Smart account methods that sign with the connected passkey alone throw `ValidationException.InvalidInput` (code 7003) with "The authorization entry is not for the connected smart account" when the simulation returns an authorization entry for another address. These are `transfer`, `contractCall`, `adminContractCall`, `executeAndSubmit`, `submit` and the submitting methods of `OZSignerManager`, `OZPolicyManager` and `OZContextRuleManager` without selected signers. They throw before the passkey signs and before the SDK submits the transaction. In 1.20.0, these methods signed only the smart account's entry and left the other entry unsigned.
- Smart account error messages show `a secret seed (S...)` in place of a secret seed that was passed where an address, an account id, a contract id or a verifier address is expected. A value that starts with S or s and is no valid seed, such as a mistyped seed, is replaced as well. Every other value appears in the message as before.
- `connectWallet` keeps the stored session when the RPC server answers the wallet lookup with a response that cannot be parsed, for example the error page of a gateway. It throws the `IllegalArgumentException` of `SorobanServer` ("Failed to parse response …"), and so does `connectToContract`; the app can retry later. In 1.20.0, both methods threw `WalletException.NotFound` for such a response, and a session restore deleted the stored session. `NotFound` remains for a missing contract instance.
- The message for an invalid contract address names the kind of key that was passed, such as an account (G...), and no longer repeats a secret seed passed by mistake. This holds for the methods that take a wallet, token, target, or policy contract address; they throw the same exception types as in 1.20.0.
- Automatic context rule resolution prefers a rule for the invoked contract or the deployed code over a Default rule that matches equally in its first or second tier. The specific rule's policies, such as a spending limit, then apply. In 1.20.0, a match of both passed the choice to the next tier, which selected another rule or threw.
- Automatic context rule resolution leaves out a context rule whose `validUntil` lies before the latest ledger, so a signature does not name a rule that has already expired. `listContextRules` returns expired rules as before. When every rule for a context is left out this way, the error names their IDs.
- Signing for a smart account throws `TransactionException.SigningFailed` when the decoder rejects the instance entry the RPC returns for the smart account because of invalid UTF-8. Before this change, the decoder's `CharacterCodingException` reached the caller.
- A smart account submission carries the authorization list the SDK checked and signed, and the simulation before submission no longer changes it. Before this change, when the first simulation returned no authorization entries and the simulation before submission returned some, the SDK sent those to the RPC unchecked and unsigned.
- `createWallet` and `deployPendingCredential` throw `TransactionException.SubmissionFailed` at once when the relayer returns no transaction hash or an empty one for the submission, and mark the credential failed when no contract exists at its address. In 1.20.0, a missing hash left the deployment status of the credential unchanged. An empty hash was polled until the call threw `TransactionException.Timeout`.
- When `createWallet` or `deployPendingCredential` submits the wallet creation to the RPC directly, it polls for the result only after the send status `PENDING` or `DUPLICATE`. For the status `TRY_AGAIN_LATER` or `ERROR`, the call throws `TransactionException.SubmissionFailed` at once and marks the credential failed when no contract exists at its address. The exception message names the status and, when the RPC returns it, the result XDR. In 1.20.0, a `TRY_AGAIN_LATER` reply and an `ERROR` reply without result XDR were polled until the call threw `TransactionException.Timeout`.
- `deployPendingCredential` throws `CredentialException.Invalid` (code 3003) before it builds the transaction unless the credential is an unapproved record without context rule ID whose `contractId` is empty or the address the kit derives, and for a stored public key that is not a valid uncompressed P-256 key. A record of an added passkey would create a second wallet. The kit derives the address from the credential ID, the configured deployer, and the network passphrase, so a stored `contractId` differs from it when `deployerKeypair` changed after `createWallet`. In that case, configure the earlier deployer again, or delete the credential and create a new wallet. In 1.20.0, the call connected the kit to the stored address and, with `autoSubmit = true`, deployed the wallet at the derived one.
- A smart account call stops when the app cancels the coroutine that runs it. The suspend functions of `OZSmartAccountKit`, `OZSmartAccountConfig`, the kit's operations and managers, `OZIndexerClient` and `OZRelayerClient` throw `CancellationException` in place of a result. They check for cancellation before a passkey prompt, before they connect the kit, before they write or remove the session, and before they mark or delete a stored credential. A transaction that was already submitted stays submitted. In 1.20.0 a canceled call could continue with these steps or return its result. `OZExternalSignerManager.remove`, `removeAll` and `removeEd25519` clear the registered signing secrets before they throw, so a cleanup in a canceled coroutine still removes them.
- `fundWallet`, and `createWallet` and `deployPendingCredential` with `autoFund = true`, send the funding transfer through the RPC also with a configured relayer, and the temporary account that Friendbot funds pays the fee. A relayer that sponsors only calls from smart account wallets refuses this transfer. `forceMethod = SubmissionMethod.RELAYER` still sends it through the relayer. In 1.20.0, funding went through a configured relayer, and such a relayer refused it, for example with "Token transfer source must be a contract".
- `fundWallet`, and `createWallet` and `deployPendingCredential` with `autoFund = true`, keep the estimated fee of the funding transfer in the temporary account, in addition to 5 XLM, so the transfer can pay its fee also while testnet fees are high. The wallet receives the rest, which is the returned `amount`. In 1.20.0, the wallet received the whole balance less 5 XLM, and the transfer failed when those 5 XLM did not cover its fee and no relayer paid it.
- `fundWallet` throws `TransactionException.SubmissionFailed` (code 5003) with "Transaction submission failed: fundWallet only works on testnet" before any request when the kit's network is not testnet, futurenet included. `createWallet` and `deployPendingCredential` with `autoFund = true` return the created wallet with this error in `fundResult`. In 1.20.0, the call funded a temporary account through the testnet Friendbot on every network. It then threw `TransactionException.Timeout` after waiting 45 seconds for that account, which never appears on another network.
- When `connectWallet()` returns null for a stored session that has expired or lacks this device's approval, the kit ends a connection made with that session and emits `SmartAccountEvent.WalletDisconnected`. The connection can stay when it or the stored session changed while the restore ran. An already disconnected kit returns null without `WalletDisconnected`. A restore refused with `ProvenanceUnverified`, `OwnershipUnverified`, `CodeNotAccepted` or `NotFound` ends the connection under the same condition. In 1.20.0, a restore of an expired session left the kit connected.
- `InMemoryStorageAdapter`, the default storage, copies a credential record with its `publicKey` and `transports` on `save`, on `update` and on every read. A change an app makes to a record it passed or received leaves the stored record unchanged. In 1.20.0, the adapter stored and returned the app's objects.
- `OZBuilders.createCreateContractContextType(wasmHashHex)` throws `ValidationException.InvalidInput` for a 64-character hash with a character outside 0-9, a-f and A-F. In 1.20.0, it threw `IllegalArgumentException`.
- `OZIndexerClient`, `OZRelayerClient` and `OZSmartAccountConfig` with a custom `horizonUrl` throw `ConfigurationException.InvalidConfig` with "<Service> URL must include a host: <url>" when the URL has no host, such as `https://`, or cannot be parsed. In 1.20.0, such an indexer or relayer URL passed and the first request failed.
- `AppleWebAuthnProvider` dismisses the passkey sheet when its `timeout` expires or the app cancels the coroutine that waits for the passkey, on iOS 16 and macOS 13 or later. On older systems, the sheet stays open and later results are ignored. On timeout, `register` throws `WebAuthnException.RegistrationFailed` and `authenticate` throws `WebAuthnException.AuthenticationFailed`. A cancellation of the caller, including the caller's own `withTimeout`, propagates as `CancellationException`.
- `SmartAccountEventEmitter` drops an error that the handler set with `setErrorHandler` throws for a failing listener. The later listeners still run, and the kit call that emitted the event continues. In 1.20.0, the handler's error stopped the later listeners and reached that kit call.
- `OZExternalSignerManager.signEd25519AuthDigest` throws `ValidationException.InvalidInput` (code 7003) for an `authDigest` that is not 32 bytes, before it calls the adapter, and `TransactionException.SigningFailed` (code 5002) when the Ed25519 adapter returns a signature that is not 64 bytes. An exception from an adapter call on the signing path of `OZExternalSignerManager` (`canSignFor`, `signAuthDigest` or `signAuthEntry`) becomes `TransactionException.SigningFailed` with the original exception as cause; a `CancellationException` passes through unchanged. The multi-signer methods throw it before the simulation when the adapter of a selected Ed25519 or wallet signer fails in `canSignFor`. In 1.20.0, the method passed on a digest or signature of any size, an exception from `canSignFor` reached the caller as thrown, the multi-signer methods reported a failing wallet `canSignFor` as `ValidationException.InvalidInput` (code 7003) "No signer available", and a cancellation of the adapter became `SigningFailed`.
- Smart account methods that sign with the connected passkey alone throw `WebAuthnException.AuthenticationFailed` (code 4002) with the provider's exception as cause when the WebAuthn provider throws an exception that is neither a `WebAuthnException` nor a cancellation, as the multi-signer and wallet methods do. These are `transfer`, `contractCall`, `adminContractCall`, `executeAndSubmit`, `submit` and the submitting methods of `OZSignerManager`, `OZPolicyManager` and `OZContextRuleManager` without selected signers. In 1.20.0, these methods passed the provider's exception on as thrown.
- A `CancellationException` that the WebAuthn provider throws passes through unchanged from `connectWallet`, `authenticatePasskey`, `OZSignerManager.confirmPasskeySigner` and the passkey signing of `OZMultiSignerManager`. In 1.20.0, `connectWallet`, `authenticatePasskey` and passkey signing in `OZMultiSignerManager` turned provider cancellation into `WebAuthnException.AuthenticationFailed`.
- A smart account transaction that the RPC refuses with `ERROR` or `TRY_AGAIN_LATER` and no hash returns the hash of the transaction the SDK sent in `TransactionResult.hash`. In 1.20.0, `hash` was an empty string.
- Automatic context rule resolution matches a contract deployment from an executable reference whose tag is not valid UTF-8 to no `CreateContractExternalRef` rule, only to a Default rule. Without a Default rule, the error names the context `CreateContractExternalRef:<owner>:invalid UTF-8 tag <tag bytes in lowercase hex>`. In 1.20.0, malformed UTF-8 sequences were replaced with U+FFFD, so such a deployment matched the rule whose tag spells that text. The contract refuses that rule, because it compares the tag bytes.
- `SmartAccountBuilders.signerMatchesCredentialId` compares the bytes that the credential ID encodes: an ID in base64url or standard base64, padded or unpadded, matches the signer with these credential ID bytes. It returns false for an empty ID, for padding that does not fill the last group of four characters and for any other character. In 1.20.0, the method compared the text with the signer's unpadded base64url ID, so a padded or standard base64 spelling matched no signer.
- `OZIndexerClient.lookupByCredentialId` accepts a credential ID in base64url or standard base64, padded or unpadded. It throws `ValidationException.InvalidInput` before any request for an empty ID, for padding that does not fill the last group of four characters, such as `AA=`, and for any other character. The message shows `a secret seed (S...)` in place of a secret seed. In 1.20.0, an empty ID sent a request to `/api/lookup/`, `AA=` was read as `AA==`, a standard base64 ID threw, and the message repeated the ID as given. `OZWalletOperations.authenticatePasskey` reads its `credentialIds` the same way and throws `ValidationException.InvalidInput` before the passkey prompt. In 1.20.0, it threw `IllegalArgumentException` for a standard base64 ID, read `AA=` as `AA==`, and prompted with an empty ID.
- `SmartAccountUtils.extractPublicKeyFromRegistration` called with only an `attestationObject` throws `ValidationException.InvalidInput` when a map key before `authData` is not valid UTF-8. For such an attestation object, the registration of `AppleWebAuthnProvider` throws `WebAuthnException.RegistrationFailed`. `JsWebAuthnProvider` reads the key from the browser's `getPublicKey()` and returns `deviceType` and `backedUp` as null; in a browser without that method it throws `WebAuthnException.RegistrationFailed`. In 1.20.0, these calls accepted such an attestation object.
- The message of `CredentialException.NotFound` shows `a secret seed (S...)` in place of a secret seed passed as the credential ID. A credential ID whose trimmed text starts with S or s and is no valid seed is replaced as well. Every other ID appears in the message as before. In 1.20.0, the message repeated every ID as given.
- A listener registered with `SmartAccountEventEmitter.once` runs for one event only, and not at all when the function that `once` returns is called before an event reaches the listener. In 1.20.0, two events of its type emitted at the same time, for example by two kit calls running in parallel or from within an earlier listener, could each run it.
- `LocalStorageAdapter` throws `StorageException.ReadFailed` when localStorage fails a read and `StorageException.WriteFailed` when it fails a removal or the write of the credential index, with the error of localStorage as cause. This holds for `get`, `getAll`, `getByContract`, `update`, `getSession`, `delete`, `clear` and `clearSession`. In 1.20.0, failures in these reads, explicit removals and deletion's index write could escape as the original browser exception.

## [1.20.0] - 2026-12-11

### Added
- `AccountDataResponse.sponsor` names the sponsor of a sponsored data entry.
- `OperationResponse.sponsor` names the sponsor when Horizon identifies sponsorship created by the operation. `RevokeSponsorshipOperationResponse.trustlineLiquidityPoolId` holds the pool id when the revoked trustline holds liquidity pool shares.
- `Predicate.absBeforeEpoch` holds an absolute-time deadline in Unix seconds next to `absBefore`, also in nested predicates.
- A security policy (`SECURITY.md`) tells developers how to report a vulnerability: through GitHub's private vulnerability reporting.

### Changed
- Breaking: the members listed under this entry, which Horizon always sends, are non-nullable; Kotlin code compiles unchanged and may warn on null checks it no longer needs. Swift code must drop its unwrapping of these members (`if let`, `guard let`, `?.`, `!`) and boxed accessors such as `.int32Value`, because numbers and Booleans arrive as `Int32`, `Int64` or `Bool`. Code that constructs these classes, for example in a test, must pass these members and `AccountResponse.data`, `ClaimableBalanceResponse.claimants` and `LiquidityPoolResponse.reserves`, which lose the empty default they had in 1.19.0.
  - `AccountResponse.numSponsoring` and `numSponsored`
  - the counts and amounts of `AssetResponse`
  - `ClaimableBalanceResponse.sponsor`, `lastModifiedLedger`, `flags`, `Flags.clawbackEnabled`, `Links.transactions` and `Links.operations`
  - `LedgerResponse.successfulTransactionCount`, `operationCount`, `maxTxSetSize`, `protocolVersion` and `headerXdr`
  - `LiquidityPoolResponse.feeBp`, `totalTrustlines`, `lastModifiedLedger`, `Links.operations` and `Links.transactions`
  - `OfferResponse.lastModifiedLedger`
  - `Page.embedded` and its `next` and `prev` links
  - `RootResponse.ingestLatestLedger` and its links except `friendbot`
  - `TradeResponse.baseIsSeller` and `price`
  - `TransactionResponse.envelopeXdr`, `resultXdr`, `feeMetaXdr` and `Preconditions.TimeBounds.minTime`
  - `EffectResponse.account` and `TrustlineAuthorizationResponse.assetCode`
  - `assetCode` and `assetIssuer` of `TrustlineFlagsUpdatedEffectResponse`, `AllowTrustOperationResponse`, `ClawbackOperationResponse` and `SetTrustLineFlagsOperationResponse`
  - `AllowTrustOperationResponse.authorize` and `authorizeToMaintainLiabilities`
  - `InvokeHostFunctionOperationResponse.address` and `salt`
  - `ManageDataOperationResponse.value`
- Breaking: `CreatePassiveSellOfferOperationResponse.offerId` is removed, because Horizon sends no offer id for this operation, and passive sell offer operations decode. In 1.19.0, loading a response that contained one threw `ConnectionErrorException`; code that reads `offerId` must stop reading it.
- Breaking: `TransactionResponse.Preconditions.LedgerBounds.maxLedger` is `Long?`, null for ledger bounds without a maximum. In 1.19.0 it was `Long`, and loading such a transaction threw `ConnectionErrorException`; code that reads it must handle null.
- Breaking: `AssetAmount.asset` is `String?`, null when Horizon cannot determine a reserve asset of a failed liquidity pool deposit or withdrawal. In 1.19.0 it was `String`, and loading such an operation threw `ConnectionErrorException`; code that reads it must handle null.
- Breaking: `EndSponsoringFutureReservesOperationResponse.beginSponsor` is `String?`, null when the transaction failed and Horizon cannot resolve the sponsor. In 1.19.0 it was `String`, and loading such an operation threw `ConnectionErrorException`; code that reads it must handle null.
- Breaking: `ClaimableBalanceClaimantCreatedEffectResponse.predicate` is a `Predicate`, where 1.19.0 declared `String?` and loading these effects threw `ConnectionErrorException`. Code that used it as a string must read the claim conditions from the members of `Predicate`, such as `absBefore`, `relBefore`, `and`, `or` and `not`.
- Breaking: `TradeAggregationResponse.tradeCount` is a `Long` (`Int64` in Swift), where 1.19.0 declared `Int` and threw `ConnectionErrorException` for a count above 2,147,483,647. Code that stores it in an `Int` must use `Long`.
- Breaking: `HorizonServer.submitTransactionAsync()` returns the decoded response with `txStatus` `TRY_AGAIN_LATER` when Horizon answers HTTP 503 with that status; other 503 answers still throw `BadResponseException`. In 1.19.0 every 503 threw `BadResponseException`. Code that retries in a `catch` for `BadResponseException` with code 503 must check `txStatus` for `TRY_AGAIN_LATER` instead and submit again later.
- Breaking: an HTTP 504 from Horizon throws `RequestTimeoutException`, where 1.19.0 threw `BadResponseException`; code that catches `NetworkException` needs no change. Code that catches `BadResponseException` to handle a 504 must catch `RequestTimeoutException`, and check a submitted transaction by hash before resubmitting it, because it can still succeed.
- The documentation and agent skill 1.10.0 show the Horizon response members with their 1.20.0 types and name the exceptions for HTTP 503, HTTP 504, and client-side timeouts. The usage examples set a base fee and fee-bump only a transaction whose outcome is still unknown. The skill's API reference lists the public API of 1.20.0.

## [1.19.0] - 2026-11-26

Migration guide: [docs/migration/1.19.0.md](docs/migration/1.19.0.md)

### Added
- `SACClient` opens a Stellar Asset Contract from an `Asset` or a contract id without an RPC request. It has typed `balance`, `transfer`, `transferAndSubmit`, `decimals`, `name` and `symbol`, `toBaseUnits()` for decimal amounts, and a read-only mode without a keypair.
- `SACSpec` embeds the Stellar Asset Contract spec at upstream commit 4f08d14.
- `InvokeHostFunctionOperation.createStellarAssetContract` builds the operation that deploys the Stellar Asset Contract of an `Asset`.

### Changed
- `ContractClient.forContract` opens Stellar Asset Contracts with the embedded spec.
- Breaking: `SCStringXdr` and `SCSymbolXdr` are classes that store the bytes the XDR carries, not value classes over a `String`. `SCStringXdr("text")` and `value` stay. `value` throws `CharacterCodingException` for bytes that are not valid UTF-8. The `ByteArray` constructor and `bytes` give the exact bytes. Equality, hashing and `toString` use the bytes. Code compiled against an earlier version must be recompiled, because the JVM signatures of functions that take or return these types change.
- Breaking: `MemoXdr.Text` stores the bytes of the memo text. `MemoXdr.Text("text")` and `value` stay, and `value` throws `CharacterCodingException` for bytes that are not valid UTF-8. `MemoXdr.Text(bytes)` and `bytes` are added. The class has no `copy` or `component1`.
- The SEP-51 compatibility matrix targets SEP-51 2.1.0.
- The usage examples and the agent skill describe `SACClient` and the deployment of a Stellar Asset Contract, and the SEP-51 page describes strings whose bytes are not valid UTF-8.

### Fixed
- Smart account Android demo: Gradle resolves the kethereum, java-multibase, and Scarlet packages from JitPack, so the demo builds. Before this change, the build listed the JetBrains Compose development repository ahead of JitPack. Its host no longer resolves in DNS, so those lookups failed. Build configuration only: the published artifacts do not change.
- `ExtendFootprintTTLOperation` accepts `extendTo = 0`, so `AbstractTransaction.fromEnvelopeXdr` parses applied transactions that use it, such as testnet transaction 21f5b9f42f5166038d3fb0d1bda5d13cc8b1fc1cdffaedb0bd76680c44180dec (#176).
- Binary XDR decoding and encoding throw `IllegalArgumentException` for an array, string or variable-length opaque value longer than the maximum its XDR definition declares, such as a 29-byte memo text or 101 operations.
- Binary XDR decoding throws `IllegalArgumentException` when the padding after a string or opaque value is missing or not zero.
- `CreateClaimableBalanceOperation` throws `IllegalArgumentException` for more than 10 claimants.
- `toXdrJson()` and `toXdrJsonElement()` throw `IllegalArgumentException` for a value nested deeper than the 128 levels XDR-JSON reading accepts. Before this change, they wrote such values as JSON that `fromXdrJson()` refused, or overflowed the stack.
- `toXdrJson()` and `toXdrJsonElement()` throw `IllegalArgumentException` for a fixed-length opaque value written as hexadecimal, or an asset code, whose length differs from its XDR definition, such as a 31-byte `HashXdr` or a 5-byte `AssetCode4Xdr`, as binary encoding does. Before this change, they wrote such a value as JSON that `fromXdrJson()` refused or read back as another value.
- Reading a transaction from XDR and writing it back keeps a `PRECOND_V2` precondition as V2, also for the inner transaction of a fee bump, and two `TransactionPreconditions` are equal only when they encode to the same type. Before this change, a V2 whose fields other than the time bounds had their default values was written back as `PRECOND_TIME` or `PRECOND_NONE`, so the transaction had a different hash.
- Reading a transaction from XDR keeps a muxed (`M...`) source account, so `Transaction.sourceAccount` holds the `M...` address and the transaction keeps its hash. Before this change, the source lost its muxed id and became the `G...` account, so the transaction had a different hash and its signatures did not match.
- `ManageDataOperation` accepts a data name of spaces only, such as `" "`, so `AbstractTransaction.fromEnvelopeXdr` parses applied transactions that use it, such as testnet transaction b6ffe005434126d1afec562da2e7b0d78bd2e06a6c86b786ce7e4da1fb1b51a0.
- `ClaimPredicate.Not` accepts a nested `Not`, so `AbstractTransaction.fromEnvelopeXdr` parses applied transactions that use it, such as testnet transaction c2123aaec96c3b0215f8b9b770ab9b16164339affa2ee4ea2d7ba5fcf128ff67.
- Parsing contract byte code reads the spec, environment meta and meta sections by their wasm section bounds. `SorobanContractParser.parseContractByteCode` throws `SorobanContractParserException` with the byte offset for an entry that does not decode, an unknown entry kind or a malformed section. Entries from every `contractmetav0` section are read, in module order. Before this change, parsing stopped at the first entry it could not decode and returned the entries before it without an error.
- `ContractClient.deploy`, `deployFromWasmId` and `deployFromExternalRef` with `loadSpec = true` fail before the deployment is submitted when the uploaded code cannot be parsed, with the parser's `SorobanContractParserException`, and when it holds no spec entries, with an `IllegalStateException` that names the wasm id. This applies when the RPC returns the code entry before the deployment. Without the entry, `deploy` with constructor arguments still fails before the deployment, and every other call deploys the contract and fails when it loads the spec by the contract id. Before this change, the contract was deployed and the call then threw, except for `deploy` with constructor arguments, which already failed before the deployment.
- `SorobanContractInfo.supportedSeps` of a contract with more than one `sep` meta entry holds the SEPs of all of them, and `metaEntries["sep"]` their values joined with a comma, as SEP-47 defines. Before this change, only the last `sep` entry of the first `contractmetav0` section counted.
- Reading a transaction from XDR keeps time bounds and a `minSequenceAge` up to 2^64-1 and ledger bounds and a `minSequenceLedgerGap` up to 2^32-1. `TimeBounds`, `LedgerBounds` and `TransactionPreconditions` store the exact unsigned values, and `ofUnsigned` creates them. `minTimeExact`, `maxTimeExact`, `minLedgerExact`, `maxLedgerExact`, `minSequenceAgeExact` and `minSequenceLedgerGapExact` return them. The `Long` and `Int` getters throw for a value above their range. Before this change, a transaction with such a value threw on read, for example one with a `max_time` of 2^64-1.
- `ManageSellOfferOperation` and `ManageBuyOfferOperation` accept a negative offer id and `TransactionPreconditions` accepts a negative `minSequenceNumber`, as their XDR `int64` types allow, so `AbstractTransaction.fromEnvelopeXdr` reads transactions that carry them. Before this change, both threw.
- Reading a `RevokeSponsorship` of a pool-share trustline from XDR works, and `Sponsorship.TrustLine.forLiquidityPool` builds one: `Sponsorship.TrustLine` holds the pool id in `liquidityPoolId`, in lowercase, and its `asset` throws for a pool share, as `ChangeTrustOperation.asset` does. Before this change, reading it threw `UnsupportedOperationException`.
- `SignerKey.Ed25519SignedPayload` accepts an empty payload, so reading a `RevokeSponsorship` of such a signer from XDR works; `encodeSignerKey` throws for it, and a `SetOptionsOperation` signer and an extra signer still require 1 to 64 bytes. Before this change, reading it threw.
- Reading a `SetOptionsOperation` from XDR keeps a signer weight above 255, which the network accepted before protocol 10: `signerWeightExact` returns it, and `signerWeight` throws above the `Int` range; building still requires 0 to 255. Before this change, such a weight threw on read.
- Memo text, `SCVal` string and symbol values and contract function names keep the bytes the XDR carries in binary XDR and XDR-JSON. This holds also for bytes that are not valid UTF-8 and for leading byte order marks. `AbstractTransaction.fromEnvelopeXdr` and `FeeBumpTransaction.fromEnvelopeXdrBase64` write such a transaction back byte for byte with its network hash. `Auth.authorizeEntry` signs the payload of the exact bytes, and `MemoText(bytes)` writes its bytes. `MemoText(bytes)` keeps a copy of the bytes, and `MemoText.bytes` returns a copy. Before this change, such bytes were read as replacement characters, so the transaction was written back with other bytes and another hash. A memo text threw on read when its replacement characters made it longer than 28 bytes.
- Every other XDR string, such as a spec doc or a contract meta value, is read as strict UTF-8 with every leading byte order mark kept. For bytes that are not valid UTF-8, binary decoding throws `CharacterCodingException`, `fromXdrJson` throws `IllegalArgumentException`, and `SorobanContractParser.parseContractByteCode` names the byte offset of the entry. Before this change, such bytes were read as replacement characters.
- `SCValXdr.toNative()` returns a string or symbol whose bytes are not valid UTF-8 as the `SCValXdr` itself, and a map with such a key converts to the `SCValXdr` itself. `ContractSpec.scValToNative` throws `ContractSpecException` for such a string or symbol value, and `ContractClient.getMethodNames` leaves out a function whose name is not valid UTF-8. `compareScValHostOrder` and `Scv.toMap` order strings and symbols by their bytes. Before this change, such bytes were converted and ordered as replacement characters, so two keys could get the same text.
- `WebAuthForContracts.validateChallenge` compares the function name of an entry by its bytes. It throws `Sep45InvalidFunctionNameException` for a name that is not valid UTF-8 and `Sep45InvalidArgsException` for an argument value that is not, and it ignores an argument key that is not. `WebAuth.validateChallenge` throws `InvalidMemoTypeException` for a challenge with a text memo that is not valid UTF-8. Before this change, the names and values were compared as replacement characters, and a memo text that replacement characters made longer than 28 bytes failed with `GenericChallengeValidationException`.
- Creating a passkey with `AndroidWebAuthnProvider.register` no longer throws `NoSuchMethodError` in an app that resolves androidx.credentials 1.6.0. Passkey registration and sign-in build their Credential Manager requests through public constructors that exist in androidx.credentials 1.3.0, 1.5.0, and 1.6.0. Before this change, `register` called a Kotlin default-argument constructor that androidx.credentials 1.6.0 and 1.7.0-alpha03 do not have.
- Reading binary XDR throws `IllegalArgumentException` for a boolean or presence flag that is not 0 or 1, and input with booleans and flags of 0 or 1 decodes as before. Before this change, `XdrReader.readBoolean()` returned true for every value other than 0, so encoding a value other than 0 or 1 again wrote 1 and the encoded bytes differed from the input.

### Security
- JVM and Android: Bouncy Castle bcprov-jdk18on moves from 1.78.1 to 1.85.2, which fixes GHSA-9pwp-9qqc-pr26, GHSA-qp49-qgx5-5m26, GHSA-574f-3g2m-x479, GHSA-p93r-85wp-75v3, and GHSA-c3fc-8qff-9hwx. The SDK's own calls do not reach the affected code. Apps that resolve Bouncy Castle through the SDK get the fixed version.
- API documentation build and smart account demo: Dokka 2.3.0 resolves Jackson 2.22.2 and jsoup 1.23.2, which fixes GHSA-3pjw-73gf-8qr5, GHSA-72hv-8253-57qq, GHSA-pmhh-3w7g-xqp8, and GHSA-65r4-943x-97jj. The demo's coordination server and reference agent use Ktor 3.6.1, which resolves httpcore5 and httpcore5-h2 5.4.3 and httpclient5 5.6.4. That fixes GHSA-hf6x-8p5f-cgmf, GHSA-v3jc-474w-2wm6, and GHSA-hjcp-jmpx-g3qm. Build tooling and demo code only: the SDK stays on Ktor 3.3.3, and its published artifacts do not contain these libraries.

## [1.18.0] - 2026-11-16

Migration guide: [docs/migration/1.18.0.md](docs/migration/1.18.0.md)

### Added
- Smart accounts on OpenZeppelin stellar-accounts 0.8. Before it asks the first signer of an operation, the kit reads the WASM hash the wallet runs, with one `getLedgerEntries` request that also sets the signature expiration in place of `getLatestLedger`. It signs the 0.8 digest, `sha256` of the `AuthDigestPreimage` XDR that binds the account address, for the 0.8.0 build `c514d35e...` and for every hash that `OZSmartAccountConfig.authDigestSchemes` maps to `AuthDigestScheme.PREIMAGE_V1`; the map can also map `c514d35e...` to `AuthDigestScheme.LEGACY_CONCAT`. Every other wallet signs the 0.7 digest as before. On 0.8 wallets a Delegated signer authorizes the preimage. Map each own build that implements `PREIMAGE_V1`: without the entry the contract rejects the authorization after the signers have signed, and nothing executes.
- `SmartAccountAuth.computeEntryAuthDigest` returns the signature payload, the digest and the delegated `__check_auth` arguments of an auth entry for an `AuthDigestScheme`, as `EntryAuthDigest`.
- `OZBuilders.createCreateContractExternalRefContextType(owner, tag)` builds a rule for contracts deployed from an executable reference (CAP-0085).
- Automatic context rule resolution matches a contract deploy from an executable reference to a `CreateContractExternalRef` rule with the same owner and tag, or to a Default rule. A Stellar Asset Contract deploy still throws `ValidationException`.
- `ContractErrorCodes` decodes 3017 `DelegatedSignerIsContextContract` and 3018 `SelfDelegatedSigner`.

### Changed
- Breaking: `ContextRuleType` has the subtype `CreateContractExternalRef(owner, tag)`. `listContextRules` returns such rules, where it threw "Unknown context_type discriminant", and the kit signs for wallets that hold one. An exhaustive `when` over `ContextRuleType` needs a branch for it.
- Breaking: `OZSignerManager.addDelegated` and `OZContextRuleManager.addContextRule` refuse a Delegated signer with a contract (`C...`) address, the wallet included, because a contract delegate can let anyone authorize the account (GHSA-jpg9-m7w4-c7wc). `submit` and the multi-signer pipeline refuse the same signers, and a muxed contract address (`W...`) as a Delegated address or an External verifier, in `add_signer`, `batch_add_signer` and `add_context_rule` calls on the wallet before they ask any signer. Contract delegates already on a wallet are read as before; to close the gap, remove such a signer, or upgrade the wallet and every smart account it delegates to.
- The smart account pages and the agent skill describe the 0.8 authorization digest with its `authDigestSchemes` setting and the `CreateContractExternalRef` rule kind. They state that the kit refuses to add contract delegates and list the error codes 3017 and 3018. A migration guide covers the breaking changes.

### Deprecated
- `SmartAccountAuth.buildAuthDigest` computes the 0.7 digest only; use `computeEntryAuthDigest` with the wallet's scheme.

### Security
- `addDelegated`, `addContextRule` and the signing pipelines refuse the shared default deployer as a Delegated signer. Its secret derives from a public string, so anyone could authorize the account through it.

## [1.17.0] - 2026-11-14

### Added
- `SimulateTransactionResponse.reportedContractError()` returns the contract error a failed simulation reports, with its code, where it was found and the emitting contract: from an `Error(Contract, #N)` host error header or, after an `Error(Context, ...)` or `Error(Auth, ...)` header, from the earliest contract error in the diagnostic events.
- `TransactionException.SimulationFailed`, `SimulationFailedException` and `PrepareTransactionException` carry the diagnostic events and the reported contract error through the new interface `SimulationFailureDetails`. `ContractErrorCodes.decodeFromSimulationFailure` names the OZ error.
- `ContractClient` upload and deployment calls throw `ContractClientSimulationException`, an `IllegalStateException`, for a failed simulation. `RestorationFailureException` carries the failure of the restoration as its cause.

### Changed
- The Android artifact is built with Android Gradle plugin 9 and the Android Kotlin Multiplatform library plugin. Apps keep the requirements of earlier releases: minimum SDK 24 and compile SDK 34 or later.
- The JVM and Android artifacts no longer depend on Apache Commons Codec (`commons-codec`); every platform writes strkeys with the SDK's own base32 codec.
- The smart account pages and the agent skill describe the contract error a failed simulation reports and its decoding with `ContractErrorCodes.decodeFromSimulationFailure`. The exception tables list the diagnostic events and the reported contract error, and the dependency table lists no Commons Codec.

### Fixed
- A failed simulation whose host error masks the contract error as `Error(Context, InvalidAction)` (a failing constructor) or `Error(Auth, InvalidAction)` (a failing `__check_auth`), the form stellar-rpc 30.0.1 returns, names the code: the message ends with ` (contract error in diagnostic events: Error(Contract, #N), contract C...)` when a diagnostic event reports it, so `ContractErrorCodes.decodeFromMessage` finds the code.
- `assembleTransaction` throws `FailedSimulationResponseException`, an `IllegalArgumentException`, for a failed simulation response, also for extend and restore transactions, where it threw a `NullPointerException`.
- Strkey encoding and decoding no longer throw `NoSuchMethodError` on Android 7.0 to 8.1 (API 24 to 27), where the system ships its own Apache Commons Codec.
- Binary XDR decoding throws `IllegalArgumentException` when recursive values, such as `SCValXdr` vectors and maps, claim predicates and contract spec types, nest beyond a shared depth of 500. An `XdrReader` keeps its full depth budget after a failed decode.
- `ContractSpec` rejects `Int`, `Long` and `ULong` enum values outside the u32 range with `ContractSpecException`. Numeric contract error codes that are fractional, non-finite or outside the u32 range throw it too, and integral codes in that range convert exactly.
- `ContractSpec.nativeToXdrSCVal`, `scValToNative`, `funcArgsToXdrSCValues` and `funcResToNative` convert a struct, union or enum value when an earlier function, event or error enum has the same name, where they threw `ContractSpecException` ("Unsupported UDT type" or "Failed to parse UDT").
- `HorizonServer.submitTransaction` and `submitTransactionAsync` run the SEP-29 memo-required check on an envelope string with line breaks (`\r`, `\n`) and post the string as passed.

### Security
- XDR generator: xdrgen resolves activesupport to 8.1.4.1, which fixes GHSA-8474-xrp6-wh69. Build tooling only, generated output is unchanged.

## [1.16.0] - 2026-10-24

### Added
- `ContractCreditedEffectResponse` carries `contractMuxed` and `contractMuxedId` when Horizon reports a transfer or mint to a muxed contract address.

### Changed
- `InvokeHostFunctionOperation.invokeContractFunction` and `ContractClient.forContractWithoutSpec` accept a contract (`C...`) address only. Any other input, a muxed contract (`W...`) included, throws `IllegalArgumentException` with a message that starts "The contract to invoke must be a contract (C...) address" and names the kind given.
- `ContractClient.forContract`, `SorobanServer.loadContractCodeForContractId` and `SorobanServer.loadContractInfoForContractId` reject the same inputs before any request with `IllegalArgumentException`, the message starting "The contract to load must be a contract (C...) address".
- `SorobanServer.getContractData` rejects an owner that is not a contract (`C...`) address before any request, the message starting "The contract data owner must be a contract (C...) address". A key that holds a muxed account (`M...`) or muxed contract (`W...`) address at any depth of its vectors and maps fails with "Contract data keys cannot contain muxed account (M...) or muxed contract (W...) addresses".
- `SorobanServer.getSACBalance` names the kind given when it rejects a holder that is not a contract (`C...`) address, the message starting "The balance holder must be a contract (C...) address".
- The documentation and the agent skill describe the muxed contract strkey as part of SEP-23 revision 1.4.0 and the integer input forms of `ContractSpec`. They describe the lenient stellar.toml parser with its domain rule, size limit, and client timeouts, and both outcomes of a timed-out `AssembledTransaction.submit`. The smart account and SEP-31 pages state the transaction time bounds and the connect timeout, and the examples of the advanced guide compile as printed.

### Fixed
- SEP-1 parsing decodes escaped strings, preserves literal and multiline string content, ignores inline comments outside strings, and reads nested multiline arrays without truncation.
- `ContractSpec` accepts `BigInteger`, full-range `ULong` and decimal strings beyond the `Long` range for u64, timepoint, duration and 128/256-bit integers, and reports values outside each type's range as `ContractSpecException`.
- `ContractSpec` rejects a `ULong` above `Long.MAX_VALUE` for u32, i32 and i64 with `ContractSpecException` and names the unsigned value and the type.
- `ContractSpec` converts whole-number `Double` and `Float` inputs exactly within each integer type's range and rejects fractional, NaN and infinite inputs with `ContractSpecException`.
- `AssembledTransaction.signAuthEntries` keeps the memo and fee of the simulated transaction.
- `AssembledTransaction.submit` keeps polling when a `getTransaction` request fails after the send; at the timeout it throws `TransactionStillPendingException` or the last failure.
- `StellarToml.fromDomain` rejects a domain that is not a host name with an optional port before it sends a request.
- `StellarToml.fromDomain` and `StellarToml.currencyFromUrl` give the client they create a connect timeout of 10 seconds and a request timeout of 30 seconds, the values of the federation client.
- `StellarToml.fromDomain` and `StellarToml.currencyFromUrl` reject a file larger than 100 KB (102,400 bytes), the SEP-1 limit.
- `StellarToml.parse` reads a single `"` character as text, both as a value and as an array element.

## [1.15.0] - 2026-10-15

Migration guide: [docs/migration/1.15.0.md](docs/migration/1.15.0.md)

### Added
- Muxed contract addresses (`W...`, CAP-0084). The SEP-0023 strkey, base
  value `22 << 3`, carries the 32-byte contract id followed by the 8-byte big-endian id. `StrKey`
  gains `encodeMuxedContract`, `decodeMuxedContract`, and `isValidMuxedContract`. `Address` parses
  `W...` as `Address.AddressType.MUXED_CONTRACT`, converts to and from `SCAddressXdr.MuxedContract`,
  and provides `fromMuxedContract(ByteArray)`. `SCValXdr.toNative` and contract results render the
  arm as its `W...` strkey. `MuxedContract` pairs a contract id (`C...`) with an optional `ULong`
  id: `contractId`, `id`, `address` (`W...` with an id, `C...` without), `toSCAddress`,
  `fromSCAddress`, and `toAddress`.
- The [SEP-23](compatibility/sep/SEP-0023_COMPATIBILITY_MATRIX.md) and
  [SEP-29](compatibility/sep/SEP-0029_COMPATIBILITY_MATRIX.md) compatibility matrices document
  strkey format support and the memo-required check; `docs/sep/sep-23.md` and `docs/sep/sep-29.md`
  describe both features.

### Changed
- Breaking: `AssetCode12Xdr` rejects an XDR-JSON string that unescapes to fewer than five bytes, as
  the reference implementation does since 30.0.0; a short code is written with escaped NUL bytes,
  `"ABC\0\0"` for a three-character code. Before this change, `"ABC"` was accepted and produced an
  asset code that the network rejects as invalid.
- Breaking: `ContractSpec.nativeToXdrSCVal` and `funcArgsToXdrSCValues` accept for an `Address`
  parameter a `G...` or `C...` strkey or an `Address` of type `ACCOUNT` or `CONTRACT`, and for a
  `MuxedAddress` parameter also an `M...` or `W...` strkey or an `Address` of type `MUXED_ACCOUNT`
  or `MUXED_CONTRACT`. A `B...` or `L...` address, a muxed address for an `Address` parameter, a
  malformed string, or a value of another type throws `ContractSpecException` naming the parameter
  type, the kinds it takes, and the value given. These checks apply to `String` and `Address`
  values; `null` converts to void and a prebuilt `SCValXdr` passes through unchanged. Before this
  change both parameter types took every strkey kind `Address` parses and refused an `Address`
  instance.
- Breaking: XDR definitions regenerated from stellar/stellar-xdr commit
  `579a90b2654e3811e8b672e128a5e094c7325b27` (CAP-0084 muxed contract addresses, CAP-0087 ML-DSA
  cost types). `SCAddressTypeXdr` gains `SC_ADDRESS_TYPE_MUXED_CONTRACT` (5), and `SCAddressXdr` the
  arm `MuxedContract`, a `MuxedContractXdr` (`id`, `contractId`). `ContractCostTypeXdr` gains nine
  members, `MlDsa44DecodeVerifyingKey` (86) through `VerifyMlDsa87Sig` (94). XDR-JSON renders a
  muxed contract as its `W...` strkey; the new keys are `muxed_contract` and
  `ml_dsa44_decode_verifying_key` through `verify_ml_dsa87_sig`. Existing members, arms, and keys
  keep their values. A `when` over `SCAddressXdr`, `SCAddressTypeXdr`, `ContractCostTypeXdr`, or
  `Address.AddressType` without an `else` branch needs the new branch; all other code compiles
  unchanged. Before this change, decoding address type 5 or a cost type from 86 to 94 threw
  `IllegalArgumentException` for an unknown value.
- Breaking: `Auth.authorizeEntry` rejects an entry whose credential address or `forAddress` target
  is an `M...` or `W...` address, `Auth.authorizeInvocation` such a `publicKey`, and
  `Auth.attachDelegates` such a delegate, with `IllegalArgumentException`: "Muxed account (M...) and
  muxed contract (W...) addresses are not valid Soroban auth addresses" (delegate addresses for
  `attachDelegates`), followed by the address. Before this change, an `M...` target or delegate was
  rejected with other messages, and a muxed credential address was signed without a check.
- Breaking: XDR definitions regenerated from stellar/stellar-xdr commit
  `c2612cf534e4448fa263e252afe1bdbac5512d14`. `StellarValueType` gains `STELLAR_VALUE_SIGNED_MS` (3)
  and `STELLAR_VALUE_EMPTY_TX_SET_MS` (4), and `StellarValue.ext` the arms `signedMsValue`
  (`closeTimeMs`, `lcValueSignature`) and `proposedMsValue` (the `proposedValue` fields plus
  `closeTimeMs`); `closeTimeMs` is the ledger close time in milliseconds, the new `uint64` typedef
  `TimePointMs`. In Kotlin: the two members on `StellarValueTypeXdr`, the sealed arms
  `StellarValueExtXdr.SignedMsValue` (`StellarValueSignedMsValueXdr`) and
  `StellarValueExtXdr.ProposedMsValue` (`StellarValueProposedMsValueXdr`), and `TimePointMsXdr`.
  XDR-JSON keys: `signed_ms`, `empty_tx_set_ms`, `close_time_ms`; existing members, arms, and
  renderings keep their values and keys. A `when` over `StellarValueTypeXdr` or `StellarValueExtXdr`
  without an `else` branch needs the new branches; all other code compiles unchanged. Before this
  change, decoding `STELLAR_VALUE_SIGNED_MS` or `STELLAR_VALUE_EMPTY_TX_SET_MS` threw
  `IllegalArgumentException` for an unknown value.
- The Horizon compatibility matrix targets Horizon v29.0.0 and the Soroban RPC matrix targets
  stellar-rpc v29.0.1; both retain their reported coverage.
- The repository documents its build, test, generation and contribution rules in `AGENTS.md` and
  `CONTRIBUTING.md`; CI checks that every path `AGENTS.md` names exists.
- `TransactionInfo.diagnosticEventsXdr` and `TransactionInfo.parseDiagnosticEventsXdr()` are no
  longer deprecated, because stellar-rpc supplies a transaction's diagnostic events there. Version
  1.14.0 had deprecated them in favor of the nested `Events` members, which are deprecated instead.
- The integration-test README states the timeout rule: `runTest(timeout = ...)` only, no nested
  `withTimeout()`. It no longer lists transaction streaming as missing; the SDK streams Horizon
  responses with `stream(serializer, listener)`, and `AccountIntegrationTest` covers it. The nested
  agent guide under `integrationTests/` is gone; `AGENTS.md` holds the rules.
- The user documentation and the agent skill describe this release: muxed contract addresses in
  every strkey list, table, and section; the `ContractSpec` address rules; the checks that reject
  muxed addresses in the authorization functions; the expiration rule of `signAuthEntries` with the
  unsigned placeholder rule; the host key order of map arguments; the asset order; the input floor
  of `AssetCode12` in XDR-JSON; and the top-level diagnostic events. The JVM example declares Kotlin
  2.2.21, the version the SDK builds with. The documentation index lists the migration guides.

### Deprecated
- `Events.diagnosticEventsXdr` and `Events.parseDiagnosticEventsXdr()` are deprecated because
  stellar-rpc supplies diagnostic events at the transaction's top level. Read
  `GetTransactionResponse.diagnosticEventsXdr` for a single transaction or
  `TransactionInfo.diagnosticEventsXdr` for a transaction list, and parse them with the
  `parseDiagnosticEventsXdr()` of those classes. The deprecated members continue decoding the nested
  field in older response data.

### Fixed
- Breaking: `AssembledTransaction.signAuthEntries` keeps the signature expiration ledger of an entry
  that already carries a signature on any node, including a second cosigner on the same node, since
  every signature on the entry commits to that one value. Without `validUntilLedgerSequence` it
  reuses the stored value; the latest ledger is fetched at most once per call, and only for entries
  that need the default. An explicit value that differs from the stored one raises
  `IllegalArgumentException` naming both values, and the transaction keeps its auth entries.
  `Auth.authorizeEntry` applies the same check to `validUntilLedgerSeq`. Before this change,
  `signAuthEntries` passed a fresh expiration ledger on every call. A second signer whose call
  computed a later default or passed another explicit value therefore signed a different payload
  than the first, and the host rejected the entry. A signature value of void or an empty vector
  counts as unsigned, which matches the placeholder js-stellar-sdk writes; `Auth.carriesSignature`
  exposes the check.
- Breaking: `Scv.toMap` emits map entries in the Soroban host's key order and raises
  `IllegalArgumentException` for two keys that are equal in that order. The new overload
  `Scv.toMap(List<SCMapEntryXdr>)` keeps keys that convert to the same value apart so the check sees
  them. `ContractSpec` builds map and struct values through it and reports a duplicate key as
  `ContractSpecException`. The comparator is public as `scval.compareScValHostOrder` and compares
  `I32`, `I64`, `I128`, `I256` and `LedgerKeyNonce` values as signed integers. Decoding keeps the
  wire order. Before this change, a map kept its insertion order, and the host rejected a call whose
  map keys were out of its order.
- Breaking: `Asset.compareTo` orders credit assets with the same code by the issuer's raw 32-byte
  public key, as stellar-core does, not by the strkey text. The `LiquidityPool` order check, its
  decoding from XDR and the pool id follow this order. Before this change, the SDK used that text
  order, so for such a pair it rejected the order stellar-core accepts and accepted the reversed
  one.
- `GetTransactionResponse` reads the top-level `diagnosticEventsXdr` list that stellar-rpc sends and
  parses it with `parseDiagnosticEventsXdr()`. Before this change, the response exposed only the
  nested `Events` field, so the events went unread.
- The footers of the SEP compatibility matrices link to `docs/sep/README.md`; the earlier target
  `docs/sep-implementations.md` did not exist.

## [1.14.0] - 2026-09-28

### Added
- `XdrReader.readArrayLength()` reads the element count of a variable-length
  XDR array and validates it against the remaining bytes before the caller
  allocates the list. A negative count, or one above a quarter of the
  remaining bytes, raises `IllegalArgumentException`. Every XDR array element
  occupies at least 4 bytes, so a count the buffer can hold is never rejected.

### Changed
- Generated XDR decoders read variable-length array counts through
  `readArrayLength()`, so a hostile count fails at the count, before any
  count-sized allocation, with `IllegalArgumentException` and one of two
  messages: `XDR array count cannot be negative, got <n>` or `XDR array count
  <n> exceeds the maximum of <m> for the <r> byte(s) remaining at offset <o>`.
  SEP-45 `WebAuthForContracts.decodeAuthorizationEntries` reports the
  rejection as `Sep45InvalidArgsException`.
- Horizon SSE streams on JVM/Android and native (iOS/macOS) carry exactly the
  client identification the HTTP client configures, as every other Horizon
  request does. With the default `HorizonServer` client that is the headers
  `X-Client-Name: kmp-stellar-sdk` and `X-Client-Version` with the SDK
  version. The SDK adds no `X-Client-Name` or `X-Client-Version` query
  parameters to stream URLs; at 1.13.0 it appended `kotlin-stellar-sdk` and
  `dev` there. Caller-configured query parameters are preserved.
  Browser (JS) streams, whose `EventSource` cannot set headers, send
  `kmp-stellar-sdk` and the SDK version in those query parameters.
- The client name `kmp-stellar-sdk` is one internal constant, which the public
  `OZConstants.CLIENT_NAME` reads; its value is unchanged.
- Only the latest API docs are hosted, at
  https://soneso.github.io/kmp-stellar-sdk/api/latest/. Versioned URLs such
  as `api/1.13.0/` answer 404.

### Fixed
- The WebAuthn CBOR parser compares a byte-string length against the bytes
  that remain, so the check cannot overflow for a length near `Int.MAX_VALUE`.
  The parser returns `null` for a malformed attestation object carrying such
  a length.

## [1.13.0] - 2026-09-15

### Added
- `SCValXdr.toNative()` converts a smart contract value to native Kotlin values
  without a contract spec: `UInt`/`Int` and `ULong`/`Long` for the 32- and
  64-bit arms, `BigInteger` for the 128- and 256-bit arms, strkey strings for
  addresses, `ByteArray` for bytes, lists for vecs and maps for maps. A value
  with no faithful native representation, such as an error or a map whose keys
  cannot serve as Kotlin map keys, comes back as the `SCValXdr` itself.
- `docs/addresses.md` documents the strkey encodings and the address types:
  `KeyPair`, `Address`, `MuxedAccount`, `ClaimableBalanceId`, and `SignerKey`.
- Generated contract bindings are documented in the usage examples and the
  bundled agent skill.

### Changed
- XDR definitions regenerated from stellar/stellar-xdr commit
  `c40231c76bf2ebce76b24aa11c72508ac3eaa329`. Contract spec names may now be up
  to `SC_SPEC_TYPE_NAME_LIMIT` (1024) bytes: the `name` fields of
  `SCSpecTypeUDT`, `SCSpecUDTStructV0`, `SCSpecUDTUnionV0`, `SCSpecUDTEnumV0`
  and `SCSpecUDTErrorEnumV0` were capped at 60, and `SCSpecEventV0.name` is a
  plain XDR string where it was an `SCSymbol` capped at 32. In Kotlin,
  `SCSpecEventV0Xdr.name` is therefore `String` rather than `SCSymbolXdr`, a
  source-incompatible change for code that read `name.value`. The binary
  encoding and the XDR-JSON rendering of the affected types are unchanged, as
  an `SCSymbol` and a plain string encode identically; only the accepted name
  lengths grew.

## [1.12.0] - 2026-08-26

Migration guide: [docs/migration/1.12.0.md](docs/migration/1.12.0.md)

### Added
- `ClaimableBalanceId` reads a claimable balance id in whichever spelling it is
  written: the `B...` strkey, the bare 32-byte hash as 64 hexadecimal characters,
  and that hash behind a type discriminant carried either in the single byte the
  strkey body leads with (66 characters) or in the four big-endian bytes the XDR
  union writes (72 characters), the shape Horizon reports. Hexadecimal is read in
  upper or lower case. It reports the balance as the canonical lower case hash
  (`hashHex`), as the 72-character form Horizon takes (`toPaddedHex()`), as the
  strkey (`toStrKey()`) and as the XDR union (`toXdr()`). Every byte of a
  discriminant is checked, so an id that names another type is rejected rather
  than having its high bytes dropped.
- `StrKey.encodeClaimableBalance` accepts the 36-byte XDR wire form alongside the
  32-byte hash and the 33-byte strkey body, so
  `Address.fromClaimableBalance(ByteArray)` takes it as well.
- `TransactionResponse.getCreatedClaimableBalanceId(operationIndex)` reports the
  id of the claimable balance the operation at that position created, as a `B...`
  strkey. It answers null when the transaction did not succeed, when the result
  XDR is absent or unreadable, when no operation sits at the index, or when the
  operation there creates no balance. Fee bump transactions are read through to
  the inner transaction's results.
- `SorobanServer.getExternalRefWasmHash(ref)` resolves a CAP-85 external
  reference (Protocol 28) to the 32-byte WASM hash it names: the reference's
  owner contract holds a persistent contract data entry keyed by the tag whose
  value is the hash, and the entry is read without invoking the owner.
  `loadContractCodeForContractId` and `loadContractInfoForContractId` apply the
  resolution when an instance carries an external reference executable, and
  `ContractClient.forContract` builds clients for such contracts, where all
  three previously answered null or "Contract spec not found". An external
  reference that cannot be resolved now throws rather than returning null; a
  null from the loaders still means the instance or its code was not found, or
  the contract is a Stellar Asset Contract, which has no WASM on-chain. A
  missing, wrongly typed or wrong-length tag entry raises
  `IllegalStateException` naming the owner and tag, which
  `ContractClient.forContract` passes through unwrapped; a reference
  whose owner is not a contract address raises `IllegalArgumentException`,
  which `forContract` wraps as `IllegalStateException("Failed to load contract
  spec for ...")` with the cause preserved. The tag bytes the reference
  carries reach the ledger key byte for byte, whether or not they are valid
  UTF-8, so any tag the owner wrote resolves; error messages render the tag
  through the SEP-0051 escape ladder, so a printable ASCII tag reads verbatim
  and any other byte appears as its escape. `ContractSpec.scValToNative`
  converts an `SCV_EXECUTABLE_TAG` value to a `String` when its tag bytes
  decode as UTF-8 and to the raw `ByteArray` otherwise; it previously failed
  the conversion.
- `ContractClient.deployFromExternalRef` deploys a contract instance from a
  CAP-85 external reference; the parameters name the owner contract and the tag
  instead of a wasm id, next to `deployFromWasmId`. The reference is resolved
  through `SorobanServer.getExternalRefWasmHash` before the transaction is
  built, so its exceptions apply unchanged: `IllegalArgumentException` for a
  non-contract owner before any request, `IllegalStateException` naming the
  owner and the tag for a missing, wrongly typed or wrong-length tag entry. The
  contract spec is loaded from the resolved WASM before submission and the
  returned client is ready to invoke, the same flow `deployFromWasmId` uses.
  Nothing is installed as part of the deployment, and the one-step
  `deploy(wasmBytes)` has no external reference counterpart, because there is
  nothing to upload. The operation always carries the `CREATE_CONTRACT_V2` arm
  with the constructor arguments, an empty vector when none are given. The tag
  parameter is a `ByteArray` carried byte for byte or a `String` encoded as
  UTF-8, and one tag value feeds both the resolution and the built operation,
  so the entry that resolved is the entry the deployment names on-chain.
- `InvokeHostFunctionOperation.createContractFromExternalRef` builds the
  underlying create operation directly, next to `createContract`, with the same
  argument shape and internal `CREATE_CONTRACT`/`CREATE_CONTRACT_V2` branch.
  The tag parameter takes the raw bytes or a `String` encoded as UTF-8. An
  `executableOwner` that is not a contract address raises
  `IllegalArgumentException`; only a contract can hold the executable tag
  entry.
- `Address.deriveContractId(deployer, salt, network)` returns the contract id
  ("C...") a deployment by the given deployer with the given salt creates on
  the given network. The id derives from the deployer, the salt and the network
  only; the executable does not enter the derivation. A salt that is not
  exactly 32 bytes raises `IllegalArgumentException`.

### Changed
- **Breaking change**: CAP-71 upgraded authorization is the default.
  `Auth.authorizeInvocation` builds `ADDRESS_V2` credentials unless
  `authV2 = false` is passed, which builds the legacy `ADDRESS` arm.
  `useUpgradedAuth` defaults to true on `SimulateTransactionRequest`,
  `SorobanServer.simulateTransaction`, `SorobanServer.prepareTransaction`,
  `ClientOptions`, and the `AssembledTransaction` simulation path, and the key
  is sent on every simulate request with the current value, so an explicit
  false reaches the server as the legacy opt-out; the key was previously
  omitted when unset. RPC servers without Protocol 27 support ignore the flag
  and return legacy entries, which stay valid. Set false on a network below
  Protocol 27, where `ADDRESS_V2` entries invalidate the transaction.
  `useUpgradedAuth` is now `Boolean` rather than `Boolean?`, which changes the
  JVM binary signatures of `SorobanServer.simulateTransaction`,
  `SorobanServer.prepareTransaction`, and the `SimulateTransactionRequest`
  constructor and its generated `copy()`. Precompiled JVM consumers and
  callers passing `null` fail loudly and need updating.
- `SCValXdr.ExecutableTag` and `ContractExecutableExternalRefXdr.tag` carry the
  CAP-85 executable tag as `ByteArray` rather than as `SCStringXdr`. The XDR
  type is `SCString`, which admits arbitrary bytes, and the ledger matches the
  tag byte for byte; decoding into a Kotlin `String` replaced bytes that are
  not valid UTF-8 with U+FFFD, so such a tag re-encoded to different bytes and
  could neither round-trip nor resolve. The bytes now survive the binary and
  the XDR-JSON codecs exactly. Text-based access stays available:
  `ContractExecutableExternalRefXdr(owner, tag: String)` and
  `Scv.toExecutableTag(String)` encode the tag as UTF-8, and the
  `ContractExecutableExternalRefXdr.tagString` view and
  `Scv.fromExecutableTag` decode the bytes as UTF-8 strictly, throwing on a
  tag that is not valid UTF-8 rather than answering lossily.
  `Scv.toExecutableTagBytes` / `Scv.fromExecutableTagBytes` carry the bytes
  unchanged. `SCStringXdr` itself and the `SCV_STRING` / `SCV_SYMBOL` arms do
  not change. Code written against the `SCStringXdr` shape of the two tag
  positions needs the `ByteArray` shape, and `==` on these two positions
  compares the tag by array identity, as on the other array-backed XDR types.
- `ContractClient` deployments always carry the `CREATE_CONTRACT_V2` arm with
  the constructor arguments, an empty vector when none are given; `deploy` and
  `deployFromWasmId` carried the plain `CREATE_CONTRACT` arm before when no
  constructor arguments were given. The plain form stays available through
  `InvokeHostFunctionOperation.createContract` and
  `InvokeHostFunctionOperation.createContractFromExternalRef`.
- `ClaimClaimableBalanceOperation`, `ClawbackClaimableBalanceOperation` and
  `Sponsorship.ClaimableBalance` take a balance id in any spelling
  `ClaimableBalanceId` accepts, judge it when the operation is constructed, and
  put the same bytes on the wire for equivalent spellings. The first two required
  the 72-character form before. `Sponsorship.ClaimableBalance` validated nothing:
  a 72-character id became a 36-byte hash that the ledger key rejected only once
  the transaction was built. Reading an operation back from XDR reports the
  72-character form throughout. `Sponsorship.ClaimableBalance` reported the bare
  64-character hash before.
- `ClaimableBalancesRequestBuilder.claimableBalance`,
  `OperationsRequestBuilder.forClaimableBalance` and
  `TransactionsRequestBuilder.forClaimableBalance` take a balance id in any of
  those spellings and put the 72-character form Horizon serves in the route. An
  id naming no balance raises `IllegalArgumentException` before a request is sent
  rather than reaching Horizon as a 400. Streams build their URL from the same
  path segments, so they carry the same id.
- The Android unit test source set builds on the JVM one, so it resolves the JVM
  `actual` declarations the common tests need. It did not compile before. The
  variant runs on JUnit 5, as the JVM target does, and
  `-PexcludeIntegrationTests` reaches it too.
- OZ smart-account delegated external-wallet auth entries carry `ADDRESS_V2`
  credentials by default, binding the wallet address into the signed preimage
  (`ENVELOPE_TYPE_SOROBAN_AUTHORIZATION_WITH_ADDRESS`). The new
  `OZSmartAccountConfig.useUpgradedAuthForWalletSigners` opts back to the legacy
  `ADDRESS` arm for wallet software that cannot sign the address-bound preimage
  type. The relayer source-account conversion in `fundWallet` likewise builds
  `ADDRESS_V2` credentials carrying the temporary account address;
  `SmartAccountAuth.buildSourceAccountAuthPayloadHash` gains a required
  `address` parameter (second position) and hashes the address-bound preimage —
  a source-breaking signature change: every existing call site must supply the
  address. The new optional config parameter changes the JVM binary signatures
  of the `OZSmartAccountConfig` constructor and its generated `copy()`.
- `OZSmartAccountConfig.useUpgradedAuth` (default true) governs the credential arm
  of the OZ kit's internal simulations and of the `fundWallet` source-account
  conversion. Both previously requested and built legacy `ADDRESS` credentials. Set the flag to false and
  the kit requests legacy entries from simulation and converts funding credentials to
  the legacy `ADDRESS` arm, for relayer services that cannot parse protocol-27 auth
  XDR. `SmartAccountAuth.buildSourceAccountAuthPayloadHash` takes the same flag and
  hashes the preimage that arm defines. The new optional parameter again changes the
  JVM binary signatures of the `OZSmartAccountConfig` constructor and its generated
  `copy()`.

### Removed
- `EffectsRequestBuilder.forClaimableBalance`. Horizon serves no
  `/claimable_balances/{id}/effects` route, so every call this method made
  answered with a route-not-found error. The effects of a claimable balance are
  reachable through the operations that touched it.

### Fixed
- Amount strings on operations may carry trailing zeros past the seventh
  decimal place: `"0.50000000"` now builds 0.5 where it was previously
  rejected. The seven-decimal limit counts significant decimals, so
  `"0.12345678"` is still rejected. This applies to every operation that takes
  a decimal amount string.
- A sign character inside the fractional part of an amount string is rejected:
  `"1.-5"` previously built 0.95 instead of failing, since the fraction was
  parsed as a signed number.
- Strkey decoding requires canonical encoding. Input that at least one target
  previously accepted now raises `IllegalArgumentException` on all of them: trailing
  `=` padding, any content after a `=`, whitespace anywhere in the string
  including mid-string, lowercase base32, and characters outside the ASCII range.
  Padding also defeated the unused-trailing-bits check, so appending `===` to a
  strkey whose last character carried non-zero leftover bits made it decode; the
  padding drove the leftover bit count to zero and the check was skipped. A
  non-ASCII character was narrowed to its low byte before decoding, so a `G...`
  key with one character replaced by U+0141 decoded to the same key as the
  canonical string. Two different strings named one account. Decoding now also
  checks the encoded string length against the requested type before running the
  codec, so an oversized input is rejected without it running at all. Consumers
  that passed padded or whitespace-bearing strkeys, for example values pasted
  from a user interface, will now see rejections and should trim input before
  validating it.
- Every target reaches the same verdict on the same strkey. JVM and Android
  accepted whitespace and lowercase base32 where JavaScript and Native rejected
  the identical string. The exception type is uniform as well: `"========"` raised
  an `IndexOutOfBoundsException` on JVM and Native but `IllegalArgumentException`
  on JavaScript, and `IndexOutOfBoundsException` no longer escapes any decode
  entry point on any platform.
- Signed payload strkeys (`P...`) are checked against the framing the XDR wire
  form defines: a declared payload length of 1 to 64, a data size that fits that
  length exactly, and zero padding after the payload. `StrKey.isValidSignedPayload`
  now reflects what `SignerKey` and the XDR decoders accept. The three SEP-0023
  signed payload vectors with malformed framing all decoded before: two
  round-tripped through `SignerKey` to a different strkey with the surplus bytes
  silently dropped, and the third raised `IndexOutOfBoundsException` from
  `SignerKey.fromEncodedSignerKey`, which its documentation says raises
  `IllegalArgumentException`. `SignerKey.fromEncodedSignerKey` names the rule a
  malformed signed payload broke rather than answering with the generic
  invalid-signer-key message.
- Claimable balance strkeys (`B...`) that carry a discriminant other than
  `CLAIMABLE_BALANCE_ID_TYPE_V0` are rejected by `StrKey.isValidClaimableBalance`,
  `StrKey.decodeClaimableBalance`, the `Address` constructor and XDR-JSON
  decoding. Such a strkey previously validated, decoded, produced an `Address`
  that reported `AddressType.CLAIMABLE_BALANCE` and re-encoded to the same
  string; only `toSCAddress()` refused it.
- `StrKey.encodeSignedPayload` and `StrKey.encodeClaimableBalance` run the same
  checks their decoders run, so neither emits a string the SDK will not read
  back. `encodeSignedPayload` validated a 40 to 100 byte count only and now
  validates the framing. `encodeClaimableBalance` requires a 33-byte input to
  carry a zero discriminant; the 32-byte hash-only form is unchanged and still
  prepends the discriminant itself. `Address.fromClaimableBalance(ByteArray)`
  therefore rejects a non-V0 33-byte value at construction rather than at
  `toSCAddress()`.
- Hexadecimal id and hash parsing holds input to the ASCII hex alphabet. The
  per-pair radix parse accepted a leading sign and non-ASCII Unicode digits, so
  a string of signed pairs such as `-1` repeated built a pool id, wasm hash,
  memo hash or contract spec bytes argument of different bytes than its
  characters spell, through the liquidity pool operations,
  `InvokeHostFunctionOperation.createContract`, `MemoHash`, `MemoReturn`, the
  contract spec and the OpenZeppelin credential storage, whose rejection is now
  `IllegalArgumentException` with a message where it was `NumberFormatException`.
  Contract spec hex arguments no longer have interior spaces removed; the `0x`
  prefix is still accepted there.
  `SorobanServer.loadContractCodeForWasmId` requires a 64-character wasm id
  before building the ledger key it queries.
- SEP-8 service construction fails on JVM and Android when a `stellar.toml`
  `CURRENCIES` entry names an issuer that is not a canonical strkey, for example
  one with whitespace inside the quotes, which the TOML parser preserves. It
  already failed that way on JavaScript and Native: `Sep08Service.fromDomain`
  builds a `RegulatedAsset` per regulated entry, and each one passes its issuer
  to `Asset.createNonNativeAsset`.
- Mint, burn and clawback asset balance changes on invoke host function
  operations deserialize. Horizon omits `from` on a mint and `to` on a burn or
  clawback, and the response model required both, so an operations page carrying
  one failed to parse as a whole. Both fields are now optional.
- SEP-12 callback signature verification fails closed when the configured signing
  key is not a canonical strkey. Its verifier catches `Throwable`, so a key that
  JVM and Android previously decoded now yields a `false` verification result
  rather than an error.
- SEP-10 and SEP-45 challenge validation propagates coroutine cancellation. A
  cancellation arriving while the server signature was being verified was
  reported as an invalid server signature; it now surfaces as the original
  `CancellationException`.

## [1.11.0] - 2026-08-10

### Added
- SEP-51 (XDR-JSON) support on the whole XDR type system. Every generated XDR
  type gains `toXdrJson(): String`, `toXdrJsonElement(): JsonElement`,
  `Companion.fromXdrJson(String)` and `Companion.fromXdrJsonElement(JsonElement)`,
  so any XDR value converts to the canonical JSON rendering SEP-0051 defines and
  back without loss. Output is compact and in XDR declaration order, so equal
  values produce byte-identical documents. Decoding raises
  `IllegalArgumentException` on malformed input, naming the type and the
  offending key. A struct accepts only the keys it declares: an unrecognised key
  is rejected rather than ignored, so a misspelled field fails instead of quietly
  discarding its value. `$schema` is the one property accepted without being
  declared. An object must also name each key once. `fromXdrJson` rejects a
  repeated key rather than resolving it to one occurrence and discarding the
  other; the rule covers one object at a time, so separate objects may share a
  key name. The methods are emitted by the XDR generator, so they track the XDR
  pin; see `docs/sep/sep-51.md` for the mapping rules, the documented
  limitations and the input-strictness choices.
- `kotlinx-serialization-json` moved from `implementation` to `api` in
  `stellar-sdk/build.gradle.kts`. `JsonElement` appears in the public signature
  of `toXdrJsonElement` and `fromXdrJsonElement`, so the library is now part of
  the SDK's public ABI and is on the consumer compile classpath. It was already a
  transitive runtime dependency through Ktor, so this changes the compile
  classpath only.
- Updated XDR definitions to stellar-xdr `911c935` (CAP-0083 / CAP-0085): new
  `ContractExecutableXdr.ExternalRef` arm with `ContractExecutableExternalRefXdr`
  (`executableOwner`, `tag`), new `SCValXdr.ExecutableTag` arm carrying an
  `SCString` (`SCV_EXECUTABLE_TAG`), and new `StellarValueExtXdr.ProposedValue`
  arm with `StellarValueProposedValueXdr` (`STELLAR_VALUE_EMPTY_TX_SET`).
  `Scv` gains `toExecutableTag` / `fromExecutableTag`, and smart-account ScMap
  key ordering compares `SCV_EXECUTABLE_TAG` values by content like `String`
  and `Symbol`. The new arms extend sealed classes, so a `when` over
  `SCValXdr`, `ContractExecutableXdr`, or `StellarValueExtXdr` without an
  `else` branch needs branches for them.

### Fixed
- SEP-45 and SEP-10 token submissions are never auto-retried. The default HTTP
  client retries on server errors, which resubmitted the one-time challenge:
  SEP-45 servers consume the challenge nonce on the first attempt, so the
  retry could never succeed and replaced the original error with a misleading
  "invalid nonce" rejection. Both token POSTs now disable retries at the
  request level (also effective on caller-supplied clients that install
  `HttpRequestRetry`); retrying requires a fresh challenge round via
  `jwtToken()`. Challenge requests keep their retries.
- `ContractClient.deploy` and `deployFromWasmId` load the returned client's
  spec from the uploaded code before deploying instead of reading back the
  instance entry the deployment just wrote. On a busy RPC, whose ledger-entry
  ingestion runs behind transaction status, that read could miss and a
  successful deployment surfaced as "Contract spec not found". Code without
  spec entries keeps the current error semantics through the forContract
  fallback. Constructor arguments that cannot be converted — the spec is
  unreadable or declares no `__constructor` — now raise before anything
  deploys; the arguments were previously discarded and the contract deployed
  without running its constructor.
- `ContractClient.deploy`, `install`, and `deployFromWasmId` raise
  `SendTransactionFailedException` when the network refuses a transaction at
  submission, carrying the status, the error result XDR with its parsed form,
  and any diagnostic events. A refused submission previously went undetected
  and the polling window reported the misleading status NOT_FOUND after three
  minutes. A DUPLICATE response is polled like a pending one, since it names a
  transaction the network already knows, so a resubmitted deployment that is
  still in flight reports its outcome. The exception's
  `assembledTransaction` property is now nullable, since these entry points
  submit without one.
- Contract-deployment salts now come from the platform CSPRNG
  (`secureRandomBytes`) instead of `kotlin.random.Random`. This covers
  `InvokeHostFunctionOperation.createContract` and the `ContractClient.deploy`
  and `ContractClient.deployFromWasmId` entry points, whose `salt` parameters
  defaulted to a non-cryptographic generator. The salt and the deployer address
  determine the deployed contract ID, so the address a deployment would claim
  was predictable.
- `Price.fromString` now reports values it cannot approximate. A value whose
  integer part exceeds `Int.MAX_VALUE` produced no fraction at all and surfaced
  as "Price denominator cannot be zero" from the constructor; it now throws
  `IllegalArgumentException` naming the value and the 32-bit limit.
- `Transaction.isSorobanTransaction` classifies by operation type only, matching
  its documented behavior and the Java, Python and JavaScript SDKs. A single
  classic operation with Soroban transaction data attached was reported as a
  Soroban transaction, so it passed the `assembleTransaction` guard whose own
  error message requires one `InvokeHostFunction`, `ExtendFootprintTTL` or
  `RestoreFootprint` operation, and the result paired a classic operation with
  Soroban resource data.
- The SEP-29 memo-required check now runs on transaction submission.
  `HorizonServer.submitTransaction` and `submitTransactionAsync` decode
  envelopes with the SDK's XDR types; the previous parser misread real
  envelopes and the check never fired. Muxed destinations remain exempt and
  fee-bump envelopes are inspected through their inner transaction. With the
  check active, submitting a memo-less transaction performs one Horizon
  account lookup per distinct destination unless `skipMemoRequiredCheck` is
  set.
- XDR decoding now rejects truncated and malformed input uniformly on every
  target. `XdrReader` performed no bounds checking on JavaScript and Native;
  on JavaScript, reads past the end of the buffer yielded undefined values, so
  malformed XDR (RPC responses, transaction envelopes, SEP-10 challenges,
  Soroban authorization entries) decoded into a bogus object instead of
  raising an error. The JVM reader failed, but with target-specific
  exceptions: `EOFException` on a truncated buffer, `NegativeArraySizeException`
  on a negative length prefix and `OutOfMemoryError` on a hostile one, because
  the length was used to allocate before being validated. All three targets now
  validate the remaining byte count before allocating and throw
  `IllegalArgumentException`, and reject negative length prefixes. On
  JavaScript this is a behavior change: code that previously received a
  silently decoded object from malformed XDR now sees an exception. On the JVM
  the exception type for malformed XDR changes.
- `RequestBuilder.buildUrl()` is idempotent. Repeated calls previously
  appended the path segments again, so every Horizon SSE reconnect targeted a
  duplicated path (`/transactions` became `/transactions/transactions`) and
  streams never recovered from a disconnect.
- `OZMultiSignerManager.multiSignerTransfer` validates the token contract
  address and the signer list before resolving token decimals, so invalid
  input fails fast instead of after a network round-trip.
- Soroban RPC responses that cannot be deserialized now raise
  `IllegalArgumentException` with the underlying cause, as documented. Ktor
  reports these failures as `ContentConvertException`, which was not being
  caught.
- SEP-10 reports a client-domain `stellar.toml` that lacks a `SIGNING_KEY` as
  such, instead of re-wrapping it as a stellar.toml load failure. The
  exception type is unchanged.
- SEP-10 `validateChallenge` verifies that the challenge transaction's source
  account is the server account, as SEP-10 requires. The check was missing, so
  a challenge sourced by any other account passed validation. A mismatch now
  raises the new `InvalidTransactionSourceAccountException`. A muxed source is
  rejected by the same comparison, since the server account is an ed25519
  account id.
- SEP-6 `patchTransaction` matches the specification. It targets
  `PATCH TRANSFER_SERVER/transactions/:id` rather than the singular
  `/transaction/:id`, and sends the updated fields nested under a
  `transaction` key rather than at the top level. A spec-conforming anchor
  does not serve the previous request shape.
- `AccountDataResponse.decodedString` raises `CharacterCodingException` on a
  data entry that is not valid UTF-8, and `decodedStringOrNull` returns null
  for one, as both were documented to do. Decoding accepted invalid sequences
  and substituted the Unicode replacement character, so binary data surfaced
  as mojibake instead of a detectable failure.
- The OpenZeppelin smart account kit reports a transaction as signed only when
  it produced a signature. Auth entries that are passed through unchanged
  (source-account credentials, or entries belonging to another contract) no
  longer cause the `TransactionSigned` event to name a credential, and no
  longer bump that credential's last-used timestamp.
- `OZRelayerClient` tolerates relayer responses whose fields carry an
  unexpected JSON shape. A non-primitive `success`, `error`, `hash`,
  `transactionId` or `status` raised `IllegalArgumentException` out of the
  response parser; such fields are now treated as absent and the call returns
  a failed `RelayerResponse` like every other malformed-response case.

## [1.10.0] - 2026-07-20

### Added
- **Constructor-time policies for smart accounts**: policies can now be
  installed on the default context rule at wallet creation.
  `OZSmartAccountConfig` gains `defaultPolicies`, and `createWallet` and
  `deployPendingCredential` gain an optional `policies` parameter that
  overrides the config default. The policy map is validated before the passkey
  ceremony starts, so an invalid configuration fails without leaving an
  orphaned credential. Constructor arguments are not part of the contract
  address preimage, so the derived wallet address is unchanged by the
  policies. Contract constraints are documented: constructor policies land on
  the default rule, so a spending-limit policy — which installs only on
  call-contract rules — cannot be installed at deploy time; a threshold must
  not exceed the signer count; and threshold 1 keeps a rule at 1-of-N as
  signers are added.
- **Contract error-code catalog**: `ContractErrorCodes` gains the full set of
  named constants for the smart-account contract's own error enum
  (`SmartAccountError`, codes 3000-3016; previously only five were exposed).
  `decode` resolves any known raw code — smart account, WebAuthn verifier,
  simple threshold, weighted threshold, or spending limit — into the new
  `OZContractError` (defining contract enum plus variant name), and
  `decodeFromMessage` resolves the first known error code inside a transaction
  failure message.
- **Client-side contract limits**: context-rule names (20 UTF-8 bytes) and
  external-signer key data (256 bytes) are validated before submission, and
  the per-rule policy limit (5) is enforced for constructor policies as well,
  so violations fail fast instead of on-chain. The limits are exposed as
  `OZConstants.MAX_NAME_SIZE`, `MAX_EXTERNAL_KEY_SIZE`, and `MAX_POLICIES`.

### Changed
- The default smart-account indexer endpoints for testnet and mainnet now
  point at the Mercury smart-account indexer (previously the SDF ecosystem
  workers endpoints). Consumers that set a custom indexer URL are unaffected.
- Smart-account indexer requests no longer send client-identification headers.
  Custom headers force a CORS preflight in browsers, and indexer providers
  only allowlist standard headers, which blocked every request from the web
  target.
- Coroutine cancellation now propagates out of SDK network calls instead of
  being swallowed or converted into error results.
- The new optional parameters change the JVM binary signatures of
  `createWallet`, `deployPendingCredential`, and the `OZSmartAccountConfig`
  constructor and its generated `copy()`.
- `OZPolicyManager.sortMapByKeyXdr` returns entries in the host's ScMap key
  order instead of XDR-byte order; consumer-built install-param maps sorted
  with it pick up the corrected ordering automatically.
- Updated XDR definitions to stellar-xdr `df0c200` (declaration reordering
  only; generated types unchanged apart from doc comments).
- Migrated the demo web apps to Vite 8 (Rolldown bundler) and removed the
  unused terser dependency.

### Fixed
- **Smart-account map-key ordering**: map keys in auth payloads and policy
  install parameters are now sorted in the Soroban host's content-wise key
  order. The previous length-major sort over XDR-encoded bytes produced
  orderings the host rejects, which failed authentication and constructor
  materialization for affected key sets.
- Smart-account, RPC, and FriendBot network boundaries no longer leak
  Kotlin/JS connectivity errors: relayer calls broke their documented no-throw
  contract, indexer and RPC failures escaped unwrapped, and a transient glitch
  aborted transaction polling. RPC connectivity errors now surface as
  `ConnectionErrorException`, indexer errors as `IndexerException`, relayer
  errors in the returned `RelayerResponse`, FriendBot funding failures as the
  documented `Exception`, and polling retries them.
- `SorobanServer.pollTransaction` now throws the last polling failure when
  every attempt fails; previously it crashed with a null-pointer error. A
  received response is still returned even if later attempts fail.
- Smart-account demo: the approval-inbox bell is disabled while the
  coordination server is unreachable and recovers automatically, an outage no
  longer freezes the app, and rapid repeated taps no longer corrupt the
  navigation stack. Editing a context rule offers signer selection based on
  the wallet's signer set, since a rule edit is authorized by the default rule
  rather than the edited rule's signers. During submission the add-signer and
  add-policy forms stay visible but disabled, and newly staged entries,
  validation errors, and results scroll into view.
- Horizon and SEP network boundaries no longer leak Kotlin/JS connectivity
  errors. On Kotlin/JS the HTTP engine reports a failed connection as a
  `kotlin.Error` ("Fail to fetch"), which is a `Throwable` but not an
  `Exception`, so it escaped the `catch (Exception)` blocks in the Horizon
  request builders, `HorizonServer` submit/POST paths, `Page.getNextPage`, the
  SSE stream loop, the SEP-10 (`WebAuth`) and SEP-45 (`WebAuthForContracts`)
  challenge and token calls, and `Sep31Service.fromDomain`. These boundaries now
  catch `Throwable` and surface the connectivity failure as the documented
  exception type (`ConnectionErrorException`, `ChallengeRequestException`,
  `TokenSubmissionException`, `Sep45ChallengeRequestException`,
  `Sep45TokenSubmissionException`, `Sep31ConfigurationException`, ...) on every
  platform. Coroutine cancellation and platform-fatal errors now propagate
  instead of being wrapped or swallowed. Behavior for `Exception`-typed failures
  on JVM and native is unchanged.

### Security
- XDR generator: xdrgen is consumed from the Soneso fork so concurrent-ruby
  resolves to >= 1.3.7 (GHSA-h8w8-99g7-qmvj and two further advisories);
  temporary until stellar/xdrgen#231 is merged.
- Demo web apps: updated vite past GHSA-fx2h-pf6j-xcff and
  GHSA-v6wh-96g9-6wx3; esbuild is no longer in the dependency tree
  (GHSA-g7r4-m6w7-qqqr). Development-only dependencies.

## [1.9.0] - 2026-07-14

### Added
- `GetHealthResponse` gains `latestLedgerCloseTime` and `oldestLedgerCloseTime` (`Long?`),
  the unix timestamps (seconds) at which the latest and oldest ledgers closed, returned by
  stellar-rpc v27.1.0+. On older servers the fields are `null`.
- **Spec-free contract invocation** (preparation for the upcoming community bindings
  generator, which is not yet released): `ContractClient` gains positional
  `invoke(functionName, parameters: List<SCValXdr>, ...)` and
  `buildInvoke(functionName, parameters: List<SCValXdr>, ...)` overloads that take
  pre-encoded XDR arguments and require no loaded `ContractSpec`. They replicate the full
  behavior of the Map-based overloads (build, simulate, read/write auto-detection,
  signer-required-for-write check, auto submit) minus the spec-driven argument conversion
  and method-name validation (an unknown function fails at simulation time instead of
  before the request). These are the entry points for generated contract clients, which
  encode and decode all values themselves.
- `ContractClient.forContractWithoutSpec(contractId, rpcUrl, network)`: a non-suspend
  factory that constructs a client without the network spec-load round-trip. The Map-based
  overloads and spec-backed helpers remain unavailable on such a client (they throw
  `IllegalStateException`); use the positional overloads instead.
- **Contract-binding fixtures and tests**: generated binding clients for the hello,
  auth, atomic-swap, and token demo contracts are checked in and exercised alongside their
  Map-based variants in the SorobanClient integration test, plus two purpose-built fixtures
  with unit and testnet integration tests — `BindingsSpecTestContract` (generated from the
  generator repository's reference contract, covering the entire contract-spec type surface)
  and `OptionShapesContract` (option values in nested positions and a Kotlin soft-keyword
  parameter name).
- `useUpgradedAuth` flag on `SorobanServer.simulateTransaction(...)`,
  `SorobanServer.prepareTransaction(...)`, `SimulateTransactionRequest`, and
  `ClientOptions`. When set, a supporting Protocol 27+ RPC returns `AddressV2`
  auth entries in recording modes; RPCs without support ignore the flag and
  return legacy entries. The flag is optional and defaults to omitted/absent, so
  the request wire shape is unchanged when it is not set.

### Changed
- The `com.ionspin.kotlin:bignum` dependency is now exposed via `api` (was
  `implementation`) in `commonMain`. The SDK's public surface and generated bindings return
  `com.ionspin.kotlin.bignum.integer.BigInteger`, so it must be visible transitively to
  consumers.
- The new optional parameters change the JVM binary signatures of
  `SorobanServer.simulateTransaction`, `SorobanServer.prepareTransaction`, and the
  `SimulateTransactionRequest` and `ClientOptions` constructors. Precompiled JVM
  consumers and positional calls that pass arguments after the new parameter fail
  loudly and need updating.
- Compatibility matrices regenerated; the Soroban RPC baseline moved to v27.1.1.
- Bumped pinned GitHub Actions via Dependabot: `actions/checkout` to v7.0.0,
  `actions/setup-java` to v5.4.0, and `codecov/codecov-action` to v7.0.0.

## [1.8.1] - 2026-06-29

### Added
- **Headless smart-account connect**: `connectToContract(contractId)` on the
  OpenZeppelin smart-account kit connects to a deployed account by contract
  address with no passkey. The connection is usable through the multi-signer /
  external-signer pipeline; single-passkey paths reject a headless connection.
  Adds the public `isHeadless` discriminator, the
  `SmartAccountEvent.HeadlessConnected` event, and
  `WalletException.HeadlessConnection` (error code 2004).
- Soroban-RPC-visibility polling for wallet auto-funding, replacing fixed delays.
- An agent-signer flow demo in the smart-account demo: delegate-to-agent plus an
  approval inbox, backed by a Ktor coordination server and a Kotlin reference
  agent.

### Changed
- The published `-javadoc.jar` is now empty (the Dokka HTML still deploys to
  GitHub Pages) to keep the Maven Central artifact size under the free threshold.

### Fixed
- The agent-skill API-reference generator now handles Kotlin nested block
  comments, so members declared after a KDoc containing an inner block comment
  are no longer dropped.

## [1.8.0] - 2026-06-19

### Added
- **Protocol 27 Soroban authorization arms (CAP-71)**: Soroban authorization
  credentials now have three address arms in `SorobanCredentialsXdr`: the legacy
  `Address` (`SOROBAN_CREDENTIALS_ADDRESS`), the address-bound `AddressV2`
  (`SOROBAN_CREDENTIALS_ADDRESS_V2`), and `AddressWithDelegates`
  (`SOROBAN_CREDENTIALS_ADDRESS_WITH_DELEGATES`), a recursive sorted
  delegate-signature tree. New XDR types: `SorobanAddressCredentialsWithDelegatesXdr`,
  `SorobanDelegateSignatureXdr`, and the `ENVELOPE_TYPE_SOROBAN_AUTHORIZATION_WITH_ADDRESS`
  preimage `HashIDPreimageSorobanAuthorizationWithAddressXdr`. The V2 and
  WITH_DELEGATES arms are valid only on Protocol 27+ networks; legacy `Address`
  remains the default and is fully valid everywhere.
- `Auth.AuthOptions` with `forAddress`: passing `AuthOptions(forAddress = ...)`
  to `Auth.authorizeEntry(...)` routes the signature to every node in the
  credential tree (top-level address or any delegate, at any depth) whose
  address matches. The default (`null`) signs the top-level address.
- `Auth.attachDelegates(entry, validUntilLedgerSeq, delegates)` builds an
  `AddressWithDelegates` entry from an `Address` or `AddressV2` entry, sorting
  and validating the delegate tree. `DelegateDescriptor` describes a delegate
  node (address, optional signature, nested delegates).
- `Auth.authorizeInvocation(...)` gained an `authV2: Boolean = false` flag that
  emits `AddressV2` credentials instead of the legacy `Address` arm.

### Changed
- `AssembledTransaction.needsNonInvokerSigningBy()` and `signAuthEntries()` are
  arm-aware: they walk the delegate tree depth-first and report or sign matching
  delegate nodes as well as the top-level address. A delegates-only entry whose
  top-level signature stays void but whose delegate nodes are all signed is
  treated as fully signed.
- SEP-45 (`WebAuthForContracts`) verifies and signs challenge entries across all
  three credential arms, selecting the matching hash preimage automatically. No
  API change for callers.
- Smart-account and OpenZeppelin signing paths select the correct preimage per
  credential arm. No API change for callers.
- The new optional parameters change the JVM binary signatures of
  `Auth.authorizeEntry` and `Auth.authorizeInvocation`: callers using named
  arguments are source-compatible but need a recompile; precompiled JVM consumers
  and positional calls that pass arguments after the new parameter fail loudly
  and need updating.
- `SorobanCredentialsXdr` and `HashIDPreimageXdr` gain new sealed arms, and
  `SorobanCredentialsTypeXdr` and `EnvelopeTypeXdr` gain new entries. Code with
  an exhaustive `when` over any of these public types must add branches for the
  new Protocol 27 arms (or an `else`) to compile.
- Compatibility matrices regenerated against Horizon v27.0.0 and Soroban RPC
  v27.0.0. The RPC `simulateTransaction` `useUpgradedAuth` parameter is
  intentionally not yet implemented; server-side support has not shipped.

### Fixed
- `AccountResponse.lastModifiedTime` is now nullable, fixing Horizon account
  parsing when the field is absent (#39).

## [1.7.1] - 2026-06-13

### Added
- **Configurable token decimals for smart accounts**: `transfer`,
  `multiSignerTransfer`, and spending limit amounts accept a `decimals`
  parameter. Transfers fetch the token's on-chain `decimals()` when not
  specified (`fetchTokenDecimals` is public); spending limits default to 7.
  `amountToBaseUnits` is available for manual conversions.
- `OZExternalSignerManager` query surface: `get`, `hasSigners`, and
  `hasWalletAdapter`.
- `OZSmartAccountKit.getDeployer()` is now public;
  `SmartAccountBuilders.getPublicKeyFromSigner` was added.
- Typed context type builders (`createDefaultContextType`,
  `createCallContractContextType`, `createCreateContractContextType`) and
  typed policy install params (`PolicyInstallParams` with public `toScVal()`)
  with a matching `addPolicy` overload.

### Changed
- Amount validation is stricter: amounts with more fractional digits than the
  token's decimals are rejected instead of silently rounded, and invalid
  amounts throw `ValidationException.InvalidAmount` instead of
  `IllegalArgumentException`.
- The new optional `decimals` parameter changes the JVM binary signatures of
  `transfer`, `multiSignerTransfer`, and `addSpendingLimit`: callers using
  named arguments are source-compatible but need a recompile; precompiled JVM
  consumers and positional calls that pass arguments after the new parameter
  fail loudly and need updating.
- Smart account docs and skill references corrected: platform setup
  instructions (Android Digital Asset Links, macOS libsodium linking, iOS
  package source), configuration snippets, stale conceptual descriptions, and
  throws documentation; trimmed redundant content.
- Smart account demo: the macOS app is aligned with the Compose UI (in-place
  policy editing, cross-rule signer reuse, validation parity, shared view
  components).

### Deprecated
- `SmartAccountBuilders.describeSignerType`; map signer types to display
  labels in your app.

### Removed
- The non-functional external wallet connection persistence:
  `WalletConnectionStorage`, `ExternalWalletAdapter.reconnect`,
  `OZExternalSignerManager.addFromWallet` / `restoreConnections`, and the
  `walletConnectionStorage` constructor parameter. The kit never wired
  connection storage, so the reconnect path was unreachable.
- The orphan policy param builders from `SmartAccountBuilders`
  (`createThresholdParams`, `createWeightedThresholdParams`,
  `createSpendingLimitParams`); use `PolicyInstallParams` instead.

### Fixed
- `OZSmartAccountKit.close()` now clears in-memory external signer secrets,
  closes the relayer HTTP client, and removes event listeners.
- `InMemoryStorageAdapter.clear()` also clears the stored session.
- Smart account demo, all platforms: weighted-threshold weight prefill for
  account signers, pending-list deployments provision XLM and demo tokens,
  pending credential delete failures are surfaced, allowance fetch failures
  are logged. Context rule edits submit removals before additions, fixing
  contract errors when replacing signers or policies in one edit.

## [1.7.0] - 2026-06-12

Published to Maven Central with the same content as 1.7.1, which followed the
next morning; the changes are listed under 1.7.1. There is no git tag for
1.7.0.

## [1.6.1] - 2026-05-29

### Added
- **Ed25519 external signers for OZ smart accounts**: `SelectedSigner.Ed25519`
  adds a third multi-signer kind alongside passkey and wallet (G-address)
  signers. An Ed25519 signer can sign two ways: an in-memory raw seed
  registered at runtime via `kit.externalSigners.addEd25519FromRawKey(...)`,
  or a pluggable `OZExternalEd25519SignerAdapter` (hardware wallet, HSM, or
  remote signing service) supplied at kit construction via
  `config.externalEd25519Adapter`. Usable wherever `selectedSigners` is
  accepted — `multiSignerTransfer`, `multiSignerContractCall`,
  `multiSignerExecuteAndSubmit`, and context-rule operations
  (`addContextRule` / `removeContextRule` / `updateName` / `updateValidUntil`).
- `OZSmartAccountKit.externalSigners` — the kit-owned `OZExternalSignerManager`
  fronting all external (non-passkey) signers. Exposes `addFromSecret` /
  `addEd25519FromRawKey` to register in-memory keys at runtime and `canSignFor` /
  `canSignEd25519For` to check signing capability before a multi-signer ceremony.
- `OZSmartAccountConfig.externalEd25519Adapter` — the Ed25519 adapter input,
  the symmetric sibling of `externalWallet`.

### Changed
- External (non-passkey) signing is unified behind the kit-owned
  `OZExternalSignerManager` (`kit.externalSigners`): the multi-signer pipeline
  resolves and signs both wallet (G-address) and Ed25519 signers through it.
  Each kind offers two custody models — a config-injected adapter
  (`config.externalWallet` / `config.externalEd25519Adapter`) or an in-memory
  key registered at runtime. Wallet signing behaviour is unchanged and
  `config.externalWallet` continues to work exactly as before; this release is
  additive and backwards compatible with 1.6.0.

## [1.6.0] - 2026-05-20

### Added
- **SEP-31 (Cross-Border Payments)**: Sending Anchor side. `Sep31Service`
  exposes service discovery via `stellar.toml`, payment initiation,
  lifecycle tracking, and signed status callback registration. Wraps the
  five HTTP endpoints (`GET /info`, `POST /transactions`,
  `GET /transactions/:id`, `PUT /transactions/:id/callback`,
  `PATCH /transactions/:id`) with typed request/response classes
  (`Sep31InfoResponse`, `Sep31ReceiveAssetInfo`, `Sep31Sep12TypesInfo`,
  `Sep31PostTransactionsRequest`, `Sep31PostTransactionsResponse`,
  `Sep31TransactionResponse`, `Sep31TransactionStatus`, `Sep31FeeDetails`,
  `Sep31FeeDetailsDetails`, `Sep31Refunds`, `Sep31RefundPayment`) and a
  typed exception hierarchy rooted at `Sep31Exception`. Integrates with
  SEP-10 (JWT auth), SEP-12 (KYC), and optional SEP-38 (firm quotes).
  User-facing guide at `docs/sep/sep-31.md`; agent skill reference at
  `skills/kmp-stellar-sdk/references/sep-31.md`.
- `com.soneso.stellar.sdk.sep.common.CallbackSignatureVerifier` — shared
  callback signature verifier covering SEP-12 and SEP-31. Construct one
  instance per registered callback URL. Returns a sealed `Result`
  (`Valid` / `Stale(ageSeconds)` / `SignatureMismatch` / `MalformedHeader`
  / `MissingHeader`) so callers can distinguish replay from forgery in
  logs. Enforces HTTPS (loopback-only HTTP exception), pins host from the
  registered URL with port stripped, and applies a two-sided freshness
  check (defends against future-dated forgery as well as replay).
- SEP-31 documentation references the shared verifier directly instead of
  inline verification snippets.

### Changed
- **SEP-1 `StellarToml.fromDomain`**: the HTTPS-only invariant is relaxed
  to allow HTTP for loopback authorities (`localhost`, `127.0.0.1`, `[::1]`).
  All other hosts still require HTTPS. This enables local-development
  workflows against an Anchor Platform instance without a TLS cert.
- **SEP-10 integration test**: migrated the client-domain signer used by
  the integration test from `server-signer.replit.app` to
  `testsigner.stellargate.com` (source: `Soneso/go-server-signer`). No
  production code changes; the two local-signing variants
  (`testClientDomainAuthentication`, `testLocalClientDomainSigningDelegate`)
  were dropped in favour of the remote-delegate test that already covers
  the full client-domain path.

### Deprecated
- `com.soneso.stellar.sdk.sep.sep12.CallbackSignatureVerifier` is
  deprecated. Use `com.soneso.stellar.sdk.sep.common.CallbackSignatureVerifier`
  instead. The shim is functionally equivalent (bit-for-bit observable
  behaviour preserved via internal compatibility flags) and is scheduled
  for removal in version 1.8.0, or no earlier than 90 days after the
  1.6.0 release date, whichever is later.

## [1.5.1] - 2026-04-28

### Changed
- **Smart-account connect: cascade order improved** (#24): The connection cascade now runs storage → derivation → indexer (was storage → indexer → derivation). When a passkey is registered as a signer on multiple smart accounts, multi-result indexer responses surface as the new `ConnectWalletResult.Ambiguous(candidates)` arm so the caller can let the user pick. Previously the indexer's first result (lex-first by contract address) was picked, with no signal that the choice was ambiguous.
- **Breaking change** (#24): `ConnectWalletResult` is now a sealed type with `Connected` and `Ambiguous` arms. Direct field access (`result.contractId`) becomes a `when` switch.
- **Breaking change** (#23): XDR constructor signatures changed for the five types affected by the discriminant fix — `TransactionResultResultXdr.Results`, `InnerResultPair`, `BucketEntryXdr.LiveEntry`, `ManageOfferSuccessResultOfferXdr.Offer`, `SCErrorXdr.Code` now take `discriminant` as the first constructor argument. High-level helper users (Horizon, RPC, `AssembledTransaction`, `ContractClient`) are unaffected.

### Fixed
- **XDR generator multi-case discriminant collapse** (#23): XDR unions where multiple discriminant cases shared one non-void payload were generated with the discriminant hardcoded to the first case. As a result `txFAILED` round-tripped as `txSUCCESS`, and all `SCError` types collapsed to `SCE_WASM_VM` (though the error code was correct). High-level helpers (Horizon `successful`, RPC `status`, `AssembledTransaction`, `ContractClient`) flow through JSON and were not affected. The bug surfaced for code that decoded `TransactionResultResultXdr.discriminant` directly or read Soroban contract errors via `Scv.fromError()` / `ContractSpec.scValToNative()`.
- **Smart-account connect: FAILED-status credentials** (#24): A credential whose deployment previously failed silently connected to a non-existent contract. It now throws with a message pointing the user at `deployPendingCredential()` for retry.
- **Smart-account connect: transport-error masking** (#24): RPC and indexer transport errors propagate as their original types instead of being laundered as "contract not found." Callers can now distinguish "contract is not on-chain" from "the lookup itself failed."
- **Smart-account indexer JSON parsing** (#24): `OZIndexerClient` data classes (`CredentialLookupResponse`, `AddressLookupResponse`, `ContractDetailsResponse`) expected snake_case top-level fields, but the hosted indexer returns camelCase top-level keys (with snake_case for inner fields). Removed the incorrect `@SerialName` annotations on top-level fields. The previous cascade ordering swallowed the deserialization failure silently; the new ordering surfaced it.
- **Test stability**: `testStoredCredential_equality` no longer flakes on slow JVM runners. Pinned `createdAt` explicitly in the test (the default `currentTimeMillis()` could produce different values for back-to-back constructions).

## [1.5.0] - 2026-04-14

### Changed
- **Smart Accounts: Cross-device passkey authentication**: Replace `allowCredentialIds: List<ByteArray>?` with `allowCredentials: List<AllowCredential>?` in `WebAuthnProvider.authenticate()`. The new `AllowCredential` data class pairs credential IDs with transport hints (e.g., "internal", "hybrid"), enabling browsers and OS credential managers to offer QR code scanning for cross-device authentication.
- **Breaking change**: `WebAuthnProvider.authenticate()` parameter renamed and retyped. Use `AllowCredential.fromIds()` to migrate existing `List<ByteArray>` values.

### Added
- `AllowCredential` data class with `id`, `transports`, and `fromId()`/`fromIds()` factory methods
- `SelectedSigner.Passkey.transports` field for multi-signer cross-device flows
- Transport hints propagated through all SDK call sites (`OZWalletOperations`, `OZTransactionOperations`, `OZMultiSignerManager`)
- 22 unit tests for `AllowCredential`

### Fixed
- JS Node CI: Exclude `org.nodejs` and `com.yarnpkg` groups from JetBrains Compose Maven repository to prevent build failures when the repository returns 503
- iOS demo app: Pre-build script conditionally builds for device or simulator based on target platform

## [1.4.0] - 2026-04-08

### Added
- **OpenZeppelin Smart Accounts**: SDK support for the [OpenZeppelin smart account contracts](https://github.com/OpenZeppelin/stellar-contracts) on Soroban
  - `OZSmartAccountKit` as the main entry point for wallet creation, connection, and management
  - WebAuthn passkey authentication across all platforms (Android, iOS, macOS, web)
  - Multi-signer support with delegated and external signers
  - Context rule management (Default, CallContract, CreateContract)
  - Policy management (simple threshold, weighted threshold, spending limit)
  - Token transfers and generic contract calls with single and multi-signer authorization
  - Relayer integration for fee-sponsored transactions
  - Indexer integration for credential-to-contract address lookup (testnet and mainnet defaults)
  - Platform-specific storage adapters (EncryptedSharedPreferences, Keychain, UserDefaults, IndexedDB, LocalStorage)
  - Platform-specific WebAuthn providers (CredentialManager, ASAuthorization, navigator.credentials)
  - Documentation in `docs/smart-accounts/`

- **Smart Account Demo App**: Compose Multiplatform demo with native macOS SwiftUI support
  - Wallet creation and connection with passkey registration
  - Token transfers (XLM and custom tokens) with single and multi-signer flows
  - Context rule creation, editing, and removal
  - Policy configuration (threshold, weighted threshold, spending limit)
  - Token approval (SEP-41 allowance)
  - Runs on Android, iOS, macOS, desktop (JVM), and web

## [1.3.1] - 2026-04-03

### Fixed
- Allow lowercase letters (a-z) in asset codes, matching JS and Python Stellar SDK validation (fixes #14)

## [1.3.0] - 2026-02-14

### Added
- **SEP-2 (Federation Protocol)**: Resolve human-readable Stellar addresses (e.g., `bob*stellar.org`) to account IDs and reverse-lookup accounts to addresses
  - `FederationService` with `fromDomain()` factory and 4 query methods: `resolveStellarAddress()`, `resolveAccountId()`, `resolveTransactionId()`, `resolveForward()`
  - `FederationResponse` data class with account ID, memo, memo type, and stellar address
  - 4 typed exceptions for invalid addresses, missing federation servers, and malformed responses
  - Unit tests with MockEngine and integration test against live federation server
  - Documentation in `docs/sep/sep-02.md`

- **SEP-30 (Account Recovery)**: Multi-party account recovery using alternative authentication methods (email, phone, Stellar address)
  - `Sep30Service` with all 6 spec endpoints: register, update identities, sign transaction, account details, delete, list accounts
  - 9 data model classes with JSON serialization/deserialization
  - 7 typed exceptions mapping HTTP status codes (400, 401, 404, 409, unknown, malformed 200)
  - 83 unit tests covering response parsing, exceptions, and service operations
  - Documentation in `docs/sep/sep-30.md`

- **SEP-53 (Sign and Verify Messages)**: Off-chain message signing and verification using Ed25519 keypairs
  - `signMessage()` and `verifySignedMessage()` methods on `KeyPair`
  - Domain-separated signing using SEP-53 payload format (36-byte prefix + SHA-256 hash)
  - Unit tests with known test vectors
  - Documentation in `docs/sep/sep-53.md`

- **SEP Compatibility Matrix Automation**: 3-stage Python pipeline for generating field-by-field coverage reports
  - `sep_parser.py` - Fetches and parses SEP specifications from GitHub
  - `sep_analyzer.py` - Scans SDK Kotlin source and maps spec fields to implementation
  - `generate_sep_comparison.py` - Compares definitions against implementation and generates markdown matrices
  - `run_sep_analysis.py` - Orchestrator for all implemented SEPs

## [1.2.1] - 2026-02-11

### Added
- **SEP-8 (Regulated Assets)**: Production-ready client for assets requiring issuer approval before transactions can be submitted
  - `Sep08Service` class with service discovery and approval server interaction:
    - `fromDomain()` - Initialize from issuer's stellar.toml configuration
    - `postTransaction()` - Submit transactions to the approval server for regulatory approval
    - `postAction()` - Complete required user actions (e.g., KYC verification)
    - `authorizationRequired()` - Check if issuer has authorization required/revocable flags set
    - `regulatedAssets` - Discover regulated assets and their approval server URLs
  - `Sep08PostTransactionResponse` sealed class with 5 response types:
    - `Success` - Transaction approved, ready for submission
    - `Revised` - Transaction modified by approval server (e.g., additional operations added)
    - `Pending` - Approval server needs more time; resubmit after timeout
    - `ActionRequired` - User must complete an action (e.g., KYC) before approval
    - `Rejected` - Transaction rejected with reason
  - `Sep08PostActionResponse` sealed class with 2 response types:
    - `Done` - Action completed, transaction approved
    - `NextUrl` - Additional action required at a new URL
  - `RegulatedAsset` data class with asset code, issuer, approval server URL, and approval criteria
  - 4 exception types:
    - `Sep08Exception` - Base exception
    - `Sep08IncompleteInitDataException` - Missing network/Horizon configuration
    - `Sep08InvalidTransactionResponseException` - Malformed approval server response
    - `Sep08InvalidActionResponseException` - Malformed action URL response
  - 95 unit tests + 13 integration tests against live testnet
  - Documentation in `docs/sep/sep-08.md`
  - SEP-8 compatibility matrix showing 100% feature coverage (22/22 features)

### Removed
- Removed `testDeploySACWithSourceAccount` integration test. The test used `CONTRACT_ID_PREIMAGE_FROM_ADDRESS` with `CONTRACT_EXECUTABLE_STELLAR_ASSET`, a combination no longer accepted by the network. SAC deployment via `CONTRACT_ID_PREIMAGE_FROM_ASSET` (tested in `testSACWithAsset`) remains the correct approach.

## [1.2.0] - 2026-02-04

### Added
- **SEP-5 (Key Derivation Methods for Stellar Keys)**: HD wallet support for deriving multiple Stellar accounts from a single mnemonic phrase
  - `Mnemonic` class with BIP-39 mnemonic generation and SLIP-0010 key derivation:
    - `generate12/15/18/21/24WordsMnemonic()` - Generate mnemonics with varying entropy
    - `from()` - Create Mnemonic instance from phrase with optional passphrase
    - `fromEntropy()` - Create from raw entropy bytes
    - `fromBip39Seed()` / `fromBip39HexSeed()` - Create from pre-computed seed
    - `getKeyPair()` / `getAccountId()` - Derive Stellar accounts at index
    - `getPrivateKey()` / `getPublicKey()` - Get raw key bytes
    - `validate()` - Validate mnemonic phrase and checksum
    - `detectLanguage()` - Auto-detect mnemonic language
    - `close()` - Zero internal seed data for security
  - `MnemonicLanguage` enum with 9 BIP-39 languages:
    - English, Japanese, Korean, Spanish, Chinese Simplified, Chinese Traditional, French, Italian, Malay
  - `MnemonicStrength` enum for word count selection (128-256 bits entropy)
  - `MnemonicUtils` low-level utilities for advanced use cases
  - Exception classes: `InvalidMnemonicException`, `InvalidChecksumException`, `InvalidWordException`, `InvalidEntropyException`, `InvalidPathException`
  - Platform-specific crypto implementations:
    - JVM: BouncyCastle for PBKDF2-HMAC-SHA512
    - JS: libsodium-wrappers-sumo
    - Native: libsodium via C interop
  - 182 unit tests including all 5 official SEP-5 test vectors
  - Documentation in `docs/sep/sep-05.md`
  - SEP-5 compatibility matrix showing 100% feature coverage (31/31 features)

## [1.1.0] - 2026-02-03

### Added
- **Test Infrastructure**: Code coverage tooling and CI workflow improvements
  - Kover plugin for JVM code coverage with HTML and XML reports
  - Codecov integration with coverage badge in README
  - CI workflow: JVM tests across JDK 17/21/25 (push + PR), JS Node tests (push + PR), macOS native tests (PR only)
  - Integration test exclusion via `-PexcludeIntegrationTests` flag
  - Real wall-clock delay utilities (`platformDelay()`, `realDelay()`) for integration tests
  - Test reorganization: Split `commonTest` into `unitTests/` and `integrationTests/` directories
- **Unit Tests**: 133 new unit test files (~3,984 tests across 5 platforms)
  - Coverage includes: crypto, StrKey, KeyPair, transactions, operations, assets, accounts, memos, Horizon request builders, Horizon response deserialization, all operation response types, all effect types, Soroban RPC, contract client, assembled transactions, SEP-1/6/9/10/12/24/38/45, XDR round-trips

### Fixed
- **BigInteger two's complement (JS & Native)**: `bigIntegerToBytesSigned()` used magnitude-only encoding instead of proper two's complement. Negative Int128/Int256 values were silently corrupted on JS and Native targets. JVM was unaffected.
- **Native empty data crypto**: SHA-256 of empty data crashed (invalid assertion); Ed25519 sign/verify of empty data crashed (`addressOf(0)` on empty ByteArray)
- **SorobanServer.pollTransaction()**: Added `withContext(Dispatchers.Default)` for real wall-clock delay during polling, fixing too-fast polling on JS and Native

### Changed
- **JVM Target**: Bumped from Java 11 to Java 17 (required by Android AGP 8.x and Gradle 8+)

## [1.0.0] - 2026-01-15

### Added
- **SEP-45 (Web Authentication for Contract Accounts)**: Production-ready client for authenticating Soroban smart contract accounts
  - `WebAuthForContracts` class with challenge-response authentication flow:
    - `fromDomain()` - Initialize from stellar.toml SEP-45 configuration
    - `jwtToken()` - Complete authentication flow and receive JWT token
    - `getChallenge()` - Request authorization entries from server
    - `validateChallenge()` - Validate server challenge (13 security checks)
    - `signAuthorizationEntries()` - Sign entries with keypair(s)
    - `sendSignedChallenge()` - Submit signed entries for JWT
    - `decodeAuthorizationEntries()` / `encodeAuthorizationEntries()` - XDR utilities
  - `Sep45AuthToken` class with JWT parsing and claim extraction:
    - Extracts `account`, `issuedAt`, `expiresAt`, `issuer`, `clientDomain`
    - `isExpired()` method for token validation
  - `Sep45ClientDomainSigningDelegate` interface for remote signing:
    - String-based API (base64 XDR) optimized for HTTP remote signing
  - `Sep45ChallengeResponse` and `Sep45TokenResponse` data classes
  - 22 exception types with sealed hierarchy:
    - `Sep45Exception` base class
    - `Sep45ChallengeValidationException` sealed class with 12 specific validation exceptions
    - Request/response exceptions for HTTP errors
  - 13 security validation checks matching SEP-45 specification
  - Server signature verification using authorization preimage hash
  - Multi-signature support for contract authentication
  - Client domain verification with remote signing delegate
  - 161 unit tests + 2 integration tests against live testnet
  - Documentation in `docs/sep/sep-45.md` with usage examples
  - SEP-45 compatibility matrix showing 100% feature coverage (35/35 features)

### Documentation
- Added SEP-45 Web Authentication for Contract Accounts guide
- Added SEP-0045 compatibility matrix
- Updated README and CLAUDE.md with SEP-45 support
- Updated SEP README with SEP-45 entry

## [0.9.0] - 2026-01-14

### Added
- **SEP-6 (Deposit and Withdrawal API)**: Production-ready client for programmatic anchor transfers
  - `Sep06Service` class with nine API endpoints:
    - `info()` - Discover anchor capabilities and supported assets
    - `deposit()` - Initiate programmatic deposit
    - `depositExchange()` - Deposit with SEP-38 asset conversion
    - `withdraw()` - Initiate programmatic withdrawal
    - `withdrawExchange()` - Withdrawal with SEP-38 asset conversion
    - `fee()` - Query deposit/withdrawal fees (deprecated endpoint)
    - `transactions()` - Retrieve transaction history with pagination
    - `transaction()` - Get single transaction by ID
    - `patchTransaction()` - Update transaction with additional info
  - 8 request data classes:
    - `Sep06DepositRequest`, `Sep06DepositExchangeRequest`
    - `Sep06WithdrawRequest`, `Sep06WithdrawExchangeRequest`
    - `Sep06TransactionsRequest`, `Sep06TransactionRequest`
    - `Sep06FeeRequest`, `Sep06PatchTransactionRequest`
  - 23 response/data classes including:
    - `Sep06InfoResponse`, `Sep06DepositResponse`, `Sep06WithdrawResponse`
    - `Sep06Transaction` with all 35 SEP-6 fields
    - `Sep06FeeDetails`, `Sep06Refunds`, `Sep06FeatureFlags`
  - `Sep06TransactionStatus` enum with 17 statuses and helper methods (`isTerminal()`, `isError()`, `isPending()`)
  - `Sep06TransactionKind` enum with 4 kinds and helper methods (`isDeposit()`, `isWithdrawal()`, `isExchange()`)
  - 7 exception types for error handling:
    - `Sep06AuthenticationRequiredException` - JWT token required (403)
    - `Sep06CustomerInformationNeededException` - SEP-12 KYC required (403)
    - `Sep06CustomerInformationStatusException` - KYC pending/denied (403)
    - `Sep06InvalidRequestException` - Invalid request parameters (400)
    - `Sep06TransactionNotFoundException` - Transaction not found (404)
    - `Sep06ServerErrorException` - Server-side errors (500+)
    - `Sep06Exception` - Base exception for general errors
  - SEP-10 JWT authentication for all endpoints
  - SEP-38 quote integration for exchange operations
  - SEP-12 KYC integration via customer info exceptions
  - Claimable balance support for deposits
  - Callback notification support via `onChangeCallback` parameter
  - Refund tracking with payment breakdowns
  - 93 unit tests + 12 integration tests against live testnet
  - Documentation in `docs/sep/sep-06.md` with usage examples
  - SEP-6 compatibility matrix showing 100% API coverage (95/95 fields)

### Documentation
- Added SEP-6 Deposit and Withdrawal API guide
- Added SEP-0006 compatibility matrix
- Updated README and CLAUDE.md with SEP-6 support

## [0.8.0] - 2026-01-14

### Added
- **SEP-24 (Hosted Deposit and Withdrawal)**: Production-ready client for interactive anchor transfers
  - `Sep24Service` class with seven API endpoints:
    - `info()` - Discover anchor capabilities and supported assets
    - `deposit()` - Initiate interactive deposit flow
    - `withdraw()` - Initiate interactive withdrawal flow
    - `fee()` - Query deposit/withdrawal fees (deprecated endpoint)
    - `transactions()` - Retrieve transaction history
    - `transaction()` - Get single transaction details
    - `pollTransaction()` - Poll transaction until terminal status with configurable intervals
  - 5 request data classes:
    - `Sep24DepositRequest`, `Sep24WithdrawRequest`
    - `Sep24FeeRequest`, `Sep24TransactionsRequest`, `Sep24TransactionRequest`
  - 13 response/data classes:
    - `Sep24InfoResponse`, `Sep24AssetInfo`, `Sep24FeeEndpointInfo`, `Sep24Features`
    - `Sep24InteractiveResponse`, `Sep24FeeResponse`
    - `Sep24TransactionResponse`, `Sep24TransactionsResponse`, `Sep24Transaction`
    - `Sep24FeeDetails`, `Sep24FeeDetail`, `Sep24Refunds`, `Sep24RefundPayment`
  - `Sep24TransactionStatus` enum with 16 statuses including terminal states
  - 5 exception types for error handling:
    - `Sep24AuthenticationRequiredException` - JWT token required (403)
    - `Sep24InvalidRequestException` - Invalid request parameters (400)
    - `Sep24ServerErrorException` - Server-side errors (500+)
    - `Sep24TransactionNotFoundException` - Transaction not found (404)
    - `Sep24Exception` - Base exception for general errors
  - SEP-10 JWT authentication for all endpoints
  - SEP-38 quote integration for cross-asset transfers
  - Support for KYC fields (SEP-9) in deposit/withdraw requests
  - Transaction polling with callbacks for status changes
  - Claimable balance support for deposits
  - Refund tracking with payment breakdowns
  - 38 unit tests + 9 integration tests against live testnet
  - Documentation in `docs/sep/sep-24.md` with usage examples
  - SEP-24 compatibility matrix showing 100% API coverage (128/128 fields)

### Documentation
- Added SEP-24 Hosted Deposit and Withdrawal guide
- Added SEP-0024 compatibility matrix
- Updated SEP README with SEP-24 entry

## [0.7.0] - 2025-12-17

### Added
- **SEP-38 (Anchor RFQ API)**: Production-ready client for anchor price quotes and exchange rate discovery
  - `QuoteService` class with five API endpoints:
    - `info()` - Discover supported assets and delivery methods
    - `prices()` - Get all available exchange prices for an asset
    - `price()` - Get indicative price for a specific asset pair
    - `postQuote()` - Request a firm quote with guaranteed rate
    - `getQuote()` - Retrieve an existing quote by ID
  - 12 data model classes for requests and responses:
    - `Sep38InfoResponse`, `Sep38PricesResponse`, `Sep38PriceResponse`
    - `Sep38QuoteRequest`, `Sep38QuoteResponse`
    - `Sep38Asset`, `Sep38BuyAsset`, `Sep38SellAsset`
    - `Sep38DeliveryMethod`, `Sep38Fee`, `Sep38FeeDetail`
  - 5 exception types for error handling:
    - `Sep38BadRequestException` - Invalid request parameters (400)
    - `Sep38PermissionDeniedException` - Authentication failure (403)
    - `Sep38NotFoundException` - Quote not found (404)
    - `Sep38UnknownResponseException` - Unexpected response codes
    - `Sep38Exception` - Base exception for general errors
  - SEP-10 JWT authentication for firm quotes
  - Service discovery via stellar.toml (ANCHOR_QUOTE_SERVER)
  - Support for multiple asset identification formats (stellar, iso4217, etc.)
  - Context-aware quoting for SEP-6, SEP-24, and SEP-31 integrations
  - Delivery method filtering for buy/sell operations
  - Detailed fee breakdowns with individual fee components
  - 48 unit tests + 9 integration tests against live testnet
  - Documentation in `docs/sep/sep-38.md` with usage examples
  - SEP-38 compatibility matrix showing 100% API coverage (63/63 fields)

### Documentation
- Added SEP-38 Anchor RFQ API guide with price discovery and firm quote examples
- Added SEP-0038 compatibility matrix

## [0.6.0] - 2025-12-09

### Added
- **SEP-09 (Standard KYC Fields)**: Type-safe data classes for standardized KYC information
  - `NaturalPersonKYCFields` - 34 fields for individual customer data (name, address, documents, etc.)
  - `OrganizationKYCFields` - 17 fields for business customer data with automatic field prefixing
  - `FinancialAccountKYCFields` - 14 fields for bank account information
  - `CardKYCFields` - 11 fields for payment card data with automatic field prefixing
  - `StandardKYCFields` - Composite class combining all field types
  - `LocalDate` for date fields, `ByteArray` for binary data (photos, documents)
  - 128 unit tests covering all field types and edge cases
  - Documentation in `docs/sep/sep-09.md` with usage examples
  - SEP-09 compatibility matrix showing 100% field coverage

- **SEP-12 (KYC API)**: Production-ready client for anchor KYC services
  - `KYCService` class with seven API endpoints:
    - `getCustomer()` - Retrieve customer status and required fields
    - `putCustomer()` - Submit or update customer information
    - `putCustomerVerification()` - Submit verification codes
    - `deleteCustomer()` - Request customer data deletion
    - `getCustomerFiles()` - List uploaded files
    - `putCustomerCallback()` - Register status change callbacks
  - SEP-10 JWT authentication integrated across all endpoints
  - Multipart/form-data support for file uploads (photos, documents)
  - Text fields sent before binary data per specification
  - `CallbackSignatureVerifier` for webhook signature validation
  - Six exception types for granular error handling:
    - `CustomerNotFoundException` - Customer record not found
    - `CustomerAlreadyExistsException` - Duplicate customer registration
    - `InvalidFieldException` - Field validation errors with details
    - `FileTooLargeException` - File size limit exceeded
    - `UnauthorizedException` - Authentication failures
    - `KYCException` - Base exception for other errors
  - Support for standard accounts (G...) and muxed accounts (M...)
  - 105 unit tests + 13 integration tests against live Stellar testnet
  - Documentation in `docs/sep/sep-12.md` with usage examples
  - SEP-12 compatibility matrix showing 100% API coverage

### Documentation
- Added SEP-09 Standard KYC Fields guide with data class examples
- Added SEP-12 KYC API guide with authentication and file upload examples
- Added SEP-0009 and SEP-0012 compatibility matrices
- Updated all compatibility matrices to version 0.6.0
- Updated README with SEP-09 and SEP-12 links

## [0.5.1] - 2025-11-25

### Added
- **SEP-10 (Stellar Web Authentication)**: Production-ready client-side implementation for secure authentication with Stellar anchors and services
  - `WebAuth` class with high-level `jwtToken()` API and low-level methods
  - `AuthToken` class for JWT parsing with property-style API (account, memo, jti, isExpired, etc.)
  - All 13 SEP-10 validation checks implemented correctly
  - Support for standard accounts (G...), muxed accounts (M...), and memo IDs
  - Client domain verification with `ClientDomainSigningDelegate` support
  - Multi-signature transaction signing with signature preservation
  - 115+ test cases (108 unit tests + 4 integration tests + 3 signature reordering tests)
  - 18 exception types with security warnings
  - Integration tests against live Stellar testnet anchor
  - Documentation in `docs/sep/sep-10.md` with usage examples
  - SEP-10 compatibility matrix showing 100% implementation coverage

### Changed
- **Dependencies**: Major version upgrades for improved performance and modern features
  - Ktor 2.3.8 → 3.3.2 (90%+ I/O performance improvement)
  - kotlinx-coroutines 1.8.0 → 1.10.2
  - kotlinx-serialization 1.6.3 → 1.9.0
  - bignum 0.3.9 → 0.3.10

### Fixed
- Ktor HttpTimeout deprecation warnings (INFINITE_TIMEOUT_MS in SSE streams)
- SEP compatibility matrix formatting (metadata fields now appear on separate lines on GitHub)

### Documentation
- Added SEP-10 Web Authentication guide with authentication examples
- Added SEP-0010 compatibility matrix
- Updated all compatibility matrices to version 0.5.1

## [0.4.0] - 2025-11-14

### Added
- **SEP-1 (Stellar TOML)**: Complete implementation with 71 fields across 5 data classes (GeneralInformation, Documentation, PointOfContact, Currency, Validator)
  - `StellarToml.fromDomain()` - Fetch stellar.toml from domains
  - `StellarToml.parse()` - Parse stellar.toml from string
  - `StellarToml.currencyFromUrl()` - Load external currency TOML files
  - Custom TOML parser with error correction
  - 33 tests including integration tests with real-world stellar.toml files (stellar.org, testanchor.stellar.org, circle.com, stellar.moneygram.com)
  - Documentation in `docs/sep/sep-01.md` with 7 usage examples
- **Infrastructure**: GitHub Pages deployment with automated Dokka API documentation generation

### Changed
- **Demo App**: Performance improvements with memoized form validation and smart auto-scroll (v1.3.0)
- **Documentation**: Major accuracy improvements across all platform guides and getting started materials
  - Fixed SDK class/property names and removed hypothetical code examples
  - Consolidated duplicate content and improved navigation structure
  - Added documentation strategy guide defining core principles and guidelines

### Fixed
- **GitHub Pages**: Fixed landing page redirect and Dokka V2 workflow configuration
- **Build**: Resolved Gradle wrapper jar tracking and gitignore rule ordering issues

### Documentation
- Complete documentation overhaul with enhanced accuracy and organization
- Added `docs/documentation-strategy.md` with core principles and quality guidelines
- Enhanced compatibility reports with conditional gaps section
- Updated demo app documentation with screenshots for all platforms

### Infrastructure
- Automated API documentation deployment via GitHub Pages
- Removed build artifacts from repository and updated gitignore rules

## [0.3.0] - 2025-11-08

### Added
- **Horizon API**: Added missing parameters to match official Horizon specification (improved API coverage)
- **Demo App**: Added Invoke Token Contract demo showcasing token interaction
- **Demo App**: Added Info screen with centralized version display and auto-scroll functionality
- **Type Conversion**: Complete scValToNative implementation with error and contract instance support
- **Contract Spec**: Complete SCSpecType support in ContractSpec for all Soroban types
- **Demo App**: Modernized UI with complete redesign and comprehensive app icons for all platforms

### Changed
- **Demo App**: Refactored macOS demo app with updated documentation for 11 demo features
- **Documentation**: Updated for accuracy and conciseness across all docs

### Fixed
- **Web App**: Fixed WASM loading for production deployments
- **RPC**: Fixed getEvents RPC implementation to match Stellar RPC specification

## [0.2.1] - 2025-10-25

### Fixed
- **Maven Publishing**: Repository URLs now correctly point to `https://github.com/Soneso/kmp-stellar-sdk` (previously pointed to incorrect repository `stellar-kotlin-multiplatform-sdk`)
- **Maven Publishing**: Package description updated to "Kotlin Multiplatform Stellar SDK"
- **Documentation**: Removed broken links to non-existent documentation files (docs/testing.md, docs/features.md, docs/platforms.md)
- **Documentation**: Updated Platform Guide link to point to correct docs/platforms/ directory
- **macOS Setup**: Corrected macOS demo app setup instructions to require `brew install libsodium`

### Changed
- **Documentation**: Removed beta status warnings from README to reflect production-ready status
- **Documentation**: Added standard Apache License warranty notice

## [0.2.0] - 2025-10-24

### Breaking Changes - ContractClient API Simplification

#### Removed
- `ContractClient.withoutSpec()` factory method - ContractClient now always requires a contract spec. For low-level contract interaction without a spec, use `SorobanServer` + `TransactionBuilder` directly.
- `ContractClient.invokeWithXdr()` method - Replaced by `buildInvoke()` with ergonomic Map-based arguments

#### Changed
- **Renamed**: `ContractClient.fromNetwork()` → `ContractClient.forContract()`
  - **Rationale**: "forContract" better emphasizes creating a client FOR a contract, not loading FROM network
  - **Migration**: Simple find-and-replace across your codebase

#### Added
- `ContractClient.buildInvoke()` - New method for manual transaction control
  - **Primary use case**: Multi-signature workflows where multiple parties need to sign authorization entries before submission
  - **Arguments**: Takes `Map<String, Any?>` (beginner-friendly) instead of `List<SCValXdr>` (XDR types)
  - **Returns**: `AssembledTransaction` for manual signing and submission
  - **Other use cases**: Adding memos, custom preconditions, simulation inspection, time bounds
  - **Example**:
    ```kotlin
    val assembled = client.buildInvoke<String>(
        functionName = "transfer",
        arguments = mapOf("from" to addr1, "to" to addr2, "amount" to 1000)
    )

    // Detect who needs to sign
    val whoNeedsToSign = assembled.needsNonInvokerSigningBy()
    if (whoNeedsToSign.contains(account1Id)) {
        assembled.signAuthEntries(account1Keypair)
    }

    val result = assembled.signAndSubmit(signer)
    ```

#### Migration Guide

**Factory Method Rename**:
```kotlin
// OLD (0.1.0-beta.1)
val client = ContractClient.fromNetwork(contractId, rpcUrl, Network.TESTNET)

// NEW (0.2.0+)
val client = ContractClient.forContract(contractId, rpcUrl, Network.TESTNET)
```

**Manual Transaction Control**:
```kotlin
// OLD (0.1.0-beta.1) - XDR-based
val xdrArgs = client.funcArgsToXdrSCValues("transfer", listOf(...))
val assembled = client.invokeWithXdr("transfer", xdrArgs)

// NEW (0.2.0+) - Map-based
val assembled = client.buildInvoke<T>(
    functionName = "transfer",
    arguments = mapOf("from" to addr1, "to" to addr2, "amount" to 1000)
)
```

**No-Spec Mode Removed**:
```kotlin
// OLD (0.1.0-beta.1)
val client = ContractClient.withoutSpec(contractId, rpcUrl, Network.TESTNET)

// NEW (0.2.0+) - Use low-level APIs instead
// ContractClient now always requires a spec
// For no-spec scenarios, use SorobanServer + TransactionBuilder directly
```

---

## [0.1.0-beta.1] - 2025-10-23

### Initial Beta Release

This is the first beta release of the Stellar SDK for Kotlin Multiplatform. The SDK provides comprehensive functionality for building Stellar applications across JVM, iOS, macOS, and JavaScript platforms.

**Status**: BETA - Not recommended for production use yet. API may change in subsequent beta releases.

### Platform Support

#### Supported Platforms
- **JVM**: Android API 24+ and Server applications (Java 11+)
- **iOS**: iOS 14.0+ (iosX64, iosArm64, iosSimulatorArm64)
- **macOS**: macOS 11.0+ (macosX64, macosArm64)
- **JavaScript**: Browser (WebAssembly) and Node.js 14+

### Features

#### Core Cryptography
- Ed25519 keypair generation, signing, and verification
- Production-ready crypto libraries on all platforms:
  - JVM: BouncyCastle (bcprov-jdk18on:1.78)
  - iOS/macOS: libsodium (native C interop)
  - JavaScript: libsodium-wrappers-sumo (WebAssembly)
- Constant-time operations for timing attack protection
- Comprehensive input validation and error handling
- Async API using Kotlin suspend functions for proper cross-platform support

#### StrKey Encoding
- Support for all Stellar address formats:
  - Ed25519 public keys (G... addresses)
  - Ed25519 secret seeds (S... seeds)
  - Muxed accounts (M... addresses)
  - Contract addresses (C... addresses)
- CRC16-XModem checksum validation
- Platform-optimized Base32 encoding

#### Transaction Building
- `TransactionBuilder` with fluent API
- `FeeBumpTransactionBuilder` for fee bump transactions
- All 27 Stellar operations implemented
- Memo support (none, text, ID, hash, return)
- Time bounds and ledger bounds
- Transaction preconditions (min sequence, sequence age/gap, extra signers)
- Multi-signature support
- Soroban transaction data (resource limits, footprint)
- XDR serialization/deserialization

#### Operations (All 27)
**Account Operations**:
- CreateAccount, AccountMerge, BumpSequence, SetOptions, ManageData

**Payment Operations**:
- Payment, PathPaymentStrictReceive, PathPaymentStrictSend

**Asset Operations**:
- ChangeTrust, AllowTrust, SetTrustLineFlags

**Trading Operations**:
- ManageSellOffer, ManageBuyOffer, CreatePassiveSellOffer

**Claimable Balance Operations**:
- CreateClaimableBalance, ClaimClaimableBalance, ClawbackClaimableBalance

**Liquidity Pool Operations**:
- LiquidityPoolDeposit, LiquidityPoolWithdraw

**Sponsorship Operations**:
- BeginSponsoringFutureReserves, EndSponsoringFutureReserves, RevokeSponsorship

**Clawback Operations**:
- Clawback

**Soroban Operations**:
- InvokeHostFunction, ExtendFootprintTTL, RestoreFootprint

**Deprecated Operations**:
- Inflation (protocol 12 deprecated, but supported for compatibility)

#### Assets & Accounts
- AssetTypeNative (XLM/Lumens)
- AssetTypeCreditAlphaNum4 (1-4 character asset codes)
- AssetTypeCreditAlphaNum12 (5-12 character asset codes)
- Asset parsing from canonical strings ("CODE:ISSUER")
- Contract ID derivation for Stellar Asset Contracts (SAC)
- Muxed accounts with ID support
- Account management with automatic sequence number handling

#### Horizon API Client
- Comprehensive REST API coverage
- Request builders for all endpoints:
  - Accounts (details, data entries, balances)
  - Assets (list, search, filter)
  - Claimable Balances (query, filter by sponsor/claimant/asset)
  - Effects (all 60+ effect types, filtering, streaming)
  - Ledgers (list, details, operations, transactions)
  - Liquidity Pools (list, details, operations, trades)
  - Offers (list by account, order books)
  - Operations (all 27 operation types, filtering, streaming)
  - Payments (payment filtering, streaming)
  - Trades (trade history, filtering, aggregations)
  - Transactions (submit, query, filter)
  - Paths (strict send, strict receive path finding)
  - Fee Stats (network fee statistics)
  - Health (server health monitoring)
  - Root (server information)
- Server-Sent Events (SSE) streaming support
- Automatic retries and error handling
- SEP-29 account memo validation (AccountRequiresMemoException)
- Cursor-based pagination
- Order (asc/desc) and limit parameter support

#### Soroban Smart Contracts

**High-Level API**:
- `ContractClient` with dual-mode interaction:
  - Beginner API: `invoke()` with Map<String, Any?> arguments
  - Power API: `invokeWithXdr()` with List<SCValXdr> for manual control (deprecated in 0.2.0, replaced by `buildInvoke()`)
- Factory methods: `fromNetwork()` loads contract spec (renamed to `forContract()` in 0.2.0), `withoutSpec()` for manual mode (removed in 0.2.0)
- Type conversion helpers:
  - `funcArgsToXdrSCValues()` - Convert native types to XDR
  - `funcResToNative()` - Convert XDR results to native types
- Smart contract deployment:
  - One-step: `deploy()` with Map-based constructor args
  - Two-step: `install()` + `deployFromWasmId()` for WASM reuse
- `AssembledTransaction` for full transaction lifecycle
- Type-safe generic results with custom parsers
- Automatic simulation and resource estimation
- Auto-execution: Read calls return results, write calls auto-sign and submit
- Read-only vs write call detection via auth entries

**Authorization**:
- Sign Soroban authorization entries (Auth class)
- Build authorization entries from scratch
- Custom Signer interface support
- Network replay protection
- Signature verification
- Auto-authorization for invoker
- Custom authorization handling for complex scenarios

**Contract Operations**:
- Contract invocation (InvokeHostFunctionOperation)
- WASM upload and contract deployment
- State restoration when expired
- Footprint TTL extension
- Transaction polling with exponential backoff

**RPC Client** (`SorobanServer`):
- Full Soroban RPC API coverage
- Transaction simulation
- Event queries and filtering
- Ledger and contract data retrieval
- Network information queries
- Health monitoring

**Contract Spec & Parsing**:
- ContractSpec parsing from XDR
- WASM analysis and metadata extraction
- Function signature detection
- Type parsing and validation

**Exception Handling** (10 types):
- ContractException (base)
- SimulationFailedException
- SendTransactionFailedException
- TransactionFailedException
- TransactionStillPendingException
- ExpiredStateException
- RestorationFailureException
- NotYetSimulatedException
- NeedsMoreSignaturesException
- NoSignatureNeededException

#### XDR System
- Complete XDR type system (470+ types)
- XDR serialization/deserialization
- Type-safe XDR unions and enums
- XDR validation

#### Scval (Smart Contract Values)
- Type conversions to/from SCValXdr
- Support for all Soroban types
- Address, symbol, bytes, numbers, vectors, maps
- Type validation and error handling

#### Utility Features
- Network support (TESTNET, PUBLIC, custom networks)
- FriendBot integration for testnet account funding
- Comprehensive error handling throughout

### Demo Application

Comprehensive multi-platform demo application showcasing SDK functionality:

**Platforms**:
- Android (Jetpack Compose)
- iOS (SwiftUI wrapper for Compose Multiplatform)
- macOS (Native SwiftUI)
- Desktop (JVM Compose)
- Web (Kotlin/JS with Compose, Vite dev server)

**Features** (10 comprehensive demos):
1. Key Generation - Generate and manage Ed25519 keypairs
2. Fund Testnet Account - Get free test XLM from Friendbot
3. Fetch Account Details - Retrieve account information from Horizon
4. Trust Asset - Establish trustlines for issued assets
5. Send Payment - Transfer XLM and issued assets
6. Fetch Transaction Details - View transaction operations and events
7. Fetch Smart Contract Details - Parse and inspect Soroban contracts
8. Deploy Smart Contract - Deploy Soroban WASM contracts to testnet
9. Invoke Hello World Contract - Simple contract invocation with result parsing
10. Invoke Auth Contract - Dynamic authorization handling

**Architecture**:
- 95% code sharing (Compose UI + business logic in commonMain)
- Real Stellar testnet integration
- Production-ready patterns and best practices

### Dependencies

**Common**:
- kotlinx-serialization: 1.6.3
- kotlinx-coroutines: 1.8.0
- kotlinx-datetime: 0.7.1
- ktor-client-core: 2.3.8
- bignum: 0.3.9

**JVM**:
- BouncyCastle: 1.78
- Apache Commons Codec: 1.16.1

**JavaScript**:
- libsodium-wrappers-sumo: 0.7.13 (via npm)

**Native (iOS/macOS)**:
- libsodium (via C interop)
- ktor-client-darwin: 2.3.8

### Testing

- Comprehensive test coverage across all platforms
- Unit tests for all core functionality
- Integration tests against live Stellar Testnet
- Contract client integration tests
- Platform-specific test suites (JVM, JS Node, JS Browser, Native)

### Documentation

- Comprehensive README with quick start guide
- Getting Started guide
- Features guide with examples
- Platform-specific setup guide
- Testing guide
- Architecture documentation (CLAUDE.md)
- Demo app documentation
- Horizon API compatibility matrix
- Soroban RPC compatibility matrix

### Known Limitations

1. **JavaScript Testing**: Running all test classes together currently hangs due to Kotlin/JS test bundling limitations. Individual test classes work perfectly. Workaround: Run tests with `--tests` filter or individually.

2. **iOS x86_64 Tests**: Disabled because libsodium.a only includes ARM64 architecture. x86_64 simulators are rare with Apple Silicon.

3. **Production Readiness**: This is a beta release. While comprehensive testing has been performed, we recommend additional testing before production use. API may change in subsequent beta releases.

### Breaking Changes

None (initial release).

### Migration Guide

None (initial release).

### Contributors

Built with Claude Code - AI-powered development assistant.

### Acknowledgments

- Inspired by the [Java Stellar SDK](https://github.com/stellar/java-stellar-sdk)
- Uses production cryptography from BouncyCastle and libsodium
- Built with Kotlin Multiplatform, Ktor, and Compose Multiplatform

---

[0.1.0-beta.1]: https://github.com/Soneso/kmp-stellar-sdk/releases/tag/v0.1.0-beta.1
