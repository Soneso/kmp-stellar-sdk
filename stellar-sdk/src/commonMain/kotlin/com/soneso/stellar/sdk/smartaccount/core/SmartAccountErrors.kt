//
//  SmartAccountErrors.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount.core

import com.soneso.stellar.sdk.SecretSeedRedaction
import com.soneso.stellar.sdk.rpc.exception.SimulationFailureDetails
import com.soneso.stellar.sdk.rpc.responses.EventSnapshot
import com.soneso.stellar.sdk.rpc.responses.ReportedContractError
import com.soneso.stellar.sdk.rpc.responses.SimulateTransactionResponse
import com.soneso.stellar.sdk.rpc.responses.SimulationFailureMessage

/**
 * Error codes for Smart Account operations.
 *
 * Error code ranges:
 * - 1xxx: Configuration errors
 * - 2xxx: Wallet state errors
 * - 3xxx: Credential errors
 * - 4xxx: WebAuthn errors
 * - 5xxx: Transaction errors
 * - 6xxx: Signer errors
 * - 7xxx: Validation errors
 * - 8xxx: Storage errors
 * - 9xxx: Session errors
 * - 10xxx: Indexer errors
 */
enum class SmartAccountErrorCode(val code: Int) {
    // 1xxx: Configuration errors
    INVALID_CONFIG(1001),
    MISSING_CONFIG(1002),

    // 2xxx: Wallet state errors
    WALLET_NOT_CONNECTED(2001),
    WALLET_ALREADY_EXISTS(2002),
    WALLET_NOT_FOUND(2003),
    WALLET_HEADLESS_CONNECTION(2004),
    /** The smart account runs code the config does not accept. */
    WALLET_CODE_NOT_ACCEPTED(2005),
    /** The smart account's creation could not be verified against the configuration. */
    WALLET_PROVENANCE_UNVERIFIED(2006),
    /** The passkey's control of the smart account could not be verified. */
    WALLET_OWNERSHIP_UNVERIFIED(2007),
    /** The indexer has not yet indexed the ledger that would list the smart account. */
    WALLET_INDEXER_BEHIND(2008),

    // 3xxx: Credential errors
    CREDENTIAL_NOT_FOUND(3001),
    CREDENTIAL_ALREADY_EXISTS(3002),
    CREDENTIAL_INVALID(3003),
    CREDENTIAL_DEPLOYMENT_FAILED(3004),

    // 4xxx: WebAuthn errors
    WEBAUTHN_REGISTRATION_FAILED(4001),
    WEBAUTHN_AUTHENTICATION_FAILED(4002),
    WEBAUTHN_NOT_SUPPORTED(4003),
    WEBAUTHN_CANCELLED(4004),

    // 5xxx: Transaction errors
    TRANSACTION_SIMULATION_FAILED(5001),
    TRANSACTION_SIGNING_FAILED(5002),
    TRANSACTION_SUBMISSION_FAILED(5003),
    TRANSACTION_TIMEOUT(5004),

    // 6xxx: Signer errors
    SIGNER_NOT_FOUND(6001),
    SIGNER_INVALID(6002),

    // 7xxx: Validation errors
    INVALID_ADDRESS(7001),
    INVALID_AMOUNT(7002),
    INVALID_INPUT(7003),

    // 8xxx: Storage errors
    STORAGE_READ_FAILED(8001),
    STORAGE_WRITE_FAILED(8002),

    // 9xxx: Session errors
    SESSION_EXPIRED(9001),
    SESSION_INVALID(9002),

    // 10xxx: Indexer errors
    INDEXER_REQUEST_FAILED(10001),
    INDEXER_TIMEOUT(10002)
}

/**
 * Base sealed class for Smart Account exceptions.
 *
 * SmartAccountException provides detailed error information including error codes,
 * descriptive messages, and optional underlying causes.
 *
 * Example error handling:
 * ```kotlin
 * try {
 *     val wallet = smartAccountKit.createWallet(name = "My Wallet")
 *     println("Wallet created: ${wallet.address}")
 * } catch (e: SmartAccountException) {
 *     when (e) {
 *         is WebAuthnException.Cancelled ->
 *             println("User cancelled authentication")
 *         is CredentialException.DeploymentFailed ->
 *             println("Failed to deploy contract: ${e.message}")
 *         else ->
 *             println("Error ${e.code.code}: ${e.message}")
 *     }
 * }
 * ```
 */
