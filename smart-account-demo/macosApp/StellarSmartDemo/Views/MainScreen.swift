//
//  MainScreen.swift
//  StellarSmartDemo
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

import SwiftUI
import shared

// MARK: - MainScreen

/// Root screen of the Smart Account Demo.
///
/// Mirrors the Compose `MainScreen` exactly. Shows either a disconnected wallet state
/// (with Create/Connect actions) or a connected wallet state (with contract address,
/// credential ID, balances, and navigation buttons). An activity log section is always
/// visible below the wallet status card.
///
/// A connected wallet has confirmed deployment and runs an accepted contract build.
///
/// The app's start (SDK initialization and session restore) runs once for all windows through
/// `MacOSBridgeWrapper.startDemo(appState:)`; each window awaits it. After every bridge operation
/// `appState.sync(from:)` is called on the `MainActor` to propagate Kotlin state changes
/// into the observable SwiftUI state.
struct MainScreen: View {

    // MARK: - Environment

    @EnvironmentObject var bridgeWrapper: MacOSBridgeWrapper
    @EnvironmentObject var appState: AppState

    // MARK: - Properties

    @ObservedObject var toastManager: ToastManager

    // MARK: - Local state

    @State private var isRefreshingBalance = false
    @State private var initErrorMessage: String? = nil
    @State private var isConnectingSavedWallet = false
    @State private var savedWalletError: String? = nil

    // MARK: - Init

    init(toastManager: ToastManager) {
        self.toastManager = toastManager
    }

    // MARK: - Body

    var body: some View {
        ScrollView {
            VStack(spacing: 16) {
                initErrorSection
                walletStatusSection
                activityLogSection
            }
            .padding(16)
        }
        .background(Material3Colors.background)
        .frame(minWidth: 550, minHeight: 700)
        .navigationToolbar(
            title: "Stellar Smart Account Demo",
            subtitle: "Testnet",
            showBackButton: false
        )
        .task {
            await start()
        }
        .onChange(of: appState.isConnected) { _ in savedWalletError = nil }
    }

    // MARK: - Init Error Section

