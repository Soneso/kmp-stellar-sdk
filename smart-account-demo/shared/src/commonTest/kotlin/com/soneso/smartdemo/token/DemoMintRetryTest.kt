package com.soneso.smartdemo.token

import com.ionspin.kotlin.bignum.integer.BigInteger
import com.soneso.smartdemo.config.DemoConfig
import com.soneso.stellar.sdk.Address
import com.soneso.stellar.sdk.KeyPair
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.contract.ClientOptions
import com.soneso.stellar.sdk.contract.SACClient
import com.soneso.stellar.sdk.contract.exception.TransactionFailedException
import com.soneso.stellar.sdk.xdr.Int64Xdr
import com.soneso.stellar.sdk.xdr.InvokeHostFunctionResultCodeXdr
import com.soneso.stellar.sdk.xdr.InvokeHostFunctionResultXdr
import com.soneso.stellar.sdk.xdr.OperationResultTrXdr
import com.soneso.stellar.sdk.xdr.OperationResultXdr
import com.soneso.stellar.sdk.xdr.TransactionResultCodeXdr
import com.soneso.stellar.sdk.xdr.TransactionResultExtXdr
import com.soneso.stellar.sdk.xdr.TransactionResultResultXdr
import com.soneso.stellar.sdk.xdr.TransactionResultXdr
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DemoMintRetryTest {

    /** Stands for a mint the network refused with insufficient_refundable_fee. */
    private class Refusal : Exception("insufficient_refundable_fee")

    private val isRefusal: (Throwable) -> Boolean = { it is Refusal }

    private fun failedInvoke(code: InvokeHostFunctionResultCodeXdr) = TransactionResultXdr(
        feeCharged = Int64Xdr(100),
        result = TransactionResultResultXdr.Results(
            TransactionResultCodeXdr.txFAILED,
            listOf(OperationResultXdr.Tr(OperationResultTrXdr.InvokeHostFunctionResult(InvokeHostFunctionResultXdr.Void(code))))
        ),
        ext = TransactionResultExtXdr.Void
    )

    /** A failed mint as the SDK reports it when no transaction result came back. */
    private suspend fun failedMintWithoutResult(): TransactionFailedException {
        val sac = SACClient.readOnlyForContractId(DemoConfig.NATIVE_TOKEN_CONTRACT, Network.TESTNET, DemoConfig.RPC_URL)
        val source = Address(SACClient.READ_ONLY_SOURCE_ACCOUNT_ID)
        val options = ClientOptions(
            sourceAccountKeyPair = KeyPair.fromAccountId(SACClient.READ_ONLY_SOURCE_ACCOUNT_ID),
            contractId = sac.contractId,
            network = Network.TESTNET,
            rpcUrl = DemoConfig.RPC_URL,
            simulate = false
        )
        return TransactionFailedException("Transaction failed", sac.transfer(source, source, BigInteger.ONE, options))
    }

    // A test cannot attach a transaction result to a TransactionFailedException (the SDK keeps the
    // response setter private), so the default predicate is checked here only on a failure without
    // a result; the result codes are checked on the TransactionResultXdr overload below.
    @Test
    fun aFailedMintWithoutAResultIsNotSubmittedAgain() = runTest {
        var calls = 0
        val failure = failedMintWithoutResult()
        val thrown = assertFailsWith<TransactionFailedException> {
            retryOnceOnRefundableFeeRefusal {
                calls++
                throw failure
            }
        }
        assertSame(failure, thrown)
        assertEquals(1, calls)
    }

    @Test
    fun aRefusedMintIsBuiltAndSubmittedOnceMore() = runTest {
        var calls = 0
        val result = retryOnceOnRefundableFeeRefusal(isRefusal) {
            calls++
            if (calls == 1) throw Refusal()
            "minted"
        }
        assertEquals("minted", result)
        assertEquals(2, calls)
    }

    @Test
    fun aSecondRefusalPropagatesAfterTwoSubmissions() = runTest {
        var calls = 0
        val second = Refusal()
        val thrown = assertFailsWith<Refusal> {
            retryOnceOnRefundableFeeRefusal(isRefusal) {
                calls++
                throw if (calls == 1) Refusal() else second
            }
        }
        assertSame(second, thrown)
        assertEquals(2, calls)
    }

    @Test
    fun anyOtherFailurePropagatesWithoutARetry() = runTest {
        var calls = 0
        val timeout = IllegalStateException("Waited 30 seconds for transaction to complete")
        val thrown = assertFailsWith<IllegalStateException> {
            retryOnceOnRefundableFeeRefusal {
                calls++
                throw timeout
            }
        }
        assertSame(timeout, thrown)
        assertEquals(1, calls)
    }

    @Test
    fun aSuccessfulMintRunsOnce() = runTest {
        var calls = 0
        retryOnceOnRefundableFeeRefusal(isRefusal) { calls++ }
        assertEquals(1, calls)
    }

    @Test
    fun onlyTheRefundableFeeResultCodeCountsAsARefusal() {
        assertTrue(isRefundableFeeRefusal(failedInvoke(InvokeHostFunctionResultCodeXdr.INVOKE_HOST_FUNCTION_INSUFFICIENT_REFUNDABLE_FEE)))
        for (code in InvokeHostFunctionResultCodeXdr.entries) {
            if (code == InvokeHostFunctionResultCodeXdr.INVOKE_HOST_FUNCTION_INSUFFICIENT_REFUNDABLE_FEE) continue
            if (code == InvokeHostFunctionResultCodeXdr.INVOKE_HOST_FUNCTION_SUCCESS) continue
            assertFalse(isRefundableFeeRefusal(failedInvoke(code)), code.name)
        }
        assertFalse(isRefundableFeeRefusal(null as TransactionResultXdr?))
        assertFalse(
            isRefundableFeeRefusal(
                TransactionResultXdr(
                    feeCharged = Int64Xdr(100),
                    result = TransactionResultResultXdr.Void(TransactionResultCodeXdr.txTOO_LATE),
                    ext = TransactionResultExtXdr.Void
                )
            )
        )
    }

    @Test
    fun aFailureWithoutATransactionResultIsNotARefusal() {
        assertFalse(isRefundableFeeRefusal(IllegalStateException("simulation failed")))
    }
}
