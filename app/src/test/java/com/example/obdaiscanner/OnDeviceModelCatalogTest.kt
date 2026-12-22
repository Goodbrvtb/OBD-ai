package com.example.obdaiscanner

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class OnDeviceModelCatalogTest {

    private val pocketMechanic: OnDeviceModelSpec =
        OnDeviceModelCatalog.byId("pocket_mechanic_e2b_gguf")

    @Test
    fun pocketMechanic_hasGithubPartsAndHfFallback() {
        assertThat(pocketMechanic.hasGithubSource()).isTrue()
        assertThat(pocketMechanic.githubRepo).isEqualTo(OnDeviceModelCatalog.GITHUB_MODELS_REPO)
        assertThat(pocketMechanic.githubAssets).hasSize(2)
        assertThat(pocketMechanic.githubUrls().first()).isEqualTo(
            "https://github.com/Goodbrvtb/OBD-ai/releases/download/models/pocket-mechanic-q4_k_m.gguf.part1"
        )

        val sources = pocketMechanic.downloadSources()
        assertThat(sources.first()).hasSize(2)
        assertThat(sources.drop(1).flatten()).containsAtLeast(
            "https://huggingface.co/MindFreakGamer/gemma-4-E2B-pocket-mechanic-GGUF/resolve/main/pocket-mechanic-q4_k_m.gguf",
            "https://hf-mirror.com/MindFreakGamer/gemma-4-E2B-pocket-mechanic-GGUF/resolve/main/pocket-mechanic-q4_k_m.gguf"
        )
    }

    @Test
    fun pocketMechanic_partsCoverFileAndFitGithubLimit() {
        val parts = (0 until pocketMechanic.githubAssets.size).map { pocketMechanic.githubPartRange(it) }
        assertThat(parts.first().first).isEqualTo(0L)
        assertThat(parts.last().last).isEqualTo(pocketMechanic.sizeBytes - 1)
        for (i in 1 until parts.size) {
            assertThat(parts[i].first).isEqualTo(parts[i - 1].last + 1)
        }
        for (range in parts) {
            assertThat(range.last - range.first + 1).isAtMost(2L * 1024 * 1024 * 1024)
        }
    }

    @Test
    fun hfOnlyModel_hasNoGithubSource() {
        val spec = OnDeviceModelCatalog.byId("qwen25_15b_q4km_gguf")
        assertThat(spec.hasGithubSource()).isFalse()
        assertThat(spec.downloadSources()).hasSize(2)
        assertThat(spec.downloadUrls()).hasSize(2)
    }
}
