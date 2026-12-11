# Release Notes - Version 1.20.0

## Overview

Version 1.20.0 hardens the reading of Horizon responses and aligns it with Horizon 30.0.1, the current release. In 1.19.0, some responses failed to load, and the request threw `ConnectionErrorException` although the connection had worked. This hit passive sell offer operations and transactions whose ledger bounds have no maximum, for example. These responses load in 1.20.0, and a value that Horizon leaves out is null.

Some fields were not read at all, such as `AccountDataResponse.sponsor`, the sponsor of a sponsored data entry. 1.20.0 adds them.

The release also fixes two Horizon error cases. In 1.19.0, `submitTransactionAsync()` threw `BadResponseException` when Horizon answered HTTP 503 with the status `TRY_AGAIN_LATER`, which asks the client to submit again later. 1.20.0 returns that response. An HTTP 504 from Horizon threw `BadResponseException` in 1.19.0, although the documentation named `RequestTimeoutException` for it. 1.20.0 throws `RequestTimeoutException` (#207).

Members that Horizon always sends are non-nullable in 1.20.0. Kotlin code that reads them compiles unchanged; Swift code and code that constructs the response classes need the changes under Breaking.

## Breaking

Kotlin code that reads a member whose only change is that it became non-nullable compiles unchanged; it may warn about null checks it no longer needs. These cases need a change:

- Swift code that unwraps a member that is no longer nullable, such as `TransactionResponse.envelopeXdr` or `LedgerResponse.protocolVersion`, must drop the unwrapping (`if let`, `guard let`, `?.`, `!`). It must also drop boxed accessors such as `.int32Value`, because numbers and Booleans arrive as `Int32`, `Int64` or `Bool`. In 1.19.0, these members were nullable; the CHANGELOG lists them all.
- Code that constructs these response classes, for example in a test, must pass the members that are no longer nullable and `AccountResponse.data`, `ClaimableBalanceResponse.claimants` and `LiquidityPoolResponse.reserves`. In 1.19.0, these members were nullable, and the three named ones were already non-nullable but had an empty default.
- Code that reads `CreatePassiveSellOfferOperationResponse.offerId` must stop reading it. The member is removed, because Horizon sends no offer id for this operation. In 1.19.0, loading such an operation threw, so the member never held a value from Horizon.
- Code that reads `TransactionResponse.Preconditions.LedgerBounds.maxLedger` must handle null. It is `Long?`, null when the ledger bounds have no maximum. In 1.19.0, it was `Long`.
- Code that reads `asset` from the reserves of liquidity pool operations and effects, such as `LiquidityPoolDepositOperationResponse.reservesDeposited`, must handle null. `AssetAmount.asset` is `String?`, null when Horizon cannot determine a reserve asset of a failed liquidity pool deposit or withdrawal. In 1.19.0, it was `String`.
- Code that reads `EndSponsoringFutureReservesOperationResponse.beginSponsor` must handle null. It is `String?`, null when the transaction failed and Horizon cannot resolve the sponsor. In 1.19.0, it was `String`.
- Code that used `ClaimableBalanceClaimantCreatedEffectResponse.predicate` as a string must read the claim conditions from the members of `Predicate`, such as `absBefore`, `relBefore`, `and`, `or` and `not`. It is a `Predicate`, because Horizon sends the conditions as an object. In 1.19.0, it was `String?`.
- Code that stores `TradeAggregationResponse.tradeCount` in an `Int` must use `Long` (`Int64` in Swift), because a count can exceed 2,147,483,647. In 1.19.0, it was `Int`.
- Code that retries `submitTransactionAsync()` after a `BadResponseException` with code 503 must check `txStatus` for `TRY_AGAIN_LATER` instead and submit again later. 1.20.0 returns the response for a 503 with that status, so the `catch` no longer runs for it; other 503 answers still throw `BadResponseException`. In 1.19.0, every 503 threw.
- Code that catches `BadResponseException` to handle an HTTP 504 from Horizon must catch `RequestTimeoutException`. A submitted transaction can still succeed after a 504, so check it by hash before you submit it again. Code that catches `NetworkException` needs no change. In 1.19.0, a 504 threw `BadResponseException`.

## Horizon responses

Beyond the cases in the overview:

- More responses that load where 1.19.0 threw `ConnectionErrorException`: claimant-created effects of claimable balances and trade aggregations with more than 2,147,483,647 trades. The same holds for failed liquidity pool deposits and withdrawals whose reserve asset Horizon cannot determine, and for failed end-sponsoring operations whose sponsor Horizon cannot resolve.
- More fields read: `OperationResponse.sponsor` names the sponsor whenever Horizon identifies sponsorship that the operation created; 1.19.0 had it only on create-claimable-balance operations. `RevokeSponsorshipOperationResponse.trustlineLiquidityPoolId` holds the pool id when the revoked trustline holds liquidity pool shares, and `Predicate.absBeforeEpoch` holds the deadline of an absolute-time predicate in Unix seconds.

## Documentation

The documentation and agent skill 1.10.0 use the 1.20.0 response members and name `RequestTimeoutException` for HTTP 504. Two usage examples change:

- The submission example catches `BadRequestException`, which `submitTransaction()` throws when Horizon rejects a transaction. In 1.19.0, it checked `successful` on the response, and a rejected transaction threw before that check.
- The fee bump example bumps the transaction only when its outcome is still unknown after 30 lookups, and pays from the funded source account. In 1.19.0, it bumped the transaction also after it was applied, and paid from a new, unfunded account.

## Security

1.20.0 adds a [security policy](https://github.com/Soneso/kmp-stellar-sdk/blob/v1.20.0/SECURITY.md) to the repository. It tells developers, for example, how to report a vulnerability: privately through GitHub's private vulnerability reporting.

No Dependabot alert was open in the repository when 1.20.0 was released.

## Compatibility

- Kotlin 2.2 or later; the SDK is built with Kotlin 2.2.21
- JVM: Java 17 or later
- Android: minimum SDK 24 (Android 7.0), compile SDK 34 or later
- Maven: `com.soneso.stellar:stellar-sdk:1.20.0`
- Smart accounts on OpenZeppelin stellar-accounts 0.8.0 and 0.7
- Horizon v30.0.1 and stellar-rpc v30.0.1, the versions the [compatibility matrices](https://github.com/Soneso/kmp-stellar-sdk/tree/v1.20.0/compatibility) check the SDK against

## Details

The [CHANGELOG](https://github.com/Soneso/kmp-stellar-sdk/blob/v1.20.0/CHANGELOG.md) lists every change of this release.
