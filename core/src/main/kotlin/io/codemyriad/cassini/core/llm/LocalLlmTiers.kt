package io.codemyriad.cassini.core.llm

import org.json.JSONObject

/**
 * The default model of one tier of the cassini-ux local LLM catalog (`contract/local-llm-tiers.json`,
 * `contract/LOCAL-LLM-TIERS.md`). Swapping weights is a catalog update, never an app logic change.
 */
data class LlmModelSpec(
    val id: String,
    val family: String,
    val quant: String,
    val diskGib: Double,
    val peakRssGib: Double,
    val ctxSize: Int,
    val kvCache: String,
    val flashAttn: Boolean,
    val thinkingBudget: Int,
    val temperature: Double,
    val highRam: HighRamVariant? = null,
)

/** The KV-cache promotion of a tier (Tier 2: `f16` KV and its model id when the backing memory allows it). */
data class HighRamVariant(
    val id: String?,
    val kvCache: String,
    val ramThresholdGib: Double,
    val vramThresholdGib: Double?,
)

/** One catalog tier. [minVramGib] is null when a discrete GPU cannot qualify the tier on its own. */
data class LlmTier(
    val id: String,
    val rank: Int,
    val label: String,
    val minFreeRamGib: Double,
    val minVramGib: Double?,
    val minDiskGib: Double,
    val model: LlmModelSpec,
)

/**
 * What the probe measured. [freeRamGib] is free (available) host memory, null when the platform cannot say;
 * [vramGib] is free discrete GPU memory (always null on phones); [freeDiskGib] is free space where weights go.
 */
data class LlmHardware(
    val freeRamGib: Double?,
    val vramGib: Double?,
    val freeDiskGib: Double,
)

/** The outcome of tier selection: a tier and its runtime knobs, or no local LLM at all. */
sealed interface TierSelection {
    /**
     * [modelId] and [kvCache] already include the high-RAM promotion. [gpuBacked] means a discrete GPU qualified the
     * tier, so KV precision was checked against VRAM. [exceedsHardware] marks a user override above what the probe
     * allows: Settings must show the memory warning for it.
     */
    data class Local(
        val tier: LlmTier,
        val modelId: String,
        val kvCache: String,
        val gpuBacked: Boolean,
        val exceedsHardware: Boolean = false,
    ) : TierSelection {
        val ctxSize: Int get() = tier.model.ctxSize
        val flashAttn: Boolean get() = tier.model.flashAttn
        val thinkingBudget: Int get() = tier.model.thinkingBudget
        val temperature: Double get() = tier.model.temperature

        /** llama.cpp runtime settings for this selection (KV quantization, flash attention, reasoning control). */
        fun launch(): LlamaLaunch = LlamaLaunch(ctxSize, kvCache, flashAttn, thinkingBudget)
    }

    /** No tier fits: keep transcript-only or cloud/BYOK summaries. */
    data class Unavailable(val reason: Reason) : TierSelection

    enum class Reason {
        /** The platform reported neither free RAM nor free VRAM, so no tier is recommended on a guess. */
        UNKNOWN_MEMORY,

        /** Below the Tier 1 RAM or disk floor. */
        TOO_CONSTRAINED,
    }
}

/** The parsed catalog with the contract's selection walk. */
class LocalLlmTiers(val schemaVersion: String, tiers: List<LlmTier>) {
    /** Tiers in descending rank order. */
    val tiers: List<LlmTier> = tiers.sortedByDescending { it.rank }

    fun tier(id: String): LlmTier? = tiers.firstOrNull { it.id == id }

    /**
     * Walks the tiers in descending rank and returns the highest one where `freeDisk >= min_disk_gib` and
     * (`freeRam >= min_free_ram_gib` or `vram >= min_vram_gib`), skipping tiers above [maxRank]. A tier that does not
     * fit is a safe downgrade to the next one; below Tier 1 there is no local LLM.
     */
    fun select(hardware: LlmHardware, maxRank: Int = Int.MAX_VALUE): TierSelection {
        val chosen = tiers.firstOrNull { it.rank <= maxRank && eligible(it, hardware) }
        if (chosen != null) return configure(chosen, hardware, exceedsHardware = false)
        val unknown = hardware.freeRamGib == null && hardware.vramGib == null
        return TierSelection.Unavailable(
            if (unknown) TierSelection.Reason.UNKNOWN_MEMORY else TierSelection.Reason.TOO_CONSTRAINED,
        )
    }

    /**
     * A user's explicit choice in Settings: downward to save memory or battery, or upward with a memory warning
     * ([TierSelection.Local.exceedsHardware]). Null for an unknown tier or when its weights cannot fit on disk.
     */
    fun choose(id: String, hardware: LlmHardware): TierSelection.Local? = tier(id)
        ?.takeIf { hardware.freeDiskGib >= it.minDiskGib }
        ?.let { configure(it, hardware, exceedsHardware = !eligible(it, hardware)) }

    private fun eligible(tier: LlmTier, hardware: LlmHardware): Boolean {
        if (hardware.freeDiskGib < tier.minDiskGib) return false
        val ram = hardware.freeRamGib
        return (ram != null && ram >= tier.minFreeRamGib) || gpuQualifies(tier, hardware)
    }

    private fun gpuQualifies(tier: LlmTier, hardware: LlmHardware): Boolean {
        val vram = hardware.vramGib
        return tier.minVramGib != null && vram != null && vram >= tier.minVramGib
    }

