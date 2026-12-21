# Passkeys on Android

This page sets up passkeys for the Smart Account Kit in an Android app. It links the app to your domain, creates the passkey provider and the storage, and initializes the kit.

The examples are `suspend` code and use these imports:

```kotlin
import com.soneso.stellar.sdk.*
import com.soneso.stellar.sdk.smartaccount.core.*
import com.soneso.stellar.sdk.smartaccount.oz.*
```

## Requirements

- The SDK in your build, as [Getting started](../getting-started.md) describes; the smart account packages are part of it
- Android 9 (API 28) or later for passkeys; the storage adapter runs from API 24
- A domain you control, served over HTTPS
- A passkey provider on the device, such as Google Password Manager through Google Play services

The SDK brings the Credential Manager (`androidx.credentials`, with its Play services backend) and the encrypted storage library (`androidx.security:security-crypto`) as dependencies. Your build needs no further entries.

## Link your app to your domain

A passkey belongs to a relying party, identified by a domain (the `rpId`). Android creates and uses passkeys for a domain only in an app that the domain names in its Digital Asset Links file.

1. Get the SHA-256 fingerprint of each signing certificate of the app:

   ```bash
   # Debug keystore
   keytool -list -v -keystore ~/.android/debug.keystore -alias androiddebugkey -storepass android

   # Release keystore
   keytool -list -v -keystore your-release.keystore -alias your-alias
   ```

   Copy the `SHA256` value in its colon-separated form, for example `14:6D:E9:...`.

2. Serve this file at `https://your-domain.com/.well-known/assetlinks.json` with `Content-Type: application/json`:

   ```json
   [
     {
       "relation": ["delegate_permission/common.get_login_creds"],
       "target": {
         "namespace": "android_app",
         "package_name": "com.example.yourapp",
         "sha256_cert_fingerprints": [
           "14:6D:E9:83:C5:73:06:50:D8:EE:B9:95:2F:34:FC:64:16:A0:83:42:E6:1D:BE:A8:8A:04:96:B2:3F:CF:44:E5"
         ]
       }
     }
   ]
   ```

   List the fingerprint of every certificate that signs a build you test, debug included.

3. Check the file with Google's statement list API:

   ```text
   https://digitalassetlinks.googleapis.com/v1/statements:list?source.web.site=https://your-domain.com&relation=delegate_permission/common.get_login_creds
   ```

   The answer lists a statement whose `target` holds your package name and certificate fingerprint. An answer without statements means that Google could not read the file or found no matching entry in it.

## Create the passkey provider

`AndroidWebAuthnProvider` creates and uses passkeys through the Credential Manager. Pass it the Activity that shows the passkey prompts; the Credential Manager anchors its dialogs to that Activity's window. The provider keeps this Activity for its lifetime. When Android creates the Activity again, create a new provider and a new kit with it, and restore the connection as at [app start](guide.md#reconnect-at-app-start).

| Parameter | Default | Description |
|-----------|---------|-------------|
| `context` | required | The Activity |
| `rpId` | required | Your domain, as in `assetlinks.json` |
| `rpName` | required | Name shown in the passkey prompt |
| `timeout` | `60000` | Prompt timeout in milliseconds, passed to the Credential Manager as a hint |
| `authenticatorAttachment` | `null` | `"platform"` for the device's own screen lock, `"cross-platform"` for security keys, `null` for both |

On a device before API 28, the constructor throws `WebAuthnException.NotSupported`.

## Choose the storage

The kit stores a record per passkey (credential ID, public key, wallet address) and the current session. The records hold no secret key. `AndroidStorageAdapter` keeps them in `EncryptedSharedPreferences`, encrypted with a key in the Android Keystore. Pass it the application context:

```kotlin
import com.soneso.stellar.sdk.smartaccount.AndroidStorageAdapter

val storage = AndroidStorageAdapter(applicationContext)
```

The records stay on the device. Google Password Manager syncs the user's passkeys to their other devices, but not the kit's records. [Connect on another device](guide.md#connect-on-another-device) shows what that means for your app.

## Initialize the kit

This configuration runs on testnet:

```kotlin
import android.app.Activity
import com.soneso.stellar.sdk.smartaccount.AndroidStorageAdapter
import com.soneso.stellar.sdk.smartaccount.AndroidWebAuthnProvider

fun createKit(activity: Activity): OZSmartAccountKit {
    val config = OZSmartAccountConfig(
        rpcUrl = "https://soroban-testnet.stellar.org",
        networkPassphrase = Network.TESTNET.networkPassphrase,
        accountWasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1",
        webauthnVerifierAddress = "CB26VN37RCVNTHJZDEPK6IRO2MMTS3Z2IEO5JD5BINY2OOJ5KKJG7NKY",
        relayerUrl = "https://smart-account-relayer-proxy-next.soneso.workers.dev",
        webauthnProvider = AndroidWebAuthnProvider(
            context = activity,
            rpId = "your-domain.com",
            rpName = "My Stellar Wallet"
        ),
        storage = AndroidStorageAdapter(activity.applicationContext)
    )
    return OZSmartAccountKit.create(config)
}
```

## Create your first wallet

Go on with the [guide](guide.md): [Set up the kit](guide.md#set-up-the-kit) shows what the kit consists of, and [Create a wallet and send a transfer](guide.md#create-a-wallet-and-send-a-transfer) creates your first wallet with the kit from `createKit`. When that call throws, find the error under [Troubleshooting](#troubleshooting).

## Troubleshooting

**`WebAuthnException.Cancelled`.** The user closed the passkey dialog. Let the user try again.

**`RegistrationFailed` or `AuthenticationFailed` that names the domain or the app.** Android did not accept the app for the `rpId`. Check that:
- the `rpId` is the domain that serves `assetlinks.json`;
- the file lists the package name and the fingerprint of the certificate that signed this build;
- the file is served over HTTPS with `Content-Type: application/json` and without redirects.

**`RegistrationFailed` or `AuthenticationFailed` with a provider configuration error as cause.** The cause, a `CreateCredentialProviderConfigurationException` or `GetCredentialProviderConfigurationException`, means that the Credential Manager reached no usable passkey provider. Read the cause's message. Check that the app's build keeps the SDK's provider dependency `androidx.credentials:credentials-play-services-auth`, and that Google Play services is enabled and up to date on the device. A device without a signed-in Google account has no Google Password Manager; sign in to one.

**`AuthenticationFailed` when no passkey is offered.** No passkey provider on the device holds a passkey for this `rpId`. A passkey created on another device is offered only after the user's provider, such as Google Password Manager, has synced it, and only when it was created for this `rpId`.

**`WebAuthnException.NotSupported`.** The device runs Android 8.1 or earlier.

**Emulator.** Passkeys on an emulator need a system image with Google Play and a Google account signed in on the emulator. Every device, emulated or physical, needs a passkey provider and network access to the domain that serves `assetlinks.json`.

**`StorageException.WriteFailed` from `AndroidStorageAdapter`.** The constructor throws it when the encrypted storage cannot be set up, for example when the Android Keystore is unavailable; a save throws it when the write fails.
