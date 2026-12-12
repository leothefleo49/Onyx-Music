package com.lastwave.app.ui.player

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lastwave.app.playback.LoudnessPrefs
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Player-side control for the bounded 100-125% output boost. */
@HiltViewModel
class AudioBoostViewModel @Inject constructor(
    private val loudnessPrefs: LoudnessPrefs,
) : ViewModel() {
    val percent: StateFlow<Int> = loudnessPrefs.boostPercent
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 100)

    fun setPercent(value: Int) {
        viewModelScope.launch { loudnessPrefs.setBoostPercent(value) }
    }
}
