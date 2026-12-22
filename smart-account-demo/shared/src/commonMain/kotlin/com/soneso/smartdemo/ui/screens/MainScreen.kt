package com.soneso.smartdemo.ui.screens

/**
 * Main screen: wallet status dashboard, navigation, and activity log.
 * SDK initialization and balance refresh are handled by MainScreenFlow.
 *
 * A connected wallet has confirmed deployment and runs an accepted contract build.
 */

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import com.soneso.smartdemo.flows.awaitDemoStart
import com.soneso.smartdemo.flows.connectToSavedWallet
import com.soneso.smartdemo.flows.disconnect
import com.soneso.smartdemo.flows.refreshBalances
import com.soneso.smartdemo.platform.Clipboard
import com.soneso.smartdemo.platform.getClipboard
import com.soneso.smartdemo.state.ActivityLogState
import com.soneso.smartdemo.state.DemoState
import com.soneso.smartdemo.state.LogEntry
import com.soneso.smartdemo.state.LogLevel
import com.soneso.smartdemo.ui.pushOnce
import com.soneso.smartdemo.util.reportConnectFailure
import com.soneso.smartdemo.util.runWalletOperation
import kotlin.time.ExperimentalTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

class MainScreen : Screen {

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val scope = rememberCoroutineScope()
        val snackbarHostState = remember { SnackbarHostState() }
        val clipboard = remember { getClipboard() }

        // Controls the Refresh button loading state
        var isRefreshingBalance by remember { mutableStateOf(false) }

        var isConnectingSavedWallet by remember { mutableStateOf(false) }
        var savedWalletError by remember(DemoState.isConnected) { mutableStateOf<String?>(null) }

