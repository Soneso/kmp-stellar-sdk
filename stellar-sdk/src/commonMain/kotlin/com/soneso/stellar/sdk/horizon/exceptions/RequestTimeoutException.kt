package com.soneso.stellar.sdk.horizon.exceptions

/**
 * Exception thrown when Horizon returns HTTP 504 (Gateway Timeout).
 *
 * Horizon returns 504 when a request does not complete in time. A submitted transaction that
 * timed out this way can still succeed, so check its status by hash before resubmitting it.
 * A client-side connect, socket or request timeout throws [ConnectionErrorException] instead.
 */
class RequestTimeoutException(
    message: String? = null,
    cause: Throwable? = null,
    code: Int? = null,
    body: String? = null
) : NetworkException(message, cause, code, body) {

    constructor(cause: Throwable) : this(
        message = "Request timeout: ${cause.message}",
        cause = cause,
        code = null,
        body = null
    )

    constructor(code: Int?, body: String?) : this(
        message = "Request timeout (code: $code)",
        cause = null,
        code = code,
        body = body
    )
}
