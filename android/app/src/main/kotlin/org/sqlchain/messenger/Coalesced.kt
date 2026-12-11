package org.sqlchain.messenger

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * A job that runs one at a time, and once more when asked again while it runs: that last run sees
 * what changed meanwhile (asked again many times, it still runs once more). Dropping the request
 * instead loses what it was for: the Data tab was read before restored contacts came, and not
 * again with them (an e2e run). For one thread: ask on [scope]'s, which runs it.
 */
class Coalesced(private val scope: CoroutineScope, private val body: suspend () -> Unit) {
    private var job: Job? = null
    private var again = false

    fun request() {
        if (job?.isActive == true) {
            again = true
            return
        }
        job = scope.launch {
            do {
                again = false
                body()
            } while (again)
        }
    }

    /** Stop it: a run in progress ends, and none more is due. */
    fun cancel() {
        again = false
        job?.cancel()
    }
}
