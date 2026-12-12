package com.nomad.android.ui.onboarding

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nomad.android.R
import com.nomad.android.ui.components.TerminalButton
import com.nomad.android.ui.components.TerminalProgressBar
import com.nomad.android.ui.theme.TertiaryAmber
import com.nomad.android.ui.theme.BackgroundDark
import com.nomad.android.ui.theme.PhosphorGreen
import com.nomad.android.ui.theme.PhosphorGreenDim
import com.nomad.android.ui.theme.SurfaceContainerLow
import kotlinx.coroutines.delay

private val SpaceGroteskBold = androidx.compose.ui.text.font.FontFamily(
    androidx.compose.ui.text.font.Font(R.font.space_grotesk_bold, FontWeight.Bold),
)
private val SpaceGroteskSemiBold = androidx.compose.ui.text.font.FontFamily(
    androidx.compose.ui.text.font.Font(R.font.space_grotesk_semi_bold, FontWeight.Medium),
)
private val SpaceGroteskRegular = androidx.compose.ui.text.font.FontFamily(
    androidx.compose.ui.text.font.Font(R.font.space_grotesk_regular, FontWeight.Normal),
)

@Composable
fun OnboardingScreen(
    viewModel: OnboardingViewModel = hiltViewModel(),
    onComplete: () -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val isComplete by viewModel.isOnboardingComplete.collectAsStateWithLifecycle(initialValue = false)

    LaunchedEffect(isComplete) {
        if (isComplete) onComplete()
    }
    if (isComplete) return

    val currentStep = uiState.data.currentStep

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BackgroundDark),
        contentAlignment = Alignment.Center,
    ) {
        when (currentStep) {
            0 -> BootSequenceStep { viewModel.nextStep() }
            1 -> DeviceScanStep(
                hardwareInfo = uiState.data.hardwareInfo,
                onAdvance = { viewModel.nextStep() },
            )
            2 -> ModelSelectionStep(
                selectedModel = uiState.data.selectedModel,
                onSelectModel = { viewModel.selectModel(it) },
                onDownloadModel = { viewModel.downloadSelectedModel() },
            ) { viewModel.nextStep() }
            3 -> DownloadPackStep(
                selectedModel = uiState.data.selectedModel,
                downloadProgress = uiState.data.downloadProgress,
                isDownloading = uiState.data.isDownloadingModel,
                isDownloaded = uiState.data.isModelDownloaded,
                downloadError = uiState.data.downloadError,
                onAdvance = { viewModel.nextStep() },
            )
            else -> WelcomeStep { viewModel.completeOnboarding() }
        }
    }
}

@Composable
private fun BootSequenceStep(onAdvance: () -> Unit) {
    val lines = listOf(
        "NOMAD SURVIVAL SYSTEM",
        "Initializing core modules...",
        "Firmware v1.0.0 loaded",
        "System check: pass",
        "Power on: [OK]",
    )

    var visibleLines by remember { mutableIntStateOf(0) }
    var currentText by remember { mutableStateOf("") }
    var charIndex by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        for (lineIndex in lines.indices) {
            visibleLines = lineIndex + 1
            currentText = ""
            charIndex = 0
            while (charIndex < lines[lineIndex].length) {
                currentText = lines[lineIndex].substring(0, charIndex + 1)
                charIndex++
                delay(25)
            }
            currentText = lines[lineIndex]
            delay(300)
        }
        delay(1500)
        onAdvance()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        for (i in 0 until visibleLines) {
            val isLastLine = i == visibleLines - 1
            Text(
                text = if (isLastLine) currentText else lines[i],
                color = PhosphorGreen,
                fontFamily = SpaceGroteskRegular,
                fontSize = 14.sp,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }
        if (visibleLines > 0 && currentText.length < (lines.getOrNull(visibleLines - 1)?.length ?: 0)) {
            Text(
                text = "_",
                color = PhosphorGreen,
                fontFamily = SpaceGroteskRegular,
                fontSize = 14.sp,
            )
        }
    }
}

