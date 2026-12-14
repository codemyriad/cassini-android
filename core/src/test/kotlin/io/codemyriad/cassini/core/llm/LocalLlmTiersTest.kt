package io.codemyriad.cassini.core.llm

import io.codemyriad.cassini.core.llm.HarnessParity.strings
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * The vendored cassini-ux local LLM catalog (`contract/local-llm-tiers.json`, pinned in `UPSTREAM.json`), the
 * contract's tier walk across hardware profiles, the Android phone policy, user overrides and llama.cpp settings.
 */
class LocalLlmTiersTest {
    private val vendor = File(System.getProperty("cassini.uxVendor"))
    private val catalog = LocalLlmTiers.bundled()

    @Test fun vendoredCatalogMatchesItsPinAndIsBundledVerbatim() {
        val pin = JSONObject(File(vendor, "UPSTREAM.json").readText()).getJSONObject("files")
        for (name in listOf("contract/local-llm-tiers.json", "contract/LOCAL-LLM-TIERS.md")) {
            val entry = pin.getJSONObject(name)
            assertEquals(name, name, entry.getString("source"))
            assertEquals(name, PINNED_COMMIT, entry.getString("commit"))
            val bytes = File(vendor, name).readBytes()
            assertEquals(name, entry.getString("sha256"), digest(bytes))
        }
        val bundled = checkNotNull(
            LocalLlmTiers::class.java.getResourceAsStream(LocalLlmTiers.RESOURCE_PATH)
        ).use { it.readBytes() }
        assertArrayEquals(File(vendor, "contract/local-llm-tiers.json").readBytes(), bundled)
        assertEquals(LocalLlmTiers.SCHEMA_VERSION, catalog.schemaVersion)
        assertEquals(listOf("near-luna", "balanced", "low-ram"), catalog.tiers.map { it.id })
    }

    @Test fun catalogFieldsParse() {
        val lowRam = checkNotNull(catalog.tier("low-ram"))
        assertEquals("gemma-4-e2b-it-iq4_xs-q8_0", lowRam.model.id)
        assertEquals("IQ4_XS", lowRam.model.quant)
        assertEquals("q8_0", lowRam.model.kvCache)
        assertTrue(lowRam.model.flashAttn)
        assertNull(lowRam.minVramGib)
        assertEquals(16384, lowRam.model.ctxSize)
        val balanced = checkNotNull(catalog.tier("balanced"))
        assertEquals(HighRamVariant("gemma-4-e4b-it-q4_k_m-f16", "f16", 10.5, 10.5), balanced.model.highRam)
        assertEquals(1024, checkNotNull(catalog.tier("near-luna")).model.thinkingBudget)
    }

    /** Workstation, GPU, 16 GB laptop, phone, low-disk and too-small profiles, as the reference `select_tier` picks. */
    @Test fun selectionMatchesTheReferenceAcrossHardwareProfiles() {
        val cases = HarnessParity.json.getJSONObject("tiers")
        assertTrue(cases.length() >= 10)
        for (name in cases.keys()) {
            val case = cases.getJSONObject(name)
            val hardware = LlmHardware(
                freeRamGib = if (case.isNull("free_ram_gib")) null else case.getDouble("free_ram_gib"),
                vramGib = if (case.isNull("vram_gib")) null else case.getDouble("vram_gib"),
                freeDiskGib = case.getDouble("free_disk_gib"),
            )
            val selection = catalog.select(hardware)
            when (val expected = case.getString("tier_id")) {
                "unknown-ram" -> assertEquals(
                    name,
                    TierSelection.Unavailable(TierSelection.Reason.UNKNOWN_MEMORY),
                    selection
                )
                "cloud-or-too-constrained" -> assertEquals(
                    name,
                    TierSelection.Unavailable(TierSelection.Reason.TOO_CONSTRAINED),
                    selection
                )
                else -> {
                    val local = selection as TierSelection.Local
                    assertEquals(name, expected, local.tier.id)
                    assertEquals(name, case.getString("model"), local.modelId)
                    assertEquals(name, case.getString("kv_cache"), local.kvCache)
                }
            }
        }
    }

