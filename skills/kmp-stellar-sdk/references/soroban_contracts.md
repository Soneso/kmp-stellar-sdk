# Soroban Smart Contracts Reference

All code uses the KMP Stellar SDK. Import the SDK package:

Code examples assume a `suspend` calling context and these imports:

```kotlin
import com.soneso.stellar.sdk.*
import com.soneso.stellar.sdk.contract.*
import com.soneso.stellar.sdk.rpc.*
import com.soneso.stellar.sdk.rpc.responses.*
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.xdr.*
```

```kotlin
import com.soneso.stellar.sdk.*
import com.soneso.stellar.sdk.contract.*
import com.soneso.stellar.sdk.rpc.SorobanServer
import com.soneso.stellar.sdk.scval.Scv
import com.soneso.stellar.sdk.xdr.*
```

## Table of Contents

- [High-Level: ContractClient](#high-level-contractclient)
  - [Install WASM Code](#install-wasm-code)
  - [Deploy Contract Instance](#deploy-contract-instance)
  - [Deploy with Constructor Arguments](#deploy-with-constructor-arguments)
  - [Invoke Contract Methods](#invoke-contract-methods)
  - [Result Parsing with funcResToNative](#result-parsing-with-funcrestonative)
  - [Multi-Auth Contract Invocation](#multi-auth-contract-invocation)
  - [Generated Contract Bindings](#generated-contract-bindings)
  - [Stellar Asset Contracts: SACClient](#stellar-asset-contracts-sacclient)
- [Low-Level: SorobanServer](#low-level-sorobanserver)
- [Argument Encoding with Scv](#argument-encoding-with-scv)
- [Automatic Type Conversion](#automatic-type-conversion)
- [Reading Contract Return Values](#reading-contract-return-values)
- [Reading Contract State](#reading-contract-state)
- [TTL Extension and Restore](#ttl-extension-and-restore)
- [Deploy Stellar Asset Contract (SAC)](#deploy-stellar-asset-contract-sac)
- [Contract Introspection](#contract-introspection)
- [Exception Handling](#exception-handling)

---

## High-Level: ContractClient

`ContractClient` handles simulation, signing, and submission automatically. Use this for most contract interactions.

### Install WASM Code

```kotlin
import java.io.File

val keyPair = KeyPair.fromSecretSeed("SCZANGBA5YHTNYVVV4C3U252E2B6P6F5T3U6MM63WBSBZATAQI3EBTQ4")
// WRONG: ContractClient.install() returns a hex string, NOT a ByteArray
// CORRECT: wasmId is a hex String ready to use with deployFromWasmId()
val wasmId: String = ContractClient.install(
    wasmBytes = File("contract.wasm").readBytes(),
    source = keyPair.getAccountId(),
    signer = keyPair,
    network = Network.TESTNET,
    rpcUrl = "https://soroban-testnet.stellar.org:443"
)
println("WASM hash: $wasmId")
```

### Deploy Contract Instance

One-step deploy (uploads WASM + deploys contract + loads spec):

```kotlin
import java.io.File

val keyPair = KeyPair.fromSecretSeed("SCZANGBA5YHTNYVVV4C3U252E2B6P6F5T3U6MM63WBSBZATAQI3EBTQ4")
val client: ContractClient = ContractClient.deploy(
    wasmBytes = File("contract.wasm").readBytes(),
    source = keyPair.getAccountId(),
    signer = keyPair,
    network = Network.TESTNET,
    rpcUrl = "https://soroban-testnet.stellar.org:443"
)
println("Contract ID: ${client.contractId}")
```

Two-step deploy (reuse WASM for multiple instances):

```kotlin
import java.io.File

val keyPair = KeyPair.fromSecretSeed("SCZANGBA5YHTNYVVV4C3U252E2B6P6F5T3U6MM63WBSBZATAQI3EBTQ4")
// Step 1: Install WASM once
val wasmId = ContractClient.install(
    wasmBytes = File("token.wasm").readBytes(),
    source = keyPair.getAccountId(),
    signer = keyPair,
    network = Network.TESTNET,
    rpcUrl = "https://soroban-testnet.stellar.org:443"
)

// Step 2: Deploy instances from WASM ID
// WRONG: deployFromWasmId takes List<SCValXdr> for constructorArgs, NOT Map
// CORRECT: use Scv helpers for manual XDR construction

// WRONG: Scv.toSymbol("MTK") for a token symbol arg -- crashes with UnreachableCodeReached
//        if the contract spec declares the param as SC_SPEC_TYPE_STRING, not SC_SPEC_TYPE_SYMBOL
// CORRECT: match the Scv method to the actual spec type:
//   SC_SPEC_TYPE_STRING -> Scv.toString()
//   SC_SPEC_TYPE_SYMBOL -> Scv.toSymbol()
// The Stellar token contract declares both name and symbol as SC_SPEC_TYPE_STRING.
val client = ContractClient.deployFromWasmId(
    wasmId = wasmId,
    constructorArgs = listOf(
        Scv.toString("MyToken"),  // name: SC_SPEC_TYPE_STRING
        Scv.toString("MTK"),      // symbol: SC_SPEC_TYPE_STRING (NOT toSymbol!)
        Scv.toUint32(7u)
    ),
    source = keyPair.getAccountId(),
    signer = keyPair,
    network = Network.TESTNET,
    rpcUrl = "https://soroban-testnet.stellar.org:443"
)
```

### Deploy from an External Reference (Protocol 28)

A CAP-85 external reference names an owner contract and a tag; the owner's persistent
entry under that tag holds the WASM hash the new instance runs. There is no install
step, and the one-step `deploy(wasmBytes)` has no external reference counterpart --
nothing is uploaded. `ContractClient.deployFromExternalRef` resolves the reference
before the transaction is built (`IllegalArgumentException` for a non-contract owner
before any request, `IllegalStateException` naming the owner and the tag for a missing
or malformed tag entry), loads the spec from the resolved WASM, and returns a ready
client:

```kotlin
val keyPair = KeyPair.fromSecretSeed("SCZANGBA5YHTNYVVV4C3U252E2B6P6F5T3U6MM63WBSBZATAQI3EBTQ4")
val client = ContractClient.deployFromExternalRef(
    executableOwner = "CAIBAEAQCAIBAEAQCAIBAEAQCAIBAEAQCAIBAEAQCAIBAEAQCAIBAODX",  // "C..." contract id holding the tag entry
    tag = "token-v1",               // matched byte for byte, encoded as UTF-8
    constructorArgs = listOf(Scv.toUint32(7u)),  // List<SCValXdr>, as for deployFromWasmId
    source = keyPair.getAccountId(),
    signer = keyPair,
    network = Network.TESTNET,
    rpcUrl = "https://soroban-testnet.stellar.org:443"
)
```

The `ContractClient` deployment paths (`deploy`, `deployFromWasmId`,
`deployFromExternalRef`) always submit the `CREATE_CONTRACT_V2` host function with
the constructor vector, empty when no args are given.
`InvokeHostFunctionOperation.createContractFromExternalRef(executableOwner: Address,
tag: String, address: Address, constructorArgs: List<SCValXdr>? = null, salt:
ByteArray? = null)` builds the underlying create operation directly, next to
`createContract`; these low-level builders emit plain `CREATE_CONTRACT` when no
constructor args are given and `CREATE_CONTRACT_V2` otherwise, and both
`createContractFromExternalRef` overloads throw `IllegalArgumentException` before
anything is built when `executableOwner` is not a contract address (only a contract
can hold the executable tag entry). Both entry points also take the tag as
`ByteArray` for tags that are not text; the String overloads encode as UTF-8.

`Address.deriveContractId(deployer: Address, salt: ByteArray, network: Network)`
(suspend) returns the contract id ("C...") a deployment creates. The id derives from
deployer, salt and network only (the executable does not enter it), so the address is
known before deploying. The salt is 32 raw bytes, not hex.

### Deploy with Constructor Arguments

The one-step `deploy()` accepts constructor args as `Map<String, Any?>` with automatic type conversion based on the contract spec. The two-step `deployFromWasmId()` accepts `List<SCValXdr>`.

**Always match the exact type from contract introspection** -- do not guess based on convention:

```kotlin
import java.io.File

val keyPair = KeyPair.fromSecretSeed("SCZANGBA5YHTNYVVV4C3U252E2B6P6F5T3U6MM63WBSBZATAQI3EBTQ4")
// WRONG: using toSymbol because "token names are symbols" -- crashes
// Scv.toSymbol("MyToken")  // WRONG if spec says String
// CORRECT: spec says String -> use Scv.toString; spec says Symbol -> use Scv.toSymbol

// One-step deploy with Map args (auto-converts based on spec):
val client = ContractClient.deploy(
    wasmBytes = File("token.wasm").readBytes(),
    constructorArgs = mapOf(
        "admin" to keyPair.getAccountId(),  // String -> Address (automatic)
        "decimal" to 7,                      // Int -> U32 (automatic)
        "name" to "MyToken",                // String -> String (automatic)
        "symbol" to "MTK"                  // String -> Symbol (automatic)
    ),
    source = keyPair.getAccountId(),
    signer = keyPair,
    network = Network.TESTNET,
    rpcUrl = "https://soroban-testnet.stellar.org:443"
)
```

### Invoke Contract Methods

Create a client for an existing contract, then use `invoke()`:

```kotlin
val amount = "100"
// toLong: from the previous steps of this flow
val client = ContractClient.forContract(
    contractId = "CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC",
    rpcUrl = "https://soroban-testnet.stellar.org:443",
    network = Network.TESTNET
)

// Read call -- auto-detected, simulation only, no signing needed
// WRONG: invoke() requires a source account even for reads
// CORRECT: pass source but signer = null for read-only calls

// WRONG: client.invoke(...) without a type parameter when parseResultXdrFn is null
// CORRECT: client.invoke<SCValXdr>(...) -- Kotlin cannot infer T when parseResultXdrFn is null
val balanceXdr: SCValXdr = client.invoke<SCValXdr>(
    functionName = "balance",
    arguments = mapOf("id" to keyPair.getAccountId()),
    source = keyPair.getAccountId(),
    signer = null  // null = read-only
)

// Write call -- auto-detected, simulates + signs + sends
val result: SCValXdr = client.invoke<SCValXdr>(
    functionName = "transfer",
    arguments = mapOf(
        "from" to keyPair.getAccountId(),
        "to" to "GCZJM35NKGVK47BB4SPBDV25477PZYIYPVVG453LPYFNXLS3FGHDXOCM",
        "amount" to 1000000
    ),
    source = keyPair.getAccountId(),
    signer = keyPair
)

// With custom result parser
val balance: Long = client.invoke(
    functionName = "balance",
    arguments = mapOf("id" to keyPair.getAccountId()),
    source = keyPair.getAccountId(),
    signer = null,
    parseResultXdrFn = { xdr -> Scv.fromInt128(xdr).toLong() }
)

// With custom options (higher fee, shorter timeout)
val result2: SCValXdr = client.invoke<SCValXdr>(
    functionName = "expensive_op",
    arguments = mapOf("data" to "value"),
    source = keyPair.getAccountId(),
    signer = keyPair,
    options = ClientOptions(
        sourceAccountKeyPair = keyPair,
        contractId = "CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC",
        network = Network.TESTNET,
        rpcUrl = "https://soroban-testnet.stellar.org:443",
        baseFee = 10000,
        transactionTimeout = 60
    )
)

// Discover available methods
val methods: Set<String> = client.getMethodNames() // {"transfer", "balance", ...}
```

### Result Parsing with funcResToNative

`funcResToNative` converts XDR results back to native Kotlin types using the contract spec:

```kotlin
// rpcUrl: from the previous steps of this flow
val accountId = "GDAT5HWTGIU4TSSZ4752OUC4SABDLTLZFRPZUJ3D6LKBNEPA7V2CIG54"
val contractId = "CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC"
val client = ContractClient.forContract(contractId, rpcUrl, Network.TESTNET)

// Invoke and get raw XDR
val resultXdr: SCValXdr = client.invoke<SCValXdr>(
    functionName = "balance",
    arguments = mapOf("id" to accountId),
    source = accountId,
    signer = null
)

// Convert to native type using spec
// WRONG: casting SCValXdr directly -- it is a sealed class, not a primitive
// CORRECT: use funcResToNative for spec-aware conversion
val balance = client.funcResToNative("balance", resultXdr) as com.ionspin.kotlin.bignum.integer.BigInteger
println("Balance: $balance")

// Also works with base64-encoded XDR strings
val value = client.funcResToNative("get_value", "AAAAAwAAAAQ=") as UInt
```

Type mapping (Soroban -> Kotlin via funcResToNative):

| Soroban Type | Kotlin Type |
|---|---|
| u32 | UInt |
| i32 | Int |
| u64 | ULong |
| i64 | Long |
| u128, i128, u256, i256 | BigInteger (com.ionspin.kotlin.bignum.integer) |
| bool | Boolean |
| symbol, string | String |
| address | String (G.../C.../M.../W...) |
| bytes | ByteArray |
| vec\<T\> | List\<T\> |
| map\<K, V\> | List\<Pair\<K, V\>\> |
| option\<T\> | T? |
| void | null |
| struct | Map\<String, Any?\> |
| union | NativeUnionVal |
| enum | UInt |

### Multi-Auth Contract Invocation

When a contract call requires authorization from multiple parties (e.g., a swap), use `buildInvoke()` and `signAuthEntries()`:

```kotlin
// aliceKeyPair, bobKeyPair, rpcUrl, swapContractId, tokenAContractId, tokenBContractId: from the previous steps of this flow
val client = ContractClient.forContract(swapContractId, rpcUrl, Network.TESTNET)

val swapTx: AssembledTransaction<SCValXdr> = client.buildInvoke(
    functionName = "swap",
    arguments = mapOf(
        "a" to aliceKeyPair.getAccountId(),
        "b" to bobKeyPair.getAccountId(),
        "token_a" to tokenAContractId,
        "token_b" to tokenBContractId,
        "amount_a" to 100,
        "min_b_for_a" to 45,
        "amount_b" to 50,
        "min_a_for_b" to 9
    ),
    source = aliceKeyPair.getAccountId(),
    signer = aliceKeyPair
)

// Check which non-invoker accounts must sign auth entries
val needsSigning: Set<String> = swapTx.needsNonInvokerSigningBy()

// Sign Bob's auth entries
swapTx.signAuthEntries(bobKeyPair)

// Sign and submit (Alice signs the transaction itself)
val response: SCValXdr = swapTx.signAndSubmit(aliceKeyPair)
```

**Signature expiration.** Every signature on an entry commits to the one `signatureExpirationLedger` the entry stores. Once any node of an entry carries a signature, `signAuthEntries` keeps the stored value, and an explicit `validUntilLedgerSequence` that differs throws `IllegalArgumentException` naming both values. Without a value, it fetches the latest ledger at most once per call, and only for entries that need the default of the latest ledger plus 100. `Auth.authorizeEntry` applies the same check to `validUntilLedgerSeq`. `signAuthEntries` stamps the expiration on the entry before it calls `authorizeEntryDelegate`, so a delegate that calls `Auth.authorizeEntry` passes the expiration the entry carries. A void signature or an empty vector, the placeholder js-stellar-sdk writes, counts as unsigned; `Auth.carriesSignature` exposes that check.

**Remote signing with delegate:**

```kotlin
// bobAccountId, remoteSignService: the signer's account id and your own signing service
val bobPublicOnly = KeyPair.fromAccountId(bobAccountId)
swapTx.signAuthEntries(
    authEntriesSigner = bobPublicOnly,
    authorizeEntryDelegate = { entry, network ->
        // Send to remote server for signing. The entry carries its expiration;
        // the remote signer signs with that stored value.
        val entryXdr = entry.toXdrBase64()
        val signedXdr = remoteSignService.sign(entryXdr)
        SorobanAuthorizationEntryXdr.fromXdrBase64(signedXdr)
    }
)
```

**Protocol 27 auth arms (CAP-71).** Address credentials use one of three arms:
`AddressV2` (the default), legacy `Address` (valid on every network), or
`AddressWithDelegates` (V2/delegates require Protocol 27+; emitting them pre-27
invalidates the tx). Simulation and the high-level
`ContractClient`/`AssembledTransaction` request V2 by default: the
`useUpgradedAuth` key is sent on every simulate request (default `true`), and a
Protocol 27+ RPC (stellar-rpc v27.1.0+) returns `AddressV2` entries in recording
modes; pre-27 RPCs silently ignore the flag and return legacy entries.
`Auth.authorizeInvocation` builds `AddressV2` by default. On a network below
Protocol 27 opt out to the legacy arm: `simulateTransaction(tx, useUpgradedAuth = false)` /
`ClientOptions(useUpgradedAuth = false)` / `Auth.authorizeInvocation(..., authV2 = false)`.
Delegate entries are always built client-side with the low-level `Auth` helpers
and submitted via `SorobanServer`. Build a delegate tree with
`Auth.attachDelegates(entry, validUntilLedgerSeq, listOf(DelegateDescriptor(addr)))`,
then sign each node via `Auth.authorizeEntry(..., options = Auth.AuthOptions(forAddress = nodeAddress))`.
A custom account contract (`C...`) at the top level may keep a void top-level
signature when its `__check_auth` accepts delegate signatures alone. An account
(`G...`) at the top level needs its own signature: `needsNonInvokerSigningBy()`
lists it, and `sign` throws `NeedsMoreSignaturesException` until it has one.
`needsNonInvokerSigningBy()` and `signAuthEntries(keyPair)` walk and sign an
existing delegate tree by address but do not create one. When the authorizing
address is a contract account (its `__check_auth` reads storage or consumes
delegates), re-simulate in enforcing mode after signing to capture the footprint
before submitting. The credential address, the `forAddress` target, the
`authorizeInvocation` public key and every delegate are account (`G...`) or
contract (`C...`) addresses. A muxed address throws `IllegalArgumentException`
with the message `Muxed account (M...) and muxed contract (W...) addresses are not valid Soroban auth addresses: ` followed by the address,
and `attachDelegates` names `delegate addresses` in place of `auth addresses`.

**Changing the transaction before the simulation:**

`raw` is the builder of the transaction. A change reaches the transaction only when `simulate()` runs afterwards, so build the call with `simulate = false`:

```kotlin
// client, keyPair, contractId, network, rpcUrl, fromAccount, toAccount: from the previous steps
val tx = client.buildInvoke<SCValXdr>(
    functionName = "transfer",
    arguments = mapOf(
        "from" to fromAccount,
        "to" to toAccount,
        "amount" to 1000
    ),
    source = keyPair.getAccountId(),
    signer = keyPair,
    options = ClientOptions(keyPair, contractId, network, rpcUrl, simulate = false)
)
tx.raw?.setTimeout(60) // valid for 60 seconds
tx.simulate()
tx.signAndSubmit(keyPair)
```

Do not add a memo: the network refuses it on a contract call.

### Generated Contract Bindings

[stellar-contract-bindings](https://github.com/lightsail-network/stellar-contract-bindings) generates a Kotlin class from a contract's spec: one `suspend` method per contract function with native parameter and return types, plus a `build<Function>Tx` variant returning `AssembledTransaction` for the multi-auth flow above. Generated code needs kmp-stellar-sdk 1.9.0 or later.

```bash
pip install stellar-contract-bindings
stellar-contract-bindings kmp --contract-id C... --rpc-url https://soroban-testnet.stellar.org \
  --output ./generated --package com.example.bindings --class-name TokenContract
```

```kotlin
// keyPair, rpcUrl, tokenContractId, toAccountId: from the previous steps of this flow
import com.example.bindings.TokenContract
import com.ionspin.kotlin.bignum.integer.BigInteger

// No spec download: the generated methods encode and decode all values themselves
// WRONG: TokenContract(client) -- the constructor is internal
// CORRECT: TokenContract.forContract(contractId, rpcUrl, network)
val token = TokenContract.forContract(tokenContractId, rpcUrl, Network.TESTNET)
val sourceId = keyPair.getAccountId()

// WRONG: token.invoke("balance", mapOf(...)) -- generated clients have no invoke
// CORRECT: one typed method per contract function, source and signer last
val balance: BigInteger = token.balance(Address(sourceId), source = sourceId, signer = null)

// Function and parameter names are the spec's names in camelCase (expiration_ledger ->
// expirationLedger); struct fields keep the spec's names
token.transfer(
    from = Address(sourceId),
    to = Address(toAccountId),
    amount = BigInteger.fromLong(1000L),
    source = sourceId,
    signer = keyPair
)
token.client.close()
```

### Stellar Asset Contracts: SACClient

A Stellar Asset Contract (SAC) is the built-in token contract of a classic asset, XLM included: one per asset and network, with the contract id `asset.getContractId(network)`. `SACClient` opens a SAC without an RPC request, and offers typed calls. `ContractClient.forContract` also opens a SAC, for its other functions (`approve`, `mint`, `clawback`, ...); `sacClient.getContractClient()` returns the `ContractClient` a `SACClient` wraps, for `buildInvoke` on those functions.

- Factories (`suspend`, no request): `SACClient.forAsset(asset, sourceAccountKeyPair, network, rpcUrl)`, `SACClient.forContractId(contractId, sourceAccountKeyPair, network, rpcUrl)`, `SACClient.readOnlyForAsset(asset, network, rpcUrl)`, `SACClient.readOnlyForContractId(contractId, network, rpcUrl)`. An id that is not a `C...` address throws `IllegalArgumentException`; the message names the kind of address given when it recognizes one (a secret seed by its kind only), and for a muxed contract (`W...`) address it asks for its base contract address. A keyed client loads its source account on every call, reads included, so that account must exist.
- Reads: `balance(holder: Address): BigInteger`, `decimals(): UInt` (7), `name(): String` (`CODE:ISSUER`, `native` for XLM), `symbol(): String` (the asset code, `native` for XLM). They only simulate: they never sign, send, or restore, and archived entries throw `IllegalStateException`. A missing account fails with `Error(Contract, #6)` and a missing trustline with `Error(Contract, #13)`, as `SimulationFailedException` (`reportedContractError?.code` is `6u` or `13u`; it is null when the error carries no code). A `C...` holder without a balance reads 0.
- Read-only client: its source is `SACClient.READ_ONLY_SOURCE_ACCOUNT_ID` (the all-zero public key), and it needs no account. It builds and simulates a `transfer`, but `sign`, `signAndSubmit`, `submit`, and restoring throw `IllegalStateException`, and `transferAndSubmit` throws before any request.
- Writes: `transfer(from: Address, to: Address, amount: BigInteger, options)` and `transferAndSubmit(to: Address, amount: BigInteger, options)`. With the default options, `transfer` returns a simulated, unsigned `AssembledTransaction<SCValXdr>`. `transferAndSubmit` transfers from the source account, signs with the client's keypair, submits, and returns the successful `GetTransactionResponse`. With `options.simulate = false`, call `simulate()` on the transaction returned by `transfer` before signing. On a keyed client, `transferAndSubmit` with this option throws `NotYetSimulatedException`. `from` is `G...` or `C...`; `to` is `G...`, `M...`, `C...`, or `W...`. `amount` is base units from 0 to 2^127 - 1. A muxed `to` credits its base address, and the `transfer` event's data is a map of `amount` (i128) and `to_muxed_id` (u64). `options` (`ClientOptions`) set `baseFee`, `transactionTimeout`, `submitTimeout`, `useUpgradedAuth`, `simulate`, and `restore`, and must keep the client's `sourceAccountKeyPair`, `contractId`, `network`, and `rpcUrl`, or `IllegalArgumentException` names the field.
- `SACClient.toBaseUnits(amount: String): BigInteger` (not `suspend`): decimal digits with up to 7 fractional digits, no sign, exponent, grouping, or whitespace, no rounding; the largest amount is `17014118346046923173168730371588.4105727`. Other input throws `IllegalArgumentException`.

A `G...` `from` other than the source account appears in `needsNonInvokerSigningBy()`; call `signAuthEntries(fromKeyPair)`, then `signAndSubmit()`. A `C...` `from` authorizes through its own `__check_auth`, and neither `signAuthEntries` nor `sign` signs for it. Complete its entry at the `SorobanServer` level: sign it so that `signatureExpirationLedger` is set before the payload is computed (`Auth.authorizeEntry` with an `Auth.Signer` does this and writes the account signature format), rebuild the transaction with `InvokeHostFunctionOperation(hostFunction = op.hostFunction, auth = signedEntries)` and the inclusion fee as base fee, re-simulate with `simulateTransaction(tx, authMode = SimulateTransactionRequest.AuthMode.ENFORCE)` (import `com.soneso.stellar.sdk.rpc.requests.SimulateTransactionRequest`) and check `error`, then `prepareTransaction(tx, simulation)`: the fee becomes the inclusion fee plus `minResourceFee`, and the signed entries stay. Sign, `sendTransaction`, `pollTransaction`.

`SorobanServer.getSACBalance(contractId, asset, network)` reads a `C...` holder's balance entry with its `authorized` and `clawback` flags from the ledger, without a simulation.

```kotlin
import com.ionspin.kotlin.bignum.integer.BigInteger

val rpcUrl = "https://soroban-testnet.stellar.org"
val sender = KeyPair.random()
val recipient = KeyPair.random()
FriendBot.fundTestnetAccount(sender.getAccountId())
FriendBot.fundTestnetAccount(recipient.getAccountId())

// Read-only client: no keypair and no account; reads simulate and never sign, send, or restore
val reader: SACClient = SACClient.readOnlyForAsset(AssetTypeNative, Network.TESTNET, rpcUrl)
val decimals: UInt = reader.decimals()  // 7
val name: String = reader.name()        // "native"; an issued asset gives "CODE:ISSUER"
val symbol: String = reader.symbol()    // "native"; an issued asset gives its code

// Keyed client: loads the sender's account for every call and signs its writes
val sac: SACClient = SACClient.forAsset(AssetTypeNative, sender, Network.TESTNET, rpcUrl)

// WRONG: sac.transferAndSubmit(to, BigInteger.fromInt(5)); amounts are i128 base units, so this sends 0.0000005 XLM
// CORRECT: convert the decimal amount; a SAC has 7 decimals
val amount: BigInteger = SACClient.toBaseUnits("5")  // 50000000
val response: GetTransactionResponse = sac.transferAndSubmit(Address(recipient.getAccountId()), amount)

// Transfer to a muxed account: transfer() returns the simulated, unsigned transaction
val muxedId: String = MuxedAccount(recipient.getAccountId(), 42uL).address
val toMuxed: AssembledTransaction<SCValXdr> = sac.transfer(
    from = Address(sender.getAccountId()),
    to = Address(muxedId),
    amount = SACClient.toBaseUnits("1.5")
)
toMuxed.signAndSubmit()

// WRONG: reader.balance(Address(muxedId)); an M... or W... holder throws IllegalArgumentException
//        before any request, and the message names the base address
// CORRECT: query the base account
val holder = Address(MuxedAccount(muxedId).accountId)

// The recipient was funded above, so its balance is read directly
val holderBalance: BigInteger = reader.balance(holder)

// WRONG: reader.balance(id) without a catch, for an id that may have no account (Error(Contract, #6)) or no trustline (Error(Contract, #13))
// CORRECT: wrap that call in try/catch of SimulationFailedException and branch on the code of its reportedContractError

reader.close()
sac.close()
```

---

## Low-Level: SorobanServer

Full control over simulation, signing, and submission. Use when you need custom transaction construction.

```kotlin
val contractId = "CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC"
val server = SorobanServer("https://soroban-testnet.stellar.org:443")
val sender = KeyPair.fromSecretSeed("SCZANGBA5YHTNYVVV4C3U252E2B6P6F5T3U6MM63WBSBZATAQI3EBTQ4")
val account = server.getAccount(sender.getAccountId())

// 1. Build the invocation operation
val operation = InvokeHostFunctionOperation.invokeContractFunction(
    contractAddress = contractId,
    functionName = "transfer",
    parameters = listOf(
        Address(sender.getAccountId()).toSCVal(),
        Address("GCZJM35NKGVK47BB4SPBDV25477PZYIYPVVG453LPYFNXLS3FGHDXOCM").toSCVal(),
        Scv.toInt128(com.ionspin.kotlin.bignum.integer.BigInteger.fromLong(1000000))
    )
)
val tx = TransactionBuilder(
    sourceAccount = account,
    network = Network.TESTNET
)
    .addOperation(operation)
    .setTimeout(300)
    .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
    .build()

// 2. Simulate
val sim = server.simulateTransaction(tx)
if (sim.error != null) {
    println("Simulation failed: ${sim.error}")
    return
}

// 3. Apply simulation results, sign, send
val preparedTx = server.prepareTransaction(tx, sim)
preparedTx.sign(sender)
val sendResp = server.sendTransaction(preparedTx)

// 4. Poll for result
if (sendResp.status == SendTransactionStatus.PENDING) {
    val txResp = server.pollTransaction(
        hash = sendResp.hash!!,
        maxAttempts = 30,
        sleepStrategy = { 3000L }
    )

    if (txResp.status == GetTransactionStatus.SUCCESS) {
        val result: SCValXdr? = txResp.getResultValue()
        println("Result: $result")
    }
}
```

**Low-level deployment** follows the same simulate -> sign -> poll pattern:

```kotlin
// deployer, wasmBytes: from the previous steps of this flow
val adminId = "GAJZR5RMNUNEK7CRXJVEWXZ5XUXWT7FJGILCDDOITF7EC26RPWJ4UVOE"
// Upload WASM
val uploadOp = InvokeHostFunctionOperation.uploadContractWasm(wasmBytes)
// Build tx, simulate, sign, poll
// val wasmId: String? = txResponse.getWasmId()

// Create contract instance
val createOp = InvokeHostFunctionOperation.createContract(
    wasmId = wasmId!!,
    address = Address(deployer.getAccountId())
)
// Build tx, simulate, sign, poll
// val contractId: String? = txResponse.getCreatedContractId()

// With constructor args
val createWithArgsOp = InvokeHostFunctionOperation.createContract(
    wasmId = wasmId!!,
    address = Address(deployer.getAccountId()),
    constructorArgs = listOf(
        Address(adminId).toSCVal(),
        Scv.toUint32(8u),
        Scv.toString("TokenName"),
        Scv.toSymbol("TOKEN")
    )
)
```

---

## Argument Encoding with Scv

Use the `Scv` utility object for manual XDR construction. All methods are on the `Scv` object:

```kotlin
import com.soneso.stellar.sdk.scval.Scv
```

<!-- WRONG: Scv.toU32() or Scv.toI64() -- these methods do NOT exist -->
<!-- CORRECT: Scv uses full type names: toUint32(), toInt64(), toInt128() etc. -->

| Type | Scv Factory | Example |
|------|-------------|---------|
| Boolean | `Scv.toBoolean(value)` | `Scv.toBoolean(true)` |
| Void | `Scv.toVoid()` | `Scv.toVoid()` |
| u32 | `Scv.toUint32(value)` | `Scv.toUint32(42u)` |
| i32 | `Scv.toInt32(value)` | `Scv.toInt32(-1)` |
| u64 | `Scv.toUint64(value)` | `Scv.toUint64(1000uL)` |
| i64 | `Scv.toInt64(value)` | `Scv.toInt64(-500L)` |
| u128 | `Scv.toUint128(value)` | `Scv.toUint128(BigInteger.fromLong(1000000))` |
| i128 | `Scv.toInt128(value)` | `Scv.toInt128(BigInteger.fromLong(500))` |
| u256 | `Scv.toUint256(value)` | `Scv.toUint256(BigInteger.fromLong(1000000))` |
| i256 | `Scv.toInt256(value)` | `Scv.toInt256(BigInteger.fromLong(500))` |
| Symbol | `Scv.toSymbol(str)` | `Scv.toSymbol("transfer")` |
| String | `Scv.toString(str)` | `Scv.toString("hello")` |
| Bytes | `Scv.toBytes(bytes)` | `Scv.toBytes(keyPair.getPublicKey())` — raw 32-byte Ed25519 key |
| Vec | `Scv.toVec(list)` | `Scv.toVec(listOf(val1, val2))` |
| Map | `Scv.toMap(map)` | `Scv.toMap(linkedMapOf(key to val1))` |
| Address | `Scv.toAddress(scAddr)` | See below |
| Error | `Scv.toError(err)` | `Scv.toError(scErrorXdr)` |
| TimePoint | `Scv.toTimePoint(value)` | `Scv.toTimePoint(1234567890uL)` |
| Duration | `Scv.toDuration(value)` | `Scv.toDuration(3600uL)` |

**WRONG/CORRECT naming:**

```kotlin
// WRONG: Scv.toU32(42u) -- method does NOT exist
// CORRECT: Scv.toUint32(42u)

// WRONG: Scv.toI64(-500L) -- method does NOT exist
// CORRECT: Scv.toInt64(-500L)

// WRONG: Scv.toI128(BigInteger.fromLong(500)) -- method does NOT exist
// CORRECT: Scv.toInt128(BigInteger.fromLong(500))

// WRONG: Scv.fromU32(scVal) -- method does NOT exist
// CORRECT: Scv.fromUint32(scVal)
```

**Address construction** (use the `Address` class, not Scv):

```kotlin
// scAddressXdr: from the previous steps of this flow
// Account address
val accountAddr: SCValXdr = Address("GDAT5HWTGIU4TSSZ4752OUC4SABDLTLZFRPZUJ3D6LKBNEPA7V2CIG54").toSCVal()

// Contract address
val contractAddr: SCValXdr = Address("CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC").toSCVal()

// From SCAddress XDR
val addr: SCValXdr = Scv.toAddress(scAddressXdr)
```

**BigInteger for 128/256-bit types** (uses com.ionspin.kotlin.bignum):

```kotlin
// resultScVal: from the previous steps of this flow
import com.ionspin.kotlin.bignum.integer.BigInteger

val amount128 = Scv.toInt128(BigInteger.fromLong(1000000))
val amount256 = Scv.toUint256(BigInteger.fromLong(999999))

// Reading back
val value = Scv.fromInt128(resultScVal)  // returns BigInteger
```

**Map uses LinkedHashMap**, and `Scv.toMap` emits the entries in the Soroban host's key order:

```kotlin
val mapVal = Scv.toMap(linkedMapOf(
    Scv.toSymbol("key1") to Scv.toInt64(100L),
    Scv.toSymbol("key2") to Scv.toString("value")
))
```

---

## Automatic Type Conversion

When using `ContractClient.invoke()` or `ContractClient.deploy()`, arguments are passed as `Map<String, Any?>` and auto-converted based on the contract spec. A u64, timepoint, duration, 128-bit, or 256-bit parameter takes an `Int`, a `Long`, a `BigInteger`, a `ULong`, a decimal `String`, or a whole `Double` or `Float`. An address parameter takes an `Address` instance as well as a strkey string:

```kotlin
// Native Kotlin types -> XDR (automatic via ContractSpec)
val args = mapOf(
    "admin" to "GDAT5HWTGIU4TSSZ4752OUC4SABDLTLZFRPZUJ3D6LKBNEPA7V2CIG54",     // String -> Address (auto-detected by G prefix)
    "token" to "CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC",     // String -> Address (auto-detected by C prefix)
    "amount" to 1000,         // Int -> i128 (or u32, etc. based on spec)
    "name" to "MyToken",      // String -> String or Symbol (based on spec)
    "enabled" to true,        // Boolean -> Bool
    "data" to byteArrayOf(1, 2, 3)  // ByteArray -> Bytes
)

// CORRECT: u64, timepoint, duration, i128, u128, i256, and u256 take Int, Long, BigInteger, ULong,
//   a decimal String, or a whole Double or Float, up to the full range of the type
//   "amount" to BigInteger.parseString("10000000000000000000")  // CORRECT: BigInteger -> i128
//   "amount" to "10000000000000000000"   // CORRECT: decimal String -> i128
//   "amount" to 1000000L   // CORRECT: Long -> i128
// WRONG: a fractional, NaN, infinite, or out-of-range value throws ContractSpecException naming the value
//   and the type; ContractClient.invoke() wraps it in IllegalArgumentException
//   "amount" to 2.5   // WRONG: not an integer
```

Address rules, by the parameter's spec type:
- `Address` parameters take a `G...` or `C...` strkey, or an `Address` of type `ACCOUNT` or `CONTRACT`
- `MuxedAddress` parameters also take an `M...` or `W...` strkey, or an `Address` of type `MUXED_ACCOUNT` or `MUXED_CONTRACT`

A `B...` or `L...` address, a muxed address for an `Address` parameter, a malformed string, or a value of another type throws `ContractSpecException` naming the parameter type, the kinds it takes, and the value or its type. `null` converts to void, and a prebuilt `SCValXdr` passes through.

You can also use `funcArgsToXdrSCValues` directly for manual conversion:

```kotlin
// client: from the previous steps of this flow
val spec: ContractSpec? = client.getContractSpec()
val xdrArgs: List<SCValXdr> = client.funcArgsToXdrSCValues("transfer", mapOf(
    "from" to "GDAT5HWTGIU4TSSZ4752OUC4SABDLTLZFRPZUJ3D6LKBNEPA7V2CIG54",
    "to" to "GCZJM35NKGVK47BB4SPBDV25477PZYIYPVVG453LPYFNXLS3FGHDXOCM",
    "amount" to 1000
))
```

The same rules apply here: an `Address` parameter takes `G...` or `C...`, and a `MuxedAddress` parameter also takes `M...` and `W...`.

---

## Reading Contract Return Values

When using the low-level API, extract typed results from `SCValXdr` sealed class variants:

```kotlin
// txResponse: from the previous steps of this flow
val result: SCValXdr? = txResponse.getResultValue()

// A result has one type. Each helper below throws IllegalArgumentException for any other type;
// call the one that matches the result.
val strVal: String = Scv.fromString(result!!)      // SCV_STRING
val symVal: String = Scv.fromSymbol(result!!)      // SCV_SYMBOL
val boolVal: Boolean = Scv.fromBoolean(result!!)   // SCV_BOOL
val u32Val: UInt = Scv.fromUint32(result!!)        // SCV_U32
val i32Val: Int = Scv.fromInt32(result!!)          // SCV_I32
val u64Val: ULong = Scv.fromUint64(result!!)       // SCV_U64
val i64Val: Long = Scv.fromInt64(result!!)         // SCV_I64

// i128 extraction (common for token balances)
val bigIntVal: com.ionspin.kotlin.bignum.integer.BigInteger = Scv.fromInt128(result!!)

// Address extraction
val address = Address.fromSCVal(result!!)
val strKey: String = address.toString()  // the strkey of the address kind

// Vec extraction
val vec: List<SCValXdr> = Scv.fromVec(result!!)
for (item in vec) {
    // each item is SCValXdr -- use Scv.from* to extract
}

// Map extraction
val map: LinkedHashMap<SCValXdr, SCValXdr> = Scv.fromMap(result!!)
for ((key, value) in map) {
    val keyStr = Scv.fromSymbol(key)
    val valStr = Scv.fromString(value)
}
```

**WRONG/CORRECT sealed class access:**

```kotlin
// WRONG: result.str, result.b, result.u32 -- SCValXdr is a sealed class, NOT a data class with properties
// CORRECT: use Scv.from* helpers or pattern match on sealed class variants

// Pattern matching approach:
when (result) {
    is SCValXdr.Str -> println(result.value.value)
    is SCValXdr.Sym -> println(result.value.value)
    is SCValXdr.B -> println(result.value)
    is SCValXdr.U32 -> println(result.value.value)
    is SCValXdr.I32 -> println(result.value.value)
    is SCValXdr.U64 -> println(result.value.value)
    is SCValXdr.I64 -> println(result.value.value)
    is SCValXdr.I128 -> println(Scv.fromInt128(result))
    is SCValXdr.Address -> println(Address.fromSCVal(result).toString())
    is SCValXdr.Vec -> println("Vec with ${result.value?.value?.size} items")
    is SCValXdr.Map -> println("Map with ${result.value?.value?.size} entries")
    else -> println("Other type: ${result.discriminant}")
}
```

### Spec-less conversion with toNative

`toNative()` converts an `SCValXdr` tree to native Kotlin values without a contract spec. It lives in package `com.soneso.stellar.sdk.scval` and needs its own import:

```kotlin
import com.soneso.stellar.sdk.scval.toNative

fun SCValXdr.toNative(): Any?
```

It never throws. A value with no native representation comes back as the `SCValXdr` itself (the same instance), detected with `is SCValXdr`. It is the spec-less companion of [funcResToNative](#result-parsing-with-funcrestonative), and the two produce different shapes: a map becomes a Kotlin `Map` here and a `List<Pair<K, V>>` on the spec path, and error, contract-instance and executable-tag values stay `SCValXdr` here where the spec path unwraps their payloads.

Type mapping (XDR -> Kotlin via toNative):

| XDR Type | Kotlin Type |
|---|---|
| SCV_BOOL | Boolean |
| SCV_VOID | null |
| SCV_U32 | UInt |
| SCV_I32 | Int |
| SCV_U64, SCV_TIMEPOINT, SCV_DURATION | ULong |
| SCV_I64 | Long |
| SCV_U128, SCV_I128, SCV_U256, SCV_I256 | BigInteger (com.ionspin.kotlin.bignum.integer) |
| SCV_BYTES | ByteArray (the stored payload array) |
| SCV_STRING, SCV_SYMBOL | String; the SCValXdr itself when the bytes are not valid UTF-8 |
| SCV_ADDRESS | String (G.../C.../M.../W.../B.../L...); the SCValXdr itself when the address has no strkey form |
| SCV_VEC | List\<Any?\>, elements converted in order; absent payload -> empty list |
| SCV_MAP | Map\<Any?, Any?\> under the key rules below, or the SCValXdr itself; absent payload -> empty map |
| SCV_ERROR, SCV_CONTRACT_INSTANCE, SCV_LEDGER_KEY_CONTRACT_INSTANCE, SCV_LEDGER_KEY_NONCE, SCV_EXECUTABLE_TAG | the SCValXdr itself (read the payload with Scv.fromError, Scv.fromExecutableTagBytes, ...) |

Map key rules:

| Key Type | Map Key |
|---|---|
| SCV_SYMBOL, SCV_STRING | String when the bytes are valid UTF-8 |
| SCV_U32 | UInt |
| SCV_I32 | Int |
| SCV_U64, SCV_TIMEPOINT, SCV_DURATION | ULong |
| SCV_I64 | Long |
| SCV_U128, SCV_I128, SCV_U256, SCV_I256 | BigInteger |
| SCV_BOOL | Boolean |
| SCV_VOID | null |
| SCV_BYTES | lowercase hex String (values stay ByteArray; keys do not) |
| SCV_ADDRESS | strkey String (same as for a value) |
| SCV_VEC, SCV_MAP, SCV_ERROR, SCV_CONTRACT_INSTANCE, SCV_LEDGER_KEY_CONTRACT_INSTANCE, SCV_LEDGER_KEY_NONCE, SCV_EXECUTABLE_TAG, a symbol or string whose bytes are not valid UTF-8, an address with no strkey form | unrepresentable |

- Look a key up with the exact type in this table: `UInt` for u32, `ULong` for u64, `BigInteger` for a 128-bit or 256-bit key. The primitive integer types are never normalized against each other, so a u32 key `5` and a u64 key `5` are two distinct entries (`5u` and `5uL`).
- Collisions: a wide-integer key and a primitive integer key of equal value (i128 `5` and u64 `5`, in either order); wide-integer keys of equal value across arms (u128 `5` and i256 `5`); a bytes key and a symbol or string key spelling its hex (bytes `[0x30, 0x31]` and symbol `"3031"`). Keys of different numeric value coexist (i128 `-1` and u64 `18446744073709551615`).
- Fallback: a map with an unrepresentable key, or with two entries colliding on equal converted keys, converts to the `SCValXdr` itself as a whole. A nested map that falls back is contained; the enclosing vec or map still converts with that map left as an `SCValXdr` element.
- A converted map preserves the entry order of the XDR map.

```kotlin
import com.ionspin.kotlin.bignum.integer.BigInteger
import com.soneso.stellar.sdk.scval.toNative

// Scalars keep their exact value on every target
val count = Scv.toUint64(ULong.MAX_VALUE).toNative()
println(count)  // 18446744073709551615 (ULong)
val amount = Scv.toInt128(BigInteger.parseString("-170141183460469231731687303715884105728")).toNative()
println(amount)  // -170141183460469231731687303715884105728 (BigInteger)
val accountId = "GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ"
val owner = Scv.toAddress(Address(accountId).toSCAddress()).toNative()
println(owner)  // GA7QYNF7SOWQ3GLR2BGMZEHXAVIRZA4KVWLTJJFC7MGXUA74P7UJVSGZ (String)

// A symbol-keyed map becomes a Map<String, Any?> in host key order
val record = Scv.toMap(
    linkedMapOf(
        Scv.toSymbol("name") to Scv.toString("Alice"),
        Scv.toSymbol("age") to Scv.toUint32(30u)
    )
).toNative() as Map<*, *>
println(record["name"])       // Alice
println(record["age"])        // 30 (UInt)
println(record.keys.toList()) // [age, name]
```

**WRONG/CORRECT map fallback detection:**

```kotlin
import com.soneso.stellar.sdk.scval.toNative

// A vec key has no native representation, so the whole map falls back
val keyedByVec = Scv.toMap(
    linkedMapOf(Scv.toVec(listOf(Scv.toUint32(1u))) to Scv.toUint32(2u))
)

// WRONG: keyedByVec.toNative() as Map<*, *> -- throws ClassCastException, the result is the SCValXdr itself
// CORRECT: check for the fallback before using the result as a Map
val converted = keyedByVec.toNative()
if (converted is SCValXdr) {
    // converted === keyedByVec; read the entries with Scv.fromMap
    val entries: LinkedHashMap<SCValXdr, SCValXdr> = Scv.fromMap(converted)
    println("Map without a native form: ${entries.size} entries")
} else {
    val fields = converted as Map<*, *>
    println("Map with ${fields.size} entries")
}
```

**WRONG/CORRECT integer key lookup:**

```kotlin
import com.soneso.stellar.sdk.scval.toNative

// u32 key 5 and u64 key 5 are two distinct entries: UInt never equals ULong
val byNumber = Scv.toMap(
    linkedMapOf(
        Scv.toUint32(5u) to Scv.toSymbol("u32"),
        Scv.toUint64(5u) to Scv.toSymbol("u64")
    )
).toNative() as Map<*, *>

// WRONG: byNumber[5] -- compiles, but an Int never equals a UInt key, so this is null
// WRONG: byNumber[5uL] to reach the u32 entry -- a ULong finds the u64 entry ("u64")
// CORRECT: look each key up with the exact type of its arm
println(byNumber[5u])   // u32
println(byNumber[5uL])  // u64
```

**WRONG/CORRECT bytes key lookup:**

```kotlin
import com.soneso.stellar.sdk.scval.toNative

val byBytes = Scv.toMap(
    linkedMapOf(Scv.toBytes(byteArrayOf(1, 2)) to Scv.toSymbol("hex"))
).toNative() as Map<*, *>

// WRONG: byBytes[byteArrayOf(1, 2)] -- compiles, but keys are hex strings, so this is null
// CORRECT: a bytes key is its lowercase hex string; a bytes VALUE stays a ByteArray
println(byBytes["0102"])  // hex
```

**WRONG/CORRECT 128-bit values:**

```kotlin
import com.ionspin.kotlin.bignum.integer.BigInteger
import com.soneso.stellar.sdk.scval.toNative

val balance = Scv.toInt128(BigInteger.parseString("-170141183460469231731687303715884105728")).toNative()

// WRONG: balance as Long -- throws ClassCastException, i128/u128/i256/u256 convert to BigInteger
// CORRECT: cast to BigInteger; only u32/i32/u64/i64/timepoint/duration convert to platform integers
val amount = balance as BigInteger
println(amount)  // -170141183460469231731687303715884105728
```

---

## Reading Contract State

Read contract data directly from the ledger without invoking the contract:

```kotlin
val contractId = "CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC"
val server = SorobanServer("https://soroban-testnet.stellar.org:443")

val key = Scv.toSymbol("counter")
val entry = server.getContractData(
    contractId = contractId,
    key = key,
    durability = SorobanServer.Durability.PERSISTENT
)

if (entry != null) {
    println("Live until ledger: ${entry.liveUntilLedger}")
    // Parse the ledger entry data from the base64-encoded XDR
    val ledgerEntryXdr = LedgerEntryXdr.fromXdrBase64(entry.xdr)
}
```

For querying multiple entries at once, see [RPC Reference](./rpc.md) (`getLedgerEntries`).

---

## TTL Extension and Restore

### Extend Footprint TTL

Prevent contract data from being archived:

```kotlin
val keyPair = KeyPair.fromSecretSeed("SCZANGBA5YHTNYVVV4C3U252E2B6P6F5T3U6MM63WBSBZATAQI3EBTQ4")
val server = SorobanServer("https://soroban-testnet.stellar.org:443")
val account = server.getAccount(keyPair.getAccountId())

val extendOp = ExtendFootprintTTLOperation(extendTo = 100000)

val tx = TransactionBuilder(
    sourceAccount = account,
    network = Network.TESTNET
)
    .addOperation(extendOp)
    .setTimeout(300)
    .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
    .build()

// Simulate to get footprint and fees
val preparedTx = server.prepareTransaction(tx)
preparedTx.sign(keyPair)
server.sendTransaction(preparedTx)
```

### Restore Expired Data

When simulation returns a `restorePreamble`, entries must be restored before invoking.

**With ContractClient (automatic):** Set `restore = true` in `ClientOptions` (the default). `AssembledTransaction.simulate()` handles restoration automatically.

**With low-level SorobanServer (manual):**

```kotlin
// tx: from the previous steps of this flow
val keyPair = KeyPair.fromSecretSeed("SCZANGBA5YHTNYVVV4C3U252E2B6P6F5T3U6MM63WBSBZATAQI3EBTQ4")
val server = SorobanServer("https://soroban-testnet.stellar.org:443")
val sim = server.simulateTransaction(tx)

if (sim.restorePreamble != null) {
    val restoreAccount = server.getAccount(keyPair.getAccountId())
    val restoreTx = TransactionBuilder(
        sourceAccount = restoreAccount,
        network = Network.TESTNET
    )
        .addOperation(RestoreFootprintOperation())
        .setSorobanData(
            SorobanDataBuilder(sim.restorePreamble!!.transactionData).build()
        )
        .setTimeout(300)
        .setBaseFee(AbstractTransaction.MIN_BASE_FEE)
        .build()

    val preparedRestore = server.prepareTransaction(restoreTx)
    preparedRestore.sign(keyPair)
    val restoreResp = server.sendTransaction(preparedRestore)

    // Wait for restore to complete, then re-simulate and submit the original
    val restoreResult = server.pollTransaction(
        hash = restoreResp.hash!!,
        maxAttempts = 30,
        sleepStrategy = { 3000L }
    )
}
```

---

## Deploy Stellar Asset Contract (SAC)

Wrap a classic Stellar asset for use in Soroban. The KMP SDK derives the SAC contract ID from the asset:

```kotlin
val issuerAccountId = "GA5ZSEJYB37JRC5AVCIA5MOP4RHTM335X2KGX3IHOJAPP5RE34K4KZVN"
// Get the SAC contract ID for an asset (does NOT deploy -- just computes the ID)
val usdcAsset = AssetTypeCreditAlphaNum4("USDC", issuerAccountId)
val sacContractId: String = usdcAsset.getContractId(Network.TESTNET)  // suspend fun

// For native XLM
val xlmAsset = AssetTypeNative
val xlmSacId: String = xlmAsset.getContractId(Network.TESTNET)
```

To deploy the SAC, build the operation with `InvokeHostFunctionOperation.createStellarAssetContract`:

```kotlin
val issuerAccountId = "GA5ZSEJYB37JRC5AVCIA5MOP4RHTM335X2KGX3IHOJAPP5RE34K4KZVN"
val asset = AssetTypeCreditAlphaNum4("USDC", issuerAccountId)
// The deploy operation carries no authorization entry
val operation = InvokeHostFunctionOperation.createStellarAssetContract(asset)
```

The deployed SAC opens with `SACClient.forAsset(asset, keyPair, network, rpcUrl)`; see [Stellar Asset Contracts: SACClient](#stellar-asset-contracts-sacclient).

---

## Contract Introspection

Parse a contract's spec to discover its functions, types, and events programmatically.

### Loading Contract Info

```kotlin
import java.io.File
import com.soneso.stellar.sdk.contract.SorobanContractParser
import com.soneso.stellar.sdk.contract.SorobanContractInfo

val contractId = "CC4DZNN2TPLUOAIRBI3CY7TGRFFCCW6GNVVRRQ3QIIBY6TM6M2RVMBMC"
// WRONG: import com.soneso.stellar.sdk.SorobanContractParser -- does NOT exist at sdk root
// WRONG: import com.soneso.stellar.sdk.SorobanContractInfo  -- does NOT exist at sdk root
// CORRECT: both are in com.soneso.stellar.sdk.contract (covered by the contract.* wildcard)
// Note: com.soneso.stellar.sdk.* does NOT cover sub-packages like .contract

// From local WASM bytecode (offline)
val wasmBytes = File("contract.wasm").readBytes()
val contractInfo: SorobanContractInfo =
    SorobanContractParser.parseContractByteCode(wasmBytes)
val declaredSeps: List<String> = contractInfo.supportedSeps // SEP numbers from the `sep` meta entry

// From network (by WASM hash or contract ID)
val server = SorobanServer("https://soroban-testnet.stellar.org:443")
val infoByWasm: SorobanContractInfo? = server.loadContractInfoForWasmId(wasmId)
val infoByContract: SorobanContractInfo? = server.loadContractInfoForContractId(contractId)
```

A contract created from a CAP-85 external reference (Protocol 28) resolves automatically.
See `rpc.md` > the contract loading section for `getExternalRefWasmHash()`.

### SorobanContractInfo Properties

| Property | Type | Description |
|----------|------|-------------|
| `specEntries` | `List<SCSpecEntryXdr>` | All spec entries (raw) |
| `funcs` | `List<SCSpecFunctionV0Xdr>` | Contract functions |
| `udtStructs` | `List<SCSpecUDTStructV0Xdr>` | Struct definitions |
| `udtUnions` | `List<SCSpecUDTUnionV0Xdr>` | Union definitions |
| `udtEnums` | `List<SCSpecUDTEnumV0Xdr>` | Enum definitions |
| `udtErrorEnums` | `List<SCSpecUDTErrorEnumV0Xdr>` | Error enum definitions |
| `events` | `List<SCSpecEventV0Xdr>` | Event definitions |
| `metaEntries` | `Map<String, String>` | Contract metadata |
| `supportedSeps` | `List<String>` | SEP numbers declared in the contract's `sep` metadata entry |
| `envInterfaceVersion` | `ULong` | Protocol version |

### Using ContractSpec for Introspection

Build a `ContractSpec` for richer query methods:

```kotlin
// contractInfo: from the previous steps of this flow
val spec = ContractSpec(contractInfo.specEntries)

// List functions
val functions: List<SCSpecFunctionV0Xdr> = spec.funcs()
for (func in functions) {
    println("Function: ${func.name.value}")
    for (input in func.inputs) {
        // WRONG: when (input.type) { is SCSpecTypeDef.Address -> ... } -- no such class
        // CORRECT: input.type is SCSpecTypeDefXdr (Xdr suffix), but use .discriminant for printing
        println("  param: ${input.name} (type: ${input.type.discriminant})")
    }
    for (output in func.outputs) {
        println("  returns type: ${output.discriminant}")
    }
}

// Find a specific function
val helloFunc: SCSpecFunctionV0Xdr? = spec.getFunc("hello")

// Find any entry by name (function, struct, union, enum, event)
val entry: SCSpecEntryXdr? = spec.findEntry("MyStruct")

// List structs
for (struct in spec.udtStructs()) {
    println("Struct: ${struct.name}")
    for (field in struct.fields) {
        println("  ${field.name}: type ${field.type.discriminant}")
    }
}

// List enums
for (enumType in spec.udtEnums()) {
    println("Enum: ${enumType.name}")
    for (case in enumType.cases) {
        println("  ${case.name} = ${case.value.value}")
    }
}
```

### Listing Union Types

`SCSpecUDTUnionCaseV0Xdr` is a **sealed class** -- access the name through the specific case variant:

```kotlin
for (union in spec.udtUnions()) {
    println("Union: ${union.name}")
    for (case in union.cases) {
        // WRONG: case.name -- SCSpecUDTUnionCaseV0Xdr has no .name property
        // CORRECT: check the sealed class variant, then access voidCase or tupleCase
        when (case) {
            is SCSpecUDTUnionCaseV0Xdr.VoidCase -> {
                println("  ${case.value.name} (void)")
            }
            is SCSpecUDTUnionCaseV0Xdr.TupleCase -> {
                println("  ${case.value.name} (tuple with ${case.value.type.size} fields)")
            }
        }
    }
}
```

### Listing Error Enum Types

```kotlin
for (errorEnum in spec.udtErrorEnums()) {
    println("Error Enum: ${errorEnum.name}")
    for (case in errorEnum.cases) {
        println("  ${case.name} = ${case.value.value}")
    }
}
```

### Listing Events

```kotlin
for (event in spec.events()) {
    println("Event: ${event.name.value}")
    // WRONG: event.topics, event.body -- SCSpecEventV0Xdr has NO topics/body getters
    // CORRECT: use event.params (List of param entries)
    // Check the actual XDR fields available on SCSpecEventV0Xdr
}
```

### SCSpecEntryXdr Sealed Class Variants

| Kind | Variant | Type |
|------|---------|------|
| `SC_SPEC_ENTRY_FUNCTION_V0` | `SCSpecEntryXdr.FunctionV0` | `.value: SCSpecFunctionV0Xdr` |
| `SC_SPEC_ENTRY_UDT_STRUCT_V0` | `SCSpecEntryXdr.UdtStructV0` | `.value: SCSpecUDTStructV0Xdr` |
| `SC_SPEC_ENTRY_UDT_UNION_V0` | `SCSpecEntryXdr.UdtUnionV0` | `.value: SCSpecUDTUnionV0Xdr` |
| `SC_SPEC_ENTRY_UDT_ENUM_V0` | `SCSpecEntryXdr.UdtEnumV0` | `.value: SCSpecUDTEnumV0Xdr` |
| `SC_SPEC_ENTRY_UDT_ERROR_ENUM_V0` | `SCSpecEntryXdr.UdtErrorEnumV0` | `.value: SCSpecUDTErrorEnumV0Xdr` |
| `SC_SPEC_ENTRY_EVENT_V0` | `SCSpecEntryXdr.EventV0` | `.value: SCSpecEventV0Xdr` |

### NativeUnionVal for Union Values

When passing union-typed arguments to contracts or reading union results:

```kotlin
// result: from the previous steps of this flow
// Void case (no associated values)
val success = NativeUnionVal.VoidCase("Success")

// Tuple case (with associated values)
val data = NativeUnionVal.TupleCase("Data", listOf("field1", 42))

// Check type
if (result.isVoidCase) { /* ... */ }
if (result.isTupleCase) {
    val values = (result as NativeUnionVal.TupleCase).values
}
```

---

## Exception Handling

`ContractClient` and `AssembledTransaction` throw specific exceptions for different failure modes:

| Exception | When |
|-----------|------|
| `SimulationFailedException` | Transaction simulation failed |
| `SendTransactionFailedException` | Sending transaction to network failed |
| `TransactionFailedException` | Transaction included in ledger but failed |
| `TransactionStillPendingException` | Polling timeout reached after a status response; if every status request failed, the last request failure is thrown |
| `ExpiredStateException` | Contract state needs restoration |
| `RestorationFailureException` | Auto-restore failed |
| `NotYetSimulatedException` | Calling result/sign before simulate |
| `NeedsMoreSignaturesException` | Auth entries need signing before submit |
| `NoSignatureNeededException` | Signing a read-only call (set force=true) |
| `ContractSpecException` | Spec parsing or type conversion error |

The exceptions in the table extend `ContractException`:

```kotlin
import com.soneso.stellar.sdk.contract.exception.*
val amount = "100"
val keyPair = KeyPair.fromSecretSeed("SCZANGBA5YHTNYVVV4C3U252E2B6P6F5T3U6MM63WBSBZATAQI3EBTQ4")

try {
    val result = client.invoke<SCValXdr>(
        functionName = "transfer",
        arguments = mapOf("from" to from, "to" to to, "amount" to amount),
        source = from,
        signer = keyPair
    )
} catch (e: SimulationFailedException) {
    println("Simulation failed: ${e.message}")
    // Access the assembled transaction for debugging
    println("Simulation response: ${e.assembledTransaction?.simulation}")
} catch (e: NeedsMoreSignaturesException) {
    println("Need signatures from: ${e.assembledTransaction?.needsNonInvokerSigningBy()}")
} catch (e: TransactionFailedException) {
    println("Transaction failed: ${e.message}")
} catch (e: ContractException) {
    println("Contract error: ${e.message}")
}
```

A failed upload or deployment simulation in `ContractClient` (`install`, `deploy`, `deployFromWasmId`, `deployFromExternalRef`) throws `ContractClientSimulationException`. It is an `IllegalStateException`, not a `ContractException`.
