//
//  TransactionOperationsValidationTest.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.unitTests.smartaccount.oz

import com.soneso.stellar.sdk.unitTests.smartaccount.assertLastUsedCancellation
import com.soneso.stellar.sdk.unitTests.smartaccount.assertNoSigningPromptAfterCancellation
import com.soneso.stellar.sdk.unitTests.smartaccount.assertCancellationBoundaries
import com.soneso.stellar.sdk.unitTests.smartaccount.assertCallerCancellation
import com.soneso.stellar.sdk.unitTests.smartaccount.DEFAULT_TEST_ACCOUNT_EXECUTABLE
import com.soneso.stellar.sdk.unitTests.smartaccount.IndependentAuthDigest
import com.soneso.stellar.sdk.unitTests.smartaccount.KeyPairDeployerSigner
import com.soneso.stellar.sdk.unitTests.smartaccount.MockRelayer
import com.soneso.stellar.sdk.unitTests.smartaccount.MockWebAuthnProvider
import com.soneso.stellar.sdk.unitTests.smartaccount.assertSignedInOrder
import com.soneso.stellar.sdk.unitTests.smartaccount.assertSubmitsSignedEntries
import com.soneso.stellar.sdk.unitTests.smartaccount.buildAccountEntryXdr
import com.soneso.stellar.sdk.unitTests.smartaccount.buildAuthEntry
import com.soneso.stellar.sdk.unitTests.smartaccount.buildConfig
import com.soneso.stellar.sdk.unitTests.smartaccount.buildMinimalSorobanData
import com.soneso.stellar.sdk.unitTests.smartaccount.buildNoRpcMockServer
import com.soneso.stellar.sdk.unitTests.smartaccount.buildSimulationErrorMockServer
import com.soneso.stellar.sdk.unitTests.smartaccount.SIMULATION_REACHED_SENTINEL
import com.soneso.stellar.sdk.unitTests.smartaccount.contractInstanceEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.emptyLedgerEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.invalidUtf8AccountEntryXdrBase64
import com.soneso.stellar.sdk.unitTests.smartaccount.invocationXdr
import com.soneso.stellar.sdk.unitTests.smartaccount.latestLedgerResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.ledgerEntriesResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.relayerSuccessJson
import com.soneso.stellar.sdk.unitTests.smartaccount.relayerSuccessWithoutHashJson
import com.soneso.stellar.sdk.unitTests.smartaccount.requestTransactionSource
import com.soneso.stellar.sdk.unitTests.smartaccount.simulateErrorResponseJson
import com.soneso.stellar.sdk.unitTests.smartaccount.stubHostFunction
import com.soneso.stellar.sdk.unitTests.smartaccount.withCredentialAddress
import com.soneso.stellar.sdk.unitTests.smartaccount.withNonce
import com.soneso.stellar.sdk.AbstractTransaction
import com.soneso.stellar.sdk.Account
import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.FriendBot
import com.soneso.stellar.sdk.InvokeHostFunctionOperation
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.MemoNone
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Transaction
import com.soneso.stellar.sdk.TransactionBuilder
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.contract.SACClient
import com.soneso.stellar.sdk.crypto.getSha256Crypto
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.rpc.responses.SimulateTransactionResponse
import com.soneso.stellar.sdk.rpc.exception.AccountNotFoundException
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.smartaccount.core.CredentialException
import com.soneso.stellar.sdk.smartaccount.core.DelegatedSigner
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountAuth
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountConstants
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountErrorCode
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountSigner
import com.soneso.stellar.sdk.smartaccount.core.SubmissionMethod
import com.soneso.stellar.sdk.smartaccount.core.TransactionException
import com.soneso.stellar.sdk.smartaccount.core.ValidationException
import com.soneso.stellar.sdk.smartaccount.core.WalletException
import com.soneso.stellar.sdk.smartaccount.core.WebAuthnException
import com.soneso.stellar.sdk.smartaccount.oz.AllowCredential
import com.soneso.stellar.sdk.smartaccount.oz.ConnectedWallet
import com.soneso.stellar.sdk.smartaccount.oz.ContextRuleType
import com.soneso.stellar.sdk.smartaccount.oz.ExternalWalletAdapter
import com.soneso.stellar.sdk.smartaccount.oz.CredentialDeploymentStatus
import com.soneso.stellar.sdk.smartaccount.oz.InMemoryStorageAdapter
import com.soneso.stellar.sdk.smartaccount.oz.OZConstants
import com.soneso.stellar.sdk.smartaccount.oz.OZDeployerSigner
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountConfig
import com.soneso.stellar.sdk.smartaccount.oz.OZRelayerClient
import com.soneso.stellar.sdk.smartaccount.oz.OZSmartAccountKit
import com.soneso.stellar.sdk.smartaccount.oz.OZWalletOperations
import com.soneso.stellar.sdk.smartaccount.oz.SubmissionObserver
import com.soneso.stellar.sdk.smartaccount.oz.PolicyInstallParams
import com.soneso.stellar.sdk.smartaccount.oz.RelayerErrorCodes
import com.soneso.stellar.sdk.smartaccount.oz.ResolveContextRuleIds
import com.soneso.stellar.sdk.smartaccount.oz.SelectedSigner
import com.soneso.stellar.sdk.smartaccount.oz.SignAuthEntryOptions
import com.soneso.stellar.sdk.smartaccount.oz.SignAuthEntryResult
import com.soneso.stellar.sdk.smartaccount.oz.SmartAccountEvent
import com.soneso.stellar.sdk.smartaccount.oz.StorageAdapter
import com.soneso.stellar.sdk.smartaccount.oz.StoredCredential
import com.soneso.stellar.sdk.smartaccount.oz.TransactionResult
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnAuthenticationResult
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnProvider
import com.soneso.stellar.sdk.smartaccount.oz.WebAuthnRegistrationResult
import com.soneso.stellar.sdk.xdr.ContractExecutableXdr
import com.soneso.stellar.sdk.xdr.ContractIDPreimageFromAddressXdr
import com.soneso.stellar.sdk.xdr.ContractIDPreimageXdr
import com.soneso.stellar.sdk.xdr.ContractIDXdr
import com.soneso.stellar.sdk.xdr.CreateContractArgsXdr
import com.soneso.stellar.sdk.xdr.HashIDPreimageSorobanAuthorizationWithAddressXdr
import com.soneso.stellar.sdk.xdr.HashIDPreimageSorobanAuthorizationXdr
import com.soneso.stellar.sdk.xdr.HashIDPreimageXdr
import com.soneso.stellar.sdk.xdr.HashXdr
import com.soneso.stellar.sdk.xdr.HostFunctionXdr
import com.soneso.stellar.sdk.xdr.Int64Xdr
import com.soneso.stellar.sdk.xdr.InvokeContractArgsXdr
import com.soneso.stellar.sdk.xdr.MuxedContractXdr
import com.soneso.stellar.sdk.xdr.SCAddressXdr
import com.soneso.stellar.sdk.xdr.SCMapEntryXdr
import com.soneso.stellar.sdk.xdr.SCMapXdr
import com.soneso.stellar.sdk.xdr.SCSymbolXdr
import com.soneso.stellar.sdk.xdr.SCValTypeXdr
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.xdr.SorobanAddressCredentialsWithDelegatesXdr
import com.soneso.stellar.sdk.xdr.SorobanAddressCredentialsXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizationEntryXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizedFunctionXdr
import com.soneso.stellar.sdk.xdr.SorobanAuthorizedInvocationXdr
import com.soneso.stellar.sdk.xdr.SorobanCredentialsXdr
import com.soneso.stellar.sdk.xdr.Uint256Xdr
import com.soneso.stellar.sdk.xdr.Uint32Xdr
import com.soneso.stellar.sdk.xdr.Uint64Xdr
import com.soneso.stellar.sdk.xdr.XdrWriter
import com.soneso.stellar.sdk.xdr.fromXdrBase64
import com.soneso.stellar.sdk.xdr.toXdrBase64
import com.ionspin.kotlin.bignum.integer.BigInteger
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpResponseValidator
import io.ktor.client.statement.HttpResponsePipeline
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.cancellation.CancellationException
import kotlin.reflect.KClass
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Unit tests for [OZTransactionOperations]: input validation, the single-passkey signing
 * and submission lifecycle, and the outcome mapping of a submitted transaction.
 *
 * Validation:
 * - transfer() (not-connected guard, invalid recipient, self-transfer, invalid amount,
 *   invalid token contract with and without an explicit decimals scale)
 * - contractCall() and executeAndSubmit() (not-connected guard, invalid target,
 *   empty function name, guard ordering)
 * - TransactionResult construction, defaults and equality; SubmissionMethod entries;
 *   the ResolveContextRuleIds typealias
 *
 * Signing lifecycle (submit(), driven through contractCall / executeAndSubmit / transfer):
 * - an auth entry addressed to the connected smart account is signed with the passkey; the
 *   WebAuthn challenge is the auth digest binding the resolved rule IDs to the entry payload,
 *   and the allowCredentials constraint carries the stored transport hints
 * - key data resolution: storage hit, storage miss falling back to the on-chain context-rule
 *   scan, and the not-found failure when neither holds the credential
 * - context rule IDs from an explicit resolver callback and from automatic on-chain resolution,
 *   plus the failure when no rule covers the invocation context
 * - entries that are not signed: source_account (Void) credentials pass through unchanged, and
 *   a simulation with no auth entries (results absent, empty, or without an auth member) emits
 *   a signed event without a credential
 * - failures: missing WebAuthn provider, an undecodable credential ID, a failing re-simulation,
 *   and forcing relayer submission with no relayer configured
 *
 * Submission outcomes:
 * - sendTransaction ERROR and TRY_AGAIN_LATER, a pending submission with no hash
 * - on-chain confirmation SUCCESS (with and without a ledger) and FAILED (with and without a
 *   result XDR)
 * - submitMultiSignerTransaction() routing to RPC by default and to the relayer when one is
 *   configured
 * - relayer submission: the host-function mode used when no source_account credentials remain,
 *   a rejected submission, and a submission accepted without a hash
 * - simulateAndExtractResult() failures surfaced through fetchTokenDecimals()
 *
 * fundWallet():
 * - not-connected and invalid-contract-address guards fire before any HTTP call, including the
 *   Friendbot request
 * - Friendbot returning a non-2xx status
 * - the temp account balance query returning a non-i128 value, and the balance being at or below
 *   the Friendbot reserve (both strictly below and exactly at, since the check is "<=")
 * - the funding-transfer simulation failing
 * - the full happy path, asserting the exact funded XLM amount returned
 * - auth-entry preparation for both credential shapes: source_account entries converted to fresh
 *   ADDRESS_V2 credentials signed over the address-bound preimage, and existing Address
 *   credentials re-signed with their arm, address and nonce preserved
 * - relayed funding, including a relayer rejection
 *
 * All Soroban RPC traffic is served by a scripted Ktor MockEngine and all storage is in-memory;
 * the relayer is likewise an [OZRelayerClient] over a MockEngine, so no test contacts the
 * network. fundWallet() additionally routes Friendbot through [FriendBot.httpClientOverride],
 * reset after every test since FriendBot is a process-wide singleton shared with the integration
 * test suite.
 *
 * Out of reach for a hermetic unit test: the NOT_FOUND arm of the post-submission confirmation
 * poll. [com.soneso.stellar.sdk.rpc.SorobanServer.pollTransaction] sleeps on real wall-clock time
 * between attempts, so exhausting its 30 attempts at the configured 3-second interval would take
 * about 90 seconds.
 */
class TransactionOperationsValidationTest {
    @Test
    fun testLastUsed_cancelledCaller_stopsBeforeWriteAndSubmission() = runTest {
        assertLastUsedCancellation(false)
    }


    @Test
    fun testSigningPrompt_cancelledByStorage_isNotShown() = runTest {
        assertNoSigningPromptAfterCancellation(false)
    }


    @Test
    fun transfer_cancelledRelayerReply_emitsSubmittedHash() = runTest {
        for (sourceAuth in listOf(false, true)) {
            val deployer = KeyPair.random()
            val account = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
            val sorobanData = buildMinimalSorobanData().toXdrBase64()
            val auth = if (sourceAuth) listOf(sourceAccountAuthEntry().toXdrBase64()) else emptyList()
            val simulation = simulateAuthResponseJson(auth, sorobanData)
            val responses = if (sourceAuth) listOf(
                simulation, latestLedgerResponseJson(),
                simulateValueResponseJson(Scv.toUint32(0u).toXdrBase64(), sorobanData), account, simulation
            ) else listOf(simulation, simulation)
            val hash = "81b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"
            var cancel: () -> Unit = {}
            val http = buildMockHttpClient(MockEngine(MockEngineConfig().apply {
                dispatcher = Dispatchers.Unconfined
                addHandler { respond(relayerSuccessJson(hash), headers = headersOf(HttpHeaders.ContentType, "application/json")) }
            }))
            http.responsePipeline.intercept(HttpResponsePipeline.Receive) {
                proceed()
                cancel()
            }
            val relayer = OZRelayerClient("https://relayer.example.com", injectedClient = http)
            val kit = createSigningKit(
                deployer, responses, relayerClient = relayer
            )
            val submitted = mutableListOf<SmartAccountEvent.TransactionSubmitted>()
            kit.events.on<SmartAccountEvent.TransactionSubmitted> { submitted.add(it) }
            assertCallerCancellation { cancelCall ->
                cancel = cancelCall
                kit.transactionOperations.transfer(validContractAddress, validAccountAddress, "1", decimals = 7)
            }
            assertEquals(listOf(hash), submitted.map { it.hash }, "source-account authorization=$sourceAuth")
            assertTrue(submitted.single().success)
            kit.close()
            http.close()
        }
    }

    @Test
    fun testCallerCancellationOnEntry_precedesValidation() = runTest {
        // Disconnected fixture or invalid input: only the entry check can win.
        assertCancellationBoundaries(
            "transfer entry" to { f -> f.kit.transactionOperations.transfer(f.contract, f.contract, "1", decimals = 7) },
            "fetchTokenDecimals entry" to { f -> f.kit.transactionOperations.fetchTokenDecimals("invalid") },
            "contractCall entry" to { f -> f.kit.transactionOperations.contractCall(f.contract, "noop") },
            "executeAndSubmit entry" to { f -> f.kit.transactionOperations.executeAndSubmit(f.contract, "noop") },
            onEntryOnly = true
        )
    }

    @Test
    fun testCallerCancellationBoundaries() = runTest {
        // Guards: valid connected calls also encounter inner cancellation boundaries.
        assertCancellationBoundaries(
            // Delegating guard: cancellation is also enforced by the called operation.
            "transfer" to { f -> f.kit.transactionOperations.transfer(f.contract, f.contract, "1", decimals = 7) },
            "fetchTokenDecimals" to { f -> f.kit.transactionOperations.fetchTokenDecimals(f.contract) },
            "contractCall" to { f -> f.kit.transactionOperations.contractCall(f.contract, "noop") },
            "adminContractCall" to { f -> f.kit.transactionOperations.adminContractCall(f.contract, "noop") },
            "executeAndSubmit" to { f -> f.kit.transactionOperations.executeAndSubmit(f.contract, "noop") },
            "submit" to { f -> f.kit.transactionOperations.submit(stubHostFunction(f.contract), emptyList()) },
            "fundWallet" to { f ->
                val http = HttpClient(MockEngine(MockEngineConfig().apply {
                    dispatcher = Dispatchers.Unconfined
                    addHandler {
                        f.calls.add("friendbot")
                        respond("{}", HttpStatusCode.BadRequest)
                    }
                })) {
                    expectSuccess = true
                    HttpResponseValidator {
                        // Fail after request processing so Ktor cannot mask the SDK's cancellation boundary.
                        handleResponseExceptionWithRequest { _, _ ->
                            f.cancel()
                            throw IllegalStateException("Friendbot response failed")
                        }
                    }
                }
                FriendBot.httpClientOverride = http
                try {
                    f.kit.transactionOperations.fundWallet(f.contract)
                } finally {
                    FriendBot.httpClientOverride = null
                    http.close()
                }
            }
        )
    }

    // ========================================================================
    // Test Fixtures
    // ========================================================================

    private val validContractAddress =
        "CAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD2KM"
    private val validContractAddress2 =
        "CDLZFC3SYJYDZT7K67VZ75HPJVIEUVNIXF47ZG2FB2RMQQVU2HHGCYSC"
    private val validAccountAddress =
        "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ"

    /** [validContractAddress] with its trailing character changed, breaking the CRC16 checksum. */
    private val malformedContractAddress =
        validContractAddress.dropLast(1) + "X"

    /**
     * [FriendBot] is a process-wide singleton shared with the integration test suite, so every
     * fundWallet() test below installs [FriendBot.httpClientOverride] before calling fundWallet()
     * and this teardown clears it again afterward, regardless of whether the test body succeeded
     * or threw.
     */
    @AfterTest
    fun resetFriendBotOverride() {
        FriendBot.httpClientOverride = null
    }

    /**
     * Creates a kit that is NOT connected (no wallet state set).
     *
     * The injected Soroban server fails on any request, so a validation guard that leaks
     * past its check surfaces as a failed RPC rather than silently reaching the network.
     */
    private fun createDisconnectedKit(): OZSmartAccountKit {
        return OZSmartAccountKit.createWithServer(buildConfig(), buildNoRpcMockServer())
    }

    /** Creates a kit with connected state set to the given contractId and a no-RPC server. */
    private suspend fun createConnectedKit(
        contractId: String = validContractAddress2
    ): OZSmartAccountKit {
        val kit = OZSmartAccountKit.createWithServer(buildConfig(), buildNoRpcMockServer())
        kit.setConnectedState("test-credential-id", contractId)
        return kit
    }

    // ========================================================================
    // transfer() - Not Connected Guard
    // ========================================================================

    @Test
    fun transfer_notConnected_throws() = runTest {
        val kit = createDisconnectedKit()
        val txOps = kit.transactionOperations

        val ex = assertFailsWith<WalletException.NotConnected> {
            txOps.transfer(
                tokenContract = validContractAddress,
                recipient = validAccountAddress,
                amount = "10"
            )
        }
        assertNotNull(ex.message)
        assertTrue(ex.message!!.contains("No wallet connected"))
    }

    // ========================================================================
    // transfer() - Invalid Recipient Address
    // ========================================================================

