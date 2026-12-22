# Release Notes - Version 1.21.0

**Version 1.21.0 only affects apps that use smart accounts.** For all other apps, nothing changes.

Smart accounts in this SDK are wallets that a user opens with a passkey. Version 1.21.0 makes it safer to connect to such a wallet and to sign for it, and more reliable to create one. It also changes who pays the fees.

### The SDK checks a wallet before it connects

Up to version 1.20.0, the SDK connected as soon as it found a contract at the wallet's address. That does not prove that the contract is the user's wallet. The address can be calculated in advance. The account that creates the wallets, the deployer, is by default a shared one that comes with the SDK, and its key is public. An app should know what is at an address before it shows it to a user as the deposit address.

When a user connects with a passkey, the SDK now looks up how the wallet was created. It connects only if the wallet belongs to this passkey and was created with a version of the smart account contract that the app lists in its config. With persistent storage, the SDK remembers the result on the device, so later starts usually need no passkey prompt.

### Changes to the wallet have their own methods

A smart account can change itself: it can add a signer, replace a rule, or upgrade its own contract. A user who signs such a change by mistake can lose control of the wallet. An ordinary contract call therefore no longer signs such a change. The SDK has separate methods for these changes, and they refuse any change that differs from the one the app asked for.

### A relayer pays the fees

Someone has to pay the fees when a wallet is created and for every transaction after that. Up to version 1.20.0, the shared deployer could pay them. Because its key is public, anyone can spend its balance, so an app cannot count on it to pay. The shared deployer now only signs the creation of wallets, and a relayer pays: a server that submits the app's transactions.

An app can also use a deployer account of its own. Without a relayer, this account pays the fees, as before. New is that with a relayer, its key can stay on the app's backend, which then signs the creation of each wallet. A key inside the app could be extracted.

### Creating a wallet is more reliable

The SDK now connects to a new wallet only after the network has confirmed it. The app's storage also keeps an unfinished creation. If the connection breaks or the user closes the app in between, the SDK can check later what happened, and the app can finish the creation.

### What this means for existing apps

The wallets of your users stay as they are, with the same address, balance, and signers. After the update, your users confirm their passkey once on each device, because earlier versions did not store how a wallet was created.

If the shared deployer pays the fees of your app today, set up a relayer before you update. Without one, creating wallets and sending transactions fail. If your app has created wallets with another version of the contract, another deployer, or other policies in the past, list them in the config, so that the SDK recognizes these wallets.

The [migration guide](https://github.com/Soneso/kmp-stellar-sdk/blob/v1.21.0/docs/migration/1.21.0.md) leads through the update step by step, also for passkeys that were added to a wallet later. The [CHANGELOG](https://github.com/Soneso/kmp-stellar-sdk/blob/v1.21.0/CHANGELOG.md) lists the changes in detail and marks the breaking ones.

We tested the update with the smart account demo app on Android, iOS, macOS, and the web. Wallets created with 1.20.0 connect and work after the steps in the guide.

### Documentation

The [smart account documentation](https://github.com/Soneso/kmp-stellar-sdk/blob/v1.21.0/docs/smart-accounts/README.md) is rewritten around a step-by-step guide, from the first wallet to limits for single signers.

### Security

No Dependabot alert was open in the repository when 1.21.0 was released.

### Compatibility

- Kotlin 2.2 or later; the SDK is built with Kotlin 2.2.21
- JVM: Java 17 or later
- Android: minimum SDK 24 (Android 7.0), compile SDK 34 or later
- Maven: `com.soneso.stellar:stellar-sdk:1.21.0`
- Smart accounts on OpenZeppelin stellar-accounts 0.8.0 and 0.7, for the contract builds that the app lists in its config
- Horizon v30.0.1 and stellar-rpc v30.0.1, the versions the [compatibility matrices](https://github.com/Soneso/kmp-stellar-sdk/tree/v1.21.0/compatibility) check the SDK against