sealed class SmartAccountException(
    val code: SmartAccountErrorCode,
    override val message: String,
    override val cause: Throwable? = null
) : Exception(message, cause) {
    override fun toString(): String = buildString {
        append("SmartAccountException [${code.code}]: $message")
        cause?.message?.let { append(" (caused by: $it)") }
    }

    companion object {
        /**
         * Wraps an arbitrary [Throwable] into a [SmartAccountException].
         *
         * If the throwable is already a [SmartAccountException], it is returned as-is.
         * Otherwise, a new exception subclass matching [defaultCode] is created,
         * preserving the original throwable as [cause].
         *
         * Ensures all errors surfaced from the Smart Account Kit are consistently typed.
         *
         * @param err The throwable to wrap
         * @param defaultCode The error code to use when wrapping non-SmartAccountException errors.
         *   Defaults to [SmartAccountErrorCode.INVALID_INPUT].
         * @return A [SmartAccountException] wrapping the original error
         */
        fun wrapError(
            err: Throwable,
            defaultCode: SmartAccountErrorCode = SmartAccountErrorCode.INVALID_INPUT
        ): SmartAccountException {
            if (err is SmartAccountException) {
                return err
            }
            val message = err.message ?: err.toString()
            return when (defaultCode) {
                SmartAccountErrorCode.INVALID_CONFIG ->
                    ConfigurationException.InvalidConfig(message, err)
                SmartAccountErrorCode.MISSING_CONFIG ->
                    ConfigurationException.MissingConfig(message, err)
                SmartAccountErrorCode.WALLET_NOT_CONNECTED ->
                    WalletException.NotConnected(message, err)
                SmartAccountErrorCode.WALLET_ALREADY_EXISTS ->
                    WalletException.AlreadyExists(message, err)
                SmartAccountErrorCode.WALLET_NOT_FOUND ->
                    WalletException.NotFound(message, err)
                SmartAccountErrorCode.WALLET_HEADLESS_CONNECTION ->
                    WalletException.HeadlessConnection(message, err)
                SmartAccountErrorCode.WALLET_CODE_NOT_ACCEPTED ->
                    WalletException.CodeNotAccepted(message, err)
                SmartAccountErrorCode.WALLET_PROVENANCE_UNVERIFIED ->
                    WalletException.ProvenanceUnverified(message, err)
                SmartAccountErrorCode.WALLET_OWNERSHIP_UNVERIFIED ->
                    WalletException.OwnershipUnverified(message, err)
                SmartAccountErrorCode.WALLET_INDEXER_BEHIND ->
                    WalletException.IndexerBehind(message, err)
                SmartAccountErrorCode.CREDENTIAL_NOT_FOUND ->
                    CredentialException.NotFound(message, err)
                SmartAccountErrorCode.CREDENTIAL_ALREADY_EXISTS ->
                    CredentialException.AlreadyExists(message, err)
                SmartAccountErrorCode.CREDENTIAL_INVALID ->
                    CredentialException.Invalid(message, err)
                SmartAccountErrorCode.CREDENTIAL_DEPLOYMENT_FAILED ->
                    CredentialException.DeploymentFailed(message, err)
                SmartAccountErrorCode.WEBAUTHN_REGISTRATION_FAILED ->
                    WebAuthnException.RegistrationFailed(message, err)
                SmartAccountErrorCode.WEBAUTHN_AUTHENTICATION_FAILED ->
                    WebAuthnException.AuthenticationFailed(message, err)
                SmartAccountErrorCode.WEBAUTHN_NOT_SUPPORTED ->
                    WebAuthnException.NotSupported(message, err)
                SmartAccountErrorCode.WEBAUTHN_CANCELLED ->
                    WebAuthnException.Cancelled(message, err)
                SmartAccountErrorCode.TRANSACTION_SIMULATION_FAILED ->
                    TransactionException.SimulationFailed(message, err)
                SmartAccountErrorCode.TRANSACTION_SIGNING_FAILED ->
                    TransactionException.SigningFailed(message, err)
                SmartAccountErrorCode.TRANSACTION_SUBMISSION_FAILED ->
                    TransactionException.SubmissionFailed(message, err)
                SmartAccountErrorCode.TRANSACTION_TIMEOUT ->
                    TransactionException.Timeout(message, err)
                SmartAccountErrorCode.SIGNER_NOT_FOUND ->
                    SignerException.NotFound(message, err)
                SmartAccountErrorCode.SIGNER_INVALID ->
                    SignerException.Invalid(message, err)
                SmartAccountErrorCode.INVALID_ADDRESS ->
                    ValidationException.InvalidAddress(message, err)
                SmartAccountErrorCode.INVALID_AMOUNT ->
                    ValidationException.InvalidAmount(message, err)
                SmartAccountErrorCode.INVALID_INPUT ->
                    ValidationException.InvalidInput(message, err)
                SmartAccountErrorCode.STORAGE_READ_FAILED ->
                    StorageException.ReadFailed(message, err)
                SmartAccountErrorCode.STORAGE_WRITE_FAILED ->
                    StorageException.WriteFailed(message, err)
                SmartAccountErrorCode.SESSION_EXPIRED ->
                    SessionException.Expired(message, err)
                SmartAccountErrorCode.SESSION_INVALID ->
                    SessionException.Invalid(message, err)
                SmartAccountErrorCode.INDEXER_REQUEST_FAILED ->
                    IndexerException.RequestFailed(message, err)
                SmartAccountErrorCode.INDEXER_TIMEOUT ->
                    IndexerException.Timeout(message, err)
            }
        }
    }
}

// ============================================================================
// Configuration Exceptions
// ============================================================================

/**
 * Configuration-related errors (1xxx range).
 */
sealed class ConfigurationException(
    code: SmartAccountErrorCode,
    message: String,
    cause: Throwable? = null
) : SmartAccountException(code, message, cause) {

    /**
     * Invalid configuration error.
     */
    class InvalidConfig(message: String, cause: Throwable? = null) :
        ConfigurationException(SmartAccountErrorCode.INVALID_CONFIG, message, cause)

    /**
     * Missing required configuration error.
     */
    class MissingConfig(message: String, cause: Throwable? = null) :
        ConfigurationException(SmartAccountErrorCode.MISSING_CONFIG, message, cause)

    companion object {
        /**
         * Creates an invalid configuration error.
         *
         * @param details Description of what is invalid in the configuration
         * @param cause Optional underlying cause
         * @return InvalidConfig exception instance
         */
        fun invalidConfig(details: String, cause: Throwable? = null) =
            InvalidConfig("Invalid configuration: $details", cause)

        /**
         * Creates a missing configuration error.
         *
         * @param param Name of the missing configuration parameter
         * @param cause Optional underlying cause
         * @return MissingConfig exception instance
         */
        fun missingConfig(param: String, cause: Throwable? = null) =
            MissingConfig("Missing required configuration: $param", cause)
    }
}

// ============================================================================
// Wallet State Exceptions
// ============================================================================

/**
 * Wallet state-related errors (2xxx range).
 */
