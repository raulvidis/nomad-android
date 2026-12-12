package com.nomad.android.ui.onboarding

import android.app.ActivityManager
import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nomad.android.data.ai.AIEngine
import com.nomad.android.data.ai.LlamaCppEngine
import com.nomad.android.data.content.ContentPackManager
import com.nomad.android.data.repository.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class HardwareInfo(
    val totalRamMB: Long,
    val hasAICore: Boolean,
    val hasNPU: Boolean,
    val hasGPU: Boolean,
    val availableStorageMB: Long
)

data class OnboardingData(
    val currentStep: Int = 0,
    val totalSteps: Int = 5,
    val hardwareInfo: HardwareInfo? = null,
    val selectedModel: String = "",
    val downloadProgress: Float = 0f,
    val isDownloadingModel: Boolean = false,
    val isModelDownloaded: Boolean = false,
    val downloadError: String? = null,
    val isComplete: Boolean = false
)

data class OnboardingUiState(
    val data: OnboardingData = OnboardingData(),
    val isLoading: Boolean = false,
    val error: String? = null
)

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsRepository: SettingsRepository,
    private val aiEngine: AIEngine,
    private val contentPackManager: ContentPackManager
) : ViewModel() {

    private val _uiState = MutableStateFlow(OnboardingUiState(isLoading = true))
    val uiState: StateFlow<OnboardingUiState> = _uiState.asStateFlow()

    val isOnboardingComplete: Flow<Boolean> = settingsRepository.isOnboardingComplete

    private val _isAiReady = MutableStateFlow(false)
    /** True when a usable on-device model is present (drives the status bar). */
    val isAiReady: StateFlow<Boolean> = _isAiReady.asStateFlow()

    init {
        scanHardware()
        refreshAiStatus()
    }

    fun refreshAiStatus() {
        viewModelScope.launch {
            _isAiReady.value = withContext(Dispatchers.IO) {
                try { aiEngine.isAvailable() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { false }
            }
        }
    }

    private fun scanHardware() {
        viewModelScope.launch {
            val (hardwareInfo, recommendedModel) = withContext(Dispatchers.IO) {
                val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val memoryInfo = ActivityManager.MemoryInfo()
                activityManager.getMemoryInfo(memoryInfo)
                val totalRamMB = memoryInfo.totalMem / (1024 * 1024)
                val availableStorageMB = android.os.StatFs(context.filesDir.path).availableBytes / (1024 * 1024)
                val info = HardwareInfo(
                    totalRamMB = totalRamMB,
                    hasAICore = false,
                    hasNPU = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q,
                    hasGPU = true,
                    availableStorageMB = availableStorageMB
                )
                info to LlamaCppEngine.recommendedVariant(totalRamMB)
            }

            _uiState.update {
                it.copy(
                    isLoading = false,
                    data = OnboardingData(
                        currentStep = 0,
                        hardwareInfo = hardwareInfo,
                        selectedModel = recommendedModel.displayName
                    )
                )
            }
        }
    }

    fun nextStep() {
        _uiState.update { state ->
            val current = state.data
            if (current.currentStep < current.totalSteps - 1) {
                state.copy(data = current.copy(currentStep = current.currentStep + 1))
            } else {
                state
            }
        }
    }

    fun selectModel(modelName: String) {
        _uiState.update {
            it.copy(data = it.data.copy(selectedModel = modelName))
        }
    }

    fun downloadSelectedModel() {
        val modelName = _uiState.value.data.selectedModel
        val variant = LlamaCppEngine.ModelVariant.entries.find { it.displayName == modelName } ?: return
        val packId = when (variant) {
            LlamaCppEngine.ModelVariant.MINICPM5_1B -> "ai_minicpm5"
            LlamaCppEngine.ModelVariant.QWEN3_5_0_8B -> "ai_qwen3_5"
            LlamaCppEngine.ModelVariant.GEMMA4_E2B -> "ai_gemma4_e2b"
            LlamaCppEngine.ModelVariant.LFM2_5_230M -> "ai_lfm2_5"
        }
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    data = it.data.copy(
                        isDownloadingModel = true,
                        isModelDownloaded = false,
                        downloadProgress = 0f,
                        downloadError = null,
                    )
                )
            }
            try {
                contentPackManager.downloadPack(packId).collect { progress ->
                    _uiState.update {
                        it.copy(data = it.data.copy(downloadProgress = progress))
                    }
                }
                _uiState.update {
                    it.copy(
                        data = it.data.copy(
                            isDownloadingModel = false,
                            isModelDownloaded = true,
                            downloadProgress = 1f,
                        )
                    )
                }
                refreshAiStatus()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("OnboardingViewModel", "Model download failed", e)
                _uiState.update {
                    it.copy(
                        data = it.data.copy(
                            isDownloadingModel = false,
                            downloadError = e.message ?: "Download failed",
                        )
                    )
                }
            }
        }
    }

    fun completeOnboarding() {
        _uiState.update {
            it.copy(data = it.data.copy(isComplete = true))
        }
        viewModelScope.launch {
            settingsRepository.completeOnboarding()
        }
    }
}
