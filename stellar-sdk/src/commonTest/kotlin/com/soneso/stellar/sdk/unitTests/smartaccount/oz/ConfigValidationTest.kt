//
//  ConfigValidationTest.kt
//  Stellar SDK Kotlin Multiplatform
//
//  Copyright (c) 2026 Soneso. All rights reserved.
//

package com.soneso.stellar.sdk.unitTests.smartaccount.oz

import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.StrKey
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.xdr.SCValXdr
import com.soneso.stellar.sdk.unitTests.smartaccount.KeyPairDeployerSigner
import com.soneso.stellar.sdk.unitTests.smartaccount.MockWebAuthnProvider
import com.soneso.stellar.sdk.unitTests.smartaccount.assertCallerCancellation
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.Util
import com.soneso.stellar.sdk.smartaccount.core.*
import com.soneso.stellar.sdk.smartaccount.oz.*
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Unit tests for [OZSmartAccountConfig] validation and the Builder pattern.
 *
 * SmartAccountKitTest already covers:
 * - Missing rpcUrl, networkPassphrase, accountWasmHash throws ConfigurationException.MissingConfig
 * - Invalid webauthnVerifierAddress (wrong prefix, wrong length) throws ConfigurationException.InvalidConfig
 * - Basic builder usage
 * - Default deployer creation
 *
 * These tests cover:
 * - Builder pattern: all optional fields (signatureExpirationLedgers, timeoutInSeconds)
 * - Config defaults for optional fields
 * - webauthnVerifierAddress additional edge cases
 * - Config data class properties and equality
 * - effectiveIndexerUrl behavior
 * - Builder produces identical config to constructor
 */
class ConfigValidationTest {
    @Test
    fun testCallerCancellationBoundaries() = runTest {
        val config = validConfig().copy(deployerKeypair = OZSmartAccountConfig.createDefaultDeployer())
        val calls: List<suspend () -> Unit> = listOf(
            { OZSmartAccountConfig.createDefaultDeployer() }, { config.effectiveDeployer() }
        )
        for (call in calls) assertCallerCancellation { cancel -> cancel(); call() }
    }

    // MARK: - Test Fixtures

    private val validRpcUrl = "https://soroban-testnet.stellar.org"
    private val validPassphrase = Network.TESTNET.networkPassphrase
    private val validWasmHash = "1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a"
    private val validVerifier = "CAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD2KM"

    private fun validConfig(
        rpcUrl: String = validRpcUrl,
        networkPassphrase: String = validPassphrase,
        accountWasmHash: String = validWasmHash,
        webauthnVerifierAddress: String = validVerifier
    ): OZSmartAccountConfig {
        return OZSmartAccountConfig(
            rpcUrl = rpcUrl,
            networkPassphrase = networkPassphrase,
            accountWasmHash = accountWasmHash,
            webauthnVerifierAddress = webauthnVerifierAddress
        )
    }

    // MARK: - Config Defaults

    @Test
    fun testConfigDefaults_optionalFieldsHaveCorrectDefaults() {
        val config = validConfig()

        assertNull(config.deployerKeypair)
        assertEquals(OZConstants.DEFAULT_SESSION_EXPIRY_MS, config.sessionExpiryMs)
        assertEquals(Util.LEDGERS_PER_HOUR, config.signatureExpirationLedgers)
        assertEquals(OZConstants.DEFAULT_TIMEOUT_SECONDS, config.timeoutInSeconds)
        assertNull(config.relayerUrl)
        assertNull(config.indexerUrl)
        assertNull(config.webauthnProvider)
    }

    @Test
    fun testConfigDefaults_requiredFieldsStored() {
        val config = validConfig()

        assertEquals(validRpcUrl, config.rpcUrl)
        assertEquals(validPassphrase, config.networkPassphrase)
        assertEquals(validWasmHash, config.accountWasmHash)
        assertEquals(validVerifier, config.webauthnVerifierAddress)
    }

    // MARK: - webauthnVerifierAddress Edge Cases

    @Test
    fun testWebauthnVerifierAddress_whitespaceOnlyThrows() {
        assertFailsWith<ConfigurationException.InvalidConfig> {
            OZSmartAccountConfig(
                rpcUrl = validRpcUrl,
                networkPassphrase = validPassphrase,
                accountWasmHash = validWasmHash,
                webauthnVerifierAddress = "    " // whitespace, does not start with C
            )
        }
    }

    @Test
    fun testWebauthnVerifierAddress_startsWithGThrows() = runTest {
        assertFailsWith<ConfigurationException.InvalidConfig> {
            OZSmartAccountConfig(
                rpcUrl = validRpcUrl,
                networkPassphrase = validPassphrase,
                accountWasmHash = validWasmHash,
                webauthnVerifierAddress = "G" + "A".repeat(55) // account address, not contract
            )
        }

        val seed = KeyPair.random().getSecretSeed()!!.concatToString()
        val error = runCatching { validConfig(webauthnVerifierAddress = seed) }.exceptionOrNull()
        assertTrue(error is ConfigurationException.InvalidConfig)
        assertTrue(error.message?.contains(seed) == false)
        assertTrue(error.message?.contains("a secret seed (S...)") == true)
    }

    @Test
    fun testWebauthnVerifierAddress_tooShortThrows() {
        assertFailsWith<ConfigurationException.InvalidConfig> {
            OZSmartAccountConfig(
                rpcUrl = validRpcUrl,
                networkPassphrase = validPassphrase,
                accountWasmHash = validWasmHash,
                webauthnVerifierAddress = "CABC" // too short
            )
        }
    }

