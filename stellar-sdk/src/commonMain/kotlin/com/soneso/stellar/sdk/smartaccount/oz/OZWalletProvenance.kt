//
//  OZWalletProvenance.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.smartaccount.oz

import com.soneso.stellar.sdk.AbstractTransaction
import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.horizon.exceptions.BadRequestException
import com.soneso.stellar.sdk.horizon.exceptions.ConnectionErrorException
import com.soneso.stellar.sdk.rpc.responses.GetTransactionStatus
import com.soneso.stellar.sdk.rpc.responses.HostErrorHeader
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.smartaccount.core.*
import com.soneso.stellar.sdk.xdr.ContractExecutableXdr
import com.soneso.stellar.sdk.xdr.ContractIDPreimageXdr
import com.soneso.stellar.sdk.xdr.CreateContractArgsV2Xdr
import com.soneso.stellar.sdk.xdr.FeeBumpTransactionInnerTxXdr
import com.soneso.stellar.sdk.xdr.HostFunctionXdr
import com.soneso.stellar.sdk.xdr.InvokeContractArgsXdr
import com.soneso.stellar.sdk.xdr.OperationBodyXdr
import com.soneso.stellar.sdk.xdr.OperationXdr
import com.soneso.stellar.sdk.xdr.SCAddressXdr
import com.soneso.stellar.sdk.xdr.SCSymbolXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.xdr.TransactionEnvelopeXdr
import com.soneso.stellar.sdk.xdr.TransactionSignaturePayloadTaggedTransactionXdr
import com.soneso.stellar.sdk.xdr.fromXdrBase64
import io.ktor.serialization.ContentConvertException
import kotlinx.serialization.SerializationException

/** The single constructor signer of a wallet: its passkey's public key and credential ID. */
internal class BirthSigner(val publicKey: ByteArray, val credentialIdBytes: ByteArray)

/** A wallet creation that fits the birth profile: its signer and the WASM hash it installed. */
internal class VerifiedBirth(val signer: BirthSigner, val birthWasmHash: String)

/**
 * Verifies a wallet's creation against the configuration and a passkey assertion against the
 * configured WebAuthn verifier, for the passkey connect and for sync.
 */
internal class OZWalletProvenance(private val kit: OZSmartAccountKit) {

    private val network get() = Network(kit.config.networkPassphrase)

    // MARK: - Birth verification

    /**
     * Verifies the creation of [target], a wallet of the passkey [credentialId]. The record's
     * [localHash] is tried first: when its transaction creates the target, that creation decides,
     * and a contradiction ends the verification. Otherwise the indexer's claim is checked, against
     * [latestLedger].
     *
     * @throws WalletException.ProvenanceUnverified if no creation hash is known, the creation
     *   history is unavailable, the claim does not hold, or the creation lies outside the birth
     *   profile
     * @throws WalletException.IndexerBehind if an indexer behind the latest ledger does not list
     *   the target
     */
    suspend fun verifyBirth(target: String, credentialId: String, localHash: String?, latestLedger: Long): VerifiedBirth {
        val hash = localHash?.takeIf { it.isNotEmpty() }
        val local = hash?.let { readCreation(target, it) }
        if (local is CreationRead.Created) return birthOf(target, local.creation)
        val indexer = kit.indexerClient ?: if (hash != null && local == CreationRead.Unavailable) {
            historyUnavailable(target, hash)
        } else {
            provenance(
                target, WalletProvenanceReason.CREATION_HASH_UNKNOWN,
                "no creation hash of the wallet is known on this device and no indexer is configured"
            )
        }
        val lookup = try {
            indexer.lookupSchema2(credentialId)
        } catch (e: InvalidIndexerAnswer) {
            provenance(target, WalletProvenanceReason.INDEXER_MALFORMED, "the indexer answer is invalid: ${e.message}")
        }
        return verifyIndexedClaim(target, indexedCreationOf(lookup, target, latestLedger))
    }