sealed class WalletException(
    code: SmartAccountErrorCode,
    message: String,
    cause: Throwable? = null
) : SmartAccountException(code, message, cause) {

    /**
     * Wallet not connected error.
     */
    class NotConnected(message: String = "Wallet is not connected", cause: Throwable? = null) :
        WalletException(SmartAccountErrorCode.WALLET_NOT_CONNECTED, message, cause)

    /**
     * Wallet already exists error.
     */
    class AlreadyExists(message: String, cause: Throwable? = null) :
        WalletException(SmartAccountErrorCode.WALLET_ALREADY_EXISTS, message, cause)

    /**
     * Wallet not found error.
     */
    class NotFound(message: String, cause: Throwable? = null) :
        WalletException(SmartAccountErrorCode.WALLET_NOT_FOUND, message, cause)

    /**
     * Operation not available on a headless connection.
     *
     * Thrown by the single-passkey submit path when the kit is connected headlessly
     * (by contract address only, with no passkey credential). A headless kit must operate
     * via the multi-signer / external-signer pipeline with explicit non-empty selectedSigners.
     */
    class HeadlessConnection(message: String, cause: Throwable? = null) :
        WalletException(SmartAccountErrorCode.WALLET_HEADLESS_CONNECTION, message, cause)

    /**
     * The smart account runs code that is not in `acceptedWasmHashes`, or no WASM code. An
     * instance made by [SmartAccountException.wrapError] carries no contract ID, no hash and an
     * empty list.
     *
     * @property contractId The refused smart account; null for an instance made by
     *   [SmartAccountException.wrapError].
     * @property actualWasmHash The WASM hash the account runs, in lowercase hex; null when it runs
     *   no WASM code or the instance was made by [SmartAccountException.wrapError].
     * @property acceptedWasmHashes The accepted hashes the check applied, in lowercase; empty for
     *   an instance made by [SmartAccountException.wrapError].
     */
    class CodeNotAccepted(
        message: String,
        val contractId: String?,
        val actualWasmHash: String?,
        acceptedWasmHashes: List<String>,
        cause: Throwable? = null
    ) : WalletException(SmartAccountErrorCode.WALLET_CODE_NOT_ACCEPTED, message, cause) {
        val acceptedWasmHashes: List<String> = acceptedWasmHashes.toList()

        /**
         * Creates the error without a contract ID, a hash and a list;
         * [SmartAccountException.wrapError] uses it.
         */
        constructor(message: String, cause: Throwable? = null) : this(message, null, null, emptyList(), cause)
    }

    /**
     * A passkey connect could not verify the smart account's creation: the creation contradicts
     * the configuration, or it cannot be proven from the available sources. An instance made by
     * [SmartAccountException.wrapError] carries no contract ID and no reason.
     *
     * @property contractId The smart account; null for an instance made by
     *   [SmartAccountException.wrapError].
     * @property reason Why the creation was not verified; null for an instance made by
     *   [SmartAccountException.wrapError].
     */
    class ProvenanceUnverified(
        message: String,
        val contractId: String?,
        val reason: WalletProvenanceReason?,
        cause: Throwable? = null
    ) : WalletException(SmartAccountErrorCode.WALLET_PROVENANCE_UNVERIFIED, message, cause) {
        /**
         * Creates the error without a contract ID and a reason; [SmartAccountException.wrapError]
         * uses it.
         */
        constructor(message: String, cause: Throwable? = null) : this(message, null, null, cause)
    }

    /**
     * A passkey connect, or adding or confirming a passkey, could not verify that the passkey
     * controls the smart account. An instance made by [SmartAccountException.wrapError] carries no
     * contract ID and no credential ID.
     *
     * @property contractId The smart account; null for an instance made by
     *   [SmartAccountException.wrapError].
     * @property credentialId The passkey's credential ID; null for an instance made by
     *   [SmartAccountException.wrapError].
     */
    class OwnershipUnverified(
        message: String,
        val contractId: String?,
        val credentialId: String?,
        cause: Throwable? = null
    ) : WalletException(SmartAccountErrorCode.WALLET_OWNERSHIP_UNVERIFIED, message, cause) {
        /**
         * Creates the error without a contract ID and a credential ID;
         * [SmartAccountException.wrapError] uses it.
         */
        constructor(message: String, cause: Throwable? = null) : this(message, null, null, cause)
    }

    /**
     * The indexer does not list the smart account and has not indexed up to the latest ledger,
     * so it may list the account later. An instance made by [SmartAccountException.wrapError]
     * carries no contract ID and no ledgers.
     *
     * @property contractId The smart account; null for an instance made by
     *   [SmartAccountException.wrapError].
     * @property indexedThroughLedger The last ledger the indexer has indexed; null for an instance
     *   made by [SmartAccountException.wrapError].
     * @property latestLedger The latest ledger the RPC reported; null for an instance made by
     *   [SmartAccountException.wrapError].
     */
    class IndexerBehind(
        message: String,
        val contractId: String?,
        val indexedThroughLedger: Long?,
        val latestLedger: Long?,
        cause: Throwable? = null
    ) : WalletException(SmartAccountErrorCode.WALLET_INDEXER_BEHIND, message, cause) {
        /**
         * Creates the error without a contract ID and ledgers; [SmartAccountException.wrapError]
         * uses it.
         */
        constructor(message: String, cause: Throwable? = null) : this(message, null, null, null, cause)
    }

    companion object {
        /**
         * Creates a wallet not connected error.
         *
         * @param details Optional detailed description
         * @param cause Optional underlying cause
         * @return NotConnected exception instance
         */
        fun notConnected(details: String? = null, cause: Throwable? = null) =
            NotConnected(details ?: "Wallet is not connected", cause)

        /**
         * Creates a wallet already exists error.
         *
         * @param identifier The identifier of the wallet that already exists
         * @param cause Optional underlying cause
         * @return AlreadyExists exception instance
         */
        fun alreadyExists(identifier: String, cause: Throwable? = null) =
            AlreadyExists("Wallet already exists: $identifier", cause)

        /**
         * Creates a wallet not found error.
         *
         * @param identifier The identifier of the wallet that was not found
         * @param cause Optional underlying cause
         * @return NotFound exception instance
         */
        fun notFound(identifier: String, cause: Throwable? = null) =
            NotFound("Wallet not found: $identifier", cause)

        /**
         * Creates a headless-connection error for the single-passkey submit path.
         *
         * @param cause Optional underlying cause
         * @return HeadlessConnection exception instance
         */
        fun headlessConnection(cause: Throwable? = null) =
            HeadlessConnection(
                "This kit is connected headlessly (no passkey); use the multi-signer " +
                    "pipeline with explicit selectedSigners for headless operations.",
                cause
            )

        /**
         * Creates the code identity error for a smart account whose code the config does not
         * accept.
         *
         * @param contractId The refused smart account
         * @param actualWasmHash The WASM hash the account runs, in lowercase hex, or null when it
         *   runs no WASM code
         * @param acceptedWasmHashes The accepted hashes the check applied, in lowercase
         * @param cause Optional underlying cause
         * @return CodeNotAccepted exception instance
         */
        fun codeNotAccepted(
            contractId: String,
            actualWasmHash: String?,
            acceptedWasmHashes: List<String>,
            cause: Throwable? = null
        ) = CodeNotAccepted(
            message = if (actualWasmHash != null) {
                "Smart account $contractId runs code $actualWasmHash that is not in acceptedWasmHashes. " +
                    "If the account was upgraded on purpose, add this hash to acceptedWasmHashes."
            } else {
                "Smart account $contractId runs no WASM code, so it cannot match acceptedWasmHashes."
            },
            contractId = contractId,
            actualWasmHash = actualWasmHash,
            acceptedWasmHashes = acceptedWasmHashes,
            cause = cause
        )

        /**
         * Creates the error for a smart account whose creation a passkey connect could not verify.
         *
         * @param contractId The smart account
         * @param reason Why the creation was not verified
         * @param details What was found, for the message
         * @param cause Optional underlying cause
         * @return ProvenanceUnverified exception instance
         */
        fun provenanceUnverified(
            contractId: String,
            reason: WalletProvenanceReason,
            details: String,
            cause: Throwable? = null
        ) = ProvenanceUnverified(
            message = "Cannot verify the creation of smart account $contractId: $details",
            contractId = contractId,
            reason = reason,
            cause = cause
        )

        /**
         * Creates the error for a passkey whose control of a smart account could not be verified.
         *
         * @param contractId The smart account
         * @param credentialId The passkey's credential ID
         * @param details What was found, for the message
         * @param cause Optional underlying cause
         * @return OwnershipUnverified exception instance
         */
        fun ownershipUnverified(
            contractId: String,
            credentialId: String,
            details: String,
            cause: Throwable? = null
        ) = OwnershipUnverified(
            message = "Cannot verify that passkey $credentialId controls smart account $contractId: $details",
            contractId = contractId,
            credentialId = credentialId,
            cause = cause
        )

        /**
         * Creates the error for a smart account that an indexer behind the latest ledger does not
         * list yet.
         *
         * @param contractId The smart account
         * @param indexedThroughLedger The last ledger the indexer has indexed
         * @param latestLedger The latest ledger the RPC reported
         * @param cause Optional underlying cause
         * @return IndexerBehind exception instance
         */
        fun indexerBehind(
            contractId: String,
            indexedThroughLedger: Long,
            latestLedger: Long,
            cause: Throwable? = null
        ) = IndexerBehind(
            message = "The indexer has indexed through ledger $indexedThroughLedger of $latestLedger " +
                "and does not list smart account $contractId yet; connect again once it has caught up.",
            contractId = contractId,
            indexedThroughLedger = indexedThroughLedger,
            latestLedger = latestLedger,
            cause = cause
        )
    }
}