    @Test
    fun testWebauthnVerifierAddress_tooLongThrows() {
        assertFailsWith<ConfigurationException.InvalidConfig> {
            OZSmartAccountConfig(
                rpcUrl = validRpcUrl,
                networkPassphrase = validPassphrase,
                accountWasmHash = validWasmHash,
                webauthnVerifierAddress = "C" + "A".repeat(56) // 57 chars, too long
            )
        }
    }

    // MARK: - rpcUrl Validation Edge Cases

    @Test
    fun testRpcUrl_whitespaceOnlyThrows() {
        assertFailsWith<ConfigurationException.MissingConfig> {
            OZSmartAccountConfig(
                rpcUrl = "   ",
                networkPassphrase = validPassphrase,
                accountWasmHash = validWasmHash,
                webauthnVerifierAddress = validVerifier
            )
        }
    }

    // MARK: - networkPassphrase Validation Edge Cases

    @Test
    fun testNetworkPassphrase_whitespaceOnlyThrows() {
        assertFailsWith<ConfigurationException.MissingConfig> {
            OZSmartAccountConfig(
                rpcUrl = validRpcUrl,
                networkPassphrase = "   ",
                accountWasmHash = validWasmHash,
                webauthnVerifierAddress = validVerifier
            )
        }
    }

    // MARK: - accountWasmHash Validation Edge Cases

    @Test
    fun testAccountWasmHash_whitespaceOnlyThrows() {
        assertFailsWith<ConfigurationException.MissingConfig> {
            OZSmartAccountConfig(
                rpcUrl = validRpcUrl,
                networkPassphrase = validPassphrase,
                accountWasmHash = "   ",
                webauthnVerifierAddress = validVerifier
            )
        }
    }

    @Test
    fun testAccountWasmHash_invalidHexThrows() {
        assertFailsWith<ConfigurationException.InvalidConfig> {
            OZSmartAccountConfig(
                rpcUrl = validRpcUrl,
                networkPassphrase = validPassphrase,
                accountWasmHash = "not_a_valid_hex_hash",
                webauthnVerifierAddress = validVerifier
            )
        }
    }

    @Test
    fun testAccountWasmHash_tooShortHexThrows() {
        assertFailsWith<ConfigurationException.InvalidConfig> {
            OZSmartAccountConfig(
                rpcUrl = validRpcUrl,
                networkPassphrase = validPassphrase,
                accountWasmHash = "abcdef",
                webauthnVerifierAddress = validVerifier
            )
        }
    }

    // MARK: - Builder Pattern Tests

    @Test
    fun testBuilder_allOptionalFields() {
        val config = OZSmartAccountConfig.builder(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier
        )
            .sessionExpiryMs(86400000L)
            .signatureExpirationLedgers(1440)
            .timeoutInSeconds(60)
            .relayerUrl("https://relayer.example.com")
            .indexerUrl("https://indexer.example.com")
            .build()

        assertEquals(86400000L, config.sessionExpiryMs)
        assertEquals(1440, config.signatureExpirationLedgers)
        assertEquals(60, config.timeoutInSeconds)
        assertEquals("https://relayer.example.com", config.relayerUrl)
        assertEquals("https://indexer.example.com", config.indexerUrl)
    }

    @Test
    fun testBuilder_defaultValues() {
        val config = OZSmartAccountConfig.builder(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier
        ).build()

        assertEquals(OZConstants.DEFAULT_SESSION_EXPIRY_MS, config.sessionExpiryMs)
        assertEquals(Util.LEDGERS_PER_HOUR, config.signatureExpirationLedgers)
        assertEquals(OZConstants.DEFAULT_TIMEOUT_SECONDS, config.timeoutInSeconds)
        assertNull(config.relayerUrl)
        assertNull(config.indexerUrl)
        assertNull(config.deployerKeypair)
    }

    @Test
    fun testBuilder_producesIdenticalConfigToConstructor() {
        val constructorConfig = OZSmartAccountConfig(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier,
            sessionExpiryMs = 100000L,
            relayerUrl = "https://relayer.test"
        )

        val builderConfig = OZSmartAccountConfig.builder(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier
        )
            .sessionExpiryMs(100000L)
            .relayerUrl("https://relayer.test")
            .build()

        assertEquals(constructorConfig, builderConfig)
    }

    @Test
    fun testBuilder_nullOptionalValues() {
        val config = OZSmartAccountConfig.builder(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier
        )
            .relayerUrl(null)
            .indexerUrl(null)
            .deployerKeypair(null)
            .build()

        assertNull(config.relayerUrl)
        assertNull(config.indexerUrl)
        assertNull(config.deployerKeypair)
    }

    @Test
    fun testBuilder_chainable() {
        // Verify fluent API returns the same builder instance
        val builder = OZSmartAccountConfig.builder(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier
        )

        val result = builder
            .sessionExpiryMs(1000L)
            .signatureExpirationLedgers(100)
            .timeoutInSeconds(10)
            .relayerUrl("https://r.com")
            .indexerUrl("https://i.com")
            .deployerKeypair(null)

        // All calls return the same builder, so we can build from the result
        val config = result.build()
        assertEquals(1000L, config.sessionExpiryMs)
        assertEquals("https://r.com", config.relayerUrl)
    }

    // MARK: - Config Data Class Properties

    @Test
    fun testConfigEquality_identicalConfigsAreEqual() {
        val config1 = validConfig()
        val config2 = validConfig()

        assertEquals(config1, config2)
        assertEquals(config1.hashCode(), config2.hashCode())
    }

