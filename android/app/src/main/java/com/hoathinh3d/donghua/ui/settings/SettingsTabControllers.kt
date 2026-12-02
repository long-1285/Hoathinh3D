package com.hoathinh3d.donghua.ui.settings

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.text.InputType
import android.text.TextUtils
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.LifecycleCoroutineScope
import com.hoathinh3d.donghua.BuildConfig
import com.hoathinh3d.donghua.core.AppCacheCleanupManager
import com.hoathinh3d.donghua.core.AppDiagnostics
import com.hoathinh3d.donghua.core.AppExitCleanupService
import com.hoathinh3d.donghua.core.AppUpdateChecker
import com.hoathinh3d.donghua.core.DeviceProfileResolver
import com.hoathinh3d.donghua.core.HttpClientProvider
import com.hoathinh3d.donghua.core.LanSyncManager
import com.hoathinh3d.donghua.core.PrefsStore
import com.hoathinh3d.donghua.core.ThemeManager
import com.hoathinh3d.donghua.core.ThemePalette
import com.hoathinh3d.donghua.data.model.DarkModePreference
import com.hoathinh3d.donghua.data.model.DonghuaSource
import com.hoathinh3d.donghua.data.model.ResolvedDeviceProfile
import com.hoathinh3d.donghua.data.model.ThemePreset
import com.hoathinh3d.donghua.data.source.YanHh3dNowScraper
import com.hoathinh3d.donghua.data.source.YanHh3dScraper
import com.hoathinh3d.donghua.player.AiDubWorkerClient
import com.hoathinh3d.donghua.player.PlayerUtils
import com.hoathinh3d.donghua.ui.AppHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import java.util.Date
import java.util.Locale

/**
 * Ngữ cảnh dựng UI ngắn hạn cho từng tab trong [SettingsFragment],
 * không giữ tham chiếu lâu dài tới Fragment nhằm tránh rò rỉ Context.
 */
class SettingsTabContext(
    val context: Context,
    val host: AppHost,
    val lifecycleScope: LifecycleCoroutineScope,
    val container: LinearLayout,
    val onRefreshUi: () -> Unit,
    val onSyncCloudNow: () -> Unit,
    val onLaunchExportJson: (String) -> Unit,
    val onLaunchImportJson: () -> Unit,
    val onStartActivity: (Intent) -> Unit,
    val onSetPendingFocusTag: (String?) -> Unit
)

/**
 * Bộ thành phần giao diện Liquid Glass dùng chung cho các tab Cài đặt.
 */
object SettingsUiKit {

    fun cardContainer(ctx: Context, p: ThemePalette, radiusDp: Float = 20f, isCard: Boolean = false): LinearLayout {
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = ThemeManager.dp(ctx, 16f)
            setPadding(pad, pad, pad, pad)
            background = ThemeManager.glassPanelDrawable(ctx, p, radiusDp, isCard = isCard)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = ThemeManager.dp(ctx, 12f) }
        }
    }

    fun headingText(ctx: Context, text: String, p: ThemePalette, sizeSp: Float = 15f) = TextView(ctx).apply {
        this.text = text
        textSize = sizeSp
        setTypeface(null, Typeface.BOLD)
        setTextColor(p.textMain)
    }

    fun mutedText(ctx: Context, text: String, p: ThemePalette, sizeSp: Float = 11.5f) = TextView(ctx).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(p.textMuted)
    }

    fun styledButton(ctx: Context, label: String, p: ThemePalette, active: Boolean = false, onClick: () -> Unit): Button {
        return Button(ctx).apply {
            text = label
            isAllCaps = false
            textSize = 12f
            minHeight = 0
            minimumHeight = ThemeManager.dp(ctx, 36f)
            setPadding(
                ThemeManager.dp(ctx, 14f),
                ThemeManager.dp(ctx, 6f),
                ThemeManager.dp(ctx, 14f),
                ThemeManager.dp(ctx, 6f)
            )
            background = if (active) {
                ThemeManager.accentGradientDrawable(ctx, p, 12f)
            } else {
                ThemeManager.pillDrawable(ctx, p, false, 12f)
            }
            setTextColor(if (active) Color.WHITE else p.textMain)
            isFocusable = true
            setOnClickListener { onClick() }
        }
    }

    fun buttonGrid(
        ctx: Context,
        buttons: List<Button>,
        columns: Int = 2,
        topMarginDp: Float = 10f
    ): LinearLayout {
        val gap = ThemeManager.dp(ctx, 8f)
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, ThemeManager.dp(ctx, topMarginDp), 0, 0)
            val cols = columns.coerceAtLeast(1)
            buttons.chunked(cols).forEachIndexed { rIdx, rowButtons ->
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { if (rIdx > 0) topMargin = gap }
                }
                for (c in 0 until cols) {
                    val btn = rowButtons.getOrNull(c)
                    if (btn != null) {
                        btn.maxLines = 1
                        btn.ellipsize = TextUtils.TruncateAt.END
                        btn.layoutParams = LinearLayout.LayoutParams(
                            0,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            1f
                        ).apply { if (c > 0) marginStart = gap }
                        row.addView(btn)
                    } else {
                        row.addView(View(ctx).apply {
                            layoutParams = LinearLayout.LayoutParams(0, 0, 1f).apply {
                                if (c > 0) marginStart = gap
                            }
                        })
                    }
                }
                addView(row)
            }
        }
    }

    fun addResponsiveRows(
        ctx: Context,
        container: LinearLayout,
        items: List<View>,
        isWide: Boolean,
        topMarginDp: Float = 8f
    ) {
        val gap = ThemeManager.dp(ctx, 8f)
        val topPx = ThemeManager.dp(ctx, topMarginDp)
        if (!isWide || items.size <= 1) {
            items.forEachIndexed { idx, v ->
                v.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = if (idx == 0) topPx else gap }
                container.addView(v)
            }
            return
        }
        items.chunked(2).forEachIndexed { rIdx, pair ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = if (rIdx == 0) topPx else gap }
            }
            pair.forEachIndexed { cIdx, v ->
                v.layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    1f
                ).apply { if (cIdx > 0) marginStart = gap }
                row.addView(v)
            }
            if (pair.size == 1) {
                row.addView(View(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 0, 1f).apply { marginStart = gap }
                })
            }
            container.addView(row)
        }
    }

    fun switchRow(
        ctx: Context,
        title: String,
        sub: String,
        checked: Boolean,
        p: ThemePalette,
        onPendingFocusTag: (String) -> Unit,
        onToggle: (Boolean) -> Unit
    ): View {
        val rowTag = "sw_${title.hashCode()}"
        val row = cardContainer(ctx, p, 14f, isCard = true).apply {
            tag = rowTag
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = ThemeManager.dp(ctx, 8f) }
        }
        val textCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = ThemeManager.dp(ctx, 10f)
            }
        }
        textCol.addView(headingText(ctx, title, p, 13f))
        textCol.addView(mutedText(ctx, sub, p, 11f))
        val sw = SwitchCompat(ctx).apply {
            isChecked = checked
            isFocusable = false
            isFocusableInTouchMode = false
            setOnCheckedChangeListener { _, isChecked ->
                onPendingFocusTag(rowTag)
                onToggle(isChecked)
            }
        }
        row.setOnClickListener { sw.toggle() }
        row.addView(textCol)
        row.addView(sw)
        return row
    }

    fun spinnerRow(
        ctx: Context,
        title: String,
        options: List<String>,
        currentValue: String,
        p: ThemePalette,
        onPendingFocusTag: (String) -> Unit,
        onSelected: (String) -> Unit
    ): View {
        val rowTag = "sp_${title.hashCode()}"
        val maxOptLen = options.maxOfOrNull { it.length } ?: 0
        val isNarrowPhone = ctx.resources.displayMetrics.widthPixels < ThemeManager.dp(ctx, 560f)
        val stackVertically = isNarrowPhone || title.length > 18 || maxOptLen > 16

        val row = cardContainer(ctx, p, 14f, isCard = true).apply {
            orientation = if (stackVertically) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (stackVertically) Gravity.START else Gravity.CENTER_VERTICAL
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = ThemeManager.dp(ctx, 8f) }
        }
        row.addView(
            headingText(ctx, title, p, 13f).apply {
                if (stackVertically) {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = ThemeManager.dp(ctx, 8f) }
                } else {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = ThemeManager.dp(ctx, 12f)
                    }
                }
            }
        )
        val spinner = Spinner(ctx).apply {
            tag = rowTag
            isFocusable = true
            minimumHeight = ThemeManager.dp(ctx, 40f)
            background = ThemeManager.pillDrawable(ctx, p, active = false, radiusDp = 10f, liteRender = p.liteRender)
            setPadding(
                ThemeManager.dp(ctx, 12f),
                ThemeManager.dp(ctx, 8f),
                ThemeManager.dp(ctx, 12f),
                ThemeManager.dp(ctx, 8f)
            )
            layoutParams = if (stackVertically) {
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            } else {
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            adapter = object : ArrayAdapter<String>(ctx, android.R.layout.simple_spinner_item, options) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val v = super.getView(position, convertView, parent) as TextView
                    v.setTextColor(p.textMain)
                    v.textSize = 12.5f
                    v.maxLines = 1
                    v.ellipsize = TextUtils.TruncateAt.END
                    return v
                }

                override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val v = super.getDropDownView(position, convertView, parent) as TextView
                    v.setTextColor(p.textMain)
                    v.setBackgroundColor(if (p.isDark) Color.parseColor("#111827") else Color.WHITE)
                    val padH = ThemeManager.dp(ctx, 14f)
                    val padV = ThemeManager.dp(ctx, 10f)
                    v.setPadding(padH, padV, padH, padV)
                    return v
                }
            }
            val sel = options.indexOfFirst { it == currentValue }.coerceAtLeast(0)
            setSelection(sel, false)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                var initialized = false
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (!initialized) {
                        initialized = true
                        return
                    }
                    onPendingFocusTag(rowTag)
                    onSelected(options[position])
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        row.addView(spinner)
        return row
    }
}

