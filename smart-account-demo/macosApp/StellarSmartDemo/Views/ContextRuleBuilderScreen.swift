//
//  ContextRuleBuilderScreen.swift
//  StellarSmartDemo
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

import SwiftUI
import shared

// MARK: - ContextRuleBuilderScreen

/// Screen for creating or editing a context rule on a connected smart account.
///
/// Compose equivalent: `ContextRuleBuilderScreen.kt`.
///
/// Supports two modes:
/// - **Create mode** (`editRuleId == nil`): blank form with signers and policies.
/// - **Edit mode** (`editRuleId != nil`): pre-populated form; all sections (name, expiry,
///   signers, policies) can be modified. Uses the edit flow orchestrator for multi-operation
///   submission with progress tracking and auth guard handling.
///
/// Business logic lives in `ContextRuleBuilderViewModel`. The screen composes three
/// sub-views -- `RuleConfigSection`, `SignerManagementSection`, `PolicyManagementSection` --
/// and handles the submission result display.
struct ContextRuleBuilderScreen: View {

    // MARK: - Environment

    @EnvironmentObject var bridgeWrapper: MacOSBridgeWrapper
    @EnvironmentObject var appState: AppState
    @ObservedObject var toastManager: ToastManager
    @Environment(\.dismiss) private var dismiss

    // MARK: - ViewModel

    @StateObject private var viewModel: ContextRuleBuilderViewModel

    // MARK: - Init

    /// Called after a rule is successfully created or updated.
    var onRuleChanged: (() -> Void)?

    init(editRuleId: Int32? = nil, toastManager: ToastManager, onRuleChanged: (() -> Void)? = nil) {
        self._viewModel = StateObject(wrappedValue: ContextRuleBuilderViewModel(editRuleId: editRuleId))
        self.toastManager = toastManager
        self.onRuleChanged = onRuleChanged
    }

