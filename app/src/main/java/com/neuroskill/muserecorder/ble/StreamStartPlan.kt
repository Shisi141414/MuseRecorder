package com.neuroskill.muserecorder.ble

/**
 * 一次发给头环的控制指令步骤。
 *
 * @param cmd 指令文本（如 "v6"、"dc001"、"L1"）
 * @param delayMs 发完后等待的毫秒数
 * @param openData 是否在发送这一步之前开启数据接收（重置时间戳并置 dataOn = true）
 * @param onlyIfNoData 仅在当前策略尚未收到任何数据包时才发送（避免首条已生效后重复发指令触发错误码）
 */
data class CmdStep(
    val cmd: String,
    val delayMs: Long,
    val openData: Boolean = false,
    val onlyIfNoData: Boolean = false,
)

/**
 * 一种开流启动方式。
 *
 * 不同固件/批次的 Muse 头环对启动顺序和预置的要求可能不同：
 * 默认先走标准方式；如果几秒内收不到稳定数据，在同一次连接里自动依次尝试备选方式，
 * 哪种生效就记住哪种，下次重连直接优先用它。
 *
 * 所有方式均来自已验证的开源实现（BrainFlow、OpenMuse、muse-lsl、amused-py、BlueMuse、XvMuse），
 * 不对 Athena 发送仅用于旧协议的 `k`。
 */
data class StartStrategy(
    val id: String,
    val preset: String,
    val steps: List<CmdStep>,
    val resumeSteps: List<CmdStep>,
)

object StreamStartPlan {

    const val ID_STANDARD = "standard"
    const val ID_PRIME_PRESET = "prime_preset"
    const val ID_PRIME_ALT = "prime_alt"
    const val ID_BASIC_P21 = "basic_p21"
    const val ID_LEGACY_V2_P50 = "legacy_v2_p50"
    const val ID_LEGACY_P61 = "legacy_p61"
    const val ID_LEGACY_P21_DIRECT = "legacy_p21_direct"
    const val ID_LEGACY_DC001 = "legacy_dc001"

    /** 连接后、开流前的一次性握手（查询固件/硬件/电量；不影响数据流开关） */
    fun handshake(proto: Protocol, lightOff: Boolean): List<CmdStep> = when (proto) {
        Protocol.ATHENA -> buildList {
            if (lightOff) add(CmdStep("L0", 150L))
            add(CmdStep("v6", 200L))
            add(CmdStep("s", 200L))
        }
        Protocol.LEGACY -> buildList {
            if (lightOff) add(CmdStep("L0", 150L))
            add(CmdStep("v1", 200L))
            add(CmdStep("s", 200L))
        }
    }

    /** 生成当前协议和配置下的全部启动方式（默认顺序：标准方式在前，备选方式在后） */
    fun strategies(proto: Protocol, preset: String, lowLatency: Boolean): List<StartStrategy> = when (proto) {
        Protocol.ATHENA -> athenaStrategies(preset, lowLatency)
        Protocol.LEGACY -> legacyStrategies(preset)
    }

    /**
     * 旧协议 Muse S 的 2.x 及以上固件（如 MS-02 fw 2.3.8 / hw W1.8）虽然暴露每通道特征，
     * 但忽略旧的 `d` 指令、需要 `dc001` 开流。握手已拿到固件号时直接优先用 `dc001`，避免先等几轮超时。
     */
    fun shouldPreferLegacyDc001(isLegacyMuseS: Boolean, firmware: String?): Boolean {
        if (!isLegacyMuseS || firmware.isNullOrBlank()) return false
        val major = firmware.trim().substringBefore('.').toIntOrNull() ?: return false
        return major >= 2
    }

    /** 若该头环之前已经试出过有效方式，把它排到第一位，其余保持原顺序作为后备 */
    fun ordered(strategies: List<StartStrategy>, preferredId: String?): List<StartStrategy> {
        if (preferredId == null) return strategies
        val idx = strategies.indexOfFirst { it.id == preferredId }
        if (idx <= 0) return strategies
        return buildList(strategies.size) {
            add(strategies[idx])
            for (i in strategies.indices) if (i != idx) add(strategies[i])
        }
    }

