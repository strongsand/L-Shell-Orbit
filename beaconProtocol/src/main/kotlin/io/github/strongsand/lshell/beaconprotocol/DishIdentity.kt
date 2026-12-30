package io.github.strongsand.lshell.beaconprotocol

/**
 * Additive history field: the hardware id the dish itself reported. A Beacon that does not know it
 * omits [KEY]; the reader must keep such rows unidentified instead of assuming a dish.
 */
object DishIdentity {
    const val KEY = "dish_id"
    const val MAX_LENGTH = 128

    /** Null when absent, blank or not usable as an identity. Case is preserved: the dish owns it. */
    fun normalize(raw: String?): String? = raw?.trim()?.takeIf { id ->
        id.isNotEmpty() && id.length <= MAX_LENGTH && id.all { it in '!'..'~' && it != '|' }
    }
}