    // MARK: - Body

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                VStack(spacing: 16) {
                    if !appState.isConnected {
                        notConnectedCard
                    }

                    if viewModel.isLoadingRule {
                        loadingRuleIndicator
                    }

                    if let msg = viewModel.errorMessage {
                        ErrorCard(message: msg, font: .callout)
                            .id(ContextRuleBuilderViewModel.scrollAnchorError)
                    }

                    if let loadError = viewModel.signerLoadError {
                        SignerLoadErrorCard(message: loadError, onRetry: {
                            viewModel.start { await viewModel.submit(bridge: bridgeWrapper.bridge) }
                        }, isEnabled: isSubmitEnabled)
                    }

                    // Edit mode result card.
                    if viewModel.isEditing, let result = viewModel.editResult {
                        editResultCard(result)
                            .id(ContextRuleBuilderViewModel.scrollAnchorEditResult)
                    }

                    // Edit mode progress card.
                    if let progress = viewModel.submissionProgress, progress.isActive {
                        editProgressCard(progress)
                    }

                    // Create mode result card.
                    if !viewModel.isEditing && viewModel.hasSubmitted {
                        submissionResultCard
                            .id(ContextRuleBuilderViewModel.scrollAnchorCreateResult)
                    }

                    if appState.isConnected && !viewModel.isLoadingRule && !isFormHidden {
                        formContent
                    }

                    Spacer(minLength: 24)
                }
                .padding(16)
            }
            .background(Material3Colors.background)
            .frame(minWidth: 580, minHeight: 700)
            .navigationToolbar(title: viewModel.isEditing ? "Edit Context Rule" : "Add Context Rule")
            .task {
                let bridge = bridgeWrapper.bridge
                viewModel.loadConfig(bridge: bridge)
                viewModel.updateDemoTokenContractId(appState.demoTokenContractId)
                if viewModel.isEditing {
                    await viewModel.loadRuleForEdit(bridge: bridge)
                }
            }
            .sheet(isPresented: $viewModel.showSignerPicker) {
                SignerPickerSheet(
                    signers: viewModel.availableSignersForPicker,
                    activeCredentialId: appState.credentialId,
                    description: "Choose which signers co-authorize editing this context rule. " +
                        "For Stellar account signers, enter the secret key to enable signing.",
                    requirementRuleName: viewModel.signerChoice?.requirementRuleName,
                    requiredIds: viewModel.signerChoice?.requiredIdentifiers ?? [],
                    preselectedIds: viewModel.signerChoice?.preselectedIdentifiers ?? [],
                    onConfirm: { selected, secretKeys, ed25519Secrets in
                        viewModel.showSignerPicker = false
                        viewModel.start {
                            await viewModel.submitEditWithSigners(
                                bridge: bridgeWrapper.bridge,
                                selectedSigners: selected,
                                delegatedSecretKeys: secretKeys,
                                ed25519SecretKeys: ed25519Secrets
                            )
                            guard !Task.isCancelled else { return }
                            appState.sync(from: bridgeWrapper.bridge)
                        }
                    },
                    onDismiss: {
                        viewModel.showSignerPicker = false
                    },
                    bridge: bridgeWrapper.bridge
                )
            }
            .sheet(isPresented: $viewModel.showCreateSignerPicker) {
                SignerPickerSheet(
                    signers: viewModel.availableSignersForPicker,
                    activeCredentialId: appState.credentialId,
                    description: "Choose which signers co-authorize creating this context rule. " +
                        "For Stellar account signers, enter the secret key to enable signing.",
                    requirementRuleName: viewModel.signerChoice?.requirementRuleName,
                    requiredIds: viewModel.signerChoice?.requiredIdentifiers ?? [],
                    preselectedIds: viewModel.signerChoice?.preselectedIdentifiers ?? [],
                    onConfirm: { selected, secretKeys, ed25519Secrets in
                        viewModel.showCreateSignerPicker = false
                        viewModel.start {
                            await viewModel.submitCreateWithSigners(
                                bridge: bridgeWrapper.bridge,
                                selectedSigners: selected,
                                delegatedSecretKeys: secretKeys,
                                ed25519SecretKeys: ed25519Secrets
                            )
                            guard !Task.isCancelled else { return }
                            appState.sync(from: bridgeWrapper.bridge)
                        }
                    },
                    onDismiss: {
                        viewModel.showCreateSignerPicker = false
                    },
                    bridge: bridgeWrapper.bridge
                )
            }
            .onDisappear { viewModel.cancelWork() }
            .onChange(of: viewModel.scrollTarget) { target in
                guard let target else { return }
                Task { @MainActor in
                    withAnimation { proxy.scrollTo(target, anchor: .center) }
                    viewModel.scrollTarget = nil
                }
            }
        }
    }

    // MARK: - Computed

    /// True when the main form should be hidden (success state).
    private var isFormHidden: Bool {
        if viewModel.isEditing {
            if let result = viewModel.editResult,
               result.success && !result.partialDueToAuthGuard {
                return true
            }
            return false
        } else {
            return viewModel.submissionSuccess
        }
    }

    // MARK: - Not Connected Card

    private var notConnectedCard: some View {
        InfoCard(color: .variant) {
            VStack(spacing: 8) {
                Text("No wallet connected")
                    .font(.body)
                    .foregroundColor(Material3Colors.onSurfaceVariant)
                Text("Connect a wallet to create or edit context rules.")
                    .font(.callout)
                    .foregroundColor(Material3Colors.onSurfaceVariant)
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, 8)
        }
    }

    // MARK: - Loading Indicator (Edit Mode)

    private var loadingRuleIndicator: some View {
        VStack(spacing: 12) {
            ProgressView()
                .controlSize(.regular)
                .tint(Material3Colors.primary)
            Text("Loading rule #\(viewModel.editRuleId.map { "\($0)" } ?? "")...")
                .font(.callout)
                .foregroundColor(Material3Colors.onSurfaceVariant)
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 32)
    }

    // MARK: - Edit Mode Result Card

    @ViewBuilder
    private func editResultCard(_ result: EditResult) -> some View {
        let bgColor: Color = {
            if result.success && !result.partialDueToAuthGuard {
                return Material3Colors.logSuccess.opacity(0.12)
            } else if result.partialDueToAuthGuard {
                return Material3Colors.logInfo.opacity(0.12)
            } else {
                return Material3Colors.errorContainer
            }
        }()

        let titleColor: Color = {
            if result.success && !result.partialDueToAuthGuard {
                return Material3Colors.badgePoliciesText
            } else if result.partialDueToAuthGuard {
                return Material3Colors.badgeSignersText
            } else {
                return Material3Colors.onErrorContainer
            }
        }()

        VStack(alignment: .leading, spacing: 8) {
            Text(result.success && !result.partialDueToAuthGuard
                 ? "All Changes Applied"
                 : result.partialDueToAuthGuard
                 ? "Partial Update"
                 : "Update Failed")
                .font(.system(size: 14, weight: .bold))
                .foregroundColor(titleColor)

            Text("\(result.completedOperations) of \(result.totalOperations) operation(s) completed")
                .font(.callout)
                .foregroundColor(Material3Colors.onSurfaceVariant)

            let hashes = result.transactionHashes
            if !hashes.isEmpty {
                Text("Transaction Hashes")
                    .font(.system(size: 12, weight: .bold))
                    .foregroundColor(Material3Colors.onSurfaceVariant)

                ForEach(hashes, id: \.self) { hash in
                    HStack {
                        Text(hash)
                            .font(.system(.caption, design: .monospaced))
                            .foregroundColor(Material3Colors.onSurfaceVariant)
                            .lineLimit(1)
                            .truncationMode(.middle)

                        Button {
                            ClipboardHelper.copy(hash)
                            toastManager.show("Hash copied")
                        } label: {
                            Text("Copy")
                                .font(.caption)
                                .foregroundColor(Material3Colors.primary)
                        }
                        .buttonStyle(.plain)
                    }
                }
            }

            if let authMsg = result.authGuardMessage {
                Text(authMsg)
                    .font(.callout)
                    .foregroundColor(Material3Colors.badgeSignersText)
            }

            if let error = result.error {
                Text(error)
                    .font(.callout)
                    .foregroundColor(Material3Colors.onErrorContainer)
                    .textSelection(.enabled)
            }

            if let failedStep = result.failedStep {
                Text("Failed at: \(failedStep)")
                    .font(.callout)
                    .foregroundColor(Material3Colors.onErrorContainer)
            }

            confirmationOffersSection(result.confirmationOffers)

            if result.success && !result.partialDueToAuthGuard {
                LoadingButton(
                    action: {
                        appState.sync(from: bridgeWrapper.bridge)
                        onRuleChanged?()
                        dismiss()
                    },
                    isLoading: false,
                    isEnabled: true,
                    text: "Done",
                    loadingText: "Done",
                    style: .filled
                )
            }
        }
        .padding(16)
        .background(bgColor)
        .cornerRadius(8)
    }

    // MARK: - Passkey Confirmation Offers

    /// One row per offered passkey: its name, the offer's sentence, the button, and the outcome
    /// of a confirmation that did not succeed.
    @ViewBuilder
    private func confirmationOffersSection(_ offers: [PasskeyConfirmationOffer]) -> some View {
        ForEach(offers, id: \.credentialId) { offer in
            VStack(alignment: .leading, spacing: 4) {
                Text(offer.label)
                    .font(.system(size: 12, weight: .medium))
                    .foregroundColor(Material3Colors.onSurface)
                Text(offer.note)
                    .font(.callout)
                    .foregroundColor(Material3Colors.onSurfaceVariant)
                LoadingButton(
                    action: {
                        viewModel.start {
                            await viewModel.confirmOffer(offer, bridge: bridgeWrapper.bridge)
                            guard !Task.isCancelled else { return }
                            appState.syncActivityLog(from: bridgeWrapper.bridge)
                        }
                    },
                    isLoading: viewModel.confirmingOfferId == offer.credentialId,
                    isEnabled: viewModel.confirmingOfferId == nil,
                    text: "Let this passkey connect on this device",
                    loadingText: "Confirming...",
                    style: .outlined
                )
                if let outcome = viewModel.offerOutcomes[offer.credentialId] {
                    Text(outcome)
                        .font(.callout)
                        .foregroundColor(Material3Colors.error)
                        .textSelection(.enabled)
                }
            }
        }
    }

    // MARK: - Edit Mode Progress Card

    private func editProgressCard(_ progress: SubmissionProgress) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(progress.currentStep)
                .font(.system(size: 14, weight: .bold))
                .foregroundColor(Material3Colors.onSurface)

            ProgressView(
                value: progress.totalSteps > 0
                    ? Double(progress.completedSteps) / Double(progress.totalSteps)
                    : 0
            )
            .tint(Material3Colors.primary)

            Text("Step \(progress.completedSteps + 1) of \(progress.totalSteps)")
                .font(.callout)
                .foregroundColor(Material3Colors.onSurfaceVariant)

            ForEach(progress.infoMessages, id: \.self) { msg in
                Text(msg)
                    .font(.callout)
                    .foregroundColor(Material3Colors.onSurfaceVariant)
            }
        }
        .padding(16)
        .background(Material3Colors.logInfo.opacity(0.08))
        .cornerRadius(8)
    }

    // MARK: - Create Mode Submission Result Card

    @ViewBuilder
    private var submissionResultCard: some View {
        if viewModel.submissionSuccess {
            successCard
        } else if viewModel.hasSubmitted {
            if let err = viewModel.submissionError {
                InfoCard(color: .error) {
                    VStack(alignment: .leading, spacing: 6) {
                        Text("Transaction Failed")
                            .font(.system(size: 14, weight: .bold))
                            .foregroundColor(Material3Colors.onErrorContainer)
                        Text(err)
                            .font(.callout)
                            .foregroundColor(Material3Colors.onErrorContainer)
                            .textSelection(.enabled)
                    }
                }
            }
        }
    }

    private var successCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Transaction Successful")
                .font(.system(size: 14, weight: .bold))
                .foregroundColor(Material3Colors.badgePoliciesText)

            if let hash = viewModel.submissionTxHash {
                CopyableField(
                    label: "Transaction Hash",
                    value: hash,
                    textColor: Material3Colors.badgePoliciesText,
                    labelColor: Material3Colors.badgePoliciesText.opacity(0.8),
                    monospace: true,
                    onCopy: { toastManager.show("Hash copied to clipboard") }
                )
            }

            confirmationOffersSection(viewModel.createOffers)

            LoadingButton(
                action: {
                    appState.sync(from: bridgeWrapper.bridge)
                    onRuleChanged?()
                    dismiss()
                },
                isLoading: false,
                isEnabled: true,
                text: "Done",
                loadingText: "Done",
                style: .filled
            )
        }
        .padding(16)
        .background(Material3Colors.logSuccess.opacity(0.12))
        .cornerRadius(8)
    }

    // MARK: - Main Form Content

    private var formContent: some View {
        VStack(spacing: 16) {
            // Rule Configuration
            RuleConfigSection(viewModel: viewModel)

            Divider()
                .background(Material3Colors.outline.opacity(0.3))
                .padding(.vertical, 4)

            // Signers -- shown in both create and edit mode.
            SignerManagementSection(viewModel: viewModel, bridge: bridgeWrapper.bridge)

            Divider()
                .background(Material3Colors.outline.opacity(0.3))
                .padding(.vertical, 4)

            // Policies -- shown in both create and edit mode.
            PolicyManagementSection(viewModel: viewModel)

            Divider()
                .background(Material3Colors.outline.opacity(0.3))
                .padding(.vertical, 4)

            // Edit mode: Operation summary.
            if viewModel.isEditing {
                editOperationSummary
            }

            submissionSection
        }
    }

    // MARK: - Edit Operation Summary

    @ViewBuilder
    private var editOperationSummary: some View {
        if let diff = viewModel.computeEditDiff() {
            let summaryText = viewModel.buildOperationSummary(diff)
            let isEmpty = diff.isEmpty

            VStack(alignment: .leading) {
                Text(summaryText)
                    .font(.callout)
                    .foregroundColor(isEmpty
                        ? Material3Colors.onSurfaceVariant
                        : Material3Colors.badgeSignersText)
            }
            .padding(16)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(isEmpty
                ? Material3Colors.surfaceVariant
                : Material3Colors.logInfo.opacity(0.08))
            .cornerRadius(8)
        }
    }

    // MARK: - Submission Section

    @ViewBuilder
    private var submissionSection: some View {
        VStack(spacing: 8) {
            if viewModel.isSubmitting && !viewModel.isEditing {
                HStack(spacing: 10) {
                    ProgressView()
                        .controlSize(.small)
                        .tint(Material3Colors.primary)
                    Text("Transaction in progress...")
                        .font(.caption)
                        .foregroundColor(Material3Colors.onSurfaceVariant)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }

            LoadingButton(
                action: {
                    // Synchronous in-flight guard: a second tap in the same runloop tick
                    // would otherwise spawn a second submission task before the published
                    // isSubmitting state disables the button.
                    guard !viewModel.isSubmitting else { return }
                    if viewModel.isEditing {
                        // For edit mode, check if diff is empty first.
                        let diff = viewModel.computeEditDiff()
                        if diff == nil || diff!.isEmpty {
                            viewModel.errorMessage = "No changes to apply"
                            viewModel.scrollTarget = ContextRuleBuilderViewModel.scrollAnchorError
                            return
                        }
                    }
                    viewModel.start { await viewModel.submit(bridge: bridgeWrapper.bridge) }
                },
                isLoading: viewModel.isSubmitting,
                isEnabled: isSubmitEnabled,
                icon: viewModel.isEditing ? "pencil" : "plus.circle",
                text: viewModel.isEditing ? "Apply Changes" : "Create Context Rule",
                loadingText: "Submitting...",
                style: .filled
            )
        }
    }

    /// Determines whether the submit button is enabled.
    private var isSubmitEnabled: Bool {
        guard appState.isConnected && !viewModel.isSubmitting &&
              !viewModel.ruleName.trimmingCharacters(in: .whitespaces).isEmpty else {
            return false
        }
        if viewModel.submissionProgress?.isActive == true {
            return false
        }
        if viewModel.isEditing {
            let diff = viewModel.computeEditDiff()
            let diffNotEmpty = diff != nil && !diff!.isEmpty
            let notFullSuccess = viewModel.editResult == nil ||
                !viewModel.editResult!.success ||
                viewModel.editResult!.partialDueToAuthGuard
            return diffNotEmpty && notFullSuccess
        } else {
            return !viewModel.signers.isEmpty && !viewModel.submissionSuccess
        }
    }
}
