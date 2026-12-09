package org.sqlchain.messenger

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.sqlchain.core.TxFailed
import org.sqlchain.core.Wallet
import java.io.Closeable
import java.util.concurrent.Executors

/**
 * The thread every call to the node goes through, one at a time, so that transactions take
 * their nonces in order. A write waits for its block elsewhere ([included]): blocks can be
 * minutes apart, and the status refresh, which runs here too, stopped while one waited.
 */
class ChainThread(
    private val thread: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher(),
    private val waiting: CoroutineDispatcher = Dispatchers.IO,
) : Closeable {
    suspend fun <T> run(f: suspend () -> T): T = withContext(thread) { f() }

    /** The log entry of a transaction pooled with the node's answer [pending], once a block
     *  includes it; throws [TxFailed] if it failed there. */
    suspend fun included(w: Wallet, pending: JSONObject): JSONObject = included { w.waitFor(pending.getString("tx_hash")) }

    /** [wait] (blocking) off the chain thread, which stays free meanwhile. */
    suspend fun included(wait: () -> JSONObject): JSONObject {
        val e = withContext(waiting) { wait() }
        if (e.optString("status") != "ok") throw TxFailed(e)
        return e
    }

    override fun close() = thread.close()
}
