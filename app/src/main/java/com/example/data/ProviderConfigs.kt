package com.example.data

/**
 * Isolated per-provider configuration snapshot so switching between providers
 * never leaks or overwrites settings belonging to another provider.
 */
data class ProviderConfig(
    val provider: AiProvider,
    val isConfigured: Boolean,
    val selectedModel: String,
    val autoModelEnabled: Boolean,
    val isModelFallback: Boolean,
    val batchSize: Int,
    val batchDelayMs: Long,
    val scriptSetNameEnabled: Boolean,
    val proofreadingEnabled: Boolean,
    val autoGlossaryEnabled: Boolean
)

/**
 * Navigation state for the Provider Hub and its five dedicated settings screens.
 */
sealed interface ProviderRoute {
    data object None : ProviderRoute
    data object Hub : ProviderRoute
    data class Detail(
        val provider: AiProvider,
        val returnToHub: Boolean = true
    ) : ProviderRoute
}
