package org.sqlchain.core

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The public SQLChain networks, as sqlchaind/networks.py defines them: main on port 2009, test on
 *  2010 ("will" and "win", words 2009 and 2010 of the BIP39 list, from the project's hidden message). */
enum class Network(val id: String, val label: String, val port: Int) {
    MAIN("main", "Main network", 2009),
    TEST("test", "Test network", 2010);

    /** The seed nodes' URLs: always up, and they know the others. */
    fun seedUrls(): List<String> = SEEDS.map { seedUrl(it, port) }

    companion object {
        const val SEED_HOST = "sqlchain.darkzeros.mooo.com"
        val SEEDS = listOf(SEED_HOST)

        fun byId(id: String?): Network? = entries.firstOrNull { it.id == id }
    }
}

/**
 * A node's URL from what a person types: a full URL as it is; a host name or IPv4 address, with
 * or without a port; an IPv6 address, bare or in brackets. Without a port, [defaultPort].
 */
fun seedUrl(address: String, defaultPort: Int): String {
    val a = address.trim().trimEnd('/')
    return when {
        "://" in a -> a
        a.startsWith("[") -> if ("]:" in a) "http://$a" else "http://$a:$defaultPort"
        a.count { it == ':' } == 1 -> "http://$a"
        ':' in a -> "http://[$a]:$defaultPort"
        else -> "http://$a:$defaultPort"
    }
}

/** What a node said when the app probed it. */
data class NodeInfo(
    val url: String,
    val latencyMs: Long,
    val network: String?,
    val chainId: String,
    val height: Long,
    val peers: Int,
    val faucet: Boolean,
    val version: String,
)

/**
 * Finds the nodes of a network from its seeds (or an address the person entered): asks each for
 * the nodes it knows (GET /p2p/nodes), probes them all at once (GET /status) and ranks those on
 * the right network: the most blocks first (a node that lags behind serves an old state), then
 * the fastest to answer.
 */
class NodeFinder(
    private val probe: (String) -> NodeInfo? = ::probeNode,
    private val neighbours: (String) -> List<String> = ::knownNodes,
    private val maxNodes: Int = 24,
) {
    /**
     * [network]: the nodes must say they are on it (null: any). [chainId]: and on this chain,
     * once the app knows it. Returns the nodes that answered, best first.
     */
    fun find(start: List<String>, network: Network?, chainId: String? = null): List<NodeInfo> {
        val urls = LinkedHashSet<String>()
        start.forEach { urls.add(it.trimEnd('/')) }
        for (u in start) runCatching { neighbours(u) }.getOrDefault(emptyList()).forEach {
            if (urls.size < maxNodes) urls.add(it.trimEnd('/'))
        }
        val pool = Executors.newFixedThreadPool(minOf(8, urls.size.coerceAtLeast(1)))
        try {
            val futures = urls.map { u -> pool.submit(Callable { runCatching { probe(u) }.getOrNull() }) }
            val found = futures.mapNotNull { runCatching { it.get(20, TimeUnit.SECONDS) }.getOrNull() }
            return rank(found.filter { n ->
                (network == null || n.network == network.id) && (chainId == null || n.chainId == chainId)
            })
        } finally {
            pool.shutdownNow()
        }
    }

    companion object {
        /** The most blocks first; within a block of the best, the fastest. */
        fun rank(nodes: List<NodeInfo>): List<NodeInfo> {
            val best = nodes.maxOfOrNull { it.height } ?: return emptyList()
            return nodes.sortedWith(compareBy<NodeInfo> { if (it.height >= best - 1) 0 else 1 }
                .thenBy { if (it.height >= best - 1) it.latencyMs else -it.height }
                .thenBy { it.url })
        }
    }
}

/** GET /status of [url], timed; null if it does not answer as a SQLChain node. */
fun probeNode(url: String): NodeInfo? {
    val t0 = System.nanoTime()
    val st = runCatching { Api(url, timeoutMs = 6_000).status() }.getOrNull() ?: return null
    val ms = (System.nanoTime() - t0) / 1_000_000
    if (!st.has("chain_id")) return null
    return NodeInfo(
        url = url.trimEnd('/'),
        latencyMs = ms,
        network = st.optString("network").takeIf { it.isNotEmpty() && it != "null" }
            ?: st.optJSONObject("config")?.optString("network")?.takeIf { it.isNotEmpty() },
        chainId = st.getString("chain_id"),
        height = st.optLong("height", -1),
        peers = st.optInt("peers"),
        faucet = st.has("faucet") && !st.isNull("faucet"),
        version = st.optString("version"),
    )
}

/** The node URLs [url] knows (its verified peers, GET /p2p/nodes). */
fun knownNodes(url: String): List<String> {
    val a = Api(url, timeoutMs = 6_000).nodes()
    return List(a.length()) { a.getJSONObject(it).optString("url") }.filter {
        it.startsWith("http://") || it.startsWith("https://")
    }
}