class PlayerSettingsTabController {
    fun render(tc: SettingsTabContext, p: ThemePalette) {
        val ctx = tc.context
        val h = tc.host
        val st = h.getState()
        val s = st.settings
        val isWide = st.resolvedDevice != ResolvedDeviceProfile.MOBILE
        val box = SettingsUiKit.cardContainer(ctx, p)
        box.addView(SettingsUiKit.headingText(ctx, "Cấu Hình Trình Phát Tích Hợp (Media3 ExoPlayer)", p, 15f))

        val qualityOptions = listOf(
            "Nguồn tốt nhất" to "Nguồn tốt nhất (Ưu tiên nét nhất)",
            "Auto" to "Auto (Theo mạng thực tế)",
            "4K 60FPS" to "4K 60FPS",
            "2K HDR" to "2K HDR",
            "1080p Pro" to "1080p Pro"
        )
        val curQualityLabel = qualityOptions.firstOrNull { it.first == s.defaultQuality }?.second
            ?: "Nguồn tốt nhất (Ưu tiên nét nhất)"
        val spinners = listOf(
            SettingsUiKit.spinnerRow(ctx, "Chất lượng mặc định", qualityOptions.map { it.second }, curQualityLabel, p, tc.onSetPendingFocusTag) { pickedLabel ->
                val wire = qualityOptions.firstOrNull { it.second == pickedLabel }?.first ?: "Nguồn tốt nhất"
                h.updateSettings { it.copy(defaultQuality = wire) }
                h.showToast("Đã đặt chất lượng mặc định: $pickedLabel")
            },
            SettingsUiKit.spinnerRow(ctx, "Âm thanh / Phụ đề ưu tiên", listOf("Thuyết Minh", "Vietsub"), s.defaultAudio, p, tc.onSetPendingFocusTag) { picked ->
                h.updateSettings { it.copy(defaultAudio = picked) }
                h.showToast("Đã đặt âm thanh ưu tiên: $picked")
            },
            SettingsUiKit.spinnerRow(ctx, "Bước nhảy tua nhanh", listOf("5 giây", "10 giây", "15 giây", "30 giây"), "${s.seekStep} giây", p, tc.onSetPendingFocusTag) { picked ->
                val v = picked.substringBefore(" ").toIntOrNull() ?: 10
                h.updateSettings { it.copy(seekStep = v) }
                h.showToast("Đã đặt bước tua: $v giây")
            },
            SettingsUiKit.spinnerRow(ctx, "Tốc độ phát mặc định", PlayerUtils.SPEED_OPTIONS.map { "${it}x" }, "${s.playbackSpeed}x", p, tc.onSetPendingFocusTag) { picked ->
                val v = picked.removeSuffix("x").toFloatOrNull() ?: 1.0f
                h.updateSettings { it.copy(playbackSpeed = v) }
                h.showToast("Đã đặt tốc độ phát mặc định: ${v}x")
            }
        )
        SettingsUiKit.addResponsiveRows(ctx, box, spinners, isWide)

        val aspectLabels = listOf(
            "16:9" to "Vừa khung (16:9)",
            "cover" to "Lấp đầy (Cover)",
            "stretch" to "Kéo giãn (Stretch)",
            "4:3" to "Tỷ lệ 4:3"
        )
        val curAspectLabel = aspectLabels.firstOrNull { it.first == s.aspectRatio }?.second ?: "Vừa khung (16:9)"
        box.addView(
            SettingsUiKit.spinnerRow(ctx, "Tỷ lệ khung hình mặc định", aspectLabels.map { it.second }, curAspectLabel, p, tc.onSetPendingFocusTag) { pickedLabel ->
                val wire = aspectLabels.firstOrNull { it.second == pickedLabel }?.first ?: "16:9"
                h.updateSettings { it.copy(aspectRatio = wire) }
                h.showToast("Đã đặt tỷ lệ khung hình: $pickedLabel")
            }
        )

        val outroOptions = listOf(15, 20, 25, 30)
        val curOutroLabel = "${s.defaultOutroSec.coerceIn(10, 90)} giây cuối"
        box.addView(
            SettingsUiKit.spinnerRow(
                ctx,
                "Mốc chuyển tập cuối (Bỏ qua Outro)",
                outroOptions.map { "$it giây cuối" },
                curOutroLabel,
                p,
                tc.onSetPendingFocusTag
            ) { picked ->
                val sec = picked.substringBefore(" ").toIntOrNull() ?: 20
                h.updateSettings { it.copy(defaultOutroSec = sec) }
                h.showToast("Đã đặt mốc Outro mặc định: $sec giây cuối")
            }
        )

        val switches = listOf(
            SettingsUiKit.switchRow(ctx, "Tự động bỏ qua Mở đầu (+85s)", "Tự nhảy +85s khi vào đoạn nhạc dạo đầu tập", s.autoSkipIntro, p, tc.onSetPendingFocusTag) { checked ->
                h.updateSettings { it.copy(autoSkipIntro = checked) }
                h.showToast(if (checked) "Đã bật Auto Skip Intro (+85s)" else "Đã tắt Auto Skip Intro")
            },
            SettingsUiKit.switchRow(
                ctx,
                "Tự động bỏ qua Outro (${s.defaultOutroSec}s cuối)",
                "Đếm ngược chuyển tập khi bước vào phần kết/credit cuối tập",
                s.autoSkipOutro,
                p,
                tc.onSetPendingFocusTag
            ) { checked ->
                h.updateSettings { it.copy(autoSkipOutro = checked) }
                h.showToast(if (checked) "Đã bật tự chuyển tập bỏ qua Outro (${s.defaultOutroSec}s cuối)" else "Đã tắt tự bỏ qua Outro")
            },
            SettingsUiKit.switchRow(ctx, "Tự động chuyển tập tiếp theo", "Đếm ngược 5s khi kết thúc tập", s.autoNext, p, tc.onSetPendingFocusTag) { checked ->
                h.updateSettings { it.copy(autoNext = checked) }
                h.showToast(if (checked) "Đã bật tự động chuyển tập tiếp theo" else "Đã tắt tự động chuyển tập")
            },
            SettingsUiKit.switchRow(ctx, "Chế độ Ban Đêm (Night Mode DRC)", "Cân bằng âm lượng tiếng nổ lớn & lời thoại nhỏ khi xem đêm", s.nightModeDrc, p, tc.onSetPendingFocusTag) { checked ->
                h.updateSettings { it.copy(nightModeDrc = checked) }
                h.showToast(if (checked) "Đã bật Chế độ Ban Đêm (DRC)" else "Đã tắt Chế độ Ban Đêm")
            }
        )
        SettingsUiKit.addResponsiveRows(ctx, box, switches, isWide)
        tc.container.addView(box)
    }
}

