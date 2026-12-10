package com.soneso.stellar.sdk.horizon.responses

import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.request.*
import io.ktor.http.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import com.soneso.stellar.sdk.horizon.exceptions.*
import com.soneso.stellar.sdk.isFatal

/**
 * Represents a page of objects in a paginated response.
 *
 * @param T The type of records in the page
 * @property records The list of records in this page
 * @property embedded The records supplied by the paged endpoint
 * @property links Navigation links for pagination, absent on payment path responses
 *
 * @see <a href="https://developers.stellar.org/api/introduction/pagination/">Page documentation</a>
 */
@Serializable
data class Page<T>(
    @SerialName("_embedded")
    val embedded: Embedded<T>,

    @SerialName("_links")
    val links: Links? = null
) : Response() {

    /**
     * Embedded records in the page response.
     */
    @Serializable
    data class Embedded<T>(
        @SerialName("records")
        val records: List<T>
    )

    /**
     * Returns the records in this page.
     * This is a convenience method to access records from the embedded object.
     */
    val records: List<T>
        get() = embedded.records

    /**
     * Links for navigating between pages.
     *
     * @property next Link to the next page of results
     * @property prev Link to the previous page of results; its href can be empty on trade aggregation pages
     * @property self Link to the current page
     */
    @Serializable
    data class Links(
        @SerialName("next")
        val next: Link,

        @SerialName("prev")
        val prev: Link,

        @SerialName("self")
        val self: Link
    )

    /**
     * Fetches the next page of results.
     *
     * @param httpClient The HTTP client to use for the request
     * @return The next page of results, or null when the page has no links
     * @throws NetworkException If the request fails
     * @throws BadRequestException If the request fails due to a bad request (4xx)
     * @throws BadResponseException If the request fails due to a bad response from the server (5xx other than 504)
     * @throws TooManyRequestsException If the request fails due to too many requests sent to the server
     * @throws RequestTimeoutException When Horizon returns HTTP 504 (Gateway Timeout)
     * @throws UnknownResponseException If the server returns an unknown status code
     * @throws ConnectionErrorException When the request cannot be executed due to connectivity problems or a client-side timeout
     */
    suspend inline fun <reified T> getNextPage(httpClient: HttpClient): Page<T>? {
        val pageLinks = links ?: return null
        val nextLink = pageLinks.next

        return try {
            val response = httpClient.get(nextLink.href)

            when (response.status.value) {
                in 200..299 -> response.body<Page<T>>()
                in 400..499 -> {
                    val body = response.body<String>()
                    when (response.status.value) {
                        429 -> throw TooManyRequestsException(response.status.value, body)
                        else -> throw BadRequestException(response.status.value, body)
                    }
                }
                in 500..599 -> {
                    val body = response.body<String>()
                    when (response.status.value) {
                        504 -> throw RequestTimeoutException(response.status.value, body)
                        else -> throw BadResponseException(response.status.value, body)
                    }
                }
                else -> {
                    val body = response.body<String>()
                    throw UnknownResponseException(response.status.value, body)
                }
            }
        } catch (e: NetworkException) {
            throw e
        } catch (e: Throwable) {
            // Throwable rather than Exception: on Kotlin/JS the HTTP engine reports
            // connectivity failures as kotlin.Error, which must surface as the
            // documented ConnectionErrorException instead of escaping unwrapped.
            if (isFatal(e)) throw e
            throw ConnectionErrorException(e)
        }
    }
}
