# Smart Account Kit

The Smart Account Kit creates and operates passkey-protected smart accounts on Stellar. A smart account is a Soroban contract, built from OpenZeppelin's smart account contracts, that holds the user's assets and decides who may authorize what. Users approve transactions with a passkey (Face ID, fingerprint, or a security key) instead of a secret key. The kit runs on every KMP target. It brings a passkey provider for Android, iOS, macOS, and the browser; on the JVM, a backend works with a wallet [by its address](guide.md#connect-by-address-without-a-passkey).

New to smart accounts? Start with the [onboarding guide](onboarding.md) for background on how smart accounts, passkeys, and the on-chain contracts work.

With the kit, your app can:

- [create a wallet](guide.md#create-a-wallet-and-send-a-transfer) that the user opens with a passkey
- send transfers and contract calls whose fees a relayer pays, so that the user needs no XLM for fees
- [bring the user back](guide.md#reconnect-at-app-start) at the next app start without a prompt
- [add more signers](guide.md#add-signers), such as a second passkey
- [limit a signer](guide.md#limit-what-a-signer-can-do), for example to 100 XLM a day
- [sign with several signers](guide.md#sign-with-several-signers)

## What the code looks like

Creating a wallet and sending a transfer takes two calls. The user confirms each with the passkey prompt of the device.

```kotlin
const val XLM = "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC" // native XLM token contract on testnet

suspend fun firstSteps(kit: OZSmartAccountKit, recipient: String) {
    // Creates the passkey, deploys the wallet, and funds it on testnet.
    val wallet = kit.walletOperations.createWallet(
        userName = "Alice",
        autoSubmit = true,
        autoFund = true,
        nativeTokenContract = XLM
    )
    // Signs with the passkey. A relayer pays the fee.
    val result = kit.transactionOperations.transfer(
        tokenContract = XLM,
        recipient = recipient, // an existing account or a contract
        amount = "10"
    )
    println("Wallet ${wallet.contractId}, transfer confirmed: ${result.success}")
}
```

## Try the demo

The [demo app](../../smart-account-demo) shows the kit at work on testnet, on Android, iOS, macOS, and in the browser. The browser app runs on `localhost` without any setup. From the repository root:

```bash
./gradlew :smart-account-demo:webApp:viteDev
```

> [!CAUTION]
> This SDK's smart-account support, its smart-account demo app, and the relayer proxy that the demo app uses have not received an independent third-party security audit.
> Defects can cause unauthorized transactions, loss of access, or permanent asset loss.
> The OpenZeppelin Stellar contracts behind the smart accounts have a [separate audit](https://www.openzeppelin.com/news/stellar-contracts-rc-v0.7.0-audit) with a different scope, of an earlier source revision than the builds in current use.
> Do not store or control assets you cannot afford to lose. [Before mainnet](trust-and-deployment.md#before-you-ship) lists how to limit the risk.
> You use this software and related services at your own risk.
> It comes without warranty under the [Apache License 2.0](../../LICENSE). See also [SECURITY.md](../../SECURITY.md).

## Get started

Start with the page for your platform. It sets up passkeys and storage and builds the kit.

| Platform | Page | What you need |
|----------|------|---------------|
| Android | [Passkeys on Android](webauthn-android.md) | Android 9 (API 28) or later, a domain you control |
| iOS and macOS | [Passkeys on iOS and macOS](webauthn-apple.md) | iOS 16 or macOS 13, an Apple Developer account, a domain you control |
| Browser | [Passkeys in the browser](webauthn-web.md) | A browser with passkeys; `localhost` works during development |

With the same domain on every platform, one passkey opens the wallet in all your apps. Without a domain yet, start in the browser: the code that uses the kit is the same on every platform.

Then go on with the [guide](guide.md).

## The other pages

| Page | Read it when |
|------|--------------|
| [Guide](guide.md) | you build your app: wallets, transfers, reconnecting, more devices, more signers, limits |
| [Onboarding](onboarding.md) | you are new to smart accounts, passkeys, or Soroban and want the concepts first |
| [Before mainnet](trust-and-deployment.md) | you prepare a release: relayer, deployer, and the settings that keep released wallets reachable |
| [API reference](api-reference.md) | you look up a call, a configuration field, a network value, or an error |
