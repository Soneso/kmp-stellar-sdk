//
//  SignerSelectionSupport.swift
//  StellarSmartDemo
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

import Foundation
import shared

/// Shared helpers for the screens that run signer-authorized operations
/// (Transfer, Approve, Context Rules, and the rule builder).
///
/// Each of those screens loads the signers and the requirement of the
/// authorizing rule when the user submits, routes between the single-signer and
/// multi-signer submission paths, and interprets operation errors the same way. These helpers are the single home for that logic; the
/// screens keep their own `@State` and assign from the returned values.
enum SignerSelectionSupport {

    // MARK: - Signer loading

    /// Outcome of loading the signers when the user submits.
    enum SignerChoiceLoad {
        /// The signers and the requirement of the authorizing rule as they are now.
        case loaded(SignerChoiceBridge)
        /// The load failed; nothing may be submitted.
        case failed(String)
        /// No passkey is connected and there is no signer to pick; nothing may be submitted.
        /// Carries the line to show.
        case needsPasskeyConnection(String)
    }

    /// Loads the signers and the requirement of the rule that authorizes a call on
    /// `contractAddress`, from one read of the rules. `action` names the operation in the line
    /// shown when it needs a connected passkey, such as "Transferring".
    ///
    /// Returns nil for coroutine cancellation so callers preserve their current UI state.
    static func loadSignerChoice(
        bridge: MacOSBridge,
        contractAddress: String,
        action: String
    ) async -> SignerChoiceLoad? {
        do {
            let choice = try await bridge.loadSignerChoice(contractAddress: contractAddress)
            if choice.needsPasskeyConnection {
                return .needsPasskeyConnection(SignerRequirementKt.passkeyConnectionRequiredMessage(action: action))
            }
            return .loaded(choice)
        } catch {
            guard KotlinInterop.operationError(error) != .cancelled else { return nil }
            return .failed("The signers could not be loaded, so nothing was submitted: \(error.localizedDescription)")
        }
    }

    // MARK: - Submission routing

    /// Returns true when the picker selection is exactly the connected
    /// wallet's own passkey, in which case the simple single-passkey bridge
    /// call is used instead of the multi-signer call.
    static func isSingleOwnPasskey(
        selected: [SignerInfoBridge],
        connectedCredentialId: String?
    ) -> Bool {
        guard selected.count == 1,
              let only = selected.first,
              only.type.lowercased() == "passkey",
              let credId = connectedCredentialId,
              only.identifier == credId
        else { return false }
        return true
    }

    // MARK: - Operation error interpretation

    /// Interprets an operation error message, records the outcome in the
    /// activity log, and returns the message to display.
    ///
    /// User cancellation (Touch ID dismissed) maps to a distinct informational
    /// message rather than a generic failure string; any other failure is
    /// prefixed with `failurePrefix` (e.g. "Transfer failed:").
    @MainActor
    static func interpretOperationError(
        _ message: String,
        failurePrefix: String,
        bridge: MacOSBridge,
        appState: AppState
    ) -> String {
        let displayMessage: String
        if bridge.isUserCancellation(message: message) {
            displayMessage = "Passkey authentication cancelled"
            ActivityLogState.shared.info(message: "Passkey authentication cancelled")
        } else {
            displayMessage = "\(failurePrefix) \(bridge.describeAuthorizationFailure(message: message))"
            ActivityLogState.shared.error(message: message)
        }
        appState.syncActivityLog(from: bridge)
        return displayMessage
    }
}
