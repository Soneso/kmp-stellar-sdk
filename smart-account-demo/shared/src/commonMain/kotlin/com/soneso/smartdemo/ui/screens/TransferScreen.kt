package com.soneso.smartdemo.ui.screens

/**
 * Token transfer screen: select token, enter recipient and amount, submit transfer.
 *
 * When the connected smart account has multiple signers (from context rules), a signer
 * picker is shown so the user can choose which signers co-authorize the transaction.
 * Transfer logic is handled by TransferFlow.
 */

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import com.soneso.smartdemo.config.DemoConfig
import com.soneso.stellar.sdk.StrKey
import com.soneso.smartdemo.flows.Ed25519SignerIdentity
import com.soneso.smartdemo.flows.buildSelectedSigners
import com.soneso.smartdemo.flows.isSinglePasskeyTransfer
import com.soneso.smartdemo.flows.loadAvailableSigners
import com.soneso.smartdemo.flows.multiSignerTransferWithEd25519
import com.soneso.smartdemo.flows.transfer
import com.soneso.smartdemo.platform.getClipboard
import com.soneso.smartdemo.state.ActivityLogState
import com.soneso.smartdemo.state.DemoState
import com.soneso.smartdemo.ui.components.SignerPickerDialog
import com.soneso.smartdemo.util.SignerInfo
import com.soneso.smartdemo.util.isUserCancellation
import com.ionspin.kotlin.bignum.decimal.BigDecimal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class TransferScreen : Screen {

    companion object {
        private const val TOKEN_OPTION_XLM = "xlm"
        private const val TOKEN_OPTION_DEMO = "demo"
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val scope = rememberCoroutineScope()
        val clipboard = remember { getClipboard() }
        val snackbarHostState = remember { SnackbarHostState() }

        // Form state
        var selectedTokenOption by remember { mutableStateOf(TOKEN_OPTION_XLM) }
        var tokenDropdownExpanded by remember { mutableStateOf(false) }
        var recipient by remember { mutableStateOf("") }
        var amount by remember { mutableStateOf("") }

        // Loading / result state
        var isLoading by remember { mutableStateOf(false) }
        var errorMessage by remember { mutableStateOf<String?>(null) }
        var txHash by remember { mutableStateOf<String?>(null) }

        // Multi-signer state: available signers loaded from context rules
        var availableSigners by remember { mutableStateOf<List<SignerInfo>>(emptyList()) }
        var signersLoaded by remember { mutableStateOf(false) }

        // Signer picker dialog visibility
        var showSignerPicker by remember { mutableStateOf(false) }

        val tokenLabel = if (selectedTokenOption == TOKEN_OPTION_XLM) "XLM" else "DEMO"

        val tokenContract = if (selectedTokenOption == TOKEN_OPTION_XLM) {
            DemoConfig.NATIVE_TOKEN_CONTRACT
        } else {
            DemoState.demoTokenContractId ?: ""
        }

        // Both demo tokens use a known 7-decimal scale; passing it skips the SDK's
        // on-chain decimals() lookup before each transfer.
        val tokenDecimals = if (selectedTokenOption == TOKEN_OPTION_XLM) {
            7 // XLM SAC scale
        } else {
            DemoConfig.DEMO_TOKEN_DECIMALS
        }

        // Validation. The recipient field is trimmed once so validation and the submitted
        // transfer operate on the same string.
        val trimmedRecipient = recipient.trim()

        val recipientError = validateRecipient(trimmedRecipient)
        val amountError = validateAmount(amount)
        val isFormValid = trimmedRecipient.isNotBlank() &&
            amount.isNotBlank() &&
            recipientError == null &&
            amountError == null &&
            (selectedTokenOption == TOKEN_OPTION_XLM || DemoState.demoTokenContractId != null)

        fun handleTransferError(message: String) {
            if (isUserCancellation(message)) {
                errorMessage = "Passkey authentication cancelled"
                ActivityLogState.info("Passkey authentication cancelled")
            } else {
                errorMessage = "Transfer failed: $message"
                ActivityLogState.error(message)
            }
        }

        // Load available signers from context rules when the wallet is connected.
        // This determines whether to show the single-signer or multi-signer path.
        LaunchedEffect(DemoState.isConnected, DemoState.kit) {
            if (DemoState.isConnected && DemoState.kit != null) {
                availableSigners = loadAvailableSigners()
                signersLoaded = true
            }
        }

        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                TopAppBar(
                    title = { Text("Transfer") },
                    navigationIcon = {
                        IconButton(onClick = { navigator.pop() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        titleContentColor = MaterialTheme.colorScheme.onPrimary,
                        navigationIconContentColor = MaterialTheme.colorScheme.onPrimary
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
                // Not connected guard
                if (!DemoState.isConnected) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer
                        )
                    ) {
                        Text(
                            text = "No wallet connected. Please connect a wallet first.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(16.dp)
                        )
                    }

                    Button(
                        onClick = { navigator.pop() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Go Back")
                    }
                    return@Scaffold
                }

                // Info Card
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Token Transfer",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = "Send tokens from your smart account to another Stellar address. " +
                                "This requires passkey authentication to sign the transaction.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Current Balance Display
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "Balance",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            Text(
                                text = "${DemoState.balance ?: "0.0"} XLM",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            if (DemoState.demoTokenBalance != null) {
                                Text(
                                    text = "${DemoState.demoTokenBalance} DEMO",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                        }
                    }
                }

                // Token Selection
                ExposedDropdownMenuBox(
                    expanded = tokenDropdownExpanded && !isLoading && txHash == null,
                    onExpandedChange = {
                        if (!isLoading && txHash == null) tokenDropdownExpanded = it
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedTextField(
                        value = if (selectedTokenOption == TOKEN_OPTION_XLM) "XLM (Native)" else "Demo Token (DEMO)",
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("Token") },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = tokenDropdownExpanded) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                            .semantics { contentDescription = "Token" },
                        enabled = !isLoading && txHash == null,
                        colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors()
                    )
                    ExposedDropdownMenu(
                        expanded = tokenDropdownExpanded && !isLoading && txHash == null,
                        onDismissRequest = { tokenDropdownExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("XLM (Native)") },
                            onClick = {
                                selectedTokenOption = TOKEN_OPTION_XLM
                                tokenDropdownExpanded = false
                                errorMessage = null
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Demo Token (DEMO)") },
                            onClick = {
                                selectedTokenOption = TOKEN_OPTION_DEMO
                                tokenDropdownExpanded = false
                                errorMessage = null
                            },
                            enabled = DemoState.demoTokenContractId != null
                        )
                    }
                }

                // Recipient Address Input
                OutlinedTextField(
                    value = recipient,
                    onValueChange = {
                        recipient = it
                        errorMessage = null
                    },
                    label = { Text("Recipient Address") },
                    placeholder = { Text("G... or C... address") },
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Recipient Address" },
                    enabled = !isLoading && txHash == null,
                    singleLine = true,
                    isError = trimmedRecipient.isNotBlank() && recipientError != null,
                    supportingText = {
                        if (trimmedRecipient.isNotBlank() && recipientError != null) {
                            Text(recipientError)
                        } else {
                            Text("Stellar account (G...) or contract (C...) address")
                        }
                    }
                )

                // Amount Input
                OutlinedTextField(
                    value = amount,
                    onValueChange = {
                        amount = it
                        errorMessage = null
                    },
                    label = { Text("Amount") },
                    placeholder = { Text("e.g. 10.0") },
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Amount" },
                    enabled = !isLoading && txHash == null,
                    singleLine = true,
                    isError = amount.isNotBlank() && amountError != null,
                    supportingText = {
                        if (amount.isNotBlank() && amountError != null) {
                            Text(amountError)
                        } else {
                            Text("Amount to transfer")
                        }
                    }
                )

                // Error Message
                if (errorMessage != null) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer
                        )
                    ) {
                        SelectionContainer {
                            Text(
                                text = errorMessage!!,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(16.dp)
                            )
                        }
                    }
                }

                // Transfer Button — shown when txHash is null (no completed transfer yet)
                if (txHash == null) {
                    Button(
                        onClick = {
                            // If only 1 signer (or signers not yet loaded), do a simple transfer.
                            // If multiple signers are available, show the signer picker first.
                            if (!signersLoaded || availableSigners.size <= 1) {
                                // Single-signer path: trigger passkey auth and submit directly
                                scope.launch {
                                    isLoading = true
                                    errorMessage = null

                                    try {
                                        ActivityLogState.info(
                                            "Transferring $amount $tokenLabel to ${trimmedRecipient.take(8)}..."
                                        )

                                        val result = transfer(
                                            tokenContract = tokenContract,
                                            recipient = trimmedRecipient,
                                            amount = amount,
                                            decimals = tokenDecimals
                                        )

                                        if (result.success) {
                                            txHash = result.hash
                                        } else {
                                            throw Exception(result.error ?: "Transfer failed")
                                        }
                                    } catch (e: Throwable) {
                                        if (e is CancellationException) throw e
                                        handleTransferError(e.message ?: "Unknown error")
                                    } finally {
                                        isLoading = false
                                    }
                                }
                            } else {
                                // Multi-signer path: show signer picker to collect signers
                                showSignerPicker = true
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !isLoading && isFormValid && DemoState.kit != null
                    ) {
                        if (isLoading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text(if (isLoading) "Transferring..." else "Transfer")
                    }
                }

                // Success Result Section
                if (txHash != null) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = "Transfer Successful",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )

                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "Transaction Hash",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = txHash!!,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                clipboard.copyToClipboard(txHash!!)
                                                snackbarHostState.showSnackbar("Transaction hash copied")
                                            }
                                        },
                                        modifier = Modifier.padding(start = 8.dp)
                                    ) {
                                        Text("Copy", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "Amount Sent",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Text(
                                    text = "$amount $tokenLabel",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "Recipient",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Text(
                                    text = trimmedRecipient,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "Updated Balance",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                                ) {
                                    Text(
                                        text = "${DemoState.balance ?: "0.0"} XLM",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                    if (DemoState.demoTokenBalance != null) {
                                        Text(
                                            text = "${DemoState.demoTokenBalance} DEMO",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // New Transfer Button
                    Button(
                        onClick = {
                            recipient = ""
                            amount = ""
                            txHash = null
                            errorMessage = null
                            selectedTokenOption = TOKEN_OPTION_XLM
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("New Transfer")
                    }

                    // Back to Main Button
                    Button(
                        onClick = { navigator.pop() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Go to Main Screen")
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))
            }
        }

        // Signer picker dialog — shown when multiple signers are available.
        // The dialog handles secret key entry for delegated signers (Stellar keypairs).
        // On confirm, keypairs are registered in the external signer manager via
        // registerDelegatedKeypairs(), then multiSignerTransfer() is called.
        if (showSignerPicker) {
            SignerPickerDialog(
                isOpen = true,
                onDismiss = { showSignerPicker = false },
                availableSigners = availableSigners.map { it.signer },
                activeCredentialId = DemoState.credentialId,
                title = "Select Signers",
                description = "Choose which signers co-authorize this transfer. " +
                    "For Stellar account signers, enter the secret key to enable signing.",
                onConfirm = { selectedSigners, delegatedKeyPairs, ed25519Secrets ->
                    showSignerPicker = false

                    scope.launch {
                        isLoading = true
                        errorMessage = null

                        try {
                            if (isSinglePasskeyTransfer(selectedSigners)) {
                                ActivityLogState.info(
                                    "Transferring $amount $tokenLabel to ${trimmedRecipient.take(8)}..."
                                )

                                val result = transfer(
                                    tokenContract = tokenContract,
                                    recipient = trimmedRecipient,
                                    amount = amount,
                                    decimals = tokenDecimals
                                )

                                if (result.success) {
                                    txHash = result.hash
                                } else {
                                    throw Exception(result.error ?: "Transfer failed")
                                }
                            } else {
                                val selected = buildSelectedSigners(selectedSigners)

                                ActivityLogState.info(
                                    "Multi-signer transfer: $amount $tokenLabel to ${trimmedRecipient.take(8)}... " +
                                        "(${selected.size} signer(s))"
                                )

                                val result = multiSignerTransferWithEd25519(
                                    tokenContract = tokenContract,
                                    recipient = trimmedRecipient,
                                    amount = amount,
                                    decimals = tokenDecimals,
                                    selectedSigners = selected,
                                    delegatedKeyPairs = delegatedKeyPairs,
                                    ed25519Secrets = ed25519Secrets
                                )

                                if (result.success) {
                                    txHash = result.hash
                                } else {
                                    throw Exception(result.error ?: "Transfer failed")
                                }
                            }
                        } catch (e: Throwable) {
                            if (e is CancellationException) throw e
                            handleTransferError(e.message ?: "Unknown error")
                        } finally {
                            isLoading = false
                        }
                    }
                }
            )
        }
    }

    private fun validateRecipient(value: String): String? {
        if (value.isBlank()) return null
        if (!StrKey.isValidEd25519PublicKey(value) && !StrKey.isValidContract(value)) {
            return "Must be a valid Stellar account (G...) or contract (C...) address"
        }
        if (value == DemoState.contractId) {
            return "Cannot transfer to your own account"
        }
        return null
    }

    private fun validateAmount(value: String): String? {
        if (value.isBlank()) return null
        if (value.contains('e', ignoreCase = true)) {
            return "Scientific notation is not supported"
        }
        val parsed = try {
            BigDecimal.parseString(value)
        } catch (e: Exception) {
            return "Must be a valid number"
        }
        if (parsed <= BigDecimal.ZERO) {
            return "Must be greater than zero"
        }
        return null
    }
}
