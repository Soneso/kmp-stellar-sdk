//
//  MacOSBridgeWrapper.swift
//  StellarSmartDemo
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

import SwiftUI
import shared

/// Centralized wrapper for `MacOSBridge` that enables injection via `@EnvironmentObject`.
///
/// The native macOS SwiftUI app uses this class to hold a single `MacOSBridge` instance shared
/// across the entire view hierarchy. It removes the need for every view to instantiate its own
/// bridge and ensures that all views call into the same Kotlin state.
///
/// Swift-observable state is limited to `isKitInitialized`, which mirrors the Kotlin
/// `DemoState.kit != null` flag. All other state lives in `AppState`. Views observe
/// `bridgeWrapper.isKitInitialized` to gate actions that require a fully initialized kit.
///
/// Usage:
/// ```swift
/// // Root app
/// @main
/// struct StellarSmartDemoApp: App {
///     @StateObject private var bridgeWrapper = MacOSBridgeWrapper()
///
///     var body: some Scene {
///         WindowGroup {
///             MainScreen()
///                 .environmentObject(bridgeWrapper)
///         }
///     }
/// }
///
/// // Any child view
/// struct WalletCreationScreen: View {
///     @EnvironmentObject var bridgeWrapper: MacOSBridgeWrapper
///
///     var canCreate: Bool { bridgeWrapper.isKitInitialized && !username.isEmpty }
/// }
/// ```
final class MacOSBridgeWrapper: ObservableObject {

    /// The shared Kotlin bridge instance.
    ///
    /// Exposes all smart account flows as Swift-callable async functions, including:
    /// - `initializeKit()` — initialize the Smart Account Kit on startup.
    /// - `createWallet(username:onProgress:)` — passkey registration + contract deployment.
    /// - `restoreSession()` / `connectWithPasskey()` / `openWalletByAddress(contractAddress:)` — session restore and connection.
    /// - `transfer(tokenContract:recipient:amount:)` — single-signer token transfer.
    /// - `multiSignerTransfer(tokenContract:recipient:amount:signerDescriptors:delegatedSecretKeys:ed25519SecretKeys:)` — multi-signer token transfer.
    /// - `multiSignerApproveAllowance(tokenContract:spenderAddress:amount:expirationLedgerOffset:signerDescriptors:delegatedSecretKeys:ed25519SecretKeys:)` — multi-signer allowance approval.
    /// - `validateEd25519Key(secretHex:expectedPublicKeyHex:)` — validate an Ed25519 seed hex against a known public key.
    /// - `loadContextRules()` / `addContextRule(...)` / `removeContextRule(_:)` — context rule management.
    /// - `loadAccountSigners()` — enumerate all signers registered on the account.
    /// - `getActivityLogEntries()` — fetch the current activity log snapshot.
    /// - `refreshBalances()` — refresh XLM and DEMO token balances.
    /// - `disconnect()` — disconnect the active session.
    ///
    /// All mutating operations are Kotlin `suspend` functions; call them from a `Task` block.
    let bridge = MacOSBridge()

    /// Whether `bridge.initializeKit()` has completed successfully.
    ///
    /// Mirrors the Kotlin `DemoState.kit != null` state. Set to `true` by `startDemo(appState:)`
    /// after `initializeKit()` returns without throwing. Views use this to gate actions that require
    /// a fully initialized Smart Account Kit (e.g., wallet creation and connection).
    @Published var isKitInitialized: Bool = false

    /// The app's one start, shared by every window; nil before it began or after its
    /// initialization failed.
    @MainActor private var startTask: Task<Error?, Never>?

    /// Creates the wrapper and the underlying `MacOSBridge`.
    ///
    /// No additional initialization is required here. Call `startDemo(appState:)` from each
    /// window's root view before any user interaction.
    init() {}

    /// Starts the demo once for all windows: initializes the kit, then restores the saved session
    /// without a prompt. `appState.isStarting` is true until the start ended, so the creation and
    /// connection entries wait for it. Every window awaits the same run, which a disappearing view
    /// does not cancel. Returns the initialization error, after which the next call starts again.
    @MainActor
    func startDemo(appState: AppState) async -> Error? {
        if let running = startTask {
            return await running.value
        }
        appState.isStarting = true
        let task = Task { @MainActor [bridge] () -> Error? in
            var failure: Error? = nil
            do {
                try await bridge.initializeKit()
                self.isKitInitialized = true
                // The restore writes its own failures to the activity log; only a cancellation
                // throws, and it changes nothing here.
                try? await bridge.restoreSession()
            } catch {
                failure = error
            }
            appState.sync(from: bridge)
            appState.isStarting = false
            return failure
        }
        startTask = task
        let failure = await task.value
        if failure != nil, startTask == task {
            startTask = nil
        }
        return failure
    }
}