class SourcesSettingsTabController {
    private var isMeasuringPings = false

    fun render(tc: SettingsTabContext, p: ThemePalette) {
        val ctx = tc.context
        val h = tc.host
        val st = h.getState()

        val listBox = SettingsUiKit.cardContainer(ctx, p)
        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(
            SettingsUiKit.headingText(ctx, "Danh Sách Nguồn Phim (${st.sources.size})", p, 15f).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        headerRow.addView(
            SettingsUiKit.styledButton(ctx, if (isMeasuringPings) "Đang đo..." else "Đo Ping Tất Cả", p, false) {
                if (isMeasuringPings) return@styledButton
                isMeasuringPings = true
                tc.onRefreshUi()
                tc.lifecycleScope.launch {
                    val updated = st.sources.map { src ->
                        async {
                            val ms = HttpClientProvider.measureLatencyMs(src.url)
                            src.copy(ping = if (ms > 0) "${ms}ms" else "Lỗi")
                        }
                    }.awaitAll()
                    isMeasuringPings = false
                    PrefsStore.saveSources(updated)
                    h.refreshSources()
                    h.showToast("Đã cập nhật độ trễ (Ping) cho toàn bộ máy chủ!")
                }
            }
        )
        listBox.addView(headerRow)
        listBox.addView(
            SettingsUiKit.mutedText(
                ctx,
                "Chọn nguồn phát ưu tiên hoặc bật/tắt các máy chủ chính thức được đồng bộ theo thời gian thực.",
                p,
                11.5f
            ).apply {
                setPadding(0, ThemeManager.dp(ctx, 4f), 0, ThemeManager.dp(ctx, 8f))
            }
        )

        for (src in st.sources) {
            val isPreferred = st.settings.preferredSource == src.id
            val isCurrentActive = st.activeSourceId == src.id
            val item = SettingsUiKit.cardContainer(ctx, p, 14f, isCard = true)
            val srcHeader = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val srcTitleCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = ThemeManager.dp(ctx, 8f)
                }
            }
            val roleLabel = if (isPreferred) "Mặc định" else "Chính thức"
            val statusFlag = if (isCurrentActive) " • Đang phát" else ""
            srcTitleCol.addView(SettingsUiKit.headingText(ctx, "${src.name} [$roleLabel$statusFlag]", p, 13.5f))
            val domain = src.url.removePrefix("https://").removePrefix("http://").substringBefore('/')
            srcTitleCol.addView(
                SettingsUiKit.mutedText(ctx, "$domain • ${src.quality} • Ping: ${src.ping}", p, 11.5f).apply {
                    if (src.ping.contains("Lỗi", ignoreCase = true)) {
                        setTextColor(Color.parseColor("#F43F5E"))
                    }
                }
            )
            if (src.desc.isNotBlank()) {
                srcTitleCol.addView(
                    SettingsUiKit.mutedText(ctx, src.desc, p, 10.5f).apply {
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }
                )
            }
            val sw = SwitchCompat(ctx).apply {
                tag = "src_sw_${src.id}"
                isChecked = src.enabled
                text = if (src.enabled) "Bật" else "Tắt"
                setTextColor(p.textMain)
                isFocusable = true
                setOnCheckedChangeListener { _, _ ->
                    tc.onSetPendingFocusTag("src_sw_${src.id}")
                    val res = PrefsStore.toggleSourceEnabled(src.id)
                    if (!res.ok && res.reason != null) {
                        h.showToast(res.reason)
                        tc.onRefreshUi()
                    } else {
                        h.refreshSources()
                        h.showToast("${if (!src.enabled) "Đã bật" else "Đã tắt"} nguồn ${src.name}")
                    }
                }
            }
            srcHeader.addView(srcTitleCol)
            srcHeader.addView(sw)
            item.addView(srcHeader)

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, ThemeManager.dp(ctx, 8f), 0, 0)
            }
            row.addView(
                SettingsUiKit.styledButton(ctx, if (isPreferred) "★ Đang ưu tiên" else "Đặt ưu tiên", p, isPreferred) {
                    tc.onSetPendingFocusTag("src_pref_${src.id}")
                    h.selectSource(src.id)
                }.apply { tag = "src_pref_${src.id}" }
            )
            item.addView(row)
            listBox.addView(item)
        }
        tc.container.addView(listBox)
    }
}

class AppearanceSettingsTabController {
    fun render(tc: SettingsTabContext, p: ThemePalette) {
        val ctx = tc.context
        val h = tc.host
        val st = h.getState()
        val isWide = st.resolvedDevice != ResolvedDeviceProfile.MOBILE

        val devModes = listOf(
            "auto" to "Auto (${DeviceProfileResolver.physicalDeviceLabel(ctx)})",
            "mobile" to "Điện thoại (3 Cột)",
            "tablet" to "Tablet / PC (4 Cột)",
            "tv" to "Smart TV (5 Cột)"
        )
        val curDevLabel = devModes.firstOrNull { it.first == st.settings.deviceMode }?.second ?: devModes.first().second
        val devMenuRow = SettingsUiKit.spinnerRow(ctx, "Lựa chọn thiết bị phù hợp", devModes.map { it.second }, curDevLabel, p, tc.onSetPendingFocusTag) { pickedLabel ->
            val mode = devModes.firstOrNull { it.second == pickedLabel }?.first ?: "auto"
            if (mode != st.settings.deviceMode) {
                h.updateSettings { it.copy(deviceMode = mode) }
                h.showToast("Đã chuyển chế độ thiết bị: $pickedLabel")
            }
        }
        val devBox = SettingsUiKit.cardContainer(ctx, p)
        devBox.addView(devMenuRow)
        tc.container.addView(devBox)

        val themeBox = SettingsUiKit.cardContainer(ctx, p)
        themeBox.addView(SettingsUiKit.headingText(ctx, "Chế Độ Giao Diện (2 Chế Độ)", p, 15f))
        themeBox.addView(
            SettingsUiKit.mutedText(
                ctx,
                "Chọn 1 trong 2 chế độ: 1. Sáng dịu Ngọc Trai hoặc 2. Hoàng Hôn Đêm dịu mắt (kính trong suốt 52%).",
                p
            )
        )

        val themeButtons = ThemePreset.entries.map { preset ->
            val active = if (preset == ThemePreset.DARK) p.isDark else !p.isDark
            val tagStr = "theme_${preset.wireValue}"
            val iconPrefix = if (preset == ThemePreset.DARK) "🌙 " else "☀ "
            SettingsUiKit.styledButton(
                ctx,
                if (active) "$iconPrefix${preset.displayName} ✓" else "$iconPrefix${preset.displayName} — ${preset.desc}",
                p,
                active
            ) {
                tc.onSetPendingFocusTag(tagStr)
                h.updateSettings { cur ->
                    val nextDarkMode = if (preset == ThemePreset.DARK) {
                        DarkModePreference.DARK.wireValue
                    } else {
                        DarkModePreference.LIGHT.wireValue
                    }
                    cur.copy(theme = preset.wireValue, darkMode = nextDarkMode)
                }
                h.showToast("Đã chuyển giao diện: ${preset.displayName}")
            }.apply { tag = tagStr }
        }
        themeBox.addView(SettingsUiKit.buttonGrid(ctx, themeButtons, columns = if (isWide) 2 else 1, topMarginDp = 10f))

        val isLowRam = DeviceProfileResolver.isLowRamDevice(ctx)
        val liteHint = if (isLowRam) {
            "Tự bật trên TV Box RAM <= 2.5 GB để cuộn mượt"
        } else {
            "Giảm tải hiệu ứng thu phóng & hoạt ảnh trên máy cấu hình thấp"
        }
        themeBox.addView(
            SettingsUiKit.switchRow(ctx, "🚀 Siêu tối ưu TV Box (Reduced Motion)", liteHint, st.settings.reducedMotion || isLowRam, p, tc.onSetPendingFocusTag) { checked ->
                h.updateSettings { it.copy(reducedMotion = checked) }
                h.showToast(if (checked) "Đã bật chế độ Siêu tối ưu Reduced Motion" else "Đã tắt Reduced Motion")
            }
        )
        tc.container.addView(themeBox)
    }
}