/**
 * Why a passkey connect could not verify a smart account's creation; see
 * [WalletException.ProvenanceUnverified].
 *
 * @property isPermanent Whether the creation stays unverifiable with this device's records and
 *   the configured sources, so that checking again gives the same result.
 */
enum class WalletProvenanceReason(val isPermanent: Boolean) {
    /**
     * The named contract is neither at an address derived from the passkey and an accepted
     * deployer nor the contract of the passkey's record.
     */
    NOT_DERIVED_ADDRESS(false),

    /** The wallet was created with a build outside `acceptedBirthWasmHashes`. */
    BIRTH_BUILD_NOT_ACCEPTED(false),

    /**
     * The wallet's creation lies outside the birth profile: a CreateContract (v1) creation, or a
     * deployer, salt, constructor signer or policy map the configuration does not accept.
     */
    BIRTH_PROFILE_MISMATCH(false),

    /**
     * The claimed creation transaction does not match the claim: another hash, a failed
     * transaction, another ledger or WASM, or not exactly one creation of the wallet.
     */
    CLAIM_MISMATCH(false),

    /**
     * The claimed transaction succeeded without a top-level creation of the wallet, so its
     * envelope cannot prove how a contract call created it.
     */
    NOT_TOP_LEVEL_CREATION(true),

    /** The creation transaction read from history could not be decoded. */
    HISTORY_UNDECODABLE(false),

    /** No creation hash is known: the record holds none and no indexer is configured. */
    CREATION_HASH_UNKNOWN(true),

    /** Neither the RPC nor the configured Horizon server holds the creation transaction. */
    CREATION_HISTORY_UNAVAILABLE(true),

    /** The indexer answer is not a valid schema-2 answer. */
    INDEXER_MALFORMED(false),

    /** The indexer reports reducer errors and does not list the wallet, without being behind. */
    INDEXER_REDUCER_ERRORS(false),

    /**
     * The indexer lists the wallet as incomplete, or as created after the ledger it has indexed
     * through.
     */
    INDEXER_TARGET_INCOMPLETE(false),

    /** The indexer lists the wallet more than once. */
    INDEXER_TARGET_DUPLICATE(false),

    /** An indexer answer that is current with the latest ledger does not list the wallet. */
    INDEXER_TARGET_MISSING(true)
}

// ============================================================================
// Credential Exceptions
// ============================================================================

/**
 * Credential-related errors (3xxx range).
 */
sealed class CredentialException(
    code: SmartAccountErrorCode,
    message: String,
    cause: Throwable? = null
) : SmartAccountException(code, message, cause) {

    /**
     * Credential not found error.
     */
    class NotFound(message: String, cause: Throwable? = null) :
        CredentialException(SmartAccountErrorCode.CREDENTIAL_NOT_FOUND, message, cause)

    /**
     * Credential already exists error.
     */
    class AlreadyExists(message: String, cause: Throwable? = null) :
        CredentialException(SmartAccountErrorCode.CREDENTIAL_ALREADY_EXISTS, message, cause)

    /**
     * Invalid credential error.
     */
    class Invalid(message: String, cause: Throwable? = null) :
        CredentialException(SmartAccountErrorCode.CREDENTIAL_INVALID, message, cause)

    /**
     * Credential deployment failed error.
     */
    class DeploymentFailed(message: String, cause: Throwable? = null) :
        CredentialException(SmartAccountErrorCode.CREDENTIAL_DEPLOYMENT_FAILED, message, cause)

    companion object {
        /**
         * Creates a credential not found error. The message names [credentialId]; one whose
         * trimmed text starts with `S` or `s` is described instead, since it may be a secret seed.
         *
         * @param credentialId The ID of the credential that was not found
         * @param cause Optional underlying cause
         * @return NotFound exception instance
         */
        fun notFound(credentialId: String, cause: Throwable? = null) =
            NotFound("Credential not found: ${SecretSeedRedaction.keyPositionText(credentialId)}", cause)

        /**
         * Creates a credential already exists error.
         *
         * @param credentialId The ID of the credential that already exists
         * @param cause Optional underlying cause
         * @return AlreadyExists exception instance
         */
        fun alreadyExists(credentialId: String, cause: Throwable? = null) =
            AlreadyExists("Credential already exists: $credentialId", cause)

        /**
         * Creates an invalid credential error.
         *
         * @param reason Description of why the credential is invalid
         * @param cause Optional underlying cause
         * @return Invalid exception instance
         */
        fun invalid(reason: String, cause: Throwable? = null) =
            Invalid("Invalid credential: $reason", cause)

        /**
         * Creates a credential deployment failed error.
         *
         * @param reason Description of why deployment failed
         * @param cause Optional underlying cause
         * @return DeploymentFailed exception instance
         */
        fun deploymentFailed(reason: String, cause: Throwable? = null) =
            DeploymentFailed("Credential deployment failed: $reason", cause)
    }
}

