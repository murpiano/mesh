package com.mesh.core

/** A viewer borrows the host orientation; repeated size updates must not overwrite its baseline. */
class CastOrientationOverride {
    private var original: Int? = null
    fun apply(current: Int, target: Int): Int {
        if (current != target && original == null) original = current
        return target
    }
    fun release(): Int? = original.also { original = null }
}
