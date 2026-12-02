# Integration Tests README

This directory contains integration tests for the KMP Stellar SDK that verify functionality against live Stellar networks (testnet/futurenet).

## Overview

Integration tests are different from unit tests:
- **Unit tests**: Fast, isolated, test individual components with mocked dependencies
- **Integration tests**: Slower, require network access, test real interactions with Stellar networks

## Test Files

### AccountIntegrationTest.kt

Tests for account-related operations:

| Test | Description | Operations Tested |
|------|-------------|-------------------|
| `testSetAccountOptions` | Set account thresholds, signers, flags, home domain | SetOptions |
| `testFindAccountsForAsset` | Create accounts and trustlines, query by asset | CreateAccount, ChangeTrust |
| `testAccountMerge` | Merge two accounts | AccountMerge |
| `testAccountMergeMuxedAccounts` | Merge accounts using muxed account IDs | AccountMerge (with M... addresses) |
| `testBumpSequence` | Bump account sequence number | BumpSequence |
| `testManageData` | Set and delete account data entries | ManageData |
| `testMuxedAccountIdParsing` | Parse M... addresses | N/A (unit test) |
| `testAccountDataEndpoint` | Retrieve account data via endpoint | AccountData API |
| `testStreamTransactionsForAccount` | Stream transactions for an account | Transaction streaming |

### AMMIntegrationTest.kt

Tests for failed liquidity-pool operation responses:

| Test | Description | Operations Tested |
|------|-------------|-------------------|
| `testFailedPoolOperationsWithUnknownReserveAssets` | Verify underfunded deposit and withdrawal results; read null reserve assets, requested amounts, zero received amounts and deposit shares, and requested withdrawal shares | LiquidityPoolDeposit, LiquidityPoolWithdraw |

### ClaimableBalanceIntegrationTest.kt

Tests for claimable balance operations:

| Test | Description | Operations Tested |
|------|-------------|-------------------|
| `testClaimableBalance` | Complete claimable balance workflow with complex predicates | CreateClaimableBalance, ClaimClaimableBalance |

**Test Details**: `testClaimableBalance`
- Creates claimable balance with two claimants
- First claimant: Unconditional predicate
- Second claimant: Complex nested predicate (And, Or, Not, BeforeAbsoluteTime, BeforeRelativeTime)
- Tests StrKey encoding/decoding for claimable balance IDs (hex ↔ B... format)
- Queries claimable balances by claimant
- Claims the balance
- Verifies all operations and effects

**Predicate Structure**:
```kotlin
predicateA = BeforeRelativeTime(100)
predicateB = BeforeAbsoluteTime(1634000400)
predicateC = Not(predicateA)
predicateD = And(predicateC, predicateB)
predicateE = BeforeAbsoluteTime(1601671345)
predicateF = Or(predicateD, predicateE)
```

### ContractClientIntegrationTest.kt

Tests for Soroban smart contract interactions:
- Contract deployment
- Contract invocation
- Authorization handling
- Transaction simulation and submission

See `contract/INTEGRATION_TESTS_README.md` for details.

### PaymentsIntegrationTest.kt

Tests for payment preconditions in Horizon responses:

| Test | Description | Operations Tested |
|------|-------------|-------------------|
| `testSendNativePaymentWithPreconditions` | Read zero ledger and time minima and null unbounded maxima; verify the destination balance and sequence fields | Payment, transaction preconditions |

### SACClientIntegrationTest.kt

Tests for the Stellar Asset Contract (SAC) client `SACClient` against live testnet, in the
`contract/` directory (package `com.soneso.stellar.sdk.integrationTests.contract`):

| Test | Description | Key Features Tested |
|------|-------------|---------------------|
| `testSacClient` | Deploys the SAC of a new `TEST` asset, reads and transfers it, and reads the XLM SAC | `InvokeHostFunctionOperation.createStellarAssetContract`, `ContractClient.forContract` on a SAC, read-only `balance`/`decimals`/`name`/`symbol`, `transferAndSubmit`, transfer to a muxed account (M...), non-invoker authorization |
| `testTransferToMuxedContract` | Transfers to a muxed contract (W...) address | `to_muxed_id` in the `transfer` event, balance of a contract (C...) holder; needs protocol 30 |
| `testProtocolGate` | Checks the protocol gate offline on mocked `getLatestLedger` answers | `networkProtocolAtLeast` with protocol 30, 29, and an answer without `protocolVersion` |

