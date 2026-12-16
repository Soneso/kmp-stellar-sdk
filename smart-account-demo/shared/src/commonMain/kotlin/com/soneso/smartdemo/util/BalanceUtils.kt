package com.soneso.smartdemo.util

import com.ionspin.kotlin.bignum.integer.BigInteger
import com.soneso.smartdemo.config.DemoConfig
import com.soneso.smartdemo.state.DemoState
import com.soneso.smartdemo.token.DemoTokenService
import com.soneso.stellar.sdk.AssetTypeNative
import com.soneso.stellar.sdk.Network
import com.soneso.stellar.sdk.contract.ContractClient
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.xdr.SCValXdr
import kotlinx.coroutines.CancellationException

/**
 * Parses an i128 SCVal result from a token balance() call to a display string.
 *
 * DEMO uses 7 decimals (same as XLM), so [formatStroopsAsXlm] applies directly.
 * Balances that exceed Long range are returned as "0.0" — not expected in the demo.
 */
fun parseDemoBalance(scVal: SCValXdr): String {
    return when (scVal) {
        is SCValXdr.I128 -> {
            val bigInt = try { Scv.fromInt128(scVal) } catch (_: Exception) { return "0.0" }
            if (bigInt > BigInteger.fromLong(Long.MAX_VALUE) || bigInt < BigInteger.fromLong(Long.MIN_VALUE)) return "0.0"
            formatStroopsAsXlm(bigInt.longValue())
        }
        else -> "0.0"
    }
}

/**
 * Fetches the XLM balance for [contractId] via the Stellar Asset Contract (SAC).
 *
 * Creates a [SorobanServer] connection, calls getSACBalance for the native asset,
 * and returns the formatted balance string (e.g. "9995.0"). Returns "0.0" if the
 * account has no balance entry.
 */
suspend fun fetchXlmBalance(contractId: String): String {
    return SorobanServer(DemoConfig.RPC_URL).use { server ->
        val result = server.getSACBalance(
            contractId,
            AssetTypeNative,
            Network(DemoConfig.NETWORK_PASSPHRASE)
        )
        if (result.balanceEntry != null) {
            formatStroopsAsXlm(result.balanceEntry!!.amount)
        } else {
            "0.0"
        }
    }
}

/**
 * Fetches the DEMO token balance for [walletContractId].
 *
 * Creates a [ContractClient] for the DEMO token, invokes the balance() function
 * using the token admin account as the simulation source (always funded), and
 * returns the formatted balance string. Returns "0.0" if the DEMO contract is not
 * yet deployed or another non-cancellation error occurs.
 */
suspend fun fetchDemoBalance(walletContractId: String): String {
    val demoTokenContractId = DemoState.demoTokenContractId ?: return "0.0"
    val tokenClient = try {
        ContractClient.forContract(
            contractId = demoTokenContractId,
            rpcUrl = DemoConfig.RPC_URL,
            network = Network(DemoConfig.NETWORK_PASSPHRASE)
        )
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        return "0.0"
    }
    return try {
        val sourceAccountId = DemoTokenService.getAdminAccountId()
        val balanceResult = tokenClient.invoke<SCValXdr>(
            functionName = "balance",
            arguments = mapOf("id" to walletContractId),
            source = sourceAccountId,
            signer = null
        )
        parseDemoBalance(balanceResult)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        "0.0"
    } finally {
        tokenClient.close()
    }
}

/**
 * Refreshes both XLM and DEMO balances for [walletContractId] and updates [DemoState].
 *
 * Fetches XLM via SAC and DEMO via ContractClient sequentially. XLM errors propagate;
 * DEMO errors silently fall back to "0.0" (contract may not be deployed yet).
 * Coroutine cancellation propagates without replacing the DEMO balance. A balance that arrives
 * after the app disconnected or connected another wallet is dropped.
 *
 * @return True when both balances were shown for [walletContractId].
 */
suspend fun refreshAllBalances(walletContractId: String): Boolean =
    refreshAllBalances(walletContractId, BalanceReader())

/** Reads the balances of a wallet; tests inject delayed or failing reads. */
internal class BalanceReader(
    val xlm: suspend (String) -> String = ::fetchXlmBalance,
    val demo: suspend (String) -> String = ::fetchDemoBalance
)

internal suspend fun refreshAllBalances(walletContractId: String, reader: BalanceReader): Boolean {
    val xlmBalance = reader.xlm(walletContractId)
    if (DemoState.contractId != walletContractId) return false
    DemoState.updateBalance(xlmBalance)
    val demoBalance = reader.demo(walletContractId)
    if (DemoState.contractId != walletContractId) return false
    DemoState.updateDemoTokenBalance(demoBalance)
    return true
}
