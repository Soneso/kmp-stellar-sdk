package com.soneso.smartdemo.flows

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.soneso.smartdemo.state.DemoState
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountSigner
import com.soneso.stellar.sdk.smartaccount.oz.ContextRuleType
import com.soneso.stellar.sdk.smartaccount.oz.SelectedSigner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The answer of the signer dialog.
 *
 * @property signers The selected signers.
 * @property delegatedKeyPairs Keypairs of the Stellar account signers whose secret key was entered,
 *   by address.
 * @property ed25519Secrets Verified seeds of the selected Ed25519 signers.
 */
class PickedSigners(
    val signers: List<SmartAccountSigner>,
    val delegatedKeyPairs: Map<String, KeyPair>,
    val ed25519Secrets: Map<Ed25519SignerIdentity, ByteArray>
)

/** The signers that authorize one submission, chosen for [requirement]. */
sealed class SignerSelection {
    /** The requirement the signers were chosen for, or null when none was known. */
    abstract val requirement: SignerRequirement?

    /** The connected passkey signs alone; the dialog was not shown. */
    class ConnectedPasskey(override val requirement: SignerRequirement?) : SignerSelection()

    /** The signers the user selected in the dialog. */
    class Picked(val picked: PickedSigners, override val requirement: SignerRequirement?) : SignerSelection()
}

/**
 * Runs [single] when [selection] leaves the connected passkey as the only signer, otherwise [multi]
 * with the selected signers mapped for the SDK while their secrets are registered on the kit.
 */
suspend fun <T> withSelectedSigners(
    selection: SignerSelection,
    single: suspend () -> T,
    multi: suspend (List<SelectedSigner>) -> T
): T = when (selection) {
    is SignerSelection.ConnectedPasskey -> single()
    is SignerSelection.Picked -> {
        val picked = selection.picked
        if (isSinglePasskeyTransfer(picked.signers)) {
            single()
        } else {
            withInProcessMultiSigner(picked.delegatedKeyPairs, picked.ed25519Secrets) {
                multi(buildSelectedSigners(picked.signers))
            }
        }
    }
}

/**
 * The SDK signers for [selection]: none when the connected passkey signs alone, otherwise the
 * selected signers, after [register] has put their secrets on the kit.
 */
suspend fun sdkSignersFor(
    selection: SignerSelection,
    register: suspend (PickedSigners) -> Unit
): List<SelectedSigner> = when (selection) {
    is SignerSelection.ConnectedPasskey -> emptyList()
    is SignerSelection.Picked -> {
        val picked = selection.picked
        if (isSinglePasskeyTransfer(picked.signers)) {
            emptyList()
        } else {
            register(picked)
            buildSelectedSigners(picked.signers)
        }
    }
}

/** A signer dialog the screen shows while [SignedSubmission] waits for its answer. */
class SignerPickerRequest internal constructor(
    val choice: SignerChoice,
    private val answer: CompletableDeferred<PickedSigners?>
) {
    /** Answers the dialog with the user's selection. */
    fun confirm(picked: PickedSigners) {
        answer.complete(picked)
    }

    /** Answers the dialog as dismissed; nothing is submitted. */
    fun dismiss() {
        answer.complete(null)
    }
}

/**
 * Runs the submit taps of a screen whose operations the smart account authorizes.
 *
 * A tap sets [busy] at once, before anything loads, so the screen disables its form and a second
 * tap starts nothing. The signers and the requirement of the authorizing rule then load fresh,
 * from one read of the rules. When the connected passkey is the only signer it signs without the
 * dialog; in every other case the submission waits for the dialog the screen shows for
 * [pickerRequest]. A failed load submits nothing and leaves [loadError] for [retry]; a dismissed
 * dialog submits nothing. Without a connected passkey and with no signer to pick, nothing is
 * submitted and [passkeyRequired] holds the line to show. [busy] is cleared on every outcome.
 *
 * @param scope Scope of the screen; the submission runs and is cancelled with it.
 * @param action The action as [passkeyRequired] names it, such as "Transferring".
 * @param load Loads the signers and the requirement for a context.
 * @param connectedCredentialId The credential id of the connected passkey.
 */
class SignedSubmission(
    private val scope: CoroutineScope,
    private val action: String,
    private val load: suspend (ContextRuleType) -> SignerChoice = { loadSignerChoice(it) },
    private val connectedCredentialId: () -> String? = { DemoState.credentialId }
) {
    /** True from the tap until the submission ends, whatever its outcome. */
    var busy by mutableStateOf(false)
        private set

    /** Why the last load failed, or null. */
    var loadError by mutableStateOf<String?>(null)
        private set

    /** The line that ended the last submission because it needs a connected passkey, or null. */
    var passkeyRequired by mutableStateOf<String?>(null)
        private set

    /** The dialog to show, or null. */
    var pickerRequest by mutableStateOf<SignerPickerRequest?>(null)
        private set

    private var lastStart: Pair<ContextRuleType, suspend (SignerSelection) -> Unit>? = null

    /**
     * Starts a submission of an operation in [context] that [submit] performs with the selected
     * signers. [submit] reports its own outcome. Returns false, starting nothing, while another
     * submission runs.
     */
    fun start(context: ContextRuleType, submit: suspend (SignerSelection) -> Unit): Boolean {
        if (busy) return false
        busy = true
        loadError = null
        passkeyRequired = null
        // A passkey failure an earlier operation recorded does not belong to this one.
        DemoState.takeFailedPasskeyCredentialId()
        lastStart = context to submit
        scope.launch {
            try {
                val selection = select(context) ?: return@launch
                submit(selection)
            } finally {
                pickerRequest = null
                busy = false
            }
        }
        return true
    }

    /** Starts the last submission again, after a failed load. Returns false when none can start. */
    fun retry(): Boolean {
        val (context, submit) = lastStart ?: return false
        return start(context, submit)
    }

    /**
     * Shows the dialog for [choice] and waits for its answer: the selection, or null when the
     * dialog was dismissed. A multi-step edit calls it again when an applied step changed the
     * signers the next step needs.
     */
    suspend fun pick(choice: SignerChoice): PickedSigners? {
        val answer = CompletableDeferred<PickedSigners?>()
        pickerRequest = SignerPickerRequest(choice, answer)
        return try {
            answer.await()
        } finally {
            pickerRequest = null
        }
    }

    private suspend fun select(context: ContextRuleType): SignerSelection? {
        val choice = try {
            load(context)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            loadError = "The signers could not be loaded, so nothing was submitted: ${e.message ?: e}"
            return null
        }
        return selectFrom(choice)
    }

    /**
     * The selection for [choice]: the connected passkey alone when it is the only signer, otherwise
     * the dialog's answer, or null when the dialog was dismissed or, without a connected passkey,
     * there is no signer to pick.
     */
    suspend fun selectFrom(choice: SignerChoice): SignerSelection? {
        val connected = connectedCredentialId()
        if (needsPasskeyConnection(choice.signers, connected)) {
            passkeyRequired = passkeyConnectionRequiredMessage(action)
            return null
        }
        if (isConnectedPasskeyOnly(choice.signers, connected)) {
            return SignerSelection.ConnectedPasskey(choice.requirement)
        }
        val picked = pick(choice) ?: return null
        return SignerSelection.Picked(picked, choice.requirement)
    }
}
