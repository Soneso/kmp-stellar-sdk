//
//  CancellableBridgeCall.swift
//  StellarSmartDemo
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

import Foundation
import shared

/// Runs a bridge call that takes a `BridgeCancellation`. Cancelling the calling task cancels the
/// Kotlin coroutine of the call, which then throws a cancellation.
func cancellableBridgeCall<T>(_ call: (BridgeCancellation) async throws -> T) async throws -> T {
    let cancellation = BridgeCancellation()
    return try await withTaskCancellationHandler {
        try await call(cancellation)
    } onCancel: {
        cancellation.cancel()
    }
}
