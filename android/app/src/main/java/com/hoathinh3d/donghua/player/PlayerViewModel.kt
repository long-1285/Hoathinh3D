package com.hoathinh3d.donghua.player

import androidx.lifecycle.ViewModel
import com.hoathinh3d.donghua.data.model.DonghuaMovie
import com.hoathinh3d.donghua.data.model.InitialData
import com.hoathinh3d.donghua.data.model.ServerGroup
import com.hoathinh3d.donghua.data.model.StreamResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Trạng thái phát video, danh sách tập, máy chủ và cấu hình HUD/Drawer cho [PlayerActivity].
 * Giữ dữ liệu tách khỏi Activity Context để tránh rò rỉ bộ nhớ và giữ nguyên phiên xem khi xoay màn hình.
 */
data class PlayerState(
    val movie: DonghuaMovie = InitialData.INITIAL_DONGHUA_CATALOG.first(),
    val serverGroups: List<ServerGroup> = emptyList(),
    val activeServerIdx: Int = 0,
    val currentEpIdx: Int = 0,
    val epRangeIdx: Int = -1,
    val activeDrawer: PlayerDrawerType = PlayerDrawerType.NONE,
    val activeQualityIdx: Int = -1,
    val playbackSpeed: Float = 1.0f,
    val aspectMode: AspectMode = AspectMode.FIT,
    val skipIntroSec: Int = 85,
    val skipOutroSec: Int = 0,
    val sleepTimerMinutes: Int = 0,
    val sleepTimerEndAtMs: Long = 0L,
    val isPortraitLocked: Boolean = false,
    val isLocked: Boolean = false,
    val isFullscreen: Boolean = true,
    val showHud: Boolean = true
)

class PlayerViewModel : ViewModel() {

    private val _state = MutableStateFlow(PlayerState())
    val stateFlow: StateFlow<PlayerState> = _state.asStateFlow()
    val current: PlayerState get() = _state.value

    val failedServerKeys: HashSet<String> = HashSet()
    val failedStreamUrls: HashSet<String> = HashSet()
    val resolvedStreams: HashMap<String, StreamResult> = HashMap()
    val qualityOptions: MutableList<QualityTrackOption> = mutableListOf()

    fun updateState(transform: (PlayerState) -> PlayerState) {
        _state.update(transform)
    }

    fun setMovie(value: DonghuaMovie) = _state.update { it.copy(movie = value) }
    fun setServerGroups(value: List<ServerGroup>) = _state.update { it.copy(serverGroups = value) }
    fun setActiveServerIdx(value: Int) = _state.update { it.copy(activeServerIdx = value) }
    fun setCurrentEpIdx(value: Int) = _state.update { it.copy(currentEpIdx = value) }
    fun setEpRangeIdx(value: Int) = _state.update { it.copy(epRangeIdx = value) }
    fun setActiveDrawer(value: PlayerDrawerType) = _state.update { it.copy(activeDrawer = value) }
    fun setActiveQualityIdx(value: Int) = _state.update { it.copy(activeQualityIdx = value) }
    fun setPlaybackSpeed(value: Float) = _state.update { it.copy(playbackSpeed = value) }
    fun setAspectMode(value: AspectMode) = _state.update { it.copy(aspectMode = value) }
    fun setSkipIntroSec(value: Int) = _state.update { it.copy(skipIntroSec = value) }
    fun setSkipOutroSec(value: Int) = _state.update { it.copy(skipOutroSec = value) }
    fun setSleepTimer(minutes: Int, endAtMs: Long) = _state.update {
        it.copy(sleepTimerMinutes = minutes, sleepTimerEndAtMs = endAtMs)
    }
    fun setPortraitLocked(value: Boolean) = _state.update { it.copy(isPortraitLocked = value) }
    fun setLocked(value: Boolean) = _state.update { it.copy(isLocked = value) }
    fun setFullscreen(value: Boolean) = _state.update { it.copy(isFullscreen = value) }
    fun setShowHud(value: Boolean) = _state.update { it.copy(showHud = value) }
}