**Setup**: each network test funds an issuer and two holders, A and B, with
`fundTestAccountAndAwaitVisibility`. One issuer transaction gives A and B a trustline to
`TEST`, an issuer transaction deploys the SAC (its created contract id must equal
`Asset.getContractId`), and a classic payment gives A 1000 TEST.

**`testSacClient` Details**:
- `ContractClient.forContract` on the SAC id returns the 17 functions of the embedded spec
- A read-only client reads A's balance of 10,000,000,000 base units, 7 decimals, the name
  `TEST:<issuer>`, and the symbol `TEST`
- A sends 100 TEST to B with `transferAndSubmit`
- A sends 25 TEST to a muxed account of B: the `transfer` event names B's G address and
  carries `amount` and `to_muxed_id` in its data
- With the issuer as the source, A authorizes a transfer of 10.5 TEST through
  `needsNonInvokerSigningBy()` and `signAuthEntries()`
- The XLM SAC has the testnet contract id, 7 decimals, and the name and symbol `native`

**Protocol 30 gate**: `testTransferToMuxedContract` calls `networkProtocolAtLeast(sorobanServer, 30)`
before it funds an account. On a network below protocol 30 it prints that muxed contract
destinations need protocol 30 and returns; a failed `getLatestLedger` request or an answer
without `protocolVersion` fails the test. `testProtocolGate` checks protocol versions 29 and 30
and a response without `protocolVersion`, without a network.

**Timeout**: 600 seconds per network test, for three funded accounts

**Prerequisites**: Network connectivity to Stellar testnet Horizon and Soroban RPC servers

### TestUtils.kt

`fundTestAccountAndAwaitVisibility` funds a test account and returns only once the endpoints the
test uses can serve it. Pass the server instance(s) the test already holds:

```kotlin
// Horizon-flow test
fundTestAccountAndAwaitVisibility(keypair.getAccountId(), horizon = horizonServer)

// Soroban-flow test
fundTestAccountAndAwaitVisibility(keypair.getAccountId(), rpc = sorobanServer)

// Test that holds no server instance: the helper builds and closes its own RPC client
fundTestAccountAndAwaitVisibility(keypair.getAccountId(), rpcUrl = rpcUrl)

// Futurenet instead of testnet
fundTestAccountAndAwaitVisibility(keypair.getAccountId(), horizon = horizonServer, useFuturenet = true)
```

A Friendbot success does not mean the account can be served. Horizon and Soroban RPC ingest
ledgers independently, either can trail Friendbot by tens of seconds under load, and both answer
from replicas that disagree while ingestion converges. The helper therefore requires three
consecutive rounds in which every endpoint passed to it serves the account, and gives up after a
90-second budget with a message naming each endpoint's last failure.

The same file provides `realDelay`, which waits in real wall-clock time. `runTest` uses virtual
time, so a plain `delay()` is skipped.

### SorobanIntegrationTest.kt

Tests for Soroban RPC server operations against live testnet:

| Test | Description | RPC Methods Tested |
|------|-------------|-------------------|
| `testServerHealth` | Server health check and ledger retention | getHealth |
| `testServerVersionInfo` | RPC server version information | getVersionInfo |
| `testServerFeeStats` | Fee statistics for Soroban operations | getFeeStats |
| `testNetworkRequest` | Network configuration and passphrase | getNetwork |
| `testGetLatestLedger` | Latest ledger information | getLatestLedger |
| `testServerGetTransactions` | Transaction history queries with pagination | getTransactions |
| `testBasicGetLedgersWithLimit` | Basic getLedgers request with pagination limit | getLedgers |
| `testGetLedgersPaginationWithCursor` | Cursor-based pagination for ledgers | getLedgers |
| `testGetLedgersSequenceOrdering` | Verifies ledgers are returned in ascending order | getLedgers |
| `testGetLedgersWithoutPagination` | getLedgers with default pagination | getLedgers |
| `testGetLedgersWithDifferentLimits` | Tests various pagination limits | getLedgers |
| `testGetLedgersValidatesAllFields` | Validation of every response field | getLedgers |
| `testGetLedgersErrorHandlingInvalidStartLedger` | Error handling for invalid parameters | getLedgers |
| `testGetLedgersWithRecentLedger` | Retrieves very recent ledger data | getLedgers |
| `testUploadContract` | Upload Soroban contract WASM | simulateTransaction, sendTransaction |
| `testCreateContract` | Deploy Soroban contract instance | simulateTransaction, sendTransaction |
| `testInvokeContract` | Invoke Soroban contract function | simulateTransaction, sendTransaction |
| `testGetLedgerEntries` | Retrieve ledger entries by key | getLedgerEntries |
| `testEvents` | Contract events emission and querying | getEvents |
| `testSACWithAsset` | Deploy Stellar Asset Contract (custom asset) | simulateTransaction, sendTransaction |