    private suspend fun verifyIndexedClaim(target: String, claim: IndexedCreation): VerifiedBirth =
        when (val read = readCreation(target, claim.transactionHash)) {
            CreationRead.Unavailable -> historyUnavailable(target, claim.transactionHash)
            CreationRead.NotSuccessful -> provenance(
                target, WalletProvenanceReason.CLAIM_MISMATCH,
                "the claimed creation transaction ${claim.transactionHash} did not succeed"
            )
            CreationRead.NoTopLevelCreation -> provenance(
                target, WalletProvenanceReason.NOT_TOP_LEVEL_CREATION,
                "the claimed transaction ${claim.transactionHash} does not create the wallet in a top-level operation, " +
                    "so its envelope cannot prove the creation"
            )
            is CreationRead.Created -> {
                val wasm = wasmHashOf(read.creation)
                if (read.ledger != claim.ledger || wasm != claim.birthWasmHash) provenance(
                    target, WalletProvenanceReason.CLAIM_MISMATCH,
                    "the creation in ledger ${read.ledger} with WASM $wasm differs from the indexer's claim " +
                        "(ledger ${claim.ledger}, WASM ${claim.birthWasmHash})"
                )
                birthOf(target, read.creation)
            }
        }

    private fun historyUnavailable(target: String, hash: String): Nothing = provenance(
        target, WalletProvenanceReason.CREATION_HISTORY_UNAVAILABLE,
        "neither the RPC nor the Horizon server holds the creation transaction $hash; " +
            "configure a full-history Horizon source in horizonUrl"
    )

    // MARK: - Birth profile

    /**
     * Checks a CreateContractV2 creation of [target] against the birth profile: a WASM in
     * `acceptedBirthWasmHashes`, a preimage from an accepted deployer with the salt of the signer's
     * credential ID, and constructor arguments of one signer vector holding exactly the External
     * signer of the configured WebAuthn verifier (a P-256 key followed by a credential ID) and one
     * policy map equal to `defaultPolicies` or an accepted policy set.
     *
     * @throws WalletException.ProvenanceUnverified if the creation does not fit
     */
    private suspend fun birthOf(target: String, creation: CreateContractArgsV2Xdr): VerifiedBirth {
        fun mismatch(details: String): Nothing = provenance(target, WalletProvenanceReason.BIRTH_PROFILE_MISMATCH, details)

        val wasm = wasmHashOf(creation) ?: mismatch("the creation installs no WASM")
        requireAcceptedBirthBuild(target, wasm)
        // readCreation keeps only creations whose address preimage derives the target.
        val preimage = (creation.contractIdPreimage as ContractIDPreimageXdr.FromAddress).value
        val deployer = (preimage.address as? SCAddressXdr.AccountId)?.let { Address.fromSCAddress(it).toString() }
        if (deployer == null || deployer !in acceptedDeployers()) {
            mismatch("the wallet's deployer is neither the configured deployer nor in acceptedDeployers")
        }
        val args = creation.constructorArgs
        val signers = (args.getOrNull(0) as? SCValXdr.Vec)?.value?.value
        val policies = args.getOrNull(1)
        if (args.size != 2 || signers == null || policies !is SCValXdr.Map) {
            mismatch("the constructor does not take one signer vector and one policy map")
        }
        val signer = signers.singleOrNull()?.let { birthSignerOf(it) }
            ?: mismatch("the constructor does not hold exactly one External signer of the configured WebAuthn verifier")
        if (!preimage.salt.value.contentEquals(SmartAccountUtils.getContractSalt(signer.credentialIdBytes))) {
            mismatch("the creation salt is not the salt of the signer's credential ID")
        }
        if (!isAcceptedBirthPolicyMap(policies)) {
            mismatch("the constructor policies are neither defaultPolicies nor one of acceptedPolicySets")
        }
        return VerifiedBirth(signer, wasm)
    }

