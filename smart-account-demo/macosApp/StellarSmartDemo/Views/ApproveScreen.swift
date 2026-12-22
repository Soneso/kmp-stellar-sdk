//
//  ApproveScreen.swift
//  StellarSmartDemo
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

import SwiftUI
import shared

/// Token allowance approval screen: select token, enter spender address, amount, and
/// expiration, then submit the approval.
///
/// When the connected smart account has multiple registered signers a signer picker sheet
/// is presented so the user can choose which signers co-authorize the transaction. The
/// approval logic mirrors the Compose `ApproveScreen` exactly:
/// - Single passkey path: `MacOSBridge.approveAllowance(...)`.
/// - Multi-signer path: `MacOSBridge.multiSignerApproveAllowance(...)` after the picker confirms.
struct ApproveScreen: View {

    // MARK: - Environment

    @EnvironmentObject var bridgeWrapper: MacOSBridgeWrapper
    @EnvironmentObject var appState: AppState
    @ObservedObject var toastManager: ToastManager
    @Environment(\.dismiss) private var dismiss

    // MARK: - Expiration constants

    private static let expirationLabels = ["1 day", "10 days", "30 days"]
    private static let expirationOffsets: [Int32] = [17_280, 172_800, 518_400]

    // MARK: - Form state

    @State private var spender = ""
    @State private var amount = ""
    @State private var selectedExpirationIndex = 0

    // MARK: - Operation state

    @State private var isLoading = false
    @State private var errorMessage: String? = nil
    @State private var txHash: String? = nil
    @State private var currentAllowance: String? = nil
    @State private var allowanceFetched = false
    /// Snapshot of the spender captured at submit time for the success card.
    @State private var submittedSpender = ""
    /// Snapshot of the amount captured at submit time for the success card.
    @State private var submittedAmount = ""

    // MARK: - Signer state

    /// The signers and the requirement loaded when the user submitted; the sheet shows them.
    @State private var signerChoice: SignerChoiceBridge? = nil
    /// Why the signers could not be loaded; nothing was submitted.
    @State private var signerLoadError: String? = nil

    // MARK: - Signer picker

    @State private var showSignerPicker = false
    /// Whether the signer sheet closed through its confirm button, which starts the submission.
    @State private var signerPickerConfirmed = false

    // MARK: - Init

    init(toastManager: ToastManager) {
        self.toastManager = toastManager
    }

    // MARK: - Derived state

    private var spenderError: String? {
        guard !spender.isEmpty else { return nil }
        return FormValidation.validateRecipient(spender)
    }

    private var amountError: String? {
        guard !amount.isEmpty else { return nil }
        return FormValidation.validateAmount(amount)
    }

    /// Whether the approve can be submitted, from its button or from Try Again.
    private var canApprove: Bool {
        isFormValid && !isLoading && bridgeWrapper.isKitInitialized
    }

    private var isFormValid: Bool {
        !spender.isEmpty &&
        !amount.isEmpty &&
        spenderError == nil &&
        amountError == nil &&
        appState.demoTokenContractId != nil
    }

    // MARK: - Body

    var body: some View {
        ScrollView {
            VStack(spacing: 16) {
                if !appState.isConnected {
                    NotConnectedCard(
                        message: "No wallet connected. Please connect a wallet first.",
                        onGoBack: { dismiss() }
                    )
                } else {
                    infoCard
                    balanceCard
                    tokenContractCard
                    spenderField
                    amountField
                    expirationPicker
                    if let error = errorMessage {
                        ErrorCard(message: error)
                    }
                    if let loadError = signerLoadError {
                        SignerLoadErrorCard(message: loadError, onRetry: handleApproveTap, isEnabled: canApprove)
                    }
                    if txHash == nil {
                        approveButton
                    }
                    if txHash != nil {
                        successCard
                        newApproveButton
                        goToMainButton
                    }
                    Spacer().frame(height: 16)
                }
            }
            .padding(16)
        }
        .background(Material3Colors.background)
        .navigationToolbar(title: "Approve")
        .sheet(isPresented: $showSignerPicker, onDismiss: {
            // Any close other than confirm, Escape included, submits nothing.
            if !signerPickerConfirmed { isLoading = false }
            signerPickerConfirmed = false
        }) {
            SignerPickerSheet(
                signers: KotlinInterop.toArray(signerChoice?.signers, as: SignerInfoBridge.self),
                activeCredentialId: appState.credentialId,
                description: "Choose which signers co-authorize this approval. " +
                    "For Stellar account signers, enter the secret key to enable signing.",
                requirementRuleName: signerChoice?.requirementRuleName,
                requiredIds: signerChoice?.requiredIdentifiers ?? [],
                preselectedIds: signerChoice?.preselectedIdentifiers ?? [],
                onConfirm: { selected, secretKeys, ed25519Secrets in
                    signerPickerConfirmed = true
                    showSignerPicker = false
                    performMultiSignerApprove(
                        selected: selected,
                        secretKeys: secretKeys,
                        ed25519Secrets: ed25519Secrets
                    )
                },
                onDismiss: { showSignerPicker = false },
                bridge: bridgeWrapper.bridge
            )
        }
    }