    /// Shown when SDK kit initialization failed. All wallet actions depend on the kit,
    /// so the card offers a Retry that re-runs initialization.
    @ViewBuilder
    private var initErrorSection: some View {
        if let message = initErrorMessage {
            VStack(alignment: .leading, spacing: 8) {
                Text("Initialization Failed")
                    .font(.system(size: 14, weight: .bold))
                    .foregroundColor(Material3Colors.onErrorContainer)

                Text(message)
                    .font(.system(size: 13))
                    .foregroundColor(Material3Colors.onErrorContainer)
                    .textSelection(.enabled)

                if appState.isStarting {
                    HStack(spacing: 6) {
                        ProgressView()
                            .controlSize(.small)
                            .tint(Material3Colors.error)
                        Text("Initializing...")
                            .font(.system(size: 13))
                            .foregroundColor(Material3Colors.onErrorContainer)
                    }
                }

                Button(action: {
                    Task { await start() }
                }) {
                    Text(appState.isStarting ? "Retrying..." : "Retry")
                        .font(.system(size: 14, weight: .medium))
                        .frame(maxWidth: .infinity)
                        .frame(height: 36)
                        .foregroundColor(.white)
                        .background(appState.isStarting
                            ? Material3Colors.error.opacity(0.5)
                            : Material3Colors.error)
                        .cornerRadius(6)
                }
                .buttonStyle(.plain)
                .disabled(appState.isStarting)
            }
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Material3Colors.errorContainer)
            .cornerRadius(8)
        }
    }

    // MARK: - Wallet Status Section

    @ViewBuilder
    private var walletStatusSection: some View {
        InfoCard(title: "Wallet Status", color: .primary) {
            if appState.isConnected {
                connectedWalletContent
            } else {
                disconnectedWalletContent
            }
        }
    }

    // MARK: - Disconnected State

    private var disconnectedWalletContent: some View {
        VStack(alignment: .leading, spacing: 12) {
            // Info description
            Text(
                "A smart account is a Soroban contract wallet controlled by passkey credentials. " +
                "Create a new wallet to register a passkey and deploy a contract, or connect an existing one."
            )
            .font(.callout)
            .foregroundColor(Material3Colors.onPrimaryContainer)

            // Status badge
            HStack(spacing: 8) {
                Image(systemName: "info.circle.fill")
                    .font(.system(size: 14))
                    .foregroundColor(Material3Colors.primary)
                Text("No wallet connected")
                    .font(.callout)
                    .foregroundColor(Material3Colors.onPrimaryContainer)
            }
            .padding(10)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Material3Colors.primaryContainer.opacity(0.6))
            .overlay(
                RoundedRectangle(cornerRadius: 6)
                    .stroke(Material3Colors.primary.opacity(0.3), lineWidth: 1)
            )
            .cornerRadius(6)

            if let savedContractId = appState.savedContractId {
                VStack(alignment: .leading, spacing: 2) {
                    Text(KotlinInterop.truncateAddress(savedContractId, prefixLength: 12, suffixLength: 12))
                        .font(.system(.callout, design: .monospaced))
                        .foregroundColor(Material3Colors.onPrimaryContainer)
                    Text("This device has a wallet from an earlier version of the app. Connect to it.")
                        .font(.caption)
                        .foregroundColor(Material3Colors.onPrimaryContainer)
                        .padding(.top, 4)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }

            // Action buttons, disabled while the saved session is restored at start
            HStack(spacing: 8) {
                if appState.savedContractId == nil {
                    NavigationLink(destination: WalletCreationScreen(toastManager: toastManager)) {
                        PrimaryButtonLabel(
                            text: "Create Wallet",
                            style: .filled(foreground: .white, background: Material3Colors.primary)
                        )
                    }
                    .buttonStyle(.plain)
                    .disabled(appState.isStarting)
                    .opacity(appState.isStarting ? 0.5 : 1.0)
                } else {
                    LoadingButton(
                        action: connectToSavedWallet,
                        isLoading: isConnectingSavedWallet,
                        isEnabled: !appState.isStarting,
                        text: "Connect to Your Wallet",
                        loadingText: "Connecting..."
                    )
                }

                NavigationLink(destination: WalletConnectionScreen(toastManager: toastManager)) {
                    PrimaryButtonLabel(
                        text: "Connect Wallet",
                        style: .filled(foreground: .white, background: Material3Colors.primary)
                    )
                }
                .buttonStyle(.plain)
                .disabled(appState.isStarting)
                .opacity(appState.isStarting ? 0.5 : 1.0)
            }

            if let error = savedWalletError {
                Text(error)
                    .font(.footnote)
                    .foregroundColor(Material3Colors.error)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
    }

    // MARK: - Connected State

    private var connectedWalletContent: some View {
        VStack(alignment: .leading, spacing: 8) {

            // Contract Address
            if let contractId = appState.contractId {
                CopyableField(
                    label: "Contract Address",
                    value: KotlinInterop.truncateAddress(contractId, prefixLength: 12, suffixLength: 12),
                    textColor: Material3Colors.onPrimaryContainer,
                    labelColor: Material3Colors.onPrimaryContainer.opacity(0.7),
                    monospace: true,
                    onCopy: {
                        ClipboardHelper.copy(contractId)
                        toastManager.show("Contract address copied")
                    }
                )
            } else {
                unknownValueRow(label: "Contract Address")
            }

            Divider()
                .background(Material3Colors.onPrimaryContainer.opacity(0.15))

            // Credential ID, or the passkey row of a wallet opened by its address
            if let credentialId = appState.credentialId {
                CopyableField(
                    label: "Credential ID",
                    value: credentialId,
                    textColor: Material3Colors.onPrimaryContainer,
                    labelColor: Material3Colors.onPrimaryContainer.opacity(0.7),
                    monospace: true,
                    onCopy: {
                        ClipboardHelper.copy(credentialId)
                        toastManager.show("Credential ID copied")
                    }
                )
            } else {
                openedByAddressRows
            }

            Divider()
                .background(Material3Colors.onPrimaryContainer.opacity(0.15))

            // Balances + Refresh
            HStack(alignment: .top) {
                BalanceRows(
                    label: "Balance",
                    labelColor: Material3Colors.onPrimaryContainer.opacity(0.7),
                    values: [
                        "\(appState.xlmBalance ?? "Loading...") XLM",
                        "\(appState.demoTokenBalance ?? "0.0") DEMO"
                    ],
                    valueFont: .callout.bold(),
                    valueColor: Material3Colors.onPrimaryContainer
                )

                Spacer()

                Button(action: refreshBalance) {
                    HStack(spacing: 6) {
                        if isRefreshingBalance {
                            ProgressView()
                                .controlSize(.small)
                                .tint(Material3Colors.primary)
                            Text("Refreshing...")
                                .font(.caption)
                                .foregroundColor(Material3Colors.primary)
                        } else {
                            Text("Refresh")
                                .font(.caption)
                                .foregroundColor(Material3Colors.primary)
                        }
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .overlay(
                        RoundedRectangle(cornerRadius: 6)
                            .stroke(Material3Colors.primary, lineWidth: 1)
                    )
                }
                .buttonStyle(.plain)
                .disabled(isRefreshingBalance)
                .opacity(isRefreshingBalance ? 0.5 : 1.0)
            }

            Divider()
                .background(Material3Colors.onPrimaryContainer.opacity(0.15))
                .padding(.top, 4)

            // Navigation buttons
            VStack(spacing: 8) {
                HStack(spacing: 8) {
                    navButton("Context Rules", destination: ContextRulesScreen(toastManager: toastManager))
                    navButton("Transfer", destination: TransferScreen(toastManager: toastManager))
                }

                HStack(spacing: 8) {
                    navButton("Approve", destination: ApproveScreen(toastManager: toastManager))
                    navButton("Account Signers", destination: KnownSignersScreen())
                }

                // Disconnect -- outlined with error-ish styling
                LoadingButton(
                    action: disconnectWallet,
                    isLoading: false,
                    isEnabled: true,
                    text: "Disconnect",
                    loadingText: "Disconnecting...",
                    style: .outlined
                )
            }
        }
    }

    /// Filled navigation button for the connected-wallet feature screens.
    private func navButton<Destination: View>(_ title: String, destination: Destination) -> some View {
        NavigationLink(destination: destination) {
            PrimaryButtonLabel(
                text: title,
                style: .filled(
                    foreground: .white,
                    background: Material3Colors.primary
                )
            )
        }
        .buttonStyle(.plain)
    }

    /// Passkey row and note of a wallet opened by its address: connected with no passkey.
    private var openedByAddressRows: some View {
        VStack(alignment: .leading, spacing: 2) {
            Text("Passkey")
                .font(.caption)
                .fontWeight(.bold)
                .foregroundColor(Material3Colors.onPrimaryContainer.opacity(0.7))
            Text("none, opened by address")
                .font(.callout)
                .foregroundColor(Material3Colors.onPrimaryContainer)
            Text("Opened by its address and not verified. Check the address. Every action asks for its signers.")
                .font(.caption)
                .foregroundColor(Material3Colors.onPrimaryContainer)
                .padding(.top, 4)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    /// Labeled row shown when a connected-wallet value is not available.
    private func unknownValueRow(label: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(label)
                .font(.caption)
                .fontWeight(.bold)
                .foregroundColor(Material3Colors.onPrimaryContainer.opacity(0.7))
            Text("Unknown")
                .font(.system(.callout, design: .monospaced))
                .foregroundColor(Material3Colors.onPrimaryContainer)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    // MARK: - Activity Log Section

    private var activityLogSection: some View {
        VStack(alignment: .leading, spacing: 0) {
            ActivityLogView(
                entries: appState.activityLog,
                onClear: {
                    appState.clearActivityLog(bridge: bridgeWrapper.bridge)
                },
                onCopyEntry: { _ in
                    toastManager.show("Log message copied to clipboard")
                }
            )
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Material3Colors.surface)
        .cornerRadius(8)
        .shadow(color: Material3Colors.cardShadow, radius: 2, x: 0, y: 1)
    }

    // MARK: - Actions

    /// Awaits the app's shared start and shows a failed initialization with a Retry; the start
    /// logs the failure to the activity log.
    private func start() async {
        let failure = await bridgeWrapper.startDemo(appState: appState)
        if let failure, KotlinInterop.operationError(failure) != .cancelled {
            initErrorMessage = "Failed to initialize: \(failure.localizedDescription)"
        } else {
            initErrorMessage = nil
        }
    }

    private func refreshBalance() {
        let bridge = bridgeWrapper.bridge
        isRefreshingBalance = true
        Task {
            do {
                try await bridge.refreshBalances()
            } catch {
                await MainActor.run {
                    guard KotlinInterop.operationError(error) != .cancelled else { return }
                    ActivityLogState.shared.error(
                        message: "Failed to refresh balance: \(error.localizedDescription)"
                    )
                    appState.syncActivityLog(from: bridge)
                }
            }
            await MainActor.run {
                appState.sync(from: bridge)
                isRefreshingBalance = false
            }
        }
    }

    /// Connects to the saved wallet; a failure is reported with the error below the buttons.
    private func connectToSavedWallet() {
        let bridge = bridgeWrapper.bridge
        savedWalletError = nil
        isConnectingSavedWallet = true
        Task {
            do {
                try await bridge.connectToSavedWallet()
            } catch {
                await MainActor.run {
                    reportConnectFailure(error) { savedWalletError = $0 }
                }
            }
            await MainActor.run {
                appState.sync(from: bridge)
                isConnectingSavedWallet = false
            }
        }
    }

    private func disconnectWallet() {
        let bridge = bridgeWrapper.bridge
        Task {
            do {
                try await bridge.disconnect()
            } catch {
                await MainActor.run {
                    guard KotlinInterop.operationError(error) != .cancelled else { return }
                    ActivityLogState.shared.error(
                        message: "Disconnect failed: \(error.localizedDescription)"
                    )
                    appState.syncActivityLog(from: bridge)
                }
            }
            await MainActor.run {
                appState.sync(from: bridge)
            }
        }
    }

}