**GetLedgers Test Suite Details**:

1. **testBasicGetLedgersWithLimit**: Tests basic ledger retrieval with pagination, validates response structure (cursor, timestamps, ledger info with hash/sequence/XDR)
2. **testGetLedgersPaginationWithCursor**: Validates cursor-based pagination where startLedger is omitted when using cursor
3. **testGetLedgersSequenceOrdering**: Ensures ledgers are returned in ascending sequence order for blockchain continuity
4. **testGetLedgersWithoutPagination**: Tests that pagination is optional and server provides sensible defaults
5. **testGetLedgersWithDifferentLimits**: Verifies pagination limit parameter works for various values (1, 10)
6. **testGetLedgersValidatesAllFields**: Validation of all response fields (top-level and ledger info)
7. **testGetLedgersErrorHandlingInvalidStartLedger**: Tests graceful error handling for invalid start ledger (future ledger)
8. **testGetLedgersWithRecentLedger**: Validates retrieval of very recent ledger data for real-time applications

**Reference**: All getLedgers tests ported from Flutter SDK's `soroban_test.dart` (lines 1047-1345)

**Soroban Contract Workflow Tests**:

The contract tests demonstrate the complete Soroban smart contract lifecycle:

- **Upload**: Load WASM from resources → simulate → sign → submit → poll → extract WASM ID
- **Deploy**: Create contract from WASM ID → handle authorization → extract contract ID
- **Invoke**: Call contract function → pass parameters → parse return values
- **Events**: Query contract events by ID → validate topics and values
- **Ledger Entries**: Retrieve contract code and data using ledger keys from footprint

**Stellar Asset Contract (SAC) Tests**:

- **Custom Asset**: Create trustline → establish holdings → deploy SAC using CONTRACT_ID_PREIMAGE_FROM_ASSET

**Test Duration**: ~90-120 seconds for full contract tests (includes network delays and polling)

**Prerequisites**: Network connectivity to Stellar testnet Soroban RPC server

### SorobanAuthIntegrationTest.kt

Tests for Soroban authorization workflows against live testnet:

| Test | Description | Key Features Tested |
|------|-------------|---------------------|
| `testUploadAuthContract` | Upload auth contract WASM | Contract upload, WASM ID extraction |
| `testCreateAuthContract` | Deploy auth contract instance | Contract deployment, instance creation |
| `testRestoreFootprint` | Restore archived ledger entries | State restoration, footprint manipulation |
| `testInvokeAuthAccount` | Manual authorization signing (invoker ≠ submitter) | Auth.authorizeEntry(), two-phase signing, signature expiration |
| `testInvokeAuthInvoker` | Auto-authorization (invoker == submitter) | prepareTransaction(), automatic auth |

**Authorization Workflow Tests**:

The auth tests demonstrate two critical Soroban authorization patterns:

1. **Manual Authorization** (testInvokeAuthAccount):
   - Invoker creates signature for authorization entry
   - Submitter signs and submits transaction
   - Two-phase signing: Auth entries → Transaction
   - Uses `Auth.authorizeEntry()` with signature expiration ledgers
   - Critical for multi-party authorization scenarios

2. **Auto-Authorization** (testInvokeAuthInvoker):
   - Invoker == submitter (same party)
   - `prepareTransaction()` handles auth automatically
   - Simplified workflow for single-party scenarios
   - No manual auth entry signing required

**Test Dependencies**:
- testCreateAuthContract depends on testUploadAuthContract
- testInvokeAuthAccount depends on testCreateAuthContract
- testInvokeAuthInvoker depends on testCreateAuthContract
- Tests use companion object for shared state (WASM ID, contract ID, keypairs)
- When run standalone, dependent tests skip with message

**Reference**: Ported from Flutter SDK's `soroban_test_auth.dart` (lines 232-494)

**Test Duration**: ~25-30 seconds for full suite (includes network delays and polling)

**Prerequisites**: Network connectivity to Stellar testnet Soroban RPC server

