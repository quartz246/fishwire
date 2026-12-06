package com.fishwire.app

import org.web3j.abi.FunctionEncoder
import org.web3j.abi.FunctionReturnDecoder
import org.web3j.abi.TypeReference
import org.web3j.abi.datatypes.Address
import org.web3j.abi.datatypes.DynamicArray
import org.web3j.abi.datatypes.DynamicBytes
import org.web3j.abi.datatypes.Function
import org.web3j.abi.datatypes.Type
import org.web3j.abi.datatypes.generated.Bytes32
import org.web3j.abi.datatypes.generated.Uint256
import org.web3j.abi.datatypes.generated.Uint64
import org.web3j.abi.datatypes.generated.Uint96
import org.web3j.protocol.Web3j
import org.web3j.protocol.core.DefaultBlockParameter
import org.web3j.protocol.core.DefaultBlockParameterName
import org.web3j.protocol.core.methods.request.EthFilter
import org.web3j.protocol.core.methods.request.Transaction
import org.web3j.protocol.core.methods.response.Log
import org.web3j.protocol.http.HttpService
import org.web3j.tx.RawTransactionManager
import org.web3j.utils.Numeric
import java.math.BigDecimal
import java.math.BigInteger

/** X Layer mainnet: the escrow that holds deposits, pays relays and asks the TapeOut circuit for the payout decision. */
object Chain {
    const val RPC = "https://rpc.xlayer.tech"
    val CHAIN_ID: BigInteger = BigInteger.valueOf(196)
    var escrow = "0x0000000000000000000000000000000000000000"   // set from assets/hop.json
    var explorer = "https://www.oklink.com/xlayer/tx/"
    private val web3 by lazy { Web3j.build(HttpService(RPC)) }
    private val tm by lazy { RawTransactionManager(web3, Wallet.creds, 196L) }
    private var fromBlock: BigInteger? = null

    fun okb(wei: BigInteger): String = BigDecimal(wei).movePointLeft(18).setScale(6, java.math.RoundingMode.DOWN).stripTrailingZeros().toPlainString()
    fun wei(okb: String): BigInteger = BigDecimal(okb).movePointRight(18).toBigInteger()

    fun load(ctx: android.content.Context) {
        try {
            val j = org.json.JSONObject(ctx.assets.open("hop.json").bufferedReader().readText())
            escrow = j.getString("escrow").lowercase()
            explorer = j.optString("explorer", explorer)
        } catch (_: Exception) {}
    }

    private fun call(f: Function): List<Type<*>> {
        val r = web3.ethCall(Transaction.createEthCallTransaction(Wallet.address, escrow, FunctionEncoder.encode(f)), DefaultBlockParameterName.LATEST).send()
        if (r.hasError()) throw Exception(r.error.message)
        return FunctionReturnDecoder.decode(r.value, f.outputParameters)
    }

    private fun send(f: Function, value: BigInteger = BigInteger.ZERO): String {
        val data = FunctionEncoder.encode(f)
        val gp = web3.ethGasPrice().send().gasPrice
        val est = web3.ethEstimateGas(Transaction.createFunctionCallTransaction(Wallet.address, null, gp, null, escrow, value, data)).send()
        if (est.hasError()) throw Exception(est.error.message)
        val gas = est.amountUsed.multiply(BigInteger.valueOf(13)).divide(BigInteger.TEN)
        val r = tm.sendTransaction(gp, gas, escrow, data, value)
        if (r.hasError()) throw Exception(r.error.message)
        return r.transactionHash
    }

    private fun u(o: Type<*>) = o.value as BigInteger
    private fun outU() = TypeReference.create(Uint256::class.java)

    fun balance(): BigInteger = web3.ethGetBalance(Wallet.address, DefaultBlockParameterName.LATEST).send().balance
    fun deposit(): BigInteger = u(call(Function("deposits", listOf(Address(Wallet.address)), listOf(outU())))[0])
    fun earned(): BigInteger = u(call(Function("balances", listOf(Address(Wallet.address)), listOf(outU())))[0])
    fun topUp(wei: BigInteger) = send(Function("deposit", emptyList(), emptyList()), wei)
    fun withdraw() = send(Function("withdraw", emptyList(), emptyList()))

