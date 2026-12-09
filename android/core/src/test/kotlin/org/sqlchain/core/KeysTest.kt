package org.sqlchain.core

import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KeysTest {
    /** The chain takes any 33 bytes that start with 02 or 03 as an address (sqlchain.valid_pub);
     *  only faucets check that the key is a point of the curve, as messages need it to be. */
    @Test
    fun addressesNeedNotBePointsOfTheCurve() {
        val keys = (1L..100L).map { byteArrayOf(3) + BigInteger.valueOf(it).to32() }
        val onCurve = keys.count { Secp256k1.isPublicKey(it) }
        assertTrue(onCurve in 30..70, "about half of all x are on the curve: $onCurve")
        assertTrue(keys.all { Secp256k1.isAddress(it) })
        val real = Key.random().pub
        assertTrue(Secp256k1.isAddress(real) && Secp256k1.isPublicKey(real))
        assertFalse(Secp256k1.isAddress(byteArrayOf(4) + real.copyOfRange(1, 33)))
        assertFalse(Secp256k1.isAddress(real.copyOfRange(0, 32)))
        assertFalse(Secp256k1.isAddress(ZERO_PUB))
    }
}
