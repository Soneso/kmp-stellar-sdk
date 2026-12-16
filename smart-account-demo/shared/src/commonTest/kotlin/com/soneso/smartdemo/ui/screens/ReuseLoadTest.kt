package com.soneso.smartdemo.ui.screens

import com.soneso.smartdemo.flows.delegatedSigner
import com.soneso.smartdemo.flows.passkeySigner
import com.soneso.smartdemo.state.ActivityLogState
import com.soneso.smartdemo.state.LogLevel
import com.soneso.stellar.sdk.smartaccount.core.ExternalSigner
import com.soneso.stellar.sdk.smartaccount.core.SmartAccountSigner
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReuseLoadTest {
    @BeforeTest
    fun before() = ActivityLogState.clear()

    @AfterTest
    fun after() = ActivityLogState.clear()

    /** Cancels the calling coroutine, then suspends so the cancellation takes effect. */
    private suspend fun cancelHere(): Nothing {
        currentCoroutineContext().cancel()
        yield()
        error("unreachable")
    }

    @Test
    fun aFailedPasskeyLoadSetsTheSignersErrorAfterClearingTheOldOne() = runTest {
        val changes = mutableListOf<Map<String, String>>()
        val start = mapOf("signers" to "old", "ruleName" to "required")
        val result = loadReusablePasskeys(start, { changes += it }) { throw IllegalStateException("rpc down") }
        assertNull(result)
        assertEquals(
            listOf(
                mapOf("ruleName" to "required"),
                mapOf("signers" to "Failed to load passkeys: rpc down", "ruleName" to "required")
            ),
            changes
        )
        assertEquals(listOf(LogLevel.ERROR to "Failed to load passkeys: rpc down"), ActivityLogState.entries.map { it.level to it.message })
    }

    @Test
    fun aRetryThatLoadsClearsTheSignersError() = runTest {
        val changes = mutableListOf<Map<String, String>>()
        val loaded = listOf(passkeySigner(2))
        val result = loadReusablePasskeys(mapOf("signers" to "Failed to load passkeys: rpc down"), { changes += it }) { loaded }
        assertEquals<List<ExternalSigner>?>(loaded, result)
        assertEquals(listOf(emptyMap<String, String>()), changes)
    }

    @Test
    fun aCancelledPasskeyLoadShowsNoError() = runTest {
        val changes = mutableListOf<Map<String, String>>()
        val job = launch { loadReusablePasskeys(emptyMap(), { changes += it }) { cancelHere() } }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(listOf(emptyMap<String, String>()), changes)
        assertEquals(emptyList(), ActivityLogState.entries.toList())
    }

    @Test
    fun aFailedReuseListLoadNamesTheListAndLetsTheRuleLoadFinish() = runTest {
        val errors = mutableListOf<String>()
        val result = loadReuseSigners(onError = { errors += it }) { throw IllegalStateException("rpc down") }
        assertNull(result)
        assertEquals(listOf("Failed to load the signers to reuse: rpc down"), errors)
    }

    @Test
    fun aLoadedReuseListIsReturnedWithoutError() = runTest {
        val errors = mutableListOf<String>()
        val signers = listOf<SmartAccountSigner>(passkeySigner(2), delegatedSigner(7))
        assertEquals<List<SmartAccountSigner>?>(signers, loadReuseSigners(onError = { errors += it }) { signers })
        assertEquals(emptyList(), errors)
    }

    @Test
    fun aCancelledReuseListLoadShowsNoError() = runTest {
        val errors = mutableListOf<String>()
        val job = launch { loadReuseSigners(onError = { errors += it }) { cancelHere() } }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(emptyList(), errors)
    }
}