// ============================================================================
// WebAuthn Exceptions
// ============================================================================

/**
 * WebAuthn-related errors (4xxx range).
 */
sealed class WebAuthnException(
    code: SmartAccountErrorCode,
    message: String,
    cause: Throwable? = null
) : SmartAccountException(code, message, cause) {

    /**
     * WebAuthn registration failed error.
     */
    class RegistrationFailed(message: String, cause: Throwable? = null) :
        WebAuthnException(SmartAccountErrorCode.WEBAUTHN_REGISTRATION_FAILED, message, cause)

    /**
     * WebAuthn authentication failed error.
     */
    class AuthenticationFailed(message: String, cause: Throwable? = null) :
        WebAuthnException(SmartAccountErrorCode.WEBAUTHN_AUTHENTICATION_FAILED, message, cause)

    /**
     * WebAuthn not supported error.
     */
    class NotSupported(message: String = "WebAuthn is not supported on this platform", cause: Throwable? = null) :
        WebAuthnException(SmartAccountErrorCode.WEBAUTHN_NOT_SUPPORTED, message, cause)

    /**
     * User cancelled WebAuthn operation error.
     */
    class Cancelled(message: String = "User cancelled WebAuthn operation", cause: Throwable? = null) :
        WebAuthnException(SmartAccountErrorCode.WEBAUTHN_CANCELLED, message, cause)

    companion object {
        /**
         * Creates a WebAuthn registration failed error.
         *
         * @param reason Description of why registration failed
         * @param cause Optional underlying cause
         * @return RegistrationFailed exception instance
         */
        fun registrationFailed(reason: String, cause: Throwable? = null) =
            RegistrationFailed("WebAuthn registration failed: $reason", cause)

        /**
         * Creates a WebAuthn authentication failed error.
         *
         * @param reason Description of why authentication failed
         * @param cause Optional underlying cause
         * @return AuthenticationFailed exception instance
         */
        fun authenticationFailed(reason: String, cause: Throwable? = null) =
            AuthenticationFailed("WebAuthn authentication failed: $reason", cause)

        /**
         * Creates a WebAuthn not supported error.
         *
         * @param details Optional additional details about platform limitations
         * @param cause Optional underlying cause
         * @return NotSupported exception instance
         */
        fun notSupported(details: String? = null, cause: Throwable? = null) =
            NotSupported(details ?: "WebAuthn is not supported on this platform", cause)

        /**
         * Creates a user cancelled WebAuthn operation error.
         *
         * @param cause Optional underlying cause
         * @return Cancelled exception instance
         */
        fun cancelled(cause: Throwable? = null) =
            Cancelled(cause = cause)
    }
}

// ============================================================================
// Transaction Exceptions
// ============================================================================

/**
 * Transaction-related errors (5xxx range).
 */
sealed class TransactionException(
    code: SmartAccountErrorCode,
    message: String,
    cause: Throwable? = null
) : SmartAccountException(code, message, cause) {

    /**
     * Transaction simulation failed error.
     *
     * When thrown for a failed simulation response, it carries the response's diagnostic events
     * and the contract error the simulation reports. Created through the constructor without
     * them, it carries an empty list and null.
     *
     * @param message The error message, used as given
     * @param diagnosticEventsXdr The base64 DiagnosticEvent XDR strings of the failed simulation
     * @param cause Optional underlying cause
     * @property diagnosticEventsXdr Immutable copy of the base64 DiagnosticEvent XDR strings
     * @property reportedContractError The contract error the failed simulation reports, or null.
     *   The selection from the diagnostic events is a heuristic, and without RPC debug events a
     *   code is available only from an `Error(Contract, #N)` header; see [ReportedContractError].
     */
    class SimulationFailed(
        message: String,
        diagnosticEventsXdr: List<String>,
        override val reportedContractError: ReportedContractError?,
        cause: Throwable? = null
    ) : TransactionException(SmartAccountErrorCode.TRANSACTION_SIMULATION_FAILED, message, cause),
        SimulationFailureDetails {

        override val diagnosticEventsXdr: List<String> = EventSnapshot(diagnosticEventsXdr)

        /**
         * Creates the error without simulation data: [diagnosticEventsXdr] is empty and
         * [reportedContractError] is null.
         */
        constructor(message: String, cause: Throwable? = null) : this(message, emptyList(), null, cause)
    }

    /**
     * Transaction signing failed error.
     */
    class SigningFailed(message: String, cause: Throwable? = null) :
        TransactionException(SmartAccountErrorCode.TRANSACTION_SIGNING_FAILED, message, cause)

    /**
     * Transaction submission failed error.
     */
    class SubmissionFailed(message: String, cause: Throwable? = null) :
        TransactionException(SmartAccountErrorCode.TRANSACTION_SUBMISSION_FAILED, message, cause)

    /**
     * Transaction timeout error.
     */
    class Timeout(message: String = "Transaction timed out", cause: Throwable? = null) :
        TransactionException(SmartAccountErrorCode.TRANSACTION_TIMEOUT, message, cause)

    companion object {
        /**
         * Creates a transaction simulation failed error.
         *
         * @param reason Description of why simulation failed
         * @param cause Optional underlying cause
         * @return SimulationFailed exception instance
         */
        fun simulationFailed(reason: String, cause: Throwable? = null) =
            SimulationFailed("Transaction simulation failed: $reason", cause)

        /**
         * Creates a transaction simulation failed error for a failed simulation response.
         *
         * The message is `Transaction simulation failed: ` followed by [reason]. When
         * [reportedContractError] was found in the diagnostic events, the message ends with
         * ` (contract error in diagnostic events: Error(Contract, #N), contract C...)`, without the
         * contract part when the event has no contract ID, so the code also reaches readers of the
         * message. Otherwise the message equals the one of the two-argument factory.
         *
         * @param reason Description of why simulation failed, without the contract error suffix
         * @param diagnosticEventsXdr The base64 DiagnosticEvent XDR strings of the response
         * @param reportedContractError The contract error the response reports, typically
         *   [SimulateTransactionResponse.reportedContractError]
         * @param cause Optional underlying cause
         * @return SimulationFailed exception instance carrying the events and the reported error
         */
        fun simulationFailed(
            reason: String,
            diagnosticEventsXdr: List<String>,
            reportedContractError: ReportedContractError?,
            cause: Throwable? = null
        ) = SimulationFailed(
            "Transaction simulation failed: $reason" + SimulationFailureMessage.suffix(reportedContractError),
            diagnosticEventsXdr,
            reportedContractError,
            cause
        )

        /**
         * Creates a transaction signing failed error.
         *
         * @param reason Description of why signing failed
         * @param cause Optional underlying cause
         * @return SigningFailed exception instance
         */
        fun signingFailed(reason: String, cause: Throwable? = null) =
            SigningFailed("Transaction signing failed: $reason", cause)

        /**
         * Creates a transaction submission failed error.
         *
         * @param reason Description of why submission failed
         * @param cause Optional underlying cause
         * @return SubmissionFailed exception instance
         */
        fun submissionFailed(reason: String, cause: Throwable? = null) =
            SubmissionFailed("Transaction submission failed: $reason", cause)

        /**
         * Creates a transaction timeout error.
         *
         * @param details Optional additional timeout details
         * @param cause Optional underlying cause
         * @return Timeout exception instance
         */
        fun timeout(details: String? = null, cause: Throwable? = null) =
            Timeout(details ?: "Transaction timed out", cause)
    }
}