    @Test fun gpuBackedTierChecksKvPrecisionAgainstVram() {
        val gpu = catalog.select(
            LlmHardware(freeRamGib = 12.0, vramGib = 8.0, freeDiskGib = 50.0)
        ) as TierSelection.Local
        assertEquals("balanced", gpu.tier.id)
        assertTrue(gpu.gpuBacked)
        assertEquals("q8_0", gpu.kvCache)
        val bigGpu = catalog.select(
            LlmHardware(freeRamGib = 4.0, vramGib = 11.0, freeDiskGib = 50.0)
        ) as TierSelection.Local
        assertEquals("balanced", bigGpu.tier.id)
        assertEquals("f16", bigGpu.kvCache)
    }

    @Test fun phonesDefaultToTierOneAndAllowTierTwoOnlyWithTwelveGigabytes() {
        fun pick(total: Double, avail: Double, disk: Double) = PhoneTierPolicy.select(catalog, total, avail, disk)
        // 8 GB phone with plenty available: still Tier 1 (E2B IQ4_XS, q8_0 KV).
        val eight = pick(total = 7.4, avail = 8.0, disk = 30.0) as TierSelection.Local
        assertEquals("low-ram", eight.tier.id)
        assertEquals("gemma-4-e2b-it-iq4_xs-q8_0", eight.modelId)
        assertEquals("q8_0", eight.kvCache)
        // 12 GB phone (totalMem about 11.2 GiB) with enough available memory: Tier 2 with q8_0 KV.
        val twelve = pick(total = 11.2, avail = 8.0, disk = 30.0) as TierSelection.Local
        assertEquals("balanced", twelve.tier.id)
        assertEquals("q8_0", twelve.kvCache)
        // 12 GB phone that is busy: safe downgrade to Tier 1.
        assertEquals("low-ram", (pick(total = 11.2, avail = 5.0, disk = 30.0) as TierSelection.Local).tier.id)
        // 16 GB tablet with lots free: capped at Tier 2 (near-luna is a desktop tier); f16 KV once backing allows.
        val tablet = pick(total = 15.0, avail = 15.0, disk = 30.0) as TierSelection.Local
        assertEquals("balanced", tablet.tier.id)
        assertEquals("f16", tablet.kvCache)
        // 12 GB phone short of disk for Tier 2: Tier 1.
        assertEquals("low-ram", (pick(total = 11.2, avail = 9.0, disk = 4.0) as TierSelection.Local).tier.id)
        // Below the Tier 1 RAM or disk floor: no local LLM.
        assertEquals(
            TierSelection.Unavailable(TierSelection.Reason.TOO_CONSTRAINED),
            pick(total = 5.5, avail = 2.5, disk = 30.0)
        )
        assertEquals(
            TierSelection.Unavailable(TierSelection.Reason.TOO_CONSTRAINED),
            pick(total = 11.2, avail = 9.0, disk = 3.0)
        )
    }

    /** D-1473: short storage walks down one tier at a time; every floor is inclusive, as the contract's `>=`. */
    @Test fun lowStorageDowngradesOneTierAtATimeAtInclusiveDiskFloors() {
        fun tierAt(disk: Double, ram: Double? = 32.0, vram: Double? = null) =
            (catalog.select(LlmHardware(ram, vram, disk)) as? TierSelection.Local)?.tier?.id
        assertEquals("near-luna", tierAt(12.0))
        assertEquals("balanced", tierAt(11.99))
        assertEquals("balanced", tierAt(6.0))
        assertEquals("low-ram", tierAt(5.99))
        assertEquals("low-ram", tierAt(3.5))
        assertNull(tierAt(3.49))
        // A big GPU never lifts a disk floor: the weights still have to fit.
        assertEquals("balanced", tierAt(11.99, ram = 4.0, vram = 24.0))
        assertEquals(
            "plenty of memory but no room for weights is too constrained, not unknown",
            TierSelection.Unavailable(TierSelection.Reason.TOO_CONSTRAINED),
            catalog.select(LlmHardware(freeRamGib = 32.0, vramGib = 24.0, freeDiskGib = 0.0)),
        )
        assertEquals(
            "no memory figure is never a recommendation, whatever the disk says",
            TierSelection.Unavailable(TierSelection.Reason.UNKNOWN_MEMORY),
            catalog.select(LlmHardware(freeRamGib = null, vramGib = null, freeDiskGib = 0.0)),
        )
    }