    /**
     * Refuses a wallet created with [birthWasmHash] when `acceptedBirthWasmHashes` does not list it.
     *
     * @return The accepted [birthWasmHash]
     * @throws WalletException.ProvenanceUnverified with [WalletProvenanceReason.BIRTH_BUILD_NOT_ACCEPTED]
     */
    fun requireAcceptedBirthBuild(target: String, birthWasmHash: String?): String {
        if (birthWasmHash == null || birthWasmHash !in kit.config.resolvedAcceptedBirthWasmHashes) provenance(
            target, WalletProvenanceReason.BIRTH_BUILD_NOT_ACCEPTED,
            "the wallet was created with WASM $birthWasmHash, which acceptedBirthWasmHashes does not list"
        )
        return birthWasmHash
    }

    /** Whether the constructor policy map [policies] equals `defaultPolicies` or an accepted policy set. */
    fun isAcceptedBirthPolicyMap(policies: SCValXdr): Boolean {
        // SCValXdr holds byte arrays without value equality, so the maps compare by their XDR.
        val encoded = OZPolicyManager.scValToXdrBytes(policies)
        return kit.config.acceptedBirthPolicyMaps.any { OZPolicyManager.scValToXdrBytes(it).contentEquals(encoded) }
    }

    private suspend fun acceptedDeployers(): Set<String> =
        kit.config.acceptedDeployers.toSet() + kit.getDeployer().getAccountId()

    /** The External signer of the configured verifier with a valid key, or null for any other signer. */
    private fun birthSignerOf(signer: SCValXdr): BirthSigner? {
        val fields = try {
            SmartAccountAuthPayloadCodec.signerFieldsFromScVal(signer)
        } catch (_: TransactionException) {
            return null
        } as? SignerScValFields.External ?: return null
        val keyData = fields.keyData
        val keySize = SmartAccountConstants.SECP256R1_PUBLIC_KEY_SIZE
        if (fields.verifierAddress != kit.config.webauthnVerifierAddress || keyData.size <= keySize) return null
        val publicKey = keyData.copyOfRange(0, keySize)
        try {
            SmartAccountUtils.requireValidPublicKey(publicKey)
        } catch (_: ValidationException) {
            return null
        }
        return BirthSigner(publicKey, keyData.copyOfRange(keySize, keyData.size))
    }

    private fun wasmHashOf(creation: CreateContractArgsV2Xdr): String? =
        (creation.executable as? ContractExecutableXdr.WasmHash)?.let { Util.bytesToHex(it.value.value) }

    // MARK: - Creation history

    /** What the history holds for a claimed creation transaction. */
    private sealed class CreationRead {
        data object Unavailable : CreationRead()
        data object NotSuccessful : CreationRead()
        data object NoTopLevelCreation : CreationRead()
        class Created(val creation: CreateContractArgsV2Xdr, val ledger: Long) : CreationRead()
    }

    /**
     * Reads transaction [hash] from the RPC, then from Horizon, and finds the top-level creation of
     * [target] in it.
     *
     * @throws WalletException.ProvenanceUnverified if the answer does not decode, names another
     *   transaction, has no ledger, creates the target more than once, or creates it with
     *   CreateContract (v1), which the birth profile excludes
     */
    private suspend fun readCreation(target: String, hash: String): CreationRead {
        val fetched = fetchTransaction(target, hash) ?: return CreationRead.Unavailable
        if (!fetched.success) return CreationRead.NotSuccessful
        val envelopeXdr = fetched.envelopeXdr ?: undecodable(target, hash, null)
        val envelope = try {
            TransactionEnvelopeXdr.fromXdrBase64(envelopeXdr)
        } catch (e: Exception) {
            undecodable(target, hash, e)
        }
        val operations = requireClaimedHash(target, hash, envelope)
        if (fetched.ledger < 1) provenance(target, WalletProvenanceReason.CLAIM_MISMATCH, "transaction $hash names ledger ${fetched.ledger}")
        val hostFunctions = operations.mapNotNull { (it.body as? OperationBodyXdr.InvokeHostFunctionOp)?.value?.hostFunction }
        if (hostFunctions.any { it is HostFunctionXdr.CreateContract && createsTarget(it.value.contractIdPreimage, target) }) {
            provenance(target, WalletProvenanceReason.BIRTH_PROFILE_MISMATCH, "transaction $hash creates the wallet with CreateContract (v1)")
        }
        val creations = hostFunctions.filterIsInstance<HostFunctionXdr.CreateContractV2>()
            .filter { createsTarget(it.value.contractIdPreimage, target) }
        return when (creations.size) {
            0 -> CreationRead.NoTopLevelCreation
            1 -> CreationRead.Created(creations.single().value, fetched.ledger)
            else -> provenance(target, WalletProvenanceReason.CLAIM_MISMATCH, "transaction $hash creates the wallet ${creations.size} times")
        }
    }

