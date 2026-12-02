package com.soneso.stellar.sdk.unitTests.horizon.responses

import com.soneso.stellar.sdk.horizon.responses.ClaimableBalanceResponse
import com.soneso.stellar.sdk.horizon.responses.Claimant
import com.soneso.stellar.sdk.horizon.responses.Link
import com.soneso.stellar.sdk.horizon.responses.Predicate
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClaimableBalanceResponseTest {

    private val json = Json { ignoreUnknownKeys = true }

    private val claimableBalanceJson = """
    {
        "id": "00000000da0d57da7d4850e7fc10d2a9d0ebc731f7afb40574c03395b17d49149b91f5be",
        "asset": "native",
        "amount": "100.0000000",
        "sponsor": "GCEZWKCA5VLDNRLN3RPRJMRZOX3Z6G5CHCGSNFHEBD9AFZQ7TM4JRS9",
        "last_modified_ledger": 28411995,
        "last_modified_time": "2020-02-26T19:29:16Z",
        "claimants": [
            {
                "destination": "GBVFTZL5HIPT4PFQVTZVIWR77V7LWYCXU4CLYWWHHOEXB64XPG5LDMTU",
                "predicate": {
                    "unconditional": true
                }
            },
            {
                "destination": "GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7",
                "predicate": {
                    "and": [
                        {"not": {"abs_before": "2020-06-01T00:00:00Z"}},
                        {"abs_before": "2020-12-31T00:00:00Z"}
                    ]
                }
            }
        ],
        "flags": {
            "clawback_enabled": false
        },
        "paging_token": "28411995-00000000da0d57da7d4850e7fc10d2a9d0ebc731f7afb40574c03395b17d49149b91f5be",
        "_links": {
            "self": {"href": "https://horizon.stellar.org/claimable_balances/00000000da0d57da"},
            "transactions": {"href": "https://horizon.stellar.org/claimable_balances/00000000da0d57da/transactions"},
            "operations": {"href": "https://horizon.stellar.org/claimable_balances/00000000da0d57da/operations"}
        }
    }
    """.trimIndent()

    @Test
    fun testDeserialization() {
        val balance = json.decodeFromString<ClaimableBalanceResponse>(claimableBalanceJson)
        assertEquals("00000000da0d57da7d4850e7fc10d2a9d0ebc731f7afb40574c03395b17d49149b91f5be", balance.id)
        assertEquals("native", balance.assetString)
        assertEquals("100.0000000", balance.amount)
        val requiredSponsor: String = balance.sponsor
        assertEquals("GCEZWKCA5VLDNRLN3RPRJMRZOX3Z6G5CHCGSNFHEBD9AFZQ7TM4JRS9", requiredSponsor)
        assertEquals(28411995L, balance.lastModifiedLedger)
        assertEquals("2020-02-26T19:29:16Z", balance.lastModifiedTime)
    }

    @Test
    fun testClaimants() {
        val balance = json.decodeFromString<ClaimableBalanceResponse>(claimableBalanceJson)
        assertEquals(2, balance.claimants.size)

        val claimant1 = balance.claimants[0]
        assertEquals("GBVFTZL5HIPT4PFQVTZVIWR77V7LWYCXU4CLYWWHHOEXB64XPG5LDMTU", claimant1.destination)
        assertEquals(true, claimant1.predicate.unconditional)

        val claimant2 = balance.claimants[1]
        assertEquals("GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7", claimant2.destination)
        assertEquals(2, claimant2.predicate.and?.size)
    }

    @Test
    fun testFlags() {
        val balance = json.decodeFromString<ClaimableBalanceResponse>(claimableBalanceJson)
        val requiredClawbackEnabled: Boolean = balance.flags.clawbackEnabled
        assertEquals(false, requiredClawbackEnabled)
    }

    @Test
    fun testLinks() {
        val balance = json.decodeFromString<ClaimableBalanceResponse>(claimableBalanceJson)
        assertTrue(balance.links.self.href.contains("claimable_balances"))
        val requiredTransactions: Link = balance.links.transactions
        assertTrue(requiredTransactions.href.contains("transactions"))
        assertTrue(balance.links.operations.href.contains("operations"))
    }

    @Test
    fun testPagingToken() {
        val balance = json.decodeFromString<ClaimableBalanceResponse>(claimableBalanceJson)
        assertTrue(balance.pagingToken.contains("28411995"))
    }

    @Test
    fun testMinimalDeserialization() {
        val minimalJson = """
        {
            "sponsor": "GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7",
            "last_modified_ledger": 1,
            "flags": {"clawback_enabled": false},
            "claimants": [{"destination": "GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7", "predicate": {"unconditional": true}}],
            "id": "test-id",
            "asset": "USD:GTEST",
            "amount": "50.0",
            "paging_token": "token",
            "_links": {
                "transactions": {"href": "https://horizon-testnet.stellar.org/transactions"},
                "operations": {"href": "https://horizon-testnet.stellar.org/operations"},
                "self": {"href": "https://example.com/self"}
            }
        }
        """.trimIndent()
        val balance = json.decodeFromString<ClaimableBalanceResponse>(minimalJson)
        assertEquals("test-id", balance.id)
        assertEquals("USD:GTEST", balance.assetString)
        assertEquals("GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7", balance.sponsor)
        assertEquals(1L, balance.lastModifiedLedger)
        assertNull(balance.lastModifiedTime)
        assertEquals(1, balance.claimants.size)
        assertEquals(ClaimableBalanceResponse.Flags(clawbackEnabled = false), balance.flags)
        assertEquals(Link("https://horizon-testnet.stellar.org/transactions"), balance.links.transactions)
        assertEquals(Link("https://horizon-testnet.stellar.org/operations"), balance.links.operations)
    }

    @Test
    fun testClaimableBalanceResponseDeserializationWithAllFields() {
        val comprehensiveJson = """
        {
            "id": "00000000929b20b72e5890ab51c24f1cc46fa01c4f318d8d33367d24dd614cfdf5491072",
            "asset": "USD:GCDNJUBQSX7AJWLJACMJ7I4BC3Z47BQUTMHEICZLE6MU4KQBRYG5JY6B",
            "amount": "1000.0000000",
            "sponsor": "GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7",
            "last_modified_ledger": 32069474,
            "last_modified_time": "2021-01-01T12:00:00Z",
            "claimants": [
                {
                    "destination": "GBVFTZL5HIPT4PFQVTZVIWR77V7LWYCXU4CLYWWHHOEXB64XPG5LDMTU",
                    "predicate": {
                        "unconditional": true
                    }
                },
                {
                    "destination": "GCDNJUBQSX7AJWLJACMJ7I4BC3Z47BQUTMHEICZLE6MU4KQBRYG5JY6B",
                    "predicate": {
                        "abs_before": "2025-01-01T00:00:00Z",
                        "rel_before": "3600"
                    }
                }
            ],
            "flags": {
                "clawback_enabled": true
            },
            "paging_token": "00000000929b20b72e5890ab51c24f1cc46fa01c4f318d8d33367d24dd614cfdf5491072",
            "_links": {
                "self": {
                    "href": "https://horizon.stellar.org/claimable_balances/00000000929b20b72e5890ab51c24f1cc46fa01c4f318d8d33367d24dd614cfdf5491072"
                },
                "transactions": {
                    "href": "https://horizon.stellar.org/claimable_balances/00000000929b20b72e5890ab51c24f1cc46fa01c4f318d8d33367d24dd614cfdf5491072/transactions",
                    "templated": true
                },
                "operations": {
                    "href": "https://horizon.stellar.org/claimable_balances/00000000929b20b72e5890ab51c24f1cc46fa01c4f318d8d33367d24dd614cfdf5491072/operations",
                    "templated": false
                }
            }
        }
        """.trimIndent()

        val claimableBalance = json.decodeFromString<ClaimableBalanceResponse>(comprehensiveJson)

        assertEquals("00000000929b20b72e5890ab51c24f1cc46fa01c4f318d8d33367d24dd614cfdf5491072", claimableBalance.id)
        assertEquals("USD:GCDNJUBQSX7AJWLJACMJ7I4BC3Z47BQUTMHEICZLE6MU4KQBRYG5JY6B", claimableBalance.assetString)
        assertEquals("1000.0000000", claimableBalance.amount)
        assertEquals("GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7", claimableBalance.sponsor)
        assertEquals(32069474L, claimableBalance.lastModifiedLedger)
        assertEquals("2021-01-01T12:00:00Z", claimableBalance.lastModifiedTime)
        assertEquals("00000000929b20b72e5890ab51c24f1cc46fa01c4f318d8d33367d24dd614cfdf5491072", claimableBalance.pagingToken)

        assertEquals(2, claimableBalance.claimants.size)
        
        val firstClaimant = claimableBalance.claimants[0]
        assertEquals("GBVFTZL5HIPT4PFQVTZVIWR77V7LWYCXU4CLYWWHHOEXB64XPG5LDMTU", firstClaimant.destination)
        assertEquals(true, firstClaimant.predicate.unconditional)
        assertNull(firstClaimant.predicate.absBefore)
        assertNull(firstClaimant.predicate.relBefore)
        assertNull(firstClaimant.predicate.and)
        assertNull(firstClaimant.predicate.or)
        assertNull(firstClaimant.predicate.not)
        
        val secondClaimant = claimableBalance.claimants[1]
        assertEquals("GCDNJUBQSX7AJWLJACMJ7I4BC3Z47BQUTMHEICZLE6MU4KQBRYG5JY6B", secondClaimant.destination)
        assertNull(secondClaimant.predicate.unconditional)
        assertEquals("2025-01-01T00:00:00Z", secondClaimant.predicate.absBefore)
        assertEquals("3600", secondClaimant.predicate.relBefore)
        assertNull(secondClaimant.predicate.and)
        assertNull(secondClaimant.predicate.or)
        assertNull(secondClaimant.predicate.not)

        assertEquals(true, claimableBalance.flags.clawbackEnabled)

        assertEquals("https://horizon.stellar.org/claimable_balances/00000000929b20b72e5890ab51c24f1cc46fa01c4f318d8d33367d24dd614cfdf5491072", claimableBalance.links.self.href)
        assertEquals("https://horizon.stellar.org/claimable_balances/00000000929b20b72e5890ab51c24f1cc46fa01c4f318d8d33367d24dd614cfdf5491072/transactions", claimableBalance.links.transactions.href)
        assertEquals("https://horizon.stellar.org/claimable_balances/00000000929b20b72e5890ab51c24f1cc46fa01c4f318d8d33367d24dd614cfdf5491072/operations", claimableBalance.links.operations.href)
        assertNull(claimableBalance.links.self.templated)
        assertEquals(true, claimableBalance.links.transactions.templated)
        assertEquals(false, claimableBalance.links.operations.templated)
    }

    @Test
    fun testClaimableBalanceResponseWithNullableFields() {
        val nullableJson = """
        {
            "id": "minimal-claimable-balance-id",
            "asset": "native",
            "amount": "50.0000000",
            "sponsor": "GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7",
            "last_modified_ledger": 1,
            "last_modified_time": null,
            "claimants": [],
            "flags": {"clawback_enabled": false},
            "paging_token": "minimal-paging-token",
            "_links": {
                "self": {
                    "href": "https://horizon.stellar.org/claimable_balances/minimal"
                },
                "transactions": {"href": "https://horizon-testnet.stellar.org/transactions"},
                "operations": {"href": "https://horizon-testnet.stellar.org/operations"}
            }
        }
        """.trimIndent()

        val claimableBalance = json.decodeFromString<ClaimableBalanceResponse>(nullableJson)

        assertEquals("minimal-claimable-balance-id", claimableBalance.id)
        assertEquals("native", claimableBalance.assetString)
        assertEquals("50.0000000", claimableBalance.amount)
        assertEquals("GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7", claimableBalance.sponsor)
        assertEquals(1L, claimableBalance.lastModifiedLedger)
        assertNull(claimableBalance.lastModifiedTime)
        assertTrue(claimableBalance.claimants.isEmpty())
        assertEquals(ClaimableBalanceResponse.Flags(clawbackEnabled = false), claimableBalance.flags)
        assertEquals("minimal-paging-token", claimableBalance.pagingToken)

        assertEquals("https://horizon.stellar.org/claimable_balances/minimal", claimableBalance.links.self.href)
        assertEquals(Link("https://horizon-testnet.stellar.org/transactions"), claimableBalance.links.transactions)
        assertEquals(Link("https://horizon-testnet.stellar.org/operations"), claimableBalance.links.operations)
    }

    @Test
    fun testClaimableBalanceResponseWithComplexPredicates() {
        val complexPredicateJson = """
        {
            "id": "complex-predicate-id",
            "asset": "LONGASSETCODE:GBVFTZL5HIPT4PFQVTZVIWR77V7LWYCXU4CLYWWHHOEXB64XPG5LDMTU",
            "amount": "2500.0000000",
            "sponsor": "GBVFTZL5HIPT4PFQVTZVIWR77V7LWYCXU4CLYWWHHOEXB64XPG5LDMTU",
            "last_modified_ledger": 45000000,
            "last_modified_time": "2022-06-15T10:30:00Z",
            "claimants": [
                {
                    "destination": "GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7",
                    "predicate": {
                        "and": [
                            {
                                "abs_before": "2030-12-31T23:59:59Z", "abs_before_epoch": "1924991999"
                            },
                            {
                                "not": {
                                    "rel_before": "86400"
                                }
                            }
                        ]
                    }
                },
                {
                    "destination": "GCDNJUBQSX7AJWLJACMJ7I4BC3Z47BQUTMHEICZLE6MU4KQBRYG5JY6B",
                    "predicate": {
                        "or": [
                            {
                                "unconditional": true
                            },
                            {
                                "rel_before": "7200"
                            }
                        ]
                    }
                }
            ],
            "flags": {
                "clawback_enabled": false
            },
            "paging_token": "complex-predicate-paging",
            "_links": {
                "self": {
                    "href": "https://horizon.stellar.org/claimable_balances/complex",
                    "templated": false
                },
                "transactions": {
                    "href": "https://horizon.stellar.org/claimable_balances/complex/transactions"
                },
                "operations": {
                    "href": "https://horizon.stellar.org/claimable_balances/complex/operations",
                    "templated": true
                }
            }
        }
        """.trimIndent()

        val claimableBalance = json.decodeFromString<ClaimableBalanceResponse>(complexPredicateJson)

        assertEquals("complex-predicate-id", claimableBalance.id)
        assertEquals("LONGASSETCODE:GBVFTZL5HIPT4PFQVTZVIWR77V7LWYCXU4CLYWWHHOEXB64XPG5LDMTU", claimableBalance.assetString)
        assertEquals("2500.0000000", claimableBalance.amount)
        assertEquals("GBVFTZL5HIPT4PFQVTZVIWR77V7LWYCXU4CLYWWHHOEXB64XPG5LDMTU", claimableBalance.sponsor)
        assertEquals(45000000L, claimableBalance.lastModifiedLedger)
        assertEquals("2022-06-15T10:30:00Z", claimableBalance.lastModifiedTime)
        assertEquals("complex-predicate-paging", claimableBalance.pagingToken)

        assertEquals(2, claimableBalance.claimants.size)
        
        val firstClaimant = claimableBalance.claimants[0]
        assertEquals("GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7", firstClaimant.destination)
        assertNull(firstClaimant.predicate.unconditional)
        assertEquals(2, firstClaimant.predicate.and?.size)
        assertEquals("2030-12-31T23:59:59Z", firstClaimant.predicate.and?.get(0)?.absBefore)
        assertEquals("1924991999", firstClaimant.predicate.and?.get(0)?.absBeforeEpoch)
        assertEquals("86400", firstClaimant.predicate.and?.get(1)?.not?.relBefore)

        val secondClaimant = claimableBalance.claimants[1]
        assertEquals("GCDNJUBQSX7AJWLJACMJ7I4BC3Z47BQUTMHEICZLE6MU4KQBRYG5JY6B", secondClaimant.destination)
        assertEquals(2, secondClaimant.predicate.or?.size)
        assertEquals(true, secondClaimant.predicate.or?.get(0)?.unconditional)
        assertEquals("7200", secondClaimant.predicate.or?.get(1)?.relBefore)

        assertFalse(claimableBalance.flags.clawbackEnabled)

        assertEquals("https://horizon.stellar.org/claimable_balances/complex", claimableBalance.links.self.href)
        assertEquals(false, claimableBalance.links.self.templated)
        assertEquals("https://horizon.stellar.org/claimable_balances/complex/transactions", claimableBalance.links.transactions.href)
        assertNull(claimableBalance.links.transactions.templated)
        assertEquals("https://horizon.stellar.org/claimable_balances/complex/operations", claimableBalance.links.operations.href)
        assertEquals(true, claimableBalance.links.operations.templated)
    }

    @Test
    fun testClaimableBalanceResponseInnerClassesDirectConstruction() {
        val flags1 = ClaimableBalanceResponse.Flags(clawbackEnabled = true)
        assertEquals(true, flags1.clawbackEnabled)
        
        val flags2 = ClaimableBalanceResponse.Flags(clawbackEnabled = false)
        assertEquals(false, flags2.clawbackEnabled)

        val links = ClaimableBalanceResponse.Links(
            self = Link("https://test.self", true),
            transactions = Link("https://test.transactions", false),
            operations = Link("https://test.operations", null)
        )
        assertEquals("https://test.self", links.self.href)
        assertEquals(true, links.self.templated)
        assertEquals("https://test.transactions", links.transactions.href)
        assertEquals(false, links.transactions.templated)
        assertEquals("https://test.operations", links.operations.href)
        assertNull(links.operations.templated)
        
        val linksWithoutTemplates = ClaimableBalanceResponse.Links(
            self = Link("https://test.only.self", false),
            transactions = Link("https://horizon-testnet.stellar.org/transactions"),
            operations = Link("https://horizon-testnet.stellar.org/operations")
        )
        assertEquals("https://test.only.self", linksWithoutTemplates.self.href)
        assertEquals(false, linksWithoutTemplates.self.templated)
        assertEquals(Link("https://horizon-testnet.stellar.org/transactions"), linksWithoutTemplates.transactions)
        assertEquals(Link("https://horizon-testnet.stellar.org/operations"), linksWithoutTemplates.operations)
    }

    private fun directLinks() = ClaimableBalanceResponse.Links(
        self = Link("https://horizon.stellar.org/claimable_balances/direct"),
        transactions = Link("https://horizon.stellar.org/claimable_balances/direct/transactions"),
        operations = Link("https://horizon.stellar.org/claimable_balances/direct/operations")
    )

    private fun directClaimableBalance() = ClaimableBalanceResponse(
        id = "00000000direct",
        assetString = "USD:GISSUERUSD",
        amount = "75.5000000",
        sponsor = "GSPONSOR",
        lastModifiedLedger = 51003L,
        lastModifiedTime = "2024-08-09T10:11:12Z",
        claimants = listOf(
            Claimant(destination = "GCLAIMANT1", predicate = Predicate(unconditional = true)),
            Claimant(destination = "GCLAIMANT2", predicate = Predicate(absBefore = "2025-01-01T00:00:00Z"))
        ),
        flags = ClaimableBalanceResponse.Flags(clawbackEnabled = true),
        pagingToken = "51003-00000000direct",
        links = directLinks()
    )

    private fun minimalClaimableBalance() = ClaimableBalanceResponse(
        id = "00000000minimal",
        assetString = "native",
        amount = "1.0000000",
        pagingToken = "51004-00000000minimal",
        links = ClaimableBalanceResponse.Links(
            self = Link("https://horizon.stellar.org/claimable_balances/minimal"),
            transactions = Link("https://horizon-testnet.stellar.org/transactions"),
            operations = Link("https://horizon-testnet.stellar.org/operations")
        ),
        sponsor = "GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7",
        lastModifiedLedger = 1L,
        flags = ClaimableBalanceResponse.Flags(clawbackEnabled = false),
        claimants = listOf(Claimant("GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7", Predicate(unconditional = true)))
    )

    @Test
    fun testConstructionAndSerializationRoundTrip() {
        val balance = directClaimableBalance()

        val encoded = json.encodeToString(ClaimableBalanceResponse.serializer(), balance)
        val encodedObject = json.parseToJsonElement(encoded).jsonObject

        assertEquals(
            setOf(
                "id", "asset", "amount", "sponsor", "last_modified_ledger", "last_modified_time",
                "claimants", "flags", "paging_token", "_links"
            ),
            encodedObject.keys
        )
        assertEquals("USD:GISSUERUSD", encodedObject["asset"]!!.jsonPrimitive.content)
        assertEquals("75.5000000", encodedObject["amount"]!!.jsonPrimitive.content)
        assertEquals("GSPONSOR", encodedObject["sponsor"]!!.jsonPrimitive.content)
        assertEquals("51003", encodedObject["last_modified_ledger"]!!.jsonPrimitive.content)
        assertEquals("51003-00000000direct", encodedObject["paging_token"]!!.jsonPrimitive.content)

        val decoded = json.decodeFromString(ClaimableBalanceResponse.serializer(), encoded)
        assertEquals(balance, decoded)
        assertEquals(2, decoded.claimants.size)
        assertEquals("GCLAIMANT1", decoded.claimants[0].destination)
        assertTrue(decoded.claimants[0].predicate.unconditional == true)
        assertEquals("2025-01-01T00:00:00Z", decoded.claimants[1].predicate.absBefore)
        assertEquals(true, decoded.flags.clawbackEnabled)
        assertEquals("2024-08-09T10:11:12Z", decoded.lastModifiedTime)
        assertEquals(
            "https://horizon.stellar.org/claimable_balances/direct/operations",
            decoded.links.operations.href
        )
    }

    @Test
    fun testMinimalConstructionAppliesDefaults() {
        val balance = minimalClaimableBalance()

        assertEquals("GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7", balance.sponsor)
        assertEquals(1L, balance.lastModifiedLedger)
        assertNull(balance.lastModifiedTime)
        assertEquals(ClaimableBalanceResponse.Flags(clawbackEnabled = false), balance.flags)
        assertEquals(1, balance.claimants.size)
        assertEquals(Link("https://horizon-testnet.stellar.org/transactions"), balance.links.transactions)
        assertEquals(Link("https://horizon-testnet.stellar.org/operations"), balance.links.operations)

        val encoded = json.encodeToString(ClaimableBalanceResponse.serializer(), balance)
        assertEquals(
            setOf("id", "asset", "amount", "paging_token", "_links", "sponsor", "last_modified_ledger", "flags", "claimants"),
            json.parseToJsonElement(encoded).jsonObject.keys
        )

        val decoded = json.decodeFromString(ClaimableBalanceResponse.serializer(), encoded)
        assertEquals(balance, decoded)
        assertEquals(1, decoded.claimants.size)
    }

    @Test
    fun testInstancesWithDifferentFieldsAreNotEqual() {
        val balance = directClaimableBalance()
        assertNotEquals(balance, minimalClaimableBalance())
        assertNotEquals(balance, balance.copy(claimants = emptyList()))
        assertNotEquals(balance, balance.copy(flags = ClaimableBalanceResponse.Flags(clawbackEnabled = false)))
        assertEquals(balance, directClaimableBalance())
        assertEquals(balance.hashCode(), directClaimableBalance().hashCode())
    }

    @Test
    fun testPredicateEpochOptional() {
        for (field in listOf("", ", \"abs_before_epoch\": null")) {
            val predicate = json.decodeFromString<Predicate>("""{"unconditional":true$field}""")
            assertEquals(true, predicate.unconditional)
            assertNull(predicate.absBeforeEpoch)
            assertNull(predicate.absBefore)
            assertNull(predicate.relBefore)
            assertNull(predicate.and)
            assertNull(predicate.or)
            assertNull(predicate.not)
        }
    }

    @Test
    fun testRequiredFields() {
        val requiredFields = json.parseToJsonElement(claimableBalanceJson).jsonObject
        for (field in listOf("sponsor", "last_modified_ledger", "flags", "claimants")) {
            for (payload in listOf(requiredFields - field, requiredFields + (field to JsonNull))) {
                assertFailsWith<SerializationException>(field) {
                    json.decodeFromString<ClaimableBalanceResponse>(JsonObject(payload).toString())
                }
            }
        }
    }

    @Test
    fun testRequiredFlags() {
        val requiredFields = json.parseToJsonElement(claimableBalanceJson).jsonObject["flags"]!!.jsonObject
        for (payload in listOf(requiredFields - "clawback_enabled", requiredFields + ("clawback_enabled" to JsonNull))) {
            assertFailsWith<SerializationException>("clawback_enabled") {
                json.decodeFromString<ClaimableBalanceResponse.Flags>(JsonObject(payload).toString())
            }
        }
    }

    @Test
    fun testRequiredLinks() {
        val requiredFields = json.parseToJsonElement(claimableBalanceJson).jsonObject["_links"]!!.jsonObject
        for (field in listOf("transactions", "operations")) {
            for (payload in listOf(requiredFields - field, requiredFields + (field to JsonNull))) {
                assertFailsWith<SerializationException>(field) {
                    json.decodeFromString<ClaimableBalanceResponse.Links>(JsonObject(payload).toString())
                }
            }
        }
    }
}