class BackupSettingsTabController {
    fun render(tc: SettingsTabContext, p: ThemePalette) {
        val ctx = tc.context
        val h = tc.host
        val st = h.getState()
        val cacheBytes = AppCacheCleanupManager.getTotalCacheSizeBytes(ctx)
        val offlineBytes = st.offlineEpisodes.values.sumOf { it.approxBytes }
        val cacheMb = String.format(Locale.US, "%.1f MB", cacheBytes / (1024.0 * 1024.0))
        val offlineMb = String.format(Locale.US, "%.1f MB", offlineBytes / (1024.0 * 1024.0))

        val isWide = st.resolvedDevice != ResolvedDeviceProfile.MOBILE
        val infoBox = SettingsUiKit.cardContainer(ctx, p)
        val hwCap = DeviceProfileResolver.detectVideoDecoderCapability()
        infoBox.addView(SettingsUiKit.headingText(ctx, "Thông Tin Gói APK Native (v${BuildConfig.VERSION_NAME})", p, 15f))
        infoBox.addView(
            SettingsUiKit.mutedText(
                ctx,
                "• Package: ${BuildConfig.APPLICATION_ID} (build ${BuildConfig.VERSION_CODE}) • Min SDK 23 → Target SDK 35\n" +
                    "• Media3 ExoPlayer 1.5.1 (ClosestSync + SimpleCache) • Giải mã video: ${hwCap.summaryLabel}\n" +
                    "• Bộ nhớ đệm tạm (HLS/HTTP/Ảnh): $cacheMb • Offline: ${st.offlineEpisodes.size} tập ($offlineMb)",
                p,
                12f
            )
        )
        val diagResultTv = SettingsUiKit.mutedText(ctx, "Nhấn kiểm tra để đo kết nối trực tiếp tới các nguồn phim hiện tại", p, 11f).apply {
            setPadding(0, ThemeManager.dp(ctx, 8f), 0, 0)
        }
        val diagButtons = listOf(
            SettingsUiKit.styledButton(ctx, "Kiểm tra hệ thống", p, true) {
                diagResultTv.text = "Đang kiểm tra kết nối các nguồn phim..."
                tc.lifecycleScope.launch {
                    val enabled = st.sources.filter { it.enabled }
                    val results = enabled.map { src ->
                        async {
                            val ms = HttpClientProvider.measureLatencyMs(src.url)
                            src.name to ms
                        }
                    }.awaitAll()
                    val summary = results.joinToString(" • ") { (name, ms) ->
                        if (ms > 0) "$name: ${ms}ms" else "$name: Lỗi"
                    }
                    diagResultTv.text = "✓ v${BuildConfig.VERSION_NAME} sẵn sàng • $summary"
                    diagResultTv.setTextColor(Color.parseColor("#10B981"))
                    h.showToast("Kiểm tra hoàn tất: $summary")
                }
            },
            SettingsUiKit.styledButton(ctx, "Dọn Cache ($cacheMb)", p, false) {
                tc.lifecycleScope.launch {
                    AppCacheCleanupManager.clearRamCaches(ctx)
                    val ok = withContext(Dispatchers.IO) {
                        AppCacheCleanupManager.clearDiskCachesBlocking(ctx, keepPendingUpdateApk = false)
                    }
                    h.showToast(if (ok) "Đã dọn sạch toàn bộ Cache & bộ nhớ đệm!" else "Không thể dọn cache")
                    tc.onRefreshUi()
                }
            },
            SettingsUiKit.styledButton(ctx, "Kiểm tra cập nhật", p, true) {
                h.checkAppUpdate(manual = true)
            }
        )
        infoBox.addView(SettingsUiKit.buttonGrid(ctx, diagButtons, columns = if (isWide) 3 else 2, topMarginDp = 10f))
        infoBox.addView(diagResultTv)
        val updateSub = "Tự kiểm tra & tải phiên bản mới nhất trên GitHub khi mở app"
        SettingsUiKit.addResponsiveRows(
            ctx,
            infoBox,
            listOf(
                SettingsUiKit.switchRow(
                    ctx,
                    "Auto xóa Cache khi thoát App",
                    "Tự động giải phóng bộ nhớ đệm HLS, HTTP, ảnh Glide & cache tạm mỗi khi thoát app",
                    st.settings.autoClearCacheOnExit,
                    p,
                    tc.onSetPendingFocusTag
                ) { checked ->
                    h.updateSettings { it.copy(autoClearCacheOnExit = checked) }
                    AppCacheCleanupManager.markSessionActive(ctx, checked)
                    AppExitCleanupService.syncState(ctx, checked)
                    h.showToast(if (checked) "Đã bật tự xóa Cache khi thoát App" else "Đã tắt tự xóa Cache khi thoát App")
                },
                SettingsUiKit.switchRow(ctx, "Auto Update App khi có bản mới", updateSub, st.settings.autoUpdateApp, p, tc.onSetPendingFocusTag) { checked ->
                    h.updateSettings { it.copy(autoUpdateApp = checked) }
                    h.showToast(if (checked) "Đã bật Auto Update App khi có phiên bản mới" else "Đã tắt Auto Update App")
                }
            ),
            isWide
        )
        tc.container.addView(infoBox)

        val backupBox = SettingsUiKit.cardContainer(ctx, p)
        backupBox.addView(SettingsUiKit.headingText(ctx, "Sao Lưu, Khôi Phục & Đặt Lại", p, 15f))
        backupBox.addView(SettingsUiKit.mutedText(ctx, "Bao gồm Lịch sử xem (${st.watchHistory.size}), Yêu thích (${st.favorites.size}) & Cài đặt", p))
        val backupButtons = listOf(
            SettingsUiKit.styledButton(ctx, "Xuất JSON", p, true) { tc.onLaunchExportJson("hoathinh3d_backup.json") },
            SettingsUiKit.styledButton(ctx, "Nhập JSON", p, false) { tc.onLaunchImportJson() },
            SettingsUiKit.styledButton(ctx, "Mặc định", p, false) {
                AlertDialog.Builder(ctx)
                    .setTitle("Đặt lại cài đặt mặc định?")
                    .setMessage("Khôi phục giao diện, trình phát và tiện ích về mặc định (giữ nguyên Lịch sử và Yêu thích).")
                    .setNegativeButton("Hủy", null)
                    .setPositiveButton("Đặt lại") { _, _ ->
                        PrefsStore.resetSettingsToDefaults()
                        h.reloadAllPersistedState()
                        h.showToast("Đã khôi phục cài đặt mặc định!")
                    }
                    .show()
            }
        )
        backupBox.addView(SettingsUiKit.buttonGrid(ctx, backupButtons, columns = if (isWide) 3 else 2, topMarginDp = 10f))

        val syncBox = SettingsUiKit.cardContainer(ctx, p)
        syncBox.addView(SettingsUiKit.headingText(ctx, "Đồng Bộ Nhanh Điện Thoại ↔ Android TV", p, 15f))
        syncBox.addView(
            SettingsUiKit.mutedText(
                ctx,
                "Chuyển toàn bộ Lịch sử xem, Tập đã xem, Yêu thích & Cài đặt qua Wi-Fi gia đình (LAN) hoặc Mã đồng bộ gọn nhẹ trong 1 giây.",
                p
            )
        )
        val syncButtons = listOf(
            SettingsUiKit.styledButton(ctx, "Phát đồng bộ LAN", p, true) {
                val session = LanSyncManager.startLanSyncServer()
                if (session == null) {
                    h.showToast("Hãy kết nối Wi-Fi để bật phát đồng bộ LAN!")
                    return@styledButton
                }
                AlertDialog.Builder(ctx)
                    .setTitle("Đang phát đồng bộ qua Wi-Fi LAN")
                    .setMessage(
                        "Trên thiết bị thứ 2 (Android TV / Điện thoại cùng Wi-Fi), vào Cài đặt → 5. Cập nhật & Sao lưu → 'Nhận đồng bộ LAN' và nhập:\n\n" +
                            "• Địa chỉ: ${session.url.substringBefore("/sync").removePrefix("http://")}\n" +
                            "• Mã PIN: ${session.pin}\n\n" +
                            "(Giữ hộp thoại này mở cho đến khi TV báo nhận thành công)"
                    )
                    .setPositiveButton("Dừng phát") { _, _ ->
                        LanSyncManager.stopLanSyncServer()
                        h.showToast("Đã tắt máy chủ đồng bộ LAN")
                    }
                    .setOnDismissListener { LanSyncManager.stopLanSyncServer() }
                    .show()
            },
            SettingsUiKit.styledButton(ctx, "Nhận đồng bộ LAN", p, false) {
                val box = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    val pad = ThemeManager.dp(ctx, 16f)
                    setPadding(pad, pad, pad, pad)
                }
                val peersTitle = SettingsUiKit.mutedText(ctx, "Đang tự tìm thiết bị đang phát trên Wi-Fi LAN...", p, 12f)
                val peersContainer = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, ThemeManager.dp(ctx, 6f), 0, ThemeManager.dp(ctx, 8f))
                }
                val hostInput = EditText(ctx).apply { hint = "IP:Cổng (VD: 192.168.1.15:8765)" }
                val pinInput = EditText(ctx).apply {
                    hint = "Mã PIN 4 số (VD: 4821)"
                    inputType = InputType.TYPE_CLASS_NUMBER
                }
                box.addView(peersTitle)
                box.addView(peersContainer)
                box.addView(hostInput)
                box.addView(pinInput)
                val dialog = AlertDialog.Builder(ctx)
                    .setTitle("Nhận dữ liệu từ thiết bị LAN")
                    .setView(box)
                    .setNegativeButton("Hủy", null)
                    .setPositiveButton("Đồng bộ ngay") { _, _ ->
                        val addr = hostInput.text.toString()
                        val pin = pinInput.text.toString()
                        tc.lifecycleScope.launch {
                            val ok = LanSyncManager.pullAndImportFromLan(addr, pin)
                            if (ok) {
                                h.reloadAllPersistedState()
                                h.showToast("Đồng bộ LAN thành công!")
                                tc.onRefreshUi()
                            } else {
                                h.showToast("Không kết nối được hoặc sai mã PIN!")
                            }
                        }
                    }
                    .show()
                val scanJob = tc.lifecycleScope.launch {
                    val peers = LanSyncManager.discoverLanPeers(2200L)
                    if (!dialog.isShowing) return@launch
                    peersContainer.removeAllViews()
                    if (peers.isEmpty()) {
                        peersTitle.text = "Không thấy thiết bị tự phát. Nhập thủ công IP:Cổng & PIN bên dưới:"
                    } else {
                        peersTitle.text = "Chạm để chọn thiết bị LAN (${peers.size}):"
                        for (peer in peers) {
                            val addr = "${peer.ip}:${peer.port}"
                            peersContainer.addView(
                                SettingsUiKit.styledButton(ctx, "📱 ${peer.deviceName} • $addr", p, true) {
                                    hostInput.setText(addr)
                                    pinInput.requestFocus()
                                }.apply {
                                    layoutParams = LinearLayout.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.WRAP_CONTENT
                                    ).apply { topMargin = ThemeManager.dp(ctx, 4f) }
                                }
                            )
                        }
                    }
                }
                dialog.setOnDismissListener { scanJob.cancel() }
            },
            SettingsUiKit.styledButton(ctx, "Tạo & Copy Mã", p, false) {
                val code = PrefsStore.exportCompactSyncCode()
                val copied = runCatching {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("HH3D Sync Code", code))
                        true
                    } else false
                }.getOrDefault(false)
                if (copied) {
                    h.showToast("Đã sao chép Mã Đồng Bộ (${code.length} ký tự)!")
                } else {
                    h.showToast("Đã tạo Mã Đồng Bộ (${code.length} ký tự)!")
                }
                val isTv = st.resolvedDevice == ResolvedDeviceProfile.TV
                val box = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    val pad = ThemeManager.dp(ctx, 16f)
                    setPadding(pad, pad, pad, ThemeManager.dp(ctx, 8f))
                }
                box.addView(
                    TextView(ctx).apply {
                        text = "${if (copied) "Đã tự động sao chép vào bộ nhớ tạm." else "Hãy sao chép hoặc chia sẻ mã dưới đây:"}\n" +
                            "Gồm ${st.watchHistory.size} lịch sử • ${st.favorites.size} yêu thích • ${code.length} ký tự"
                        textSize = 12f
                        setTextColor(Color.parseColor("#475569"))
                    }
                )
                val dialogBoxBg = GradientDrawable().apply {
                    cornerRadius = ThemeManager.dp(ctx, 10f).toFloat()
                    setColor(Color.parseColor("#0F172A"))
                    setStroke(ThemeManager.dp(ctx, 1f).coerceAtLeast(1), p.accentFrom)
                }
                val codePreview = EditText(ctx).apply {
                    setText(code)
                    minLines = 3
                    maxLines = 6
                    textSize = 11.5f
                    setTextIsSelectable(!isTv)
                    keyListener = null
                    isFocusable = !isTv
                    background = dialogBoxBg
                    val ep = ThemeManager.dp(ctx, 10f)
                    setPadding(ep, ep, ep, ep)
                    setTextColor(Color.parseColor("#F8FAFC"))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = ThemeManager.dp(ctx, 8f) }
                }
                box.addView(codePreview)
                val dialog = AlertDialog.Builder(ctx)
                    .setTitle("Mã Đồng Bộ Dữ Liệu")
                    .setView(box)
                    .setNegativeButton("Đóng", null)
                    .setNeutralButton("Chia sẻ mã") { _, _ ->
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, "[HoatHinh3D] Mã đồng bộ dữ liệu")
                            putExtra(Intent.EXTRA_TEXT, code)
                        }
                        runCatching {
                            tc.onStartActivity(Intent.createChooser(shareIntent, "Chia sẻ Mã Đồng Bộ"))
                        }.onFailure {
                            h.showToast("Không mở được hộp thoại chia sẻ, hãy bấm Copy lại!")
                        }
                    }
                    .setPositiveButton("Copy lại") { _, _ ->
                        val okCopy = runCatching {
                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            cm?.setPrimaryClip(ClipData.newPlainText("HH3D Sync Code", code))
                            cm != null
                        }.getOrDefault(false)
                        h.showToast(if (okCopy) "Đã copy Mã Đồng Bộ (${code.length} ký tự)!" else "Không truy cập được Clipboard!")
                    }
                    .show()
                if (isTv) {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
                }
            },
            SettingsUiKit.styledButton(ctx, "Nhập Mã Đồng Bộ", p, false) {
                fun readClipboardText(): String = runCatching {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    val clip = cm?.primaryClip
                    if (clip != null && clip.itemCount > 0) {
                        clip.getItemAt(0).coerceToText(ctx)?.toString().orEmpty()
                    } else ""
                }.getOrDefault("")

                val isTv = st.resolvedDevice == ResolvedDeviceProfile.TV
                val box = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    val pad = ThemeManager.dp(ctx, 16f)
                    setPadding(pad, pad, pad, ThemeManager.dp(ctx, 8f))
                }
                box.addView(
                    TextView(ctx).apply {
                        text = "Dán mã HH3D1:... (có thể dán nguyên đoạn tin nhắn/email chứa mã) để khôi phục dữ liệu:"
                        textSize = 12f
                        setTextColor(Color.parseColor("#475569"))
                    }
                )
                val inputBoxBg = GradientDrawable().apply {
                    cornerRadius = ThemeManager.dp(ctx, 10f).toFloat()
                    setColor(Color.parseColor("#0F172A"))
                    setStroke(ThemeManager.dp(ctx, 1f).coerceAtLeast(1), p.accentFrom)
                }
                val input = EditText(ctx).apply {
                    hint = "Dán mã HH3D1:... vào đây"
                    minLines = 3
                    maxLines = 6
                    textSize = 12f
                    gravity = Gravity.TOP or Gravity.START
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    isFocusable = true
                    background = inputBoxBg
                    val ep = ThemeManager.dp(ctx, 10f)
                    setPadding(ep, ep, ep, ep)
                    setTextColor(Color.parseColor("#F8FAFC"))
                    setHintTextColor(Color.parseColor("#94A3B8"))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = ThemeManager.dp(ctx, 8f) }
                }
                val initialClip = readClipboardText().trim()
                val hasPrefill = initialClip.contains("HH3D1:", ignoreCase = true) || initialClip.startsWith("{")
                if (hasPrefill) {
                    input.setText(initialClip)
                    input.setSelection(initialClip.length)
                }
                val pasteBtn = SettingsUiKit.styledButton(ctx, "Dán từ Clipboard", p, true) {
                    val clipText = readClipboardText().trim()
                    if (clipText.isBlank()) {
                        h.showToast("Clipboard đang trống!")
                    } else {
                        input.setText(clipText)
                        input.setSelection(clipText.length)
                        h.showToast("Đã dán nội dung từ Clipboard (${clipText.length} ký tự)")
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = ThemeManager.dp(ctx, 8f) }
                }
                box.addView(input)
                box.addView(pasteBtn)

                val dialog = AlertDialog.Builder(ctx)
                    .setTitle("Nhập Mã Đồng Bộ")
                    .setView(box)
                    .setNegativeButton("Hủy", null)
                    .setPositiveButton("Khôi phục", null)
                    .create()
                dialog.show()
                if (isTv) {
                    if (hasPrefill) {
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
                    } else {
                        pasteBtn.requestFocus()
                    }
                }
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                    val raw = input.text.toString()
                    if (raw.isBlank()) {
                        h.showToast("Vui lòng dán mã đồng bộ HH3D1:...!")
                        return@setOnClickListener
                    }
                    val ok = PrefsStore.importCompactSyncCode(raw)
                    if (ok) {
                        dialog.dismiss()
                        h.reloadAllPersistedState()
                        h.showToast("Đã nhập dữ liệu từ Mã Đồng Bộ thành công!")
                        tc.onRefreshUi()
                    } else {
                        h.showToast("Mã đồng bộ không hợp lệ hoặc bị thiếu ký tự!")
                    }
                }
            }
        )
        syncBox.addView(SettingsUiKit.buttonGrid(ctx, syncButtons, columns = if (isWide) 4 else 2, topMarginDp = 10f))

        val emailSyncCard = SettingsUiKit.cardContainer(ctx, p, 14f, isCard = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = ThemeManager.dp(ctx, 10f) }
        }
        val user = st.user
        val snapStats = PrefsStore.getCloudSnapshotStats()
        val lastTs = user?.lastSync ?: snapStats?.timestamp?.takeIf { it > 0L }
        val syncStr = if (lastTs != null) DateFormat.format("HH:mm dd/MM", Date(lastTs)).toString() else "Chưa sao lưu"
        val snapDesc = if (snapStats != null) {
            "Bản lưu gần nhất ($syncStr): ${snapStats.historyCount} lịch sử • ${snapStats.favoritesCount} yêu thích"
        } else {
            "Chưa có bản sao lưu Email nào"
        }
        emailSyncCard.addView(SettingsUiKit.headingText(ctx, "📧 Đồng Bộ Qua Tài Khoản Email", p, 14f))
        emailSyncCard.addView(
            SettingsUiKit.mutedText(
                ctx,
                if (user != null) {
                    "${user.name} (${user.email})\n$snapDesc"
                } else {
                    "Liên kết Email để sao lưu, gửi mã đồng bộ qua Email & khôi phục dữ liệu giữa Điện thoại và TV"
                },
                p,
                11f
            )
        )
        val emailButtons = if (user != null) {
            listOf(
                SettingsUiKit.styledButton(ctx, "☁ Sao lưu Email", p, true) {
                    tc.onSyncCloudNow()
                    tc.onRefreshUi()
                },
                SettingsUiKit.styledButton(ctx, "✉ Gửi mã qua Email", p, false) {
                    val code = PrefsStore.exportCompactSyncCode()
                    runCatching {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("HH3D Email Sync Code", code))
                    }
                    val mailIntent = Intent(Intent.ACTION_SENDTO).apply {
                        data = Uri.parse("mailto:${Uri.encode(user.email)}")
                        putExtra(Intent.EXTRA_SUBJECT, "[HoatHinh3D] Mã đồng bộ dữ liệu (${user.email})")
                        putExtra(
                            Intent.EXTRA_TEXT,
                            "Tài khoản: ${user.name} (${user.email})\n" +
                                "Dữ liệu: ${st.watchHistory.size} lịch sử, ${st.favorites.size} yêu thích.\n" +
                                "Dán mã sau vào HoatHinh3D -> Cài đặt -> 5. Cập nhật & Sao lưu -> Nhập Mã Đồng Bộ:\n\n$code"
                        )
                    }
                    runCatching { tc.onStartActivity(mailIntent) }
                        .onFailure {
                            h.showToast("Đã copy mã đồng bộ cho ${user.email} (${code.length} ký tự)!")
                        }
                },
                SettingsUiKit.styledButton(ctx, "📥 Khôi phục", p, false) {
                    val ok = PrefsStore.restoreCloudSnapshot()
                    if (!ok) {
                        h.showToast("Chưa có bản sao lưu Email nào trên máy!")
                    } else {
                        h.reloadAllPersistedState()
                        h.showToast("Đã khôi phục dữ liệu đồng bộ cho ${user.email}!")
                        tc.onRefreshUi()
                    }
                },
                SettingsUiKit.styledButton(ctx, "✏ Đổi Email", p, false) { h.openGoogleLoginDialog() },
                SettingsUiKit.styledButton(ctx, "Ngắt liên kết", p, false) {
                    h.updateUser(null)
                    h.showToast("Đã ngắt liên kết Email đồng bộ")
                }
            )
        } else {
            buildList {
                add(SettingsUiKit.styledButton(ctx, "📧 Liên kết Email đồng bộ", p, true) { h.openGoogleLoginDialog() })
                if (snapStats != null) {
                    add(
                        SettingsUiKit.styledButton(ctx, "📥 Khôi phục bản lưu", p, false) {
                            if (PrefsStore.restoreCloudSnapshot()) {
                                h.reloadAllPersistedState()
                                h.showToast("Đã khôi phục bản sao lưu!")
                                tc.onRefreshUi()
                            }
                        }
                    )
                }
            }
        }
        emailSyncCard.addView(SettingsUiKit.buttonGrid(ctx, emailButtons, columns = if (isWide) 3 else 2, topMarginDp = 10f))
        emailSyncCard.addView(
            SettingsUiKit.switchRow(
                ctx,
                "Tự động sao lưu qua Email",
                "Tự lưu snapshot mỗi khi đổi cài đặt, yêu thích hoặc nguồn phim",
                st.settings.cloudAutoSync,
                p,
                tc.onSetPendingFocusTag
            ) { checked ->
                h.updateSettings { it.copy(cloudAutoSync = checked) }
                h.showToast(if (checked) "Đã bật tự động sao lưu Email" else "Đã tắt tự động sao lưu Email")
            }
        )
        syncBox.addView(emailSyncCard)

        tc.container.addView(backupBox)
        tc.container.addView(syncBox)

        val communityBox = SettingsUiKit.cardContainer(ctx, p)
        communityBox.addView(SettingsUiKit.headingText(ctx, "Thông Tin, Miễn Trừ Trách Nhiệm & Hỗ Trợ", p, 15f))
        val domainsSummary = "YanHH3D Now: ${YanHh3dNowScraper.YAN_NOW_BASE} • YanHH3D VIP: ${YanHh3dScraper.YAN_BASE}"
        communityBox.addView(
            SettingsUiKit.mutedText(
                ctx,
                "• Ứng dụng: Hoạt Hình 3D • Phiên bản v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})\n" +
                    "• Tên miền nguồn đang hoạt động: $domainsSummary\n" +
                    "• Miễn trừ trách nhiệm: Ứng dụng chỉ là trình tổng hợp liên kết và trình phát công khai từ các website bên thứ ba. Toàn bộ video/hình ảnh thuộc quyền quản lý của máy chủ nguồn gốc; ứng dụng không lưu trữ hay phân phối nội dung trên máy chủ riêng.",
                p,
                11.5f
            )
        )
        val supportIssueUrl = "https://github.com/${AppUpdateChecker.OFFICIAL_GITHUB_REPO}/issues"
        val supportButtons = listOf(
            SettingsUiKit.styledButton(ctx, "Đồng bộ tên miền", p, true) {
                h.syncRemoteDomainsManual()
            },
            SettingsUiKit.styledButton(ctx, "Sao chép nhật ký lỗi", p, false) {
                val activeSrcs = st.sources.filter { it.enabled }.joinToString(", ") { "${it.id}=${it.url}" }
                val report = buildString {
                    appendLine("HoatHinh3D v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})")
                    appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} | API ${Build.VERSION.SDK_INT} | ${st.resolvedDevice}")
                    appendLine("Active Sources: $activeSrcs")
                    val logs = AppDiagnostics.dump().trim()
                    appendLine("--- Diagnostics ---")
                    appendLine(if (logs.isBlank()) "(Không có lỗi được ghi nhận)" else logs)
                }
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("HH3D Diagnostics", report))
                h.showToast("Đã sao chép nhật ký lỗi an toàn vào Clipboard!")
            },
            SettingsUiKit.styledButton(ctx, "Hỗ trợ / Báo lỗi", p, false) {
                val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(supportIssueUrl))
                runCatching { tc.onStartActivity(viewIntent) }
                    .onFailure {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("HH3D Support URL", supportIssueUrl))
                        h.showToast("Đã sao chép link hỗ trợ: $supportIssueUrl")
                    }
            }
        )
        communityBox.addView(SettingsUiKit.buttonGrid(ctx, supportButtons, columns = if (isWide) 3 else 2, topMarginDp = 10f))
        tc.container.addView(communityBox)
    }
}

