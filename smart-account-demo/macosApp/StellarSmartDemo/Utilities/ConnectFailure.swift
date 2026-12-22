//
//  ConnectFailure.swift
//  StellarSmartDemo
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

import Foundation
import shared

/// Reports a failed connect: a Kotlin cancellation stays silent, a dismissed passkey prompt is an
/// activity log note, and any other failure goes to `showError` and the activity log as an error.
func reportConnectFailure(_ error: Error, showError: (String) -> Void) {
    let kind = KotlinInterop.operationError(error)
    guard kind != .cancelled else { return }
    if kind == .dismissed {
        ActivityLogState.shared.info(message: "Passkey authentication cancelled")
    } else {
        let message = error.localizedDescription
        showError(message)
        ActivityLogState.shared.error(message: "Connection failed: \(message)")
    }
}