// ============================================================================
// Signer Exceptions
// ============================================================================

/**
 * Signer-related errors (6xxx range).
 */
sealed class SignerException(
    code: SmartAccountErrorCode,
    message: String,
    cause: Throwable? = null
) : SmartAccountException(code, message, cause) {

    /**
     * Signer not found error.
     */
    class NotFound(message: String, cause: Throwable? = null) :
        SignerException(SmartAccountErrorCode.SIGNER_NOT_FOUND, message, cause)

    /**
     * Invalid signer error.
     */
    class Invalid(message: String, cause: Throwable? = null) :
        SignerException(SmartAccountErrorCode.SIGNER_INVALID, message, cause)

    companion object {
        /**
         * Creates a signer not found error.
         *
         * @param signerId The ID or identifier of the signer that was not found
         * @param cause Optional underlying cause
         * @return NotFound exception instance
         */
        fun notFound(signerId: String, cause: Throwable? = null) =
            NotFound("Signer not found: $signerId", cause)

        /**
         * Creates an invalid signer error.
         *
         * @param reason Description of why the signer is invalid
         * @param cause Optional underlying cause
         * @return Invalid exception instance
         */
        fun invalid(reason: String, cause: Throwable? = null) =
            Invalid("Invalid signer: $reason", cause)
    }
}

// ============================================================================
// Validation Exceptions
// ============================================================================

/**
 * Validation-related errors (7xxx range).
 */
sealed class ValidationException(
    code: SmartAccountErrorCode,
    message: String,
    cause: Throwable? = null
) : SmartAccountException(code, message, cause) {

    /**
     * Invalid address error.
     */
    class InvalidAddress(message: String, cause: Throwable? = null) :
        ValidationException(SmartAccountErrorCode.INVALID_ADDRESS, message, cause)

    /**
     * Invalid amount error.
     */
    class InvalidAmount(message: String, cause: Throwable? = null) :
        ValidationException(SmartAccountErrorCode.INVALID_AMOUNT, message, cause)

    /**
     * Invalid input error.
     */
    class InvalidInput(message: String, cause: Throwable? = null) :
        ValidationException(SmartAccountErrorCode.INVALID_INPUT, message, cause)

    companion object {
        /**
         * Creates an invalid address error.
         *
         * @param address The invalid address string
         * @param cause Optional underlying cause
         * @return InvalidAddress exception instance
         */
        fun invalidAddress(address: String, cause: Throwable? = null) =
            InvalidAddress("Invalid address: $address", cause)

        /**
         * Creates an invalid amount error.
         *
         * @param amount The invalid amount string
         * @param reason Optional reason describing why the amount is invalid
         * @param cause Optional underlying cause
         * @return InvalidAmount exception instance
         */
        fun invalidAmount(amount: String, reason: String? = null, cause: Throwable? = null) =
            InvalidAmount("Invalid amount: $amount${reason?.let { " - $it" } ?: ""}", cause)

        /**
         * Creates an invalid input error.
         *
         * @param field The name of the invalid field
         * @param reason Description of why the input is invalid
         * @param cause Optional underlying cause
         * @return InvalidInput exception instance
         */
        fun invalidInput(field: String, reason: String, cause: Throwable? = null) =
            InvalidInput("Invalid input for $field: $reason", cause)
    }
}

// ============================================================================
// Storage Exceptions
// ============================================================================

/**
 * Storage-related errors (8xxx range).
 */
sealed class StorageException(
    code: SmartAccountErrorCode,
    message: String,
    cause: Throwable? = null
) : SmartAccountException(code, message, cause) {

    /**
     * Storage read operation failed error.
     */
    class ReadFailed(message: String, cause: Throwable? = null) :
        StorageException(SmartAccountErrorCode.STORAGE_READ_FAILED, message, cause)

    /**
     * Storage write operation failed error.
     */
    class WriteFailed(message: String, cause: Throwable? = null) :
        StorageException(SmartAccountErrorCode.STORAGE_WRITE_FAILED, message, cause)

    companion object {
        /**
         * Creates a storage read failed error.
         *
         * @param key The storage key that failed to read
         * @param cause Optional underlying cause
         * @return ReadFailed exception instance
         */
        fun readFailed(key: String, cause: Throwable? = null) =
            ReadFailed("Storage read failed for key: $key", cause)

        /**
         * Creates a storage write failed error.
         *
         * @param key The storage key that failed to write
         * @param cause Optional underlying cause
         * @return WriteFailed exception instance
         */
        fun writeFailed(key: String, cause: Throwable? = null) =
            WriteFailed("Storage write failed for key: $key", cause)
    }
}

// ============================================================================
// Session Exceptions
// ============================================================================

/**
 * Session-related errors (9xxx range).
 */
