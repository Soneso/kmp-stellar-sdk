# Passkeys in the browser

This guide sets up passkeys for the Smart Account Kit in a browser app built with the SDK's JavaScript target. It chooses the relying party ID, creates the passkey provider and the storage, and initializes the kit.

Code examples assume a `suspend` calling context and the imports of the [SDK guide](README.md#before-you-start).

## Requirements

- A browser with the Web Authentication API (`navigator.credentials`)
- A page served over HTTPS, or from `localhost` during development

The provider uses the browser's built-in API and needs no further dependency. It does not work in Node.js, which has no `navigator.credentials`.

## Choose the relying party ID

A passkey belongs to a relying party, identified by a domain (the `rpId`). The browser accepts an `rpId` that equals the page's domain or a registrable parent of it:

| Page | Valid `rpId` |
|------|--------------|
| `https://app.example.com` | `app.example.com` or `example.com` |
| `http://localhost:8080` | `localhost` |

An `rpId` of `example.com` lets the passkey work on every subdomain of `example.com`. A public suffix such as `com` or `co.uk` is not valid. A passkey created for `localhost` works only on `localhost`, so production needs its own passkeys. An IP address such as `127.0.0.1` is not a valid `rpId`; serve the page from `localhost` during development.

Use the same `rpId` as your Android and Apple apps so that one passkey works in all of them.

## Create the passkey provider

`JsWebAuthnProvider` creates and uses passkeys through `navigator.credentials.create()` and `navigator.credentials.get()`.

| Parameter | Default | Description |
|-----------|---------|-------------|
| `rpId` | required | The page's domain or a registrable parent |
| `rpName` | required | Name shown in the passkey prompt |
| `timeout` | `60000` | Prompt timeout in milliseconds, passed to the browser, which may adjust it |

```kotlin
import com.soneso.stellar.sdk.smartaccount.JsWebAuthnProvider

val webauthnProvider = JsWebAuthnProvider(rpId = "example.com", rpName = "My Stellar Wallet")
```

## Choose the storage

The kit stores a record per passkey (credential ID, public key, wallet address) and the current session. The records hold no secret key. Two adapters persist them in the browser:

- `IndexedDBStorageAdapter(dbName = "stellar_smart_account")` stores them in IndexedDB. Use it in production.
- `LocalStorageAdapter(keyPrefix = "stellar_sa_")` stores them in `localStorage`, unencrypted and limited to about 5 MB per origin. Use it where IndexedDB is unavailable.

IndexedDB is unavailable in some private browsing modes. The adapter opens the database on its first operation, not at construction, so probe it with a first read:

```kotlin
import com.soneso.stellar.sdk.smartaccount.IndexedDBStorageAdapter
import com.soneso.stellar.sdk.smartaccount.LocalStorageAdapter

suspend fun createStorage(): StorageAdapter {
    val indexedDb = IndexedDBStorageAdapter()
    return try {
        indexedDb.getAll() // opens the database
        indexedDb
    } catch (e: StorageException) {
        LocalStorageAdapter()
    }
}
```

`IndexedDBStorageAdapter.close()` releases the database connection; the next operation opens it again.

The records stay in this browser profile. The browser's password manager may sync the user's passkeys, but not the kit's records; another browser verifies the wallet on its first connect, as [Device approval](trust-and-deployment.md#device-approval) explains.

## Initialize the kit

This configuration runs on testnet with the values of [Network values](README.md#network-values):

```kotlin
import com.soneso.stellar.sdk.smartaccount.JsWebAuthnProvider

suspend fun createKit(): OZSmartAccountKit {
    val config = OZSmartAccountConfig(
        rpcUrl = "https://soroban-testnet.stellar.org",
        networkPassphrase = Network.TESTNET.networkPassphrase,
        accountWasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1",
        webauthnVerifierAddress = "CB26VN37RCVNTHJZDEPK6IRO2MMTS3Z2IEO5JD5BINY2OOJ5KKJG7NKY",
        relayerUrl = "https://smart-account-relayer-proxy-next.soneso.workers.dev",
        webauthnProvider = JsWebAuthnProvider(rpId = "localhost", rpName = "My Stellar Wallet"),
        storage = createStorage()
    )
    return OZSmartAccountKit.create(config)
}
```

The `rpId` of `localhost` suits a page served from `localhost`; use your domain in production.

## Troubleshooting

**`WebAuthnException.Cancelled`.** The browser reported `NotAllowedError`: the user closed the passkey dialog, the prompt timed out, the page lost focus during the prompt, or a browser setting or extension blocked the request.

**`RegistrationFailed` or `AuthenticationFailed` with "Security error".** The `rpId` is neither the page's domain nor a registrable parent of it, or the page is not a secure context.

**`RegistrationFailed` or `AuthenticationFailed` with "aborted or timed out".** The browser reported `AbortError`: it aborted the request.

**`WebAuthnException.NotSupported`.** The environment has no `navigator.credentials`, as in Node.js, or the browser does not support the requested operation. For tests outside a browser, implement the `WebAuthnProvider` interface yourself.

**Passkey prompt inside an iframe.** A cross-origin iframe can use passkeys only when the embedding page allows them with `allow="publickey-credentials-create; publickey-credentials-get"` on the iframe element and its `Permissions-Policy` does not deny these features.

**Relayer requests fail in the browser.** The relayer must answer the browser's CORS preflight for your origin and allow the `Content-Type`, `X-Client-Name`, and `X-Client-Version` request headers.