    @Test
    fun testConfigEquality_differentRpcUrlNotEqual() {
        val config1 = OZSmartAccountConfig(
            rpcUrl = "https://rpc1.example.com",
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier
        )
        val config2 = OZSmartAccountConfig(
            rpcUrl = "https://rpc2.example.com",
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier
        )

        assertTrue(config1 != config2)
    }

    // MARK: - Config Copy Tests

    @Test
    fun testConfigCopy_withModifiedFields() {
        val original = validConfig()
        val modified = original.copy(sessionExpiryMs = 99999L)

        assertEquals(99999L, modified.sessionExpiryMs)
        assertEquals(original.rpcUrl, modified.rpcUrl)
        assertEquals(original.networkPassphrase, modified.networkPassphrase)
    }

    // MARK: - effectiveIndexerUrl Tests

    @Test
    fun testEffectiveIndexerUrl_explicitUrlTakesPrecedence() {
        val config = OZSmartAccountConfig(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier,
            indexerUrl = "https://custom-indexer.example.com"
        )

        assertEquals("https://custom-indexer.example.com", config.effectiveIndexerUrl())
    }

    @Test
    fun testEffectiveIndexerUrl_noExplicitUrlFallsBackToDefault() {
        val config = OZSmartAccountConfig(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier,
            indexerUrl = null
        )

        // May return a default URL for testnet or null depending on OZIndexerClient.getDefaultUrl
        val url = config.effectiveIndexerUrl()
        // We do not assert the exact URL, as it depends on OZIndexerClient defaults
        // Just verify the method does not throw
        // If testnet has a default, url will be non-null; otherwise null
    }

    // MARK: - effectiveDeployer Tests

    @Test
    fun testGetDeployer_defaultDeployerIsDeterministic() = runTest {
        val config = validConfig()

        val deployer1 = config.effectiveDeployer()
        val deployer2 = config.effectiveDeployer()

        assertNotNull(deployer1)
        assertNotNull(deployer2)
        assertEquals(deployer1.getAccountId(), deployer2.getAccountId())
    }

    @Test
    fun testGetDeployer_customDeployerTakesPrecedence() = runTest {
        val customDeployer = com.soneso.stellar.sdk.KeyPair.random()
        val config = OZSmartAccountConfig(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier,
            deployerKeypair = customDeployer
        )

        val deployer = config.effectiveDeployer()
        assertEquals(customDeployer.getAccountId(), deployer.getAccountId())
    }

    // MARK: - Config with Various Network Passphrases

    @Test
    fun testConfig_testnetPassphrase() {
        val config = OZSmartAccountConfig(
            rpcUrl = validRpcUrl,
            networkPassphrase = Network.TESTNET.networkPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier
        )
        assertEquals(Network.TESTNET.networkPassphrase, config.networkPassphrase)
    }

    @Test
    fun testConfig_mainnetPassphrase() {
        val config = OZSmartAccountConfig(
            rpcUrl = "https://soroban-mainnet.stellar.org",
            networkPassphrase = Network.PUBLIC.networkPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier
        )
        assertEquals(Network.PUBLIC.networkPassphrase, config.networkPassphrase)
    }

    @Test
    fun testConfig_customPassphrase() {
        val customPassphrase = "My Custom Stellar Network ; January 2026"
        val config = OZSmartAccountConfig(
            rpcUrl = validRpcUrl,
            networkPassphrase = customPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier
        )
        assertEquals(customPassphrase, config.networkPassphrase)
    }

    // MARK: - Constants Tests

    @Test
    fun testOZConstants_defaultSessionExpiryMs() {
        // 7 days in milliseconds
        assertEquals(7 * 24 * 60 * 60 * 1000L, OZConstants.DEFAULT_SESSION_EXPIRY_MS)
    }

    @Test
    fun testUtil_ledgersPerHour() {
        // ~720 ledgers per hour (5 seconds per ledger)
        assertEquals(720, Util.LEDGERS_PER_HOUR)
    }

    @Test
    fun testOZConstants_defaultTimeoutSeconds() {
        assertEquals(30, OZConstants.DEFAULT_TIMEOUT_SECONDS)
    }

    // MARK: - Builder.externalEd25519Adapter

    @Test
    fun testBuilder_externalEd25519Adapter_storesInstance() {
        val adapter = StubEd25519Adapter()

        val config = OZSmartAccountConfig.builder(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier
        )
            .externalEd25519Adapter(adapter)
            .build()

        assertNotNull(
            config.externalEd25519Adapter,
            "externalEd25519Adapter must not be null after builder.externalEd25519Adapter()"
        )
        assertSame(
            adapter,
            config.externalEd25519Adapter,
            "externalEd25519Adapter must be the exact instance passed to the builder"
        )
    }

    @Test
    fun testBuilder_externalEd25519Adapter_defaultIsNull() {
        val config = OZSmartAccountConfig.builder(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier
        ).build()

        assertNull(
            config.externalEd25519Adapter,
            "externalEd25519Adapter must default to null when never set on the builder"
        )
    }

    @Test
    fun testBuilder_externalEd25519Adapter_null_leavesFieldNull() {
        val config = OZSmartAccountConfig.builder(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier
        )
            .externalEd25519Adapter(null)
            .build()

        assertNull(
            config.externalEd25519Adapter,
            "externalEd25519Adapter must be null when null is passed to the builder"
        )
    }

