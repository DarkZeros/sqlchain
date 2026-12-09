package org.sqlchain.messenger

import org.json.JSONObject
import org.sqlchain.core.Key
import org.sqlchain.core.toHex
import org.sqlchain.messenger.ui.Rent
import org.sqlchain.messenger.ui.formatCredits
import org.sqlchain.messenger.ui.formatDuration
import org.sqlchain.messenger.ui.rentOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What Account shows about credits and rent, and how the contacts kept on the chain merge. */
class AccountLogicTest {
    @Test
    fun creditsInTheirShortestUnitRoundedDown() {
        assertEquals("0 cr", formatCredits(0))
        assertEquals("999 cr", formatCredits(999))
        assertEquals("1 kcr", formatCredits(1_000))
        assertEquals("1.5 kcr", formatCredits(1_500))
        assertEquals("999 kcr", formatCredits(999_999))          // not "1000 kcr" or "1 Mcr": never more than there is
        assertEquals("1.23 Mcr", formatCredits(1_239_999))
        assertEquals("12.3 Mcr", formatCredits(12_345_678))
        assertEquals("100 Mcr", formatCredits(100_000_000))
        assertEquals("1 Gcr", formatCredits(1_000_000_000))
        assertEquals("1 Tcr", formatCredits(1_000_000_000_000))
        assertEquals("9.22 Ecr", formatCredits(Long.MAX_VALUE))
        assertEquals("-1.5 kcr", formatCredits(-1_500))
    }

    @Test
    fun durationsInTheirLargestUnitWithOneDecimal() {
        val day = 86_400_000.0
        assertEquals("1.5y", formatDuration(1.5 * 365.25 * day))
        assertEquals("1.0y", formatDuration(365.25 * day))
        assertEquals("11.9mo", formatDuration(364 * day))
        assertEquals("1.0mo", formatDuration(31 * day))
        assertEquals("30.0d", formatDuration(30 * day))
        assertEquals("1.0d", formatDuration(day))
        assertEquals("23.9h", formatDuration(day - 60_000))
        assertEquals("30.0min", formatDuration(30 * 60_000.0))
        assertEquals("0.0min", formatDuration(0.0))
        assertEquals("31,688.0y", formatDuration(1e12 * 1000))      // grouped, still one decimal
    }

    /** At 10 s a block, 8640 blocks a day: rent per day, and how long the credits pay it. */
    @Test
    fun rentAndHowLongTheCreditsLast() {
        assertEquals(Rent(20, 172_800, "1.5y"), rentOf(20 * 8640 * 548, 20, 10_000))
        assertEquals(Rent(20, 172_800, "12.0h"), rentOf(20 * 4320 + 19, 20, 10_000))
        assertEquals(Rent(20, null, null), rentOf(1_000, 20, null))     // before the node's config is known
        assertEquals("0.0min", rentOf(0, 20, 10_000).lasts)
    }

    private val alicePub = Key.fromMnemonic("remember always you liberty human group will win over abuse govern virus", 1).pub.toHex()

    private fun contact(acc: Long, name: String, updated: Long, onChain: Boolean = false, allowed: Boolean? = null) =
        Contact(acc, alicePub, name, allowed, "notes on $name", updated, onChain)

    @Test
    fun theNewerVersionOfARecordWins() {
        val local = listOf(
            contact(1, "older here", 100, onChain = true, allowed = true),
            contact(2, "newer here", 300),
            contact(3, "only here", 0),                         // from before records were kept on the chain
        )
        val chain = mapOf(
            "contact:1" to contact(1, "newer there", 200).record(),
            "contact:2" to contact(2, "older there", 200).record(),
            "contact:4" to contact(4, "only there", 50).record(),
        )
        val m = mergeVault(local, Profile(), emptySet(), chain)
        val byAcc = m.contacts.associateBy { it.accId }
        assertEquals("newer there", byAcc.getValue(1).name)
        assertEquals("notes on newer there", byAcc.getValue(1).notes)
        assertEquals(true, byAcc.getValue(1).allowed, "the inbox's list is not in the record: kept")
        assertTrue(byAcc.getValue(1).onChain)
        assertEquals("newer here", byAcc.getValue(2).name)
        assertEquals("only here", byAcc.getValue(3).name)
        assertEquals(Contact(4, alicePub, "only there", null, "notes on only there", 50, true), byAcc[4])
        assertEquals(setOf("contact:2", "contact:3"), m.put.keys)
        assertEquals("newer here", m.put.getValue("contact:2").getString("name"))
        assertTrue(m.remove.isEmpty())
    }

    /** A contact removed here is removed there, not brought back; a node that is behind and
     *  leaves records out does not delete them here. */
    @Test
    fun removalsGoToTheChainAndAbsencesDoNotComeBack() {
        val chain = mapOf("contact:5" to contact(5, "removed here", 10).record())
        val m = mergeVault(listOf(contact(6, "on the chain before", 10, onChain = true)), Profile(), setOf("contact:5", "contact:7"), chain)
        assertEquals(listOf(6L), m.contacts.map { it.accId })
        assertEquals(setOf("contact:5"), m.remove)
        assertEquals(setOf("contact:6"), m.put.keys)
        assertTrue(!m.contacts.single().onChain)
    }

    @Test
    fun recordsThatAreNotContactsWeCanWriteToAreSkipped() {
        val offCurve = "02" + "00".repeat(31) + "05"
        val chain = mapOf(
            "contact:8" to JSONObject().put("acc", 9).put("pub", alicePub).put("name", "wrong account"),
            "contact:10" to JSONObject().put("acc", 10).put("pub", offCurve).put("name", "no key"),
            "contact:x" to JSONObject().put("name", "not a number"),
            "note:1" to JSONObject().put("text", "a later kind of record"),
        )
        assertTrue(mergeVault(emptyList(), Profile(), emptySet(), chain).contacts.isEmpty())
    }

    @Test
    fun theProfileMergesLikeAContact() {
        val there = mapOf(PROFILE to Profile("Ana", "from the chain", 200).record())
        assertEquals(Profile("Ana", "from the chain", 200, true), mergeVault(emptyList(), Profile(), emptySet(), there).profile)
        val newer = Profile("Ana B.", "changed here", 300)
        val m = mergeVault(emptyList(), newer, emptySet(), there)
        assertEquals(newer, m.profile)
        assertEquals("changed here", m.put.getValue(PROFILE).getString("notes"))
        val none = mergeVault(emptyList(), Profile(), emptySet(), emptyMap())
        assertTrue(none.put.isEmpty(), "nothing to store before a name or notes are set")
    }
}
