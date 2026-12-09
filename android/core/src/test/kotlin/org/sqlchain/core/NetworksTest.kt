package org.sqlchain.core

import kotlin.test.Test
import kotlin.test.assertEquals

/** The networks, addresses typed by hand, and how the app picks a node (Networks.kt). */
class NetworksTest {
    @Test
    fun networksAndSeeds() {
        assertEquals(2009, Network.MAIN.port)
        assertEquals(2010, Network.TEST.port)
        assertEquals(listOf("http://sqlchain.darkzeros.mooo.com:2009"), Network.MAIN.seedUrls())
        assertEquals(listOf("http://sqlchain.darkzeros.mooo.com:2010"), Network.TEST.seedUrls())
        assertEquals(Network.TEST, Network.byId("test"))
        assertEquals(null, Network.byId("prod"))
    }

    @Test
    fun addressesAsSqlchaindReadsThem() {
        // The same cases as tests/test_10_discovery.py::test_networks_and_their_ports.
        val cases = mapOf(
            "1.2.3.4" to "http://1.2.3.4:2010",
            "1.2.3.4:99" to "http://1.2.3.4:99",
            "[2001:db8::1]" to "http://[2001:db8::1]:2010",
            "[2001:db8::1]:99" to "http://[2001:db8::1]:99",
            "2001:db8::1" to "http://[2001:db8::1]:2010",
            "https://x.org" to "https://x.org",
            " node.example " to "http://node.example:2010",
            "http://10.0.2.2:8401/" to "http://10.0.2.2:8401",
        )
        for ((typed, url) in cases) assertEquals(url, seedUrl(typed, 2010), typed)
    }

    private fun node(url: String, height: Long, ms: Long, network: String? = "test", chain: String = "c1") =
        NodeInfo(url, ms, network, chain, height, peers = 3, faucet = false, version = "1")

    @Test
    fun theMostBlocksThenTheFastest() {
        val ranked = NodeFinder.rank(listOf(
            node("slow-tip", 100, 300), node("fast-tip", 100, 20), node("one-behind", 99, 10),
            node("lagging", 80, 5), node("far-behind", 10, 1),
        ))
        assertEquals(listOf("one-behind", "fast-tip", "slow-tip", "lagging", "far-behind"), ranked.map { it.url })
        assertEquals(emptyList(), NodeFinder.rank(emptyList()))
    }

    @Test
    fun findsNodesThroughTheSeedAndKeepsTheRightNetwork() {
        val nodes = mapOf(
            "http://seed:2010" to node("http://seed:2010", 50, 40),
            "http://a:2010" to node("http://a:2010", 50, 10),
            "http://b:2010" to node("http://b:2010", 50, 5, network = "main"),       // another network
            "http://c:2010" to node("http://c:2010", 50, 5, chain = "c2"),           // another chain
            // http://d:2010 does not answer
        )
        val asked = mutableListOf<String>()
        val finder = NodeFinder(
            probe = { nodes[it] },
            neighbours = { asked.add(it); listOf("http://a:2010/", "http://b:2010", "http://c:2010", "http://d:2010") },
        )
        val found = finder.find(listOf("http://seed:2010"), Network.TEST)
        assertEquals(listOf("http://seed:2010"), asked)
        assertEquals(listOf("http://c:2010", "http://a:2010", "http://seed:2010"), found.map { it.url })
        val sameChain = finder.find(listOf("http://seed:2010"), Network.TEST, chainId = "c1")
        assertEquals(listOf("http://a:2010", "http://seed:2010"), sameChain.map { it.url })
        // A custom address: any network.
        assertEquals(4, finder.find(listOf("http://seed:2010"), null).size)
    }

    @Test
    fun aSeedThatIsDownStillLetsTheOthersAnswer() {
        val finder = NodeFinder(
            probe = { if (it == "http://a:2010") node(it, 5, 10) else null },
            neighbours = { throw ApiException(0, "network", "down") },
        )
        assertEquals(listOf("http://a:2010"), finder.find(listOf("http://seed:2010", "http://a:2010"), Network.TEST).map { it.url })
    }
}