class ExtensionsSettingsTabController {
    fun render(tc: SettingsTabContext, p: ThemePalette) {
        val ctx = tc.context
        val h = tc.host
        val st = h.getState()
        val ext = st.settings.extensions
        val isWide = st.resolvedDevice != ResolvedDeviceProfile.MOBILE
        val box = SettingsUiKit.cardContainer(ctx, p)
        box.addView(SettingsUiKit.headingText(ctx, "Kho Tiện Ích Mở Rộng (Plugins)", p, 15f))

        val hdrSub = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            "Tăng cường tương phản & bão hòa màu RenderEffect trên ExoPlayer (Android 12+)"
        } else {
            "Tăng cường độ nét rạp phim qua tương phản viền (RenderEffect đầy đủ từ Android 12+)"
        }
        SettingsUiKit.addResponsiveRows(
            ctx,
            box,
            listOf(
                SettingsUiKit.switchRow(ctx, "AdBlock Shield Pro (Chặn Popup)", "Lọc sạch banner, tracker & chuyển hướng khi trích xuất luồng", ext.adblock, p, tc.onSetPendingFocusTag) { c ->
                    h.updateSettings { it.copy(extensions = it.extensions.copy(adblock = c)) }
                    h.showToast(if (c) "Đã kích hoạt AdBlock Shield Pro" else "Đã tắt AdBlock Shield Pro")
                },
                SettingsUiKit.switchRow(ctx, "AI HDR Upscale (Tăng Nét 3D)", hdrSub, ext.aiUpscale, p, tc.onSetPendingFocusTag) { c ->
                    h.updateSettings { it.copy(extensions = it.extensions.copy(aiUpscale = c)) }
                    h.showToast(if (c) "Đã kích hoạt AI HDR Upscale trên trình phát" else "Đã tắt AI HDR Upscale")
                },
                SettingsUiKit.switchRow(ctx, "Phụ Đề Song Ngữ Việt - Trung", "Bật track phụ đề nhúng & hiển thị thanh song ngữ", ext.bilingualSub, p, tc.onSetPendingFocusTag) { c ->
                    h.updateSettings { it.copy(bilingualSub = c, extensions = it.extensions.copy(bilingualSub = c)) }
                    h.showToast(if (c) "Đã bật phụ đề song ngữ Việt - Trung" else "Đã tắt phụ đề song ngữ")
                }
            ),
            isWide
        )
        tc.container.addView(box)

