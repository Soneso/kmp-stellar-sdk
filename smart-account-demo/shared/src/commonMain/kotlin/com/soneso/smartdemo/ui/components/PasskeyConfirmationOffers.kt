package com.soneso.smartdemo.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.soneso.smartdemo.flows.PasskeyConfirmationOffer
import com.soneso.smartdemo.flows.confirmPasskeyOnThisDevice
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The offers of a result card to let passkeys connect on this device. A tap confirms the passkey
 * with [confirmPasskeyOnThisDevice]; a confirmed passkey leaves the list through [onConfirmed],
 * any other outcome stays on its row.
 */
@Composable
fun PasskeyConfirmationOffers(
    offers: List<PasskeyConfirmationOffer>,
    onConfirmed: (PasskeyConfirmationOffer) -> Unit
) {
    if (offers.isEmpty()) return
    val scope = rememberCoroutineScope()
    var confirmingId by remember { mutableStateOf<String?>(null) }
    val outcomes = remember { mutableStateMapOf<String, String>() }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        offers.forEach { offer ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(text = offer.label, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                Text(text = offer.note, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            confirmingId = offer.credentialId
                            try {
                                val result = confirmPasskeyOnThisDevice(offer.credentialId)
                                if (result.confirmed) {
                                    outcomes.remove(offer.credentialId)
                                    onConfirmed(offer)
                                } else {
                                    outcomes[offer.credentialId] = result.message
                                }
                            } finally {
                                // A dismissed card gets no write.
                                if (isActive) confirmingId = null
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = confirmingId == null
                ) {
                    Text(if (confirmingId == offer.credentialId) "Confirming..." else "Let this passkey connect on this device")
                }
                outcomes[offer.credentialId]?.let { message ->
                    Text(text = message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}