@Composable
private fun DeviceScanStep(
    hardwareInfo: HardwareInfo?,
    onAdvance: () -> Unit,
) {
    val ramMB = hardwareInfo?.totalRamMB ?: 0
    val storageMB = hardwareInfo?.availableStorageMB ?: 0
    val storageGB = "%.1f".format(storageMB / 1024.0)
    val hasNPU = hardwareInfo?.hasNPU ?: false
    val hasGPU = hardwareInfo?.hasGPU ?: false

    val specs = listOf(
        "RAM: $ramMB MB [OK]" to 500L,
        "STORAGE: $storageGB GB AVAILABLE [OK]" to 400L,
        "AI CAPABILITY: LLAMA.CPP + MINICPM5-1B [OK]" to 600L,
        "GPU: ${if (hasGPU) "DETECTED" else "NOT FOUND"} [${if (hasGPU) "OK" else "WARN"}]" to 350L,
        "NPU: ${if (hasNPU) "AVAILABLE" else "NOT AVAILABLE"} [${if (hasNPU) "OK" else "WARN"}]" to 300L,
    )

    var visibleCount by remember { mutableIntStateOf(0) }
    var headerVisible by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        delay(400)
        headerVisible = true
        delay(600)
        for (i in specs.indices) {
            delay(specs[i].second)
            visibleCount = i + 1
        }
        delay(1000)
        onAdvance()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        AnimatedVisibility(
            visible = headerVisible,
            enter = fadeIn(tween(300)),
        ) {
            Text(
                text = "SCANNING HARDWARE...",
                color = PhosphorGreen,
                fontFamily = SpaceGroteskSemiBold,
                fontSize = 16.sp,
                modifier = Modifier.padding(bottom = 16.dp),
            )
        }

        for (i in 0 until visibleCount) {
            AnimatedVisibility(
                visible = i < visibleCount,
                enter = slideInVertically(tween(200)) + fadeIn(tween(200)),
            ) {
                val text = specs[i].first
                val annotated = buildAnnotatedString {
                    val okIndex = text.lastIndexOf("[OK]")
                    if (okIndex >= 0) {
                        append(text.substring(0, okIndex))
                        withStyle(SpanStyle(color = PhosphorGreen)) {
                            append("[OK]")
                        }
                    } else {
                        append(text)
                    }
                }
                Text(
                    text = annotated,
                    color = PhosphorGreenDim,
                    fontFamily = SpaceGroteskRegular,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun ModelSelectionStep(
    selectedModel: String,
    onSelectModel: (String) -> Unit,
    onDownloadModel: (String) -> Unit,
    onAdvance: () -> Unit,
) {
    val models = remember {
        com.nomad.android.data.ai.LlamaCppEngine.ModelVariant.entries.map { variant ->
            Triple(
                variant.displayName,
                "%.1f GB".format(variant.sizeMB / 1024.0),
                when (variant) {
                    com.nomad.android.data.ai.LlamaCppEngine.ModelVariant.MINICPM5_1B -> "Compact on-device LLM (GGUF, ~656 MB)"
                    com.nomad.android.data.ai.LlamaCppEngine.ModelVariant.QWEN3_5_0_8B -> "Qwen3.5 0.8B — small, fast text LLM (GGUF, ~508 MB)"
                    com.nomad.android.data.ai.LlamaCppEngine.ModelVariant.GEMMA4_E2B -> "Gemma-4 E2B — larger LLM, runs text-only (GGUF, ~2.9 GB)"
                    com.nomad.android.data.ai.LlamaCppEngine.ModelVariant.LFM2_5_230M -> "LFM2.5 230M — ultra-compact hybrid LLM (GGUF, ~146 MB)"
                }
            )
        }
    }

    val initialIndex = models.indexOfFirst { it.first == selectedModel }.takeIf { it >= 0 } ?: 0
    var selectedIndex by remember(selectedModel) { mutableIntStateOf(initialIndex) }
    var showDownloadPrompt by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "SELECT AI MODEL:",
            color = TertiaryAmber,
            fontFamily = SpaceGroteskBold,
            fontSize = 18.sp,
            modifier = Modifier.padding(bottom = 20.dp),
        )

        models.forEachIndexed { index, (name, size, desc) ->
            val isSelected = index == selectedIndex
            val borderColor = if (isSelected) PhosphorGreen else PhosphorGreenDim
            val textColor = if (isSelected) PhosphorGreen else PhosphorGreenDim

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(
                        width = 2.dp,
                        color = borderColor,
                    )
                    .background(SurfaceContainerLow)
                    .clickable { selectedIndex = index }
                    .padding(16.dp)
                    .padding(bottom = 12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = name,
                        color = textColor,
                        fontFamily = SpaceGroteskSemiBold,
                        fontSize = 15.sp,
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = "— $size",
                        color = if (isSelected) TertiaryAmber else PhosphorGreenDim,
                        fontFamily = SpaceGroteskRegular,
                        fontSize = 13.sp,
                    )
                    if (index == 0 && isSelected) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "[RECOMMENDED]",
                            color = TertiaryAmber,
                            fontFamily = SpaceGroteskRegular,
                            fontSize = 11.sp,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = desc,
                    color = if (isSelected) PhosphorGreenDim else PhosphorGreenDim.copy(alpha = 0.4f),
                    fontFamily = SpaceGroteskRegular,
                    fontSize = 12.sp,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
        }

        Spacer(modifier = Modifier.height(16.dp))

        if (showDownloadPrompt) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(2.dp, TertiaryAmber)
                    .background(SurfaceContainerLow)
                    .padding(16.dp),
            ) {
                Text(
                    text = "DOWNLOAD ${models[selectedIndex].first.uppercase()}?",
                    color = TertiaryAmber,
                    fontFamily = SpaceGroteskSemiBold,
                    fontSize = 14.sp,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "This will download ${models[selectedIndex].second} over your current network connection.",
                    color = PhosphorGreenDim,
                    fontFamily = SpaceGroteskRegular,
                    fontSize = 12.sp,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TerminalButton(
                        text = "DOWNLOAD NOW",
                        onClick = {
                            onSelectModel(models[selectedIndex].first)
                            onDownloadModel(models[selectedIndex].first)
                            showDownloadPrompt = false
                            onAdvance()
                        },
                        modifier = Modifier.weight(1f),
                    )
                    TerminalButton(
                        text = "SKIP",
                        onClick = {
                            onSelectModel(models[selectedIndex].first)
                            showDownloadPrompt = false
                            onAdvance()
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        } else {
            TerminalButton(
                text = "CONFIRM SELECTION",
                onClick = { showDownloadPrompt = true },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun DownloadPackStep(
    selectedModel: String,
    downloadProgress: Float,
    isDownloading: Boolean,
    isDownloaded: Boolean,
    downloadError: String?,
    onAdvance: () -> Unit,
) {
    val animatedProgress by animateFloatAsState(
        targetValue = when {
            isDownloaded -> 1f
            isDownloading -> downloadProgress.coerceIn(0f, 1f)
            else -> 0f
        },
        animationSpec = tween(durationMillis = 250, easing = LinearEasing),
        label = "downloadProgress",
    )

    val modelStatusLabel = when {
        downloadError != null -> "[ERROR]"
        isDownloaded -> "[OK]"
        isDownloading -> "[${(downloadProgress * 100).toInt()}%]"
        else -> "[SKIPPED - DOWNLOAD IN SETTINGS]"
    }
    val modelStatusColor = when {
        downloadError != null -> TertiaryAmber
        isDownloaded -> PhosphorGreen
        isDownloading -> TertiaryAmber
        else -> PhosphorGreenDim
    }

    val packRows = listOf(
        Triple("survival_content.json", "[BUNDLED]", PhosphorGreen),
        Triple(selectedModel.ifBlank { "AI Model" }, modelStatusLabel, modelStatusColor),
        Triple("Wikipedia Archive (ZIM)", "[COMING SOON]", PhosphorGreenDim),
        Triple("Offline Regional Maps", "[COMING SOON]", PhosphorGreenDim),
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "INITIAL DATA PACKS",
            color = TertiaryAmber,
            fontFamily = SpaceGroteskBold,
            fontSize = 18.sp,
            modifier = Modifier.padding(bottom = 8.dp),
        )

        Text(
            text = when {
                isDownloading -> "Downloading $selectedModel..."
                isDownloaded -> "AI model ready. Additional packs can be managed in Settings."
                downloadError != null -> "Download failed: $downloadError"
                else -> "Bundled survival guide is ready. Download AI models anytime in Settings."
            },
            color = PhosphorGreenDim,
            fontFamily = SpaceGroteskRegular,
            fontSize = 13.sp,
            modifier = Modifier.padding(bottom = 20.dp),
        )

        if (isDownloading || isDownloaded) {
            TerminalProgressBar(
                progress = animatedProgress,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(20.dp),
            )
            Spacer(modifier = Modifier.height(16.dp))
        }

        packRows.forEach { (name, status, statusColor) ->
            val annotated = buildAnnotatedString {
                append("$name ")
                withStyle(SpanStyle(color = statusColor)) {
                    append(status)
                }
            }
            Text(
                text = annotated,
                color = PhosphorGreenDim,
                fontFamily = SpaceGroteskRegular,
                fontSize = 12.sp,
                modifier = Modifier.padding(bottom = 6.dp),
            )
        }

        Spacer(modifier = Modifier.height(24.dp))

        TerminalButton(
            text = if (isDownloading) "CONTINUE IN BACKGROUND" else "CONTINUE",
            onClick = onAdvance,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun WelcomeStep(onComplete: () -> Unit) {
    var visible by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        delay(300)
        visible = true
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(800)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "NOMAD",
                color = PhosphorGreen,
                fontFamily = SpaceGroteskBold,
                fontSize = 48.sp,
                letterSpacing = 8.sp,
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = "SURVIVAL SYSTEM READY",
                color = TertiaryAmber,
                fontFamily = SpaceGroteskSemiBold,
                fontSize = 14.sp,
                letterSpacing = 2.sp,
            )

            Spacer(modifier = Modifier.height(24.dp))

            Text(
                text = "All systems operational. Stay safe out there.",
                color = PhosphorGreenDim,
                fontFamily = SpaceGroteskRegular,
                fontSize = 13.sp,
            )

            Spacer(modifier = Modifier.height(40.dp))

            TerminalButton(
                text = "GET STARTED",
                onClick = onComplete,
                modifier = Modifier.fillMaxWidth(0.8f),
            )
        }
    }
}