    @Test
    fun testBuilder_externalEd25519Adapter_overridesPreviousValue() {
        val adapter1 = StubEd25519Adapter()
        val adapter2 = StubEd25519Adapter()

        val config = OZSmartAccountConfig.builder(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier
        )
            .externalEd25519Adapter(adapter1)
            .externalEd25519Adapter(adapter2)
            .build()

        assertSame(
            adapter2,
            config.externalEd25519Adapter,
            "Last externalEd25519Adapter call must win"
        )
    }

    // MARK: - useUpgradedAuth
    //
    // Governs the credential arm of the kit's internal simulations and of the fundWallet
    // source-account conversion. It is independent of useUpgradedAuthForWalletSigners:
    // one serves relayer services that parse the submitted auth XDR, the other wallet
    // software that signs a preimage.

    @Test
    fun testUseUpgradedAuth_defaultsToTrue() {
        assertTrue(
            validConfig().useUpgradedAuth,
            "useUpgradedAuth must default to true so the kit asks for protocol-27 entries"
        )
    }

    @Test
    fun testUseUpgradedAuth_constructorStoresExplicitFalse() {
        val config = OZSmartAccountConfig(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier,
            useUpgradedAuth = false
        )

        assertFalse(config.useUpgradedAuth)
        assertTrue(
            config.useUpgradedAuthForWalletSigners,
            "The wallet-signer flag keeps its own default when only useUpgradedAuth is set"
        )
    }

    @Test
    fun testBuilder_useUpgradedAuth_defaultsToTrue() {
        val config = OZSmartAccountConfig.builder(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier
        ).build()

        assertTrue(config.useUpgradedAuth)
    }

    @Test
    fun testBuilder_useUpgradedAuth_storesValueAndLastCallWins() {
        val config = OZSmartAccountConfig.builder(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier
        )
            .useUpgradedAuth(true)
            .useUpgradedAuth(false)
            .build()

        assertFalse(config.useUpgradedAuth, "Last useUpgradedAuth call must win")
    }

    @Test
    fun testBuilder_useUpgradedAuth_matchesConstructor() {
        val constructorConfig = OZSmartAccountConfig(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier,
            useUpgradedAuth = false
        )

        val builderConfig = OZSmartAccountConfig.builder(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier
        )
            .useUpgradedAuth(false)
            .build()

        assertEquals(constructorConfig, builderConfig)
    }

    @Test
    fun testConfigCopy_useUpgradedAuth_leavesOtherFieldsIntact() {
        val original = validConfig()
        val modified = original.copy(useUpgradedAuth = false)

        assertFalse(modified.useUpgradedAuth)
        assertTrue(original.useUpgradedAuth, "copy() must not mutate the source config")
        assertEquals(original.rpcUrl, modified.rpcUrl)
        assertEquals(original.networkPassphrase, modified.networkPassphrase)
        assertEquals(
            original.useUpgradedAuthForWalletSigners,
            modified.useUpgradedAuthForWalletSigners,
            "The two auth flags are independent"
        )
    }

    // MARK: - createDefaultDeployer determinism

    @Test
    fun testCreateDefaultDeployer_returnsValidKeypair() = runTest {
        val deployer = OZSmartAccountConfig.createDefaultDeployer()
        assertNotNull(deployer, "createDefaultDeployer() must return a non-null keypair")
        assertTrue(deployer.canSign(), "createDefaultDeployer() must return a signing keypair")
        assertTrue(deployer.getAccountId().startsWith("G"), "Deployer account ID must start with G")
    }

    @Test
    fun testCreateDefaultDeployer_isDeterministicAcrossMultipleCalls() = runTest {
        val deployer1 = OZSmartAccountConfig.createDefaultDeployer()
        val deployer2 = OZSmartAccountConfig.createDefaultDeployer()

        assertEquals(
            deployer1.getAccountId(),
            deployer2.getAccountId(),
            "createDefaultDeployer() must produce the same G-address on every call"
        )
    }

    @Test
    fun testAccountWasmHash_unmappedHash_throwsInvalidConfig() {
        val unmappedHash = "f".repeat(64)
        val ex = assertFailsWith<ConfigurationException.InvalidConfig> {
            validConfig(accountWasmHash = unmappedHash)
        }
        assertEquals(
            "Invalid configuration: acceptedWasmHashes entry $unmappedHash has no digest scheme; add it to authDigestSchemes",
            ex.message
        )
    }

    @Test
    fun testAcceptedWasmHashes_default_isLowercaseAccountWasmHashAlone() {
        val config = validConfig(accountWasmHash = validWasmHash.uppercase())

        assertNull(config.acceptedWasmHashes)
        assertEquals(listOf(validWasmHash), config.resolvedAcceptedWasmHashes)
    }

    @Test
    fun testAcceptedWasmHashes_explicitEmptyList_throwsInvalidConfig() {
        val ex = assertFailsWith<ConfigurationException.InvalidConfig> {
            OZSmartAccountConfig(
                rpcUrl = validRpcUrl,
                networkPassphrase = validPassphrase,
                accountWasmHash = validWasmHash,
                webauthnVerifierAddress = validVerifier,
                acceptedWasmHashes = emptyList()
            )
        }
        assertEquals(
            "Invalid configuration: acceptedWasmHashes must not be empty; omit it to accept only accountWasmHash",
            ex.message
        )
    }

