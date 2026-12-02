package com.soneso.stellar.sdk.unitTests.horizon.responses

import com.soneso.stellar.sdk.AssetTypeCreditAlphaNum12
import com.soneso.stellar.sdk.AssetTypeCreditAlphaNum4
import com.soneso.stellar.sdk.AssetTypeNative
import com.soneso.stellar.sdk.horizon.responses.Asset
import com.soneso.stellar.sdk.horizon.responses.Link
import com.soneso.stellar.sdk.horizon.responses.OfferResponse
import com.soneso.stellar.sdk.horizon.responses.Price
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfferResponseTest {

    private val json = Json { ignoreUnknownKeys = true }

    private val offerJson = """
    {
        "id": "12345",
        "paging_token": "12345",
        "seller": "GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7",
        "selling": {
            "asset_type": "native"
        },
        "buying": {
            "asset_type": "credit_alphanum4",
            "asset_code": "USD",
            "asset_issuer": "GCDNJUBQSX7AJWLJACMJ7I4BC3Z47BQUTMHEICZLE6MU4KQBRYG5JY6B"
        },
        "amount": "1000.0000000",
        "price_r": {
            "n": 1,
            "d": 2
        },
        "price": "0.5000000",
        "last_modified_ledger": 7654321,
        "last_modified_time": "2021-01-01T00:00:00Z",
        "sponsor": "GBVFTZL5HIPT4PFQVTZVIWR77V7LWYCXU4CLYWWHHOEXB64XPG5LDMTU",
        "_links": {
            "self": {"href": "https://horizon.stellar.org/offers/12345"},
            "offer_maker": {"href": "https://horizon.stellar.org/accounts/GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7"}
        }
    }
    """.trimIndent()

    @Test
    fun testDeserialization() {
        val offer = json.decodeFromString<OfferResponse>(offerJson)
        assertEquals("12345", offer.id)
        assertEquals("12345", offer.pagingToken)
        assertEquals("GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7", offer.seller)
        assertEquals("1000.0000000", offer.amount)
        assertEquals("0.5000000", offer.price)
        val requiredLastModifiedLedger: Long = offer.lastModifiedLedger
        assertEquals(7654321L, requiredLastModifiedLedger)
        assertEquals("2021-01-01T00:00:00Z", offer.lastModifiedTime)
        assertEquals("GBVFTZL5HIPT4PFQVTZVIWR77V7LWYCXU4CLYWWHHOEXB64XPG5LDMTU", offer.sponsor)
    }

    @Test
    fun testSellingAsset() {
        val offer = json.decodeFromString<OfferResponse>(offerJson)
        assertEquals("native", offer.sellingAsset.assetType)
        assertTrue(offer.sellingAsset.isNative())
    }

    @Test
    fun testBuyingAsset() {
        val offer = json.decodeFromString<OfferResponse>(offerJson)
        assertEquals("credit_alphanum4", offer.buyingAsset.assetType)
        assertEquals("USD", offer.buyingAsset.assetCode)
        assertEquals("GCDNJUBQSX7AJWLJACMJ7I4BC3Z47BQUTMHEICZLE6MU4KQBRYG5JY6B", offer.buyingAsset.assetIssuer)
    }

    @Test
    fun testPriceR() {
        val offer = json.decodeFromString<OfferResponse>(offerJson)
        assertEquals(1L, offer.priceR.numerator)
        assertEquals(2L, offer.priceR.denominator)
    }

    @Test
    fun testLinks() {
        val offer = json.decodeFromString<OfferResponse>(offerJson)
        assertTrue(offer.links.self.href.contains("offers/12345"))
        assertTrue(offer.links.offerMaker.href.contains("accounts/"))
    }

    @Test
    fun testMinimalDeserialization() {
        val minimalJson = """
        {
            "last_modified_ledger": 1,
            "id": "1",
            "paging_token": "1",
            "seller": "GTEST",
            "selling": {"asset_type": "native"},
            "buying": {"asset_type": "native"},
            "amount": "0",
            "price_r": {"n": 1, "d": 1},
            "price": "1.0",
            "_links": {
                "self": {"href": "https://example.com/self"},
                "offer_maker": {"href": "https://example.com/maker"}
            }
        }
        """.trimIndent()
        val offer = json.decodeFromString<OfferResponse>(minimalJson)
        assertEquals("1", offer.id)
        assertEquals(1L, offer.lastModifiedLedger)
        assertNull(offer.lastModifiedTime)
        assertNull(offer.sponsor)
    }

    @Test
    fun testOfferResponseDeserializationWithAllFields() {
        val comprehensiveJson = """
        {
            "id": "4611686018427387905",
            "paging_token": "4611686018427387905",
            "seller": "GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7",
            "selling": {
                "asset_type": "credit_alphanum4",
                "asset_code": "USD",
                "asset_issuer": "GCDNJUBQSX7AJWLJACMJ7I4BC3Z47BQUTMHEICZLE6MU4KQBRYG5JY6B"
            },
            "buying": {
                "asset_type": "native"
            },
            "amount": "1000.0000000",
            "price_r": {
                "n": 5,
                "d": 2
            },
            "price": "2.5000000",
            "last_modified_ledger": 32069474,
            "last_modified_time": "2021-01-01T12:00:00Z",
            "sponsor": "GBVFTZL5HIPT4PFQVTZVIWR77V7LWYCXU4CLYWWHHOEXB64XPG5LDMTU",
            "_links": {
                "self": {
                    "href": "https://horizon.stellar.org/offers/4611686018427387905",
                    "templated": false
                },
                "offer_maker": {
                    "href": "https://horizon.stellar.org/accounts/GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7"
                }
            }
        }
        """.trimIndent()

        val offer = json.decodeFromString<OfferResponse>(comprehensiveJson)

        assertEquals("4611686018427387905", offer.id)
        assertEquals("GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7", offer.seller)
        assertEquals("credit_alphanum4", offer.sellingAsset.assetType)
        assertEquals("USD", offer.sellingAsset.assetCode)
        assertEquals("GCDNJUBQSX7AJWLJACMJ7I4BC3Z47BQUTMHEICZLE6MU4KQBRYG5JY6B", offer.sellingAsset.assetIssuer)
        assertEquals("native", offer.buyingAsset.assetType)
        assertNull(offer.buyingAsset.assetCode)
        assertNull(offer.buyingAsset.assetIssuer)
        assertEquals("1000.0000000", offer.amount)
        assertEquals(5L, offer.priceR.numerator)
        assertEquals(2L, offer.priceR.denominator)
        assertEquals("2.5000000", offer.price)
        assertEquals(32069474L, offer.lastModifiedLedger)
        assertEquals("2021-01-01T12:00:00Z", offer.lastModifiedTime)
        assertEquals("GBVFTZL5HIPT4PFQVTZVIWR77V7LWYCXU4CLYWWHHOEXB64XPG5LDMTU", offer.sponsor)

        val buyingSdkAsset = offer.buying
        assertTrue(buyingSdkAsset is AssetTypeNative)
        val sellingSdkAsset = offer.selling
        assertTrue(sellingSdkAsset is AssetTypeCreditAlphaNum4)
        if (sellingSdkAsset is AssetTypeCreditAlphaNum4) {
            assertEquals("USD", sellingSdkAsset.code)
            assertEquals("GCDNJUBQSX7AJWLJACMJ7I4BC3Z47BQUTMHEICZLE6MU4KQBRYG5JY6B", sellingSdkAsset.issuer)
        }

        assertEquals("https://horizon.stellar.org/offers/4611686018427387905", offer.links.self.href)
        assertEquals(false, offer.links.self.templated)
        assertNull(offer.links.offerMaker.templated)
    }

    @Test
    fun testOfferResponseWithCredit12AndNullableFields() {
        val credit12Json = """
        {
            "id": "minimal-offer",
            "paging_token": "minimal-paging",
            "seller": "GBVFTZL5HIPT4PFQVTZVIWR77V7LWYCXU4CLYWWHHOEXB64XPG5LDMTU",
            "selling": {
                "asset_type": "native"
            },
            "buying": {
                "asset_type": "credit_alphanum12",
                "asset_code": "LONGASSETCD",
                "asset_issuer": "GCDNJUBQSX7AJWLJACMJ7I4BC3Z47BQUTMHEICZLE6MU4KQBRYG5JY6B"
            },
            "amount": "50.0000000",
            "price_r": {
                "n": 1,
                "d": 10
            },
            "price": "0.1000000",
            "last_modified_ledger": 1,
            "last_modified_time": null,
            "sponsor": null,
            "_links": {
                "self": {
                    "href": "https://horizon.stellar.org/offers/minimal",
                    "templated": true
                },
                "offer_maker": {
                    "href": "https://horizon.stellar.org/accounts/GBVFTZL5HIPT4PFQVTZVIWR77V7LWYCXU4CLYWWHHOEXB64XPG5LDMTU",
                    "templated": false
                }
            }
        }
        """.trimIndent()

        val offer = json.decodeFromString<OfferResponse>(credit12Json)

        assertEquals("minimal-offer", offer.id)
        assertEquals("native", offer.sellingAsset.assetType)
        assertEquals("credit_alphanum12", offer.buyingAsset.assetType)
        assertEquals("LONGASSETCD", offer.buyingAsset.assetCode)
        assertEquals(1L, offer.priceR.numerator)
        assertEquals(10L, offer.priceR.denominator)
        assertEquals(1L, offer.lastModifiedLedger)
        assertNull(offer.lastModifiedTime)
        assertNull(offer.sponsor)

        val sellingSdkAsset = offer.selling
        assertTrue(sellingSdkAsset is AssetTypeNative)
        val buyingSdkAsset = offer.buying
        assertTrue(buyingSdkAsset is AssetTypeCreditAlphaNum12)
        if (buyingSdkAsset is AssetTypeCreditAlphaNum12) {
            assertEquals("LONGASSETCD", buyingSdkAsset.code)
        }

        assertEquals(true, offer.links.self.templated)
        assertEquals(false, offer.links.offerMaker.templated)
    }

    @Test
    fun testOfferResponseLinksDirectConstruction() {
        val links = OfferResponse.Links(
            self = Link("https://test.self", true),
            offerMaker = Link("https://test.maker", false)
        )

        assertEquals("https://test.self", links.self.href)
        assertEquals("https://test.maker", links.offerMaker.href)
        assertEquals(true, links.self.templated)
        assertEquals(false, links.offerMaker.templated)
    }

    @Test
    fun testOfferResponseComputedPropertiesEdgeCases() {
        val edgeCaseJson = """
        {
            "last_modified_ledger": 1,
            "id": "edge-case-offer",
            "paging_token": "edge-case-paging",
            "seller": "GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7",
            "selling": {
                "asset_type": "credit_alphanum4",
                "asset_code": "EUR",
                "asset_issuer": "GBVFTZL5HIPT4PFQVTZVIWR77V7LWYCXU4CLYWWHHOEXB64XPG5LDMTU"
            },
            "buying": {
                "asset_type": "credit_alphanum4",
                "asset_code": "USD",
                "asset_issuer": "GCDNJUBQSX7AJWLJACMJ7I4BC3Z47BQUTMHEICZLE6MU4KQBRYG5JY6B"
            },
            "amount": "100.0000000",
            "price_r": {
                "n": 11,
                "d": 10
            },
            "price": "1.1000000",
            "_links": {
                "self": {"href": "https://test.offer"},
                "offer_maker": {"href": "https://test.maker"}
            }
        }
        """.trimIndent()

        val offer = json.decodeFromString<OfferResponse>(edgeCaseJson)

        val sellingSdkAsset = offer.selling
        assertTrue(sellingSdkAsset is AssetTypeCreditAlphaNum4)
        if (sellingSdkAsset is AssetTypeCreditAlphaNum4) {
            assertEquals("EUR", sellingSdkAsset.code)
            assertEquals("GBVFTZL5HIPT4PFQVTZVIWR77V7LWYCXU4CLYWWHHOEXB64XPG5LDMTU", sellingSdkAsset.issuer)
        }
        val buyingSdkAsset = offer.buying
        assertTrue(buyingSdkAsset is AssetTypeCreditAlphaNum4)
        if (buyingSdkAsset is AssetTypeCreditAlphaNum4) {
            assertEquals("USD", buyingSdkAsset.code)
            assertEquals("GCDNJUBQSX7AJWLJACMJ7I4BC3Z47BQUTMHEICZLE6MU4KQBRYG5JY6B", buyingSdkAsset.issuer)
        }
    }

    private fun directLinks() = OfferResponse.Links(
        self = Link("https://horizon.stellar.org/offers/8001"),
        offerMaker = Link("https://horizon.stellar.org/accounts/GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7")
    )

    private fun directOffer() = OfferResponse(
        id = "8001",
        pagingToken = "8001",
        seller = "GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7",
        sellingAsset = Asset("credit_alphanum4", "USD", "GCDNJUBQSX7AJWLJACMJ7I4BC3Z47BQUTMHEICZLE6MU4KQBRYG5JY6B"),
        buyingAsset = Asset("native"),
        amount = "500.0000000",
        priceR = Price(numerator = 11, denominator = 10),
        price = "1.1000000",
        lastModifiedLedger = 51002L,
        lastModifiedTime = "2024-06-07T08:09:10Z",
        sponsor = "GDUKMGUGDZQK6YHYA5Z6AY2G4XDSZPSZ3SW5UN3ARVMO6QSRDWP5YLEX",
        links = directLinks()
    )

    private fun minimalOffer() = OfferResponse(
        id = "8002",
        pagingToken = "8002",
        seller = "GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7",
        sellingAsset = Asset("native"),
        buyingAsset = Asset("credit_alphanum12", "LONGASSET", "GBVFTZL5HIPT4PFQVTZVIWR77V7LWYCXU4CLYWWHHOEXB64XPG5LDMTU"),
        amount = "1.0000000",
        priceR = Price(numerator = 1, denominator = 1),
        price = "1.0000000",
        links = directLinks(),
        lastModifiedLedger = 1L
    )

    @Test
    fun testConstructionAndSerializationRoundTrip() {
        val offer = directOffer()

        val encoded = json.encodeToString(OfferResponse.serializer(), offer)
        val encodedObject = json.parseToJsonElement(encoded).jsonObject

        assertEquals(
            setOf(
                "id", "paging_token", "seller", "selling", "buying", "amount",
                "price_r", "price", "last_modified_ledger", "last_modified_time", "sponsor", "_links"
            ),
            encodedObject.keys
        )
        assertEquals("GAAZI4TCR3TY5OJHCTJC2A4QSY6CJWJH5IAJTGKIN2ER7LBNVKOCCWN7", encodedObject["seller"]!!.jsonPrimitive.content)
        assertEquals("500.0000000", encodedObject["amount"]!!.jsonPrimitive.content)
        assertEquals("1.1000000", encodedObject["price"]!!.jsonPrimitive.content)
        assertEquals("51002", encodedObject["last_modified_ledger"]!!.jsonPrimitive.content)

        val decoded = json.decodeFromString(OfferResponse.serializer(), encoded)
        assertEquals(offer, decoded)
        assertEquals(11L, decoded.priceR.numerator)
        assertEquals(10L, decoded.priceR.denominator)
        assertEquals("GDUKMGUGDZQK6YHYA5Z6AY2G4XDSZPSZ3SW5UN3ARVMO6QSRDWP5YLEX", decoded.sponsor)
        assertEquals("2024-06-07T08:09:10Z", decoded.lastModifiedTime)

        val selling = decoded.selling
        assertTrue(selling is AssetTypeCreditAlphaNum4)
        assertEquals("USD", (selling as AssetTypeCreditAlphaNum4).code)
        assertEquals("GCDNJUBQSX7AJWLJACMJ7I4BC3Z47BQUTMHEICZLE6MU4KQBRYG5JY6B", selling.issuer)
        assertTrue(decoded.buying is AssetTypeNative)
    }

    @Test
    fun testMinimalConstructionAppliesDefaults() {
        val offer = minimalOffer()

        assertEquals(1L, offer.lastModifiedLedger)
        assertNull(offer.lastModifiedTime)
        assertNull(offer.sponsor)

        val encoded = json.encodeToString(OfferResponse.serializer(), offer)
        assertEquals(
            setOf("id", "paging_token", "seller", "selling", "buying", "amount", "price_r", "price", "_links", "last_modified_ledger"),
            json.parseToJsonElement(encoded).jsonObject.keys
        )

        val decoded = json.decodeFromString(OfferResponse.serializer(), encoded)
        assertEquals(offer, decoded)
        assertTrue(decoded.selling is AssetTypeNative)
        val buying = decoded.buying
        assertTrue(buying is AssetTypeCreditAlphaNum12)
        assertEquals("LONGASSET", (buying as AssetTypeCreditAlphaNum12).code)
    }

    @Test
    fun testInstancesWithDifferentFieldsAreNotEqual() {
        val offer = directOffer()
        assertNotEquals(offer, minimalOffer())
        assertNotEquals(offer, offer.copy(sponsor = null))
        assertNotEquals(offer, offer.copy(priceR = Price(1, 2)))
        assertEquals(offer, directOffer())
        assertEquals(offer.hashCode(), directOffer().hashCode())
    }

    @Test
    fun testRequiredFields() {
        val requiredFields = json.parseToJsonElement(offerJson).jsonObject
        for (payload in listOf(requiredFields - "last_modified_ledger", requiredFields + ("last_modified_ledger" to JsonNull))) {
            assertFailsWith<SerializationException>("last_modified_ledger") {
                json.decodeFromString<OfferResponse>(JsonObject(payload).toString())
            }
        }
    }
}