    /** KV precision is checked against the memory that backs inference: free VRAM on a qualifying GPU, else free RAM. */
    private fun configure(tier: LlmTier, hardware: LlmHardware, exceedsHardware: Boolean): TierSelection.Local {
        val gpuBacked = gpuQualifies(tier, hardware)
        val backing = if (gpuBacked) hardware.vramGib else hardware.freeRamGib
        val promotion = tier.model.highRam
        val threshold = promotion?.let { if (gpuBacked) it.vramThresholdGib ?: it.ramThresholdGib else it.ramThresholdGib }
        val promoted = promotion?.takeIf { threshold != null && backing != null && backing >= threshold }
        return TierSelection.Local(
            tier = tier,
            modelId = promoted?.id ?: tier.model.id,
            kvCache = promoted?.kvCache ?: tier.model.kvCache,
            gpuBacked = gpuBacked,
            exceedsHardware = exceedsHardware,
        )
    }

    companion object {
        const val SCHEMA_VERSION = "cassini-local-llm-tiers-v1"

        /** The vendored catalog, copied into the :core resources from `third_party/cassini-ux` at build time. */
        const val RESOURCE_PATH = "/io/codemyriad/cassini/core/llm/local-llm-tiers.json"

        /** Reads the bundled catalog. Blocking I/O: call it off the main thread. */
        fun bundled(): LocalLlmTiers {
            val bytes = LocalLlmTiers::class.java.getResourceAsStream(RESOURCE_PATH)?.use { it.readBytes() }
                ?: error("Missing bundled local LLM catalog $RESOURCE_PATH")
            return parse(bytes.toString(Charsets.UTF_8))
        }

        fun parse(json: String): LocalLlmTiers {
            val root = JSONObject(json)
            val schema = root.getString("schema_version")
            require(schema == SCHEMA_VERSION) { "Unsupported local LLM catalog $schema" }
            val array = root.getJSONArray("tiers")
            val tiers = List(array.length()) { parseTier(array.getJSONObject(it)) }
            require(tiers.isNotEmpty()) { "Empty local LLM catalog" }
            require(tiers.map { it.id }.toSet().size == tiers.size) { "Duplicate tier id" }
            return LocalLlmTiers(schema, tiers)
        }

        private fun parseTier(json: JSONObject) = LlmTier(
            id = json.getString("id"),
            rank = json.getInt("rank"),
            label = json.getString("label"),
            minFreeRamGib = json.getDouble("min_free_ram_gib"),
            minVramGib = json.optDoubleOrNull("min_vram_gib"),
            minDiskGib = json.getDouble("min_disk_gib"),
            model = parseModel(json.getJSONObject("default_model")),
        )

        private fun parseModel(json: JSONObject): LlmModelSpec {
            val highKv = json.optStringOrNull("kv_cache_high_ram")
            val highRam = json.optDoubleOrNull("high_ram_threshold_gib")
            return LlmModelSpec(
                id = json.getString("id"),
                family = json.getString("family"),
                quant = json.getString("quant"),
                diskGib = json.getDouble("disk_gib"),
                peakRssGib = json.getDouble("peak_rss_gib"),
                ctxSize = json.getInt("ctx_size"),
                kvCache = json.getString("kv_cache"),
                flashAttn = json.optBoolean("flash_attn", true),
                thinkingBudget = json.optInt("thinking_budget", 0),
                temperature = json.optDouble("temperature", 0.0),
                highRam = if (highKv != null && highRam != null) {
                    HighRamVariant(
                        json.optStringOrNull("id_high_ram"),
                        highKv,
                        highRam,
                        json.optDoubleOrNull("high_vram_threshold_gib")
                    )
                } else {
                    null
                },
            )
        }

        private fun JSONObject.present(key: String): Boolean = has(key) && !isNull(key)

        private fun JSONObject.optDoubleOrNull(key: String): Double? = takeIf { it.present(key) }?.getDouble(key)

        private fun JSONObject.optStringOrNull(key: String): String? = takeIf { it.present(key) }?.getString(key)
    }
}

/**
 * Android policy (D-1461): phones default to Tier 1 (`low-ram`); Tier 2 (`balanced`) is allowed only on devices with
 * at least 12 GB of RAM; Tier 3 (`near-luna`) is a desktop tier and never auto-selected on a phone. Within that cap the
 * contract's free-RAM and free-disk walk decides, so a phone that is short of either downgrades or gets no local LLM.
 */
object PhoneTierPolicy {
    const val LOW_RAM = "low-ram"
    const val BALANCED = "balanced"

    /**
     * `ActivityManager.MemoryInfo.totalMem` excludes memory the kernel and firmware reserve, so a phone sold with
     * 12 GB reports about 11.0 to 11.6 GiB. 11 GiB keeps every 12 GB phone and excludes every 8 GB one.
     */
    const val BALANCED_MIN_TOTAL_RAM_GIB = 11.0

    fun maxRank(catalog: LocalLlmTiers, totalRamGib: Double): Int {
        val cap = if (totalRamGib >= BALANCED_MIN_TOTAL_RAM_GIB) BALANCED else LOW_RAM
        return catalog.tier(cap)?.rank ?: catalog.tiers.minOf { it.rank }
    }

    /**
     * [totalRamGib] and [availRamGib] are `MemoryInfo.totalMem` and `availMem` (null when the platform refused to say),
     * [freeDiskGib] the `StatFs` free space of the model directory.
     */
    fun select(catalog: LocalLlmTiers, totalRamGib: Double, availRamGib: Double?, freeDiskGib: Double): TierSelection =
        catalog.select(LlmHardware(availRamGib, null, freeDiskGib), maxRank(catalog, totalRamGib))
}