    @Test
    fun testAcceptedWasmHashes_invalidEntry_throwsInvalidConfigNamingEntry() {
        val tooShort = "a".repeat(63)
        val nonHex = "g" + "a".repeat(63)
        for (entry in listOf(tooShort, nonHex)) {
            val ex = assertFailsWith<ConfigurationException.InvalidConfig> {
                OZSmartAccountConfig(
                    rpcUrl = validRpcUrl,
                    networkPassphrase = validPassphrase,
                    accountWasmHash = validWasmHash,
                    webauthnVerifierAddress = validVerifier,
                    acceptedWasmHashes = listOf(validWasmHash, entry)
                )
            }
            assertEquals(
                "Invalid configuration: acceptedWasmHashes entry must be a 64-character hex string (SHA-256 of WASM), got: $entry",
                ex.message
            )
        }
    }

    @Test
    fun testAcceptedWasmHashes_caseNormalizedAndDuplicatesCollapsedInOrder() {
        val v073Hash = "203e2970d9fed24fb5fca2e0aeebb3c1e4648b76dd6601567178e6474c9fec6f"
        val v08Hash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1"
        val mixedV08 = v08Hash.take(32).uppercase() + v08Hash.drop(32)
        val config = OZSmartAccountConfig(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier,
            acceptedWasmHashes = listOf(v073Hash.uppercase(), validWasmHash.uppercase(), mixedV08, v073Hash, validWasmHash)
        )

        assertEquals(
            listOf(v073Hash, validWasmHash, v08Hash),
            config.resolvedAcceptedWasmHashes
        )
    }

    @Test
    fun testAcceptedWasmHashes_withoutAccountWasmHash_throwsInvalidConfig() {
        val v08Hash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1"
        val ex = assertFailsWith<ConfigurationException.InvalidConfig> {
            OZSmartAccountConfig(
                rpcUrl = validRpcUrl,
                networkPassphrase = validPassphrase,
                accountWasmHash = validWasmHash.uppercase(),
                webauthnVerifierAddress = validVerifier,
                acceptedWasmHashes = listOf(v08Hash)
            )
        }
        assertEquals(
            "Invalid configuration: acceptedWasmHashes must contain accountWasmHash ($validWasmHash)",
            ex.message
        )
    }

    @Test
    fun testAcceptedWasmHashes_unmappedEntryRequiresAuthDigestSchemesEntry() {
        val customHash = "f".repeat(64)
        val ex = assertFailsWith<ConfigurationException.InvalidConfig> {
            OZSmartAccountConfig(
                rpcUrl = validRpcUrl,
                networkPassphrase = validPassphrase,
                accountWasmHash = validWasmHash,
                webauthnVerifierAddress = validVerifier,
                acceptedWasmHashes = listOf(validWasmHash, customHash)
            )
        }
        assertEquals(
            "Invalid configuration: acceptedWasmHashes entry $customHash has no digest scheme; add it to authDigestSchemes",
            ex.message
        )

        val configured = OZSmartAccountConfig(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier,
            authDigestSchemes = mapOf(customHash to AuthDigestScheme.PREIMAGE_V1),
            acceptedWasmHashes = listOf(validWasmHash, customHash)
        )
        assertEquals(listOf(validWasmHash, customHash), configured.resolvedAcceptedWasmHashes)
        assertEquals(AuthDigestScheme.PREIMAGE_V1, configured.acceptedCodeSchemes[customHash])
    }

    @Test
    fun testBuiltInTableBuilds_constructWithoutAuthDigestSchemes() {
        val v1e51 = "1b5f4534a76322da2ad7c745f6900857a6802b0ca79850c35a03561df997785a"
        val v073 = "203e2970d9fed24fb5fca2e0aeebb3c1e4648b76dd6601567178e6474c9fec6f"
        val v080 = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1"

        val config1 = validConfig(accountWasmHash = v1e51)
        val config2 = validConfig(accountWasmHash = v073)
        val config3 = validConfig(accountWasmHash = v080)

        assertEquals(AuthDigestScheme.LEGACY_CONCAT, config1.acceptedCodeSchemes[v1e51])
        assertEquals(AuthDigestScheme.LEGACY_CONCAT, config2.acceptedCodeSchemes[v073])
        assertEquals(AuthDigestScheme.PREIMAGE_V1, config3.acceptedCodeSchemes[v080])
    }

    @Test
    fun testAcceptedWasmHashes_passesThroughBuilderAndCopy() {
        val v08Hash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1"
        val list = listOf(validWasmHash, v08Hash)

        val defaultBuilderConfig = OZSmartAccountConfig.builder(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier
        ).build()
        assertNull(defaultBuilderConfig.acceptedWasmHashes)
        assertEquals(listOf(validWasmHash), defaultBuilderConfig.resolvedAcceptedWasmHashes)

        val built = OZSmartAccountConfig.builder(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier
        )
            .acceptedWasmHashes(list)
            .build()
        assertEquals(list, built.acceptedWasmHashes)
        assertEquals(list, built.resolvedAcceptedWasmHashes)

        val copied = defaultBuilderConfig.copy(acceptedWasmHashes = list)
        assertEquals(list, copied.acceptedWasmHashes)
        assertEquals(list, copied.resolvedAcceptedWasmHashes)
    }