    @Test
    fun transfer_invalidRecipient_garbage_throws() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        val ex = assertFailsWith<ValidationException.InvalidAddress> {
            txOps.transfer(
                tokenContract = validContractAddress,
                recipient = "not-a-stellar-address",
                amount = "10"
            )
        }
        assertNotNull(ex.message)
        assertTrue(ex.message!!.contains("recipient"))
    }

    @Test
    fun transfer_invalidRecipient_emptyString_throws() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        assertFailsWith<ValidationException.InvalidAddress> {
            txOps.transfer(
                tokenContract = validContractAddress,
                recipient = "",
                amount = "10"
            )
        }
    }

    @Test
    fun transfer_invalidRecipient_muxedAddress_throws() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        // M... addresses are not accepted by requireStellarAddress (only G... and C...)
        val muxedAddress =
            "MAQAA5L65LSYH7CQ3VTJ7F3HHLGCL3DSLAR2Y47263D56MNNGHSQSAAAAAAAAAAPZFBVAI"
        assertFailsWith<ValidationException.InvalidAddress> {
            txOps.transfer(
                tokenContract = validContractAddress,
                recipient = muxedAddress,
                amount = "10"
            )
        }
    }

    // ========================================================================
    // transfer() - Self-Transfer
    // ========================================================================

    @Test
    fun transfer_selfTransfer_throws() = runTest {
        // Connect the kit with contractId = validContractAddress2, then try to
        // transfer to that same address.
        val kit = createConnectedKit(contractId = validContractAddress2)
        val txOps = kit.transactionOperations

        val ex = assertFailsWith<ValidationException.InvalidInput> {
            txOps.transfer(
                tokenContract = validContractAddress,
                recipient = validContractAddress2,
                amount = "10"
            )
        }
        assertNotNull(ex.message)
        assertTrue(ex.message!!.contains("Cannot transfer to self"))
    }

    // ========================================================================
    // transfer() - Invalid Amount
    // ========================================================================

    @Test
    fun transfer_zeroAmount_throws() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        // decimals is passed explicitly so the amount conversion runs without the
        // on-chain decimals() fetch (these tests are offline).
        assertFailsWith<ValidationException.InvalidAmount> {
            txOps.transfer(
                tokenContract = validContractAddress,
                recipient = validAccountAddress,
                amount = "0",
                decimals = 7
            )
        }
    }

    @Test
    fun transfer_negativeAmount_throws() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        assertFailsWith<ValidationException.InvalidAmount> {
            txOps.transfer(
                tokenContract = validContractAddress,
                recipient = validAccountAddress,
                amount = "-5",
                decimals = 7
            )
        }
    }

    @Test
    fun transfer_nonNumericAmount_throws() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        assertFailsWith<ValidationException.InvalidAmount> {
            txOps.transfer(
                tokenContract = validContractAddress,
                recipient = validAccountAddress,
                amount = "abc",
                decimals = 7
            )
        }
    }

    @Test
    fun transfer_emptyAmount_throws() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        assertFailsWith<ValidationException.InvalidAmount> {
            txOps.transfer(
                tokenContract = validContractAddress,
                recipient = validAccountAddress,
                amount = "",
                decimals = 7
            )
        }
    }

    @Test
    fun transfer_scientificNotation_throws() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        assertFailsWith<ValidationException.InvalidAmount> {
            txOps.transfer(
                tokenContract = validContractAddress,
                recipient = validAccountAddress,
                amount = "1e5",
                decimals = 7
            )
        }
    }

    @Test
    fun transfer_amountTooSmall_throws() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        // 8 fractional digits exceed the 7-decimal token scale
        assertFailsWith<ValidationException.InvalidAmount> {
            txOps.transfer(
                tokenContract = validContractAddress,
                recipient = validAccountAddress,
                amount = "0.00000001",
                decimals = 7
            )
        }
    }

    // ========================================================================
    // transfer() - Invalid Token Contract
    // ========================================================================

    @Test
    fun transfer_invalidTokenContract_throws() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        // With decimals unset, the token contract is validated by fetchTokenDecimals
        // (before any RPC call), tagged with the "tokenContract" field name.
        val ex = assertFailsWith<ValidationException.InvalidAddress> {
            txOps.transfer(
                tokenContract = "not-a-contract",
                recipient = validAccountAddress,
                amount = "10"
            )
        }
        assertNotNull(ex.message)
        assertTrue(ex.message!!.contains("tokenContract"))
    }

    @Test
    fun transfer_invalidTokenContract_explicitDecimals_throws() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        // With decimals supplied, the decimals fetch is skipped and the token contract
        // is validated inside contractCall as the "target".
        val ex = assertFailsWith<ValidationException.InvalidAddress> {
            txOps.transfer(
                tokenContract = "not-a-contract",
                recipient = validAccountAddress,
                amount = "10",
                decimals = 7
            )
        }
        assertNotNull(ex.message)
        assertTrue(ex.message!!.contains("target"))
    }

    // ========================================================================
    // transfer() - Valid Recipient Types
    //
    // These tests verify that validation passes for both G-addresses and
    // C-addresses. The call then fails at the RPC layer, which the injected
    // no-RPC server rejects. Catching that failure — and nothing from the
    // validation families — confirms validation let the call through.
    // ========================================================================

    @Test
    fun transfer_recipientGAddress_passesValidation() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        // Validation passes; network call fails because we have no real connection.
        // Any exception other than ValidationException or WalletException means
        // validation succeeded.
        try {
            txOps.transfer(
                tokenContract = validContractAddress,
                recipient = validAccountAddress,
                amount = "10"
            )
        } catch (e: ValidationException) {
            throw AssertionError("Validation should pass for G-address recipient", e)
        } catch (e: WalletException) {
            throw AssertionError("Wallet exception unexpected after connected state set", e)
        } catch (_: Exception) {
            // Expected: network/simulation failure
        }
    }

    @Test
    fun transfer_recipientCAddress_passesValidation() = runTest {
        // Use a different contract address than the connected one to avoid self-transfer
        val kit = createConnectedKit(contractId = validContractAddress)
        val txOps = kit.transactionOperations

        try {
            txOps.transfer(
                tokenContract = validContractAddress,
                recipient = validContractAddress2,
                amount = "10"
            )
        } catch (e: ValidationException) {
            throw AssertionError("Validation should pass for C-address recipient", e)
        } catch (e: WalletException) {
            throw AssertionError("Wallet exception unexpected", e)
        } catch (_: Exception) {
            // Expected: network/simulation failure
        }
    }

    // ========================================================================
    // contractCall() - Not Connected Guard
    // ========================================================================

    @Test
    fun contractCall_notConnected_throws() = runTest {
        val kit = createDisconnectedKit()
        val txOps = kit.transactionOperations

        assertFailsWith<WalletException.NotConnected> {
            txOps.contractCall(
                target = validContractAddress,
                targetFn = "transfer"
            )
        }
    }

    // ========================================================================
    // contractCall() - Invalid Target Address
    // ========================================================================

    @Test
    fun contractCall_invalidTarget_garbage_throws() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        val ex = assertFailsWith<ValidationException.InvalidAddress> {
            txOps.contractCall(
                target = "not-a-contract-address",
                targetFn = "my_function"
            )
        }
        assertNotNull(ex.message)
        assertTrue(ex.message!!.contains("target"))
    }

    @Test
    fun contractCall_invalidTarget_gAddress_throws() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        // contractCall requires a C-address (contract), not a G-address (account)
        assertFailsWith<ValidationException.InvalidAddress> {
            txOps.contractCall(
                target = validAccountAddress,
                targetFn = "my_function"
            )
        }
    }

    @Test
    fun contractCall_invalidTarget_emptyString_throws() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        assertFailsWith<ValidationException.InvalidAddress> {
            txOps.contractCall(
                target = "",
                targetFn = "my_function"
            )
        }
    }

    // ========================================================================
    // contractCall() - Empty Function Name
    // ========================================================================

    @Test
    fun contractCall_emptyFunctionName_throws() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        val ex = assertFailsWith<ValidationException.InvalidInput> {
            txOps.contractCall(
                target = validContractAddress,
                targetFn = ""
            )
        }
        assertNotNull(ex.message)
        assertTrue(ex.message!!.contains("Function name cannot be empty"))
    }

    @Test
    fun contractCall_blankFunctionName_throws() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        assertFailsWith<ValidationException.InvalidInput> {
            txOps.contractCall(
                target = validContractAddress,
                targetFn = "   "
            )
        }
    }

    // ========================================================================
    // contractCall() - Valid Inputs Pass Validation
    // ========================================================================

    @Test
    fun contractCall_validInputs_passesValidation() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        try {
            txOps.contractCall(
                target = validContractAddress,
                targetFn = "my_function"
            )
        } catch (e: ValidationException) {
            throw AssertionError("Validation should pass for valid inputs", e)
        } catch (e: WalletException) {
            throw AssertionError("Wallet exception unexpected", e)
        } catch (_: Exception) {
            // Expected: network/simulation failure
        }
    }

    // ========================================================================
    // executeAndSubmit() - Not Connected Guard
    // ========================================================================

    @Test
    fun executeAndSubmit_notConnected_throws() = runTest {
        val kit = createDisconnectedKit()
        val txOps = kit.transactionOperations

        assertFailsWith<WalletException.NotConnected> {
            txOps.executeAndSubmit(
                target = validContractAddress,
                targetFn = "execute"
            )
        }
    }

    // ========================================================================
    // executeAndSubmit() - Invalid Target Address
    // ========================================================================

    @Test
    fun executeAndSubmit_invalidTarget_garbage_throws() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        val ex = assertFailsWith<ValidationException.InvalidAddress> {
            txOps.executeAndSubmit(
                target = "bad-address",
                targetFn = "do_something"
            )
        }
        assertNotNull(ex.message)
        assertTrue(ex.message!!.contains("target"))
    }

    @Test
    fun executeAndSubmit_invalidTarget_gAddress_throws() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        // executeAndSubmit requires a C-address (contract), not G-address
        assertFailsWith<ValidationException.InvalidAddress> {
            txOps.executeAndSubmit(
                target = validAccountAddress,
                targetFn = "do_something"
            )
        }
    }

    @Test
    fun executeAndSubmit_invalidTarget_emptyString_throws() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        assertFailsWith<ValidationException.InvalidAddress> {
            txOps.executeAndSubmit(
                target = "",
                targetFn = "do_something"
            )
        }
    }

    // ========================================================================
    // executeAndSubmit() - Empty Function Name
    //
    // A blank target function is rejected before the invocation is built, the
    // same guard contractCall() applies, so the error names the input rather
    // than surfacing from contract execution.
    // ========================================================================

    @Test
    fun executeAndSubmit_emptyFunctionName_throwsValidationException() = runTest {
        val kit = createConnectedKit()
        val txOps = kit.transactionOperations

        assertFailsWith<ValidationException.InvalidInput> {
            txOps.executeAndSubmit(
                target = validContractAddress,
                targetFn = ""
            )
        }
    }

    // ========================================================================
    // contractCall() and executeAndSubmit() - Function Name Byte Limit
    // ========================================================================

    /**
     * Calls [call] with a 33-byte ASCII name and an 11-character name of 33 UTF-8 bytes, which
     * must be refused, and with a 32-byte name, which must reach the sentinel simulation.
     */
    private suspend fun assertFunctionNameByteLimit(call: suspend (OZSmartAccountKit, String) -> Unit) {
        for (tooLong in listOf("f".repeat(33), "€".repeat(11))) {
            val ex = assertFailsWith<ValidationException.InvalidInput> { call(createKitReachingSimulation(), tooLong) }
            assertTrue(ex.message.contains("Function name cannot exceed 32 bytes, got: 33"), ex.message)
        }
        val ex = assertFailsWith<TransactionException.SimulationFailed> {
            call(createKitReachingSimulation(), "f".repeat(32))
        }
        assertTrue(ex.message.contains(SIMULATION_REACHED_SENTINEL), ex.message)
    }

    private suspend fun createKitReachingSimulation(): OZSmartAccountKit {
        val kit = OZSmartAccountKit.createWithServer(
            buildConfig().copy(deployerKeypair = KeyPair.random()),
            buildSimulationErrorMockServer()
        )
        kit.setConnectedState("test-credential-id", validContractAddress2)
        return kit
    }

    @Test
    fun contractCall_functionNameOver32Bytes_throwsInvalidInput() = runTest {
        assertFunctionNameByteLimit { kit, targetFn ->
            kit.transactionOperations.contractCall(target = validContractAddress, targetFn = targetFn)
        }
    }

    @Test
    fun executeAndSubmit_functionNameOver32Bytes_throwsInvalidInput() = runTest {
        assertFunctionNameByteLimit { kit, targetFn ->
            kit.transactionOperations.executeAndSubmit(target = validContractAddress, targetFn = targetFn)
        }
    }

    // ========================================================================
    // TransactionResult - Construction and Defaults
    // ========================================================================

    @Test
    fun transactionResult_allFields() {
        val result = TransactionResult(
            success = true,
            hash = "abc123",
            ledger = 42u,
            error = null
        )
        assertTrue(result.success)
        assertEquals("abc123", result.hash)
        assertEquals(42u, result.ledger)
        assertNull(result.error)
    }

    @Test
    fun transactionResult_defaults() {
        val result = TransactionResult(success = false)
        assertFalse(result.success)
        assertNull(result.hash)
        assertNull(result.ledger)
        assertNull(result.error)
    }

    @Test
    fun transactionResult_failureWithError() {
        val result = TransactionResult(
            success = false,
            hash = "def456",
            ledger = null,
            error = "Simulation failed"
        )
        assertFalse(result.success)
        assertEquals("def456", result.hash)
        assertNull(result.ledger)
        assertEquals("Simulation failed", result.error)
    }

    @Test
    fun transactionResult_successWithLedger() {
        val result = TransactionResult(
            success = true,
            hash = "txhash",
            ledger = 1000u
        )
        assertTrue(result.success)
        assertEquals(1000u, result.ledger)
        assertNull(result.error)
    }

    // ========================================================================
    // TransactionResult - Equality (data class)
    // ========================================================================

    @Test
    fun transactionResult_equalInstances() {
        val a = TransactionResult(success = true, hash = "h1", ledger = 10u, error = null)
        val b = TransactionResult(success = true, hash = "h1", ledger = 10u, error = null)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun transactionResult_unequalInstances() {
        val a = TransactionResult(success = true, hash = "h1", ledger = 10u)
        val b = TransactionResult(success = false, hash = "h1", ledger = 10u)
        assertNotEquals(a, b)
    }

    @Test
    fun transactionResult_copy() {
        val original = TransactionResult(success = true, hash = "orig")
        val modified = original.copy(success = false, error = "failed")
        assertTrue(original.success)
        assertFalse(modified.success)
        assertEquals("orig", modified.hash)
        assertEquals("failed", modified.error)
    }

    // ========================================================================
    // SubmissionMethod Enum
    // ========================================================================

    @Test
    fun submissionMethod_values() {
        val values = SubmissionMethod.entries
        assertEquals(2, values.size)
        assertTrue(values.contains(SubmissionMethod.RELAYER))
        assertTrue(values.contains(SubmissionMethod.RPC))
    }

    @Test
    fun submissionMethod_valueOf() {
        assertEquals(SubmissionMethod.RELAYER, SubmissionMethod.valueOf("RELAYER"))
        assertEquals(SubmissionMethod.RPC, SubmissionMethod.valueOf("RPC"))
    }

    @Test
    fun submissionMethod_invalidValue_throws() {
        assertFailsWith<IllegalArgumentException> {
            SubmissionMethod.valueOf("INVALID")
        }
    }

    // ========================================================================
    // ResolveContextRuleIds Typealias
    // ========================================================================

    @Test
    fun resolveContextRuleIds_lambdaUsable() = runTest {
        // Verify the typealias can be used as a suspend lambda
        val resolver: ResolveContextRuleIds = { _, index ->
            listOf(index.toUInt())
        }
        val result = resolver(createMinimalAuthEntry(), 3)
        assertEquals(listOf(3u), result)
    }

    @Test
    fun resolveContextRuleIds_emptyList() = runTest {
        val resolver: ResolveContextRuleIds = { _, _ -> emptyList() }
        val result = resolver(createMinimalAuthEntry(), 0)
        assertTrue(result.isEmpty())
    }

    @Test
    fun resolveContextRuleIds_multipleIds() = runTest {
        val resolver: ResolveContextRuleIds = { _, _ -> listOf(1u, 2u, 5u) }
        val result = resolver(createMinimalAuthEntry(), 0)
        assertEquals(listOf(1u, 2u, 5u), result)
    }

    // ========================================================================
    // transfer() - Validation Order
    //
    // Verifies that requireConnected() is checked before recipient validation
    // and before amount conversion.
    // ========================================================================

    @Test
    fun transfer_notConnected_beforeRecipientValidation() = runTest {
        val kit = createDisconnectedKit()
        val txOps = kit.transactionOperations

        // Even with an invalid recipient, the not-connected guard should fire first
        assertFailsWith<WalletException.NotConnected> {
            txOps.transfer(
                tokenContract = validContractAddress,
                recipient = "invalid",
                amount = "10"
            )
        }
    }

    @Test
    fun transfer_notConnected_beforeAmountValidation() = runTest {
        val kit = createDisconnectedKit()
        val txOps = kit.transactionOperations

        // Even with an invalid amount, the not-connected guard should fire first
        assertFailsWith<WalletException.NotConnected> {
            txOps.transfer(
                tokenContract = validContractAddress,
                recipient = validAccountAddress,
                amount = "not-a-number"
            )
        }
    }

    // ========================================================================
    // contractCall() - Validation Order
    // ========================================================================

    @Test
    fun contractCall_notConnected_beforeTargetValidation() = runTest {
        val kit = createDisconnectedKit()
        val txOps = kit.transactionOperations

        assertFailsWith<WalletException.NotConnected> {
            txOps.contractCall(
                target = "invalid-target",
                targetFn = "fn"
            )
        }
    }

    // ========================================================================
    // executeAndSubmit() - Validation Order
    // ========================================================================

    @Test
    fun executeAndSubmit_notConnected_beforeTargetValidation() = runTest {
        val kit = createDisconnectedKit()
        val txOps = kit.transactionOperations

        assertFailsWith<WalletException.NotConnected> {
            txOps.executeAndSubmit(
                target = "invalid-target",
                targetFn = "fn"
            )
        }
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    /**
     * Creates a minimal SorobanAuthorizationEntryXdr for lambda signature testing.
     * Uses Void (source_account) credentials and a minimal invocation tree.
     */
    private fun createMinimalAuthEntry(): SorobanAuthorizationEntryXdr {
        return SorobanAuthorizationEntryXdr(
            credentials = SorobanCredentialsXdr.Void,
            rootInvocation = SorobanAuthorizedInvocationXdr(
                function = SorobanAuthorizedFunctionXdr.CreateContractHostFn(
                    CreateContractArgsXdr(
                        contractIdPreimage = ContractIDPreimageXdr.FromAddress(
                            ContractIDPreimageFromAddressXdr(
                                address = Address(validContractAddress).toSCAddress(),
                                salt = Uint256Xdr(ByteArray(32))
                            )
                        ),
                        executable = ContractExecutableXdr.Void
                    )
                ),
                subInvocations = emptyList()
            )
        )
    }

    // ========================================================================
    // Signing and Submission Fixtures
    //
    // The tests below drive the full submit() lifecycle against a scripted
    // Soroban RPC mock: simulate, auth-entry signing via WebAuthn, re-simulate,
    // submit and poll. No test touches the network.
    // ========================================================================

    /** Raw credential ID bytes of the connected passkey. */
    private val credentialIdBytes = ByteArray(16) { it.toByte() }

    /** Base64URL form of [credentialIdBytes]; the value held as the kit's connected credential. */
    private val credentialId = Util.base64urlEncode(credentialIdBytes)

    /** Uncompressed secp256r1 public key stored alongside the credential. */
    private val storedPublicKey = ByteArray(SmartAccountConstants.SECP256R1_PUBLIC_KEY_SIZE) { i ->
        if (i == 0) 0x04.toByte() else ((i * 3) % 256).toByte()
    }

    /**
     * DER-encoded secp256r1 signature whose r and s are both below the curve half-order,
     * so `SmartAccountUtils.normalizeSignature` accepts it and yields 64 compact bytes.
     */
    private val validDerSignature = hexToBytes(
        "302502200102030405060708091011121314151617181920212223242526272829303132" +
            "020105"
    )

    /** Ledger sequence reported by [latestLedgerResponseJson] and [walletInstanceResponse]. */
    private val latestLedgerSequence = 1000

    /**
     * The answer to the code read a signing operation makes for the connected wallet
     * [validContractAddress2]: its instance entry, reported at [latestLedgerSequence]. The default
     * executable is the build of the test configs, which signs the legacy digest.
     */
    private fun walletInstanceResponse(
        executable: ContractExecutableXdr = DEFAULT_TEST_ACCOUNT_EXECUTABLE
    ): String =
        contractInstanceEntriesResponseJson(validContractAddress2, executable, latestLedgerSequence.toLong())

    /** The signature payload of [entry] at [expirationLedger] on testnet. */
    private suspend fun signaturePayload(entry: SorobanAuthorizationEntryXdr): ByteArray =
        SmartAccountAuth.buildAuthPayloadHash(entry, expirationLedger, Network.TESTNET.networkPassphrase)

    private val defaultTestWasmHash = "1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a"

    private val v08WasmHash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1"

    /** The executable of the stellar-accounts 0.8.0 build, which signs the preimage digest. */
    private val v08Executable = ContractExecutableXdr.WasmHash(
        HashXdr(hexToBytes(v08WasmHash))
    )

    /**
     * Signature expiration ledger applied by submit(): the latest ledger plus the
     * configured `signatureExpirationLedgers` (720 by default).
     */
    private val expirationLedger = (latestLedgerSequence + Util.LEDGERS_PER_HOUR).toUInt()

    private fun hexToBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { i ->
        hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }

    private fun buildMockHttpClient(engine: MockEngine): HttpClient = HttpClient(engine) {
        install(ContentNegotiation) {
            json(Json {
                ignoreUnknownKeys = true
                isLenient = true
                encodeDefaults = false
            })
        }
    }

    /**
     * Creates a [SorobanServer] that answers requests with [responses] in order.
     *
     * Requests past the end of [responses] are answered with [trailingResponse] when supplied
     * (used for the repeated getTransaction polling calls) and otherwise fail the test, so an
     * unexpected extra round-trip is never silently absorbed.
     *
     * [onRequest] receives the request body of each call, keyed by its index.
     */
    private fun buildScriptedMockServer(
        responses: List<String>,
        trailingResponse: String? = null,
        onRequest: ((index: Int, body: String) -> Unit)? = null
    ): SorobanServer {
        var requestIndex = 0
        val mockEngine = MockEngine { request ->
            val index = requestIndex++
            onRequest?.invoke(index, request.body.toByteArray().decodeToString())
            val body = responses.getOrNull(index)
                ?: trailingResponse
                ?: error("Unexpected RPC request at index $index")
            respond(
                content = ByteReadChannel(body),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        return SorobanServer(
            "https://soroban-testnet.stellar.org",
            buildMockHttpClient(mockEngine)
        )
    }

    private fun buildSigningConfig(
        deployer: KeyPair,
        webauthnProvider: WebAuthnProvider?,
        storage: StorageAdapter,
        useUpgradedAuth: Boolean = true,
        acceptedWasmHashes: List<String>? = null,
        deployerSigner: OZDeployerSigner? = null
    ): OZSmartAccountConfig = OZSmartAccountConfig(
        rpcUrl = "https://soroban-testnet.stellar.org",
        networkPassphrase = Network.TESTNET.networkPassphrase,
        accountWasmHash = defaultTestWasmHash,
        webauthnVerifierAddress = validContractAddress,
        deployerKeypair = deployer.takeIf { deployerSigner == null },
        webauthnProvider = webauthnProvider,
        storage = storage,
        useUpgradedAuth = useUpgradedAuth,
        acceptedWasmHashes = acceptedWasmHashes,
        deployerSigner = deployerSigner
    )

    /**
     * Builds a kit connected to [contractId] whose RPC is scripted by [responses].
     *
     * When [withStoredCredential] is true the connected credential is present in storage with
     * `internal` transports, so the signing loop takes the storage-hit branch; otherwise the
     * loop falls through to the on-chain context-rule lookup.
     *
     * Passing [relayerClient] makes the kit prefer relayer submission, which is the routing the
     * kit auto-detects whenever a relayer is configured.
     */
    private suspend fun createSigningKit(
        deployer: KeyPair,
        responses: List<String>,
        trailingResponse: String? = null,
        webauthnProvider: WebAuthnProvider? = null,
        withStoredCredential: Boolean = false,
        connectedCredentialId: String? = credentialId,
        contractId: String = validContractAddress2,
        relayerClient: OZRelayerClient? = null,
        useUpgradedAuth: Boolean = true,
        acceptedWasmHashes: List<String>? = null,
        onRequest: ((index: Int, body: String) -> Unit)? = null,
        deployerSigner: OZDeployerSigner? = null
    ): OZSmartAccountKit {
        val storage = InMemoryStorageAdapter()
        if (withStoredCredential && connectedCredentialId != null) {
            // Approved, as adding a passkey requires.
            storage.save(
                StoredCredential(
                    credentialId = connectedCredentialId,
                    publicKey = storedPublicKey,
                    contractId = contractId,
                    transports = listOf("internal"),
                    deploymentStatus = CredentialDeploymentStatus.DEPLOYED,
                    birthWasmHash = defaultTestWasmHash
                )
            )
        }
        val kit = OZSmartAccountKit.createWithServer(
            config = buildSigningConfig(deployer, webauthnProvider, storage, useUpgradedAuth, acceptedWasmHashes, deployerSigner),
            sorobanServer = buildScriptedMockServer(responses, trailingResponse, onRequest),
            relayerClient = relayerClient
        )
        kit.setConnectedState(connectedCredentialId, contractId)
        return kit
    }

    private fun relayerErrorJson(error: String, code: String): String =
        """{"success":false,"error":"$error","code":"$code"}"""

    /** Reads the `public_key` and `signature` fields out of an Ed25519 auth-entry signature vector. */
    private fun ed25519SignatureFields(signature: SCValXdr): Pair<ByteArray, ByteArray> {
        val entries = Scv.fromVec(signature)
        assertEquals(1, entries.size, "An Ed25519 auth signature carries exactly one signer map")
        val fields = Scv.fromMap(entries.single())
            .map { (key, value) -> Scv.fromSymbol(key) to value }
            .toMap()
        return Scv.fromBytes(fields.getValue("public_key")) to Scv.fromBytes(fields.getValue("signature"))
    }

    private fun passkeyProvider(
        signature: ByteArray = validDerSignature
    ): MockWebAuthnProvider = MockWebAuthnProvider().apply {
        authenticationResult = WebAuthnAuthenticationResult(
            credentialId = credentialIdBytes,
            authenticatorData = ByteArray(37) { it.toByte() },
            clientDataJSON = """{"type":"webauthn.get","challenge":"test"}""".encodeToByteArray(),
            signature = signature
        )
    }

    // ---------------------------------------------------------------------
    // Scripted RPC payloads
    // ---------------------------------------------------------------------

    private fun simulateAuthResponseJson(
        authEntriesBase64: List<String>,
        sorobanDataBase64: String,
        minResourceFee: Long = 100L
    ): String {
        val entries = authEntriesBase64.joinToString(",") { "\"$it\"" }
        return """
        {
          "jsonrpc": "2.0",
          "id": "test-id",
          "result": {
            "transactionData": "$sorobanDataBase64",
            "minResourceFee": $minResourceFee,
            "results": [ { "auth": [$entries], "xdr": null } ],
            "latestLedger": 100
          }
        }
        """.trimIndent()
    }

    private fun simulateValueResponseJson(
        valueXdrBase64: String,
        sorobanDataBase64: String
    ): String = """
    {
      "jsonrpc": "2.0",
      "id": "test-id",
      "result": {
        "transactionData": "$sorobanDataBase64",
        "minResourceFee": 100,
        "results": [ { "auth": [], "xdr": "$valueXdrBase64" } ],
        "latestLedger": 100
      }
    }
    """.trimIndent()

    /** A simulation response carrying no `results` member at all. */
    private fun simulateWithoutResultsJson(sorobanDataBase64: String): String = """
    {
      "jsonrpc": "2.0",
      "id": "test-id",
      "result": {
        "transactionData": "$sorobanDataBase64",
        "minResourceFee": 100,
        "latestLedger": 100
      }
    }
    """.trimIndent()

    /** A simulation response whose `results` array is empty. */
    private fun simulateEmptyResultsJson(sorobanDataBase64: String): String = """
    {
      "jsonrpc": "2.0",
      "id": "test-id",
      "result": {
        "transactionData": "$sorobanDataBase64",
        "minResourceFee": 100,
        "results": [],
        "latestLedger": 100
      }
    }
    """.trimIndent()

    /** A simulation result that omits both `auth` and `xdr`. */
    private fun simulateResultWithoutAuthJson(sorobanDataBase64: String): String = """
    {
      "jsonrpc": "2.0",
      "id": "test-id",
      "result": {
        "transactionData": "$sorobanDataBase64",
        "minResourceFee": 100,
        "results": [ {} ],
        "latestLedger": 100
      }
    }
    """.trimIndent()

    private fun sendTransactionResponseJson(
        status: String,
        hash: String? = null,
        errorResultXdr: String? = null
    ): String {
        val hashField = hash?.let { ",\n    \"hash\": \"$it\"" } ?: ""
        val errorField = errorResultXdr?.let { ",\n    \"errorResultXdr\": \"$it\"" } ?: ""
        return """
        {
          "jsonrpc": "2.0",
          "id": "test-id",
          "result": {
            "status": "$status",
            "latestLedger": 1001,
            "latestLedgerCloseTime": 1700000000$hashField$errorField
          }
        }
        """.trimIndent()
    }

    private fun getTransactionResponseJson(
        status: String,
        ledger: Long? = null,
        resultXdr: String? = null
    ): String {
        val ledgerField = ledger?.let { ",\n    \"ledger\": $it" } ?: ""
        val resultField = resultXdr?.let { ",\n    \"resultXdr\": \"$it\"" } ?: ""
        return """
        {
          "jsonrpc": "2.0",
          "id": "test-id",
          "result": {
            "status": "$status",
            "latestLedger": 1002,
            "latestLedgerCloseTime": 1700000010,
            "oldestLedger": 900,
            "oldestLedgerCloseTime": 1699990000$ledgerField$resultField
          }
        }
        """.trimIndent()
    }

    // ---------------------------------------------------------------------
    // Context rule ScVal fixtures
    // ---------------------------------------------------------------------

    private fun externalSignerScVal(verifierAddress: String, keyData: ByteArray): SCValXdr =
        Scv.toVec(
            listOf(
                Scv.toSymbol("External"),
                Scv.toAddress(Address(verifierAddress).toSCAddress()),
                Scv.toBytes(keyData)
            )
        )

    /** A complete on-chain context rule with a `Default` context type, matching every invocation. */
    private fun defaultContextRuleScVal(
        id: UInt,
        signers: List<SCValXdr> = emptyList(),
        contextType: SCValXdr = Scv.toVec(listOf(Scv.toSymbol("Default"))),
        validUntil: UInt? = null,
        signerIds: List<UInt> = emptyList(),
        policies: List<String> = emptyList(),
        policyIds: List<UInt> = emptyList()
    ): SCValXdr {
        val fields = listOf(
            "context_type" to contextType,
            "id" to Scv.toUint32(id),
            "name" to Scv.toString("Default rule"),
            "policies" to Scv.toVec(policies.map { Scv.toAddress(Address(it).toSCAddress()) }),
            "policy_ids" to Scv.toVec(policyIds.map { Scv.toUint32(it) }),
            "signer_ids" to Scv.toVec(signerIds.map { Scv.toUint32(it) }),
            "signers" to Scv.toVec(signers),
            "valid_until" to (validUntil?.let { Scv.toUint32(it) } ?: Scv.toVoid())
        )
        return SCValXdr.Map(
            SCMapXdr(fields.map { (key, value) -> SCMapEntryXdr(key = Scv.toSymbol(key), `val` = value) })
        )
    }

    /** Auth entry with source_account (Void) credentials, which submit() passes through unsigned. */
    private fun sourceAccountAuthEntry(): SorobanAuthorizationEntryXdr =
        SorobanAuthorizationEntryXdr(
            credentials = SorobanCredentialsXdr.Void,
            rootInvocation = SorobanAuthorizedInvocationXdr(
                function = SorobanAuthorizedFunctionXdr.ContractFn(
                    InvokeContractArgsXdr(
                        contractAddress = Address(validContractAddress).toSCAddress(),
                        functionName = SCSymbolXdr("noop"),
                        args = emptyList()
                    )
                ),
                subInvocations = emptyList()
            )
        )

    private fun submittedHostFunction(sendBody: String): HostFunctionXdr =
        submittedInvokeOperation(sendBody).hostFunction

    /** The authorization entries carried by the operation of a submitted `sendTransaction` body. */
    private fun submittedAuthEntries(sendBody: String): List<SorobanAuthorizationEntryXdr> =
        submittedInvokeOperation(sendBody).auth

    private fun submittedInvokeOperation(sendBody: String): InvokeHostFunctionOperation =
        submittedTransaction(sendBody).operations
            .first { it is InvokeHostFunctionOperation } as InvokeHostFunctionOperation

    /** The transaction of a submitted `sendTransaction` body. */
    private fun submittedTransaction(sendBody: String): Transaction {
        val root = Json.parseToJsonElement(sendBody).jsonObject
        val envelope = root["params"]!!.jsonObject["transaction"]!!.jsonPrimitive.content
        return Transaction.fromEnvelopeXdr(envelope, Network.TESTNET)
    }

    /** The JSON-RPC method name of a request body, for asserting which round-trips a flow made. */
    private fun rpcMethodOf(body: String): String =
        Json.parseToJsonElement(body).jsonObject["method"]?.jsonPrimitive?.content ?: ""

    /**
     * The `useUpgradedAuth` values carried by the `simulateTransaction` requests in [bodies],
     * in call order. A simulate request without the key reports null, which fails the
     * assertions below rather than being read as either arm.
     */
    private fun simulateUpgradedAuthFlags(bodies: List<String>): List<Boolean?> =
        bodies.filter { rpcMethodOf(it) == "simulateTransaction" }
            .map { body ->
                Json.parseToJsonElement(body).jsonObject["params"]
                    ?.jsonObject?.get("useUpgradedAuth")?.jsonPrimitive?.content?.toBooleanStrictOrNull()
            }

    // ========================================================================
    // submit() - Passkey Signing of a Matching Auth Entry
    // ========================================================================

    @Test
    fun contractCall_authEntryMatchesConnectedContract_signsWithPasskeyAndSubmits() = runTest {
        val deployer = KeyPair.random()
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val authEntry = buildAuthEntry(validContractAddress2)
        val simulateAuth = simulateAuthResponseJson(listOf(authEntry.toXdrBase64()), sorobanData)
        val countZero = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64(), sorobanData)
        val txHash = "a1b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val provider = passkeyProvider()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateAuth,
                walletInstanceResponse(),
                countZero,
                accountJson,
                simulateAuth,
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            webauthnProvider = provider,
            withStoredCredential = true
        )

        val observed = mutableListOf<SmartAccountEvent>()
        kit.events.addListener { observed.add(it) }

        val result = kit.transactionOperations.contractCall(
            target = validContractAddress,
            targetFn = "increment",
            resolveContextRuleIds = { _, _ -> listOf(0u) }
        )

        assertTrue(result.success, "Submission must succeed; error=${result.error}")
        assertEquals(txHash, result.hash)
        assertEquals(1001u, result.ledger)
        assertNull(result.error)

        assertEquals(1, provider.authenticateCallCount, "The matching entry must be signed exactly once")

        // The WebAuthn challenge is the auth digest binding the resolved rule IDs to the
        // payload hash built from the entry, the network and the expiration ledger.
        val expectedDigest = SmartAccountAuth.buildAuthDigest(
            SmartAccountAuth.buildAuthPayloadHash(
                entry = authEntry,
                expirationLedger = expirationLedger,
                networkPassphrase = Network.TESTNET.networkPassphrase
            ),
            listOf(0u)
        )
        assertContentEquals(expectedDigest, provider.lastAuthenticateChallenge)

        val allowCredentials = assertNotNull(provider.lastAuthenticateAllowCredentials)
        assertEquals(1, allowCredentials.size)
        assertContentEquals(credentialIdBytes, allowCredentials[0].id)
        assertEquals(
            listOf("internal"),
            allowCredentials[0].transports,
            "Transport hints must come from the stored credential"
        )

        val signedEvent = observed.filterIsInstance<SmartAccountEvent.TransactionSigned>().single()
        assertEquals(validContractAddress2, signedEvent.contractId)
        assertEquals(credentialId, signedEvent.credentialId)

        val submittedEvent = observed.filterIsInstance<SmartAccountEvent.TransactionSubmitted>().single()
        assertEquals(txHash, submittedEvent.hash)
        assertTrue(submittedEvent.success)
    }

    @Test
    fun contractCall_v08Wallet_challengeIsThePreimageDigest() = runTest {
        val deployer = KeyPair.random()
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val authEntry = buildAuthEntry(validContractAddress2)
        val simulateAuth = simulateAuthResponseJson(listOf(authEntry.toXdrBase64()), sorobanData)
        val countZero = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64(), sorobanData)
        val txHash = "a2b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val provider = passkeyProvider()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateAuth,
                walletInstanceResponse(v08Executable),
                countZero,
                accountJson,
                simulateAuth,
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            webauthnProvider = provider,
            withStoredCredential = true,
            acceptedWasmHashes = listOf(defaultTestWasmHash, v08WasmHash)
        )

        val result = kit.transactionOperations.contractCall(
            target = validContractAddress,
            targetFn = "increment",
            resolveContextRuleIds = { _, _ -> listOf(0u) }
        )

        assertTrue(result.success, "Submission must succeed; error=${result.error}")
        assertEquals(1, provider.authenticateCallCount)
        val payload = signaturePayload(authEntry)
        assertContentEquals(
            IndependentAuthDigest.preimageDigest(validContractAddress2, payload, listOf(0u)),
            provider.lastAuthenticateChallenge
        )
        assertFalse(
            IndependentAuthDigest.legacyDigest(payload, listOf(0u)).contentEquals(provider.lastAuthenticateChallenge!!),
            "A 0.8.0 wallet must not be asked to sign the legacy digest"
        )
    }

    @Test
    fun contractCall_mappedButUnlistedBuild_throwsCodeNotAcceptedBeforeAnyPasskey() = runTest {
        val deployer = KeyPair.random()
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val authEntry = buildAuthEntry(validContractAddress2)
        val simulateAuth = simulateAuthResponseJson(listOf(authEntry.toXdrBase64()), sorobanData)

        val provider = passkeyProvider()
        val storage = InMemoryStorageAdapter()
        val kit = OZSmartAccountKit.createWithServer(
            config = buildSigningConfig(deployer, provider, storage),
            sorobanServer = buildScriptedMockServer(
                responses = listOf(
                    simulateAuth,
                    walletInstanceResponse(v08Executable)
                )
            )
        )
        kit.setConnectedState(credentialId = credentialId, contractId = validContractAddress2)
        storage.save(
            StoredCredential(
                credentialId = credentialId,
                publicKey = storedPublicKey,
                contractId = validContractAddress2,
                transports = listOf("internal")
            )
        )

        val ex = assertFailsWith<WalletException.CodeNotAccepted> {
            kit.transactionOperations.contractCall(
                target = validContractAddress,
                targetFn = "increment",
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
        assertEquals(SmartAccountErrorCode.WALLET_CODE_NOT_ACCEPTED, ex.code)
        assertEquals(validContractAddress2, ex.contractId)
        assertEquals(v08WasmHash, ex.actualWasmHash)
        assertEquals(listOf(defaultTestWasmHash), ex.acceptedWasmHashes)
        assertEquals(0, provider.authenticateCallCount)
    }

    /**
     * One submitting method of the forwarding test: its name, the rule its lookup reads, whether it
     * reads that rule again after the confirmation, and the call.
     */
    private class ForwardingCase(
        val name: String,
        val lookupRule: SCValXdr? = null,
        val readsRuleAfterConfirmation: Boolean = false,
        val call: suspend (OZSmartAccountKit, ResolveContextRuleIds) -> TransactionResult
    )

    /**
     * Runs [case] on a kit whose scripted wallet lists zero context rules, so only the callback
     * can supply rule IDs, and asserts that the passkey challenge binds the IDs of the callback.
     */
    private suspend fun assertChallengeBindsCallbackRuleIds(case: ForwardingCase) {
        val deployer = KeyPair.random()
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val authEntry = buildAuthEntry(validContractAddress2)
        val simulateAuth = simulateAuthResponseJson(listOf(authEntry.toXdrBase64()), sorobanData)
        val countZero = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64(), sorobanData)
        val txHash = "a2b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val responses = buildList {
            if (case.lookupRule != null) {
                add(simulateValueResponseJson(case.lookupRule.toXdrBase64(), sorobanData))
            }
            add(simulateAuth)
            add(walletInstanceResponse(v08Executable))
            add(countZero)
            add(accountJson)
            add(simulateAuth)
            add(sendTransactionResponseJson("PENDING", hash = txHash))
            if (case.readsRuleAfterConfirmation) add(getTransactionResponseJson("SUCCESS", ledger = 1001L))
        }
        val trailing = if (case.readsRuleAfterConfirmation) {
            simulateValueResponseJson(assertNotNull(case.lookupRule).toXdrBase64(), sorobanData)
        } else {
            getTransactionResponseJson("SUCCESS", ledger = 1001L)
        }

        val provider = passkeyProvider()
        // addNewPasskeySigner registers a passkey before it submits.
        provider.registrationResult = WebAuthnRegistrationResult(
            credentialId = MockWebAuthnProvider.testCredentialId(seed = 9),
            publicKey = MockWebAuthnProvider.testPublicKey(seed = 9),
            attestationObject = MockWebAuthnProvider.testAttestationObject(seed = 9),
            transports = listOf("internal"),
            deviceType = "multiDevice",
            backedUp = true
        )
        val kit = createSigningKit(
            deployer = deployer,
            responses = responses,
            trailingResponse = trailing,
            webauthnProvider = provider,
            withStoredCredential = true,
            acceptedWasmHashes = listOf(defaultTestWasmHash, v08WasmHash)
        )

        val result = case.call(kit) { _, _ -> listOf(42u) }

        assertTrue(result.success, "${case.name}: Submission must succeed; error=${result.error}")
        assertContentEquals(
            IndependentAuthDigest.preimageDigest(validContractAddress2, signaturePayload(authEntry), listOf(42u)),
            provider.lastAuthenticateChallenge,
            "${case.name}: Challenge must bind the rule IDs of the callback"
        )
    }

    @Test
    fun submittingMethods_withResolver_challengeBindsTheCallbackRuleIds() = runTest {
        val delegated = DelegatedSigner(validAccountAddress)
        val lookupRule = defaultContextRuleScVal(
            id = 0u,
            signers = listOf(delegated.toScVal()),
            signerIds = listOf(7u),
            policies = listOf(validContractAddress),
            policyIds = listOf(9u)
        )
        val cases = listOf(
            ForwardingCase("transfer") { kit, r ->
                kit.transactionOperations.transfer(
                    tokenContract = validContractAddress,
                    recipient = validAccountAddress,
                    amount = "10.5",
                    decimals = 7,
                    resolveContextRuleIds = r
                )
            },
            ForwardingCase("addNewPasskeySigner", lookupRule, readsRuleAfterConfirmation = true) { kit, r ->
                kit.signerManager.addNewPasskeySigner(
                    contextRuleId = 0u,
                    userName = "user",
                    resolveContextRuleIds = r
                ).transactionResult
            },
            ForwardingCase("addPasskey") { kit, r ->
                kit.signerManager.addPasskey(
                    contextRuleId = 0u,
                    publicKey = storedPublicKey,
                    credentialId = credentialIdBytes,
                    resolveContextRuleIds = r
                )
            },
            ForwardingCase("addDelegated") { kit, r ->
                kit.signerManager.addDelegated(
                    contextRuleId = 0u,
                    address = validAccountAddress,
                    resolveContextRuleIds = r
                )
            },
            ForwardingCase("addEd25519") { kit, r ->
                kit.signerManager.addEd25519(
                    contextRuleId = 0u,
                    verifierAddress = validContractAddress,
                    publicKey = ByteArray(32) { 1 },
                    resolveContextRuleIds = r
                )
            },
            ForwardingCase("removeSigner(signerId)") { kit, r ->
                kit.signerManager.removeSigner(
                    contextRuleId = 0u,
                    signerId = 1u,
                    resolveContextRuleIds = r
                )
            },
            ForwardingCase("removeSigner(signer)", lookupRule) { kit, r ->
                kit.signerManager.removeSigner(
                    contextRuleId = 0u,
                    signer = delegated,
                    resolveContextRuleIds = r
                )
            },
            ForwardingCase("addSimpleThreshold") { kit, r ->
                kit.policyManager.addSimpleThreshold(
                    contextRuleId = 0u,
                    policyAddress = validContractAddress,
                    threshold = 1u,
                    resolveContextRuleIds = r
                )
            },
            ForwardingCase("addWeightedThreshold") { kit, r ->
                kit.policyManager.addWeightedThreshold(
                    contextRuleId = 0u,
                    policyAddress = validContractAddress,
                    signerWeights = mapOf<SmartAccountSigner, UInt>(delegated to 1u),
                    threshold = 1u,
                    resolveContextRuleIds = r
                )
            },
            ForwardingCase("addSpendingLimit") { kit, r ->
                kit.policyManager.addSpendingLimit(
                    contextRuleId = 0u,
                    policyAddress = validContractAddress,
                    spendingLimit = "10",
                    periodLedgers = 100u,
                    resolveContextRuleIds = r
                )
            },
            ForwardingCase("removePolicy(policyId)") { kit, r ->
                kit.policyManager.removePolicy(
                    contextRuleId = 0u,
                    policyId = 1u,
                    resolveContextRuleIds = r
                )
            },
            ForwardingCase("removePolicy(policyAddress)", lookupRule) { kit, r ->
                kit.policyManager.removePolicy(
                    contextRuleId = 0u,
                    policyAddress = validContractAddress,
                    resolveContextRuleIds = r
                )
            },
            ForwardingCase("addPolicy(SCValXdr)") { kit, r ->
                kit.policyManager.addPolicy(
                    contextRuleId = 0u,
                    policyAddress = validContractAddress,
                    installParams = Scv.toVoid(),
                    resolveContextRuleIds = r
                )
            },
            ForwardingCase("addPolicy(PolicyInstallParams)") { kit, r ->
                kit.policyManager.addPolicy(
                    contextRuleId = 0u,
                    policyAddress = validContractAddress,
                    installParams = PolicyInstallParams.SimpleThreshold(1u),
                    resolveContextRuleIds = r
                )
            },
            ForwardingCase("addContextRule") { kit, r ->
                kit.contextRuleManager.addContextRule(
                    contextType = ContextRuleType.Default,
                    name = "rule",
                    signers = listOf(delegated),
                    resolveContextRuleIds = r
                )
            },
            ForwardingCase("updateName") { kit, r ->
                kit.contextRuleManager.updateName(
                    id = 1u,
                    name = "rule",
                    resolveContextRuleIds = r
                )
            },
            ForwardingCase("updateValidUntil") { kit, r ->
                kit.contextRuleManager.updateValidUntil(
                    id = 1u,
                    validUntil = 2000u,
                    resolveContextRuleIds = r
                )
            },
            ForwardingCase("removeContextRule") { kit, r ->
                kit.contextRuleManager.removeContextRule(
                    id = 1u,
                    resolveContextRuleIds = r
                )
            }
        )

        val failures = mutableListOf<String>()
        for (case in cases) {
            try {
                assertChallengeBindsCallbackRuleIds(case)
            } catch (e: Throwable) {
                failures.add("${case.name}: ${e.message}")
            }
        }
        assertEquals(emptyList<String>(), failures, "Every submitting method must pass the callback on")
    }

    /** A simulated wallet entry whose root invocation is [functionName] on [validContractAddress2]. */
    private fun rawWalletCallEntry(functionName: String, args: List<SCValXdr>): SorobanAuthorizationEntryXdr =
        buildAuthEntry(validContractAddress2).copy(
            rootInvocation = SorobanAuthorizedInvocationXdr(
                function = SorobanAuthorizedFunctionXdr.ContractFn(
                    InvokeContractArgsXdr(Address(validContractAddress2).toSCAddress(), SCSymbolXdr(functionName), args)
                ),
                subInvocations = emptyList()
            )
        )

    /**
     * A kit connected to the 0.8.0 wallet [validContractAddress2] whose RPC scripts one
     * successful submission of [deployer], a random one by default: the simulation returns
     * [entries], the re-simulation [reSimEntries], an envelope route reads [deployerAccountJson],
     * by default the deployer's account, and without [relayer] the RPC accepts the send.
     * [onRequest] sees every RPC request.
     */
    private suspend fun createSubmittingKit(
        entries: List<SorobanAuthorizationEntryXdr>,
        provider: WebAuthnProvider = passkeyProvider(),
        reSimEntries: List<SorobanAuthorizationEntryXdr> = entries,
        relayer: MockRelayer? = null,
        deployer: KeyPair? = null,
        deployerAccountJson: String? = null,
        onRequest: ((index: Int, body: String) -> Unit)? = null,
        deployerSigner: OZDeployerSigner? = null,
        leadingResponses: List<String> = emptyList()
    ): OZSmartAccountKit {
        val source = deployer ?: KeyPair.random()
        val accountJson = deployerAccountJson ?: ledgerEntriesResponseJson(buildAccountEntryXdr(source).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val signingReads = if (entries.isEmpty()) emptyList() else listOf(
            walletInstanceResponse(v08Executable),
            simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64(), sorobanData)
        )
        return createSigningKit(
            deployer = source,
            responses = leadingResponses + listOf(simulateAuthResponseJson(entries.map { it.toXdrBase64() }, sorobanData)) +
                signingReads +
                // The relayer route without source-account entries re-simulates without an account request.
                listOfNotNull(accountJson.takeIf { relayer == null || entries.any { it.credentials is SorobanCredentialsXdr.Void } }) +
                listOf(simulateAuthResponseJson(reSimEntries.map { it.toXdrBase64() }, sorobanData)) +
                listOfNotNull(sendTransactionResponseJson("PENDING", hash = submittedTxHash).takeIf { relayer == null }),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            webauthnProvider = provider,
            withStoredCredential = true,
            relayerClient = relayer?.client,
            acceptedWasmHashes = listOf(defaultTestWasmHash, v08WasmHash),
            onRequest = onRequest,
            deployerSigner = deployerSigner
        )
    }

    private val submittedTxHash = "b3c4d5e6f708192a3b4c5d6e7f80910a1b2c3d4e5f60718293a4b5c6d7e8f901"

    /** The body of the last `sendTransaction` request among [bodies]. */
    private fun sendBody(bodies: List<String>): String = bodies.last { rpcMethodOf(it) == "sendTransaction" }

    /** Runs an admin contract call whose simulation returns [entry] for a 0.8.0 wallet; the passkey signs its preimage digest. */
    private suspend fun assertContractCallSigns(entry: SorobanAuthorizationEntryXdr) {
        val provider = passkeyProvider()
        val kit = createSubmittingKit(listOf(entry), provider)

        val rootCall = (entry.rootInvocation.function as SorobanAuthorizedFunctionXdr.ContractFn).value
        val result = kit.transactionOperations.adminContractCall(
            target = validContractAddress2,
            targetFn = rootCall.functionName.value,
            targetArgs = rootCall.args,
            resolveContextRuleIds = { _, _ -> listOf(0u) }
        )

        assertTrue(result.success, "Submission must succeed; error=${result.error}")
        assertEquals(1, provider.authenticateCallCount)
        assertContentEquals(
            IndependentAuthDigest.preimageDigest(validContractAddress2, signaturePayload(entry), listOf(0u)),
            provider.lastAuthenticateChallenge
        )
    }

    @Test
    fun contractCall_rawAddSignerOfExternalWithEmptyKeyData_signs() = runTest {
        assertContractCallSigns(
            rawWalletCallEntry("add_signer", listOf(Scv.toUint32(0u), externalSignerScVal(validContractAddress, ByteArray(0))))
        )
    }

    @Test
    fun contractCall_rawBatchAddSignerOfExternalWithEmptyKeyData_signs() = runTest {
        assertContractCallSigns(
            rawWalletCallEntry(
                "batch_add_signer",
                listOf(Scv.toUint32(0u), Scv.toVec(listOf(externalSignerScVal(validContractAddress, ByteArray(0)))))
            )
        )
    }

    @Test
    fun contractCall_rawAddContextRuleOfExternalWithEmptyKeyData_signs() = runTest {
        assertContractCallSigns(
            rawWalletCallEntry(
                "add_context_rule",
                listOf(
                    ContextRuleType.Default.toScVal(),
                    Scv.toString("rule"),
                    Scv.toVoid(),
                    Scv.toVec(listOf(externalSignerScVal(validContractAddress, ByteArray(0)))),
                    SCValXdr.Map(SCMapXdr(emptyList()))
                )
            )
        )
    }

    @Test
    fun contractCall_rawAddSignerOfExternalWithAnAccountVerifier_signs() = runTest {
        val accountVerifier = KeyPair.random().getAccountId()
        assertContractCallSigns(
            rawWalletCallEntry("add_signer", listOf(Scv.toUint32(0u), externalSignerScVal(accountVerifier, ByteArray(65) { 4 })))
        )
    }

    private val muxedContractAddress: SCAddressXdr = SCAddressXdr.MuxedContract(
        MuxedContractXdr(Uint64Xdr(42uL), ContractIDXdr(HashXdr(ByteArray(32) { 7 })))
    )

    /** Runs an admin contract call whose simulation returns [entry] and expects the refusal naming [field] before any passkey. */
    private suspend fun assertContractCallRefusesMuxedContract(entry: SorobanAuthorizationEntryXdr, field: String) {
        val deployer = KeyPair.random()
        val simulateAuth = simulateAuthResponseJson(listOf(entry.toXdrBase64()), buildMinimalSorobanData().toXdrBase64())
        val methods = mutableListOf<String>()
        val provider = passkeyProvider()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(simulateAuth),
            webauthnProvider = provider,
            withStoredCredential = true,
            onRequest = { _, body -> methods.add(rpcMethodOf(body)) }
        )

        val rootCall = (entry.rootInvocation.function as SorobanAuthorizedFunctionXdr.ContractFn).value
        val ex = assertFailsWith<ValidationException.InvalidInput> {
            kit.transactionOperations.adminContractCall(
                target = validContractAddress2,
                targetFn = rootCall.functionName.value,
                targetArgs = rootCall.args,
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
        assertTrue(
            ex.message.contains(
                "$field has an unsupported address type: SC_ADDRESS_TYPE_MUXED_CONTRACT, got: ${Address.fromSCAddress(muxedContractAddress)}"
            ),
            ex.message
        )
        assertEquals(0, provider.authenticateCallCount)
        assertEquals(listOf("simulateTransaction"), methods, "No instance read after the refusal")
    }

    @Test
    fun contractCall_rawAddSignerOfMuxedContractDelegate_refusedBeforeAnyPasskey() = runTest {
        assertContractCallRefusesMuxedContract(
            rawWalletCallEntry(
                "add_signer",
                listOf(Scv.toUint32(0u), Scv.toVec(listOf(Scv.toSymbol("Delegated"), Scv.toAddress(muxedContractAddress))))
            ),
            "Delegated signer address"
        )
    }

    @Test
    fun contractCall_rawAddSignerOfMuxedContractVerifier_refusedBeforeAnyPasskey() = runTest {
        assertContractCallRefusesMuxedContract(
            rawWalletCallEntry(
                "add_signer",
                listOf(
                    Scv.toUint32(0u),
                    Scv.toVec(listOf(Scv.toSymbol("External"), Scv.toAddress(muxedContractAddress), Scv.toBytes(ByteArray(65) { 4 })))
                )
            ),
            "External signer verifier address"
        )
    }

    @Test
    fun contractCall_rawAddSignerOfAccountDelegate_signs() = runTest {
        val delegate = KeyPair.random().getAccountId()
        assertContractCallSigns(
            rawWalletCallEntry(
                "add_signer",
                listOf(Scv.toUint32(0u), Scv.toVec(listOf(Scv.toSymbol("Delegated"), Scv.toAddress(Address(delegate).toSCAddress()))))
            )
        )
    }

    @Test
    fun contractCall_instanceReadFails_asksNoPasskey() = runTest {
        val deployer = KeyPair.random()
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val simulateAuth = simulateAuthResponseJson(listOf(buildAuthEntry(validContractAddress2).toXdrBase64()), sorobanData)
        val rpcError = """{"jsonrpc":"2.0","id":"test-id","error":{"code":-32603,"message":"instance read failed"}}"""

        val provider = passkeyProvider()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(simulateAuth, rpcError),
            webauthnProvider = provider,
            withStoredCredential = true
        )

        assertFailsWith<com.soneso.stellar.sdk.rpc.exception.SorobanRpcException> {
            kit.transactionOperations.contractCall(
                target = validContractAddress,
                targetFn = "increment",
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
        assertEquals(0, provider.authenticateCallCount, "No passkey prompt before the scheme is known")
    }

    @Test
    fun contractCall_instanceEntryWithInvalidUtf8_throwsSigningFailedAndAsksNoPasskey() = runTest {
        val deployer = KeyPair.random()
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val simulateAuth = simulateAuthResponseJson(listOf(buildAuthEntry(validContractAddress2).toXdrBase64()), sorobanData)

        val provider = passkeyProvider()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(simulateAuth, ledgerEntriesResponseJson(invalidUtf8AccountEntryXdrBase64())),
            webauthnProvider = provider,
            withStoredCredential = true
        )

        val ex = assertFailsWith<TransactionException.SigningFailed> {
            kit.transactionOperations.contractCall(
                target = validContractAddress,
                targetFn = "increment",
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
        assertEquals(SmartAccountErrorCode.TRANSACTION_SIGNING_FAILED, ex.code)
        val cause = assertIs<CharacterCodingException>(ex.cause)
        assertEquals(
            "Transaction signing failed: Failed to decode the instance entry of $validContractAddress2 to read its code: ${cause.message}",
            ex.message
        )
        assertEquals(0, provider.authenticateCallCount)
    }

    @Test
    fun contractCall_rawAddSignerOfContractDelegate_refusedBeforeAnyRequestOrPasskey() = runTest {
        val deployer = KeyPair.random()
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val walletAddress = Address(validContractAddress2).toSCAddress()
        val addSignerArgs = listOf(
            Scv.toUint32(0u),
            Scv.toVec(listOf(Scv.toSymbol("Delegated"), Scv.toAddress(Address(validContractAddress).toSCAddress())))
        )
        val addSignerEntry = buildAuthEntry(validContractAddress2).copy(
            rootInvocation = SorobanAuthorizedInvocationXdr(
                function = SorobanAuthorizedFunctionXdr.ContractFn(
                    InvokeContractArgsXdr(
                        contractAddress = walletAddress,
                        functionName = SCSymbolXdr("add_signer"),
                        args = addSignerArgs
                    )
                ),
                subInvocations = emptyList()
            )
        )
        val simulateAuth = simulateAuthResponseJson(listOf(addSignerEntry.toXdrBase64()), sorobanData)
        val methods = mutableListOf<String>()

        val provider = passkeyProvider()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(simulateAuth),
            webauthnProvider = provider,
            withStoredCredential = true,
            onRequest = { _, body -> methods.add(rpcMethodOf(body)) }
        )

        val ex = assertFailsWith<ValidationException.InvalidAddress> {
            kit.transactionOperations.adminContractCall(
                target = validContractAddress2,
                targetFn = "add_signer",
                targetArgs = addSignerArgs,
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
        assertTrue(ex.message.contains(validContractAddress), "The refusal names the contract delegate: ${ex.message}")
        assertEquals(0, provider.authenticateCallCount)
        assertEquals(listOf("simulateTransaction"), methods, "No instance read after the refusal")
    }

    // ========================================================================
    // Credential arm of the kit's internal simulations
    //
    // config.useUpgradedAuth decides which auth entries the kit asks simulation for. The
    // contractCall path simulates three times -- the initial recording simulation, the
    // context-rule count query and the re-simulation over the signed entries -- and all
    // three must carry the configured arm, since a mixed request set would hand the
    // signing loop entries of an arm the submission cannot use.
    // ========================================================================

    @Test
    fun contractCall_defaultConfig_everySimulationRequestsUpgradedAuth() = runTest {
        val deployer = KeyPair.random()
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val authEntry = buildAuthEntry(validContractAddress2)
        val simulateAuth = simulateAuthResponseJson(listOf(authEntry.toXdrBase64()), sorobanData)
        val countZero = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64(), sorobanData)
        val txHash = "d1b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val requestBodies = mutableListOf<String>()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateAuth,
                walletInstanceResponse(),
                countZero,
                accountJson,
                simulateAuth,
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            webauthnProvider = passkeyProvider(),
            withStoredCredential = true,
            onRequest = { _, body -> requestBodies.add(body) }
        )

        val result = kit.transactionOperations.contractCall(
            target = validContractAddress,
            targetFn = "increment",
            resolveContextRuleIds = { _, _ -> listOf(0u) }
        )
        assertTrue(result.success, "Submission must succeed; error=${result.error}")

        val flags = simulateUpgradedAuthFlags(requestBodies)
        assertEquals(3, flags.size, "contractCall must simulate three times")
        assertEquals(
            listOf(true, true, true),
            flags,
            "Without an opt-out every kit simulation asks for upgraded ADDRESS_V2 entries"
        )
    }

    @Test
    fun contractCall_useUpgradedAuthDisabled_everySimulationRequestsLegacyAuth() = runTest {
        // config.useUpgradedAuth = false serves relayer services that parse the submitted auth
        // XDR with a pre-protocol-27 schema: every simulation the kit runs must ask for legacy
        // entries so no ADDRESS_V2 entry reaches the submission.
        val deployer = KeyPair.random()
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val authEntry = buildAuthEntry(validContractAddress2)
        val simulateAuth = simulateAuthResponseJson(listOf(authEntry.toXdrBase64()), sorobanData)
        val countZero = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64(), sorobanData)
        val txHash = "e1b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val requestBodies = mutableListOf<String>()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateAuth,
                walletInstanceResponse(),
                countZero,
                accountJson,
                simulateAuth,
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            webauthnProvider = passkeyProvider(),
            withStoredCredential = true,
            useUpgradedAuth = false,
            onRequest = { _, body -> requestBodies.add(body) }
        )

        val result = kit.transactionOperations.contractCall(
            target = validContractAddress,
            targetFn = "increment",
            resolveContextRuleIds = { _, _ -> listOf(0u) }
        )
        assertTrue(result.success, "Submission must succeed; error=${result.error}")

        val flags = simulateUpgradedAuthFlags(requestBodies)
        assertEquals(3, flags.size, "contractCall must simulate three times")
        assertEquals(
            listOf(false, false, false),
            flags,
            "The config opt-out must reach every kit simulation on the wire"
        )
    }

    @Test
    fun contractCall_matchingAuthEntryWithoutWebAuthnProvider_throwsInvalidInput() = runTest {
        val deployer = KeyPair.random()
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val simulateAuth = simulateAuthResponseJson(
            listOf(buildAuthEntry(validContractAddress2).toXdrBase64()),
            sorobanData
        )
        val countZero = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64(), sorobanData)

        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateAuth,
                walletInstanceResponse(),
                countZero
            ),
            webauthnProvider = null,
            withStoredCredential = true
        )

        val ex = assertFailsWith<ValidationException.InvalidInput> {
            kit.transactionOperations.contractCall(
                target = validContractAddress,
                targetFn = "increment",
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
        assertTrue(
            ex.message.contains("webauthnProvider"),
            "Exception must name the missing provider; got: ${ex.message}"
        )
    }

    @Test
    fun contractCall_passkeyProviderFailure_wrapsOnlyAPlainError() = runTest {
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val simulateAuth = simulateAuthResponseJson(listOf(buildAuthEntry(validContractAddress2).toXdrBase64()), sorobanData)
        val countZero = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64(), sorobanData)
        val plain = IllegalStateException("provider failed")
        for (failure in listOf(plain, WebAuthnException.cancelled(), CancellationException("provider cancelled"))) {
            val provider = object : WebAuthnProvider {
                override suspend fun register(challenge: ByteArray, userId: ByteArray, userName: String):
                    WebAuthnRegistrationResult = error("register must not be reached")
                override suspend fun authenticate(challenge: ByteArray, allowCredentials: List<AllowCredential>?):
                    WebAuthnAuthenticationResult = throw failure
            }
            val kit = createSigningKit(
                deployer = KeyPair.random(),
                responses = listOf(simulateAuth, walletInstanceResponse(), countZero),
                webauthnProvider = provider,
                withStoredCredential = true
            )
            val error = runCatching {
                kit.transactionOperations.contractCall(validContractAddress, "increment", resolveContextRuleIds = { _, _ -> listOf(0u) })
            }.exceptionOrNull()
            if (failure === plain) {
                assertIs<WebAuthnException.AuthenticationFailed>(error)
                assertSame(plain, error.cause)
            } else {
                assertSame(failure, error)
            }
            kit.close()
        }
    }

    @Test
    fun contractCall_credentialIdNotBase64Url_throwsCredentialInvalid() = runTest {
        val deployer = KeyPair.random()
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val simulateAuth = simulateAuthResponseJson(
            listOf(buildAuthEntry(validContractAddress2).toXdrBase64()),
            sorobanData
        )
        val countZero = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64(), sorobanData)
        val malformedCredentialId = "not a base64url id!"

        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateAuth,
                walletInstanceResponse(),
                countZero
            ),
            webauthnProvider = passkeyProvider(),
            connectedCredentialId = malformedCredentialId
        )

        val ex = assertFailsWith<CredentialException.Invalid> {
            kit.transactionOperations.contractCall(
                target = validContractAddress,
                targetFn = "increment",
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
        assertTrue(
            ex.message.contains(malformedCredentialId),
            "Exception must quote the undecodable credential ID; got: ${ex.message}"
        )
    }

    @Test
    fun contractCall_credentialMissingFromStorage_resolvesKeyDataFromContextRules() = runTest {
        // The on-chain rule holds the connected passkey as an External signer whose key data
        // is the public key followed by the credential ID.
        val rule = defaultContextRuleScVal(
            id = 0u,
            signers = listOf(externalSignerScVal(validContractAddress, storedPublicKey + credentialIdBytes))
        )
        assertContractCallResolvesKeyDataFrom(rule)
    }

    @Test
    fun contractCall_ruleKeysAndSignerTagsThatAreNotUtf8Symbols_areSkippedWhenResolvingKeyData() = runTest {
        val notUtf8 = SCValXdr.Sym(SCSymbolXdr(byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0x20, 0x61)))
        val notSymbol = Scv.toUint32(1u)
        val signerAddress = Scv.toAddress(Address(validContractAddress).toSCAddress())
        val rule = assertIs<SCValXdr.Map>(
            defaultContextRuleScVal(
                id = 0u,
                signers = listOf(
                    Scv.toVec(listOf(notUtf8, signerAddress)),
                    Scv.toVec(listOf(notSymbol, signerAddress)),
                    externalSignerScVal(validContractAddress, storedPublicKey + credentialIdBytes)
                )
            )
        )
        val ruleWithKeysThatNameNoField = SCValXdr.Map(
            SCMapXdr(
                listOf(
                    SCMapEntryXdr(key = notUtf8, `val` = Scv.toVoid()),
                    SCMapEntryXdr(key = notSymbol, `val` = Scv.toVoid())
                ) + rule.value!!.value
            )
        )
        assertContractCallResolvesKeyDataFrom(ruleWithKeysThatNameNoField)
    }

    /**
     * Runs a contract call whose credential is missing from storage, with [rule] as the only
     * on-chain context rule, and asserts that the key data of the connected passkey is
     * resolved from it and the call is submitted.
     */
    private suspend fun assertContractCallResolvesKeyDataFrom(rule: SCValXdr) {
        val deployer = KeyPair.random()
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val simulateAuth = simulateAuthResponseJson(
            listOf(buildAuthEntry(validContractAddress2).toXdrBase64()),
            sorobanData
        )
        val countZero = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64(), sorobanData)
        val countOne = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(1u)).toXdrBase64(), sorobanData)
        val ruleJson = simulateValueResponseJson(rule.toXdrBase64(), sorobanData)
        val txHash = "b1b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val provider = passkeyProvider()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateAuth,
                walletInstanceResponse(),
                countZero,
                countOne,
                ruleJson,
                accountJson,
                simulateAuth,
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            webauthnProvider = provider,
            withStoredCredential = false
        )

        val result = kit.transactionOperations.contractCall(
            target = validContractAddress,
            targetFn = "increment",
            resolveContextRuleIds = { _, _ -> listOf(0u) }
        )

        assertTrue(result.success, "Submission must succeed; error=${result.error}")
        assertEquals(txHash, result.hash)
        assertEquals(1, provider.authenticateCallCount)

        val allowCredentials = assertNotNull(provider.lastAuthenticateAllowCredentials)
        assertContentEquals(credentialIdBytes, allowCredentials[0].id)
        assertNull(
            allowCredentials[0].transports,
            "Without a stored credential there are no transport hints to pass"
        )
    }

    @Test
    fun contractCall_credentialAbsentFromStorageAndChain_throwsCredentialNotFound() = runTest {
        val deployer = KeyPair.random()
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val simulateAuth = simulateAuthResponseJson(
            listOf(buildAuthEntry(validContractAddress2).toXdrBase64()),
            sorobanData
        )
        val countZero = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64(), sorobanData)
        val countOne = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(1u)).toXdrBase64(), sorobanData)

        // The only rule on-chain holds an External signer for a different credential, so the
        // key-data scan runs to completion without a match.
        val otherKeyData = storedPublicKey + ByteArray(16) { (it + 100).toByte() }
        val ruleJson = simulateValueResponseJson(
            defaultContextRuleScVal(
                id = 0u,
                signers = listOf(externalSignerScVal(validContractAddress, otherKeyData))
            ).toXdrBase64(),
            sorobanData
        )

        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateAuth,
                walletInstanceResponse(),
                countZero,
                countOne,
                ruleJson
            ),
            webauthnProvider = passkeyProvider(),
            withStoredCredential = false
        )

        val ex = assertFailsWith<CredentialException.NotFound> {
            kit.transactionOperations.contractCall(
                target = validContractAddress,
                targetFn = "increment",
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
        assertTrue(
            ex.message.contains(credentialId),
            "Exception must identify the credential that could not be resolved; got: ${ex.message}"
        )
    }

    @Test
    fun contractCall_withoutResolver_derivesContextRuleIdsFromChain() = runTest {
        val deployer = KeyPair.random()
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val authEntry = buildAuthEntry(validContractAddress2)
        val simulateAuth = simulateAuthResponseJson(listOf(authEntry.toXdrBase64()), sorobanData)
        val countOne = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(1u)).toXdrBase64(), sorobanData)
        val ruleId = 7u
        val ruleJson = simulateValueResponseJson(
            defaultContextRuleScVal(id = ruleId).toXdrBase64(),
            sorobanData
        )
        val txHash = "c1b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val provider = passkeyProvider()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateAuth,
                walletInstanceResponse(),
                countOne,
                ruleJson,
                accountJson,
                simulateAuth,
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            webauthnProvider = provider,
            withStoredCredential = true
        )

        // No resolveContextRuleIds callback: the rule ID is resolved from the single
        // on-chain Default rule, which matches every invocation context.
        val result = kit.transactionOperations.contractCall(
            target = validContractAddress,
            targetFn = "increment"
        )

        assertTrue(result.success, "Submission must succeed; error=${result.error}")
        assertEquals(txHash, result.hash)

        val expectedDigest = SmartAccountAuth.buildAuthDigest(
            SmartAccountAuth.buildAuthPayloadHash(
                entry = authEntry,
                expirationLedger = expirationLedger,
                networkPassphrase = Network.TESTNET.networkPassphrase
            ),
            listOf(ruleId)
        )
        assertContentEquals(
            expectedDigest,
            provider.lastAuthenticateChallenge,
            "Challenge must bind the auto-resolved rule ID $ruleId"
        )
    }

    @Test
    fun contractCall_withoutResolver_v08Wallet_challengeBindsTheRuleIdInThePreimage() = runTest {
        val deployer = KeyPair.random()
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val authEntry = buildAuthEntry(validContractAddress2)
        val simulateAuth = simulateAuthResponseJson(listOf(authEntry.toXdrBase64()), sorobanData)
        val countOne = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(1u)).toXdrBase64(), sorobanData)
        val ruleId = 7u
        val ruleJson = simulateValueResponseJson(defaultContextRuleScVal(id = ruleId).toXdrBase64(), sorobanData)
        val txHash = "c2b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val provider = passkeyProvider()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateAuth,
                walletInstanceResponse(v08Executable),
                countOne,
                ruleJson,
                accountJson,
                simulateAuth,
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            webauthnProvider = provider,
            withStoredCredential = true,
            acceptedWasmHashes = listOf(defaultTestWasmHash, v08WasmHash)
        )

        val result = kit.transactionOperations.contractCall(target = validContractAddress, targetFn = "increment")

        assertTrue(result.success, "Submission must succeed; error=${result.error}")
        assertContentEquals(
            IndependentAuthDigest.preimageDigest(validContractAddress2, signaturePayload(authEntry), listOf(ruleId)),
            provider.lastAuthenticateChallenge,
            "Challenge must be the preimage digest binding the auto-resolved rule ID $ruleId"
        )
    }

    @Test
    fun contractCall_withoutResolver_onChainExternalRefRule_parsesAndDefaultRuleSigns() = runTest {
        val deployer = KeyPair.random()
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val authEntry = buildAuthEntry(validContractAddress2)
        val simulateAuth = simulateAuthResponseJson(listOf(authEntry.toXdrBase64()), sorobanData)
        val countTwo = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(2u)).toXdrBase64(), sorobanData)
        val externalRefType = Scv.toVec(
            listOf(
                Scv.toSymbol("CreateContractExternalRef"),
                Scv.toAddress(Address(validContractAddress).toSCAddress()),
                Scv.toString("account-v1")
            )
        )
        val externalRefRule = simulateValueResponseJson(
            defaultContextRuleScVal(id = 0u, contextType = externalRefType).toXdrBase64(),
            sorobanData
        )
        val defaultRule = simulateValueResponseJson(defaultContextRuleScVal(id = 1u).toXdrBase64(), sorobanData)
        val txHash = "c3b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val provider = passkeyProvider()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateAuth,
                walletInstanceResponse(v08Executable),
                countTwo,
                externalRefRule,
                defaultRule,
                accountJson,
                simulateAuth,
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            webauthnProvider = provider,
            withStoredCredential = true,
            acceptedWasmHashes = listOf(defaultTestWasmHash, v08WasmHash)
        )

        val result = kit.transactionOperations.contractCall(target = validContractAddress, targetFn = "increment")

        assertTrue(result.success, "Submission must succeed; error=${result.error}")
        assertContentEquals(
            IndependentAuthDigest.preimageDigest(validContractAddress2, signaturePayload(authEntry), listOf(1u)),
            provider.lastAuthenticateChallenge,
            "The call context matches the Default rule 1, not the executable reference rule 0"
        )
    }

    @Test
    fun contractCall_withoutResolver_expiredRuleOnChain_signsWithTheRuleValidAtTheLatestLedger() = runTest {
        val deployer = KeyPair.random()
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val authEntry = buildAuthEntry(validContractAddress2)
        val simulateAuth = simulateAuthResponseJson(listOf(authEntry.toXdrBase64()), sorobanData)
        val countTwo = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(2u)).toXdrBase64(), sorobanData)
        val expiredRule = simulateValueResponseJson(
            defaultContextRuleScVal(id = 0u, validUntil = (latestLedgerSequence - 1).toUInt()).toXdrBase64(),
            sorobanData
        )
        val validRule = simulateValueResponseJson(
            defaultContextRuleScVal(id = 1u, validUntil = latestLedgerSequence.toUInt()).toXdrBase64(),
            sorobanData
        )
        val txHash = "c4b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val provider = passkeyProvider()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateAuth,
                walletInstanceResponse(v08Executable),
                countTwo,
                expiredRule,
                validRule,
                accountJson,
                simulateAuth,
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            webauthnProvider = provider,
            withStoredCredential = true,
            acceptedWasmHashes = listOf(defaultTestWasmHash, v08WasmHash)
        )

        val result = kit.transactionOperations.contractCall(target = validContractAddress, targetFn = "increment")

        assertTrue(result.success, "Submission must succeed; error=${result.error}")
        assertContentEquals(
            IndependentAuthDigest.preimageDigest(validContractAddress2, signaturePayload(authEntry), listOf(1u)),
            provider.lastAuthenticateChallenge,
            "Rule 0 expired one ledger before the signing read, rule 1 is valid at it"
        )
    }

    @Test
    fun contractCall_withoutResolverAndNoMatchingRule_throwsInvalidInput() = runTest {
        val deployer = KeyPair.random()
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val simulateAuth = simulateAuthResponseJson(
            listOf(buildAuthEntry(validContractAddress2).toXdrBase64()),
            sorobanData
        )
        val countZero = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64(), sorobanData)

        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateAuth,
                walletInstanceResponse(),
                countZero
            ),
            webauthnProvider = passkeyProvider(),
            withStoredCredential = true
        )

        val ex = assertFailsWith<ValidationException.InvalidInput> {
            kit.transactionOperations.contractCall(
                target = validContractAddress,
                targetFn = "increment"
            )
        }
        assertTrue(
            ex.message.contains("No context rule matches"),
            "Exception must explain that no rule covers the invocation; got: ${ex.message}"
        )
    }

    // ========================================================================
    // submit() - Entries That Are Not Signed by the Connected Passkey
    // ========================================================================

    @Test
    fun contractCall_sourceAccountAuthEntry_passesEntryThroughUnsigned() = runTest {
        val deployer = KeyPair.random()
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val simulateAuth = simulateAuthResponseJson(
            listOf(sourceAccountAuthEntry().toXdrBase64()),
            sorobanData
        )
        val countZero = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64(), sorobanData)
        val txHash = "d1b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        var sendBody: String? = null
        val provider = passkeyProvider()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateAuth,
                latestLedgerResponseJson(latestLedgerSequence),
                countZero,
                accountJson,
                simulateAuth,
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            webauthnProvider = provider,
            withStoredCredential = true,
            onRequest = { _, body -> if (rpcMethodOf(body) == "sendTransaction") sendBody = body }
        )

        val observed = mutableListOf<SmartAccountEvent>()
        kit.events.addListener { observed.add(it) }

        val result = kit.transactionOperations.contractCall(
            target = validContractAddress,
            targetFn = "increment",
            resolveContextRuleIds = { _, _ -> listOf(0u) }
        )

        assertTrue(result.success, "Submission must succeed; error=${result.error}")
        assertEquals(
            0,
            provider.authenticateCallCount,
            "A source_account entry carries no smart-account address and must not be signed by the passkey"
        )
        val signedEvent = observed.filterIsInstance<SmartAccountEvent.TransactionSigned>().single()
        assertNull(
            signedEvent.credentialId,
            "The entry is passed through unsigned, so no credential signed this transaction"
        )
        // Source_account auth forces the signed-envelope path, so the submitted transaction
        // carries the deployer's signature.
        val envelope = Json.parseToJsonElement(assertNotNull(sendBody)).jsonObject["params"]!!
            .jsonObject["transaction"]!!.jsonPrimitive.content
        val submitted = Transaction.fromEnvelopeXdr(envelope, Network.TESTNET)
        assertEquals(1, submitted.signatures.size, "The envelope must be signed for RPC submission")
    }

    @Test
    fun contractCall_simulationReturnsNoAuthEntries_emitsSignedEventWithoutCredential() = runTest {
        val deployer = KeyPair.random()
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val simulateNoAuth = simulateAuthResponseJson(emptyList(), sorobanData)
        val txHash = "e1b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val provider = passkeyProvider()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateNoAuth,
                accountJson,
                simulateNoAuth,
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            webauthnProvider = provider,
            withStoredCredential = true
        )

        val observed = mutableListOf<SmartAccountEvent>()
        kit.events.addListener { observed.add(it) }

        val result = kit.transactionOperations.contractCall(
            target = validContractAddress,
            targetFn = "increment"
        )

        assertTrue(result.success, "Submission must succeed; error=${result.error}")
        assertEquals(0, provider.authenticateCallCount, "Nothing to sign without auth entries")

        val signedEvent = observed.filterIsInstance<SmartAccountEvent.TransactionSigned>().single()
        assertNull(
            signedEvent.credentialId,
            "No credential participated, so the signed event must not name one"
        )
        assertEquals(validContractAddress2, signedEvent.contractId)
    }

    @Test
    fun contractCall_simulationOmitsResults_treatedAsNoAuthEntries() = runTest {
        val deployer = KeyPair.random()
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val txHash = "f1b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val provider = passkeyProvider()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateWithoutResultsJson(sorobanData),
                accountJson,
                simulateAuthResponseJson(emptyList(), sorobanData),
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            webauthnProvider = provider,
            withStoredCredential = true
        )

        val result = kit.transactionOperations.contractCall(
            target = validContractAddress,
            targetFn = "increment"
        )

        assertTrue(result.success, "A simulation without results yields no auth entries to sign")
        assertEquals(txHash, result.hash)
        assertEquals(0, provider.authenticateCallCount)
    }

    @Test
    fun contractCall_simulationResultsEmpty_treatedAsNoAuthEntries() = runTest {
        val deployer = KeyPair.random()
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val txHash = "01b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val provider = passkeyProvider()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateEmptyResultsJson(sorobanData),
                accountJson,
                simulateAuthResponseJson(emptyList(), sorobanData),
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            webauthnProvider = provider,
            withStoredCredential = true
        )

        val result = kit.transactionOperations.contractCall(
            target = validContractAddress,
            targetFn = "increment"
        )

        assertTrue(result.success, "An empty results array yields no auth entries to sign")
        assertEquals(0, provider.authenticateCallCount)
    }

    @Test
    fun contractCall_simulationResultOmitsAuth_treatedAsNoAuthEntries() = runTest {
        val deployer = KeyPair.random()
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val txHash = "11b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val provider = passkeyProvider()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateResultWithoutAuthJson(sorobanData),
                accountJson,
                simulateAuthResponseJson(emptyList(), sorobanData),
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            webauthnProvider = provider,
            withStoredCredential = true
        )

        val result = kit.transactionOperations.contractCall(
            target = validContractAddress,
            targetFn = "increment"
        )

        assertTrue(result.success, "A result without an auth member yields no auth entries to sign")
        assertEquals(0, provider.authenticateCallCount)
    }

    // ========================================================================
    // submit() - Re-Simulation and Submission Method
    // ========================================================================

    @Test
    fun contractCall_initialSimulationFails_throwsSimulationFailedBeforeSigning() = runTest {
        // The first simulation is what produces the auth entries, so its failure aborts the call
        // before any passkey prompt.
        val deployer = KeyPair.random()

        val provider = passkeyProvider()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateErrorResponseJson("contract not found")
            ),
            webauthnProvider = provider,
            withStoredCredential = true
        )

        val ex = assertFailsWith<TransactionException.SimulationFailed> {
            kit.transactionOperations.contractCall(
                target = validContractAddress,
                targetFn = "increment"
            )
        }
        assertTrue(
            ex.message.contains("Simulation error") && ex.message.contains("contract not found"),
            "Failure must carry the RPC error detail; got: ${ex.message}"
        )
        assertFalse(
            ex.message.contains("Re-simulation"),
            "The failure belongs to the first simulation, not the re-simulation; got: ${ex.message}"
        )
        assertEquals(0, provider.authenticateCallCount, "No passkey prompt without auth entries to sign")
    }

    @Test
    fun contractCall_reSimulationFails_throwsSimulationFailed() = runTest {
        val deployer = KeyPair.random()
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()

        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateAuthResponseJson(emptyList(), sorobanData),
                accountJson,
                simulateErrorResponseJson("host invocation trapped")
            ),
            webauthnProvider = passkeyProvider(),
            withStoredCredential = true
        )

        val ex = assertFailsWith<TransactionException.SimulationFailed> {
            kit.transactionOperations.contractCall(
                target = validContractAddress,
                targetFn = "increment"
            )
        }
        assertTrue(
            ex.message.contains("Re-simulation error"),
            "Failure must be attributed to the re-simulation; got: ${ex.message}"
        )
        assertTrue(
            ex.message.contains("host invocation trapped"),
            "Failure must carry the RPC error detail; got: ${ex.message}"
        )
    }

    @Test
    fun contractCall_forcedRelayerWithoutRelayerConfigured_throwsSubmissionFailed() = runTest {
        val deployer = KeyPair.random()
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val simulateNoAuth = simulateAuthResponseJson(emptyList(), sorobanData)

        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(simulateNoAuth, simulateNoAuth),
            webauthnProvider = passkeyProvider(),
            withStoredCredential = true
        )

        val ex = assertFailsWith<TransactionException.SubmissionFailed> {
            kit.transactionOperations.contractCall(
                target = validContractAddress,
                targetFn = "increment",
                forceMethod = SubmissionMethod.RELAYER
            )
        }
        assertTrue(
            ex.message.contains("Relayer is not configured"),
            "Forcing the relayer without one configured must say so; got: ${ex.message}"
        )
    }

    // ========================================================================
    // RPC Submission Outcomes
    //
    // These drive executeAndSubmit() through a simulation that produces no auth
    // entries, so the run reaches sendTransaction in three RPC round-trips and the
    // submission outcome is the only variable.
    // ========================================================================

    /**
     * Builds a kit whose first three RPC calls carry executeAndSubmit() to the submission
     * step, then answers sendTransaction with [sendResponse] and every later call with
     * [pollResponse].
     */
    private suspend fun createSubmissionKit(
        deployer: KeyPair,
        sendResponse: String,
        pollResponse: String? = null,
        onRequest: ((index: Int, body: String) -> Unit)? = null
    ): OZSmartAccountKit {
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val simulateNoAuth = simulateAuthResponseJson(emptyList(), buildMinimalSorobanData().toXdrBase64())
        return createSigningKit(
            deployer = deployer,
            responses = listOf(simulateNoAuth, accountJson, simulateNoAuth, sendResponse),
            trailingResponse = pollResponse,
            webauthnProvider = passkeyProvider(),
            withStoredCredential = true,
            onRequest = onRequest
        )
    }

    @Test
    fun executeAndSubmit_networkRejectsTransaction_returnsFailureWithErrorResult() = runTest {
        val errorResultXdr = "AAAAAAAAAGT////9AAAAAA=="
        val txHash = "21b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"
        val kit = createSubmissionKit(
            deployer = KeyPair.random(),
            sendResponse = sendTransactionResponseJson(
                status = "ERROR",
                hash = txHash,
                errorResultXdr = errorResultXdr
            )
        )

        val result = kit.transactionOperations.executeAndSubmit(
            target = validContractAddress,
            targetFn = "increment"
        )

        assertFalse(result.success)
        assertEquals(txHash, result.hash)
        assertEquals(errorResultXdr, result.error, "The rejection XDR must be surfaced verbatim")
        assertNull(result.ledger)
    }

    @Test
    fun executeAndSubmit_networkRejectsWithoutHash_returnsSentTransactionHash() = runTest {
        for ((status, message) in listOf(
            "ERROR" to "Transaction rejected by network",
            "TRY_AGAIN_LATER" to "Network is congested. Try again later."
        )) for (rpcHash in listOf(null, "")) {
            var sendBody: String? = null
            val kit = createSubmissionKit(
                deployer = KeyPair.random(),
                sendResponse = sendTransactionResponseJson(status = status, hash = rpcHash),
                onRequest = { _, body -> if (rpcMethodOf(body) == "sendTransaction") sendBody = body }
            )

            val result = kit.transactionOperations.executeAndSubmit(
                target = validContractAddress,
                targetFn = "increment"
            )

            assertFalse(result.success)
            assertEquals(submittedTransaction(assertNotNull(sendBody)).hashHex(), result.hash, "$status, RPC hash $rpcHash")
            assertEquals(message, result.error)
            kit.close()
        }
    }

    @Test
    fun executeAndSubmit_networkCongested_returnsRetryLaterFailure() = runTest {
        val txHash = "31b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"
        val kit = createSubmissionKit(
            deployer = KeyPair.random(),
            sendResponse = sendTransactionResponseJson(status = "TRY_AGAIN_LATER", hash = txHash)
        )

        val result = kit.transactionOperations.executeAndSubmit(
            target = validContractAddress,
            targetFn = "increment"
        )

        assertFalse(result.success)
        assertEquals(txHash, result.hash)
        assertEquals("Network is congested. Try again later.", result.error)
    }

    @Test
    fun executeAndSubmit_pendingSubmissionWithoutHash_throwsSubmissionFailed() = runTest {
        // A missing and an empty hash leave nothing to poll.
        for (hash in listOf(null, "")) {
            val kit = createSubmissionKit(
                deployer = KeyPair.random(),
                sendResponse = sendTransactionResponseJson(status = "PENDING", hash = hash)
            )
            val submitted = mutableListOf<SmartAccountEvent.TransactionSubmitted>()
            kit.events.on<SmartAccountEvent.TransactionSubmitted> { submitted.add(it) }

            val ex = assertFailsWith<TransactionException.SubmissionFailed>("hash '$hash'") {
                kit.transactionOperations.executeAndSubmit(
                    target = validContractAddress,
                    targetFn = "increment"
                )
            }
            assertTrue(
                ex.message.contains("No transaction hash returned from send result"),
                "A pending submission with no hash cannot be polled; got: ${ex.message}"
            )
            assertTrue(submitted.isEmpty(), "hash '$hash'")
            kit.close()
        }
    }

    @Test
    fun executeAndSubmit_transactionFailsOnChain_returnsFailureWithResultXdr() = runTest {
        val txHash = "41b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"
        val resultXdr = "AAAAAAAAAGT////7AAAAAA=="
        val kit = createSubmissionKit(
            deployer = KeyPair.random(),
            sendResponse = sendTransactionResponseJson(status = "PENDING", hash = txHash),
            pollResponse = getTransactionResponseJson("FAILED", ledger = 1005L, resultXdr = resultXdr)
        )

        val result = kit.transactionOperations.executeAndSubmit(
            target = validContractAddress,
            targetFn = "increment"
        )

        assertFalse(result.success)
        assertEquals(txHash, result.hash)
        assertEquals(1005u, result.ledger, "A failed transaction still reports its ledger")
        assertEquals(resultXdr, result.error)
    }

    @Test
    fun executeAndSubmit_transactionFailsOnChainWithoutResultXdr_returnsDefaultFailureMessage() = runTest {
        val txHash = "51b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"
        val kit = createSubmissionKit(
            deployer = KeyPair.random(),
            sendResponse = sendTransactionResponseJson(status = "PENDING", hash = txHash),
            pollResponse = getTransactionResponseJson("FAILED", ledger = 1005L)
        )

        val result = kit.transactionOperations.executeAndSubmit(
            target = validContractAddress,
            targetFn = "increment"
        )

        assertFalse(result.success)
        assertEquals("Transaction failed on-chain", result.error)
    }

    @Test
    fun executeAndSubmit_confirmationWithoutLedger_returnsSuccessWithNullLedger() = runTest {
        val txHash = "61b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"
        val kit = createSubmissionKit(
            deployer = KeyPair.random(),
            sendResponse = sendTransactionResponseJson(status = "PENDING", hash = txHash),
            pollResponse = getTransactionResponseJson("SUCCESS")
        )

        val result = kit.transactionOperations.executeAndSubmit(
            target = validContractAddress,
            targetFn = "increment"
        )

        assertTrue(result.success, "A SUCCESS status without a ledger is still a success")
        assertEquals(txHash, result.hash)
        assertNull(result.ledger)
        assertNull(result.error)
    }

    // ========================================================================
    // submitMultiSignerTransaction()
    // ========================================================================

    @Test
    fun submitMultiSignerTransaction_withoutForcedMethod_submitsViaRpcAndConfirms() = runTest {
        val deployer = KeyPair.random()
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val txHash = "71b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                accountJson,
                sendTransactionResponseJson(status = "PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            webauthnProvider = passkeyProvider(),
            withStoredCredential = true
        )

        val hostFunction = HostFunctionXdr.InvokeContract(
            InvokeContractArgsXdr(
                contractAddress = Address(validContractAddress).toSCAddress(),
                functionName = SCSymbolXdr("increment"),
                args = emptyList()
            )
        )
        val account = kit.sorobanServer.getAccount(deployer.getAccountId())
        val signedTransaction = TransactionBuilder(account, Network.TESTNET)
            .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
            .addOperation(InvokeHostFunctionOperation(hostFunction, emptyList()))
            .addMemo(MemoNone)
            .setTimeout(30L)
            .build()
        val simulation = SimulateTransactionResponse(
            transactionData = sorobanData,
            minResourceFee = 100L,
            results = listOf(
                SimulateTransactionResponse.SimulateHostFunctionResult(auth = emptyList(), xdr = null)
            ),
            latestLedger = 100L
        )

        val observed = mutableListOf<SmartAccountEvent>()
        kit.events.addListener { observed.add(it) }

        // No relayer is configured and no method is forced, so the default routing is RPC.
        val result = kit.transactionOperations.submitMultiSignerTransaction(
            hostFunction = hostFunction,
            signedAuthEntries = emptyList(),
            signedTransaction = signedTransaction,
            simulation = simulation,
            forceMethod = null,
            observer = SubmissionObserver()
        ).toTransactionResult()

        assertTrue(result.success, "Submission must succeed; error=${result.error}")
        assertEquals(txHash, result.hash)
        assertEquals(1001u, result.ledger)

        val submittedEvent = observed.filterIsInstance<SmartAccountEvent.TransactionSubmitted>().single()
        assertEquals(txHash, submittedEvent.hash)
        assertTrue(submittedEvent.success)
    }

    // ========================================================================
    // simulateAndExtractResult() - Missing Return Values
    // ========================================================================

    @Test
    fun fetchTokenDecimals_simulationOmitsResults_throwsSimulationFailed() = runTest {
        val deployer = KeyPair.random()
        val sorobanData = buildMinimalSorobanData().toXdrBase64()

        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(simulateWithoutResultsJson(sorobanData))
        )

        val ex = assertFailsWith<TransactionException.SimulationFailed> {
            kit.transactionOperations.fetchTokenDecimals(validContractAddress)
        }
        assertTrue(
            ex.message.contains("No results returned from simulation"),
            "Missing results must be reported as such; got: ${ex.message}"
        )
    }

    @Test
    fun fetchTokenDecimals_simulationResultsEmpty_throwsSimulationFailed() = runTest {
        val deployer = KeyPair.random()
        val sorobanData = buildMinimalSorobanData().toXdrBase64()

        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(simulateEmptyResultsJson(sorobanData))
        )

        val ex = assertFailsWith<TransactionException.SimulationFailed> {
            kit.transactionOperations.fetchTokenDecimals(validContractAddress)
        }
        assertTrue(
            ex.message.contains("No results returned from simulation"),
            "An empty results array is indistinguishable from none; got: ${ex.message}"
        )
    }

    @Test
    fun fetchTokenDecimals_simulationResultWithoutReturnValue_throwsSimulationFailed() = runTest {
        val deployer = KeyPair.random()
        val sorobanData = buildMinimalSorobanData().toXdrBase64()

        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(simulateResultWithoutAuthJson(sorobanData))
        )

        val ex = assertFailsWith<TransactionException.SimulationFailed> {
            kit.transactionOperations.fetchTokenDecimals(validContractAddress)
        }
        assertTrue(
            ex.message.contains("No return value in simulation result"),
            "A result without an xdr member carries no return value; got: ${ex.message}"
        )
    }

    // ========================================================================
    // transfer() - End-to-End Base-Unit Scaling
    // ========================================================================

    @Test
    fun transfer_resolvesDecimalsOnChain_submitsScaledTransferInvocation() = runTest {
        val deployer = KeyPair.random()
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val authEntry = buildAuthEntry(validContractAddress2)
        val simulateAuth = simulateAuthResponseJson(listOf(authEntry.toXdrBase64()), sorobanData)
        val decimalsJson = simulateValueResponseJson(
            SCValXdr.U32(Uint32Xdr(7u)).toXdrBase64(),
            sorobanData
        )
        val countOne = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(1u)).toXdrBase64(), sorobanData)
        val ruleJson = simulateValueResponseJson(defaultContextRuleScVal(id = 3u).toXdrBase64(), sorobanData)
        val txHash = "81b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        var sendBody: String? = null
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                decimalsJson,
                simulateAuth,
                walletInstanceResponse(),
                countOne,
                ruleJson,
                accountJson,
                simulateAuth,
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            webauthnProvider = passkeyProvider(),
            withStoredCredential = true,
            onRequest = { _, body -> if (rpcMethodOf(body) == "sendTransaction") sendBody = body }
        )

        val result = kit.transactionOperations.transfer(
            tokenContract = validContractAddress,
            recipient = validAccountAddress,
            amount = "10.5"
        )

        assertTrue(result.success, "Transfer must succeed; error=${result.error}")
        assertEquals(txHash, result.hash)

        val hostFunction = submittedHostFunction(assertNotNull(sendBody))
        val invocation = (hostFunction as? HostFunctionXdr.InvokeContract)?.value
            ?: throw AssertionError("Submitted host function must invoke a contract, got: $hostFunction")
        assertEquals("transfer", invocation.functionName.value)
        assertEquals(3, invocation.args.size)
        assertEquals(
            validContractAddress2,
            Address.fromSCAddress(Scv.fromAddress(invocation.args[0])).toString(),
            "The smart account is the sender"
        )
        assertEquals(
            validAccountAddress,
            Address.fromSCAddress(Scv.fromAddress(invocation.args[1])).toString()
        )
        assertEquals(
            "105000000",
            Scv.fromInt128(invocation.args[2]).toString(),
            "10.5 at the on-chain scale of 7 decimals is 105000000 base units"
        )
    }

    // ========================================================================
    // fundWallet() - Friendbot Mock Fixtures
    //
    // fundWallet() talks to two independent HTTP endpoints: Friendbot (a plain
    // GET, mocked via FriendBot.httpClientOverride) and the Soroban RPC (mocked
    // via the scripted SorobanServer already used above). Only the reserve
    // amount for the temp keypair's balance changes per test; the funding
    // account's own keypair is never asserted on, since SorobanServer.getAccount
    // trusts the requested address and reads only the sequence number out of the
    // returned ledger entry XDR.
    // ========================================================================

    private fun buildFriendbotClient(engine: MockEngine): HttpClient = HttpClient(engine)

    /** Answers every Friendbot request with success and adds its funded account to [fundedAccounts]. */
    private fun buildFriendbotSuccessClient(fundedAccounts: MutableList<String>? = null): HttpClient =
        buildFriendbotClient(MockEngine { request ->
            request.url.parameters["addr"]?.let { fundedAccounts?.add(it) }
            respond(
                content = ByteReadChannel("""{"successful":true}"""),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        })

    private fun buildFriendbotFailureClient(): HttpClient =
        buildFriendbotClient(MockEngine { _ ->
            respond(
                content = ByteReadChannel("""{"detail":"createAccountAlreadyExist"}"""),
                status = HttpStatusCode.BadRequest,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        })

    /** Fails the test if Friendbot is ever called, for guards that must fire before any HTTP. */
    private fun buildFriendbotFailingIfCalledClient(): HttpClient =
        buildFriendbotClient(MockEngine { _ -> error("no Friendbot request expected") })

    private val friendbotReserveStroops = OZConstants.FRIENDBOT_RESERVE_XLM.toLong() * Util.STROOPS_PER_XLM

    /** 1005 XLM funded less the 5 XLM reserve and the fee: 100 stroops inclusion fee, 100 stroops resource fee. */
    private val fundedAmount = "999.99998"

    /**
     * Scripted [SorobanServer] whose [MockEngine] runs its request handler on
     * [kotlinx.coroutines.Dispatchers.Unconfined] instead of the engine's default IO dispatcher.
     *
     * fundWallet() waits for RPC visibility via `withTimeoutOrNull` + `delay()`
     * ([pollUntilVisibleToRpc]). Under `runTest`'s virtual clock, a request handler dispatched
     * on a real (non-test) dispatcher -- [buildScriptedMockServer]'s default -- races the
     * "auto-advance to the next scheduled deadline" behavior: the virtual clock can jump straight
     * to the 45s timeout before the real dispatch ever reaches the handler, since the scheduler
     * has no visibility into work happening off its own dispatcher. Running the handler unconfined
     * keeps the whole request on the coroutine already suspended under the test scheduler,
     * eliminating the race. Scoped to fundWallet() tests only, since no other test in this file
     * combines a scripted RPC mock with a `delay()`-based poll.
     *
     * An answer of [respond], built from the request, goes before the one scripted in [responses].
     */
    private fun buildFundWalletMockServer(
        responses: List<String>,
        trailingResponse: String? = null,
        respond: ((index: Int, body: String) -> String?)? = null,
        onRequest: ((index: Int, body: String) -> Unit)? = null
    ): SorobanServer {
        var requestIndex = 0
        val engine = MockEngine(MockEngineConfig().apply {
            dispatcher = Dispatchers.Unconfined
            addHandler { request ->
                val index = requestIndex++
                val requestBody = request.body.toByteArray().decodeToString()
                onRequest?.invoke(index, requestBody)
                val body = respond?.invoke(index, requestBody)
                    ?: responses.getOrNull(index)
                    ?: trailingResponse
                    ?: error("Unexpected RPC request at index $index")
                respond(
                    content = ByteReadChannel(body),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            }
        })
        return SorobanServer("https://soroban-testnet.stellar.org", buildMockHttpClient(engine))
    }

    /** Builds a kit connected to [contractId], scripted by [responses] and [respond] via [buildFundWalletMockServer]. */
    private suspend fun createFundWalletKit(
        deployer: KeyPair,
        responses: List<String>,
        trailingResponse: String? = null,
        contractId: String = validContractAddress2,
        relayerClient: OZRelayerClient? = null,
        useUpgradedAuth: Boolean = true,
        onRequest: ((index: Int, body: String) -> Unit)? = null,
        deployerSigner: OZDeployerSigner? = null,
        respond: ((index: Int, body: String) -> String?)? = null
    ): OZSmartAccountKit {
        val kit = OZSmartAccountKit.createWithServer(
            config = buildSigningConfig(
                deployer,
                webauthnProvider = null,
                storage = InMemoryStorageAdapter(),
                useUpgradedAuth = useUpgradedAuth,
                deployerSigner = deployerSigner
            ),
            sorobanServer = buildFundWalletMockServer(responses, trailingResponse, respond, onRequest),
            relayerClient = relayerClient
        )
        kit.setConnectedState(credentialId, contractId)
        return kit
    }

    // ========================================================================
    // fundWallet() - Not Connected / Invalid Address Guards
    //
    // Both guards must fire before any HTTP call (Friendbot or RPC), so both the
    // RPC server and the Friendbot client fail the test if invoked.
    // ========================================================================

    @Test
    fun fundWallet_notConnected_throwsWithoutAnyHttpCall() = runTest {
        // The connection check precedes the network check, so a mainnet kit reports it too.
        for (network in listOf(Network.TESTNET, Network.PUBLIC)) {
            FriendBot.httpClientOverride = buildFriendbotFailingIfCalledClient()
            val kit = OZSmartAccountKit.createWithServer(
                buildConfig().copy(networkPassphrase = network.networkPassphrase),
                buildNoRpcMockServer()
            )

            val ex = assertFailsWith<WalletException.NotConnected> {
                kit.transactionOperations.fundWallet(nativeTokenContract = validContractAddress)
            }
            assertTrue(ex.message.contains("No wallet connected"), network.networkPassphrase)
        }
    }

    @Test
    fun fundWallet_nonTestnetPassphrase_throwsSubmissionFailedWithoutAnyRequest() = runTest {
        // Friendbot funds testnet accounts only, so mainnet and futurenet are refused before the
        // temporary account is created.
        for (network in listOf(Network.PUBLIC, Network.FUTURENET)) {
            val fundedAccounts = mutableListOf<String>()
            FriendBot.httpClientOverride = buildFriendbotSuccessClient(fundedAccounts)
            var rpcRequests = 0
            val kit = OZSmartAccountKit.createWithServer(
                buildConfig().copy(networkPassphrase = network.networkPassphrase),
                buildFundWalletMockServer(emptyList(), onRequest = { _, _ -> rpcRequests++ })
            )
            kit.setConnectedState(credentialId, validContractAddress2)

            val ex = assertFailsWith<TransactionException.SubmissionFailed> {
                kit.transactionOperations.fundWallet(nativeTokenContract = validContractAddress)
            }
            assertEquals(SmartAccountErrorCode.TRANSACTION_SUBMISSION_FAILED, ex.code)
            assertEquals("Transaction submission failed: fundWallet only works on testnet", ex.message)
            assertTrue(fundedAccounts.isEmpty(), "${network.networkPassphrase}: no Friendbot request")
            assertEquals(0, rpcRequests, "${network.networkPassphrase}: no RPC request")
        }
    }

    @Test
    fun fundWallet_invalidNativeTokenContract_gAddress_throwsBeforeAnyHttpCall() = runTest {
        FriendBot.httpClientOverride = buildFriendbotFailingIfCalledClient()
        val kit = createConnectedKit()

        val ex = assertFailsWith<ValidationException.InvalidAddress> {
            kit.transactionOperations.fundWallet(nativeTokenContract = validAccountAddress)
        }
        assertTrue(
            ex.message.contains("nativeTokenContract"),
            "Exception must name the invalid field; got: ${ex.message}"
        )
    }

    @Test
    fun fundWallet_invalidNativeTokenContract_malformedChecksum_throwsBeforeAnyHttpCall() = runTest {
        FriendBot.httpClientOverride = buildFriendbotFailingIfCalledClient()
        val kit = createConnectedKit()

        val ex = assertFailsWith<ValidationException.InvalidAddress> {
            kit.transactionOperations.fundWallet(nativeTokenContract = malformedContractAddress)
        }
        assertTrue(
            ex.message.contains("nativeTokenContract"),
            "Exception must name the invalid field; got: ${ex.message}"
        )
    }

    // ========================================================================
    // fundWallet() - Friendbot Funding Failure
    // ========================================================================

    @Test
    fun fundWallet_friendbotReturnsNonSuccessStatus_throwsSubmissionFailed() = runTest {
        FriendBot.httpClientOverride = buildFriendbotFailureClient()
        val kit = createConnectedKit()

        val ex = assertFailsWith<TransactionException.SubmissionFailed> {
            kit.transactionOperations.fundWallet(nativeTokenContract = validContractAddress)
        }
        assertTrue(ex.message.contains("Friendbot funding failed"))
    }

    // ========================================================================
    // fundWallet() - Temp Account Balance Query and Reserve Check
    //
    // Each of these reaches: Friendbot success, the RPC-visibility probe and the
    // temp account fetch, then fails on the balance simulation itself.
    // ========================================================================

    @Test
    fun fundWallet_balanceSimulationReturnsNonI128Value_throwsSubmissionFailed() = runTest {
        FriendBot.httpClientOverride = buildFriendbotSuccessClient()
        val deployer = KeyPair.random()
        val tempAccountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(KeyPair.random()).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val nonI128Balance = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(5u)).toXdrBase64(), sorobanData)

        val kit = createFundWalletKit(
            deployer = deployer,
            responses = listOf(
                tempAccountJson,
                tempAccountJson,
                nonI128Balance
            )
        )

        val ex = assertFailsWith<TransactionException.SubmissionFailed> {
            kit.transactionOperations.fundWallet(nativeTokenContract = validContractAddress)
        }
        assertTrue(ex.message.contains("Failed to query temp account balance"))
    }

    @Test
    fun fundWallet_balanceBelowReserve_throwsSubmissionFailed() = runTest {
        FriendBot.httpClientOverride = buildFriendbotSuccessClient()
        val deployer = KeyPair.random()
        val tempAccountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(KeyPair.random()).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        // 1 XLM funded, well below the 5 XLM reserve.
        val belowReserveBalance = simulateValueResponseJson(
            Scv.toInt128(BigInteger.fromLong(Util.STROOPS_PER_XLM)).toXdrBase64(),
            sorobanData
        )

        val kit = createFundWalletKit(
            deployer = deployer,
            responses = listOf(
                tempAccountJson,
                tempAccountJson,
                belowReserveBalance
            )
        )

        val ex = assertFailsWith<TransactionException.SubmissionFailed> {
            kit.transactionOperations.fundWallet(nativeTokenContract = validContractAddress)
        }
        assertTrue(ex.message.contains("Insufficient balance after Friendbot funding"))
    }

    @Test
    fun fundWallet_balanceExactlyAtReserve_throwsSubmissionFailed() = runTest {
        FriendBot.httpClientOverride = buildFriendbotSuccessClient()
        val deployer = KeyPair.random()
        val tempAccountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(KeyPair.random()).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        // The check is strictly "<=", so a balance exactly at the reserve must still fail:
        // funding the account and immediately draining it back to the reserve is not funding.
        val atReserveBalance = simulateValueResponseJson(
            Scv.toInt128(BigInteger.fromLong(friendbotReserveStroops)).toXdrBase64(),
            sorobanData
        )

        val kit = createFundWalletKit(
            deployer = deployer,
            responses = listOf(
                tempAccountJson,
                tempAccountJson,
                atReserveBalance
            )
        )

        val ex = assertFailsWith<TransactionException.SubmissionFailed> {
            kit.transactionOperations.fundWallet(nativeTokenContract = validContractAddress)
        }
        assertTrue(ex.message.contains("Insufficient balance after Friendbot funding"))
    }

    // ========================================================================
    // fundWallet() - Funding Transfer Simulation Failure
    // ========================================================================

    @Test
    fun fundWallet_fundingTransferSimulationFails_throwsSimulationFailed() = runTest {
        FriendBot.httpClientOverride = buildFriendbotSuccessClient()
        val deployer = KeyPair.random()
        val tempAccountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(KeyPair.random()).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val sufficientBalance = simulateValueResponseJson(
            Scv.toInt128(BigInteger.fromLong(1_000L * Util.STROOPS_PER_XLM)).toXdrBase64(),
            sorobanData
        )

        val kit = createFundWalletKit(
            deployer = deployer,
            responses = listOf(
                tempAccountJson,
                tempAccountJson,
                sufficientBalance,
                simulateErrorResponseJson("transfer trapped")
            )
        )

        val ex = assertFailsWith<TransactionException.SimulationFailed> {
            kit.transactionOperations.fundWallet(nativeTokenContract = validContractAddress)
        }
        assertTrue(ex.message.contains("Failed to simulate funding transfer"))
        assertTrue(ex.message.contains("transfer trapped"))
    }

    @Test
    fun fundWallet_reSimulationWithSignedAuthEntriesFails_throwsSimulationFailed() = runTest {
        // The re-simulation runs after the auth entries are signed and is what fixes the resource
        // fees, so its failure is reported separately from the first funding-transfer simulation.
        FriendBot.httpClientOverride = buildFriendbotSuccessClient()
        val deployer = KeyPair.random()
        val tempAccountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(KeyPair.random()).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val sufficientBalance = simulateValueResponseJson(
            Scv.toInt128(BigInteger.fromLong(1_000L * Util.STROOPS_PER_XLM)).toXdrBase64(),
            sorobanData
        )
        val transferSimulateJson = simulateAuthResponseJson(
            listOf(sourceAccountAuthEntry().toXdrBase64()),
            sorobanData
        )

        val kit = createFundWalletKit(
            deployer = deployer,
            responses = listOf(
                tempAccountJson,
                tempAccountJson,
                sufficientBalance,
                transferSimulateJson,
                latestLedgerResponseJson(latestLedgerSequence),
                tempAccountJson,
                simulateErrorResponseJson("resource limit exceeded")
            )
        )

        val ex = assertFailsWith<TransactionException.SimulationFailed> {
            kit.transactionOperations.fundWallet(nativeTokenContract = validContractAddress)
        }
        assertTrue(
            ex.message.contains("Re-simulation error") && ex.message.contains("resource limit exceeded"),
            "got: ${ex.message}"
        )
    }

    @Test
    fun fundWallet_fractionalTransferAmount_returnsTrimmedXlmString() = runTest {
        // 1006.25 XLM funded minus the 5 XLM reserve and the fee of 200 stroops leaves
        // 1001.24998 XLM, whose stroop remainder must be rendered without the trailing zeros of
        // the 7-decimal scale.
        FriendBot.httpClientOverride = buildFriendbotSuccessClient()
        val deployer = KeyPair.random()
        val tempAccountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(KeyPair.random()).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()

        val fundedBalanceStroops = 1_006L * Util.STROOPS_PER_XLM + 2_500_000L
        val balanceJson = simulateValueResponseJson(
            Scv.toInt128(BigInteger.fromLong(fundedBalanceStroops)).toXdrBase64(),
            sorobanData
        )
        val transferSimulateJson = simulateAuthResponseJson(
            listOf(sourceAccountAuthEntry().toXdrBase64()),
            sorobanData
        )
        val reSimulateJson = simulateAuthResponseJson(emptyList(), sorobanData)
        val txHash = "61b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val kit = createFundWalletKit(
            deployer = deployer,
            responses = listOf(
                tempAccountJson,
                tempAccountJson,
                balanceJson,
                transferSimulateJson,
                latestLedgerResponseJson(latestLedgerSequence),
                tempAccountJson,
                reSimulateJson,
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L)
        )

        assertEquals(
            "1001.24998",
            kit.transactionOperations.fundWallet(nativeTokenContract = validContractAddress)
        )
    }

    // ========================================================================
    // fundWallet() - Happy Path
    // ========================================================================

    @Test
    fun fundWallet_happyPath_returnsFundedXlmAmount() = runTest {
        FriendBot.httpClientOverride = buildFriendbotSuccessClient()
        val deployer = KeyPair.random()
        val tempAccountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(KeyPair.random()).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()

        // 5 XLM are held back as reserve and 200 stroops for the fee -> exactly 1000 XLM transferred.
        val fundedBalanceStroops = 1_005L * Util.STROOPS_PER_XLM + 200L
        val balanceJson = simulateValueResponseJson(
            Scv.toInt128(BigInteger.fromLong(fundedBalanceStroops)).toXdrBase64(),
            sorobanData
        )
        // The temp account is a classic keypair, not the smart account, so the auth entry
        // simulation reports source_account (Void) credentials -- the same shape
        // convertAndSignAuthEntries() converts to a signed ADDRESS_V2 credential.
        val transferSimulateJson = simulateAuthResponseJson(
            listOf(sourceAccountAuthEntry().toXdrBase64()),
            sorobanData
        )
        val reSimulateJson = simulateAuthResponseJson(emptyList(), sorobanData)
        val txHash = "91b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val kit = createFundWalletKit(
            deployer = deployer,
            responses = listOf(
                tempAccountJson,
                tempAccountJson,
                balanceJson,
                transferSimulateJson,
                latestLedgerResponseJson(latestLedgerSequence),
                tempAccountJson,
                reSimulateJson,
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L)
        )

        assertEquals("1000", kit.transactionOperations.fundWallet(nativeTokenContract = validContractAddress))
    }

    // ========================================================================
    // fundWallet() - Fee of the Transfer
    //
    // The temporary account pays the fee before the transfer runs, so the amount leaves out the
    // inclusion fee and the resource fee of the first simulation, in the call and in the
    // authorization entries that carry it.
    // ========================================================================

    /** The transfer call carried by a simulate or send request [body]. */
    private fun transferCallOf(body: String): InvokeContractArgsXdr =
        assertIs<HostFunctionXdr.InvokeContract>(submittedHostFunction(body)).value

    private fun transferAmountOf(call: InvokeContractArgsXdr): BigInteger = Scv.fromInt128(call.args[2])

    /** A source-account entry that authorizes [call] as its root invocation, with [subInvocations]. */
    private fun sourceAccountEntryFor(
        call: InvokeContractArgsXdr,
        subInvocations: List<SorobanAuthorizedInvocationXdr> = emptyList()
    ) = SorobanAuthorizationEntryXdr(
        credentials = SorobanCredentialsXdr.Void,
        rootInvocation = SorobanAuthorizedInvocationXdr(SorobanAuthorizedFunctionXdr.ContractFn(call), subInvocations)
    )

    @Test
    fun fundWallet_feeAboveReserve_transfersBalanceLessReserveAndFee() = runTest {
        val bodies = mutableListOf<String>()
        val kit = createFundingKit(
            onRequest = { _, body -> bodies.add(body) },
            balanceStroops = 10_000L * Util.STROOPS_PER_XLM,
            transferFee = 166_459_000L,
            reSimFee = 166_500_000L,
            callAuth = { call ->
                assertEquals(
                    BigInteger.fromLong(99_950_000_000L), transferAmountOf(call),
                    "the first simulation carries the balance less the reserve"
                )
                listOf(sourceAccountEntryFor(call))
            }
        )

        // 10,000 XLM less 5 XLM, 16.6459 XLM resource fee and 100 stroops inclusion fee.
        assertEquals("9978.35409", kit.transactionOperations.fundWallet(validContractAddress))

        val body = sendBody(bodies)
        val call = transferCallOf(body)
        assertEquals(BigInteger.fromLong(99_783_540_900L), transferAmountOf(call), "the transferred stroops")
        assertEquals(
            AbstractTransaction.MIN_BASE_FEE + 166_500_000L,
            submittedTransaction(body).fee,
            "the fee is the base fee plus the re-simulated resource fee"
        )

        val entry = submittedAuthEntries(body).single()
        assertContentEquals(
            invocationXdr(sourceAccountEntryFor(call).rootInvocation),
            invocationXdr(entry.rootInvocation),
            "the authorization entry carries the submitted call"
        )
        val (publicKey, signature) = ed25519SignatureFields(
            assertIs<SorobanCredentialsXdr.AddressV2>(entry.credentials).value.signature
        )
        val payloadHash = SmartAccountAuth.buildAuthPayloadHash(
            entry = entry,
            expirationLedger = expirationLedger,
            networkPassphrase = Network.TESTNET.networkPassphrase
        )
        assertTrue(
            KeyPair.fromPublicKey(publicKey).verify(payloadHash, signature),
            "the signature covers the entry with the submitted amount"
        )
    }

    @Test
    fun fundWallet_balanceAtReservePlusFee_refusedAndOneStroopMoreIsTransferred() = runTest {
        val resourceFee = 166_459_000L
        val keptBack = friendbotReserveStroops + AbstractTransaction.MIN_BASE_FEE + resourceFee
        suspend fun fundingKit(balanceStroops: Long, bodies: MutableList<String>) = createFundingKit(
            onRequest = { _, body -> bodies.add(body) },
            balanceStroops = balanceStroops,
            transferFee = resourceFee,
            reSimFee = resourceFee,
            callAuth = { listOf(sourceAccountEntryFor(it)) }
        )

        val refusedBodies = mutableListOf<String>()
        val ex = assertFailsWith<TransactionException.SubmissionFailed> {
            fundingKit(keptBack, refusedBodies).transactionOperations.fundWallet(validContractAddress)
        }
        assertEquals("Transaction submission failed: Insufficient balance after Friendbot funding", ex.message)
        assertEquals(
            listOf("getLedgerEntries", "getLedgerEntries", "simulateTransaction", "simulateTransaction"),
            refusedBodies.map { rpcMethodOf(it) },
            "the refusal follows the first transfer simulation, before signing, re-simulation and send"
        )

        val bodies = mutableListOf<String>()
        assertEquals(
            "0.0000001",
            fundingKit(keptBack + 1L, bodies).transactionOperations.fundWallet(validContractAddress)
        )
        assertEquals(BigInteger.ONE, transferAmountOf(transferCallOf(sendBody(bodies))))
    }

    @Test
    fun fundWallet_onlyEntriesOfTheSimulatedCall_carryTheFinalCall() = runTest {
        // Beside the entry of the simulated call, one entry authorizes another amount and one the
        // simulated call together with a sub-invocation.
        var otherEntries = emptyList<SorobanAuthorizationEntryXdr>()
        val bodies = mutableListOf<String>()
        val kit = createFundingKit(
            onRequest = { _, body -> bodies.add(body) },
            callAuth = { call ->
                val otherAmount = call.copy(args = call.args.dropLast(1) + Scv.toInt128(BigInteger.ONE))
                otherEntries = listOf(
                    sourceAccountEntryFor(otherAmount),
                    sourceAccountEntryFor(call, listOf(sourceAccountAuthEntry().rootInvocation))
                )
                listOf(sourceAccountEntryFor(call)) + otherEntries
            }
        )

        assertEquals(fundedAmount, kit.transactionOperations.fundWallet(validContractAddress))

        val body = sendBody(bodies)
        val expected = listOf(sourceAccountEntryFor(transferCallOf(body))) + otherEntries
        val submitted = submittedAuthEntries(body)
        assertEquals(expected.size, submitted.size)
        for ((index, entry) in expected.withIndex()) {
            assertContentEquals(
                invocationXdr(entry.rootInvocation), invocationXdr(submitted[index].rootInvocation), "entry $index"
            )
        }
    }

    // ========================================================================
    // fundWallet() - Auth-Entry Conversion and Re-Signing
    //
    // The funding simulation normally reports source_account (Void) credentials, which are
    // converted to fresh ADDRESS_V2 credentials carrying the temp account address and signed
    // over the address-bound WITH_ADDRESS preimage. An entry that already carries address
    // credentials takes the other branch: the credential arm, address and nonce are preserved
    // and only the expiration and signature are replaced.
    // ========================================================================

    @Test
    fun fundWallet_sourceAccountAuthEntry_convertsToSignedAddressV2Credential() = runTest {
        FriendBot.httpClientOverride = buildFriendbotSuccessClient()
        val deployer = KeyPair.random()
        val tempAccountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(KeyPair.random()).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()

        val balanceJson = simulateValueResponseJson(
            Scv.toInt128(BigInteger.fromLong(1_005L * Util.STROOPS_PER_XLM)).toXdrBase64(),
            sorobanData
        )
        val sourceEntry = sourceAccountAuthEntry()
        val transferSimulateJson = simulateAuthResponseJson(
            listOf(sourceEntry.toXdrBase64()),
            sorobanData
        )
        val reSimulateJson = simulateAuthResponseJson(emptyList(), sorobanData)
        val txHash = "41b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        var sendBody: String? = null
        val kit = createFundWalletKit(
            deployer = deployer,
            responses = listOf(
                tempAccountJson,
                tempAccountJson,
                balanceJson,
                transferSimulateJson,
                latestLedgerResponseJson(latestLedgerSequence),
                tempAccountJson,
                reSimulateJson,
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            onRequest = { _, body -> if (rpcMethodOf(body) == "sendTransaction") sendBody = body }
        )

        assertEquals(fundedAmount, kit.transactionOperations.fundWallet(nativeTokenContract = validContractAddress))

        val submitted = submittedAuthEntries(assertNotNull(sendBody)).single()
        val credentials = assertIs<SorobanCredentialsXdr.AddressV2>(
            submitted.credentials,
            "the converted entry must carry ADDRESS_V2 credentials"
        ).value
        assertEquals(
            expirationLedger,
            credentials.signatureExpirationLedger.value,
            "the signature expiration is the current ledger plus one hour"
        )

        val (publicKey, signature) = ed25519SignatureFields(credentials.signature)
        assertEquals(
            KeyPair.fromPublicKey(publicKey).getAccountId(),
            Address.fromSCAddress(credentials.address).toString(),
            "the credential address must be the temp account that signed the entry"
        )

        // Ground-truth address-bound preimage, constructed independently of the
        // SDK's hash helper: networkID, nonce, signatureExpirationLedger, address,
        // invocation under ENVELOPE_TYPE_SOROBAN_AUTHORIZATION_WITH_ADDRESS.
        val networkId = getSha256Crypto().hash(Network.TESTNET.networkPassphrase.encodeToByteArray())
        val preimage = HashIDPreimageXdr.SorobanAuthorizationWithAddress(
            HashIDPreimageSorobanAuthorizationWithAddressXdr(
                networkId = HashXdr(networkId),
                nonce = credentials.nonce,
                signatureExpirationLedger = credentials.signatureExpirationLedger,
                address = credentials.address,
                invocation = sourceEntry.rootInvocation
            )
        )
        val writer = XdrWriter()
        preimage.encode(writer)
        val payloadHash = getSha256Crypto().hash(writer.toByteArray())
        assertTrue(
            KeyPair.fromPublicKey(publicKey).verify(payloadHash, signature),
            "the signature must verify over the WITH_ADDRESS preimage carrying the temp account address"
        )
    }

    @Test
    fun fundWallet_useUpgradedAuthDisabled_convertsToSignedLegacyAddressCredential() = runTest {
        // With config.useUpgradedAuth = false the conversion produces the legacy ADDRESS arm,
        // whose signature covers the ENVELOPE_TYPE_SOROBAN_AUTHORIZATION preimage. The temp
        // account address still goes into the credential; the legacy preimage just omits it.
        FriendBot.httpClientOverride = buildFriendbotSuccessClient()
        val deployer = KeyPair.random()
        val tempAccountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(KeyPair.random()).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()

        val balanceJson = simulateValueResponseJson(
            Scv.toInt128(BigInteger.fromLong(1_005L * Util.STROOPS_PER_XLM)).toXdrBase64(),
            sorobanData
        )
        val sourceEntry = sourceAccountAuthEntry()
        val transferSimulateJson = simulateAuthResponseJson(
            listOf(sourceEntry.toXdrBase64()),
            sorobanData
        )
        val reSimulateJson = simulateAuthResponseJson(emptyList(), sorobanData)
        val txHash = "71b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        var sendBody: String? = null
        val requestBodies = mutableListOf<String>()
        val kit = createFundWalletKit(
            deployer = deployer,
            responses = listOf(
                tempAccountJson,
                tempAccountJson,
                balanceJson,
                transferSimulateJson,
                latestLedgerResponseJson(latestLedgerSequence),
                tempAccountJson,
                reSimulateJson,
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            useUpgradedAuth = false,
            onRequest = { _, body ->
                requestBodies.add(body)
                if (rpcMethodOf(body) == "sendTransaction") sendBody = body
            }
        )

        assertEquals(fundedAmount, kit.transactionOperations.fundWallet(nativeTokenContract = validContractAddress))

        assertEquals(
            listOf(false, false, false),
            simulateUpgradedAuthFlags(requestBodies),
            "the balance query, the funding simulation and the re-simulation must all ask for legacy entries"
        )

        val submitted = submittedAuthEntries(assertNotNull(sendBody)).single()
        val credentials = assertIs<SorobanCredentialsXdr.Address>(
            submitted.credentials,
            "with the opt-out the converted entry must carry the legacy ADDRESS credentials"
        ).value
        assertEquals(
            expirationLedger,
            credentials.signatureExpirationLedger.value,
            "the signature expiration is the current ledger plus one hour"
        )

        val (publicKey, signature) = ed25519SignatureFields(credentials.signature)
        assertEquals(
            KeyPair.fromPublicKey(publicKey).getAccountId(),
            Address.fromSCAddress(credentials.address).toString(),
            "the credential address must be the temp account that signed the entry"
        )

        // Ground-truth legacy preimage, constructed independently of the SDK's hash helper:
        // networkID, nonce, signatureExpirationLedger and invocation under
        // ENVELOPE_TYPE_SOROBAN_AUTHORIZATION, with no address field.
        val networkId = getSha256Crypto().hash(Network.TESTNET.networkPassphrase.encodeToByteArray())
        val preimage = HashIDPreimageXdr.SorobanAuthorization(
            HashIDPreimageSorobanAuthorizationXdr(
                networkId = HashXdr(networkId),
                nonce = credentials.nonce,
                signatureExpirationLedger = credentials.signatureExpirationLedger,
                invocation = sourceEntry.rootInvocation
            )
        )
        val writer = XdrWriter()
        preimage.encode(writer)
        val payloadHash = getSha256Crypto().hash(writer.toByteArray())
        assertTrue(
            KeyPair.fromPublicKey(publicKey).verify(payloadHash, signature),
            "the signature must verify over the legacy SorobanAuthorization preimage"
        )

        // The address-bound preimage is what the upgraded arm signs; it must not verify here,
        // so a conversion that ignored the opt-out cannot pass the assertion above by accident.
        val withAddressWriter = XdrWriter()
        HashIDPreimageXdr.SorobanAuthorizationWithAddress(
            HashIDPreimageSorobanAuthorizationWithAddressXdr(
                networkId = HashXdr(networkId),
                nonce = credentials.nonce,
                signatureExpirationLedger = credentials.signatureExpirationLedger,
                address = credentials.address,
                invocation = sourceEntry.rootInvocation
            )
        ).encode(withAddressWriter)
        assertFalse(
            KeyPair.fromPublicKey(publicKey).verify(
                getSha256Crypto().hash(withAddressWriter.toByteArray()),
                signature
            ),
            "the legacy signature must not cover the address-bound preimage"
        )
    }

    @Test
    fun fundWallet_addressCredentialAuthEntry_reSignsPreservingAddressAndNonce() = runTest {
        FriendBot.httpClientOverride = buildFriendbotSuccessClient()
        val deployer = KeyPair.random()
        val tempAccountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(KeyPair.random()).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()

        val balanceJson = simulateValueResponseJson(
            Scv.toInt128(BigInteger.fromLong(1_005L * Util.STROOPS_PER_XLM)).toXdrBase64(),
            sorobanData
        )
        // buildAuthEntry carries Address credentials with nonce 12345 and an unsigned (Void)
        // signature, which is the shape the re-signing branch has to update in place.
        val addressAuthEntry = buildAuthEntry(validContractAddress2)
        val transferSimulateJson = simulateAuthResponseJson(
            listOf(addressAuthEntry.toXdrBase64()),
            sorobanData
        )
        val reSimulateJson = simulateAuthResponseJson(emptyList(), sorobanData)
        val txHash = "51b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        var sendBody: String? = null
        val kit = createFundWalletKit(
            deployer = deployer,
            responses = listOf(
                tempAccountJson,
                tempAccountJson,
                balanceJson,
                transferSimulateJson,
                latestLedgerResponseJson(latestLedgerSequence),
                tempAccountJson,
                reSimulateJson,
                sendTransactionResponseJson("PENDING", hash = txHash)
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            onRequest = { _, body -> if (rpcMethodOf(body) == "sendTransaction") sendBody = body }
        )

        assertEquals(fundedAmount, kit.transactionOperations.fundWallet(nativeTokenContract = validContractAddress))

        val submitted = submittedAuthEntries(assertNotNull(sendBody)).single()
        val credentials = assertIs<SorobanCredentialsXdr.Address>(submitted.credentials).value
        assertEquals(
            validContractAddress2,
            Address.fromSCAddress(credentials.address).toString(),
            "the existing credential address is preserved rather than replaced by the temp account"
        )
        assertEquals(12345L, credentials.nonce.value, "the existing nonce is preserved")
        assertEquals(
            expirationLedger,
            credentials.signatureExpirationLedger.value,
            "the signature expiration is refreshed to the current ledger plus one hour"
        )

        val (publicKey, signature) = ed25519SignatureFields(credentials.signature)
        val payloadHash = SmartAccountAuth.buildAuthPayloadHash(
            entry = addressAuthEntry,
            expirationLedger = expirationLedger,
            networkPassphrase = Network.TESTNET.networkPassphrase
        )
        assertTrue(
            KeyPair.fromPublicKey(publicKey).verify(payloadHash, signature),
            "the entry must be signed by the advertised public key over the refreshed payload hash"
        )
    }

    // ========================================================================
    // Transaction Source
    //
    // Simulations run from a placeholder source. A relayer that builds the envelope gets a
    // re-simulation from the deployer without an account request; on the RPC route and in
    // relayer Mode 2 the deployer is the fetched, signing source. The shared default deployer,
    // whose key is public, never becomes that source.
    // ========================================================================

    /** The refusal [opening], with the advice for a call with or without [sourceAccountAuth] entries. */
    private fun envelopeRefusal(opening: String, sourceAccountAuth: Boolean) =
        "Transaction submission failed: $opening " + if (sourceAccountAuth) {
            "This call needs the deployer's source-account authorization, which a relayer cannot replace: " +
                "set a `deployerKeypair` with its secret key."
        } else {
            "Configure a `relayerUrl` and submit through the relayer."
        }

    private fun sharedDeployerRefusal(shared: KeyPair, sourceAccountAuth: Boolean) = envelopeRefusal(
        "The shared default deployer ${shared.getAccountId()} must never be a transaction source or fee payer " +
            "because its signing key is public.",
        sourceAccountAuth
    )

    private fun keylessDeployerRefusal(accountId: String, sourceAccountAuth: Boolean) = envelopeRefusal(
        "The deployer $accountId holds no secret key, so it cannot sign a transaction envelope.",
        sourceAccountAuth
    )

    /** A deployer configuration that never sources an envelope: [keypair] alone, or behind [signer]. */
    private class RefusedDeployer(
        val name: String,
        val keypair: KeyPair,
        val signer: OZDeployerSigner?,
        val refusal: (sourceAccountAuth: Boolean) -> String
    )

    private suspend fun refusedDeployers(): List<RefusedDeployer> {
        val shared = OZSmartAccountConfig.createDefaultDeployer()
        val signerKey = KeyPair.random()
        val publicOnly = KeyPair.fromAccountId(KeyPair.random().getAccountId())
        return listOf(
            RefusedDeployer("shared", shared, null) { sharedDeployerRefusal(shared, it) },
            RefusedDeployer("deployerSigner", signerKey, KeyPairDeployerSigner(signerKey)) {
                envelopeRefusal(
                    "The `deployerSigner` deployer ${signerKey.getAccountId()} must never be a transaction source or " +
                        "fee payer because it only signs deployment authorizations.",
                    it
                )
            },
            RefusedDeployer("public-only", publicOnly, null) { keylessDeployerRefusal(publicOnly.getAccountId(), it) }
        )
    }

    private val selectedPasskey
        get() = listOf(SelectedSigner.Passkey(credentialId, credentialIdBytes, storedPublicKey + credentialIdBytes))

    /** Submits a call of the connected wallet through submit(), or through submitWithMultipleSigners() if [multiple]. */
    private suspend fun submitWalletCall(
        kit: OZSmartAccountKit,
        multiple: Boolean,
        forceMethod: SubmissionMethod? = null
    ): TransactionResult {
        val hostFunction = stubHostFunction(validContractAddress)
        val resolve: ResolveContextRuleIds = { _, _ -> listOf(0u) }
        return if (multiple) {
            kit.multiSignerManager.submitWithMultipleSigners(hostFunction, selectedPasskey, forceMethod, resolve)
        } else {
            kit.transactionOperations.submit(hostFunction, emptyList(), forceMethod, resolve)
        }
    }

    @Test
    fun sharedDeployerOnRpcRoute_everyEntryPointRefusedBeforePromptOrRequest() = runTest {
        val token = validContractAddress
        val recipient = validAccountAddress
        val entryPoints = listOf<Pair<String, suspend (OZSmartAccountKit, SubmissionMethod?) -> Unit>>(
            "transfer" to { kit, m -> kit.transactionOperations.transfer(token, recipient, "1", 7, m) },
            "transfer without decimals" to { kit, m -> kit.transactionOperations.transfer(token, recipient, "1", forceMethod = m) },
            "contractCall" to { kit, m -> kit.transactionOperations.contractCall(token, "increment", forceMethod = m) },
            "adminContractCall" to { kit, m -> kit.transactionOperations.adminContractCall(token, "increment", forceMethod = m) },
            "executeAndSubmit" to { kit, m -> kit.transactionOperations.executeAndSubmit(token, "increment", forceMethod = m) },
            "submit" to { kit, m -> kit.transactionOperations.submit(stubHostFunction(token), emptyList(), m) },
            "addNewPasskeySigner" to { kit, m -> kit.signerManager.addNewPasskeySigner(0u, "user", forceMethod = m) },
            "removeSigner" to { kit, m -> kit.signerManager.removeSigner(0u, DelegatedSigner(recipient), forceMethod = m) },
            "removePolicy" to { kit, m -> kit.policyManager.removePolicy(0u, token, forceMethod = m) },
            "updateName" to { kit, m -> kit.contextRuleManager.updateName(0u, "renamed", forceMethod = m) },
            "multiSignerTransfer without decimals" to { kit, m ->
                kit.multiSignerManager.multiSignerTransfer(token, recipient, "1", selectedSigners = selectedPasskey, forceMethod = m)
            },
            "multiSignerContractCall" to { kit, m ->
                kit.multiSignerManager.multiSignerContractCall(token, "increment", selectedSigners = selectedPasskey, forceMethod = m)
            },
            "multiSignerAdminContractCall" to { kit, m ->
                kit.multiSignerManager.multiSignerAdminContractCall(token, "increment", selectedSigners = selectedPasskey, forceMethod = m)
            },
            "multiSignerExecuteAndSubmit" to { kit, m ->
                kit.multiSignerManager.multiSignerExecuteAndSubmit(token, "increment", selectedSigners = selectedPasskey, forceMethod = m)
            },
            "submitWithMultipleSigners" to { kit, m ->
                kit.multiSignerManager.submitWithMultipleSigners(stubHostFunction(token), selectedPasskey, m)
            },
            "addPasskey" to { kit, m ->
                kit.signerManager.addPasskey(0u, MockWebAuthnProvider.testPublicKey(), MockWebAuthnProvider.testCredentialId(), forceMethod = m)
            },
            "addDelegated" to { kit, m -> kit.signerManager.addDelegated(0u, recipient, forceMethod = m) },
            "addEd25519" to { kit, m -> kit.signerManager.addEd25519(0u, token, ByteArray(32), forceMethod = m) },
            "removeSigner by id" to { kit, m -> kit.signerManager.removeSigner(0u, 1u, forceMethod = m) },
            "addSimpleThreshold" to { kit, m -> kit.policyManager.addSimpleThreshold(0u, token, 1u, forceMethod = m) },
            "addWeightedThreshold" to { kit, m ->
                kit.policyManager.addWeightedThreshold(0u, token, mapOf(DelegatedSigner(recipient) to 1u), 1u, forceMethod = m)
            },
            "addSpendingLimit" to { kit, m -> kit.policyManager.addSpendingLimit(0u, token, "1", 10u, forceMethod = m) },
            "removePolicy by id" to { kit, m -> kit.policyManager.removePolicy(0u, 1u, forceMethod = m) },
            "addPolicy raw" to { kit, m -> kit.policyManager.addPolicy(0u, token, Scv.toVoid(), forceMethod = m) },
            "addPolicy params" to { kit, m ->
                kit.policyManager.addPolicy(0u, token, PolicyInstallParams.SimpleThreshold(1u), forceMethod = m)
            },
            "addContextRule" to { kit, m ->
                kit.contextRuleManager.addContextRule(
                    ContextRuleType.Default, "rule", signers = listOf(DelegatedSigner(recipient)), forceMethod = m
                )
            },
            "updateValidUntil" to { kit, m -> kit.contextRuleManager.updateValidUntil(0u, null, forceMethod = m) },
            "removeContextRule" to { kit, m -> kit.contextRuleManager.removeContextRule(0u, forceMethod = m) }
        )
        val routes = listOf(
            Triple("RPC forced with a relayer", true, SubmissionMethod.RPC),
            Triple("no relayer", false, null),
            Triple("relayer forced without a relayer", false, SubmissionMethod.RELAYER)
        )
        val failures = mutableListOf<String>()
        for (deployer in refusedDeployers()) for ((route, withRelayer, forceMethod) in routes) {
            for ((name, call) in entryPoints) {
                val relayer = if (withRelayer) MockRelayer(relayerSuccessJson(submittedTxHash)) else null
                val provider = passkeyProvider()
                var requests = 0
                val kit = createSigningKit(
                    deployer.keypair, emptyList(), webauthnProvider = provider, withStoredCredential = true,
                    relayerClient = relayer?.client, onRequest = { _, _ -> requests++ }, deployerSigner = deployer.signer
                )
                val thrown = runCatching { call(kit, forceMethod) }.exceptionOrNull()
                val refused = thrown is TransactionException.SubmissionFailed && thrown.message == deployer.refusal(false)
                val untouched = requests == 0 && provider.authenticateCallCount == 0 && provider.registerCallCount == 0 &&
                    relayer?.requestBodies.isNullOrEmpty()
                if (!refused || !untouched) failures.add("${deployer.name}, $route, $name: $thrown, $requests requests")
                kit.close()
            }
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun sharedDeployerOnRpcRoute_localInputErrorsComeBeforeTheRefusal() = runTest {
        val shared = OZSmartAccountConfig.createDefaultDeployer()
        val token = validContractAddress
        val recipient = validAccountAddress
        val withoutKeyData = listOf(SelectedSigner.Passkey(credentialId, credentialIdBytes))
        val malformedVerifier = listOf(SelectedSigner.Ed25519("not-a-contract", ByteArray(32)))
        val cases = mutableListOf<Triple<String, KClass<out ValidationException>, suspend (OZSmartAccountKit) -> Unit>>()
        for (decimals in listOf(null, 7)) {
            cases += Triple("transfer of zero, decimals=$decimals", ValidationException.InvalidAmount::class) {
                it.transactionOperations.transfer(token, recipient, "0", decimals)
            }
            cases += Triple("transfer to a malformed token, decimals=$decimals", ValidationException.InvalidAddress::class) {
                it.transactionOperations.transfer("not-a-contract", recipient, "1", decimals)
            }
            cases += Triple("multiSignerTransfer of zero, decimals=$decimals", ValidationException.InvalidAmount::class) {
                it.multiSignerManager.multiSignerTransfer(token, recipient, "0", decimals, selectedPasskey)
            }
            cases += Triple("multiSignerTransfer to a malformed token, decimals=$decimals", ValidationException.InvalidAddress::class) {
                it.multiSignerManager.multiSignerTransfer("not-a-contract", recipient, "1", decimals, selectedPasskey)
            }
            for ((signers, kind) in listOf(withoutKeyData to "passkey without keyData", malformedVerifier to "malformed verifier")) {
                cases += Triple("multiSignerTransfer with a $kind, decimals=$decimals", ValidationException.InvalidInput::class) {
                    it.multiSignerManager.multiSignerTransfer(token, recipient, "1", decimals, signers)
                }
            }
        }
        cases += Triple("multiSignerContractCall with a passkey without keyData", ValidationException.InvalidInput::class) {
            it.multiSignerManager.multiSignerContractCall(token, "increment", selectedSigners = withoutKeyData)
        }
        cases += Triple("addNewPasskeySigner with a malformed verifier", ValidationException.InvalidInput::class) {
            it.signerManager.addNewPasskeySigner(0u, "user", malformedVerifier)
        }
        cases += Triple("removeSigner with a passkey without keyData", ValidationException.InvalidInput::class) {
            it.signerManager.removeSigner(0u, DelegatedSigner(recipient), withoutKeyData)
        }
        cases += Triple("removePolicy with a malformed verifier", ValidationException.InvalidInput::class) {
            it.policyManager.removePolicy(0u, token, malformedVerifier)
        }
        val failures = mutableListOf<String>()
        for ((name, expected, call) in cases) {
            val provider = passkeyProvider()
            var requests = 0
            val kit = createSigningKit(
                shared, emptyList(), webauthnProvider = provider, withStoredCredential = true, onRequest = { _, _ -> requests++ }
            )
            val thrown = runCatching { call(kit) }.exceptionOrNull()
            val untouched = requests == 0 && provider.authenticateCallCount == 0 && provider.registerCallCount == 0
            if (!expected.isInstance(thrown) || !untouched) failures.add("$name: $thrown, $requests requests")
            kit.close()
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun headlessKit_singlePasskeyEntryPoints_throwHeadlessConnectionBeforeRefusalRequestOrPrompt() = runTest {
        val entryPoints = listOf<Pair<String, suspend (OZSmartAccountKit, SubmissionMethod?) -> Unit>>(
            "transfer without decimals" to { kit, m ->
                kit.transactionOperations.transfer(validContractAddress, validAccountAddress, "1", forceMethod = m)
            },
            "transfer with decimals" to { kit, m ->
                kit.transactionOperations.transfer(validContractAddress, validAccountAddress, "1", 7, m)
            },
            "addNewPasskeySigner" to { kit, m -> kit.signerManager.addNewPasskeySigner(0u, "user", forceMethod = m) },
            "removeSigner" to { kit, m ->
                kit.signerManager.removeSigner(0u, DelegatedSigner(validAccountAddress), forceMethod = m)
            },
            "removePolicy" to { kit, m -> kit.policyManager.removePolicy(0u, validContractAddress, forceMethod = m) }
        )
        val routes = listOf(
            Triple("forced RPC", true, SubmissionMethod.RPC),
            Triple("no relayer", false, null),
            Triple("forced relayer without relayer", false, SubmissionMethod.RELAYER),
            Triple("relayer", true, null)
        )
        val failures = mutableListOf<String>()
        for ((route, withRelayer, forceMethod) in routes) {
            for ((name, call) in entryPoints) {
                val provider = passkeyProvider()
                val relayer = if (withRelayer) MockRelayer(relayerSuccessJson(submittedTxHash)) else null
                var requests = 0
                val kit = createSigningKit(
                    OZSmartAccountConfig.createDefaultDeployer(), emptyList(),
                    webauthnProvider = provider, connectedCredentialId = null,
                    relayerClient = relayer?.client, onRequest = { _, _ -> requests++ }
                )
                val thrown = runCatching { call(kit, forceMethod) }.exceptionOrNull()
                if (thrown !is WalletException.HeadlessConnection || requests != 0 || provider.registerCallCount != 0) {
                    failures.add("$route/$name: $thrown, $requests requests, ${provider.registerCallCount} registrations")
                }
                kit.close()
            }
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun earlySignerValidation_keepsTheCallerCancellationOfAWalletAdapter() = runTest {
        val signers = listOf(SelectedSigner.Wallet(validAccountAddress))
        val calls = listOf<Pair<String, suspend (OZSmartAccountKit) -> Unit>>(
            "multiSignerTransfer without decimals" to {
                it.multiSignerManager.multiSignerTransfer(validContractAddress, validAccountAddress, "1", selectedSigners = signers)
            },
            "addNewPasskeySigner" to { it.signerManager.addNewPasskeySigner(0u, "user", signers) },
            "removeSigner" to { it.signerManager.removeSigner(0u, DelegatedSigner(validAccountAddress), signers) },
            "removePolicy" to { it.policyManager.removePolicy(0u, validContractAddress, signers) }
        )
        val failures = mutableListOf<String>()
        for ((name, call) in calls) {
            var cancel: () -> Unit = {}
            val adapter = object : ExternalWalletAdapter {
                override suspend fun connect(): ConnectedWallet? = null
                override suspend fun disconnect() {}
                override fun getConnectedWallets(): List<ConnectedWallet> = emptyList()
                override fun canSignFor(address: String): Boolean {
                    cancel()
                    return true
                }
                override suspend fun signAuthEntry(preimageXdr: String, options: SignAuthEntryOptions?): SignAuthEntryResult =
                    error("The validation must stop before signing")
            }
            val config = buildSigningConfig(KeyPair.random(), passkeyProvider(), InMemoryStorageAdapter())
            val kit = OZSmartAccountKit.createWithServer(config.copy(externalWallet = adapter), buildNoRpcMockServer())
            kit.setConnectedState(credentialId, validContractAddress2)
            try {
                assertCallerCancellation { cancelCall ->
                    cancel = cancelCall
                    call(kit)
                }
            } catch (e: AssertionError) {
                failures.add("$name: ${e.message}")
            } finally {
                kit.close()
            }
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun forcedRelayerWithoutRelayer_customDeployerWithoutAccount_throwsRoutingErrorWithoutAccountRequest() = runTest {
        // Both relayer modes take the routing error: a missing relayer makes any envelope source moot.
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val walletEntry = buildAuthEntry(validContractAddress2)
        for (entries in listOf(listOf(walletEntry), listOf(sourceAccountAuthEntry(), walletEntry))) {
            for (multiple in listOf(false, true)) {
                val case = "${entries.size} entries, multiple=$multiple"
                val simulation = simulateAuthResponseJson(entries.map { it.toXdrBase64() }, sorobanData)
                val methods = mutableListOf<String>()
                val kit = createSigningKit(
                    KeyPair.random(),
                    listOf(
                        simulation,
                        walletInstanceResponse(v08Executable),
                        simulateValueResponseJson(Scv.toUint32(0u).toXdrBase64(), sorobanData),
                        simulation
                    ),
                    webauthnProvider = passkeyProvider(),
                    withStoredCredential = true,
                    acceptedWasmHashes = listOf(defaultTestWasmHash, v08WasmHash),
                    onRequest = { _, body -> methods.add(rpcMethodOf(body)) }
                )

                val ex = assertFailsWith<TransactionException.SubmissionFailed>(case) {
                    submitWalletCall(kit, multiple, SubmissionMethod.RELAYER)
                }
                assertEquals("Transaction submission failed: Relayer is not configured", ex.message, case)
                assertEquals(
                    listOf("simulateTransaction", "getLedgerEntries", "simulateTransaction", "simulateTransaction"),
                    methods,
                    "$case: no account request"
                )
                kit.close()
            }
        }
    }

    @Test
    fun relayerRoute_withoutSourceAccountEntry_reSimulatesFromTheDeployerWithoutAccountRequest() = runTest {
        // The script answers no account request, so neither deployer account exists.
        val placeholder = SACClient.READ_ONLY_SOURCE_ACCOUNT_ID to 1L
        val signerKey = KeyPair.random()
        val deployers = listOf(OZSmartAccountConfig.createDefaultDeployer() to null, KeyPair.random() to null,
            signerKey to KeyPairDeployerSigner(signerKey))
        for ((deployer, signer) in deployers) {
            for (multiple in listOf(false, true)) {
                val case = "deployer ${deployer.getAccountId()}, signer=${signer != null}, multiple=$multiple"
                val relayer = MockRelayer(relayerSuccessJson(submittedTxHash))
                val bodies = mutableListOf<String>()
                val kit = createSubmittingKit(
                    listOf(buildAuthEntry(validContractAddress2)), relayer = relayer, deployer = deployer,
                    onRequest = { _, body -> bodies.add(body) }, deployerSigner = signer
                )

                assertTrue(submitWalletCall(kit, multiple).success, case)
                assertEquals(
                    listOf("simulateTransaction", "getLedgerEntries", "simulateTransaction", "simulateTransaction"),
                    bodies.map { rpcMethodOf(it) }.takeWhile { it != "getTransaction" },
                    "$case: simulation, instance read, rule count read, re-simulation, then confirmation polls"
                )
                assertEquals(
                    listOf(placeholder, placeholder, deployer.getAccountId() to 1L),
                    bodies.filter { rpcMethodOf(it) == "simulateTransaction" }.map { requestTransactionSource(it) },
                    case
                )
                assertEquals(setOf("func", "auth"), Json.parseToJsonElement(relayer.requestBodies.single()).jsonObject.keys, case)
                assertTrue((signer as? KeyPairDeployerSigner)?.calls.isNullOrEmpty(), case)
                kit.close()
            }
        }
    }

    @Test
    fun relayerRoute_sourceAccountEntryWithSharedDeployer_refusedBeforeSigning() = runTest {
        // addNewPasskeySigner reads its rule and registers its passkey before the simulation reveals the source-account entry.
        val rule = simulateValueResponseJson(defaultContextRuleScVal(id = 0u).toXdrBase64(), buildMinimalSorobanData().toXdrBase64())
        val calls = listOf<Triple<String, Int, suspend (OZSmartAccountKit) -> Unit>>(
            Triple("submit", 0) { submitWalletCall(it, false) },
            Triple("submitWithMultipleSigners", 0) { submitWalletCall(it, true) },
            Triple("addNewPasskeySigner", 1) { it.signerManager.addNewPasskeySigner(0u, "user", resolveContextRuleIds = { _, _ -> listOf(0u) }) }
        )
        for (deployer in refusedDeployers()) for ((name, registrations, call) in calls) {
            val case = "${deployer.name}, $name"
            val relayer = MockRelayer(relayerSuccessJson(submittedTxHash))
            val provider = passkeyProvider().apply { registrationResult = WebAuthnRegistrationResult(
                credentialId = MockWebAuthnProvider.testCredentialId(seed = 9), publicKey = MockWebAuthnProvider.testPublicKey(seed = 9),
                attestationObject = MockWebAuthnProvider.testAttestationObject(seed = 9)) }
            val methods = mutableListOf<String>()
            val kit = createSubmittingKit(
                listOf(sourceAccountAuthEntry(), buildAuthEntry(validContractAddress2)), provider, relayer = relayer,
                deployer = deployer.keypair, onRequest = { _, body -> methods.add(rpcMethodOf(body)) }, deployerSigner = deployer.signer,
                leadingResponses = listOfNotNull(rule.takeIf { registrations == 1 })
            )

            val ex = assertFailsWith<TransactionException.SubmissionFailed>(case) { call(kit) }
            assertEquals(deployer.refusal(true), ex.message, case)
            assertEquals(List(1 + registrations) { "simulateTransaction" }, methods, "$case: nothing after the simulation")
            assertEquals(registrations, provider.registerCallCount, case)
            assertEquals(0, provider.authenticateCallCount, "$case: no authorization prompt")
            assertTrue(relayer.requestBodies.isEmpty(), case)
            kit.close()
        }
    }

    /** The wallet's own entry followed by an entry whose [credentials] name another address. */
    private fun walletAndForeignEntries(credentials: SorobanCredentialsXdr): List<SorobanAuthorizationEntryXdr> {
        val walletEntry = buildAuthEntry(validContractAddress2)
        return listOf(walletEntry, walletEntry.copy(credentials = credentials))
    }

    private fun foreignCredentials(address: String) = SorobanAddressCredentialsXdr(
        address = Address(address).toSCAddress(),
        nonce = Int64Xdr(4242L),
        signatureExpirationLedger = Uint32Xdr(0u),
        signature = Scv.toVoid()
    )

    @Test
    fun singleSigner_entryForAnotherAddress_refusedBeforePasskeyOrSend() = runTest {
        val arms = listOf(
            "Address, G address" to SorobanCredentialsXdr.Address(foreignCredentials(validAccountAddress)),
            "Address, C address" to SorobanCredentialsXdr.Address(foreignCredentials(validContractAddress)),
            "AddressV2" to SorobanCredentialsXdr.AddressV2(foreignCredentials(validContractAddress)),
            "AddressWithDelegates" to SorobanCredentialsXdr.AddressWithDelegates(
                SorobanAddressCredentialsWithDelegatesXdr(foreignCredentials(validContractAddress), emptyList())
            )
        )
        for ((arm, credentials) in arms) {
            val provider = passkeyProvider()
            val methods = mutableListOf<String>()
            val kit = createSubmittingKit(
                walletAndForeignEntries(credentials), provider, onRequest = { _, body -> methods.add(rpcMethodOf(body)) }
            )

            val ex = assertFailsWith<ValidationException.InvalidInput>(arm) { submitWalletCall(kit, false) }
            assertEquals(SmartAccountErrorCode.INVALID_INPUT, ex.code, arm)
            assertEquals("The authorization entry is not for the connected smart account", ex.message, arm)
            assertEquals(0, provider.authenticateCallCount, "$arm: no passkey prompt")
            assertEquals(listOf("simulateTransaction", "getLedgerEntries"), methods, "$arm: no rule lookup or send")
            kit.close()
        }
    }

    @Test
    fun singleSigner_entryForAnotherAddressWithSourceAccountEntry_takesTheSharedDeployerRefusalFirst() = runTest {
        val shared = OZSmartAccountConfig.createDefaultDeployer()
        val relayer = MockRelayer(relayerSuccessJson(submittedTxHash))
        val methods = mutableListOf<String>()
        val entries = listOf(sourceAccountAuthEntry()) +
            walletAndForeignEntries(SorobanCredentialsXdr.Address(foreignCredentials(validAccountAddress)))
        val kit = createSubmittingKit(
            entries, relayer = relayer, deployer = shared, onRequest = { _, body -> methods.add(rpcMethodOf(body)) }
        )

        val ex = assertFailsWith<TransactionException.SubmissionFailed> { submitWalletCall(kit, false) }
        assertEquals(sharedDeployerRefusal(shared, true), ex.message)
        assertEquals(listOf("simulateTransaction"), methods)
        kit.close()
    }

    @Test
    fun envelopeRoute_customDeployer_sourcesAndSignsTheEnvelopeFromItsAccount() = runTest {
        // A source-account entry keeps the relayer in Mode 2, where the deployer signs the envelope too.
        val entries = listOf(sourceAccountAuthEntry(), buildAuthEntry(validContractAddress2))
        for (viaRelayer in listOf(false, true)) {
            for (multiple in listOf(false, true)) {
                val case = "relayer=$viaRelayer, multiple=$multiple"
                val deployer = KeyPair.random()
                val relayer = if (viaRelayer) MockRelayer(relayerSuccessJson(submittedTxHash)) else null
                val bodies = mutableListOf<String>()
                val kit = createSubmittingKit(entries, relayer = relayer, deployer = deployer, onRequest = { _, body -> bodies.add(body) })

                assertTrue(submitWalletCall(kit, multiple).success, case)
                assertEquals(
                    SACClient.READ_ONLY_SOURCE_ACCOUNT_ID to 1L,
                    requestTransactionSource(bodies.first { rpcMethodOf(it) == "simulateTransaction" }),
                    case
                )
                val submitted = relayer?.let {
                    val envelope = Json.parseToJsonElement(it.requestBodies.single()).jsonObject["xdr"]!!.jsonPrimitive.content
                    Transaction.fromEnvelopeXdr(envelope, Network.TESTNET)
                } ?: submittedTransaction(sendBody(bodies))
                assertEquals(deployer.getAccountId(), submitted.sourceAccount, case)
                assertEquals(2L, submitted.sequenceNumber, "$case: the account sequence 1 plus one")
                assertTrue(deployer.verify(submitted.hash(), submitted.signatures.single().signature), case)
                kit.close()
            }
        }
    }

    @Test
    fun envelopeRoute_customDeployerWithoutAccount_throwsSubmissionFailedWithCause() = runTest {
        val entries = listOf(sourceAccountAuthEntry(), buildAuthEntry(validContractAddress2))
        for (viaRelayer in listOf(false, true)) {
            for (multiple in listOf(false, true)) {
                val case = "relayer=$viaRelayer, multiple=$multiple"
                val deployer = KeyPair.random()
                val relayer = if (viaRelayer) MockRelayer(relayerSuccessJson(submittedTxHash)) else null
                val kit = createSubmittingKit(
                    entries, relayer = relayer, deployer = deployer, deployerAccountJson = emptyLedgerEntriesResponseJson()
                )

                val ex = assertFailsWith<TransactionException.SubmissionFailed>(case) { submitWalletCall(kit, multiple) }
                assertEquals(
                    "Transaction submission failed: The transaction's source account ${deployer.getAccountId()} must " +
                        "exist on-chain. Fund this account. A call that does not need this account's authorization can " +
                        "go through a relayer instead.",
                    ex.message,
                    case
                )
                assertIs<AccountNotFoundException>(ex.cause, case)
                assertTrue(relayer?.requestBodies.isNullOrEmpty(), case)
                kit.close()
            }
        }
    }

    @Test
    fun submitMultiSignerTransaction_sharedDeployer_refusesToSignTheEnvelope() = runTest {
        // The backstop checks the envelope signer: the deployer of a signer holds no secret key.
        for (deployer in refusedDeployers()) {
            val refusal = if (deployer.signer != null) {
                keylessDeployerRefusal(deployer.keypair.getAccountId(), false)
            } else {
                deployer.refusal(false)
            }
            var requests = 0
            val kit = createSigningKit(deployer.keypair, emptyList(), onRequest = { _, _ -> requests++ }, deployerSigner = deployer.signer)
            val hostFunction = stubHostFunction(validContractAddress)
            val transaction = TransactionBuilder(Account(deployer.keypair.getAccountId(), 0L), Network.TESTNET)
                .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
                .addOperation(InvokeHostFunctionOperation(hostFunction, emptyList()))
                .setTimeout(30L)
                .build()
            val simulation = SimulateTransactionResponse(
                transactionData = buildMinimalSorobanData().toXdrBase64(),
                minResourceFee = 100L,
                results = listOf(SimulateTransactionResponse.SimulateHostFunctionResult(auth = emptyList(), xdr = null)),
                latestLedger = 100L
            )

            val ex = assertFailsWith<TransactionException.SubmissionFailed>(deployer.name) {
                kit.transactionOperations.submitMultiSignerTransaction(hostFunction, emptyList(), transaction, simulation, null, SubmissionObserver())
            }
            assertEquals(refusal, ex.message)
            assertEquals(0, requests, "${deployer.name}: no send request")
            kit.close()
        }
    }

    @Test
    fun fundWallet_balanceRead_runsFromThePlaceholderSourceForAnyDeployer() = runTest {
        // Funding signs with its temporary keypair, also where the deployer never sources an envelope.
        val deployers = listOf(OZSmartAccountConfig.createDefaultDeployer() to null, KeyPair.random() to null) +
            refusedDeployers().map { it.keypair to it.signer }
        for ((deployer, signer) in deployers) {
            val bodies = mutableListOf<String>()
            val kit = createFundingKit(
                listOf(sourceAccountAuthEntry()), deployer = deployer, onRequest = { _, body -> bodies.add(body) },
                deployerSigner = signer
            )

            assertEquals(fundedAmount, kit.transactionOperations.fundWallet(validContractAddress))
            assertEquals(
                SACClient.READ_ONLY_SOURCE_ACCOUNT_ID to 1L,
                requestTransactionSource(bodies.first { rpcMethodOf(it) == "simulateTransaction" }),
                "the balance read of deployer ${deployer.getAccountId()}"
            )
            kit.close()
        }
    }

    // ========================================================================
    // Relayer Submission
    //
    // A configured relayer is auto-detected. With no source_account credentials left on the auth
    // entries, the relayer receives the host function and the signed entries and builds the
    // envelope itself.
    // ========================================================================

    @Test
    fun contractCall_relayerConfigured_submitsHostFunctionAndAuthEntries() = runTest {
        val deployer = KeyPair.random()
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val authEntry = buildAuthEntry(validContractAddress2)
        val simulateAuth = simulateAuthResponseJson(listOf(authEntry.toXdrBase64()), sorobanData)
        val countZero = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64(), sorobanData)
        val txHash = "c1b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val relayer = MockRelayer(relayerSuccessJson(txHash))
        val rpcMethods = mutableListOf<String>()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateAuth,
                walletInstanceResponse(),
                countZero,
                simulateAuth
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            webauthnProvider = passkeyProvider(),
            withStoredCredential = true,
            relayerClient = relayer.client,
            onRequest = { _, body -> rpcMethods.add(rpcMethodOf(body)) }
        )

        val observed = mutableListOf<SmartAccountEvent>()
        kit.events.addListener { observed.add(it) }

        val result = kit.transactionOperations.contractCall(
            target = validContractAddress,
            targetFn = "increment",
            resolveContextRuleIds = { _, _ -> listOf(0u) }
        )

        assertTrue(result.success, "Submission must succeed; error=${result.error}")
        assertEquals(txHash, result.hash, "the hash reported by the relayer is polled and returned")
        assertEquals(1001u, result.ledger)
        assertFalse(
            rpcMethods.contains("sendTransaction"),
            "a configured relayer replaces the RPC submit endpoint; saw $rpcMethods"
        )

        val payload = relayer.singleRequestJson()
        assertNull(payload["xdr"], "without source_account credentials the relayer builds the envelope")
        val submittedHostFunction = HostFunctionXdr.fromXdrBase64(
            assertNotNull(payload["func"]).jsonPrimitive.content
        )
        val invocation = assertIs<HostFunctionXdr.InvokeContract>(submittedHostFunction).value
        assertEquals("increment", invocation.functionName.value)
        assertEquals(
            validContractAddress,
            Address.fromSCAddress(invocation.contractAddress).toString()
        )

        val relayedAuth = assertNotNull(payload["auth"]).jsonArray
        assertEquals(1, relayedAuth.size, "the relayer receives the signed auth entries")
        val relayedEntry = SorobanAuthorizationEntryXdr.fromXdrBase64(
            relayedAuth.single().jsonPrimitive.content
        )
        val relayedCredentials = assertIs<SorobanCredentialsXdr.Address>(relayedEntry.credentials).value
        assertEquals(
            expirationLedger,
            relayedCredentials.signatureExpirationLedger.value,
            "the relayed entry carries the passkey signature expiration set during signing"
        )
        assertNotEquals(
            SCValXdr.Void(SCValTypeXdr.SCV_VOID),
            relayedCredentials.signature,
            "the relayed entry must be signed, not the unsigned entry returned by simulation"
        )

        val submittedEvent = observed.filterIsInstance<SmartAccountEvent.TransactionSubmitted>().single()
        assertEquals(txHash, submittedEvent.hash)
        assertTrue(submittedEvent.success)
    }

    @Test
    fun contractCall_relayerRejectsSubmission_returnsFailedResultWithoutPolling() = runTest {
        val deployer = KeyPair.random()
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val simulateAuth = simulateAuthResponseJson(
            listOf(buildAuthEntry(validContractAddress2).toXdrBase64()),
            sorobanData
        )
        val countZero = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64(), sorobanData)

        val relayer = MockRelayer(
            relayerErrorJson("simulation failed at the relayer", RelayerErrorCodes.SIMULATION_FAILED)
        )
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(
                simulateAuth,
                walletInstanceResponse(),
                countZero,
                simulateAuth
            ),
            webauthnProvider = passkeyProvider(),
            withStoredCredential = true,
            relayerClient = relayer.client
        )

        val observed = mutableListOf<SmartAccountEvent>()
        kit.events.addListener { observed.add(it) }

        val result = kit.transactionOperations.contractCall(
            target = validContractAddress,
            targetFn = "increment",
            resolveContextRuleIds = { _, _ -> listOf(0u) }
        )

        assertFalse(result.success)
        assertEquals(
            "simulation failed at the relayer",
            result.error,
            "the relayer's own error text is surfaced verbatim"
        )
        assertNull(result.hash)
        assertTrue(
            observed.filterIsInstance<SmartAccountEvent.TransactionSubmitted>().isEmpty(),
            "a rejection without a hash emits no submission event"
        )
    }

    @Test
    fun contractCall_relayerAcceptsWithoutHash_returnsFailedResult() = runTest {
        // A relayer that acknowledges the submission but withholds the hash, or sends an empty
        // one, leaves nothing to poll, so the call reports failure rather than a success it cannot confirm.
        for (reply in listOf(relayerSuccessWithoutHashJson(), relayerSuccessJson(""))) {
            val deployer = KeyPair.random()
            val sorobanData = buildMinimalSorobanData().toXdrBase64()
            val simulateAuth = simulateAuthResponseJson(
                listOf(buildAuthEntry(validContractAddress2).toXdrBase64()),
                sorobanData
            )
            val countZero = simulateValueResponseJson(SCValXdr.U32(Uint32Xdr(0u)).toXdrBase64(), sorobanData)

            val relayer = MockRelayer(reply)
            // The scripted RPC holds no poll answer, so polling would fail the call.
            val kit = createSigningKit(
                deployer = deployer,
                responses = listOf(
                    simulateAuth,
                    walletInstanceResponse(),
                    countZero,
                    simulateAuth
                ),
                webauthnProvider = passkeyProvider(),
                withStoredCredential = true,
                relayerClient = relayer.client
            )
            val submitted = mutableListOf<SmartAccountEvent.TransactionSubmitted>()
            kit.events.on<SmartAccountEvent.TransactionSubmitted> { submitted.add(it) }

            val result = kit.transactionOperations.contractCall(
                target = validContractAddress,
                targetFn = "increment",
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )

            assertFalse(result.success, reply)
            assertEquals("Relayer submission failed", result.error, reply)
            assertNull(result.hash, reply)
            assertTrue(submitted.isEmpty(), reply)
            kit.close()
        }
    }

    @Test
    fun submitMultiSignerTransaction_relayerConfigured_routesThroughRelayer() = runTest {
        val deployer = KeyPair.random()
        val accountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(deployer).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val txHash = "d1b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val relayer = MockRelayer(relayerSuccessJson(txHash))
        val rpcMethods = mutableListOf<String>()
        val kit = createSigningKit(
            deployer = deployer,
            responses = listOf(accountJson),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            webauthnProvider = passkeyProvider(),
            withStoredCredential = true,
            relayerClient = relayer.client,
            onRequest = { _, body -> rpcMethods.add(rpcMethodOf(body)) }
        )

        val hostFunction = HostFunctionXdr.InvokeContract(
            InvokeContractArgsXdr(
                contractAddress = Address(validContractAddress).toSCAddress(),
                functionName = SCSymbolXdr("increment"),
                args = emptyList()
            )
        )
        val account = kit.sorobanServer.getAccount(deployer.getAccountId())
        val signedTransaction = TransactionBuilder(account, Network.TESTNET)
            .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
            .addOperation(InvokeHostFunctionOperation(hostFunction, emptyList()))
            .addMemo(MemoNone)
            .setTimeout(30L)
            .build()
        val simulation = SimulateTransactionResponse(
            transactionData = sorobanData,
            minResourceFee = 100L,
            results = listOf(
                SimulateTransactionResponse.SimulateHostFunctionResult(auth = emptyList(), xdr = null)
            ),
            latestLedger = 100L
        )

        val result = kit.transactionOperations.submitMultiSignerTransaction(
            hostFunction = hostFunction,
            signedAuthEntries = emptyList(),
            signedTransaction = signedTransaction,
            simulation = simulation,
            forceMethod = null,
            observer = SubmissionObserver()
        ).toTransactionResult()

        assertTrue(result.success, "Submission must succeed; error=${result.error}")
        assertEquals(txHash, result.hash)
        assertFalse(
            rpcMethods.contains("sendTransaction"),
            "the multi-signer path shares the relayer routing of submit(); saw $rpcMethods"
        )
        val payload = relayer.singleRequestJson()
        assertNull(payload["xdr"], "no source_account credentials means the host-function relayer mode")
        assertEquals(
            0,
            assertNotNull(payload["auth"]).jsonArray.size,
            "the collected auth entries are forwarded as given"
        )
    }

    @Test
    fun fundWallet_relayerConfiguredAndNotForced_sendsThroughRpcSignedByTempAccount() = runTest {
        // A relayer sponsors only calls of wallet contracts, so the funding transfer goes to the
        // RPC unless the caller forces the relayer. The Friendbot-funded temporary account is the
        // source and fee payer and signs the envelope.
        for (forceMethod in listOf(null, SubmissionMethod.RPC)) {
            val fundedAccounts = mutableListOf<String>()
            val relayer = MockRelayer(relayerSuccessJson(submittedTxHash))
            val bodies = mutableListOf<String>()
            val kit = createFundingKit(
                transferAuth = listOf(sourceAccountAuthEntry()),
                relayer = relayer,
                relayed = false,
                fundedAccounts = fundedAccounts,
                onRequest = { _, body -> bodies.add(body) }
            )

            assertEquals(fundedAmount, kit.transactionOperations.fundWallet(validContractAddress, forceMethod))

            assertTrue(relayer.requestBodies.isEmpty(), "forceMethod=$forceMethod: the relayer gets no request")
            val submitted = submittedTransaction(sendBody(bodies))
            val tempAccount = KeyPair.fromAccountId(fundedAccounts.single())
            assertEquals(tempAccount.getAccountId(), submitted.sourceAccount, "the temporary account is the source")
            assertEquals(
                AbstractTransaction.MIN_BASE_FEE + 100L,
                submitted.fee,
                "the fee is the base fee plus the re-simulated resource fee of 100"
            )
            val signature = submitted.signatures.single()
            // A Stellar signature hint is the last four bytes of the public key.
            assertContentEquals(tempAccount.getPublicKey().copyOfRange(28, 32), signature.hint)
            assertTrue(
                tempAccount.verify(submitted.hash(), signature.signature),
                "forceMethod=$forceMethod: the temporary account signs the envelope"
            )
        }
    }

    @Test
    fun fundWallet_relayerForcedWithoutRelayerConfigured_throwsSubmissionFailed() = runTest {
        val methods = mutableListOf<String>()
        val kit = createFundingKit(
            transferAuth = listOf(sourceAccountAuthEntry()),
            relayed = true,
            onRequest = { _, body -> methods.add(rpcMethodOf(body)) }
        )

        val ex = assertFailsWith<TransactionException.SubmissionFailed> {
            kit.transactionOperations.fundWallet(validContractAddress, SubmissionMethod.RELAYER)
        }
        assertEquals("Transaction submission failed: Relayer is not configured", ex.message)
        assertFalse(methods.contains("sendTransaction"), "a forced relayer never falls back to the RPC; saw $methods")
    }

    @Test
    fun fundWallet_relayerForced_submitsConvertedAuthEntriesThroughRelayer() = runTest {
        // The funding entries start as source_account credentials and are converted to
        // ADDRESS_V2 credentials, so no source_account auth is left and the host-function
        // relayer mode applies rather than the signed-envelope mode.
        FriendBot.httpClientOverride = buildFriendbotSuccessClient()
        val deployer = KeyPair.random()
        val tempAccountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(KeyPair.random()).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()

        val balanceJson = simulateValueResponseJson(
            Scv.toInt128(BigInteger.fromLong(1_005L * Util.STROOPS_PER_XLM)).toXdrBase64(),
            sorobanData
        )
        val transferSimulateJson = simulateAuthResponseJson(
            listOf(sourceAccountAuthEntry().toXdrBase64()),
            sorobanData
        )
        val reSimulateJson = simulateAuthResponseJson(emptyList(), sorobanData)
        val txHash = "e1b2c3d4e5f60718293a4b5c6d7e8f900112233445566778899aabbccddeeff0"

        val relayer = MockRelayer(relayerSuccessJson(txHash))
        val rpcMethods = mutableListOf<String>()
        val observed = mutableListOf<SmartAccountEvent>()
        val kit = createFundWalletKit(
            deployer = deployer,
            responses = listOf(
                tempAccountJson,
                tempAccountJson,
                balanceJson,
                transferSimulateJson,
                latestLedgerResponseJson(latestLedgerSequence),
                tempAccountJson,
                reSimulateJson
            ),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            relayerClient = relayer.client,
            onRequest = { _, body -> rpcMethods.add(rpcMethodOf(body)) }
        )
        kit.events.addListener { observed.add(it) }

        assertEquals(
            fundedAmount,
            kit.transactionOperations.fundWallet(validContractAddress, SubmissionMethod.RELAYER)
        )
        assertFalse(
            rpcMethods.contains("sendTransaction"),
            "a forced relayer funding is relayed rather than submitted to the RPC; saw $rpcMethods"
        )

        val payload = relayer.singleRequestJson()
        assertNull(payload["xdr"], "the converted entries leave no source_account auth behind")
        val relayedAuth = assertNotNull(payload["auth"]).jsonArray
        assertEquals(1, relayedAuth.size)
        val relayedEntry = SorobanAuthorizationEntryXdr.fromXdrBase64(
            relayedAuth.single().jsonPrimitive.content
        )
        assertIs<SorobanCredentialsXdr.AddressV2>(
            relayedEntry.credentials,
            "the source_account credential is relayed as a signed ADDRESS_V2 credential"
        )

        assertTrue(
            observed.filterIsInstance<SmartAccountEvent.TransactionSubmitted>().isEmpty(),
            "funding is an internal step and does not emit submission events"
        )
    }

    @Test
    fun fundWallet_relayerRejectsSubmission_throwsSubmissionFailed() = runTest {
        FriendBot.httpClientOverride = buildFriendbotSuccessClient()
        val deployer = KeyPair.random()
        val tempAccountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(KeyPair.random()).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()

        val balanceJson = simulateValueResponseJson(
            Scv.toInt128(BigInteger.fromLong(1_005L * Util.STROOPS_PER_XLM)).toXdrBase64(),
            sorobanData
        )
        val transferSimulateJson = simulateAuthResponseJson(
            listOf(sourceAccountAuthEntry().toXdrBase64()),
            sorobanData
        )
        val reSimulateJson = simulateAuthResponseJson(emptyList(), sorobanData)

        val relayer = MockRelayer(
            relayerErrorJson("fee limit exceeded", RelayerErrorCodes.FEE_LIMIT_EXCEEDED)
        )
        val kit = createFundWalletKit(
            deployer = deployer,
            responses = listOf(
                tempAccountJson,
                tempAccountJson,
                balanceJson,
                transferSimulateJson,
                latestLedgerResponseJson(latestLedgerSequence),
                tempAccountJson,
                reSimulateJson
            ),
            relayerClient = relayer.client
        )

        val ex = assertFailsWith<TransactionException.SubmissionFailed> {
            kit.transactionOperations.fundWallet(validContractAddress, SubmissionMethod.RELAYER)
        }
        assertTrue(
            ex.message.contains("Funding transaction failed") && ex.message.contains("fee limit exceeded"),
            "a relayed funding failure must name the relayer's reason; got: ${ex.message}"
        )
    }

    // ========================================================================
    // Wallet Mutation Guard
    // ========================================================================

    private val genericPathRefusal =
        "Refusing a smart-account mutation on a generic signing path. Use the dedicated admin signing method."

    /**
     * Runs [call] on a kit whose simulation returns [entry] and asserts the refusal [message]
     * before any passkey prompt and before any request after the simulation.
     */
    private suspend fun assertRefusedBeforePasskey(
        entry: SorobanAuthorizationEntryXdr,
        message: String,
        call: suspend (OZSmartAccountKit) -> Unit
    ) {
        val methods = mutableListOf<String>()
        val provider = passkeyProvider()
        val kit = createSubmittingKit(listOf(entry), provider, onRequest = { _, body -> methods.add(rpcMethodOf(body)) })

        val thrown = runCatching { call(kit) }.exceptionOrNull()

        assertEquals(0, provider.authenticateCallCount, "No passkey prompt before the refusal")
        assertEquals(listOf("simulateTransaction"), methods, "No instance read, re-simulation or send after the refusal")
        val ex = assertIs<ValidationException.InvalidInput>(thrown)
        assertEquals(SmartAccountErrorCode.INVALID_INPUT, ex.code)
        assertEquals(message, ex.message)
    }

    @Test
    fun contractCall_walletMutationRoot_refusedBeforePasskeyOrSend() = runTest {
        val args = listOf(
            Scv.toUint32(0u),
            Scv.toVec(listOf(Scv.toSymbol("Delegated"), Scv.toAddress(Address(validAccountAddress).toSCAddress())))
        )
        assertRefusedBeforePasskey(rawWalletCallEntry("add_signer", args), genericPathRefusal) { kit ->
            kit.transactionOperations.contractCall(
                target = validContractAddress2,
                targetFn = "add_signer",
                targetArgs = args,
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
    }

    /**
     * A fundWallet() kit whose transfer simulation returns [transferAuth] and whose
     * re-simulation returns [reSimAuth]; unless [relayed] the RPC also accepts the send.
     * Friendbot adds the funded temporary account to [fundedAccounts]. The kit's deployer is
     * [deployer], a random one by default. With [callAuth] the transfer simulation returns the
     * entries it builds from the simulated call instead of [transferAuth]. The transfer simulation
     * reports the resource fee [transferFee], the re-simulation [reSimFee].
     */
    private suspend fun createFundingKit(
        transferAuth: List<SorobanAuthorizationEntryXdr> = emptyList(),
        reSimAuth: List<SorobanAuthorizationEntryXdr> = emptyList(),
        relayer: MockRelayer? = null,
        relayed: Boolean = relayer != null,
        fundedAccounts: MutableList<String>? = null,
        deployer: KeyPair? = null,
        onRequest: ((index: Int, body: String) -> Unit)? = null,
        deployerSigner: OZDeployerSigner? = null,
        balanceStroops: Long = 1_005L * Util.STROOPS_PER_XLM,
        transferFee: Long = 100L,
        reSimFee: Long = 100L,
        callAuth: ((call: InvokeContractArgsXdr) -> List<SorobanAuthorizationEntryXdr>)? = null
    ): OZSmartAccountKit {
        FriendBot.httpClientOverride = buildFriendbotSuccessClient(fundedAccounts)
        val tempAccountJson = ledgerEntriesResponseJson(buildAccountEntryXdr(KeyPair.random()).toXdrBase64())
        val sorobanData = buildMinimalSorobanData().toXdrBase64()
        val balanceJson = simulateValueResponseJson(
            Scv.toInt128(BigInteger.fromLong(balanceStroops)).toXdrBase64(),
            sorobanData
        )
        fun transferSimulation(auth: List<SorobanAuthorizationEntryXdr>) =
            simulateAuthResponseJson(auth.map { it.toXdrBase64() }, sorobanData, transferFee)
        return createFundWalletKit(
            deployer = deployer ?: KeyPair.random(),
            responses = listOf(
                tempAccountJson,
                tempAccountJson,
                balanceJson,
                transferSimulation(transferAuth),
                latestLedgerResponseJson(latestLedgerSequence),
                tempAccountJson,
                simulateAuthResponseJson(reSimAuth.map { it.toXdrBase64() }, sorobanData, reSimFee)
            ) + listOfNotNull(sendTransactionResponseJson("PENDING", hash = submittedTxHash).takeIf { !relayed }),
            trailingResponse = getTransactionResponseJson("SUCCESS", ledger = 1001L),
            relayerClient = relayer?.client,
            onRequest = onRequest,
            deployerSigner = deployerSigner,
            respond = { index, body ->
                // The visibility poll, the account read and the balance read precede the transfer simulation.
                if (callAuth != null && index == 3) transferSimulation(callAuth(transferCallOf(body))) else null
            }
        )
    }

    /** Funds through a transfer simulation that returns [entry] and asserts the refusal [message] before the re-simulation. */
    private suspend fun assertFundingRefused(entry: SorobanAuthorizationEntryXdr, message: String) {
        val methods = mutableListOf<String>()
        val kit = createFundingKit(listOf(entry), onRequest = { _, body -> methods.add(rpcMethodOf(body)) })

        val thrown = runCatching { kit.transactionOperations.fundWallet(nativeTokenContract = validContractAddress) }.exceptionOrNull()

        assertFalse(methods.contains("sendTransaction"), "No send request before refusal; saw $methods")
        assertEquals(2, methods.count { it == "simulateTransaction" }, "No re-simulation after refusal; saw $methods")
        val ex = assertIs<ValidationException.InvalidInput>(thrown)
        assertEquals(SmartAccountErrorCode.INVALID_INPUT, ex.code)
        assertEquals(message, ex.message)
    }

    @Test
    fun fundWallet_walletMutationEntry_refusedBeforeSend() = runTest {
        val args = listOf(
            Scv.toUint32(0u),
            Scv.toVec(listOf(Scv.toSymbol("Delegated"), Scv.toAddress(Address(validAccountAddress).toSCAddress())))
        )
        assertFundingRefused(rawWalletCallEntry("add_signer", args), genericPathRefusal)
    }

    @Test
    fun fundWallet_muxedContractCredentialAddress_refusedBeforeSend() = runTest {
        assertFundingRefused(
            buildAuthEntry(validContractAddress).withCredentialAddress(muxedContractAddress),
            "Auth entry credential address has an unsupported address type: scAddressTypeMuxedContract"
        )
    }

    @Test
    fun submit_nestedMutationBelowOtherContract_refusedBeforePasskey() = runTest {
        val routeCall = InvokeContractArgsXdr(Address(validContractAddress).toSCAddress(), SCSymbolXdr("route"), emptyList())
        val nestedMutationEntry = buildAuthEntry(validContractAddress2).copy(
            rootInvocation = SorobanAuthorizedInvocationXdr(
                function = SorobanAuthorizedFunctionXdr.ContractFn(routeCall),
                subInvocations = listOf(
                    rawWalletCallEntry("remove_policy", listOf(Scv.toUint32(0u), Scv.toUint32(1u))).rootInvocation
                )
            )
        )
        assertRefusedBeforePasskey(nestedMutationEntry, genericPathRefusal) { kit ->
            kit.transactionOperations.submit(
                hostFunction = HostFunctionXdr.InvokeContract(routeCall),
                auth = emptyList(),
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
    }

    @Test
    fun adminContractCall_matchingRenameOrUpgradeRoot_signsAndSubmits() = runTest {
        assertContractCallSigns(rawWalletCallEntry("update_context_rule_name", listOf(Scv.toUint32(0u), Scv.toString("Renamed"))))
        assertContractCallSigns(
            rawWalletCallEntry(
                "upgrade",
                listOf(Scv.toBytes(hexToBytes(v08WasmHash)), Scv.toAddress(Address(validContractAddress2).toSCAddress()))
            )
        )
    }

    @Test
    fun adminContractCall_simulatedRootArgumentDiffers_refusedBeforePasskey() = runTest {
        assertRefusedBeforePasskey(
            rawWalletCallEntry("update_context_rule_name", listOf(Scv.toUint32(0u), Scv.toString("Tampered"))),
            "The admin authorization root does not match the transaction host function."
        ) { kit ->
            kit.transactionOperations.adminContractCall(
                target = validContractAddress2,
                targetFn = "update_context_rule_name",
                targetArgs = listOf(Scv.toUint32(0u), Scv.toString("Renamed")),
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
    }

    @Test
    fun adminContractCall_twoSmartAccountEntries_signsBothForHarmlessPlusMutationAndForTwoMatchingRoots() = runTest {
        val args = listOf(Scv.toUint32(0u), Scv.toString("Renamed"))
        val mutationEntry = rawWalletCallEntry("update_context_rule_name", args)
        val harmlessEntry = buildAuthEntry(validContractAddress2).withNonce(101L)

        for (entries in listOf(listOf(harmlessEntry, mutationEntry), listOf(mutationEntry, mutationEntry.withNonce(202L)))) {
            val provider = passkeyProvider()
            val result = createSubmittingKit(entries, provider).transactionOperations.adminContractCall(
                target = validContractAddress2,
                targetFn = "update_context_rule_name",
                targetArgs = args,
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
            assertTrue(result.success, "error=${result.error}")
            assertEquals(2, provider.authenticateCallCount, "Both smart account entries must be signed")
        }
    }

    @Test
    fun submit_muxedContractCredentialAddress_refusedBeforePasskey() = runTest {
        assertRefusedBeforePasskey(
            buildAuthEntry(validContractAddress).withCredentialAddress(muxedContractAddress),
            "Auth entry credential address has an unsupported address type: scAddressTypeMuxedContract"
        ) { kit ->
            kit.transactionOperations.contractCall(
                target = validContractAddress,
                targetFn = "increment",
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }
    }

    @Test
    fun submit_sourceAccountEntryBesideValidSmartAccountEntry_passesSourceAccountThroughUnchanged() = runTest {
        val sourceEntry = sourceAccountAuthEntry()
        val bodies = mutableListOf<String>()
        val provider = passkeyProvider()
        val kit = createSubmittingKit(
            listOf(sourceEntry, buildAuthEntry(validContractAddress2)),
            provider,
            onRequest = { _, body -> bodies.add(body) }
        )

        val result = kit.transactionOperations.contractCall(
            target = validContractAddress,
            targetFn = "increment",
            resolveContextRuleIds = { _, _ -> listOf(0u) }
        )
        assertTrue(result.success, "error=${result.error}")
        assertEquals(1, provider.authenticateCallCount)
        val submitted = submittedAuthEntries(sendBody(bodies))
        assertEquals(2, submitted.size)
        assertEquals(sourceEntry.toXdrBase64(), submitted[0].toXdrBase64())
        val signedCreds = assertIs<SorobanCredentialsXdr.Address>(submitted[1].credentials).value
        assertEquals(expirationLedger, signedCreds.signatureExpirationLedger.value)
        assertNotEquals(SCValXdr.Void(SCValTypeXdr.SCV_VOID), signedCreds.signature)
    }

    @Test
    fun executeAndSubmit_matchingExecuteRoot_signsAndSubmits_mismatchedTargetRefused() = runTest {
        val targetArgs = listOf(Scv.toUint32(7u))
        fun executeEntry(target: String) = rawWalletCallEntry(
            "execute",
            listOf(Scv.toAddress(Address(target).toSCAddress()), Scv.toSymbol("vote"), Scv.toVec(targetArgs))
        )
        val execute: suspend (OZSmartAccountKit) -> TransactionResult = { kit ->
            kit.transactionOperations.executeAndSubmit(
                target = validContractAddress,
                targetFn = "vote",
                targetArgs = targetArgs,
                resolveContextRuleIds = { _, _ -> listOf(0u) }
            )
        }

        val provider = passkeyProvider()
        val result = execute(createSubmittingKit(listOf(executeEntry(validContractAddress)), provider))
        assertTrue(result.success, "error=${result.error}")
        assertEquals(1, provider.authenticateCallCount)

        // A simulated root with another target argument is refused before any passkey prompt.
        assertRefusedBeforePasskey(
            executeEntry(validContractAddress2),
            "The admin authorization root does not match the transaction host function."
        ) { kit -> execute(kit) }
    }

    @Test
    fun submit_resolverMutatesReceivedEntry_submittedEntryUnchanged() = runTest {
        val originalEntry = buildAuthEntry(validContractAddress2).copy(
            rootInvocation = SorobanAuthorizedInvocationXdr(
                function = SorobanAuthorizedFunctionXdr.ContractFn(
                    InvokeContractArgsXdr(
                        contractAddress = Address(validContractAddress).toSCAddress(),
                        functionName = SCSymbolXdr("pay"),
                        args = listOf(Scv.toUint32(10u), Scv.toBytes(byteArrayOf(1, 2, 3, 4)))
                    )
                ),
                subInvocations = emptyList()
            )
        )
        val originalRootXdr = XdrWriter().apply { originalEntry.rootInvocation.encode(this) }.toByteArray()
        val originalCreds = (originalEntry.credentials as SorobanCredentialsXdr.Address).value
        val bodies = mutableListOf<String>()
        val provider = passkeyProvider()
        val kit = createSubmittingKit(listOf(originalEntry), provider, onRequest = { _, body -> bodies.add(body) })

        val result = kit.transactionOperations.contractCall(
            target = validContractAddress,
            targetFn = "pay",
            targetArgs = listOf(Scv.toUint32(10u), Scv.toBytes(byteArrayOf(1, 2, 3, 4))),
            resolveContextRuleIds = { receivedEntry, _ ->
                ((receivedEntry.credentials as SorobanCredentialsXdr.Address).value.address as SCAddressXdr.ContractId)
                    .value.value.value.fill(0xAA.toByte())
                val call = (receivedEntry.rootInvocation.function as SorobanAuthorizedFunctionXdr.ContractFn).value
                @Suppress("UNCHECKED_CAST")
                (call.args as MutableList<SCValXdr>)[0] = Scv.toUint32(999u)
                (call.args[1] as SCValXdr.Bytes).value.value.fill(0xFF.toByte())
                listOf(0u)
            }
        )
        assertTrue(result.success, "error=${result.error}")

        val submitted = submittedAuthEntries(sendBody(bodies)).single()
        val submittedCreds = assertIs<SorobanCredentialsXdr.Address>(submitted.credentials).value
        assertEquals(validContractAddress2, Address.fromSCAddress(submittedCreds.address).toString())
        assertEquals(originalCreds.nonce, submittedCreds.nonce)
        assertContentEquals(originalRootXdr, XdrWriter().apply { submitted.rootInvocation.encode(this) }.toByteArray())
        assertEquals(expirationLedger, submittedCreds.signatureExpirationLedger.value)
        assertNotEquals(SCValXdr.Void(SCValTypeXdr.SCV_VOID), submittedCreds.signature)
        assertContentEquals(
            IndependentAuthDigest.preimageDigest(validContractAddress2, signaturePayload(originalEntry), listOf(0u)),
            provider.lastAuthenticateChallenge
        )
    }

    @Test
    fun submit_resolverMutatesCallerHostFunction_submittedOperationKeepsOriginalHostFunction() = runTest {
        val mutableBytes = byteArrayOf(1, 2, 3, 4)
        val mutableArgs = mutableListOf<SCValXdr>(Scv.toUint32(10u), Scv.toBytes(mutableBytes))
        val hostFunction = HostFunctionXdr.InvokeContract(
            InvokeContractArgsXdr(Address(validContractAddress).toSCAddress(), SCSymbolXdr("pay"), mutableArgs)
        )
        val originalHostFunctionXdr = hostFunction.toXdrBase64()
        val bodies = mutableListOf<String>()
        val kit = createSubmittingKit(listOf(buildAuthEntry(validContractAddress2)), onRequest = { _, body -> bodies.add(body) })

        val result = kit.transactionOperations.submit(
            hostFunction = hostFunction,
            auth = emptyList(),
            resolveContextRuleIds = { _, _ ->
                mutableArgs[0] = Scv.toUint32(999u)
                mutableBytes.fill(0x7F.toByte())
                listOf(0u)
            }
        )
        assertTrue(result.success, "error=${result.error}")
        assertEquals(originalHostFunctionXdr, submittedHostFunction(sendBody(bodies)).toXdrBase64())
    }

    // ========================================================================
    // Submitted auth entries
    //
    // The submission carries exactly the entries the pipeline checked and signed, whatever the
    // re-simulation returns, over the RPC and both relayer modes.
    // ========================================================================

    /** Re-simulation answers: an entry of another contract, no entry, and a smart account entry that changes the wallet. */
    private val reSimulationAuthCases: Map<String, List<SorobanAuthorizationEntryXdr>> = mapOf(
        "another contract's entry" to listOf(buildAuthEntry(validContractAddress).withNonce(99999L)),
        "no entry" to emptyList(),
        "a wallet mutation entry" to listOf(rawWalletCallEntry("remove_context_rule", listOf(Scv.toUint32(1u))))
    )

    @Test
    fun submit_reSimulationReturnsOtherAuth_submitsExactlyTheSignedEntries() = runTest {
        val walletEntry = buildAuthEntry(validContractAddress2)
        assertSubmitsSignedEntries(
            reSimAuths = reSimulationAuthCases,
            firstAuths = mapOf(
                "a smart account entry" to listOf(walletEntry),
                "no entry" to emptyList(),
                "a source-account and a smart account entry" to listOf(sourceAccountAuthEntry(), walletEntry)
            ),
            submit = { firstAuth, reSimAuth, relayer, bodies ->
                val kit = createSubmittingKit(firstAuth, reSimEntries = reSimAuth, relayer = relayer, onRequest = { _, body -> bodies.add(body) })
                val result = kit.transactionOperations.submit(
                    hostFunction = stubHostFunction(validContractAddress),
                    auth = emptyList(),
                    resolveContextRuleIds = { _, _ -> listOf(0u) }
                )
                assertTrue(result.success, "error=${result.error}")
            },
            assertSigned = { firstAuth, signed -> assertSignedInOrder(firstAuth, signed, expirationLedger) }
        )
    }

    @Test
    fun fundWallet_reSimulationReturnsOtherAuth_submitsExactlyTheSignedEntries() = runTest {
        assertSubmitsSignedEntries(
            reSimAuths = reSimulationAuthCases,
            firstAuths = mapOf("a source-account entry" to listOf(sourceAccountAuthEntry()), "no entry" to emptyList()),
            submit = { firstAuth, reSimAuth, relayer, bodies ->
                val kit = createFundingKit(firstAuth, reSimAuth, relayer, onRequest = { _, body -> bodies.add(body) })
                val forceMethod = if (relayer != null) SubmissionMethod.RELAYER else null
                assertEquals(fundedAmount, kit.transactionOperations.fundWallet(validContractAddress, forceMethod))
            },
            assertSigned = { firstAuth, signed ->
                // Funding converts each source-account entry to an ADDRESS_V2 entry of the temporary account.
                assertEquals(firstAuth.size, signed.size)
                for ((entry, signedBase64) in firstAuth.zip(signed)) {
                    val signedEntry = SorobanAuthorizationEntryXdr.fromXdrBase64(signedBase64)
                    val creds = assertIs<SorobanCredentialsXdr.AddressV2>(signedEntry.credentials).value
                    assertEquals(expirationLedger, creds.signatureExpirationLedger.value)
                    assertContentEquals(invocationXdr(entry.rootInvocation), invocationXdr(signedEntry.rootInvocation))
                    assertNotEquals(SCValXdr.Void(SCValTypeXdr.SCV_VOID), creds.signature)
                }
            }
        )
    }
}