    /**
     * Checks that [hash] names [envelope], by its own or a fee bump's inner hash, and returns the
     * operations of the transaction.
     */
    private suspend fun requireClaimedHash(target: String, hash: String, envelope: TransactionEnvelopeXdr): List<OperationXdr> {
        val identity = transactionIdentity(envelope, network)
        if (hash.lowercase() !in identity.hashes) {
            provenance(target, WalletProvenanceReason.CLAIM_MISMATCH, "the history returned another transaction for $hash")
        }
        return identity.operations
    }

    private suspend fun createsTarget(preimage: ContractIDPreimageXdr, target: String): Boolean {
        val fromAddress = (preimage as? ContractIDPreimageXdr.FromAddress)?.value ?: return false
        return Address.deriveContractId(Address.fromSCAddress(fromAddress.address), fromAddress.salt.value, network) == target
    }

    /**
     * Whether transaction [hash], sent for the wallet [contractId], succeeded, as the RPC or the
     * Horizon server reports it.
     *
     * @return The success flag, or null when no source holds the transaction
     * @throws WalletException.ProvenanceUnverified if an answer does not decode
     */
    suspend fun readTransactionSuccess(contractId: String, hash: String): Boolean? = fetchTransaction(contractId, hash)?.success

    /** A transaction as a history source returned it. */
    private class FetchedTransaction(val envelopeXdr: String?, val success: Boolean, val ledger: Long)

    /**
     * Reads transaction [hash] from the RPC and, when the RPC does not hold it, from the Horizon
     * server. Horizon answers 404 and 410 mean the transaction is not available there.
     *
     * @return The transaction, or null when no source holds it
     * @throws WalletException.ProvenanceUnverified if an answer does not decode
     */
    private suspend fun fetchTransaction(target: String, hash: String): FetchedTransaction? {
        val rpc = try {
            kit.sorobanServer.getTransaction(hash)
        } catch (e: IllegalArgumentException) {
            undecodable(target, hash, e)
        }
        if (rpc.status != GetTransactionStatus.NOT_FOUND) {
            return FetchedTransaction(rpc.envelopeXdr, rpc.status == GetTransactionStatus.SUCCESS, rpc.ledger ?: 0)
        }
        val horizon = kit.horizonServer ?: return null
        val response = try {
            horizon.transactions().transaction(hash)
        } catch (e: BadRequestException) {
            if (e.code == HTTP_NOT_FOUND || e.code == HTTP_GONE) return null
            throw e
        } catch (e: ConnectionErrorException) {
            val cause = generateSequence(e.cause) { it.cause }
                .firstOrNull { it is SerializationException || it is ContentConvertException }
            if (cause != null) undecodable(target, hash, cause)
            throw e
        }
        return FetchedTransaction(response.envelopeXdr, response.successful, response.ledger)
    }

    private fun undecodable(target: String, hash: String, cause: Throwable?): Nothing = throw WalletException.provenanceUnverified(
        target, WalletProvenanceReason.HISTORY_UNDECODABLE, "the history answer for transaction $hash does not decode", cause
    )

    // MARK: - Assertion

