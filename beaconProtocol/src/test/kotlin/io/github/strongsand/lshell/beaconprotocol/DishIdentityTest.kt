package io.github.strongsand.lshell.beaconprotocol

import org.junit.Assert.*
import org.junit.Test

class DishIdentityTest {
    @Test fun acceptsOnlyAUsableIdentifier() {
        assertEquals("ut01000000-00000000-0000abcd", DishIdentity.normalize(" ut01000000-00000000-0000abcd "))
        listOf(null, "", "   ", "a|b", "a\nb", "é", "x".repeat(DishIdentity.MAX_LENGTH + 1)).forEach {
            assertNull(DishIdentity.normalize(it))
        }
        assertEquals("dish_id", DishIdentity.KEY)
    }
}
