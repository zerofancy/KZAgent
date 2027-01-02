package com.kzagent.kagent.config

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ParallelToolCallsConfigTest {
    private fun provider() = ProviderConfig(
        "deepseek",
        "DeepSeek",
        ProviderKind.DEEPSEEK,
        "sk-test-local",
        "https://api.deepseek.com",
    )

    @Test
    fun maxParallelToolCallsDefaultsToTen() {
        val config = AppConfig(providers = listOf(provider()))

        assertEquals(10, config.maxParallelToolCalls)
        assertEquals(com.kzagent.kagent.tools.DEFAULT_MAX_PARALLEL_TOOL_CALLS, config.maxParallelToolCalls)
    }

    @Test
    fun jsonRoundTripKeepsCustomParallelToolCallLimit() {
        val dir = Files.createTempDirectory("kagent-parallel-config")
        val file = dir.resolve("config.json")
        val original = AppConfig(
            providers = listOf(provider()),
            maxParallelToolCalls = 3,
        )

        ConfigWriter.save(file, original)
        val loaded = AppConfigLoader.load(file, emptyMap())

        assertEquals(3, loaded.maxParallelToolCalls)
    }

    @Test
    fun nonPositiveParallelToolCallLimitIsRejected() {
        assertFailsWith<IllegalArgumentException> {
            AppConfig(providers = listOf(provider()), maxParallelToolCalls = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            AppConfig(providers = listOf(provider()), maxParallelToolCalls = -1)
        }
    }
}