### SorobanAtomicSwapIntegrationTest.kt

Tests for Soroban atomic swap contract functionality demonstrating multi-party contract interactions:

| Test | Description | Key Features Tested |
|------|-------------|---------------------|
| `testInstallContracts` | Upload token and swap contracts | Contract upload, WASM ID extraction, TTL extension |
| `testCreateContracts` | Deploy contract instances | Contract deployment, instance creation |
| `testRestoreFootprint` | Restore archived ledger entries | State restoration, footprint manipulation |
| `testCreateTokens` | Initialize token contracts | Token initialization (name, symbol, decimals) |
| `testMintTokens` | Mint tokens to test accounts | Token minting, balance queries |
| `testAtomicSwap` | Execute multi-party atomic swap | Multi-party authorization, token exchange |

**Atomic Swap Workflow**:

The atomic swap tests demonstrate a complete multi-party smart contract workflow:

1. **Setup Phase**:
   - Three accounts created: Admin (submitter), Alice (TokenA holder), Bob (TokenB holder)
   - Two token contracts deployed and initialized
   - Tokens minted to respective parties

2. **Swap Phase**:
   - Alice wants to swap 1000 units of TokenA for at least 4500 units of TokenB
   - Bob wants to swap 5000 units of TokenB for at least 950 units of TokenA
   - Admin builds swap transaction with 8 parameters
   - Transaction simulated to obtain authorization entries
   - Authorization entries signed by Alice and Bob separately using `Auth.authorizeEntry()`
   - Transaction rebuilt with signed auth entries
   - Transaction signed by admin and submitted
   - Swap executes atomically - both parties exchange tokens or transaction fails

**Key Features Demonstrated**:
- Multi-party authorization (Alice, Bob, Admin)
- Two-phase signing: auth entries (parties) + transaction (submitter)
- Token contract operations (initialize, mint, balance, transfer via swap)
- Cross-contract calls (swap contract calling token contracts)
- Contract lifecycle management (upload, deploy, invoke, restore, extend TTL)
- Real-world DeFi use case (decentralized token exchange)

**Test Dependencies**:
- testCreateContracts depends on testInstallContracts
- testCreateTokens depends on testCreateContracts
- testMintTokens depends on testCreateTokens
- testAtomicSwap depends on testMintTokens
- testRestoreFootprint is independent

**Reference**: Ported from Flutter SDK's `soroban_test_atomic_swap.dart` (lines 6-699)

**Test Duration**: ~60-90 seconds for full suite (includes network delays, uploads, and multiple contract operations)

**Prerequisites**: Network connectivity to Stellar testnet Soroban RPC server

### SponsorshipIntegrationTest.kt

Tests for sponsorship operations and their Horizon responses:

| Test | Description | Operations Tested |
|------|-------------|-------------------|
| `testSponsorship` | Verify operation sponsors and nested predicate epochs in operations, effects and claimable balances | BeginSponsoringFutureReserves, CreateAccount, CreateClaimableBalance, EndSponsoringFutureReserves |
| `testRevokePoolShareTrustLineSponsorship` | Read data and operation sponsors, revoke pool-share trustline sponsorship and verify its target account and pool ID | ManageData, RevokeSponsorship |
| `testRevokeSignerSponsorshipWithEmptyPayloadFails` | Read a failed signer revocation and its result | RevokeSponsorship |
| `testEndSponsoringWithoutBeginFails` | Verify the not-sponsored result and read a failed operation with a null begin sponsor | EndSponsoringFutureReserves |

### TradingIntegrationTest.kt

Tests for Stellar trading operations including offers and order books:

| Test | Description | Operations Tested |
|------|-------------|-------------------|
| `testManageBuyOffer` | Create, update, and delete buy offers | ManageBuyOffer, order book queries |
| `testManageSellOffer` | Create, update, and delete sell offers | ManageSellOffer, offer queries |
| `testCreatePassiveSellOffer` | Create and manage passive sell offers and read the operation by transaction hash | CreatePassiveSellOffer, operation query, offer deletion |
| `testOfferTradesEndpoint` | Query trades for specific offers | Offer trades endpoint, trade history |

**Trading Workflow Tests**:

The trading tests demonstrate complete offer management:

1. **Buy Offers** (testManageBuyOffer):
   - Create trustline for custom asset (IOM)
   - Create buy offer for asset
   - Verify offer in order book
   - Update offer (change amount and price)
   - Delete offer (set amount to 0)
   - Verify offer removal

