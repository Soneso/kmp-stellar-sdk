# Release Notes - Version 1.22.0

**Version 1.22.0 is for apps that follow Horizon streams, submit contract calls, or work with anchors.** Two changes are breaking; see "When you update".

### Streams report each failed connection

When a connection of a Horizon stream fails, `onFailure` is now called once, and the next attempt follows after 3 seconds or more. In 1.21.0, some failures were not reported, and a request that Horizon refused with status 429 was repeated almost at once.

A connection without new records stays open for 75 seconds; in 1.21.0, it was 15. So a stream that starts at `now` is less likely to miss its first record between two connections. If your app needs every record, start at a saved paging token. Streams also run on Node.js.

### Contract calls on a busy network

If you call contracts with `ContractClient` or `AssembledTransaction` and the RPC server answers `TRY_AGAIN_LATER`, your app gets a `SendTransactionFailedException`. Call `submit()` or `signAndSubmit()` of the same `AssembledTransaction` again after a short wait, and the SDK sends the transaction again. In 1.21.0, the second call sent nothing. If the server answers `DUPLICATE`, the network already has the transaction, and the SDK waits for its result. In 1.21.0, it threw an exception.

The transaction that restores archived data before such a call offers the `baseFee` your app set in `ClientOptions`. In 1.21.0, it always offered 100 stroops, so a restore can cost more if your `baseFee` is higher.

### Anchors and logins

- With SEP-6, `fundingMethods` of an asset lists the ways a user can pay or be paid, such as `SEPA` or `cash`. Send the chosen one as `fundingMethod` of the deposit or withdrawal request; a withdrawal still requires `type` too.
- With SEP-24, `feeDetails.breakdown` also holds the single fees that an anchor sends as `details`, as the Anchor Platform does.
- A SEP-10 login at a server for several domains uses the domain you passed to `WebAuth.fromDomain`. In 1.21.0, such a login could fail unless you also passed `homeDomain`.
- When an anchor refuses the first request of a SEP-45 login, `Sep45ChallengeRequestException.errorMessage` is the text of its error, no longer the whole JSON.

On JVM and Android, uploads over a slow connection, such as the photo of an ID, no longer keep a CPU core busy.

### When you update

The two breaking changes:

- If your Kotlin code has a `when` over `Sep06TransactionStatus` without `else`, add a branch for `ON_HOLD`: the anchor holds the transfer for additional checks.
- If your Swift or Java code calls `WebAuthForContracts.fromDomain`, pass the new parameter `sorobanRpcUrl`: the URL of your RPC server, or `nil` or `null` on testnet.

These cases compile as before, but can need a change:

- If your app opens a new stream in `onFailure`, remove that code. The stream reconnects by itself, so close it there only to end it.
- If your Kotlin app logs in with SEP-45 outside testnet and passes signers, pass `sorobanRpcUrl` to `fromDomain` or `signatureExpirationLedger` to `jwtToken`. Without them, the login throws an `IllegalArgumentException`.
- If your app encodes the name of an account's data entry for `accountData`, such as `my%20key`, pass the plain name.
- If your app runs on JavaScript and catches `Error` when an anchor cannot be reached, catch `Exception`.

The [CHANGELOG](https://github.com/Soneso/kmp-stellar-sdk/blob/v1.22.0/CHANGELOG.md) lists every change.

### Compatibility

- Kotlin 2.2 or later
- JVM: Java 17 or later
- Android: minimum SDK 24 (Android 7.0), compile SDK 34 or later
- Maven: `com.soneso.stellar:stellar-sdk:1.22.0`
- Horizon v30.0.1 and stellar-rpc v30.0.1, the versions the [compatibility matrices](https://github.com/Soneso/kmp-stellar-sdk/tree/v1.22.0/compatibility) check the SDK against

### Security

On JVM and Android, the SDK brings Bouncy Castle 1.87, which fixes several published vulnerabilities. The SDK's own calls do not reach the affected code.

No Dependabot alert was open in the repository when 1.22.0 was released.
