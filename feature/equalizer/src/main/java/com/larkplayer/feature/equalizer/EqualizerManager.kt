package com.larkplayer.feature.equalizer

import com.larkplayer.feature.player.EqualizerAudioProcessor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Owns the equalizer state and keeps it in sync with the shared Media3 audio
 * processor installed in the ExoPlayer sink.
 *
 * Using the sink processor instead of the platform `audiofx.Equalizer` makes
 * the equalizer global: it is active for every song and survives session
 * changes, and it exposes ten truly independent bands instead of the five (or
 * fewer) bands many devices report. Settings are restored when the singleton is
 * created at app startup, so they apply before the first playback.
 */
@Singleton
class EqualizerManager @Inject constructor(
    private val store: EqualizerStore,
    private val processor: EqualizerAudioProcessor,
) {
    data class State(
        val available: Boolean = true,
        val enabled: Boolean = false,
        val presetId: Int = 15,
        val bandCount: Int = EqPresets.CUTOFFS_10.size,
        val levels: IntArray = EqPresets.preset(15).levels10.copyOf(),
        val cutoffs: IntArray = EqPresets.CUTOFFS_10.copyOf(),
        val minLevel: Int = EqPresets.MIN_LEVEL,
        val maxLevel: Int = EqPresets.MAX_LEVEL,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var restored = false

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    init {
        // Restore immediately: the processor is already in the audio path, so
        // the user's curve must be applied without opening the equalizer screen.
        scope.launch { restore() }
    }

    suspend fun restore() {
        if (restored) return
        restored = true
        val saved = runCatching { store.load() }.getOrNull() ?: run {
            syncProcessor()
            return
        }
        // The UI always exposes ten bands now; resample a curve saved with the
        // old 5-band layout so the user keeps their sound.
        val levels = when {
            saved.bandCount == EqPresets.CUTOFFS_10.size &&
                saved.levels.size == EqPresets.CUTOFFS_10.size -> saved.levels
            saved.levels.isEmpty() -> EqPresets.preset(saved.presetId).levels10
            else -> resample(saved.levels, EqPresets.CUTOFFS_10.size)
        }
        _state.value = State(
            available = true,
            enabled = saved.enabled,
            presetId = saved.presetId,
            bandCount = EqPresets.CUTOFFS_10.size,
            levels = levels,
            cutoffs = EqPresets.CUTOFFS_10.copyOf(),
        )
        syncProcessor()
    }

    fun setEnabled(enabled: Boolean) {
        _state.value = _state.value.copy(enabled = enabled)
        syncProcessor()
        persist()
    }

    fun usePreset(presetId: Int) {
        val current = _state.value
        val preset = EqPresets.preset(presetId)
        _state.value = current.copy(presetId = preset.id, levels = preset.levelsFor(current.bandCount))
        syncProcessor()
        persist()
    }

    fun setBandLevel(index: Int, level: Int) {
        val current = _state.value
        if (index !in current.levels.indices) return
        val next = current.levels.copyOf()
        next[index] = level.coerceIn(current.minLevel, current.maxLevel)
        val matching = EqPresets.ALL.firstOrNull { it.levelsFor(current.bandCount).contentEquals(next) }
        _state.value = current.copy(levels = next, presetId = matching?.id ?: EqPresets.CUSTOM)
        syncProcessor()
        persist()
    }

    private fun syncProcessor() {
        val current = _state.value
        processor.configureBands(current.enabled, current.cutoffs, current.levels)
    }

    private fun persist() {
        val current = _state.value
        scope.launch {
            runCatching {
                store.save(current.enabled, current.presetId, current.bandCount, current.levels)
            }
        }
    }

    /** Linear resample of an old band layout onto the current band count. */
    private fun resample(source: IntArray, count: Int): IntArray {
        if (count <= 0) return IntArray(0)
        if (source.size == count) return source.copyOf()
        if (source.isEmpty()) return IntArray(count)
        if (source.size == 1) return IntArray(count) { source[0] }
        return IntArray(count) { i ->
            val pos = i.toFloat() * (source.size - 1) / (count - 1)
            val lo = pos.toInt().coerceIn(0, source.lastIndex)
            val hi = (lo + 1).coerceAtMost(source.lastIndex)
            val f = pos - lo
            kotlin.math.round(source[lo] * (1f - f) + source[hi] * f).toInt()
        }
    }
}