    // MARK: - Info card

    private var infoCard: some View {
        InfoCard(title: "Token Allowance", color: .variant) {
            Text(
                "Approve a token spending allowance for another address. " +
                "The spender can transfer up to the approved amount from your " +
                "smart account until the allowance expires."
            )
            .font(.system(size: 13))
            .foregroundStyle(Material3Colors.onSurfaceVariant)
        }
    }

    // MARK: - Balance card

    private var balanceCard: some View {
        BalanceRows(
            label: "DEMO Balance",
            labelFont: .system(size: 12, weight: .semibold),
            labelColor: Material3Colors.onPrimaryContainer,
            values: ["\(appState.demoTokenBalance ?? "0.0") DEMO"],
            valueFont: .system(size: 15, weight: .bold),
            valueColor: Material3Colors.onPrimaryContainer
        )
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Material3Colors.primaryContainer)
        .cornerRadius(8)
    }

    // MARK: - Token contract card

    private var tokenContractCard: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text("Token Contract")
                .font(.system(size: 12, weight: .semibold))
                .foregroundStyle(Material3Colors.onSurfaceVariant)

            Text(appState.demoTokenContractId != nil
                ? "DEMO (\(appState.demoTokenContractId!))"
                : "DEMO token not deployed"
            )
            .font(.system(.callout, design: .monospaced))
            .foregroundStyle(Material3Colors.onSurfaceVariant)
            .lineLimit(2)
            .truncationMode(.middle)
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Material3Colors.surfaceVariant)
        .cornerRadius(8)
    }

    // MARK: - Spender field

    private var spenderField: some View {
        ValidationTextField(
            label: "Spender Address",
            text: $spender,
            error: spenderError,
            placeholder: "G... or C...",
            helperText: "Address to grant the allowance to",
            isMonospace: true,
            isEnabled: !isLoading && txHash == nil
        )
        .onChange(of: spender) { _ in errorMessage = nil }
    }

    // MARK: - Amount field

    private var amountField: some View {
        ValidationTextField(
            label: "Amount",
            text: $amount,
            error: amountError,
            placeholder: "e.g. 10.0",
            helperText: "Amount to approve",
            isEnabled: !isLoading && txHash == nil
        )
        .onChange(of: amount) { _ in errorMessage = nil }
    }

    // MARK: - Expiration picker

    private var expirationPicker: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text("Expiration")
                .font(.system(size: 12, weight: .medium))
                .foregroundStyle(Material3Colors.onSurfaceVariant)

            Picker("", selection: $selectedExpirationIndex) {
                ForEach(0..<ApproveScreen.expirationLabels.count, id: \.self) { index in
                    Text(ApproveScreen.expirationLabels[index]).tag(index)
                }
            }
            .pickerStyle(.segmented)
            .disabled(isLoading || txHash != nil)
            .opacity((isLoading || txHash != nil) ? 0.5 : 1.0)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    // MARK: - Approve button

    private var approveButton: some View {
        LoadingButton(
            action: handleApproveTap,
            isLoading: isLoading,
            isEnabled: canApprove,
            icon: "checkmark.seal",
            text: "Approve",
            loadingText: "Approving...",
            style: .filled
        )
    }

    // MARK: - Success card

    private var successCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Approve Successful")
                .font(.headline)
                .fontWeight(.bold)
                .foregroundStyle(Material3Colors.onPrimaryContainer)

            if let hash = txHash {
                CopyableField(
                    label: "Transaction Hash",
                    value: hash,
                    textColor: Material3Colors.onPrimaryContainer,
                    labelColor: Material3Colors.onPrimaryContainer,
                    monospace: true,
                    onCopy: { toastManager.show("Transaction hash copied to clipboard") }
                )
            }

            VStack(alignment: .leading, spacing: 2) {
                Text("Amount Approved")
                    .font(.caption)
                    .fontWeight(.bold)
                    .foregroundStyle(Material3Colors.onPrimaryContainer)

                Text("\(submittedAmount) DEMO")
                    .font(.system(size: 14, weight: .bold))
                    .foregroundStyle(Material3Colors.onPrimaryContainer)
            }

            VStack(alignment: .leading, spacing: 2) {
                Text("Spender")
                    .font(.caption)
                    .fontWeight(.bold)
                    .foregroundStyle(Material3Colors.onPrimaryContainer)

                Text(submittedSpender)
                    .font(.system(.callout, design: .monospaced))
                    .foregroundStyle(Material3Colors.onPrimaryContainer)
                    .lineLimit(1)
                    .truncationMode(.tail)
            }

            VStack(alignment: .leading, spacing: 2) {
                Text("Current Allowance")
                    .font(.caption)
                    .fontWeight(.bold)
                    .foregroundStyle(Material3Colors.onPrimaryContainer)

                Text({
                    if let allowance = currentAllowance {
                        return "\(allowance) DEMO"
                    } else if allowanceFetched {
                        return "Unable to fetch"
                    } else {
                        return "Loading..."
                    }
                }())
                .font(.system(size: 14, weight: .bold))
                .foregroundStyle(Material3Colors.onPrimaryContainer)
            }
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Material3Colors.primaryContainer)
        .cornerRadius(8)
    }

    // MARK: - Post-success buttons

    private var newApproveButton: some View {
        LoadingButton(
            action: resetForm,
            isLoading: false,
            isEnabled: true,
            text: "New Approve",
            loadingText: "",
            style: .filled
        )
    }

    private var goToMainButton: some View {
        LoadingButton(
            action: { dismiss() },
            isLoading: false,
            isEnabled: true,
            text: "Go to Main Screen",
            loadingText: "",
            style: .outlined
        )
    }

    // MARK: - Actions

    /// Called when the Approve button is tapped.
    ///
    /// Disables the form at once, then loads the signers and the requirement of the
    /// authorizing rule. The connected passkey alone signs without the sheet; any other
    /// signer opens it. A failed load submits nothing and offers a retry.
    private func handleApproveTap() {
        guard !isLoading, isFormValid else { return }
        isLoading = true
        errorMessage = nil
        signerLoadError = nil
        let tokenContract = resolveTokenContract()
        Task {
            let load = await SignerSelectionSupport.loadSignerChoice(
                bridge: bridgeWrapper.bridge,
                contractAddress: tokenContract,
                action: "Approving"
            )
            await MainActor.run {
                switch load {
                case .loaded(let choice):
                    if choice.connectedPasskeyOnly {
                        performSingleSignerApprove()
                    } else {
                        signerChoice = choice
                        showSignerPicker = true
                    }
                case .failed(let message):
                    signerLoadError = message
                    isLoading = false
                case .needsPasskeyConnection(let message):
                    errorMessage = message
                    isLoading = false
                case nil:
                    isLoading = false
                }
            }
        }
    }

    /// Executes a simple passkey-authenticated approve.
    private func performSingleSignerApprove() {
        let tokenContract = resolveTokenContract()
        // Validators accept surrounding whitespace by trimming; capture the same
        // trimmed values so the bridge never sees padded input.
        let capturedSpender = spender.trimmingCharacters(in: .whitespaces)
        let capturedAmount = amount.trimmingCharacters(in: .whitespaces)
        let capturedOffset = ApproveScreen.expirationOffsets[selectedExpirationIndex]

        isLoading = true
        errorMessage = nil
        ActivityLogState.shared.info(
            message: "Approving \(capturedAmount) DEMO for \(capturedSpender.prefix(8))..."
        )
        appState.syncActivityLog(from: bridgeWrapper.bridge)

        Task {
            do {
                let result = try await bridgeWrapper.bridge.approveAllowance(
                    tokenContract: tokenContract,
                    spenderAddress: capturedSpender,
                    amount: capturedAmount,
                    expirationLedgerOffset: capturedOffset
                )

                await MainActor.run {
                    applyApproveResult(
                        result,
                        tokenContract: tokenContract,
                        spender: capturedSpender,
                        amount: capturedAmount
                    )
                }
            } catch {
                await MainActor.run {
                    defer { isLoading = false }
                    guard KotlinInterop.operationError(error) != .cancelled else { return }
                    handleApproveError(error.localizedDescription)
                }
            }
        }
    }

    /// Called by the signer picker sheet on confirmation.
    ///
    /// Determines whether to use the single-passkey path (only the connected passkey was
    /// chosen) or the multi-signer path.
    private func performMultiSignerApprove(
        selected: [SignerInfoBridge],
        secretKeys: [String: String],
        ed25519Secrets: [String: String] = [:]
    ) {
        let tokenContract = resolveTokenContract()
        // Validators accept surrounding whitespace by trimming; capture the same
        // trimmed values so the bridge never sees padded input.
        let capturedSpender = spender.trimmingCharacters(in: .whitespaces)
        let capturedAmount = amount.trimmingCharacters(in: .whitespaces)
        let capturedOffset = ApproveScreen.expirationOffsets[selectedExpirationIndex]

        isLoading = true
        errorMessage = nil

        let descriptors = selected.map { signer in
            SignerDescriptor(type: signer.type, value: signer.identifier)
        }

        // Determine if only the connected passkey was selected — use the simple path.
        let isSingleOwnPasskey = SignerSelectionSupport.isSingleOwnPasskey(
            selected: selected,
            connectedCredentialId: appState.credentialId
        )

        if isSingleOwnPasskey {
            ActivityLogState.shared.info(
                message: "Approving \(capturedAmount) DEMO for \(capturedSpender.prefix(8))..."
            )
        } else {
            ActivityLogState.shared.info(
                message: "Multi-signer approve: \(capturedAmount) DEMO " +
                    "for \(capturedSpender.prefix(8))... (\(descriptors.count) signer(s))"
            )
        }
        appState.syncActivityLog(from: bridgeWrapper.bridge)

        Task {
            do {
                let result: ApproveResult

                if isSingleOwnPasskey {
                    result = try await bridgeWrapper.bridge.approveAllowance(
                        tokenContract: tokenContract,
                        spenderAddress: capturedSpender,
                        amount: capturedAmount,
                        expirationLedgerOffset: capturedOffset
                    )
                } else {
                    result = try await bridgeWrapper.bridge.multiSignerApproveAllowance(
                        tokenContract: tokenContract,
                        spenderAddress: capturedSpender,
                        amount: capturedAmount,
                        expirationLedgerOffset: capturedOffset,
                        signerDescriptors: descriptors,
                        delegatedSecretKeys: secretKeys,
                        ed25519SecretKeys: ed25519Secrets
                    )
                }

                await MainActor.run {
                    applyApproveResult(
                        result,
                        tokenContract: tokenContract,
                        spender: capturedSpender,
                        amount: capturedAmount
                    )
                }
            } catch {
                await MainActor.run {
                    defer { isLoading = false }
                    guard KotlinInterop.operationError(error) != .cancelled else { return }
                    handleApproveError(error.localizedDescription)
                }
            }
        }
    }

    /// Applies a completed approve result on the main actor: records the submitted
    /// values for the success card and starts the allowance fetch on success, or
    /// routes the error message.
    private func applyApproveResult(
        _ result: ApproveResult,
        tokenContract: String,
        spender: String,
        amount: String
    ) {
        if result.success {
            submittedSpender = spender
            submittedAmount = amount
            txHash = result.hash
            appState.sync(from: bridgeWrapper.bridge)
            fetchCurrentAllowance(
                tokenContract: tokenContract,
                spenderAddress: spender
            )
        } else {
            handleApproveError(result.error ?? "Approve failed")
        }
        isLoading = false
    }

    /// Fetches the current allowance after a successful approve and updates the UI.
    private func fetchCurrentAllowance(tokenContract: String, spenderAddress: String) {
        Task {
            let allowance: String?
            do {
                allowance = try await bridgeWrapper.bridge.fetchAllowance(
                    tokenContract: tokenContract,
                    spenderAddress: spenderAddress
                )
            } catch {
                guard KotlinInterop.operationError(error) != .cancelled else { return }
                allowance = nil
            }
            await MainActor.run {
                currentAllowance = allowance
                allowanceFetched = true
            }
        }
    }

    /// Interprets the error message, sets `errorMessage`, and records the outcome in the
    /// activity log.
    ///
    /// User cancellation (Touch ID dismissed) is shown as a distinct informational message
    /// rather than a generic failure string.
    private func handleApproveError(_ message: String) {
        errorMessage = SignerSelectionSupport.interpretOperationError(
            message,
            failurePrefix: "Approve failed:",
            bridge: bridgeWrapper.bridge,
            appState: appState
        )
    }

    /// Resets all form and result state for a new approval.
    private func resetForm() {
        spender = ""
        amount = ""
        txHash = nil
        errorMessage = nil
        currentAllowance = nil
        allowanceFetched = false
        selectedExpirationIndex = 0
        submittedSpender = ""
        submittedAmount = ""
    }

    /// Returns the DEMO token contract address.
    private func resolveTokenContract() -> String {
        return appState.demoTokenContractId ?? ""
    }
}
