package com.hoathinh3d.donghua.player

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.view.View
import android.widget.Button
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.hoathinh3d.donghua.core.PrefsStore
import com.hoathinh3d.donghua.core.ThemeManager
import com.hoathinh3d.donghua.data.model.AppSettings
import com.hoathinh3d.donghua.data.model.EpisodeItem
import com.hoathinh3d.donghua.data.model.ResolvedDeviceProfile
import com.hoathinh3d.donghua.data.offline.HlsOfflineManager
import com.hoathinh3d.donghua.data.source.MovieRepository
import com.hoathinh3d.donghua.databinding.LayoutPlayerDrawerBinding
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

/**
 * Bộ điều khiển tách riêng phần dựng giao diện cho 5 ngăn trượt (Drawer) của [PlayerActivity]:
 * Danh sách tập, Nguồn & Máy chủ phát, Chỉnh Phụ đề & Phát, Chất lượng video, Tốc độ phát.
 */
class PlayerDrawerController(
    private val context: Context,
    private val drawerBinding: LayoutPlayerDrawerBinding,
    private val callbacks: Callbacks
) {

    interface Callbacks {
        fun currentState(): PlayerState
        fun episodesList(): List<EpisodeItem>
        fun totalEpisodesCount(): Int
        fun safeEpIdx(): Int
        fun isTvProfile(): Boolean
        fun deviceProfile(): ResolvedDeviceProfile
        fun themeAccent(): Int
        fun themeAccentStroke(): Int
        fun themeAccentFill24(): Int
        fun themeAccentTextOnFill(): Int
        fun isBuiltInSubDisabled(): Boolean
        fun externalSubtitleUri(): Uri?
        fun externalSubtitleRawText(): String?
        fun subtitleOffsetMs(): Long
        fun settings(): AppSettings
        fun qualityOptions(): List<QualityTrackOption>
        fun drawerItemBackground(
            bgColor: Int,
            normalStrokeColor: Int? = null,
            radiusDp: Float = 12f
        ): StateListDrawable
        fun onSelectEpisode(realIdx: Int)
        fun onSelectServer(serverIdx: Int)
        fun onSelectRange(rangeIdx: Int)
        fun onSwitchDrawer(type: PlayerDrawerType)
        fun onCloseDrawer()
        fun onToggleBuiltInSubtitle()
        fun onOpenExternalSubtitlePicker()
        fun onClearExternalSubtitle()
        fun onApplySubtitleScale(scaleVal: Float, label: String)
        fun onApplySubtitleBottomDelta(deltaPct: Float)
        fun onUpdateSettings(nextSettings: AppSettings)
        fun onApplyExternalSubtitleOffset(deltaMs: Long)
        fun onToggleNightDrc()
        fun onSelectSkipIntro(sec: Int)
        fun onSelectSkipOutro(sec: Int)
        fun onSelectSleepTimer(minutes: Int)
        fun onTogglePortraitLock()
        fun onSelectQuality(opt: QualityTrackOption)
        fun onSelectPlaybackSpeed(speed: Float)
        fun aiDubStatusText(): String
        fun onToggleAiDub()
        fun onSelectAiDubVoice(voice: String)
    }

    fun render(activeDrawer: PlayerDrawerType) {
        drawerBinding.playerDrawer.visibility = View.VISIBLE
        drawerBinding.drawerContentContainer.removeAllViews()
        drawerBinding.drawerRangeContainer.removeAllViews()
        drawerBinding.drawerRangeScroll.visibility = View.GONE

        val focusTarget: View? = when (activeDrawer) {
            PlayerDrawerType.EPISODES -> renderEpisodesDrawer()
            PlayerDrawerType.SOURCES -> renderSourcesDrawer()
            PlayerDrawerType.QUALITY -> renderQualityDrawer()
            PlayerDrawerType.SPEED -> renderSpeedDrawer()
            PlayerDrawerType.PLAYBACK_SETTINGS -> renderPlaybackSettingsDrawer()
            PlayerDrawerType.NONE -> null
        }

        drawerBinding.playerDrawer.post {
            (focusTarget ?: drawerBinding.btnCloseDrawer).requestFocus()
        }
    }

    private fun renderEpisodesDrawer(): View? {
        val st = callbacks.currentState()
        val eps = callbacks.episodesList()
        val total = callbacks.totalEpisodesCount()
        val dp = context.resources.displayMetrics.density
        val accent = callbacks.themeAccent()
        val textOnFill = callbacks.themeAccentTextOnFill()
        val accentFill = callbacks.themeAccentFill24()

        drawerBinding.txtDrawerTitle.text = "Danh sách tập ($total tập)"

        val displayIndices = PlayerUtils.descendingEpisodeDisplayIndices(eps, total)
        val ranges = PlayerUtils.buildDescendingEpisodeRanges(displayIndices, eps, PlayerUtils.EP_PAGE_SIZE)
        var epRangeIdx = st.epRangeIdx
        if (epRangeIdx !in ranges.indices) {
            val curDisplayPos = displayIndices.indexOf(callbacks.safeEpIdx()).coerceAtLeast(0)
            epRangeIdx = (curDisplayPos / PlayerUtils.EP_PAGE_SIZE).coerceIn(0, (ranges.size - 1).coerceAtLeast(0))
            callbacks.onSelectRange(epRangeIdx)
        }

        if (ranges.size > 1) {
            drawerBinding.drawerRangeScroll.visibility = View.VISIBLE
            ranges.forEachIndexed { idx, slice ->
                val active = idx == epRangeIdx
                val btn = Button(context).apply {
                    text = slice.label
                    isAllCaps = false
                    textSize = 11f
                    minHeight = 0
                    minimumHeight = 0
                    setTextColor(if (active) textOnFill else Color.WHITE)
                    background = callbacks.drawerItemBackground(
                        if (active) accent else Color.parseColor("#151B26"),
                        radiusDp = 10f
                    )
                    isFocusable = true
                    setOnClickListener {
                        callbacks.onSelectRange(idx)
                        render(PlayerDrawerType.EPISODES)
                    }
                }
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (32 * dp).toInt()
                ).apply { marginEnd = (6 * dp).toInt() }
                drawerBinding.drawerRangeContainer.addView(btn, lp)
            }
        }

        val slice = ranges.getOrNull(epRangeIdx)
        val rStart = slice?.startPos ?: 0
        val rEnd = slice?.endExclusive ?: displayIndices.size
        val cols = if (callbacks.isTvProfile() || callbacks.deviceProfile() == ResolvedDeviceProfile.TABLET) 5 else 4
        val grid = GridLayout(context).apply { columnCount = cols }
        val offlineMap = PrefsStore.getOfflineEpisodes()
        val watchedEps = PrefsStore.getWatchedEpisodes(st.movie.id)
        var focusTarget: View? = null
        var firstBtn: View? = null

        for (pos in rStart until rEnd) {
            val realIdx = displayIndices[pos]
            val ep = eps.getOrNull(realIdx)
            val epNum = PlayerUtils.extractEpisodeNumber(ep, realIdx)
            val isCurrent = realIdx == callbacks.safeEpIdx()
            val isWatched = watchedEps.contains(epNum)
            val isOffline = offlineMap.containsKey(HlsOfflineManager.buildEpisodeKey(st.movie.id, epNum))
            val baseName = ep?.name?.ifBlank { "Tập ${realIdx + 1}" } ?: "Tập ${realIdx + 1}"
            val btn = Button(context).apply {
                text = if (isWatched && !isCurrent) "$baseName ✓" else baseName
                isAllCaps = false
                textSize = if (callbacks.isTvProfile()) 12f else 11f
                setTextColor(
                    when {
                        isCurrent -> textOnFill
                        isOffline -> accent
                        isWatched -> Color.parseColor("#94A3B8")
                        else -> Color.WHITE
                    }
                )
                background = callbacks.drawerItemBackground(
                    bgColor = when {
                        isCurrent -> accent
                        isOffline -> accentFill
                        else -> Color.parseColor("#151B26")
                    },
                    normalStrokeColor = if (isOffline) accent else null,
                    radiusDp = 12f
                )
                isFocusable = true
                setOnClickListener {
                    callbacks.onCloseDrawer()
                    callbacks.onSelectEpisode(realIdx)
                }
            }
            if (firstBtn == null) firstBtn = btn
            if (isCurrent) focusTarget = btn
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                height = LinearLayout.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                val m = (4 * dp).toInt()
                setMargins(m, m, m, m)
            }
            grid.addView(btn, lp)
        }
        drawerBinding.drawerContentContainer.addView(grid)
        return focusTarget ?: firstBtn
    }

    private fun renderSourcesDrawer(): View {
        val st = callbacks.currentState()
        val dp = context.resources.displayMetrics.density
        val accent = callbacks.themeAccent()
        val accentStroke = callbacks.themeAccentStroke()
        val textOnFill = callbacks.themeAccentTextOnFill()
        val accentFill = callbacks.themeAccentFill24()

        drawerBinding.txtDrawerTitle.text = "Nguồn & Máy Chủ Phát"
        val epTabBtn = Button(context).apply {
            text = "☰ Mở Danh Sách Tập (${callbacks.totalEpisodesCount()} tập)"
            isAllCaps = false
            textSize = 12.5f
            setTextColor(textOnFill)
            background = callbacks.drawerItemBackground(accent)
            isFocusable = true
            setOnClickListener { callbacks.onSwitchDrawer(PlayerDrawerType.EPISODES) }
        }
        drawerBinding.drawerContentContainer.addView(
            epTabBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (6 * dp).toInt() }
        )

        val settingsTabBtn = Button(context).apply {
            text = "⚙ Chất lượng, Phụ đề, Bỏ qua Mở đầu & Hẹn giờ tắt ›"
            isAllCaps = false
            textSize = 12f
            setTextColor(Color.WHITE)
            background = callbacks.drawerItemBackground(Color.parseColor("#151B26"), normalStrokeColor = accentStroke)
            isFocusable = true
            setOnClickListener { callbacks.onSwitchDrawer(PlayerDrawerType.PLAYBACK_SETTINGS) }
        }
        drawerBinding.drawerContentContainer.addView(
            settingsTabBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (6 * dp).toInt() }
        )

        val aiEnabled = callbacks.settings().extensions.aiDubEnabled
        val aiDubQuickBtn = Button(context).apply {
            text = if (aiEnabled) {
                "AI Thuyết minh (Vietsub/Raw): Đang bật"
            } else {
                "AI Thuyết minh (Vietsub/Raw): Đang tắt"
            }
            isAllCaps = false
            textSize = 12f
            setTextColor(if (aiEnabled) textOnFill else Color.WHITE)
            background = callbacks.drawerItemBackground(if (aiEnabled) accent else Color.parseColor("#151B26"))
            isFocusable = true
            setOnClickListener { callbacks.onToggleAiDub() }
        }
        drawerBinding.drawerContentContainer.addView(
            aiDubQuickBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * dp).toInt() }
        )

        var focusTarget: View? = null
        val visibleIndices = MovieRepository.visibleServerIndices(st.serverGroups)
        if (visibleIndices.isEmpty()) {
            val emptyInfo = TextView(context).apply {
                text = "Không có máy chủ HLS/MP4 trực tiếp cho phim này."
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 12.5f
            }
            drawerBinding.drawerContentContainer.addView(emptyInfo)
            return epTabBtn
        }

        for (idx in visibleIndices) {
            val srv = st.serverGroups[idx]
            val isActive = idx == st.activeServerIdx
            val btn = Button(context).apply {
                text = "${srv.serverName} (${srv.episodes.size} tập)"
                isAllCaps = false
                textSize = 12f
                textAlignment = View.TEXT_ALIGNMENT_VIEW_START
                setPadding(
                    ThemeManager.dp(context, 12f),
                    ThemeManager.dp(context, 10f),
                    ThemeManager.dp(context, 12f),
                    ThemeManager.dp(context, 10f)
                )
                setTextColor(if (isActive) accent else Color.WHITE)
                background = callbacks.drawerItemBackground(
                    bgColor = if (isActive) accentFill else Color.parseColor("#151B26"),
                    normalStrokeColor = if (isActive) accentStroke else null
                )
                isFocusable = true
                setOnClickListener {
                    callbacks.onCloseDrawer()
                    callbacks.onSelectServer(idx)
                }
            }
            if (isActive) focusTarget = btn
            drawerBinding.drawerContentContainer.addView(
                btn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (8 * dp).toInt() }
            )
        }
        return focusTarget ?: epTabBtn
    }

    private fun renderPlaybackSettingsDrawer(): View {
        val st = callbacks.currentState()
        val settings = callbacks.settings()
        val dp = context.resources.displayMetrics.density
        val accent = callbacks.themeAccent()
        val textOnFill = callbacks.themeAccentTextOnFill()
        val extSubUri = callbacks.externalSubtitleUri()
        val extSubRawText = callbacks.externalSubtitleRawText()
        val subtitleOffsetMs = callbacks.subtitleOffsetMs()

        drawerBinding.txtDrawerTitle.text = "Chỉnh Phụ Đề & Phát"

        val aiDubOn = settings.extensions.aiDubEnabled
        drawerBinding.drawerContentContainer.addView(TextView(context).apply {
            text = "Thuyết minh & Dịch Tiếng Việt AI"
            setTextColor(accent)
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
        })
        drawerBinding.drawerContentContainer.addView(TextView(context).apply {
            text = callbacks.aiDubStatusText()
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
            setPadding(0, (2 * dp).toInt(), 0, (4 * dp).toInt())
        })
        val aiToggleBtn = Button(context).apply {
            text = if (aiDubOn) "AI Thuyết minh: Đang bật (Chạm để tắt)" else "AI Thuyết minh: Đang tắt (Chạm để bật)"
            isAllCaps = false
            setTextColor(if (aiDubOn) textOnFill else Color.WHITE)
            background = callbacks.drawerItemBackground(if (aiDubOn) accent else Color.parseColor("#151B26"))
            isFocusable = true
            setOnClickListener { callbacks.onToggleAiDub() }
        }
        drawerBinding.drawerContentContainer.addView(
            aiToggleBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (4 * dp).toInt() }
        )
        val aiVoiceRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (6 * dp).toInt(), 0, (8 * dp).toInt())
        }
        val voices = listOf("female" to "Giọng Nữ", "male" to "Giọng Nam")
        voices.forEachIndexed { idx, (vCode, vLbl) ->
            val vActive = settings.extensions.aiDubVoice == vCode
            val vBtn = Button(context).apply {
                text = vLbl
                isAllCaps = false
                textSize = 11.5f
                setTextColor(if (vActive) textOnFill else Color.WHITE)
                background = callbacks.drawerItemBackground(if (vActive) accent else Color.parseColor("#151B26"))
                isFocusable = true
                setOnClickListener { callbacks.onSelectAiDubVoice(vCode) }
            }
            aiVoiceRow.addView(
                vBtn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = (6 * dp).toInt()
                }
            )
        }
        drawerBinding.drawerContentContainer.addView(aiVoiceRow)

        drawerBinding.drawerContentContainer.addView(TextView(context).apply {
            text = "Phụ đề rời & Hiển thị"
            setTextColor(accent)
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
        })

        val curSubDisabled = callbacks.isBuiltInSubDisabled()
        val toggleTrackBtn = Button(context).apply {
            text = if (curSubDisabled) "💬 Phụ đề tích hợp: Đang tắt (Chạm để bật)" else "💬 Phụ đề tích hợp: Đang bật"
            isAllCaps = false
            setTextColor(if (!curSubDisabled) textOnFill else Color.WHITE)
            background = callbacks.drawerItemBackground(if (!curSubDisabled) accent else Color.parseColor("#151B26"))
            isFocusable = true
            setOnClickListener { callbacks.onToggleBuiltInSubtitle() }
        }
        drawerBinding.drawerContentContainer.addView(
            toggleTrackBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * dp).toInt() }
        )

        val extSubBtn = Button(context).apply {
            text = if (extSubUri != null) {
                "✓ Đã nạp phụ đề rời (Đổi file .srt/.vtt)"
            } else {
                "📂 Nạp phụ đề rời (.srt / .vtt / .ass)"
            }
            isAllCaps = false
            setTextColor(if (extSubUri != null) textOnFill else Color.WHITE)
            background = callbacks.drawerItemBackground(if (extSubUri != null) accent else Color.parseColor("#151B26"))
            isFocusable = true
            setOnClickListener { callbacks.onOpenExternalSubtitlePicker() }
        }
        drawerBinding.drawerContentContainer.addView(
            extSubBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * dp).toInt() }
        )

        if (extSubUri != null) {
            val clearSubBtn = Button(context).apply {
                text = "✕ Gỡ phụ đề rời hiện tại"
                isAllCaps = false
                setTextColor(Color.parseColor("#FECDD3"))
                background = callbacks.drawerItemBackground(Color.parseColor("#4C1D24"))
                isFocusable = true
                setOnClickListener { callbacks.onClearExternalSubtitle() }
            }
            drawerBinding.drawerContentContainer.addView(
                clearSubBtn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (6 * dp).toInt() }
            )
        }

        val subScaleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (6 * dp).toInt(), 0, 0)
        }
        val subScales = listOf(0.042f to "Nhỏ", 0.055f to "Vừa", 0.072f to "Lớn")
        for ((idx, pair) in subScales.withIndex()) {
            val (scaleVal, lbl) = pair
            val active = abs(settings.subtitleScale - scaleVal) < 0.006f
            val sBtn = Button(context).apply {
                text = "Chữ $lbl"
                isAllCaps = false
                textSize = 11.5f
                setTextColor(if (active) textOnFill else Color.WHITE)
                background = callbacks.drawerItemBackground(if (active) accent else Color.parseColor("#151B26"))
                isFocusable = true
                setOnClickListener { callbacks.onApplySubtitleScale(scaleVal, lbl) }
            }
            subScaleRow.addView(
                sBtn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = (6 * dp).toInt()
                }
            )
        }
        drawerBinding.drawerContentContainer.addView(subScaleRow)

        val bottomPct = round(settings.subtitleBottomPct * 100f).toInt()
        drawerBinding.drawerContentContainer.addView(TextView(context).apply {
            text = "Vị trí phụ đề từ đáy (${bottomPct}%) • Chỉnh trực tiếp"
            setTextColor(accent)
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, (10 * dp).toInt(), 0, (4 * dp).toInt())
        })
        val posRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val posActions = listOf(-0.02f to "Xuống -2%", 0.0f to "Chuẩn 8%", 0.02f to "Lên +2%")
        for ((idx, pair) in posActions.withIndex()) {
            val (deltaPct, lbl) = pair
            val active = deltaPct == 0.0f && abs(settings.subtitleBottomPct - 0.08f) < 0.005f
            val pBtn = Button(context).apply {
                text = lbl
                isAllCaps = false
                textSize = 11.5f
                setTextColor(if (active) textOnFill else Color.WHITE)
                background = callbacks.drawerItemBackground(if (active) accent else Color.parseColor("#151B26"))
                isFocusable = true
                setOnClickListener { callbacks.onApplySubtitleBottomDelta(deltaPct) }
            }
            posRow.addView(
                pBtn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = (6 * dp).toInt()
                }
            )
        }
        drawerBinding.drawerContentContainer.addView(posRow)

        drawerBinding.drawerContentContainer.addView(TextView(context).apply {
            text = "Màu chữ & Độ mờ nền phụ đề"
            setTextColor(accent)
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, (10 * dp).toInt(), 0, (4 * dp).toInt())
        })
        val styleRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val yellowColor = Color.parseColor("#FACC15")
        val styleOptions = listOf(
            Triple("Trắng", settings.subtitleTextColor == Color.WHITE) { settings.copy(subtitleTextColor = Color.WHITE) },
            Triple("Vàng", settings.subtitleTextColor == yellowColor) { settings.copy(subtitleTextColor = yellowColor) },
            Triple("Nền trong", settings.subtitleBgAlpha == 0) { settings.copy(subtitleBgAlpha = 0) },
            Triple("Nền đậm", settings.subtitleBgAlpha >= 175) { settings.copy(subtitleBgAlpha = if (settings.subtitleBgAlpha == 175) 235 else 175) }
        )
        for ((idx, opt) in styleOptions.withIndex()) {
            val (lbl, active, updater) = opt
            val stBtn = Button(context).apply {
                text = lbl
                isAllCaps = false
                textSize = 11f
                setTextColor(if (active) textOnFill else Color.WHITE)
                background = callbacks.drawerItemBackground(if (active) accent else Color.parseColor("#151B26"))
                isFocusable = true
                setOnClickListener { callbacks.onUpdateSettings(updater()) }
            }
            styleRow.addView(
                stBtn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = (5 * dp).toInt()
                }
            )
        }
        drawerBinding.drawerContentContainer.addView(styleRow)

        if (extSubRawText != null) {
            val offsetText = if (subtitleOffsetMs == 0L) "0.0s" else String.format(Locale.US, "%+.1fs", subtitleOffsetMs / 1000.0)
            drawerBinding.drawerContentContainer.addView(TextView(context).apply {
                text = "Độ trễ phụ đề rời ($offsetText)"
                setTextColor(accent)
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setPadding(0, (10 * dp).toInt(), 0, (4 * dp).toInt())
            })
            val syncRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            val syncActions = listOf(-500L to "Sớm -0.5s", 0L to "Đặt lại 0s", 500L to "Trễ +0.5s")
            for ((idx, pair) in syncActions.withIndex()) {
                val (delta, lbl) = pair
                val active = delta == 0L && subtitleOffsetMs == 0L
                val sBtn = Button(context).apply {
                    text = lbl
                    isAllCaps = false
                    textSize = 11.5f
                    setTextColor(if (active) textOnFill else Color.WHITE)
                    background = callbacks.drawerItemBackground(if (active) accent else Color.parseColor("#151B26"))
                    isFocusable = true
                    setOnClickListener { callbacks.onApplyExternalSubtitleOffset(delta) }
                }
                syncRow.addView(
                    sBtn,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (idx > 0) marginStart = (6 * dp).toInt()
                    }
                )
            }
            drawerBinding.drawerContentContainer.addView(syncRow)
        }

        val drcBtn = Button(context).apply {
            val enabled = settings.nightModeDrc
            text = if (enabled) "Chế độ Ban Đêm (DRC âm thanh): ĐANG BẬT" else "Chế độ Ban Đêm (DRC âm thanh): Tắt"
            isAllCaps = false
            textSize = 12f
            setTextColor(if (enabled) textOnFill else Color.WHITE)
            background = callbacks.drawerItemBackground(if (enabled) accent else Color.parseColor("#151B26"))
            isFocusable = true
            setOnClickListener { callbacks.onToggleNightDrc() }
        }
        drawerBinding.drawerContentContainer.addView(
            drcBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (10 * dp).toInt() }
        )

        drawerBinding.drawerContentContainer.addView(TextView(context).apply {
            text = "Mốc Bỏ qua Mở đầu cho phim này (${st.skipIntroSec}s)"
            setTextColor(accent)
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, (12 * dp).toInt(), 0, (4 * dp).toInt())
        })
        val skipRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val skipPresets = listOf(60, 85, 105, 120)
        for ((idx, sec) in skipPresets.withIndex()) {
            val active = st.skipIntroSec == sec
            val sBtn = Button(context).apply {
                text = "${sec}s"
                isAllCaps = false
                textSize = 11.5f
                setTextColor(if (active) textOnFill else Color.WHITE)
                background = callbacks.drawerItemBackground(if (active) accent else Color.parseColor("#151B26"))
                isFocusable = true
                setOnClickListener { callbacks.onSelectSkipIntro(sec) }
            }
            skipRow.addView(
                sBtn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = (5 * dp).toInt()
                }
            )
        }
        drawerBinding.drawerContentContainer.addView(skipRow)

        val outroLabel = PlayerUtils.formatOutroPresetLabel(st.skipOutroSec)
        drawerBinding.drawerContentContainer.addView(TextView(context).apply {
            text = "Tự chuyển tập ở cuối tập / Bỏ qua Outro ($outroLabel)"
            setTextColor(accent)
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, (12 * dp).toInt(), 0, (4 * dp).toInt())
        })
        val outroRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for ((idx, sec) in PlayerUtils.OUTRO_PRESET_SECONDS.withIndex()) {
            val active = st.skipOutroSec == sec
            val oBtn = Button(context).apply {
                text = if (sec <= 0) "Hết tập" else "${sec}s"
                isAllCaps = false
                textSize = 11f
                setTextColor(if (active) textOnFill else Color.WHITE)
                background = callbacks.drawerItemBackground(if (active) accent else Color.parseColor("#151B26"))
                isFocusable = true
                setOnClickListener { callbacks.onSelectSkipOutro(sec) }
            }
            outroRow.addView(
                oBtn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = (4 * dp).toInt()
                }
            )
        }
        drawerBinding.drawerContentContainer.addView(outroRow)

        val remSleepMin = if (st.sleepTimerMinutes > 0 && st.sleepTimerEndAtMs > System.currentTimeMillis()) {
            (((st.sleepTimerEndAtMs - System.currentTimeMillis()) / 60_000L) + 1L).toInt()
        } else {
            0
        }
        drawerBinding.drawerContentContainer.addView(TextView(context).apply {
            text = if (remSleepMin > 0) "Hẹn giờ tắt (Còn ~${remSleepMin} phút)" else "Hẹn giờ tắt (Đang tắt)"
            setTextColor(accent)
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, (12 * dp).toInt(), 0, (4 * dp).toInt())
        })
        val sleepRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val sleepOptions = listOf(0 to "Tắt", 15 to "15p", 30 to "30p", 45 to "45p", 60 to "60p")
        for ((idx, pair) in sleepOptions.withIndex()) {
            val (mins, lbl) = pair
            val active = st.sleepTimerMinutes == mins
            val slBtn = Button(context).apply {
                text = lbl
                isAllCaps = false
                textSize = 11f
                setTextColor(if (active) textOnFill else Color.WHITE)
                background = callbacks.drawerItemBackground(if (active) accent else Color.parseColor("#151B26"))
                isFocusable = true
                setOnClickListener { callbacks.onSelectSleepTimer(mins) }
            }
            sleepRow.addView(
                slBtn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx > 0) marginStart = (4 * dp).toInt()
                }
            )
        }
        drawerBinding.drawerContentContainer.addView(sleepRow)

        if (!callbacks.isTvProfile()) {
            val rotBtn = Button(context).apply {
                text = if (st.isPortraitLocked) "✓ Đang khóa xoay dọc (Đổi xoay ngang)" else "Khóa màn hình dọc"
                isAllCaps = false
                setTextColor(if (st.isPortraitLocked) textOnFill else Color.WHITE)
                background = callbacks.drawerItemBackground(
                    if (st.isPortraitLocked) accent else Color.parseColor("#151B26")
                )
                isFocusable = true
                setOnClickListener { callbacks.onTogglePortraitLock() }
            }
            drawerBinding.drawerContentContainer.addView(
                rotBtn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (8 * dp).toInt() }
            )
        }

        drawerBinding.drawerContentContainer.addView(TextView(context).apply {
            text = "Chất lượng Video"
            setTextColor(accent)
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, (14 * dp).toInt(), 0, (4 * dp).toInt())
        })

        val qualityOptions = callbacks.qualityOptions()
        if (qualityOptions.isEmpty()) {
            drawerBinding.drawerContentContainer.addView(TextView(context).apply {
                text = "Luồng hiện tại dùng 1 mức phân giải cố định."
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 12f
            })
        } else {
            qualityOptions.forEach { opt ->
                val active = opt.index == st.activeQualityIdx
                val btn = Button(context).apply {
                    text = if (active) "${opt.label} ✓" else opt.label
                    isAllCaps = false
                    setTextColor(if (active) textOnFill else Color.WHITE)
                    background = callbacks.drawerItemBackground(
                        if (active) accent else Color.parseColor("#151B26")
                    )
                    isFocusable = true
                    setOnClickListener { callbacks.onSelectQuality(opt) }
                }
                drawerBinding.drawerContentContainer.addView(
                    btn,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = (6 * dp).toInt() }
                )
            }
        }

        drawerBinding.drawerContentContainer.addView(TextView(context).apply {
            text = "Tốc độ phát (${st.playbackSpeed}x)"
            setTextColor(accent)
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, (14 * dp).toInt(), 0, (4 * dp).toInt())
        })

        PlayerUtils.SPEED_OPTIONS.forEach { spd ->
            val active = abs(st.playbackSpeed - spd) < 0.01f
            val btn = Button(context).apply {
                text = if (spd == 1.0f) "${spd}x (Chuẩn)" else "${spd}x"
                isAllCaps = false
                setTextColor(if (active) textOnFill else Color.WHITE)
                background = callbacks.drawerItemBackground(
                    if (active) accent else Color.parseColor("#151B26")
                )
                isFocusable = true
                setOnClickListener { callbacks.onSelectPlaybackSpeed(spd) }
            }
            drawerBinding.drawerContentContainer.addView(
                btn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (6 * dp).toInt() }
            )
        }
        return toggleTrackBtn
    }

    private fun renderQualityDrawer(): View? {
        val st = callbacks.currentState()
        val dp = context.resources.displayMetrics.density
        val accent = callbacks.themeAccent()
        val textOnFill = callbacks.themeAccentTextOnFill()
        val qualityOptions = callbacks.qualityOptions()

        drawerBinding.txtDrawerTitle.text = "Chất Lượng Luồng Phát"
        if (qualityOptions.isEmpty()) {
            drawerBinding.drawerContentContainer.addView(TextView(context).apply {
                text = "Luồng phát hiện tại dùng một mức chất lượng cố định (Adaptive Auto)."
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 13f
            })
            return null
        }
        var focusTarget: View? = null
        qualityOptions.forEach { opt ->
            val active = opt.index == st.activeQualityIdx
            val btn = Button(context).apply {
                text = if (active) "${opt.label} ✓" else opt.label
                isAllCaps = false
                setTextColor(if (active) textOnFill else Color.WHITE)
                background = callbacks.drawerItemBackground(
                    if (active) accent else Color.parseColor("#1E293B")
                )
                isFocusable = true
                setOnClickListener { callbacks.onSelectQuality(opt) }
            }
            drawerBinding.drawerContentContainer.addView(
                btn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (8 * dp).toInt() }
            )
            if (active) focusTarget = btn
        }
        return focusTarget
    }

    private fun renderSpeedDrawer(): View? {
        val st = callbacks.currentState()
        val dp = context.resources.displayMetrics.density
        val accent = callbacks.themeAccent()
        val textOnFill = callbacks.themeAccentTextOnFill()

        drawerBinding.txtDrawerTitle.text = "Tốc Độ Phát"
        var focusTarget: View? = null
        PlayerUtils.SPEED_OPTIONS.forEach { spd ->
            val active = abs(st.playbackSpeed - spd) < 0.01f
            val btn = Button(context).apply {
                text = if (spd == 1.0f) "${spd}x (Chuẩn)" else "${spd}x"
                isAllCaps = false
                setTextColor(if (active) textOnFill else Color.WHITE)
                background = callbacks.drawerItemBackground(
                    if (active) accent else Color.parseColor("#1E293B")
                )
                isFocusable = true
                setOnClickListener { callbacks.onSelectPlaybackSpeed(spd) }
            }
            drawerBinding.drawerContentContainer.addView(
                btn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (8 * dp).toInt() }
            )
            if (active) focusTarget = btn
        }
        return focusTarget
    }
}
