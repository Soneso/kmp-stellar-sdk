# Passkeys on iOS and macOS

This page sets up passkeys for the Smart Account Kit in an iOS or macOS app. It links the app to your domain, creates the passkey provider and the storage, and initializes the kit. iOS and macOS share the provider and the storage adapters; [macOS](#macos) lists what differs.

The examples are `suspend` code and use these imports:

```kotlin
import com.soneso.stellar.sdk.*
import com.soneso.stellar.sdk.smartaccount.core.*
import com.soneso.stellar.sdk.smartaccount.oz.*
```

## Requirements

- The SDK in your build, as [Getting started](../getting-started.md) describes; the smart account packages are part of it
- iOS 16 or macOS 13 for passkeys
- An Apple Developer account and an app ID with the Associated Domains capability
- A domain you control, served over HTTPS
- libsodium: on iOS, set it up as the [iOS platform guide](../platforms/ios.md) describes; on macOS, see [macOS](#macos)

The passkey provider uses Apple's AuthenticationServices framework and needs no further dependency.

## Link your app to your domain

A passkey belongs to a relying party, identified by a domain (the `rpId`). iOS and macOS create and use passkeys for a domain only in an app that the domain names as its own.

1. In Xcode, select the app target, open **Signing & Capabilities**, add **Associated Domains**, and add the entry `webcredentials:your-domain.com`.
2. Serve this file at `https://your-domain.com/.well-known/apple-app-site-association`, over HTTPS with a valid certificate, without redirects, and without a file extension:

   ```json
   {
     "webcredentials": {
       "apps": [
         "TEAM_ID.com.example.yourapp"
       ]
     }
   }
   ```

   Replace `TEAM_ID` with your Apple Developer Team ID (in the Apple Developer portal under Membership) and `com.example.yourapp` with the app's bundle identifier. One file serves your iOS and macOS apps when both use the domain.

Apple's devices read the file through Apple's CDN, which can take up to a day to fetch a new or changed file. During development, the entry `webcredentials:your-domain.com?mode=developer` reads the file directly from your server. It works only in an app signed with a development profile, on a device where Associated Domains Development is turned on (Settings, Developer).

## Create the passkey provider

`AppleWebAuthnProvider` creates and uses passkeys through AuthenticationServices.

| Parameter | Default | Description |
|-----------|---------|-------------|
| `rpId` | required | Your domain, as in the Associated Domains entry |
| `rpName` | required | Must not be blank; AuthenticationServices takes no relying party name, so the prompt does not show it |
| `timeout` | `60000` | Milliseconds before a prompt fails |

```kotlin
import com.soneso.stellar.sdk.smartaccount.AppleWebAuthnProvider

val webauthnProvider = AppleWebAuthnProvider(
    rpId = "your-domain.com",
    rpName = "My Stellar Wallet"
)
```

When the timeout expires, the provider throws `WebAuthnException.RegistrationFailed` or `WebAuthnException.AuthenticationFailed` and dismisses the passkey sheet.

## Choose the storage

The kit stores a record per passkey (credential ID, public key, wallet address) and the current session. The records hold no secret key. Two adapters persist them across app launches:

- `KeychainStorageAdapter(serviceName = "com.soneso.stellar.smartaccount")`, the adapter for production, stores them in the Keychain, encrypted by the system and readable after the first unlock of the device.
- `UserDefaultsStorageAdapter(suiteName = "com.soneso.stellar.smartaccount")` stores them in a separate `UserDefaults` suite, without encryption. Use it for development, tests, and demos.

```kotlin
import com.soneso.stellar.sdk.smartaccount.KeychainStorageAdapter

val storage = KeychainStorageAdapter()
```

Both adapters keep the data on the device. iCloud Keychain syncs the user's passkeys to their other devices, but not the kit's records. [Connect on another device](guide.md#connect-on-another-device) shows what that means for your app.

## Initialize the kit

This configuration runs on testnet:

```kotlin
import com.soneso.stellar.sdk.smartaccount.AppleWebAuthnProvider
import com.soneso.stellar.sdk.smartaccount.KeychainStorageAdapter

fun createKit(): OZSmartAccountKit {
    val config = OZSmartAccountConfig(
        rpcUrl = "https://soroban-testnet.stellar.org",
        networkPassphrase = Network.TESTNET.networkPassphrase,
        accountWasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1",
        webauthnVerifierAddress = "CB26VN37RCVNTHJZDEPK6IRO2MMTS3Z2IEO5JD5BINY2OOJ5KKJG7NKY",
        relayerUrl = "https://smart-account-relayer-proxy-next.soneso.workers.dev",
        webauthnProvider = AppleWebAuthnProvider(rpId = "your-domain.com", rpName = "My Stellar Wallet"),
        storage = KeychainStorageAdapter()
    )
    return OZSmartAccountKit.create(config)
}
```

On macOS, set the provider's presentation context before the first prompt, as the next section shows.

## macOS

**Presentation window.** On macOS, AuthenticationServices needs to know the window that shows the passkey sheet. Set `presentationContextProvider` on the provider before the first registration or authentication; without it, the request fails with `ASAuthorizationError` code 1004. iOS presents the sheet without it. In your macOS source set, define the window provider, create the passkey provider in a variable, and set the window provider on it before you pass it to the config:

```kotlin
import platform.AppKit.NSApplication
import platform.AppKit.NSWindow
import platform.AuthenticationServices.ASAuthorizationController
import platform.AuthenticationServices.ASAuthorizationControllerPresentationContextProvidingProtocol
import platform.AuthenticationServices.ASPresentationAnchor
import platform.darwin.NSObject

class WindowProvider : NSObject(), ASAuthorizationControllerPresentationContextProvidingProtocol {
    override fun presentationAnchorForAuthorizationController(controller: ASAuthorizationController): ASPresentationAnchor {
        val app = NSApplication.sharedApplication
        return app.keyWindow ?: app.mainWindow ?: NSWindow()
    }
}

val webauthnProvider = AppleWebAuthnProvider(rpId = "your-domain.com", rpName = "My Stellar Wallet")
webauthnProvider.presentationContextProvider = WindowProvider()
// Pass it as webauthnProvider of the OZSmartAccountConfig in createKit.
```

**libsodium.** The macOS targets of the SDK link the libsodium library from Homebrew:

```bash
brew install libsodium
```

A Swift app that embeds the SDK framework needs these build settings (on an Intel Mac, Homebrew uses `/usr/local/opt/libsodium` instead):
- Header Search Paths: `/opt/homebrew/opt/libsodium/include`
- Library Search Paths: `/opt/homebrew/opt/libsodium/lib`
- Other Linker Flags: `-lsodium`

## Create your first wallet

Go on with the [guide](guide.md): [Set up the kit](guide.md#set-up-the-kit) shows what the kit consists of, and [Create a wallet and send a transfer](guide.md#create-a-wallet-and-send-a-transfer) creates your first wallet with the kit from `createKit`. When that call throws, find the error under [Troubleshooting](#troubleshooting).

## Troubleshooting

**`WebAuthnException.Cancelled`.** The user closed the passkey sheet (`ASAuthorizationError` code 1001). Let the user try again.

**`RegistrationFailed` or `AuthenticationFailed` with code 1004.** The system refused the request. Check that:
- the `rpId` matches an Associated Domains entry of the app;
- the `apple-app-site-association` file is reachable and names the app's Team ID and bundle identifier;
- the provisioning profile includes the Associated Domains capability (with manual signing, regenerate the profile after adding the capability);
- on macOS, `presentationContextProvider` is set and returns a window, and the app is in the foreground.

**`WebAuthnException.NotSupported`.** The system did not handle the passkey request (`ASAuthorizationError` code 1003).

**No passkey offered at sign-in.** No passkey provider on the device holds a passkey for this `rpId`. A passkey on another device can still sign in through the sheet's cross-device option, or appears here once the user's provider, such as iCloud Keychain, has synced it. Only a passkey created for this `rpId` is offered.

**iOS Simulator.** Passkeys work in the iOS 16 Simulator and later. The Associated Domains check applies there too; use `?mode=developer` during development.

**Check the entitlement of a build.** On macOS, `codesign -d --entitlements - YourApp.app` prints the entitlements of the built app.
