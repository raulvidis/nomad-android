package com.nomad.android.ui.settings

import com.nomad.android.data.ai.AIEngineManager
import com.nomad.android.data.ai.AIEngineStatus
import com.nomad.android.data.ai.AIEngineType
import com.nomad.android.data.ai.LlamaCppEngine
import com.nomad.android.data.content.ContentPack
import com.nomad.android.data.content.ContentPackManager
import com.nomad.android.data.content.PackStatus
import com.nomad.android.data.repository.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun loadSettings_marksUnimplementedPacksComingSoon_andBlocksDownload() = runTest(dispatcher) {
        val settingsRepo = mock<SettingsRepository>()
        whenever(settingsRepo.getStorageMetrics()).thenReturn(
            SettingsRepository.StorageMetrics(totalBytes = 1000L, usedBytes = 200L, availableBytes = 800L, usedPercent = 20)
        )
        val initialStatus = AIEngineStatus(
            engineType = AIEngineType.LLAMACPP_MINICPM5,
            isReady = false,
            modelName = "MiniCPM5 1B",
            ramRequired = "4096MB total",
            modelSize = "656 MB",
        )
        val packManager = mock<ContentPackManager>()
        whenever(packManager.activeDownloads).thenReturn(MutableStateFlow(emptyMap()))
        whenever(packManager.formatSize(any())).thenReturn("1 GB")
        whenever(packManager.getAvailablePacks()).thenReturn(
            flowOf(
                listOf(
                    ContentPack("essentials", "Essentials Pack", "survival", 500L, "", PackStatus.DOWNLOADED, null),
                    ContentPack("ai_minicpm5", "MiniCPM5 1B", "ai_model", 656L, "", PackStatus.AVAILABLE, "https://example.com/model.gguf"),
                    ContentPack("wiki_mini", "Wikipedia Mini", "wikipedia", 2000L, "", PackStatus.AVAILABLE, null),
                )
            )
        )
        val aiManager = mock<AIEngineManager>()
        whenever(aiManager.activeVariant).thenReturn(MutableStateFlow(LlamaCppEngine.ModelVariant.MINICPM5_1B))
        whenever(aiManager.engineStatus).thenReturn(MutableStateFlow(initialStatus))
        whenever(aiManager.getDownloadedVariants()).thenReturn(emptyList())
        whenever(aiManager.isAvailable()).thenReturn(false)
        whenever(aiManager.getModelName()).thenReturn("MiniCPM5 1B")

        val vm = SettingsViewModel(settingsRepo, initialStatus, packManager, aiManager)
        // Wait for IO work + Main dispatch
        var attempts = 0
        while (vm.uiState.value.isLoading && attempts < 50) {
            Thread.sleep(10)
            advanceUntilIdle()
            attempts++
        }

        val packs = vm.uiState.value.data.contentPacks
        assertEquals(3, packs.size)
        val essentials = packs.first { it.id == "essentials" }
        val ai = packs.first { it.id == "ai_minicpm5" }
        val wiki = packs.first { it.id == "wiki_mini" }

        assertTrue(essentials.isDownloaded)
        assertFalse(essentials.isComingSoon)
        assertFalse(ai.isComingSoon)
        assertTrue(wiki.isComingSoon)

        // Attempting to download a coming-soon pack must be a no-op
        vm.downloadPack("wiki_mini")
        advanceUntilIdle()
        verify(packManager, never()).downloadPack("wiki_mini")
    }
}