    fun post(p: Packet): String = send(Function("post", listOf(
        Bytes32(Numeric.hexStringToByteArray(p.id)), Address(p.sender), Address(p.recipient), Uint96(BigInteger(p.amount)), Uint96(BigInteger(p.fee)), Uint64(p.expiry),
        DynamicBytes(p.payload()), DynamicBytes(Numeric.hexStringToByteArray(p.senderSig)),
        DynamicArray(Address::class.java, p.hops.map { Address(it.a) }),
        DynamicArray(DynamicBytes::class.java, p.hops.map { DynamicBytes(Numeric.hexStringToByteArray(it.s)) })), emptyList()))

    /** The receipt is signed by the recipient key (or the one-time key of a private send); my main wallet pays the gas. */
    fun settle(id: String, oneTime: org.web3j.crypto.ECKeyPair? = null): String {
        val h = Proofs.receiptHash(id)
        val sig = if (oneTime != null) Privacy.signWith(oneTime, h) else Wallet.sign(h)
        return send(Function("settle", listOf(Bytes32(Numeric.hexStringToByteArray(id)), DynamicBytes(sig)), emptyList()))
    }

    /** Posted(bytes32 indexed msgId, address indexed sender, address indexed recipient, uint256 amount, uint256 fee, uint64 expiry, bytes payload, address[] hops) */
    private val POSTED = Numeric.toHexString(Wallet.keccak("Posted(bytes32,address,address,uint256,uint256,uint64,bytes,address[])".toByteArray()))

    fun poll() {
        val head = web3.ethBlockNumber().send().blockNumber
        var from = fromBlock ?: head.subtract(BigInteger.valueOf(6_000)).max(BigInteger.ZERO)
        while (from <= head) {
            val to = from.add(BigInteger.valueOf(99)).min(head)
            val f = EthFilter(DefaultBlockParameter.valueOf(from), DefaultBlockParameter.valueOf(to), escrow)
            f.addSingleTopic(POSTED)   // all messages: private ones go to one-time addresses only I can recognise
            val logs = web3.ethGetLogs(f).send()
            if (logs.hasError()) throw Exception(logs.error.message)
            for (r in logs.logs) handle(r.get() as Log)
            from = to.add(BigInteger.ONE)
            fromBlock = from
        }
    }

    private fun handle(l: Log) {
        val id = l.topics[1]
        val sender = "0x" + l.topics[2].takeLast(40)
        val recipient = "0x" + l.topics[3].takeLast(40)
        @Suppress("UNCHECKED_CAST")
        val out = FunctionReturnDecoder.decode(l.data, listOf(
            TypeReference.create(Uint256::class.java) as TypeReference<Type<*>>,
            TypeReference.create(Uint256::class.java) as TypeReference<Type<*>>,
            TypeReference.create(Uint64::class.java) as TypeReference<Type<*>>,
            TypeReference.create(DynamicBytes::class.java) as TypeReference<Type<*>>,
            object : TypeReference<DynamicArray<Address>>() {} as TypeReference<Type<*>>))
        val amount = out[0].value as BigInteger
        val payload = out[3].value as ByteArray
        @Suppress("UNCHECKED_CAST") val hops = (out[4].value as List<Address>).size
        if (recipient == Wallet.address) {
            if (!settled(id) && !isSettledOnChain(id)) Relay.delivered(id, sender, String(payload), hops, amount)
        } else {
            val o = Privacy.open(recipient, payload) ?: return
            if (!settled(id) && !isSettledOnChain(id)) Relay.delivered(id, sender, o.body, hops, amount, o.oneTimeKey)
        }
    }

    /** getMsg(bytes32) returns the Msg struct; `settled` is its 5th field (sender, recipient, fee, expiry, settled, ...). */
    fun isSettled(id: String): Boolean = isSettledOnChain(id)

    private fun isSettledOnChain(id: String): Boolean = try {
        val data = FunctionEncoder.encode(Function("getMsg", listOf(Bytes32(Numeric.hexStringToByteArray(id))), emptyList()))
        val r = web3.ethCall(Transaction.createEthCallTransaction(Wallet.address, escrow, data), DefaultBlockParameterName.LATEST).send().value
        val words = Numeric.cleanHexPrefix(r)
        // word 0 = offset to the tuple; tuple starts at that offset; settled is word 4 of the tuple
        val off = BigInteger(words.substring(0, 64), 16).toInt() * 2
        words.substring(off + 4 * 64, off + 5 * 64).trimStart('0').isNotEmpty()
    } catch (_: Exception) { false }

    private val done = HashSet<String>()
    private fun settled(id: String): Boolean = !done.add(id)
}
