package com.kzagent.kagent.agent

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PromptBuilderParallelToolTest {
    @Test
    fun asksForIndependentReadOnlyCallsInOneResponse() {
        val prompt = PromptBuilder(Files.createTempDirectory("kagent-parallel-prompt-test")).build()

        assertContains(prompt, "several independent read-only lookups")
        assertContains(prompt, "multiple tool calls in the same response")
        assertContains(prompt, "run them in parallel")
        assertContains(prompt, "in the order you requested")
        assertContains(prompt, "read_file")
        assertContains(prompt, "search_text")
        assertTrue(prompt.contains("Keep apply_patch, run_command, kill and ask_user ordered"))
        // The tool list in the rule must match what is enabled: no web_search without MiMo.
        assertFalse(prompt.contains("web_search"))
    }

    @Test
    fun listsWebSearchAmongParallelLookupsOnlyWhenEnabled() {
        val disabled = PromptBuilder(
            workspace = Files.createTempDirectory("kagent-parallel-prompt-disabled"),
        ).build()
        val enabled = PromptBuilder(
            workspace = Files.createTempDirectory("kagent-parallel-prompt-enabled"),
            webSearchEnabled = true,
        ).build()

        val ruleStart = "several independent read-only lookups ("
        val disabledRule = disabled.substringAfter(ruleStart).substringBefore(")")
        val enabledRule = enabled.substringAfter(ruleStart).substringBefore(")")
        assertFalse(disabledRule.contains("web_search"))
        assertTrue(enabledRule.contains("web_search"))
        assertTrue(enabledRule.contains("read_file") && enabledRule.contains("fetch_web_page"))
    }
}