    /** A downgrade for storage keeps the lower tier's own runtime knobs; it never inherits the higher tier's KV. */
    @Test fun storageDowngradeUsesTheLowerTiersModelAndKvCache() {
        val desktop = catalog.select(LlmHardware(32.0, null, 5.99)) as TierSelection.Local
        assertEquals("gemma-4-e2b-it-iq4_xs-q8_0", desktop.modelId)
        assertEquals("q8_0", desktop.kvCache)
        assertEquals(16384, desktop.ctxSize)
        assertFalse(desktop.exceedsHardware)
        val gpu = catalog.select(LlmHardware(4.0, 24.0, 11.99)) as TierSelection.Local
        assertTrue(gpu.gpuBacked)
        assertEquals("gemma-4-e4b-it-q4_k_m-f16", gpu.modelId)
        assertEquals("f16", gpu.kvCache)
    }

    @Test fun phonePolicyBoundariesAreInclusive() {
        fun tier(total: Double, avail: Double?, disk: Double) =
            (PhoneTierPolicy.select(catalog, total, avail, disk) as? TierSelection.Local)?.tier?.id
        // The 12 GB cap: totalMem of exactly 11 GiB qualifies, just below does not.
        assertEquals("balanced", tier(PhoneTierPolicy.BALANCED_MIN_TOTAL_RAM_GIB, 9.0, 30.0))
        assertEquals("low-ram", tier(10.99, 9.0, 30.0))
        // Free RAM floors.
        assertEquals("balanced", tier(11.2, 7.5, 30.0))
        assertEquals("low-ram", tier(11.2, 7.49, 30.0))
        assertEquals("low-ram", tier(7.4, 3.5, 30.0))
        assertNull(tier(7.4, 3.49, 30.0))
        // Free disk floors on a 12 GB phone: Tier 2 needs 6 GiB, Tier 1 3.5 GiB.
        assertEquals("balanced", tier(11.2, 9.0, 6.0))
        assertEquals("low-ram", tier(11.2, 9.0, 5.99))
        assertEquals("low-ram", tier(11.2, 9.0, 3.5))
        assertNull(tier(11.2, 9.0, 3.49))
        // A refused availMem on a 12 GB phone: no tier on a guess.
        assertEquals(
            TierSelection.Unavailable(TierSelection.Reason.UNKNOWN_MEMORY),
            PhoneTierPolicy.select(catalog, 11.2, null, 30.0),
        )
    }

    @Test fun highRamKvPromotionStartsExactlyAtItsThreshold() {
        fun kv(avail: Double) = (PhoneTierPolicy.select(catalog, 15.0, avail, 30.0) as TierSelection.Local).kvCache
        assertEquals("f16", kv(10.5))
        assertEquals("q8_0", kv(10.49))
    }

    @Test fun overrideOnLowStorageNeedsRoomForTheChosenWeights() {
        val hardware = LlmHardware(freeRamGib = 4.0, vramGib = null, freeDiskGib = 5.99)
        assertNull(catalog.choose("balanced", hardware))
        val tight = checkNotNull(catalog.choose("balanced", hardware.copy(freeDiskGib = 6.0)))
        assertTrue("4 GiB free is below the Tier 2 RAM floor", tight.exceedsHardware)
        assertFalse(checkNotNull(catalog.choose("low-ram", hardware)).exceedsHardware)
        assertNull(catalog.choose("low-ram", hardware.copy(freeDiskGib = 3.49)))
    }