        // Start the demo when platform providers become available: initialize the SDK, then
        // restore the saved session without a prompt. The start runs in an app-wide scope, so
        // leaving this screen only stops the wait.
        LaunchedEffect(DemoState.webauthnProvider, DemoState.storage) {
            if (DemoState.webauthnProvider != null) {
                awaitDemoStart()
            }
        }

        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text("Stellar Smart Account Demo")
                            Text(
                                text = "Testnet",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                        }
                    },
                    actions = {
                        InboxBell(
                            pendingCount = DemoState.pendingRequestCount,
                            enabled = DemoState.coordinationAvailable != false,
                            onClick = { navigator.pushOnce(ApprovalInboxScreen()) }
                        )
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        titleContentColor = MaterialTheme.colorScheme.onPrimary,
                        actionIconContentColor = MaterialTheme.colorScheme.onPrimary
                    )
                )
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // 1. Wallet Status Section
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    )
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "Wallet Status",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )

                        Spacer(modifier = Modifier.height(12.dp))

                        if (!DemoState.isConnected) {
                            Text(
                                text = "No wallet connected",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )

                            val savedWallet = DemoState.savedWallet
                            if (savedWallet != null) {
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = savedWallet.contractId.let { "${it.take(12)}...${it.takeLast(12)}" },
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "This device has a wallet from an earlier version of the app. Connect to it.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }

                            Spacer(modifier = Modifier.height(12.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (savedWallet == null) {
                                    Button(
                                        onClick = { navigator.pushOnce(WalletCreationScreen()) },
                                        modifier = Modifier.weight(1f),
                                        enabled = !DemoState.isStarting
                                    ) {
                                        Text("Create Wallet")
                                    }
                                } else {
                                    Button(
                                        onClick = {
                                            savedWalletError = null
                                            isConnectingSavedWallet = true
                                            scope.launch {
                                                runWalletOperation(
                                                    call = { connectToSavedWallet() },
                                                    onFailure = { reportConnectFailure(it) { message -> savedWalletError = message } },
                                                    cleanup = { isConnectingSavedWallet = false }
                                                )
                                            }
                                        },
                                        modifier = Modifier.weight(1f),
                                        enabled = !DemoState.isStarting && !isConnectingSavedWallet
                                    ) {
                                        Text(if (isConnectingSavedWallet) "Connecting..." else "Connect to Your Wallet")
                                    }
                                }
                                Button(
                                    onClick = { navigator.pushOnce(WalletConnectionScreen()) },
                                    modifier = Modifier.weight(1f),
                                    enabled = !DemoState.isStarting
                                ) {
                                    Text("Connect Wallet")
                                }
                            }

                            savedWalletError?.let { error ->
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = error,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        } else {
                            // Contract Address
                            Text(
                                text = "Contract Address:",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = DemoState.contractId?.let { "${it.take(12)}...${it.takeLast(12)}" } ?: "Unknown",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.weight(1f)
                                )
                                if (DemoState.contractId != null) {
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                clipboard.copyToClipboard(DemoState.contractId!!)
                                                snackbarHostState.showSnackbar("Contract address copied")
                                            }
                                        },
                                        modifier = Modifier.padding(start = 8.dp)
                                    ) {
                                        Text("Copy", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(8.dp))

                            if (DemoState.openedByAddress) {
                                Text(
                                    text = "Passkey:",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Text(
                                    text = "none, opened by address",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "Opened by its address and not verified. Check the address. " +
                                        "Every action asks for its signers.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            } else {
                                // Credential ID
                                Text(
                                    text = "Credential ID:",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Text(
                                    text = DemoState.credentialId ?: "Unknown",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }

                            Spacer(modifier = Modifier.height(8.dp))

                            // Balances
                            Text(
                                text = "Balance:",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "${DemoState.balance ?: "Loading..."} XLM",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                    Text(
                                        text = "${DemoState.demoTokenBalance ?: "0.0"} DEMO",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            isRefreshingBalance = true
                                            try {
                                                refreshBalances()
                                            } catch (e: Throwable) {
                                                if (e is CancellationException) throw e
                                                ActivityLogState.error("Failed to refresh balance: ${e.message}")
                                            } finally {
                                                isRefreshingBalance = false
                                            }
                                        }
                                    },
                                    enabled = !isRefreshingBalance
                                ) {
                                    Text(if (isRefreshingBalance) "Refreshing..." else "Refresh")
                                }
                            }

                            Spacer(modifier = Modifier.height(12.dp))

                            // Navigation buttons
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(
                                        onClick = { navigator.pushOnce(ContextRulesScreen()) },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Context Rules")
                                    }
                                    Button(
                                        onClick = { navigator.pushOnce(TransferScreen()) },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Transfer")
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(
                                        onClick = { navigator.pushOnce(ApproveScreen()) },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Approve")
                                    }
                                    Button(
                                        onClick = { navigator.pushOnce(KnownSignersScreen()) },
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("Account Signers")
                                    }
                                }
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            try {
                                                disconnect()
                                            } catch (e: Throwable) {
                                                if (e is CancellationException) throw e
                                                ActivityLogState.error("Disconnect failed: ${e.message}")
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("Disconnect")
                                }
                            }
                        }
                    }
                }

                // 2. Activity Log Section
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    )
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Activity Log (${ActivityLogState.entries.size})",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            OutlinedButton(
                                onClick = { ActivityLogState.clear() },
                                enabled = ActivityLogState.entries.isNotEmpty()
                            ) {
                                Text("Clear")
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        if (ActivityLogState.entries.isEmpty()) {
                            Text(
                                text = "No activity yet",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                ActivityLogState.entries.forEach { entry ->
                                    LogEntryRow(
                                        entry = entry,
                                        clipboard = clipboard,
                                        snackbarHostState = snackbarHostState,
                                        scope = scope
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Badged inbox bell shown in the top app bar. The badge displays the number of pending
     * agent escalations for the connected account; tapping opens the approval inbox. When
     * the coordination server is unreachable the bell is disabled (dimmed, no badge) so the
     * agent-approval feature reads as unavailable; it re-enables once a poll succeeds.
     */
    @Composable
    private fun InboxBell(pendingCount: Int, enabled: Boolean, onClick: () -> Unit) {
        IconButton(onClick = onClick, enabled = enabled) {
            BadgedBox(
                badge = {
                    if (enabled && pendingCount > 0) {
                        Badge {
                            Text(if (pendingCount > 99) "99+" else pendingCount.toString())
                        }
                    }
                }
            ) {
                Icon(
                    imageVector = Icons.Default.Notifications,
                    contentDescription = if (enabled) {
                        "Approval inbox"
                    } else {
                        "Approval inbox unavailable: coordination server not reachable"
                    }
                )
            }
        }
    }

    @OptIn(ExperimentalTime::class)
    @Composable
    private fun LogEntryRow(
        entry: LogEntry,
        clipboard: Clipboard,
        snackbarHostState: SnackbarHostState,
        scope: CoroutineScope
    ) {
        val timeString = remember(entry.timestamp) {
            val localTime = entry.timestamp.toLocalDateTime(TimeZone.currentSystemDefault())
            val h = localTime.hour.toString().padStart(2, '0')
            val m = localTime.minute.toString().padStart(2, '0')
            val s = localTime.second.toString().padStart(2, '0')
            "$h:$m:$s"
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    scope.launch {
                        clipboard.copyToClipboard(entry.message)
                        snackbarHostState.showSnackbar("Log message copied to clipboard")
                    }
                }
                .padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = timeString,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(70.dp)
            )

            Surface(
                color = when (entry.level) {
                    LogLevel.INFO -> Color(0xFF2196F3)
                    LogLevel.SUCCESS -> Color(0xFF4CAF50)
                    LogLevel.ERROR -> Color(0xFFF44336)
                },
                shape = MaterialTheme.shapes.small
            ) {
                Text(
                    text = when (entry.level) {
                        LogLevel.INFO -> "INFO"
                        LogLevel.SUCCESS -> "OK"
                        LogLevel.ERROR -> "ERR"
                    },
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White
                )
            }

            Text(
                text = entry.message,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f)
            )
        }
    }
}
