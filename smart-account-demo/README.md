# Smart account demo app

A Kotlin Multiplatform application for testing the Smart Account Kit SDK with WebAuthn passkey authentication on Stellar testnet. The app covers wallet creation, token transfers, multi-signer authorization, and on-chain context rule management. An agent-signer flow delegates scoped, spend-capped authority to an autonomous agent.

The primary purpose of this app is to test and validate the SDK implementation across platforms. It is not intended as a production application template.

Supported platforms: Android, iOS, macOS, and Web. Android, iOS, and Web use Compose Multiplatform for the UI. macOS uses a SwiftUI app with a Kotlin bridge to the shared business logic.

## Features

The demo includes 10 screens. The macOS app has screens 1 to 8. Delegate to an Agent, the Approval Inbox, and the dashboard bell are in the Android, iOS, and web apps.

### 1. Main Dashboard
Shows wallet status with XLM and DEMO token balances and an approval-inbox bell that badges pending agent escalations. It also offers navigation to all screens, an activity log of SDK operations, balance refresh, and wallet disconnect.

### 2. Wallet Creation
Collects a username, registers a passkey with the platform's WebAuthn provider, and deploys a smart account contract to testnet. It then funds the wallet with XLM from Friendbot and mints 10,000 DEMO tokens. Displays the credential ID, contract address, transaction hash, and initial balances on completion. When the mint fails, the wallet is still created and the result shows "DEMO mint failed:" with the reason in place of a DEMO balance. With "Auto-deploy after passkey registration" off, creation registers the passkey and signs the deployment without connecting. An existing connection is preserved and a disconnected app stays disconnected. Deploy the pending wallet from its creation result or Connect Wallet, Pending Deployments. A confirmed deployment with a later failure shows that error without a Deploy action.

