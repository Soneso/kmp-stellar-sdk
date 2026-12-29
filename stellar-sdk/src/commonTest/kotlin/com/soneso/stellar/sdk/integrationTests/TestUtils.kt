package com.soneso.stellar.sdk.integrationTests

import com.soneso.stellar.sdk.FriendBot
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.horizon.HorizonServer
import com.soneso.stellar.sdk.isFatal
import com.soneso.stellar.sdk.rpc.SorobanServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * Runs the [body] of a live test on a real dispatcher and fails it after [timeout].
 *
 * Every `delay` of the test and of the SDK takes its real time; directly inside [runTest] it
 * would be skipped. A test returns the result of this function, because JavaScript waits for the
 * promise in it.
 */
fun liveTest(timeout: Duration, body: suspend CoroutineScope.() -> Unit): TestResult =
    runTest(timeout = timeout) { withContext(Dispatchers.Default, body) }

/**
 * Delays for [timeMillis] of real time, also directly inside [runTest], which skips a plain `delay`.
 */
suspend fun realDelay(timeMillis: Long) {
    withContext(Dispatchers.Default) { delay(timeMillis) }
}

/** Pause before a second request to Friendbot after a refusal. */
private const val FRIENDBOT_RETRY_MILLIS = 5_000L

/** Maximum elapsed time to wait for a funded account, including the time of the lookups. */
private const val VISIBILITY_TIMEOUT_MILLIS = 90_000L

/** Pause after a round in which an endpoint did not serve the account. */
private const val POLL_INTERVAL_MILLIS = 3_000L

/** Pause between rounds in which every endpoint served the account. */
private const val CONFIRMATION_INTERVAL_MILLIS = 1_000L

/** Consecutive rounds in which every endpoint has to serve the account. */
private const val REQUIRED_CONSECUTIVE_SUCCESSES = 3

/**
 * Funds [accountId] via Friendbot and waits until the account is visible to the
 * given endpoints.
 *
 * A Friendbot success does not imply the account can be served yet: Soroban RPC
 * and Horizon ingest ledgers independently, and on a busy network either can
 * trail by tens of seconds. A deploy or submission issued immediately after
 * funding then fails with "account not found". Both endpoints also answer from
 * load-balanced replicas that can disagree while ingestion converges, so a
 * single successful lookup is weak evidence; this helper requires three
 * consecutive rounds in which every given endpoint serves the account before it
 * returns.
 *
 * Friendbot is asked a second time when it refuses. Two refusals do not end the
 * wait: Friendbot also refuses an account it has already funded, and its answer
 * to the first request can get lost.
 *
 * Pass the server instance(s) the test uses; at least one is required. The
 * caller keeps ownership of the servers.
 *
 * @param accountId Account to fund and await
 * @param rpc Soroban RPC server that must serve the account, or null
 * @param horizon Horizon server that must serve the account, or null
 * @param useFuturenet Fund via the Futurenet Friendbot instead of testnet
 * @throws IllegalStateException If the account is not visible within 90 seconds;
 *         the message names the answers of Friendbot and each endpoint's last
 *         answer, and a failure among these is chained as the cause
 */
suspend fun fundTestAccountAndAwaitVisibility(
    accountId: String,
    rpc: SorobanServer? = null,
    horizon: HorizonServer? = null,
    useFuturenet: Boolean = false
) {
    require(rpc != null || horizon != null) {
        "At least one of rpc or horizon must be provided to await visibility"
    }

    var friendbotRefusal = askFriendbot(accountId, useFuturenet)
    if (friendbotRefusal != null) {
        realDelay(FRIENDBOT_RETRY_MILLIS)
        friendbotRefusal = askFriendbot(accountId, useFuturenet)?.let { "$friendbotRefusal, then $it" }
    }

    var streak = 0
    val start = TimeSource.Monotonic.markNow()

    while (true) {
        val rpcFailure = rpc?.let { failureOf { it.getAccount(accountId) } }
        val horizonFailure = horizon?.let { failureOf { it.accounts().account(accountId) } }
        val roundOk = rpcFailure == null && horizonFailure == null

        streak = if (roundOk) streak + 1 else 0
        if (streak >= REQUIRED_CONSECUTIVE_SUCCESSES) {
            return
        }
        if (start.elapsedNow().inWholeMilliseconds >= VISIBILITY_TIMEOUT_MILLIS) {
            val message = buildString {
                append("Account $accountId was not served consistently within ")
                append("$VISIBILITY_TIMEOUT_MILLIS ms after Friendbot ")
                append(friendbotRefusal?.let { "refused twice: $it" } ?: "funded it")
                if (rpc != null) append("; last RPC answer: ${rpcFailure?.message ?: "account served"}")
                if (horizon != null) append("; last Horizon answer: ${horizonFailure?.message ?: "account served"}")
            }
            throw IllegalStateException(message, rpcFailure ?: horizonFailure)
        }
        realDelay(if (roundOk) CONFIRMATION_INTERVAL_MILLIS else POLL_INTERVAL_MILLIS)
    }
}

/** Returns the failure of [lookup], null when it succeeds. A cancellation is thrown. */
private suspend fun failureOf(lookup: suspend () -> Unit): Exception? =
    try {
        lookup()
        null
    } catch (e: Exception) {
        if (isFatal(e)) throw e
        e
    }

/**
 * Asks Friendbot to fund [accountId]. Returns null when it did, otherwise what
 * [FriendBot] tells about the refusal.
 */
private suspend fun askFriendbot(accountId: String, useFuturenet: Boolean): String? {
    val funded = try {
        if (useFuturenet) {
            FriendBot.fundFuturenetAccount(accountId)
        } else {
            FriendBot.fundTestnetAccount(accountId)
        }
    } catch (e: Exception) {
        if (isFatal(e)) throw e
        return e.toString()
    }
    return if (funded) null else "an HTTP status other than 2xx"
}

/**
 * [fundTestAccountAndAwaitVisibility] variant for tests that hold no
 * [SorobanServer] instance: builds an RPC client for [rpcUrl], owns it for the
 * duration of the call, and closes it before returning.
 */
suspend fun fundTestAccountAndAwaitVisibility(
    accountId: String,
    rpcUrl: String,
    useFuturenet: Boolean = false
) {
    SorobanServer(rpcUrl).use { rpc ->
        fundTestAccountAndAwaitVisibility(accountId, rpc = rpc, useFuturenet = useFuturenet)
    }
}

/**
 * Creates [count] new testnet accounts at the same time and waits for each as
 * [fundTestAccountAndAwaitVisibility] does.
 */
suspend fun fundedKeyPairs(
    count: Int,
    rpc: SorobanServer? = null,
    horizon: HorizonServer? = null
): List<KeyPair> = coroutineScope {
    List(count) {
        async {
            val keyPair = KeyPair.random()
            fundTestAccountAndAwaitVisibility(keyPair.getAccountId(), rpc, horizon)
            keyPair
        }
    }.awaitAll()
}
