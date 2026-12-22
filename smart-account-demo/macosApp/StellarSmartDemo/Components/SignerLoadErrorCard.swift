//
//  SignerLoadErrorCard.swift
//  Smart Account Demo
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

import SwiftUI

/// Shows why the signers could not be loaded, with a button that loads them and submits again;
/// the button is disabled while `isEnabled` is false, as the screen's submit button is.
struct SignerLoadErrorCard: View {
    let message: String
    let onRetry: () -> Void
    var isEnabled: Bool = true

    var body: some View {
        InfoCard(color: .error) {
            VStack(alignment: .leading, spacing: 8) {
                Text(message)
                    .font(.system(size: 13))
                    .foregroundColor(Material3Colors.onErrorContainer)
                    .textSelection(.enabled)
                    .frame(maxWidth: .infinity, alignment: .leading)
                Button("Try Again", action: onRetry)
                    .disabled(!isEnabled)
            }
        }
    }
}