        val dubBox = SettingsUiKit.cardContainer(ctx, p)
        dubBox.addView(SettingsUiKit.headingText(ctx, "Thuyết Minh & Dịch Tiếng Việt AI (Thời Gian Thực)", p, 15f))
        dubBox.addView(
            SettingsUiKit.mutedText(
                ctx,
                "Tầng 1: Đọc & dịch phụ đề .srt/.vtt ngay trên app • Tầng 2: Kết nối AI Dub Worker (FastAPI + ffmpeg + Whisper + LLM + Edge-TTS) để dịch trực tiếp phim Hardsub/Raw.",
                p,
                11.5f
            )
        )
        dubBox.addView(
            SettingsUiKit.switchRow(
                ctx,
                "Bật Thuyết minh AI cho tập Vietsub / Raw",
                "Chỉ tự động kích hoạt ở tập chỉ có Vietsub / bản Raw (tự nhường server Thuyết Minh thật)",
                ext.aiDubEnabled,
                p,
                tc.onSetPendingFocusTag
            ) { checked ->
                h.updateSettings { it.copy(extensions = it.extensions.copy(aiDubEnabled = checked)) }
                h.showToast(if (checked) "Đã bật Thuyết minh AI cho tập Vietsub / Raw" else "Đã tắt Thuyết minh AI mặc định")
            }
        )