sealed class SessionException(
    code: SmartAccountErrorCode,
    message: String,
    cause: Throwable? = null
) : SmartAccountException(code, message, cause) {

    /**
     * Session expired error.
     */
    class Expired(message: String = "Session has expired", cause: Throwable? = null) :
        SessionException(SmartAccountErrorCode.SESSION_EXPIRED, message, cause)

    /**
     * Invalid session error.
     */
    class Invalid(message: String, cause: Throwable? = null) :
        SessionException(SmartAccountErrorCode.SESSION_INVALID, message, cause)

    companion object {
        /**
         * Creates a session expired error.
         *
         * @param sessionId Optional session identifier that expired
         * @param cause Optional underlying cause
         * @return Expired exception instance
         */
        fun expired(sessionId: String? = null, cause: Throwable? = null) =
            Expired(sessionId?.let { "Session expired: $it" } ?: "Session has expired", cause)

        /**
         * Creates an invalid session error.
         *
         * @param reason Description of why the session is invalid
         * @param cause Optional underlying cause
         * @return Invalid exception instance
         */
        fun invalid(reason: String, cause: Throwable? = null) =
            Invalid("Invalid session: $reason", cause)
    }
}

/**
 * Indexer-related errors (10xxx range).
 */
sealed class IndexerException(
    code: SmartAccountErrorCode,
    message: String,
    cause: Throwable? = null
) : SmartAccountException(code, message, cause) {

    /**
     * Indexer request failed (network error or non-success HTTP status).
     */
    class RequestFailed(message: String, cause: Throwable? = null) :
        IndexerException(SmartAccountErrorCode.INDEXER_REQUEST_FAILED, message, cause)

    /**
     * Indexer request timed out.
     */
    class Timeout(message: String, cause: Throwable? = null) :
        IndexerException(SmartAccountErrorCode.INDEXER_TIMEOUT, message, cause)

    companion object {
        /**
         * Creates a [RequestFailed] exception for indexer request failures.
         *
         * @param reason Description of why the request failed
         * @param cause Optional underlying exception
         * @return An [IndexerException.RequestFailed] instance
         */
        fun requestFailed(reason: String, cause: Throwable? = null) =
            RequestFailed("Indexer request failed: $reason", cause)

        /**
         * Creates a [Timeout] exception for indexer request timeouts.
         *
         * @param url The URL that timed out
         * @param cause Optional underlying exception
         * @return An [IndexerException.Timeout] instance
         */
        fun timeout(url: String, cause: Throwable? = null) =
            Timeout("Indexer request timed out: $url", cause)
    }
}

// ============================================================================
// Smart Account Constants
// ============================================================================

/**
 * Cryptographic and protocol-level constants for Smart Account operations.
 */
object SmartAccountConstants {
    /**
     * Size in bytes of an Ed25519 public key (RFC 8032).
     */
    const val ED25519_PUBLIC_KEY_SIZE = 32

    /**
     * Size in bytes of an Ed25519 secret key seed (RFC 8032). Equal to [ED25519_PUBLIC_KEY_SIZE]
     * for Ed25519 — kept as a distinct constant so validations remain semantically accurate.
     */
    const val ED25519_SECRET_KEY_SIZE = 32

    /**
     * Size in bytes of an uncompressed secp256r1 public key (1 prefix byte + 32 x-coordinate + 32 y-coordinate).
     */
    const val SECP256R1_PUBLIC_KEY_SIZE = 65

    /**
     * Uncompressed point prefix byte (0x04) as defined in SEC 1 for secp256r1 public keys.
     */
    const val UNCOMPRESSED_PUBKEY_PREFIX: Byte = 0x04

    /**
     * Ed25519 signature length in bytes (RFC 8032).
     */
    const val ED25519_SIGNATURE_SIZE = 64

    /**
     * Length of a Stellar S-strkey secret seed (Base32 encoding of version + 32-byte seed + 2-byte checksum).
     */
    const val ED25519_SECRET_KEY_STRKEY_LENGTH = 56

    /**
     * Number of characters of an address used in error-message excerpts.
     */
    const val ADDRESS_PREFIX_LENGTH = 8
}

// ============================================================================
// Contract Error Codes
// ============================================================================

/**
 * A decoded OpenZeppelin smart-account contract error: its numeric [code], the contract
 * error enum it belongs to ([contract]), and the [name] of the variant, exactly as
 * declared by the deployed contracts. Variant names repeat across the policy enums (for
 * example `NotAllowed`), so [contract] is required to disambiguate; [code] is globally
 * unique.
 */
data class OZContractError(
    val code: Int,
    val contract: String,
    val name: String
)

/**
 * Contract-level error codes from the OpenZeppelin smart account, WebAuthn verifier, and
 * policy contracts.
 *
 * The named constants below cover the smart account contract's own error enum — the codes
 * a caller is most likely to branch on. [decode] resolves any known code (smart account,
 * WebAuthn, or a policy contract) into its contract and variant name. A failed transaction
 * surfaces the raw `Error(Contract, #NNNN)` message inside the thrown exception; extract
 * the code and pass it to [decode], or match it against a constant.
 */
object ContractErrorCodes {

    // Smart account contract (SmartAccountError, codes 3000-3018; 3001 is unused).

    /** The referenced context rule does not exist on the account. */
    const val CONTEXT_RULE_NOT_FOUND = 3000

    /** The invocation context could not be validated against the account's context rules. */
    const val UNVALIDATED_CONTEXT = 3002

    /** An external signer's verifier contract rejected the signature. */
    const val EXTERNAL_VERIFICATION_FAILED = 3003

    /** A context rule must have at least one signer or one policy. */
    const val NO_SIGNERS_AND_POLICIES = 3004

    /** The context rule's valid_until ledger has already passed. */
    const val PAST_VALID_UNTIL = 3005

    /** The referenced signer is not present on the context rule. */
    const val SIGNER_NOT_FOUND = 3006

    /** The signer is already present on the context rule. */
    const val DUPLICATE_SIGNER = 3007

    /** The referenced policy is not installed on the context rule. */
    const val POLICY_NOT_FOUND = 3008

    /** The policy is already installed on the context rule. */
    const val DUPLICATE_POLICY = 3009

    /** The context rule exceeds the maximum number of signers. */
    const val TOO_MANY_SIGNERS = 3010

    /** The context rule exceeds the maximum number of policies. */
    const val TOO_MANY_POLICIES = 3011

    /** Integer arithmetic overflow occurred in the contract. */
    const val MATH_OVERFLOW = 3012

    /** The key_data field on a signer exceeds the maximum allowed size. */
    const val KEY_DATA_TOO_LARGE = 3013

    /** The number of context rule IDs in the auth payload does not match the expected count. */
    const val CONTEXT_RULE_IDS_LENGTH_MISMATCH = 3014

