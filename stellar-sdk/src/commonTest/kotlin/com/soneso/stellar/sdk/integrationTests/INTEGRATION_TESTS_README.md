# Integration tests

These tests show that the SDK works with the live services of the Stellar test network (testnet): Horizon, the RPC, anchors, and smart account wallets. CI excludes them, so run them before a change to code that talks to Horizon or the RPC.

## Run the tests

One class, here `NetworkStateIntegrationTest`, on the JVM, on Node, and on macOS:

```sh
./gradlew :stellar-sdk:jvmTest --rerun --no-daemon --tests 'com.soneso.stellar.sdk.integrationTests.NetworkStateIntegrationTest'
./gradlew :stellar-sdk:jsNodeTest --rerun --no-daemon --tests 'com.soneso.stellar.sdk.integrationTests.NetworkStateIntegrationTest.*'
./gradlew :stellar-sdk:macosArm64Test --rerun --no-daemon --tests 'com.soneso.stellar.sdk.integrationTests.NetworkStateIntegrationTest.*'
```

All classes, with the same filter for each of the three tasks:

```sh
./gradlew :stellar-sdk:jvmTest --rerun --no-daemon --tests 'com.soneso.stellar.sdk.integrationTests.*'
```

- Leave out `-PexcludeIntegrationTests`, which removes these tests from the run.
- The filter takes the full class name, with the subpackage for contracts (`contract`) and SEPs (such as `sep.sep10`). On Node and macOS, `.*` follows the class name.
- A filter that matches no test fails on the JVM, but passes on Node and macOS. The number of tests that ran is in the report of the task, `stellar-sdk/build/reports/tests/<task>/index.html`.
- A run of all classes on the JVM takes about 50 minutes, plus the time that `OZIndexedWalletsIntegrationTest` waits for the indexer.
- The iOS simulator can't run these tests, because it rejects the certificate chain of testnet.

The tests use Horizon, the RPC, and Friendbot, which funds the accounts. Some classes need other services too:

| Classes | Other services |
|---|---|
| SEP-6, SEP-10, SEP-12, SEP-24, SEP-31, SEP-38, SEP-45 | The test anchor `testanchor.stellar.org` |
| SEP-10, SEP-45 | The client-signing service `testsigner.stellargate.com` |
| SEP-1, SEP-2 | `soneso.com`, and for SEP-2 also `stellarid.io` |
| `OZWalletIntegrationTest`, `OZIndexedWalletsIntegrationTest` | The relayer, which limits the number of submissions |
| `OZIndexerIntegrationTest`, `OZIndexedWalletsIntegrationTest` | The wallet indexer |

The indexer can take over an hour to list a new wallet. Only `OZIndexedWalletsIntegrationTest` waits for that.

## Write a test

`AssetsIntegrationTest.kt` is a short example. The rules:

- Run the body in `liveTest`, or in `horizonTest`, `sorobanTest`, or `sorobanAndHorizonTest`, which also open and close the server clients. All four run the body in real time. Inside `runTest` alone, a `delay` returns at once, so a loop that polls a server gives up before the network has done anything.
- Return the result of that function from the test: `fun testName() = horizonTest(3.minutes) { server -> ... }`. Node waits only for a returned result.
- Give each test new accounts: `fundedKeyPairs(2, horizon = server)` funds two at the same time and waits until Horizon serves them. Pass every server the test reads from, the RPC as `rpc`.
- Set a time limit well over 90 seconds for a test that funds accounts. `fundedKeyPairs` gives up 90 seconds after Friendbot has answered and then names the server that failed. A shorter limit ends the test before that.
- Confirm a transaction before you read its effect. Horizon and the RPC show a new ledger at different times, so use the helpers that wait for it, such as `readIngested` for Horizon and `awaitLedger` for the RPC.
- Close each contract client and smart account kit that the test opens: a client with `closedWith`, a kit with `withKit` or `use`.
- Compare with exact expected values.
- Never write a secret seed into a message or the output.

The helpers are in these files:

| File | Content |
|---|---|
| `TestUtils.kt` | `liveTest` and the funding of accounts |
| `HorizonTestSupport.kt` | Submitting transactions to Horizon and reading what they changed |
| `SorobanTestSupport.kt` | Deploying contracts, sending transactions to the RPC, and waiting for their ledger |
| `OZTestnetSupport.kt` | Smart account wallets: their contracts on testnet, the relayer, and the indexer |
| `SoftwareP256WebAuthnProvider.kt` | A passkey authenticator in software |
| `sep/AnchorTestSupport.kt` | Login at the test anchor and the client-signing service |