### 3. Wallet Connection
A passkey connects only to the wallet it created or one confirmed for it on this device. Every connect, including a restored session, checks that the wallet runs an accepted build (see [Configuration](#configuration)). The passkey's rule must be unexpired and hold it exactly once: rule 0 for the creating passkey, the recorded rule for an added one. A record on this device is this device's approval of a passkey for a wallet; a pending creation record grants none. With that approval a connect skips the wallet's creation history; without it, the SDK verifies that history. At start the app tries to restore the saved session without a prompt; Disconnect clears it. When the app has saved a wallet's passkey ID and address, the disconnected main screen shows its address and **Connect to Your Wallet** in place of Create Wallet; the button connects to that wallet after one passkey prompt. The Connect Wallet screen offers:
- **Connect with Passkey** -- restores a usable saved session. Otherwise it asks for a passkey and opens the wallet it created or the wallet this device approved it for.
- **Open Wallet by Address** -- opens the wallet at the address you enter without a passkey. The SDK checks only that a contract with an accepted build is there. Every signing action asks which signers sign, and the Approval Inbox cannot approve.
- **Pending Deployments** -- deploys a credential whose passkey was registered but whose deployment did not complete. A confirmed wallet connects even if funding fails afterwards.

### 4. Transfer
Send XLM or DEMO tokens from the connected smart account to a G or C address other than the wallet itself. When the account has multiple signers (from context rules), a signer picker allows selecting which signers co-authorize the transaction. Supports both single-passkey and multi-signer transfer paths. Signing with a passkey signer triggers a WebAuthn authentication ceremony to sign the Soroban authorization entry.

### 5. Context Rules
Lists the account's authorization rules with IDs 0 to 24. Each rule card shows its ID, name, context type (Default, CallContract, CreateContract, CreateContractExternalRef), signers, policies, and expiry. Supports expanding rules for details, removing rules (the last rule cannot be removed), and opening the rule builder to create or edit rules.

### 6. Context Rule Builder
Form for creating or editing a context rule. Configure the context type, rule name, and optional expiry (a ledger offset converted to an absolute ledger). Add signers (passkey, delegated G-address, raw Ed25519) and policy contracts (threshold, spending limit, weighted threshold) with their parameters. In edit mode, you can rename the rule, change its expiry, add or remove signers, and add, remove, or change policies. Edits use separate transactions, and some policy changes take two; completed transactions remain after a failure. When an edit adds signers, it applies the name and signer changes and stops; edit the rule again to apply the policy and expiry changes. The result card offers to let each passkey registered in that submission connect on this device. Removing a passkey signer or its rule removes its record on this device unless the passkey can still connect.

### 7. Account Signers
Displays the unique signers of the rules Context Rules lists. Each shows its type (passkey, delegated G-address, raw Ed25519), identifier, and the rules it belongs to. An added passkey without a record on this device, such as one added on another device, gets "Confirm on this device" to connect here. The button needs a connection with a passkey that has a record here. It shows one passkey prompt and sends no transaction.

### 8. Approve
Grants an allowance on the DEMO token to another address and reads the allowance back. This screen demonstrates an arbitrary contract call with single-signer and multi-signer support. Unlike Transfer, which uses the dedicated transfer helper, Approve invokes the token's `approve` function through the generic contract-call path.

### 9. Delegate to an Agent
Opens from Context Rules (Delegate to Agent). Creates an on-chain context rule that scopes a raw Ed25519 agent key to one token contract. The rule sets a spending cap per rolling ledger window and an expiry. The agent can then sign transfers within that scope without a passkey. The result card displays the agent public key and offers the token contract and transaction hash as copyable values.

### 10. Approval Inbox
Reached from the bell on the Main Dashboard, which badges the count of pending escalations. When the agent attempts an over-cap call, the call is rejected and the agent escalates it to the coordination server. The inbox lists each pending request with its decoded call. The user approves it, signing with the owner's passkey while the SDK selects the authorizing rule, or rejects it. An approved request shows its on-chain transaction hash as a copyable value. If the SDK cannot select one authorizing rule (error 7003), nothing is submitted and the request stays pending. The inbox approves with the owner's passkey alone, so an authorizing rule without policies must have that passkey as its only signer. "Retry report" appears when the call succeeded but notifying the agent failed: it resends the report without repeating the call.

## Architecture

SDK integration starts in `shared/src/commonMain/kotlin/com/soneso/smartdemo/flows/`; the macOS SwiftUI app reaches it through the Kotlin bridge in `shared/src/macosMain/`.

## Agent-signer flow

Two Kotlin Gradle modules support the agent-signer flow of screens 9 and 10:

- `:smart-account-demo:coordination-server` -- a Ktor (CIO) JVM service that relays escalated calls between the agent and the app.
- `:smart-account-demo:reference-agent` -- a Kotlin JVM executable that connects to the smart account headlessly (`connectToContract`), attempts a token transfer, and escalates over-cap calls.

Configure and run both with the [end-to-end runbook](documentation/agent-flow.md).

## Prerequisites

### All platforms
- JDK 17+; the Gradle wrapper provides Gradle and Kotlin
- The demo builds against the SDK source on branch `oz-hardening`, not a released version.

### Android
- Android SDK platform 35 to build; devices and emulators need API 28+ (Android 9, Credential Manager passkeys)
- Google Play services on the device or emulator
- See [ANDROID_SETUP.md](ANDROID_SETUP.md) for Digital Asset Links configuration

### iOS
- Xcode 15.0+
- xcodegen: `brew install xcodegen`
- iOS 16.0+ deployment target (required for passkey support)
- swift-sodium package (Clibsodium product) for libsodium

### macOS
- Xcode 15.0+
- xcodegen: `brew install xcodegen`
- macOS 13.0+ (Ventura); Touch ID recommended (falls back to system password)
- libsodium from Homebrew: `brew install libsodium`

### Web
- A browser with WebAuthn support
- Node.js `^20.19.0 || >=22.12.0`; run `npm ci` in `smart-account-demo/webApp` once before the Vite tasks

## Building and Running

### Android

```bash
# Build and install on connected device
./gradlew :smart-account-demo:androidApp:installDebug
```

Passkeys require a configured domain with a hosted `assetlinks.json` file. See [ANDROID_SETUP.md](ANDROID_SETUP.md) for setup steps.

### iOS

```bash
# Build the Kotlin framework
./gradlew :smart-account-demo:shared:linkDebugFrameworkIosSimulatorArm64

# Generate Xcode project and open
cd smart-account-demo/iosApp
xcodegen generate
open StellarSmartDemo.xcodeproj
```

In Xcode:
1. Resolve packages: File -> Packages -> Resolve Package Versions (downloads swift-sodium and reown-swift dependencies).
2. Set your signing team: select the StellarSmartDemo target -> Signing & Capabilities -> Team. This is required for both simulator and device builds and must be set after every `xcodegen generate`.
3. Select the StellarSmartDemo scheme and an iOS 16.0+ simulator.
4. Run (Cmd+R).

**Switching between simulator and physical device:**

The framework dependency in `project.yml` must match the target platform. After changing it, run `xcodegen generate` to regenerate the Xcode project, then set your signing team again.

| Target | Framework path in `project.yml` |
|--------|---------------------------------------|
| Simulator | `../shared/build/bin/iosSimulatorArm64/debugFramework/shared.framework` |
| Physical device | `../shared/build/bin/iosArm64/debugFramework/shared.framework` |

The pre-build script automatically builds the correct Kotlin framework based on the selected target platform. You only need to change the framework dependency path and regenerate.

### macOS

```bash
# Install libsodium
brew install libsodium

# Build the Kotlin framework
./gradlew :smart-account-demo:shared:linkDebugFrameworkMacosArm64

# Generate Xcode project and open
cd smart-account-demo/macosApp
xcodegen generate
open StellarSmartDemo.xcodeproj
```

In Xcode, select the StellarSmartDemo scheme, set destination to "My Mac", and run (Cmd+R).

**Associated Domains developer mode** (required on macOS): without it, passkey operations fail with "Application is not associated with domain". Run once:

```bash
sudo swcutil developer-mode -e true
```

Launch the app from Xcode with the debugger attached so the `?mode=developer` entitlement takes effect; the built `.app` started directly does not get it.

### Web

```bash
# Build once and start the Vite development server
./gradlew :smart-account-demo:webApp:viteDev

# Production build
./gradlew :smart-account-demo:webApp:productionDist
# Output: smart-account-demo/webApp/dist/

# Preview production build
./gradlew :smart-account-demo:webApp:vitePreview
```

`viteDev` builds the Kotlin code once; rerun it after a code change. The web app uses the page's hostname as the RP ID. Open it on `localhost`, not `127.0.0.1`, because an IP address cannot be an RP ID.

## Passkey / WebAuthn Configuration

Passkeys are bound to a Relying Party (RP) ID. The Android, iOS, and macOS apps require a domain association linking the app to the RP domain.

| Platform | Association Mechanism | Dev Configuration |
|----------|----------------------|-------------------|
| Web | Automatic (current hostname) | Works on `localhost` out of the box |
| Android | `assetlinks.json` at `/.well-known/` | Requires a hosted domain |
| iOS | Associated Domains entitlement + `apple-app-site-association` | `?mode=developer`: direct AASA fetch; needs development signing |
| macOS | Associated Domains entitlement + `apple-app-site-association` | `?mode=developer` + `swcutil developer-mode -e true` |

See [PASSKEY_SETUP.md](PASSKEY_SETUP.md) for full configuration details, including custom domain setup for production.

## Configuration

All testnet configuration lives in `shared/src/commonMain/kotlin/com/soneso/smartdemo/config/DemoConfig.kt`:

| Setting | Description |
|---------|-------------|
| `RPC_URL` | Soroban RPC endpoint |
| `NETWORK_PASSPHRASE` | Stellar testnet passphrase |
| `DEFAULT_RELAYER_URL` | Fee-sponsored submission: `https://smart-account-relayer-proxy-next.soneso.workers.dev`. Without it, deployments and wallet transactions cannot be sent (error 5003). |
| `DEFAULT_INDEXER_URL` | Lookup: `https://testnet.mercurydata.app/rest/smart-account-indexer`; an empty string uses the SDK's default testnet indexer. |
| `DEFAULT_RP_ID` | WebAuthn Relying Party ID (`soneso.com`) for Android, iOS, and macOS |
| `RP_NAME` | Display name for passkey prompts |
| `REOWN_PROJECT_ID` | Reown project ID for external-wallet connect on Android and iOS; register one free at [cloud.reown.com](https://cloud.reown.com/). Empty by default, which hides wallet connection there; Freighter on the web works without it. |
| `MAX_CONTEXT_RULE_SCAN_ID` | The SDK scans rule IDs from 0 up to one less than this value (default `25`: IDs 0 to 24) |
| `COORDINATION_URL` | Coordination server of the agent-signer flow (`http://localhost:8787`). The Android emulator reaches the host as `10.0.2.2`, not `localhost`. |
| `COORDINATION_TOKEN` | Its access token (default `dev-token-change-me`); start the coordination server with the same `--token` |

`ACCEPTED_WASM_HASHES` lists the accepted builds, OpenZeppelin stellar-contracts v0.8.0 and v0.7.0, which the reference agent also accepts. A wallet with other code does not connect (`WalletException.CodeNotAccepted`, 2005).

DEMO token settings (`DEMO_TOKEN_*`) deploy and mint the test token; its admin seed is public on purpose, since the demo runs on testnet only.

The demo signs legacy `ADDRESS` authorization, not `ADDRESS_V2`, because its relayer cannot parse the newer format and external wallets may not sign it. Transactions still work.

## External Wallet Connection

The demo supports connecting an external Stellar wallet (Freighter) as a delegated signer, as an alternative to entering a secret key manually.

| Platform | Method | Requirement |
|----------|--------|-------------|
| Web | Freighter browser extension | Install from [freighter.app](https://www.freighter.app/) |
| Android | WalletConnect v2 (Reown) | Freighter Mobile on the same device |
| iOS | WalletConnect v2 (Reown) | Freighter Mobile on the same device |
| macOS | Not available | Use secret key entry |

Simulators and emulators hide the wallet connection buttons, since WalletConnect needs the wallet app on a real device.

### iOS App Group

The iOS app's entitlements include the App Group `group.com.soneso.stellar.smartdemo`, which Reown uses for session storage. To run on a physical iOS device, register this App Group in your Apple Developer account:

1. Go to [developer.apple.com](https://developer.apple.com/account/resources/identifiers/list/applicationGroup) -> Certificates, Identifiers & Profiles -> Identifiers -> App Groups
2. Click **+** and register `group.com.soneso.stellar.smartdemo`
3. In Xcode, refresh the App Group capability (Signing & Capabilities -> App Groups -> refresh button)

## License

Copyright 2026 Soneso

Licensed under the Apache License, Version 2.0. See [LICENSE](../LICENSE).
