package com.nomad.android.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nomad.android.data.Result
import com.nomad.android.data.ai.AIEngineManager
import com.nomad.android.data.ai.AIEngineStatus
import com.nomad.android.data.ai.LlamaCppEngine
import com.nomad.android.data.content.ContentPackManager
import com.nomad.android.data.content.PackStatus
import com.nomad.android.data.repository.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class ContentPackInfo(
    val id: String,
    val name: String,
    val type: String,
    val size: String,
    val isDownloaded: Boolean,
    val downloadProgress: Float = 0f,
    val isDownloading: Boolean = false,
    val isComingSoon: Boolean = false
)

data class DownloadedModel(
    val variant: LlamaCppEngine.ModelVariant,
    val isActive: Boolean
)

data class SettingsData(
    val aiStatus: AIEngineStatus? = null,
    val contentPacks: List<ContentPackInfo> = emptyList(),
    val storageMetrics: SettingsRepository.StorageMetrics? = null,
    val downloadedModels: List<DownloadedModel> = emptyList()
)

data class SettingsUiState(
    val data: SettingsData = SettingsData(),
    val isLoading: Boolean = false,
    val error: String? = null
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val aiEngineStatus: AIEngineStatus,
    private val contentPackManager: ContentPackManager,
    private val aiEngineManager: AIEngineManager
) : ViewModel() {

    private val _uiState = MutableStateFlow(SettingsUiState(isLoading = true))
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    init {
        loadSettings()
        observeActiveDownloads()
        observeActiveVariant()
        observeEngineStatus()
    }

    private suspend fun buildAiStatus(): AIEngineStatus = withContext(Dispatchers.IO) {
        val current = aiEngineManager.engineStatus.value
        current.copy(
            isReady = try {
                aiEngineManager.isAvailable()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                current.isReady
            },
            modelName = aiEngineManager.getModelName(),
        )
    }

    private suspend fun loadDownloadedModels(): List<DownloadedModel> = withContext(Dispatchers.IO) {
        val activeVariant = aiEngineManager.activeVariant.value
        aiEngineManager.getDownloadedVariants().map { variant ->
            DownloadedModel(variant = variant, isActive = variant == activeVariant)
        }
    }

    private fun observeEngineStatus() {
        viewModelScope.launch {
            aiEngineManager.engineStatus.collect { status ->
                _uiState.update { state ->
                    state.copy(data = state.data.copy(aiStatus = status))
                }
            }
        }
    }

    private fun loadSettings() {
        _uiState.update { it.copy(isLoading = true, error = null) }

        viewModelScope.launch {
            val storageMetrics = withContext(Dispatchers.IO) { settingsRepository.getStorageMetrics() }
            val packs = contentPackManager.getAvailablePacks().first()
            val active = contentPackManager.activeDownloads.value

            val contentPacks = packs.map { pack ->
                val isActive = active.containsKey(pack.id)
                val isComingSoon = pack.status.name == "COMING_SOON" ||
                    (pack.status != PackStatus.DOWNLOADED && pack.downloadUrl == null)
                ContentPackInfo(
                    id = pack.id,
                    name = pack.name,
                    type = pack.type,
                    size = contentPackManager.formatSize(pack.sizeBytes),
                    isDownloaded = pack.status == PackStatus.DOWNLOADED && !isActive,
                    isDownloading = isActive,
                    downloadProgress = active[pack.id] ?: 0f,
                    isComingSoon = isComingSoon,
                )
            }

            val downloadedModels = loadDownloadedModels()
            val liveAiStatus = buildAiStatus()

            _uiState.update {
                it.copy(
                    isLoading = false,
                    data = SettingsData(
                        aiStatus = liveAiStatus,
                        storageMetrics = storageMetrics,
                        contentPacks = contentPacks,
                        downloadedModels = downloadedModels
                    )
                )
            }
        }
    }

    private fun observeActiveVariant() {
        viewModelScope.launch {
            aiEngineManager.activeVariant.collect { activeVariant ->
                val downloadedModels = withContext(Dispatchers.IO) {
                    aiEngineManager.getDownloadedVariants().map { variant ->
                        DownloadedModel(variant = variant, isActive = variant == activeVariant)
                    }
                }
                val liveAiStatus = buildAiStatus()
                _uiState.update { state ->
                    state.copy(data = state.data.copy(
                        downloadedModels = downloadedModels,
                        aiStatus = liveAiStatus,
                    ))
                }
            }
        }
    }

    private fun observeActiveDownloads() {
        viewModelScope.launch {
            contentPackManager.activeDownloads.collect { active ->
                val currentPacks = _uiState.value.data.contentPacks
                val finishedIds = currentPacks
                    .filter { it.isDownloading && !active.containsKey(it.id) }
                    .map { it.id }

                val finishedStatuses = if (finishedIds.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        finishedIds.associateWith { id -> contentPackManager.isPackDownloaded(id) }
                    }
                } else {
                    emptyMap()
                }

                val refreshedModels = if (finishedIds.isNotEmpty()) loadDownloadedModels() else null
                val refreshedAiStatus = if (finishedIds.isNotEmpty()) buildAiStatus() else null

                _uiState.update { state ->
                    state.copy(data = state.data.copy(
                        contentPacks = state.data.contentPacks.map { pack ->
                            if (active.containsKey(pack.id)) {
                                pack.copy(
                                    isDownloading = true,
                                    downloadProgress = active[pack.id] ?: 0f
                                )
                            } else if (pack.isDownloading && !active.containsKey(pack.id)) {
                                val isNowDownloaded = finishedStatuses[pack.id] ?: false
                                pack.copy(
                                    isDownloading = false,
                                    isDownloaded = isNowDownloaded,
                                    downloadProgress = if (isNowDownloaded) 1f else 0f
                                )
                            } else {
                                pack
                            }
                        },
                        downloadedModels = refreshedModels ?: state.data.downloadedModels,
                        aiStatus = refreshedAiStatus ?: state.data.aiStatus,
                    ))
                }
            }
        }
    }

    fun downloadPack(packId: String) {
        val pack = _uiState.value.data.contentPacks.find { it.id == packId } ?: return
        if (pack.isDownloaded || pack.isDownloading || pack.isComingSoon) return

        _uiState.update { it.copy(error = null) }

        _uiState.update {
            it.copy(data = it.data.copy(
                contentPacks = it.data.contentPacks.map { p ->
                    if (p.id == packId) p.copy(isDownloading = true, downloadProgress = 0f) else p
                }
            ))
        }

        viewModelScope.launch {
            try {
                contentPackManager.downloadPack(packId).collect { progress ->
                    _uiState.update {
                        it.copy(data = it.data.copy(
                            contentPacks = it.data.contentPacks.map { p ->
                                if (p.id == packId) p.copy(downloadProgress = progress) else p
                            }
                        ))
                    }
                }
                val storageMetrics = withContext(Dispatchers.IO) { settingsRepository.getStorageMetrics() }
                val downloadedModels = loadDownloadedModels()
                val liveAiStatus = buildAiStatus()
                // Mark as downloaded without full reload (avoids loading flash)
                _uiState.update {
                    it.copy(data = it.data.copy(
                        contentPacks = it.data.contentPacks.map { p ->
                            if (p.id == packId) p.copy(
                                isDownloading = false,
                                isDownloaded = true,
                                downloadProgress = 1f
                            ) else p
                        },
                        storageMetrics = storageMetrics,
                        downloadedModels = downloadedModels,
                        aiStatus = liveAiStatus,
                    ))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        error = "Download failed: ${e.message}",
                        data = it.data.copy(
                            contentPacks = it.data.contentPacks.map { p ->
                                if (p.id == packId) p.copy(isDownloading = false, downloadProgress = 0f) else p
                            }
                        )
                    )
                }
            }
        }
    }

    fun switchModel(variant: LlamaCppEngine.ModelVariant) {
        viewModelScope.launch {
            aiEngineManager.switchModel(variant)
        }
    }

    fun deletePack(packId: String) {
        viewModelScope.launch {
            contentPackManager.deletePack(packId)
            loadSettings()
        }
    }
}