2. **Sell Offers** (testManageSellOffer):
   - Create sell offer for native asset (XLM)
   - Query offers by account
   - Verify offer details (buying/selling assets, price, amount)
   - Delete offer via ManageSellOffer with amount 0

3. **Passive Offers** (testCreatePassiveSellOffer):
   - Create passive sell offer (doesn't immediately match existing offers)
   - Query and verify passive offer
   - Delete via DeletePassiveSellOffer operation

4. **Trade History** (testOfferTradesEndpoint):
   - Create two accounts and custom asset
   - Create offers that match and execute trades
   - Query trade history via `/offers/{offer_id}/trades`
   - Verify trade details

**Key Features Tested**:
- Offer creation, modification, and deletion
- Order book queries and validation
- Trustline management for custom assets
- Price and amount calculations
- Trade execution and history
- Offer queries by account and asset

**SDK Enhancements**:
- Fixed OfferResponse deserialization for nested asset JSON
- Fixed OrderBookResponse deserialization for nested asset JSON
- Added `forAccount()` convenience method to OffersRequestBuilder
- Added `forSellingAsset()` method to OffersRequestBuilder

**Reference**: Ported from Flutter SDK's `trading_test.dart`

**Test Duration**: ~30-40 seconds per test (includes account creation, trustlines, and offer operations)

**Prerequisites**: Network connectivity to Stellar testnet Horizon server

### TrustIntegrationTest.kt

Tests for Stellar trustline operations:

| Test | Description | Operations Tested |
|------|-------------|-------------------|
| `testChangeTrust` | Create, update, and delete trustlines | ChangeTrust, balance queries |
| `testMaxTrustAmount` | Create trustline with maximum limit | ChangeTrust with MAX_LIMIT |
| `testSetTrustlineFlags` | Trustline authorization workflows | SetTrustLineFlagsOperation, authorization flags |

**Trustline Workflow Tests**:

The trust tests demonstrate complete trustline management:

1. **ChangeTrust** (testChangeTrust):
   - Create issuer and trustor accounts
   - Create custom asset (ASTRO - AlphaNum12)
   - Establish trustline with limit 10,000
   - Verify trustline in account balances
   - Update trustline limit to 40,000
   - Verify updated limit
   - Delete trustline (set limit to 0)
   - Verify trustline removal

2. **Maximum Trust Limit** (testMaxTrustAmount):
   - Create custom asset (IOM - AlphaNum4)
   - Establish trustline with `ChangeTrustOperation.MAX_LIMIT`
   - Verify maximum limit (922337203685.4775807)
   - Common for trading accounts and market makers

3. **Authorization Workflows** (testSetTrustlineFlags):
   - Uses SetTrustLineFlagsOperation (Protocol 17+ replacement for deprecated AllowTrust)
   - Issuer sets AUTH_REQUIRED and AUTH_REVOCABLE flags
   - Authorizes/deauthorizes trustlines with AUTHORIZED_FLAG
   - Tests AUTHORIZED_TO_MAINTAIN_LIABILITIES_FLAG (can maintain offers but not receive new funds)
   - Validates payment authorization requirements
   - Verifies offers are deleted when deauthorized

**Key Features Tested**:
- Trustline creation and deletion
- Trustline limit updates
- Maximum trust amount handling
- Custom asset types (AlphaNum4, AlphaNum12)
- Balance queries after trustline operations

**Important Note - SetTrustlineFlagsOperation**:
- Uses SetTrustLineFlagsOperation (Protocol 17+) instead of deprecated AllowTrust
- SetTrustLineFlagsOperation supports three flags:
  * AUTHORIZED_FLAG (1) - Fully authorize trustline
  * AUTHORIZED_TO_MAINTAIN_LIABILITIES_FLAG (2) - Maintain existing positions only
  * TRUSTLINE_CLAWBACK_ENABLED_FLAG (4) - Enable clawback
- Demonstrates complete authorization lifecycle with all flag states

**Reference**: Ported from Flutter SDK's `trust_test.dart`

**Test Duration**: ~140 seconds for all 3 tests (testSetTrustlineFlags includes extensive authorization workflow)

**Prerequisites**: Network connectivity to Stellar testnet Horizon server

### TransactionAsyncIntegrationTest.kt

Tests for asynchronous transaction submission:

| Test | Description | Status Tested |
|------|-------------|---------------|
| `testSubmitAsyncSuccess` | Successful async transaction submission | PENDING → ledger inclusion |
| `testSubmitAsyncDuplicate` | Duplicate transaction detection | PENDING → DUPLICATE |
| `testSubmitAsyncMalformed` | Malformed XDR handling | BadRequestException (400) |
| `testSubmitAsyncError` | Transaction validation errors | ERROR status with errorResultXdr |

**Async Transaction Workflow**:

The async transaction endpoint differs from the synchronous endpoint:

**Synchronous (`submitTransaction`)**:
- Waits for transaction to be ingested into a ledger
- Returns full transaction details after ledger close (~5-10 seconds)
- Throws exception on any error

**Asynchronous (`submitTransactionAsync`)**:
- Returns immediately with submission status from Stellar Core
- Does NOT wait for ledger ingestion (returns in milliseconds)
- Returns status: PENDING, ERROR, DUPLICATE, TRY_AGAIN_LATER
- Must poll separately for final result

**Transaction Status Values**:
- **PENDING**: Transaction passed initial validation and is queued
- **DUPLICATE**: Identical transaction already submitted
- **ERROR**: Transaction failed validation (includes errorResultXdr)
- **TRY_AGAIN_LATER**: Server is busy, retry later

**HTTP Status Code Semantics**:
- **201**: Transaction submitted successfully (PENDING)
- **409**: Duplicate transaction (DUPLICATE) - valid response, not an error
- **400 with valid JSON**: Transaction error (ERROR status)
- **400 with invalid JSON**: Malformed XDR (throws BadRequestException)
- **503**: Server busy (TRY_AGAIN_LATER)

**Key Features Tested**:
- Immediate submission response (no waiting for ledger)
- PENDING status for valid transactions
- DUPLICATE detection for re-submissions
- ERROR status for invalid transactions (bad sequence number)
- Malformed XDR exception handling
- Transaction polling and verification after async submission

**SDK Implementation**:
Fixed `HorizonServer.submitTransactionAsync()` to handle special async endpoint semantics:
- Treats 201, 409 as success (not errors)
- Parses 400 responses as ERROR status before throwing exception
- Sets httpResponseCode field on responses

**Note on testSubmitAsyncSuccess**:
This test may occasionally time out when running full test suite due to testnet congestion.
It passes reliably when run individually. This is a testnet timing issue, not a bug.

**Reference**: Ported from Flutter SDK's `transaction_async_test.dart`

**Test Duration**: ~30-90 seconds per test (includes ledger polling with retries)

**Prerequisites**: Network connectivity to Stellar testnet Horizon server

### OZAuthDigestLiveIntegrationTest.kt

Live gate for signing on OpenZeppelin smart account wallets. The class lives in
`src/jvmTest/kotlin/com/soneso/stellar/sdk/integrationTests/` and runs on the JVM target only,
because its software passkey signs with the JVM's P-256 implementation. Every test deploys a
wallet of its own with one signer on the Default rule and funds it through the XLM Stellar Asset
Contract; a passing transfer proves that the signer signed the digest the wallet's code checks.

| Test | Wallet's signer | Proves |
|------|-----------------|--------|
| `testV080CaseA_passkeyTransfer` | passkey from `createWallet` | the WebAuthn challenge is the 0.8.0 digest |
| `testV080CaseB_ed25519Transfer_thenCaseF_authDigestView` | Ed25519 External | the Ed25519 digest; the wallet's `auth_digest` view returns the SDK's digest for the signed entry |
| `testV080CaseC_delegatedTransfer` | Delegated account | the delegated entry authorizes the preimage |
| `testV080CaseD_ruleWithSpendingLimit` | Ed25519 External | rule creation with a second signer and a spending limit, explicit rule selection, rejection with #3221 |
| `testV080CaseE_externalRefRuleDeploysByReference` | Ed25519 External | a `CreateContractExternalRef` rule lists owner and tag and authorizes a deployment by that reference |
| `testV070Case*` | as cases A to D | wallets of the 0.7.0 build keep signing with the 0.7 digest |
| `testSmoke_relayerDeployAndTransfer_indexerLookups` | passkey and Ed25519 External | a deployment and a transfer through the Soneso relayer proxy; Mercury lists both wallets |

```bash
./gradlew :stellar-sdk:jvmTest --tests "com.soneso.stellar.sdk.integrationTests.OZAuthDigestLiveIntegrationTest.testV080CaseA*"
```

Each test prints `RESULT` lines with the wallet and the transaction hash or the error.

**Test Duration**: ~20-60 seconds per test

**Prerequisites**: Network connectivity to Soroban RPC testnet, Friendbot, the relayer proxy, and the Mercury indexer


## Running Integration Tests

### Prerequisites

1. **Network Access**: Stable internet connection required
2. **FriendBot**: Testnet/futurenet must be accessible
3. **Time**: Tests take longer than unit tests (3-10 seconds each)

### Running Tests

Integration tests automatically fund accounts via Friendbot and run without manual intervention. To run:

```bash
# Run specific test class
./gradlew :stellar-sdk:jvmTest --tests "AccountIntegrationTest"

# Run specific test method
./gradlew :stellar-sdk:jvmTest --tests "AccountIntegrationTest.testBumpSequence"

# Run all integration tests
./gradlew :stellar-sdk:jvmTest --tests "com.soneso.stellar.sdk.integrationTests.*"

# Run on macOS
./gradlew :stellar-sdk:macosArm64Test --tests "AccountIntegrationTest"

# Run on iOS Simulator
./gradlew :stellar-sdk:iosSimulatorArm64Test --tests "AccountIntegrationTest"

# Run on JS Node
./gradlew :stellar-sdk:jsNodeTest --tests "AccountIntegrationTest"
```

## Test Networks

### Testnet (Default)

- **Horizon**: `https://horizon-testnet.stellar.org`
- **Network Passphrase**: `Test SDF Network ; September 2015`
- **FriendBot**: `https://friendbot.stellar.org`
- **Best for**: Most testing scenarios

### Futurenet

- **Horizon**: `https://horizon-futurenet.stellar.org`
- **Network Passphrase**: `Test SDF Future Network ; October 2022`
- **FriendBot**: `https://friendbot-futurenet.stellar.org`
- **Best for**: Testing upcoming protocol features

To switch networks, change the `testOn` variable in test files:

```kotlin
private val testOn = "futurenet"  // or "testnet"
```

## Troubleshooting

### Tests Timeout

**Symptom**: Tests fail with timeout error

**Solutions**:
1. Check the timeout covers the funding waits. Budget about 92 seconds per account the test
   funds (the worst case of `fundTestAccountAndAwaitVisibility`), plus the `realDelay()` calls
   on the path, plus the test's own network work, then round up:
   ```kotlin
   @Test
   fun testSomething() = runTest(timeout = 300.seconds) { // two funded accounts
       // ...
   }
   ```

2. Add more delays after transactions:
   ```kotlin
   horizonServer.submitTransaction(tx)
   realDelay(5000)  // Wait 5 seconds instead of 3
   ```

3. Check network status: https://status.stellar.org

### FriendBot not available

**Symptom**: `Failed to fund account` error

**Solutions**:
1. Check FriendBot status: https://status.stellar.org
2. Try again in a few minutes
3. Fund manually using Stellar Laboratory: https://laboratory.stellar.org
4. Switch to a different network (testnet ↔ futurenet)

### 404 account not found

**Symptom**: `Account not found` or `404` error immediately after funding

**Solutions**:
1. Fund through the helper and pass it every server the test queries, so it waits for that
   endpoint rather than for a fixed delay:
   ```kotlin
   fundTestAccountAndAwaitVisibility(accountId, horizon = horizonServer, rpc = sorobanServer)
   ```

2. Verify account was actually funded:
   ```kotlin
   println("Funded: $accountId")
   println("Check: https://horizon-testnet.stellar.org/accounts/$accountId")
   ```

### Transaction Failed

**Symptom**: `Transaction failed` or `tx_failed` error

**Solutions**:
1. Check error details in response:
   ```kotlin
   val response = horizonServer.submitTransaction(tx)
   if (!response.successful) {
       println("Error: ${response.extras?.resultCodes}")
       println("XDR: ${response.extras?.resultXdr}")
   }
   ```

2. Common issues:
   - Insufficient balance (fee + reserve requirements)
   - Invalid sequence number (retry after loading account)
   - Invalid operation parameters
   - Account doesn't exist yet (wait longer after funding)

### Tests pass on JVM but fail on JS/Native

**Symptom**: Platform-specific failures

**Solutions**:
1. Check platform-specific crypto initialization (especially JS)
2. Verify HTTP client configuration for platform
3. Check for platform-specific timing issues (add longer delays)
4. See the root `AGENTS.md` for the platform limits, such as the iOS simulator rejecting the testnet certificate chain

### Network Connectivity Issues

**Symptom**: `Connection refused`, `Timeout`, or `Network unreachable`

**Solutions**:
1. Check internet connection
2. Verify Horizon URLs are accessible:
   ```bash
   curl https://horizon-testnet.stellar.org/
   ```

3. Check firewall/proxy settings
4. Try using a different network or VPN

## Best Practices

### 1. Test Isolation

Each test should be independent:
```kotlin
@Test
fun testSomething() = runTest(timeout = 180.seconds) {
    // Create fresh keypairs for each test
    val keyPair = KeyPair.random()

    // Don't reuse accounts between tests
    fundTestAccountAndAwaitVisibility(keyPair.getAccountId(), horizon = horizonServer)

    // ...
}
```

### 2. Proper Delays

Add `realDelay()` after network operations that need real wall-clock waiting:
```kotlin
// After submitting transaction
horizonServer.submitTransaction(tx)
realDelay(3000)  // Wait for transaction to be processed

// Before querying results
realDelay(3000)  // Ensure data is available
```

Funding is the exception. `fundTestAccountAndAwaitVisibility` waits on the endpoint's answer, so
no delay follows it:
```kotlin
fundTestAccountAndAwaitVisibility(accountId, horizon = horizonServer)
```

### 3. Error Handling

Always verify transaction success:
```kotlin
val response = horizonServer.submitTransaction(tx)
assertTrue(response.successful, "Transaction should succeed")
assertNotNull(response.hash, "Should have transaction hash")
```

### 4. Resource Cleanup

Tests should clean up when possible:
```kotlin
@Test
fun testSomething() = runTest {
    val keyPair = KeyPair.random()
    try {
        // Test code
    } finally {
        // Clean up if needed, for example by merging the account
    }
}
```

### 5. Timeouts

Size the timeout from the number of accounts the test funds (about 92 seconds each, worst case),
the `realDelay()` calls on its path, and its own network work. Count the fundings in any shared
setup helper the test calls, then round up:
```kotlin
// Queries only, no funded accounts
@Test
fun queryTest() = runTest(timeout = 60.seconds) { ... }

// One funded account
@Test
fun singleAccountTest() = runTest(timeout = 180.seconds) { ... }

// Two funded accounts
@Test
fun twoAccountTest() = runTest(timeout = 300.seconds) { ... }

// Shared setup funding three or more accounts
@Test
fun multiAccountTest() = runTest(timeout = 600.seconds) { ... }
```

A timeout below the worst-case funding wait hides the diagnostic: the test dies on an opaque
`runTest` timeout instead of the helper's message naming the endpoint that never served the
account.

Set the timeout only through `runTest(timeout = ...)` and never nest `withTimeout()` inside the test body: `runTest` runs the body on virtual time, so an inner timeout does not measure the real wait.

## CI

CI runs every test suite with `-PexcludeIntegrationTests`, so no workflow runs the integration tests. Run them locally before a change to code that talks to Horizon or Soroban RPC.

## Contributing

When adding new integration tests:

1. **Document the test** in this README
2. **Use descriptive names** that explain what's being tested
3. **Add proper `realDelay()` waits** after network operations
4. **Handle errors gracefully** with meaningful assertions
5. **Follow existing patterns** for consistency
6. **Fund accounts with `fundTestAccountAndAwaitVisibility`**, passing the servers the test uses,
   and size the `runTest` timeout for about 92 seconds per funded account
7. **Test on multiple platforms** (JVM, JS, Native)

## Resources

- [Stellar Documentation](https://developers.stellar.org/)
- [Horizon API Reference](https://developers.stellar.org/api/horizon)
- [Stellar Laboratory](https://laboratory.stellar.org/) - Manual testing tool
- [Stellar Status](https://status.stellar.org/) - Network status
- [Stellar Discord](https://discord.gg/stellar) - Community support
- [Java Stellar SDK](https://github.com/stellar/java-stellar-sdk) - Reference implementation

## Support

If you encounter issues with integration tests:

1. Check this README's troubleshooting section
2. Verify network status at https://status.stellar.org
3. Review test output and error messages carefully
4. Try running individual tests instead of all at once
5. Ask in [Stellar Discord #sdk channel](https://discord.gg/stellar)
6. File an issue with:
   - Full error message
   - Test code
   - Platform (JVM/JS/Native)
   - Network used (testnet/futurenet)