    @Test
    fun testConfigCopy_accountWasmHash_defaultFollowsNewHashAndExplicitValidatesAgainstNewHash() {
        val v073Hash = "203e2970d9fed24fb5fca2e0aeebb3c1e4648b76dd6601567178e6474c9fec6f"
        val v08Hash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1"

        val defaultCopied = validConfig().copy(accountWasmHash = v08Hash)
        assertNull(defaultCopied.acceptedWasmHashes)
        assertEquals(listOf(v08Hash), defaultCopied.resolvedAcceptedWasmHashes)

        val explicit = OZSmartAccountConfig(
            rpcUrl = validRpcUrl,
            networkPassphrase = validPassphrase,
            accountWasmHash = validWasmHash,
            webauthnVerifierAddress = validVerifier,
            acceptedWasmHashes = listOf(validWasmHash, v073Hash)
        )
        val ex = assertFailsWith<ConfigurationException.InvalidConfig> {
            explicit.copy(accountWasmHash = v08Hash)
        }
        assertEquals(
            "Invalid configuration: acceptedWasmHashes must contain accountWasmHash ($v08Hash)",
            ex.message
        )
    }

    // MARK: - deployerSigner

    /** Equal to every signer of its class, so only an identity comparison tells two apart. */
    private class ValueEqualDeployerSigner(override val address: String) : OZDeployerSigner {
        override suspend fun signAuthEntry(preimageXdr: String, options: SignAuthEntryOptions): SignAuthEntryResult =
            throw UnsupportedOperationException("not signed in configuration tests")
        override fun equals(other: Any?): Boolean = other is ValueEqualDeployerSigner
        override fun hashCode(): Int = 0
    }

    private fun builder() = OZSmartAccountConfig.builder(validRpcUrl, validPassphrase, validWasmHash, validVerifier)

    /** Every entry that constructs a config: constructor, builder and copy. */
    private val signerEntries = listOf<Pair<String, (OZDeployerSigner, KeyPair?) -> OZSmartAccountConfig>>(
        "constructor" to { signer, keypair ->
            OZSmartAccountConfig(validRpcUrl, validPassphrase, validWasmHash, validVerifier, deployerKeypair = keypair, deployerSigner = signer)
        },
        "builder" to { signer, keypair -> builder().deployerKeypair(keypair).deployerSigner(signer).build() },
        "copy" to { signer, keypair -> validConfig().copy(deployerKeypair = keypair, deployerSigner = signer) }
    )

    @Test
    fun testDeployerSigner_withDeployerKeypair_refusedByEveryEntry() = runTest {
        val keypair = KeyPair.random()
        val signer = KeyPairDeployerSigner(keypair)
        val calls = signerEntries.map { (name, entry) -> name to { entry(signer, keypair) } } + listOf(
            "copy adding the keypair" to { validConfig().copy(deployerSigner = signer).copy(deployerKeypair = keypair) },
            "copy adding the signer" to { validConfig().copy(deployerKeypair = keypair).copy(deployerSigner = signer) }
        )
        for ((name, call) in calls) {
            val ex = assertFailsWith<ConfigurationException.InvalidConfig>(name) { call() }
            assertEquals("Invalid configuration: Set either deployerKeypair or deployerSigner, not both", ex.message, name)
        }
    }

    @Test
    fun testDeployerSigner_addressThatIsNoAccount_refusedNamingItsKindWithoutSeed() = runTest {
        val seed = KeyPair.random().getSecretSeed()!!.concatToString()
        val muxedAccount = StrKey.encodeMed25519PublicKey(ByteArray(40) { 1 })
        val contract = StrKey.encodeContract(ByteArray(32) { 2 })
        val muxedContract = StrKey.encodeMuxedContract(ByteArray(40) { 3 })
        val cases = listOf(
            muxedAccount to "a muxed account (M...) address: $muxedAccount",
            contract to "a contract (C...) address: $contract",
            muxedContract to "a muxed contract (W...) address: $muxedContract",
            seed to "a secret seed (S...)",
            "S${seed.drop(1).reversed()}" to "a value starting with S (not shown, it may be a secret seed)"
        )
        for ((address, kind) in cases) for ((name, entry) in signerEntries) {
            val ex = assertFailsWith<ConfigurationException.InvalidConfig>("$name, $kind") {
                entry(ValueEqualDeployerSigner(address), null)
            }
            assertEquals("Invalid configuration: deployerSigner.address must be an account (G...) address, got $kind", ex.message)
            assertFalse(ex.message!!.contains(seed.drop(1)), "$name, $kind: the seed must not be echoed")
        }
    }