        val voiceRow = listOf(
            SettingsUiKit.styledButton(ctx, "Giọng Nữ (Hoài My)", p, ext.aiDubVoice != "male") {
                h.updateSettings { it.copy(extensions = it.extensions.copy(aiDubVoice = "female")) }
                h.showToast("Đã chọn giọng AI Nữ truyền cảm")
            },
            SettingsUiKit.styledButton(ctx, "Giọng Nam (Nam Minh)", p, ext.aiDubVoice == "male") {
                h.updateSettings { it.copy(extensions = it.extensions.copy(aiDubVoice = "male")) }
                h.showToast("Đã chọn giọng AI Nam trầm ấm")
            }
        )
        dubBox.addView(SettingsUiKit.buttonGrid(ctx, voiceRow, columns = 2, topMarginDp = 8f))

        dubBox.addView(
            SettingsUiKit.mutedText(ctx, "Âm lượng nền phim khi giọng Việt đọc (${ext.aiDubBgVolume}%):", p, 11.5f).apply {
                setPadding(0, ThemeManager.dp(ctx, 10f), 0, 0)
            }
        )
        val duckButtons = listOf(15, 25, 40, 60).map { pct ->
            SettingsUiKit.styledButton(ctx, "${pct}%", p, ext.aiDubBgVolume == pct) {
                h.updateSettings { it.copy(extensions = it.extensions.copy(aiDubBgVolume = pct)) }
                h.showToast("Âm nền khi thuyết minh: ${pct}%")
            }
        }
        dubBox.addView(SettingsUiKit.buttonGrid(ctx, duckButtons, columns = 4, topMarginDp = 6f))