    /** A name field (e.g. context rule name) exceeds the maximum allowed length. */
    const val NAME_TOO_LONG = 3015

    /** The signer is not authorized to sign the given context rule. */
    const val UNAUTHORIZED_SIGNER = 3016

    /** A Delegated signer's address is the contract of a context being authorized. */
    const val DELEGATED_SIGNER_IS_CONTEXT_CONTRACT = 3017

    /** A Delegated signer's address is the smart account itself. */
    const val SELF_DELEGATED_SIGNER = 3018

    /**
     * Decodes a raw contract error [code] into the OZ contract and variant name that
     * defined it, or null if [code] is not a known OZ smart-account contract error.
     */
    fun decode(code: Int): OZContractError? = CODE_TABLE[code]

    /**
     * Extracts and decodes the first known contract error code from an error [message].
     *
     * Soroban RPC surfaces contract failures as `Error(Contract, #NNNN)` inside simulation
     * and submission error strings (typically the message of a thrown
     * `TransactionException`). This scans the message for such markers and returns the
     * first one whose code is a known OZ smart-account contract error, or null when the
     * message is null, carries no marker, or carries only unknown codes.
     */
    fun decodeFromMessage(message: String?): OZContractError? {
        if (message == null) return null
        return CONTRACT_ERROR_REGEX.findAll(message)
            .mapNotNull { match -> match.groupValues[1].toIntOrNull()?.let { decode(it) } }
            .firstOrNull()
    }

    /**
     * Decodes the contract error that a failed simulation reports into the OZ contract and
     * variant name that defined it.
     *
     * Reads only [SimulationFailureDetails.reportedContractError]; the message and later events
     * are not searched. Returns null when the failure carries no reported error or its code is not
     * a known OZ smart-account contract error. The reported error comes from the host error
     * header or, after a masked header, from the earliest contract error in the diagnostic
     * events; that selection is a heuristic, and a foreign contract's code can collide with this
     * table.
     *
     * @param failure The exception thrown for the failed simulation
     * @return the named OZ contract error, or null
     */
    fun decodeFromSimulationFailure(failure: SimulationFailureDetails): OZContractError? {
        val code = failure.reportedContractError?.code ?: return null
        if (code > Int.MAX_VALUE.toUInt()) return null
        return decode(code.toInt())
    }

    private val CONTRACT_ERROR_REGEX = Regex("""Error\s*\(\s*Contract\s*,\s*#(\d+)\s*\)""")

    private val CODE_TABLE: Map<Int, OZContractError> = listOf(
        // SmartAccountError (3000-3018; 3001 unused)
        OZContractError(3000, "SmartAccountError", "ContextRuleNotFound"),
        OZContractError(3002, "SmartAccountError", "UnvalidatedContext"),
        OZContractError(3003, "SmartAccountError", "ExternalVerificationFailed"),
        OZContractError(3004, "SmartAccountError", "NoSignersAndPolicies"),
        OZContractError(3005, "SmartAccountError", "PastValidUntil"),
        OZContractError(3006, "SmartAccountError", "SignerNotFound"),
        OZContractError(3007, "SmartAccountError", "DuplicateSigner"),
        OZContractError(3008, "SmartAccountError", "PolicyNotFound"),
        OZContractError(3009, "SmartAccountError", "DuplicatePolicy"),
        OZContractError(3010, "SmartAccountError", "TooManySigners"),
        OZContractError(3011, "SmartAccountError", "TooManyPolicies"),
        OZContractError(3012, "SmartAccountError", "MathOverflow"),
        OZContractError(3013, "SmartAccountError", "KeyDataTooLarge"),
        OZContractError(3014, "SmartAccountError", "ContextRuleIdsLengthMismatch"),
        OZContractError(3015, "SmartAccountError", "NameTooLong"),
        OZContractError(3016, "SmartAccountError", "UnauthorizedSigner"),
        OZContractError(3017, "SmartAccountError", "DelegatedSignerIsContextContract"),
        OZContractError(3018, "SmartAccountError", "SelfDelegatedSigner"),
        // WebAuthnError (3110-3119)
        OZContractError(3110, "WebAuthnError", "SignaturePayloadInvalid"),
        OZContractError(3111, "WebAuthnError", "ClientDataTooLong"),
        OZContractError(3112, "WebAuthnError", "JsonParseError"),
        OZContractError(3113, "WebAuthnError", "TypeFieldInvalid"),
        OZContractError(3114, "WebAuthnError", "ChallengeInvalid"),
        OZContractError(3115, "WebAuthnError", "AuthDataFormatInvalid"),
        OZContractError(3116, "WebAuthnError", "PresentBitNotSet"),
        OZContractError(3117, "WebAuthnError", "VerifiedBitNotSet"),
        OZContractError(3118, "WebAuthnError", "BackupEligibilityAndStateNotSet"),
        OZContractError(3119, "WebAuthnError", "KeyDataInvalid"),
        // SimpleThresholdError (3200-3203)
        OZContractError(3200, "SimpleThresholdError", "SmartAccountNotInstalled"),
        OZContractError(3201, "SimpleThresholdError", "InvalidThreshold"),
        OZContractError(3202, "SimpleThresholdError", "NotAllowed"),
        OZContractError(3203, "SimpleThresholdError", "AlreadyInstalled"),
        // WeightedThresholdError (3210-3214)
        OZContractError(3210, "WeightedThresholdError", "SmartAccountNotInstalled"),
        OZContractError(3211, "WeightedThresholdError", "InvalidThreshold"),
        OZContractError(3212, "WeightedThresholdError", "MathOverflow"),
        OZContractError(3213, "WeightedThresholdError", "NotAllowed"),
        OZContractError(3214, "WeightedThresholdError", "AlreadyInstalled"),
        // SpendingLimitError (3220-3227)
        OZContractError(3220, "SpendingLimitError", "SmartAccountNotInstalled"),
        OZContractError(3221, "SpendingLimitError", "SpendingLimitExceeded"),
        OZContractError(3222, "SpendingLimitError", "InvalidLimitOrPeriod"),
        OZContractError(3223, "SpendingLimitError", "NotAllowed"),
        OZContractError(3224, "SpendingLimitError", "HistoryCapacityExceeded"),
        OZContractError(3225, "SpendingLimitError", "AlreadyInstalled"),
        OZContractError(3226, "SpendingLimitError", "LessThanZero"),
        OZContractError(3227, "SpendingLimitError", "OnlyCallContractAllowed")
    ).associateBy { it.code }
}