    @Test
    fun testDeployerSigner_carriedByBuilderAndCopy_comparedByIdentity() = runTest {
        val address = KeyPair.random().getAccountId()
        val signer = ValueEqualDeployerSigner(address)
        val twin = ValueEqualDeployerSigner(address)
        assertEquals<OZDeployerSigner>(signer, twin, "the twin signers report value equality")

        val configs = signerEntries.map { (name, entry) -> name to entry(signer, null) }
        for ((name, config) in configs) {
            assertSame(signer, config.deployerSigner, name)
            assertEquals(configs.first().second, config, name)
            assertEquals(configs.first().second.hashCode(), config.hashCode(), name)
            assertEquals(config, config.copy(timeoutInSeconds = config.timeoutInSeconds), "$name: a copy keeping the signer")
            assertNotEquals(config, config.copy(deployerSigner = twin), "$name: another signer instance")
            val deployer = config.effectiveDeployer()
            assertEquals(address, deployer.getAccountId(), name)
            assertFalse(deployer.canSign(), "$name: the deployer of a signer holds no secret key")
        }

        // Every other field keeps its value comparison.
        val base = configs.first().second
        val v08Hash = "c514d35ea67eaea9bfc1fb3327854c0c06111bc1ddebd4fe217c504c1004b9e1"
        val variants = listOf(
            base.copy(rpcUrl = "https://rpc.example.com"), base.copy(networkPassphrase = Network.PUBLIC.networkPassphrase),
            base.copy(accountWasmHash = v08Hash), base.copy(webauthnVerifierAddress = StrKey.encodeContract(ByteArray(32) { 9 })),
            base.copy(sessionExpiryMs = 1L), base.copy(signatureExpirationLedgers = 1), base.copy(timeoutInSeconds = 1),
            base.copy(relayerUrl = "https://relayer.example.com"), base.copy(indexerUrl = "https://indexer.example.com"),
            base.copy(webauthnProvider = MockWebAuthnProvider()), base.copy(storage = object : StorageAdapter by InMemoryStorageAdapter() {}),
            base.copy(externalWallet = object : ExternalWalletAdapter {
                override suspend fun connect(): ConnectedWallet? = null
                override suspend fun disconnect() {}
                override suspend fun signAuthEntry(preimageXdr: String, options: SignAuthEntryOptions?): SignAuthEntryResult =
                    throw UnsupportedOperationException("not signed in configuration tests")
                override fun getConnectedWallets(): List<ConnectedWallet> = emptyList()
                override fun canSignFor(address: String): Boolean = false
            }),
            base.copy(externalEd25519Adapter = StubEd25519Adapter()), base.copy(maxContextRuleScanId = 1u),
            base.copy(defaultPolicies = mapOf(validVerifier to Scv.toVoid())), base.copy(useUpgradedAuthForWalletSigners = false),
            base.copy(useUpgradedAuth = false), base.copy(authDigestSchemes = mapOf(v08Hash to AuthDigestScheme.PREIMAGE_V1)),
            base.copy(acceptedWasmHashes = listOf(validWasmHash)),
            base.copy(acceptedDeployers = listOf(KeyPair.random().getAccountId())),
            base.copy(acceptedBirthWasmHashes = listOf(validWasmHash)),
            base.copy(acceptedPolicySets = listOf(emptyMap())),
            base.copy(horizonUrl = OZHorizonUrl.Disabled)
        )
        variants.forEachIndexed { index, variant -> assertNotEquals(base, variant, "field variant $index") }
        val keypairBase = base.copy(deployerSigner = null)
        assertNotEquals(keypairBase, keypairBase.copy(deployerKeypair = KeyPair.fromAccountId(address)), "deployerKeypair")
    }

    // MARK: - Accepted deployers, birth builds, policy sets and Horizon

    private val otherBuildHash = "203e2970" + "a".repeat(56)

    private fun xdrHex(value: SCValXdr): String = Util.bytesToHex(OZPolicyManager.scValToXdrBytes(value))

    @Test
    fun testConnectPathDefaults() {
        val config = validConfig()
        assertEquals(emptyList(), config.acceptedDeployers)
        assertNull(config.acceptedBirthWasmHashes)
        assertEquals(listOf(validWasmHash), config.resolvedAcceptedBirthWasmHashes)
        assertEquals(emptyList(), config.acceptedPolicySets)
        assertEquals(OZHorizonUrl.NetworkDefault, config.horizonUrl)
        assertEquals(listOf(xdrHex(OZPolicyManager.policiesToScVal(emptyMap()))), config.acceptedBirthPolicyMaps.map { xdrHex(it) })
    }

    @Test
    fun testEffectiveHorizonUrl() {
        assertEquals("https://horizon-testnet.stellar.org", validConfig().effectiveHorizonUrl())
        assertEquals("https://horizon.stellar.org", validConfig(networkPassphrase = Network.PUBLIC.networkPassphrase).effectiveHorizonUrl())
        assertNull(validConfig(networkPassphrase = "Custom Network ; 2026").effectiveHorizonUrl())
        assertNull(validConfig().copy(horizonUrl = OZHorizonUrl.Disabled).effectiveHorizonUrl())
        assertEquals(
            "https://history.example.com",
            validConfig(networkPassphrase = "Custom Network ; 2026")
                .copy(horizonUrl = OZHorizonUrl.Custom("https://history.example.com")).effectiveHorizonUrl()
        )
    }

    @Test
    fun testHorizonUrl_customUrlUsesTheIndexerUrlRule() {
        for (url in listOf(
            "https://history.example.com", "http://localhost", "http://localhost:8000/horizon",
            "https://history.example.com:8443/horizon?key=abc", "https://[::1]:8443/horizon"
        )) {
            assertEquals(url, validConfig().copy(horizonUrl = OZHorizonUrl.Custom(url)).effectiveHorizonUrl())
        }
        val refused = mapOf(
            "http://history.example.com" to "Invalid configuration: Horizon URL must use HTTPS (or http://localhost " +
                "for development): http://history.example.com",
            "http://localhost.evil.com" to "Invalid configuration: Horizon URL must use HTTPS (or http://localhost " +
                "for development): http://localhost.evil.com",
            " " to "Invalid configuration: Horizon URL is required",
            "https://" to "Invalid configuration: Horizon URL must include a host: https://",
            "https:///" to "Invalid configuration: Horizon URL must include a host: https:///",
            "https:///path" to "Invalid configuration: Horizon URL must include a host: https:///path",
            "https://history.example.com:abc" to "Invalid configuration: Horizon URL must include a host: " +
                "https://history.example.com:abc"
        )
        for ((url, message) in refused) {
            val ex = assertFailsWith<ConfigurationException.InvalidConfig>(url) {
                OZSmartAccountConfig.builder(validRpcUrl, validPassphrase, validWasmHash, validVerifier)
                    .horizonUrl(OZHorizonUrl.Custom(url)).build()
            }
            assertEquals(message, ex.message)
        }
    }