        val workerSummary = buildString {
            append("• AI Worker: ")
            append(if (ext.aiDubWorkerUrl.isBlank()) "Chưa cấu hình (chỉ chạy Tầng 1 từ phụ đề)" else ext.aiDubWorkerUrl)
            append("\n• Whisper Key: ")
            append(if (ext.aiDubWhisperApiKey.isBlank()) "Dùng trên Worker / Chưa nhập" else "Đã lưu (${ext.aiDubWhisperApiKey.take(6)}...)")
            append(" • LLM Key: ")
            append(if (ext.aiDubLlmApiKey.isBlank()) "Dùng trên Worker / Chưa nhập" else "Đã lưu (${ext.aiDubLlmApiKey.take(6)}...)")
        }
        dubBox.addView(
            SettingsUiKit.mutedText(ctx, workerSummary, p, 11f).apply {
                setPadding(0, ThemeManager.dp(ctx, 10f), 0, 0)
            }
        )
        dubBox.addView(
            SettingsUiKit.styledButton(ctx, "Cấu hình AI Worker & API Key", p, true) {
                val isTv = st.resolvedDevice == ResolvedDeviceProfile.TV
                val dlgBox = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    val pad = ThemeManager.dp(ctx, 16f)
                    setPadding(pad, pad, pad, ThemeManager.dp(ctx, 8f))
                }
                fun mkInput(hintTxt: String, curVal: String, isSecret: Boolean = false): EditText {
                    val bg = GradientDrawable().apply {
                        cornerRadius = ThemeManager.dp(ctx, 10f).toFloat()
                        setColor(Color.parseColor("#0F172A"))
                        setStroke(ThemeManager.dp(ctx, 1f).coerceAtLeast(1), p.accentFrom)
                    }
                    return EditText(ctx).apply {
                        hint = hintTxt
                        setText(curVal)
                        setTextColor(Color.parseColor("#F8FAFC"))
                        setHintTextColor(Color.parseColor("#94A3B8"))
                        textSize = 12f
                        isSingleLine = true
                        if (isSecret) {
                            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                        }
                        background = bg
                        val ep = ThemeManager.dp(ctx, 10f)
                        setPadding(ep, ep, ep, ep)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = ThemeManager.dp(ctx, 8f) }
                    }
                }

                dlgBox.addView(TextView(ctx).apply {
                    text = "Nhập URL FastAPI Worker (Tầng 2 cho phim Hardsub/Raw) và/hoặc API Key riêng của bạn (tùy chọn):"
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#475569"))
                })
                val workerUrlInput = mkInput("URL Worker (vd: http://192.168.1.10:8088)", ext.aiDubWorkerUrl)
                val whisperKeyInput = mkInput("Whisper API Key (gsk_... / sk-... - tùy chọn)", ext.aiDubWhisperApiKey, isSecret = true)
                val llmKeyInput = mkInput("LLM API Key (AIza... / gsk_... / sk-...)", ext.aiDubLlmApiKey, isSecret = true)
                val llmModelInput = mkInput("Model LLM (vd: gemini-2.0-flash - để trống tự chọn)", ext.aiDubLlmModel)
                val healthStatusTv = TextView(ctx).apply {
                    text = ""
                    textSize = 11.5f
                    setTextColor(Color.parseColor("#0EA5E9"))
                    setPadding(0, ThemeManager.dp(ctx, 6f), 0, 0)
                    visibility = View.GONE
                }
                val testBtn = SettingsUiKit.styledButton(ctx, "Kiểm tra kết nối Worker", p, false) {
                    val urlNow = workerUrlInput.text.toString()
                    healthStatusTv.visibility = View.VISIBLE
                    healthStatusTv.text = "Đang kiểm tra /health..."
                    healthStatusTv.setTextColor(Color.parseColor("#0EA5E9"))
                    tc.lifecycleScope.launch {
                        val stHealth = AiDubWorkerClient.checkHealth(urlNow)
                        healthStatusTv.text = stHealth.message
                        healthStatusTv.setTextColor(Color.parseColor(if (stHealth.ok) "#10B981" else "#F43F5E"))
                    }
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = ThemeManager.dp(ctx, 8f) }
                }

                dlgBox.addView(workerUrlInput)
                dlgBox.addView(whisperKeyInput)
                dlgBox.addView(llmKeyInput)
                dlgBox.addView(llmModelInput)
                dlgBox.addView(testBtn)
                dlgBox.addView(healthStatusTv)

                val dialog = AlertDialog.Builder(ctx)
                    .setTitle("Cấu Hình AI Thuyết Minh")
                    .setView(dlgBox)
                    .setNegativeButton("Hủy", null)
                    .setPositiveButton("Lưu cấu hình") { _, _ ->
                        h.updateSettings { cur ->
                            cur.copy(
                                extensions = cur.extensions.copy(
                                    aiDubWorkerUrl = workerUrlInput.text.toString().trim(),
                                    aiDubWhisperApiKey = whisperKeyInput.text.toString().trim(),
                                    aiDubLlmApiKey = llmKeyInput.text.toString().trim(),
                                    aiDubLlmModel = llmModelInput.text.toString().trim()
                                )
                            )
                        }
                        h.showToast("Đã lưu cấu hình AI Thuyết minh!")
                    }
                    .show()
                if (isTv) {
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = ThemeManager.dp(ctx, 10f) }
            }
        )
        tc.container.addView(dubBox)
    }
}
