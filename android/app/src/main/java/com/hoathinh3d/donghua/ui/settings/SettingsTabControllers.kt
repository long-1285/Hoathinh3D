package com.hoathinh3d.donghua.ui.settings

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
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
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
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
import com.hoathinh3d.donghua.data.model.DonghuaMovie
import com.hoathinh3d.donghua.data.model.DonghuaSource
import com.hoathinh3d.donghua.data.model.EpisodeItem
import com.hoathinh3d.donghua.data.model.ResolvedDeviceProfile
import com.hoathinh3d.donghua.data.model.ServerGroup
import com.hoathinh3d.donghua.data.model.ThemePreset
import com.hoathinh3d.donghua.data.source.CustomSourceParser
import com.hoathinh3d.donghua.data.source.YanHh3dNowScraper
import com.hoathinh3d.donghua.data.source.YanHh3dScraper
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
    private var draftUrl = ""
    private var draftName = ""
    private var draftType = "Smart Scraper"
    private var draftQuality = "4K 60FPS"
    private var draftImportMovies = true
    private var draftSetPreferred = false
    private var isProbingSource = false
    private var isAddingSource = false
    private var isMeasuringPings = false
    private var lastProbeResult: CustomSourceParser.ProbeResult? = null

    fun render(tc: SettingsTabContext, p: ThemePalette) {
        val ctx = tc.context
        val h = tc.host
        val st = h.getState()

        val formBox = SettingsUiKit.cardContainer(ctx, p)
        formBox.addView(SettingsUiKit.headingText(ctx, "Thêm Nguồn Phim Từ Trang Web Bất Kỳ", p, 15f))
        formBox.addView(SettingsUiKit.mutedText(ctx, "Nhập URL trang web xem hoạt hình 3D hoặc link M3U8 / Embed / JSON API", p))

        val presetScroll = HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false }
        val presetRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, ThemeManager.dp(ctx, 8f), 0, ThemeManager.dp(ctx, 8f))
        }
        val presets = listOf(
            listOf("🚀 yanhh3d.you (4K)", "https://yanhh3d.you", "YanHH3D Now", "Laravel Scraper + StreamRPT", "4K HDR", "yanhh3d.you"),
            listOf("👑 yanhh3d.ee", "https://yanhh3d.ee", "YanHH3D VIP", "WP Scraper + AJAX", "4K 60FPS", "yanhh3d.ee"),
            listOf("🎬 500phim.net", "https://www.500phim.net", "500Phim", "Next.js RSC + HLS/Sniffer", "4K 60FPS", "500phim.net"),
            listOf("🎞 phim.nguonc.com", "https://phim.nguonc.com", "NguonC", "JSON API + StreamC/Sniffer", "4K 60FPS", "phim.nguonc.com"),
            listOf("⚡ kkphim.com", "https://kkphim.com", "KKPhim", "KKPhim API + HLS", "4K 60FPS", "kkphim.com")
        )
        presets.forEachIndexed { idx, pr ->
            val btn = SettingsUiKit.styledButton(ctx, pr[0], p, false) {
                draftUrl = pr[1]
                draftName = pr[2]
                draftType = pr[3]
                draftQuality = pr[4]
                lastProbeResult = null
                tc.onRefreshUi()
                h.showToast("Đã điền mẫu nguồn: ${pr[5]}")
            }
            if (idx > 0) {
                btn.layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = ThemeManager.dp(ctx, 8f) }
            }
            presetRow.addView(btn)
        }
        presetScroll.addView(presetRow)
        formBox.addView(presetScroll)

        val urlInput = EditText(ctx).apply {
            hint = "https://ten-trang-web-bat-ky.com/..."
            setText(draftUrl)
            setTextColor(p.textMain)
            setHintTextColor(p.textMuted)
            background = ThemeManager.glassPanelDrawable(ctx, p, 12f, isCard = true)
            val pad = ThemeManager.dp(ctx, 10f)
            setPadding(pad, pad, pad, pad)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) {
                    val v = s?.toString().orEmpty()
                    if (v != draftUrl) {
                        draftUrl = v
                        lastProbeResult = null
                    }
                }
            })
        }
        val nameInput = EditText(ctx).apply {
            hint = "Tên hiển thị nguồn (VD: Web Phim 3D VIP)"
            setText(draftName)
            setTextColor(p.textMain)
            setHintTextColor(p.textMuted)
            background = ThemeManager.glassPanelDrawable(ctx, p, 12f, isCard = true)
            val pad = ThemeManager.dp(ctx, 10f)
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = ThemeManager.dp(ctx, 8f) }
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: android.text.Editable?) {
                    draftName = s?.toString().orEmpty()
                }
            })
        }
        formBox.addView(urlInput)
        formBox.addView(nameInput)

        formBox.addView(
            SettingsUiKit.spinnerRow(
                ctx,
                "Loại trình phân tích",
                listOf(
                    "Smart Scraper",
                    "Next.js RSC + HLS/Sniffer",
                    "JSON API + StreamC/Sniffer",
                    "KKPhim API + HLS",
                    "Laravel Scraper + StreamRPT",
                    "WP Scraper + AJAX",
                    "M3U8 Stream",
                    "MP4 Direct",
                    "Iframe Embed",
                    "JSON / CMS API"
                ),
                draftType,
                p,
                tc.onSetPendingFocusTag
            ) { picked -> draftType = picked }
        )
        formBox.addView(
            SettingsUiKit.spinnerRow(
                ctx,
                "Chất lượng gắn nhãn",
                listOf("4K 60FPS", "4K HDR", "1080p"),
                draftQuality,
                p,
                tc.onSetPendingFocusTag
            ) { picked -> draftQuality = picked }
        )

        formBox.addView(CheckBox(ctx).apply {
            text = "Tự động quét & thêm phim từ trang web này vào Kho Phim"
            isChecked = draftImportMovies
            setTextColor(p.textMain)
            setOnCheckedChangeListener { _, isChecked -> draftImportMovies = isChecked }
        })
        formBox.addView(CheckBox(ctx).apply {
            text = "Đặt làm nguồn phát ưu tiên"
            isChecked = draftSetPreferred
            setTextColor(p.textMain)
            setOnCheckedChangeListener { _, isChecked -> draftSetPreferred = isChecked }
        })

        val actionRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, ThemeManager.dp(ctx, 8f), 0, 0)
        }
        actionRow.addView(
            SettingsUiKit.styledButton(ctx, if (isProbingSource) "Đang quét..." else "Quét & Kiểm tra", p, false) {
                if (isProbingSource) return@styledButton
                draftUrl = urlInput.text.toString()
                draftName = nameInput.text.toString()
                val normalized = CustomSourceParser.normalizeUrl(draftUrl)
                if (normalized.isBlank()) {
                    h.showToast("Vui lòng nhập URL trang web, M3U8, Embed hoặc JSON API trước khi quét!")
                    return@styledButton
                }
                isProbingSource = true
                tc.onRefreshUi()
                tc.lifecycleScope.launch {
                    val res = CustomSourceParser.probeCustomSource(normalized, draftType, draftQuality)
                    isProbingSource = false
                    lastProbeResult = res
                    if (res.ok) {
                        if (draftType == "Smart Scraper" && res.detectedType.isNotBlank()) {
                            draftType = res.detectedType
                        }
                        h.showToast("Quét thành công ${res.hostname} (${res.pingMs}ms) • ${res.detectedType}")
                    } else {
                        h.showToast("Không kết nối được tới ${res.hostname}: ${res.note}")
                    }
                    tc.onRefreshUi()
                }
            }
        )
        actionRow.addView(
            SettingsUiKit.styledButton(ctx, if (isAddingSource) "Đang nạp..." else "Thêm Nguồn Web", p, true) {
                if (isAddingSource) return@styledButton
                draftUrl = urlInput.text.toString()
                draftName = nameInput.text.toString()
                val normalized = CustomSourceParser.normalizeUrl(draftUrl)
                if (normalized.isBlank()) {
                    h.showToast("Vui lòng nhập URL nguồn Web, M3U8, Embed hoặc JSON API!")
                    return@styledButton
                }
                val hostName = CustomSourceParser.extractHost(normalized)
                if (hostName.isBlank()) {
                    h.showToast("URL không hợp lệ! Hãy nhập dạng https://ten-web.com")
                    return@styledButton
                }
                val displayName = draftName.trim().ifEmpty { hostName.substringBefore('.').uppercase() }
                val effectiveUrl = lastProbeResult?.resolvedUrl
                    ?.takeIf { it.startsWith("http", true) }
                    ?: normalized
                val effectiveHost = CustomSourceParser.extractHost(effectiveUrl).ifBlank { hostName }
                val effectiveType = if (draftType == "Smart Scraper") {
                    lastProbeResult?.detectedType?.ifBlank { draftType } ?: draftType
                } else {
                    draftType
                }
                val idSlug = "Web_${displayName.replace(Regex("[^a-zA-Z0-9]"), "").take(12)}_${(100..999).random()}"
                val newSrc = DonghuaSource(
                    id = idSlug,
                    name = displayName,
                    url = effectiveUrl,
                    hostname = effectiveHost,
                    type = effectiveType,
                    ping = if (lastProbeResult?.hostname == effectiveHost && lastProbeResult!!.pingMs > 0) {
                        "${lastProbeResult!!.pingMs}ms"
                    } else {
                        "..."
                    },
                    quality = draftQuality,
                    desc = "Nguồn tùy chỉnh ($effectiveHost • $effectiveType)",
                    enabled = true,
                    isCustom = true,
                    addedAt = System.currentTimeMillis()
                )
                isAddingSource = true
                tc.onRefreshUi()
                tc.lifecycleScope.launch {
                    val measuredPing = HttpClientProvider.measureLatencyMs(effectiveUrl)
                    val finalizedSrc = newSrc.copy(ping = if (measuredPing > 0) "${measuredPing}ms" else "Timeout")
                    PrefsStore.addCustomSource(finalizedSrc)

                    var importedCount = 0
                    if (draftImportMovies) {
                        val scraped = runCatching { CustomSourceParser.fetchFromCustomSource(finalizedSrc) }
                            .getOrDefault(emptyList())
                            .map { m ->
                                m.copy(
                                    sources = (listOf(idSlug, displayName) + m.sources).distinct(),
                                    studio = displayName
                                )
                            }
                        if (scraped.isNotEmpty()) {
                            PrefsStore.addCustomMovies(scraped)
                            importedCount = scraped.size
                            h.refreshCustomMovies()
                        } else if (
                            effectiveType in listOf("M3U8 Stream", "MP4 Direct", "Iframe Embed") ||
                            CustomSourceParser.isLikelyDirectOrEmbedUrl(effectiveUrl)
                        ) {
                            val extractedGrp = runCatching {
                                CustomSourceParser.extractDirectStreamsFromWebUrl(effectiveUrl, displayName)
                            }.getOrNull()
                            val directGrp = extractedGrp ?: if (
                                effectiveType == "Iframe Embed" || CustomSourceParser.looksLikeEmbedUrl(effectiveUrl)
                            ) {
                                ServerGroup(
                                    serverName = "$displayName • Embed/Sniffer",
                                    episodes = listOf(
                                        EpisodeItem(
                                            name = "Tập 1",
                                            slug = "tap-1",
                                            linkEmbed = effectiveUrl,
                                            wpBaseUrl = CustomSourceParser.extractOrigin(effectiveUrl),
                                            wpPageUrl = effectiveUrl
                                        )
                                    )
                                )
                            } else null
                            if (directGrp != null && directGrp.episodes.any { it.linkM3u8.isNotBlank() || it.linkEmbed.isNotBlank() }) {
                                val singleMovie = DonghuaMovie(
                                    id = "custom_dh_${System.currentTimeMillis()}",
                                    slug = idSlug.lowercase(Locale.ROOT),
                                    title = displayName,
                                    originalTitle = if (effectiveType == "Iframe Embed" || CustomSourceParser.looksLikeEmbedUrl(effectiveUrl)) {
                                        "Trang nhúng Embed từ $effectiveHost"
                                    } else {
                                        "Luồng trực tiếp từ $effectiveHost"
                                    },
                                    studio = displayName,
                                    latestEp = 1,
                                    totalEp = 1,
                                    rating = 9.6,
                                    views = if (effectiveType == "Iframe Embed") "Embed" else "Direct",
                                    viewsNum = 1.0,
                                    quality = draftQuality,
                                    audioModes = listOf("Thuyết Minh", "Vietsub"),
                                    sources = listOf(idSlug, displayName),
                                    genres = listOf("Phim Hot"),
                                    scheduleDay = "Hàng ngày",
                                    scheduleTime = "10:00",
                                    poster = "",
                                    streamIndex = 0,
                                    serverGroups = listOf(directGrp),
                                    customWebUrl = effectiveUrl
                                )
                                PrefsStore.addCustomMovie(singleMovie)
                                importedCount = 1
                                h.refreshCustomMovies()
                            }
                        }
                    }

                    isAddingSource = false
                    h.refreshSources()
                    if (draftSetPreferred) h.selectSource(idSlug)
                    draftUrl = ""
                    draftName = ""
                    draftType = "Smart Scraper"
                    lastProbeResult = null
                    val msg = if (importedCount > 0) {
                        "Đã thêm \"$displayName\" & nạp được $importedCount phim/luồng!"
                    } else {
                        "Đã thêm \"$displayName\" ($effectiveHost) — chưa đọc được thẻ phim tự động từ HTML trang chủ"
                    }
                    h.showToast(msg)
                    tc.onRefreshUi()
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = ThemeManager.dp(ctx, 8f) }
            }
        )
        formBox.addView(actionRow)

        lastProbeResult?.let { pr ->
            formBox.addView(
                SettingsUiKit.mutedText(
                    ctx,
                    if (pr.ok) "[OK] Kết nối: ${pr.hostname} • Ping: ${pr.pingMs}ms • ${pr.detectedType} • ${pr.note}"
                    else "[!] Lỗi kết nối ${pr.hostname}: ${pr.note}",
                    p
                ).apply {
                    setTextColor(Color.parseColor(if (pr.ok) "#10B981" else "#F43F5E"))
                    setPadding(0, ThemeManager.dp(ctx, 8f), 0, 0)
                }
            )
        }
        tc.container.addView(formBox)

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
            val roleLabel = when {
                src.isCustom -> "+Web"
                isPreferred -> "Mặc định"
                else -> "Chính thức"
            }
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
            if (src.isCustom) {
                row.addView(
                    SettingsUiKit.styledButton(ctx, "🗑 Xóa Web", p, false) {
                        PrefsStore.deleteSource(src.id)
                        h.refreshSources()
                        h.showToast("Đã xóa nguồn web: ${src.name}")
                    }.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { marginStart = ThemeManager.dp(ctx, 8f) }
                    }
                )
            }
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
        backupBox.addView(SettingsUiKit.mutedText(ctx, "Bao gồm Lịch sử xem (${st.watchHistory.size}), Yêu thích (${st.favorites.size}), Cài đặt & Nguồn Web tự thêm", p))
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
                        "Trên thiết bị thứ 2 (Android TV / Điện thoại cùng Wi-Fi), vào Cài đặt → Cập nhật & Sao lưu → 'Nhận đồng bộ LAN' và nhập:\n\n" +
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
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("HH3D Sync Code", code))
                h.showToast("Đã sao chép Mã Đồng Bộ (${code.length} ký tự)!")
            },
            SettingsUiKit.styledButton(ctx, "Nhập Mã Đồng Bộ", p, false) {
                val input = EditText(ctx).apply { hint = "Dán mã HH3D1:... vào đây" }
                AlertDialog.Builder(ctx)
                    .setTitle("Nhập Mã Đồng Bộ")
                    .setView(input)
                    .setNegativeButton("Hủy", null)
                    .setPositiveButton("Khôi phục") { _, _ ->
                        val ok = PrefsStore.importCompactSyncCode(input.text.toString())
                        if (ok) {
                            h.reloadAllPersistedState()
                            h.showToast("Đã nhập dữ liệu từ Mã Đồng Bộ!")
                            tc.onRefreshUi()
                        } else {
                            h.showToast("Mã đồng bộ không hợp lệ!")
                        }
                    }
                    .show()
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
            "Bản lưu gần nhất ($syncStr): ${snapStats.historyCount} lịch sử • ${snapStats.favoritesCount} yêu thích • ${snapStats.customSourcesCount} web"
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
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("HH3D Email Sync Code", code))
                    val mailIntent = Intent(Intent.ACTION_SENDTO).apply {
                        data = Uri.parse("mailto:${Uri.encode(user.email)}")
                        putExtra(Intent.EXTRA_SUBJECT, "[HoatHinh3D] Mã đồng bộ dữ liệu (${user.email})")
                        putExtra(
                            Intent.EXTRA_TEXT,
                            "Tài khoản: ${user.name} (${user.email})\n" +
                                "Dữ liệu: ${st.watchHistory.size} lịch sử, ${st.favorites.size} yêu thích.\n" +
                                "Dán mã sau vào HoatHinh3D -> Cài đặt -> 4. Cập nhật & Sao lưu -> Nhập Mã Đồng Bộ:\n\n$code"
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
                    "• Miễn trừ trách nhiệm: Ứng dụng chỉ là trình tổng hợp liên kết và trình phát công khai từ các website bên thứ ba (và nguồn +Web do người dùng tự thêm). Toàn bộ video/hình ảnh thuộc quyền quản lý của máy chủ nguồn gốc; ứng dụng không lưu trữ hay phân phối nội dung trên máy chủ riêng.",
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
    }
}