    @Test fun userOverrideGoesDownFreelyAndUpWithAMemoryWarning() {
        val hardware = LlmHardware(freeRamGib = 8.0, vramGib = null, freeDiskGib = 30.0)
        val down = checkNotNull(catalog.choose("low-ram", hardware))
        assertFalse(down.exceedsHardware)
        val up = checkNotNull(catalog.choose("near-luna", hardware))
        assertTrue(up.exceedsHardware)
        assertNull("weights that cannot fit on disk", catalog.choose("near-luna", hardware.copy(freeDiskGib = 8.0)))
        assertNull(catalog.choose("missing", hardware))
    }

    @Test fun llamaArgumentsMatchTheReferenceServerCommand() {
        val reference = HarnessParity.json.getJSONObject("llama_args")
        fun expected(key: String) = reference.getJSONArray(key).strings().let { args ->
            // The reference also passes the port and GPU layers; those belong to the runtime, not to the tier.
            args.filterIndexed { i, arg -> arg !in setOf("--port", "-ngl") && args.getOrNull(i - 1) !in setOf("--port", "-ngl") }
        }
        assertEquals(expected("0"), LlamaLaunch(16384, "q8_0", true, 0).serverArgs())
        assertEquals(expected("1024"), LlamaLaunch(16384, "q8_0", true, 1024).serverArgs())
        assertEquals(expected("f16"), LlamaLaunch(24576, "f16", true, 0).serverArgs())
        val phone = (PhoneTierPolicy.select(catalog, 7.4, 4.0, 30.0) as TierSelection.Local).launch()
        assertEquals(
            listOf("-c", "16384", "-ctk", "q8_0", "-ctv", "q8_0", "-fa", "on", "--reasoning", "off", "--reasoning-budget", "0"),
            phone.serverArgs(),
        )
        assertEquals(1600, phone.effectiveMaxTokens(1600))
        assertEquals(1600 + 1024, LlamaLaunch(24576, "q8_0", true, 1024).effectiveMaxTokens(1600))
    }

    @Test fun requestBodyCarriesExplicitReasoningControl() {
        val off = LlmRequest(listOf(LlmMessage.user("hi")), maxTokens = 96).toChatCompletionJson("m")
        assertEquals(0, off.getInt("reasoning_budget_tokens"))
        assertFalse(off.getJSONObject("chat_template_kwargs").getBoolean("enable_thinking"))
        assertEquals(0.0, off.getDouble("temperature"), 0.0)
        assertFalse("no repeat_penalty on a normal pass", off.has("repeat_penalty"))
        val on = LlmRequest(listOf(LlmMessage.user("hi")), maxTokens = 96, thinkingBudget = 1024, repeatPenalty = 1.12)
            .toChatCompletionJson("m")
        assertTrue(on.getJSONObject("chat_template_kwargs").getBoolean("enable_thinking"))
        assertEquals(1024, on.getInt("reasoning_budget_tokens"))
        assertEquals(1.12, on.getDouble("repeat_penalty"), 0.0)
        val titled = LlmRequest(
            listOf(LlmMessage.user("hi")),
            160,
            responseFormat = MeetingTitles.TITLE_SCHEMA
        ).toChatCompletionJson("m")
        assertEquals(
            "meeting_titles",
            titled.getJSONObject("response_format").getJSONObject("json_schema").getString("name")
        )
    }

    @Test fun catalogRejectsAnUnknownSchema() {
        val raw = File(
            vendor,
            "contract/local-llm-tiers.json"
        ).readText().replace(LocalLlmTiers.SCHEMA_VERSION, "other")
        assertTrue(runCatching { LocalLlmTiers.parse(raw) }.exceptionOrNull() is IllegalArgumentException)
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance(
        "SHA-256"
    ).digest(bytes).joinToString("") { "%02x".format(it) }

    private companion object {
        /** cassini-ux #121 (`6077812`), the Wave 0 local LLM tier contract. */
        const val PINNED_COMMIT = "60778129f138a148c622dc8569ca57b2a0ff8f00"
    }
}