    private fun athenaStrategies(preset: String, lowLatency: Boolean): List<StartStrategy> {
        // 1) 标准方式（BrainFlow / OpenMuse / muse-lsl）：补齐预置后的 s 查询，与已验证设备一致
        val standardSteps = buildList {
            add(CmdStep("h", 200L))
            add(CmdStep(preset, 200L))
            add(CmdStep("s", 200L))
            add(CmdStep("dc001", 60L))
            add(CmdStep("dc001", 100L))
            if (lowLatency) add(CmdStep("L1", 200L))
            add(CmdStep("s", 250L, openData = true))
        }
        val standardResume = buildList {
            add(CmdStep("dc001", 60L))
            add(CmdStep("dc001", 100L))
            if (lowLatency) add(CmdStep("L1", 100L))
            add(CmdStep("s", 0L))
        }

        // 2) 两段启动（amused-py 在 Muse S Athena MS-03 上实测方式）：
        //    先用 p21 预热一次 dc001+L1，再停流切到目标预置并 dc001+L1，末尾不发 s
        val primeSteps = buildPrimeAthenaSteps(preset)
        val primeResume = listOf(
            CmdStep("dc001", 80L),
            CmdStep("L1", 0L),
        )

        // 3) 备选全传感器预置（若当前固件不认 p1041，改试 OpenMuse/amused-py 常用的 p1035 / p1034）
        val altPreset = if (preset.equals("p1035", ignoreCase = true)) "p1034" else "p1035"
        val altSteps = buildPrimeAthenaSteps(altPreset)

        // 4) 基础模式（仅 p21，不发 L1，末尾不发 s）：排除光学预置或 L1 引起的兼容问题
        val basicSteps = listOf(
            CmdStep("h", 150L),
            CmdStep("p21", 150L),
            CmdStep("s", 150L),
            CmdStep("dc001", 60L, openData = true),
            CmdStep("dc001", 250L),
        )
        val basicResume = listOf(
            CmdStep("dc001", 60L),
            CmdStep("dc001", 0L),
        )

        return listOf(
            StartStrategy(ID_STANDARD, preset, standardSteps, standardResume),
            StartStrategy(ID_PRIME_PRESET, preset, primeSteps, primeResume),
            StartStrategy(ID_PRIME_ALT, altPreset, altSteps, primeResume),
            StartStrategy(ID_BASIC_P21, "p21", basicSteps, basicResume),
        )
    }

    private fun buildPrimeAthenaSteps(targetPreset: String): List<CmdStep> = listOf(
        CmdStep("h", 150L),
        CmdStep("p21", 150L),
        CmdStep("s", 150L),
        CmdStep("dc001", 60L),
        CmdStep("L1", 100L),
        CmdStep("h", 150L),
        CmdStep(targetPreset, 150L),
        CmdStep("s", 150L),
        CmdStep("dc001", 60L, openData = true),
        CmdStep("L1", 250L),
    )

    private fun legacyStrategies(preset: String): List<StartStrategy> {
        val resumeD = listOf(CmdStep("d", 0L))
        val resumeDc = listOf(CmdStep("dc001", 60L), CmdStep("L1", 0L))

        // 1) 标准旧协议（muse-js / muse-rs）：握手 v1/s 已先完成，这里干净地 h → preset → s → d
        val standardSteps = listOf(
            CmdStep("h", 150L),
            CmdStep(preset, 250L),
            CmdStep("s", 200L),
            CmdStep("d", 250L, openData = true),
        )

        // 2) XvMuse / BlueMuse 风格：v2 握手 + 备选 PPG 预置（p50 或 p51）+ d + k 保活
        val altPpgPreset = if (preset.equals("p50", ignoreCase = true)) "p51" else "p50"
        val v2P50Steps = listOf(
            CmdStep("h", 150L),
            CmdStep("v2", 200L),
            CmdStep(altPpgPreset, 250L),
            CmdStep("s", 200L),
            CmdStep("d", 150L, openData = true),
            CmdStep("k", 200L),
        )

        // 3) BrainFlow Muse S 专用预置 p61
        val p61Preset = if (preset.equals("p61", ignoreCase = true)) "p60" else "p61"
        val p61Steps = listOf(
            CmdStep("h", 150L),
            CmdStep(p61Preset, 250L),
            CmdStep("s", 200L),
            CmdStep("d", 250L, openData = true),
        )

        // 4) 最简基础模式（不发 h，仅 p21 + d + k）
        val p21DirectSteps = listOf(
            CmdStep("p21", 250L),
            CmdStep("d", 150L, openData = true),
            CmdStep("k", 200L),
        )

        // 5) 较新旧协议 Muse S 固件（如 MS-02 fw 2.3.8）走每通道特征但需 dc001 启动：
        //    先发一次 dc001 等 350ms，已出数就不再补发（避免第二条 dc001 返回 rc=1）；
        //    未出数再依次补 L1、第二次 dc001 + L1，兼顾「单次 dc001」「dc001+L1」「双次 dc001」三种固件
        val dc001Steps = listOf(
            CmdStep("h", 150L),
            CmdStep(preset, 200L),
            CmdStep("s", 200L),
            CmdStep("dc001", 350L, openData = true),
            CmdStep("L1", 350L, onlyIfNoData = true),
            CmdStep("dc001", 100L, onlyIfNoData = true),
            CmdStep("L1", 250L, onlyIfNoData = true),
        )

        return listOf(
            StartStrategy(ID_STANDARD, preset, standardSteps, resumeD),
            StartStrategy(ID_LEGACY_V2_P50, altPpgPreset, v2P50Steps, resumeD),
            StartStrategy(ID_LEGACY_P61, p61Preset, p61Steps, resumeD),
            StartStrategy(ID_LEGACY_P21_DIRECT, "p21", p21DirectSteps, resumeD),
            StartStrategy(ID_LEGACY_DC001, preset, dc001Steps, resumeDc),
        )
    }
}