    /**
     * Verifies a passkey [assertion] over [challenge] by simulating `verify` of the configured
     * WebAuthn verifier with the key data [publicKey] followed by [credentialIdBytes]. The
     * verifier checks the type, the challenge, the flags and the P-256 signature.
     *
     * @throws WalletException.OwnershipUnverified if the verifier returns false, fails with a
     *   contract error, or the host refuses the signature (a `Crypto` host error)
     * @throws TransactionException.SimulationFailed if the simulation asks for a restore, fails
     *   otherwise, or returns no boolean
     * @throws ValidationException.InvalidInput if the assertion's signature is not strict DER
     */
    suspend fun verifyAssertion(
        contractId: String,
        credentialId: String,
        publicKey: ByteArray,
        credentialIdBytes: ByteArray,
        challenge: ByteArray,
        assertion: WebAuthnAuthenticationResult
    ) {
        val signature = WebAuthnSignature(
            authenticatorData = assertion.authenticatorData,
            clientData = assertion.clientDataJSON,
            signature = SmartAccountUtils.normalizeSignature(assertion.signature)
        )
        val call = HostFunctionXdr.InvokeContract(
            InvokeContractArgsXdr(
                contractAddress = Address(kit.config.webauthnVerifierAddress).toSCAddress(),
                functionName = SCSymbolXdr("verify"),
                args = listOf(Scv.toBytes(challenge), Scv.toBytes(publicKey + credentialIdBytes), Scv.toBytes(signature.toAuthPayloadBytes()))
            )
        )
        val simulation = kit.transactionOperations.simulate(call)
        val error = simulation.error
        if (error != null) {
            // The verifier is the only contract invoked, so a contract error is its refusal.
            when (HostErrorHeader.errorType(error)) {
                "Contract", "Crypto" -> throw WalletException.ownershipUnverified(
                    contractId, credentialId, "the WebAuthn verifier refused the assertion: ${error.lineSequence().first()}"
                )
                else -> throw TransactionException.simulationFailed(
                    "Assertion simulation error: $error", simulation.events.orEmpty(), simulation.reportedContractError()
                )
            }
        }
        if (simulation.restorePreamble != null) {
            throw TransactionException.simulationFailed("The WebAuthn verifier ${kit.config.webauthnVerifierAddress} needs a restore")
        }
        when (val result = simulation.results?.firstOrNull()?.parseXdr()) {
            is SCValXdr.B -> if (!result.value) throw WalletException.ownershipUnverified(
                contractId, credentialId, "the WebAuthn verifier returned false for the assertion"
            )
            else -> throw TransactionException.simulationFailed(
                "The WebAuthn verifier returned ${result?.discriminant ?: "no value"} instead of a boolean"
            )
        }
    }

    private fun provenance(target: String, reason: WalletProvenanceReason, details: String): Nothing =
        throw WalletException.provenanceUnverified(target, reason, details)

    private companion object {
        const val HTTP_NOT_FOUND = 404
        const val HTTP_GONE = 410
    }
}

/**
 * The hashes a transaction is found by, its own and for a fee bump also its inner transaction's,
 * in lowercase hex, and the operations it runs. A V0 envelope has neither.
 */
internal class TransactionIdentity(val hashes: List<String>, val operations: List<OperationXdr>)

/**
 * Computes the [TransactionIdentity] of [envelope] on [network] from the decoded XDR, which
 * encodes to the bytes the network hashed.
 */
internal suspend fun transactionIdentity(envelope: TransactionEnvelopeXdr, network: Network): TransactionIdentity {
    suspend fun hashOf(tagged: TransactionSignaturePayloadTaggedTransactionXdr) =
        Util.bytesToHex(Util.hash(AbstractTransaction.getTransactionSignatureBase(tagged, network)))
    return when (envelope) {
        is TransactionEnvelopeXdr.V0 -> TransactionIdentity(emptyList(), emptyList())
        is TransactionEnvelopeXdr.V1 -> TransactionIdentity(
            listOf(hashOf(TransactionSignaturePayloadTaggedTransactionXdr.Tx(envelope.value.tx))),
            envelope.value.tx.operations
        )
        is TransactionEnvelopeXdr.FeeBump -> when (val inner = envelope.value.tx.innerTx) {
            is FeeBumpTransactionInnerTxXdr.V1 -> TransactionIdentity(
                listOf(
                    hashOf(TransactionSignaturePayloadTaggedTransactionXdr.FeeBump(envelope.value.tx)),
                    hashOf(TransactionSignaturePayloadTaggedTransactionXdr.Tx(inner.value.tx))
                ),
                inner.value.tx.operations
            )
        }
    }
}