    @Test
    fun testAcceptedBirthWasmHashes_normalizedAndNeedNoDigestScheme() {
        // otherBuildHash has no digest scheme; a hash listed only for births needs none
        val config = validConfig().copy(
            acceptedBirthWasmHashes = listOf(otherBuildHash.uppercase(), validWasmHash.uppercase(), otherBuildHash)
        )
        assertEquals(listOf(otherBuildHash, validWasmHash), config.resolvedAcceptedBirthWasmHashes)
        assertEquals(listOf(validWasmHash), config.resolvedAcceptedWasmHashes)
    }

    @Test
    fun testAcceptedBirthWasmHashes_invalidListsRefused() {
        val cases = mapOf(
            emptyList<String>() to "acceptedBirthWasmHashes must not be empty; omit it to accept only accountWasmHash",
            listOf(validWasmHash, "abc") to "acceptedBirthWasmHashes entry must be a 64-character hex string (SHA-256 of WASM), got: abc",
            listOf(otherBuildHash) to "acceptedBirthWasmHashes must contain accountWasmHash ($validWasmHash)"
        )
        for ((hashes, reason) in cases) {
            val ex = assertFailsWith<ConfigurationException.InvalidConfig>(reason) {
                builder().acceptedBirthWasmHashes(hashes).build()
            }
            assertEquals("Invalid configuration: $reason", ex.message)
        }
    }

    @Test
    fun testAcceptedDeployers_acceptAccountsAndRefuseOtherAddresses() = runTest {
        val accounts = listOf(KeyPair.random().getAccountId(), KeyPair.random().getAccountId())
        assertEquals(accounts, builder().acceptedDeployers(accounts).build().acceptedDeployers)

        val seed = KeyPair.random().getSecretSeed()!!.concatToString()
        val contract = StrKey.encodeContract(ByteArray(32) { 2 })
        val cases = listOf(
            contract to "a contract (C...) address: $contract",
            seed to "a secret seed (S...)"
        )
        for ((address, kind) in cases) {
            val ex = assertFailsWith<ConfigurationException.InvalidConfig>(kind) {
                validConfig().copy(acceptedDeployers = accounts + address)
            }
            assertEquals("Invalid configuration: acceptedDeployers entry must be an account (G...) address, got $kind", ex.message)
        }
    }

    @Test
    fun testPolicySets_validatedAndEncodedAtConstruction() {
        val policy = StrKey.encodeContract(ByteArray(32) { 5 })
        val otherPolicy = StrKey.encodeContract(ByteArray(32) { 6 })
        val defaults = mapOf(policy to Scv.toVoid())
        val earlier = mapOf(otherPolicy to Scv.toUint32(7u), policy to Scv.toVoid())
        val config = builder().defaultPolicies(defaults).acceptedPolicySets(listOf(earlier)).build()

        assertEquals(listOf(earlier), config.acceptedPolicySets)
        assertEquals(
            listOf(defaults, earlier).map { xdrHex(OZPolicyManager.policiesToScVal(it)) },
            config.acceptedBirthPolicyMaps.map { xdrHex(it) }
        )
    }

    @Test
    fun testPolicySets_invalidMapsRefusedNamingTheField() = runTest {
        val account = KeyPair.random().getAccountId()
        val tooMany = (1..OZConstants.MAX_POLICIES + 1).associate {
            StrKey.encodeContract(ByteArray(32) { _ -> it.toByte() }) to Scv.toVoid()
        }
        val defaultsError = assertFailsWith<ConfigurationException.InvalidConfig> {
            builder().defaultPolicies(mapOf(account to Scv.toVoid())).build()
        }
        assertTrue(defaultsError.message!!.startsWith("Invalid configuration: defaultPolicies is invalid: "))
        assertTrue(defaultsError.cause is ValidationException.InvalidAddress)

        val setError = assertFailsWith<ConfigurationException.InvalidConfig> {
            builder().acceptedPolicySets(listOf(emptyMap(), tooMany)).build()
        }
        assertTrue(setError.message!!.startsWith("Invalid configuration: acceptedPolicySets[1] is invalid: "))
    }

    @Test
    fun testConnectPathFields_carriedByBuilderAndCopy() = runTest {
        val deployer = KeyPair.random().getAccountId()
        val policySet = mapOf(StrKey.encodeContract(ByteArray(32) { 5 }) to Scv.toVoid())
        val built = builder()
            .acceptedDeployers(listOf(deployer))
            .acceptedBirthWasmHashes(listOf(validWasmHash, otherBuildHash))
            .acceptedPolicySets(listOf(policySet))
            .horizonUrl(OZHorizonUrl.Custom("https://history.example.com"))
            .build()
        val constructed = validConfig().copy(
            acceptedDeployers = listOf(deployer),
            acceptedBirthWasmHashes = listOf(validWasmHash, otherBuildHash),
            acceptedPolicySets = listOf(policySet),
            horizonUrl = OZHorizonUrl.Custom("https://history.example.com")
        )
        assertEquals(constructed, built)
        assertEquals(constructed.hashCode(), built.hashCode())
    }
}


/**
 * Minimal [OZExternalEd25519SignerAdapter] used to assert builder field round-trips.
 * Never invoked for signing in these tests.
 */
private class StubEd25519Adapter : OZExternalEd25519SignerAdapter {
    override fun canSignFor(verifierAddress: String, publicKey: ByteArray): Boolean = false

    override suspend fun signAuthDigest(authDigest: ByteArray, publicKey: ByteArray): ByteArray =
        throw UnsupportedOperationException("StubEd25519Adapter.signAuthDigest must not be called")
}
