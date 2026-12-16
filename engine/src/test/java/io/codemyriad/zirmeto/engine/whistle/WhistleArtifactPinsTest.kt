package io.codemyriad.zirmeto.engine.whistle

import org.junit.Assert.assertThrows
import org.junit.Test

class WhistleArtifactPinsTest {
    @Test
    fun selfConsistentReplacementCannotAuthorizeRuntime() {
        for (name in listOf("libzirmeto_needle.so", "libzirmeto_whistle_ort.so", WhistleArtifactPins.WEIGHTS)) {
            assertThrows(IllegalStateException::class.java) { WhistleArtifactPins.requireHash(name, "0".repeat(64)) }
        }
        WhistleArtifactPins.requireHash("libzirmeto_needle.so", "f067271e71fb8aec52aca4cc41db135f6642d40eec5a32ab69d81fd3e4446a79")
        WhistleArtifactPins.requireHash("libzirmeto_needle.so", "3ce7ee0100d9bf8e824d3b0e05322ce9db3b69e5948ab901e8dd3610cd14b88d")
    }
}
