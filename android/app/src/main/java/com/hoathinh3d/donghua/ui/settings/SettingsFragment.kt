package com.hoathinh3d.donghua.ui.settings

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.hoathinh3d.donghua.BuildConfig
import com.hoathinh3d.donghua.R
import com.hoathinh3d.donghua.core.DeviceProfileResolver
import com.hoathinh3d.donghua.core.PrefsStore
import com.hoathinh3d.donghua.core.ThemeManager
import com.hoathinh3d.donghua.core.ThemePalette
import com.hoathinh3d.donghua.data.model.ResolvedDeviceProfile
import com.hoathinh3d.donghua.data.model.SettingsSubtab
import com.hoathinh3d.donghua.databinding.FragmentSettingsBinding
import com.hoathinh3d.donghua.ui.AppHost
import com.hoathinh3d.donghua.ui.ChromeInsetsListener
import com.hoathinh3d.donghua.ui.MainTab
import com.hoathinh3d.donghua.ui.RefreshableTab
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsFragment : Fragment(), RefreshableTab, ChromeInsetsListener {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!
    private val host: AppHost? get() = activity as? AppHost
    private var pendingFocusTag: String? = null
    private var lastMobileDetailOpen: Boolean? = null
    private var lastMobileSubtab: SettingsSubtab? = null
    private var lastSettingsRenderSig: String? = null

    private data class MobileSettingsMenuItem(
        val subtab: SettingsSubtab,
        val title: String,
        val iconRes: Int,
        val accentColor: Int
    )

    private val playerTabController = PlayerSettingsTabController()
    private val sourcesTabController = SourcesSettingsTabController()
    private val appearanceTabController = AppearanceSettingsTabController()
    private val backupTabController = BackupSettingsTabController()
    private val extensionsTabController = ExtensionsSettingsTabController()

    private val exportJsonLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val resolver = requireContext().applicationContext.contentResolver
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = PrefsStore.exportFullBackup().toByteArray(Charsets.UTF_8)
                    resolver.openOutputStream(uri)?.use { os -> os.write(bytes) } ?: error("Cannot open stream")
                }.isSuccess
            }
            host?.showToast(if (ok) "Đã xuất file sao lưu JSON" else "Không thể xuất file JSON!")
        }
    }

    private val importJsonLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val resolver = requireContext().applicationContext.contentResolver
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val content = resolver.openInputStream(uri)?.bufferedReader()?.use {
                        it.readText()
                    }.orEmpty()
                    if (content.isBlank()) false else PrefsStore.importFullBackup(content)
                }
            }
            if (res.isFailure) {
                host?.showToast("Lỗi đọc file JSON!")
            } else if (res.getOrDefault(false)) {
                host?.reloadAllPersistedState()
                host?.showToast("Khôi phục dữ liệu thành công!")
            } else {
                host?.showToast("File JSON không hợp lệ!")
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.settingsScroll.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            host?.onMainContentScroll(scrollY - oldScrollY, scrollY)
        }
        refreshUi()
    }

    private fun syncCloudNow() {
        val h = host ?: return
        val user = h.getState().user
        if (user == null) {
            h.openGoogleLoginDialog()
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val ts = withContext(Dispatchers.IO) { PrefsStore.saveCloudSnapshot() }
            if (_binding == null) return@launch
            h.updateUser(user.copy(lastSync = ts))
            h.showToast("Đã lưu bản đồng bộ Email (${user.email}): Lịch sử, Yêu thích & Cài đặt!")
        }
    }

    override fun onChromeInsetsChanged(topPx: Int, bottomPx: Int) {
        val b = _binding ?: return
        val h = host ?: return
        val hPad = ThemeManager.dp(
            requireContext(),
            when (h.getState().resolvedDevice) {
                ResolvedDeviceProfile.TV -> 22f
                ResolvedDeviceProfile.TABLET -> 18f
                ResolvedDeviceProfile.MOBILE -> 14f
            }
        )
        b.settingsScroll.setPadding(hPad, topPx, hPad, bottomPx)
    }

    override fun refreshUi() = renderIfNeeded(force = false)

    private fun renderIfNeeded(force: Boolean) {
        val b = _binding ?: return
        val h = host ?: return
        val st = h.getState()
        val p = h.getPalette()
        val isTv = st.resolvedDevice == ResolvedDeviceProfile.TV
        val isMobile = st.resolvedDevice == ResolvedDeviceProfile.MOBILE
        val hPad = ThemeManager.dp(
            requireContext(),
            when (st.resolvedDevice) {
                ResolvedDeviceProfile.TV -> 22f
                ResolvedDeviceProfile.TABLET -> 18f
                ResolvedDeviceProfile.MOBILE -> 14f
            }
        )
        val (chromeTop, chromeBot) = h.getChromeInsets()
        b.settingsScroll.setPadding(hPad, chromeTop, hPad, chromeBot)

        val renderSig = buildString {
            append(st.resolvedDevice.name).append('|')
            append(p.preset.wireValue).append('|').append(p.isDark).append('|')
            append(st.settingsSubtab.wireValue).append('|').append(st.isSettingsDetailOpen).append('|')
            append(st.settings).append('|')
            append(st.sources.joinToString(",") { "${it.id}:${it.enabled}:${it.ping}" }).append('|')
            append(st.user?.email.orEmpty()).append(':').append(st.user?.name.orEmpty()).append('|')
            append(st.watchHistory.size).append(':').append(st.favorites.size)
        }
        if (!force && renderSig == lastSettingsRenderSig && b.settingsSubtabContent.childCount > 0) {
            return
        }
        lastSettingsRenderSig = renderSig
        if (pendingFocusTag == null) {
            pendingFocusTag = b.root.findFocus()?.tag as? String
        }

        val subtabsRow = b.settingsSubtabsContainer.parent as? View
        val contentLp = b.settingsSubtabContent.layoutParams as? ViewGroup.MarginLayoutParams
        b.settingsSubtabsContainer.removeAllViews()
        b.settingsSubtabContent.removeAllViews()

        if (isMobile) {
            b.settingsBannerPanel.visibility = View.GONE
            subtabsRow?.visibility = View.GONE
            contentLp?.topMargin = ThemeManager.dp(requireContext(), 4f)

            val shouldResetScroll = lastMobileDetailOpen != st.isSettingsDetailOpen ||
                (st.isSettingsDetailOpen && lastMobileSubtab != st.settingsSubtab)
            lastMobileDetailOpen = st.isSettingsDetailOpen
            lastMobileSubtab = st.settingsSubtab

            if (!st.isSettingsDetailOpen) {
                renderMobileSettingsHub(h, p, !st.settings.reducedMotion)
            } else {
                renderMobileSubtabHeader(
                    title = mobileSubtabDisplayTitle(st.settingsSubtab),
                    p = p
                ) {
                    h.closeSettingsDetail()
                }
                renderSelectedSubtabContent(st.settingsSubtab, p)
            }
            if (shouldResetScroll) {
                b.settingsScroll.post { _binding?.settingsScroll?.scrollTo(0, 0) }
            }
        } else {
            lastMobileDetailOpen = null
            lastMobileSubtab = null
            b.settingsBannerPanel.visibility = View.VISIBLE
            subtabsRow?.visibility = View.VISIBLE
            contentLp?.topMargin = ThemeManager.dp(requireContext(), 14f)

            b.settingsBannerPanel.background = ThemeManager.glassPanelDrawable(requireContext(), p, 22f)
            b.txtSettingsBannerTitle.setTextColor(p.textMain)
            b.txtSettingsBannerSub.setTextColor(p.textMuted)

            val isLite = DeviceProfileResolver.shouldUseReducedMotion(requireContext(), st.resolvedDevice, st.settings.reducedMotion)
            val subEntries = SettingsSubtab.entries
            val subIds = List(subEntries.size) { View.generateViewId() }
            subEntries.forEachIndexed { idx, sub ->
                val active = st.settingsSubtab == sub
                val tagStr = "subtab_${sub.wireValue}"
                val btn = Button(requireContext()).apply {
                    id = subIds[idx]
                    tag = tagStr
                    text = sub.label
                    isAllCaps = false
                    textSize = 12f
                    minHeight = 0
                    minimumHeight = 0
                    if (idx > 0) nextFocusLeftId = subIds[idx - 1]
                    if (idx < subIds.lastIndex) nextFocusRightId = subIds[idx + 1]
                    setPadding(
                        ThemeManager.dp(context, 14f),
                        ThemeManager.dp(context, 8f),
                        ThemeManager.dp(context, 14f),
                        ThemeManager.dp(context, 8f)
                    )
                    background = ThemeManager.pillDrawable(context, p, active = active, radiusDp = 16f, liteRender = isLite)
                    setTextColor(if (active) Color.WHITE else p.textMain)
                    isFocusable = true
                    setOnClickListener {
                        pendingFocusTag = tagStr
                        h.setSettingsSubtab(sub)
                    }
                }
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = ThemeManager.dp(requireContext(), 8f) }
                b.settingsSubtabsContainer.addView(btn, lp)
            }

            renderSelectedSubtabContent(st.settingsSubtab, p)
        }

        val restoreTag = pendingFocusTag
        if (restoreTag != null) {
            pendingFocusTag = null
            b.root.post {
                _binding?.root?.findViewWithTag<View>(restoreTag)?.requestFocus()
            }
        }
    }

    private fun renderSelectedSubtabContent(subtab: SettingsSubtab, p: ThemePalette) {
        val h = host ?: return
        val tc = SettingsTabContext(
            context = requireContext(),
            host = h,
            lifecycleScope = viewLifecycleOwner.lifecycleScope,
            container = binding.settingsSubtabContent,
            onRefreshUi = { renderIfNeeded(force = true) },
            onSyncCloudNow = { syncCloudNow() },
            onLaunchExportJson = { fileName -> exportJsonLauncher.launch(fileName) },
            onLaunchImportJson = { importJsonLauncher.launch(arrayOf("application/json", "*/*")) },
            onStartActivity = { intent -> startActivity(intent) },
            onSetPendingFocusTag = { tag -> pendingFocusTag = tag }
        )
        when (subtab) {
            SettingsSubtab.PLAYER -> playerTabController.render(tc, p)
            SettingsSubtab.SOURCES -> sourcesTabController.render(tc, p)
            SettingsSubtab.APPEARANCE -> appearanceTabController.render(tc, p)
            SettingsSubtab.EXTENSIONS -> extensionsTabController.render(tc, p)
            SettingsSubtab.BACKUP -> backupTabController.render(tc, p)
        }
    }

    private fun mobileSubtabDisplayTitle(subtab: SettingsSubtab): String = when (subtab) {
        SettingsSubtab.PLAYER -> "Trình phát tích hợp"
        SettingsSubtab.SOURCES -> "Nguồn phim"
        SettingsSubtab.APPEARANCE -> "Giao diện"
        SettingsSubtab.EXTENSIONS -> "Tiện ích mở rộng"
        SettingsSubtab.BACKUP -> "Cập nhật và Sao lưu"
    }

    private fun renderMobileSettingsHub(h: AppHost, p: ThemePalette, enableAnimation: Boolean) {
        val ctx = requireContext()
        renderMobileSubtabHeader(
            title = "Thiết lập",
            p = p,
            trailingBadge = "v${BuildConfig.VERSION_NAME}",
            onBack = { h.navigateTab(MainTab.HOME) }
        )

        val experienceItems = listOf(
            MobileSettingsMenuItem(
                subtab = SettingsSubtab.PLAYER,
                title = "Trình phát tích hợp",
                iconRes = R.drawable.ic_cs_play,
                accentColor = p.accentFrom
            ),
            MobileSettingsMenuItem(
                subtab = SettingsSubtab.APPEARANCE,
                title = "Giao diện",
                iconRes = if (p.isDark) R.drawable.ic_theme_moon else R.drawable.ic_theme_sun,
                accentColor = Color.parseColor("#E08B2B")
            ),
            MobileSettingsMenuItem(
                subtab = SettingsSubtab.EXTENSIONS,
                title = "Tiện ích mở rộng",
                iconRes = R.drawable.ic_cs_sub_tune,
                accentColor = Color.parseColor("#8B5CF6")
            )
        )

        val systemItems = listOf(
            MobileSettingsMenuItem(
                subtab = SettingsSubtab.SOURCES,
                title = "Nguồn phim",
                iconRes = R.drawable.ic_lg_sources,
                accentColor = Color.parseColor("#0EA5E9")
            ),
            MobileSettingsMenuItem(
                subtab = SettingsSubtab.BACKUP,
                title = "Cập nhật và Sao lưu",
                iconRes = R.drawable.ic_cs_replay,
                accentColor = Color.parseColor("#10B981")
            )
        )

        addMobileSectionHeader("TRẢI NGHIỆM & PHÁT", p, topMarginDp = 6f)
        addMobileGroupedMenuCard(experienceItems, p, enableAnimation) { item ->
            h.setSettingsSubtab(item.subtab)
        }

        addMobileSectionHeader("HỆ THỐNG & DỮ LIỆU", p, topMarginDp = 16f)
        addMobileGroupedMenuCard(systemItems, p, enableAnimation) { item ->
            h.setSettingsSubtab(item.subtab)
        }

        val infoNote = SettingsUiKit.mutedText(
            ctx,
            "Chạm vào từng mục để tùy chỉnh Trình phát, Nguồn phim, Giao diện Liquid Glass, Tiện ích và Cập nhật OTA.",
            p,
            11f
        ).apply {
            setPadding(ThemeManager.dp(ctx, 4f), ThemeManager.dp(ctx, 2f), ThemeManager.dp(ctx, 4f), 0)
            alpha = 0.85f
        }
        binding.settingsSubtabContent.addView(infoNote)
    }

    private fun renderMobileSubtabHeader(
        title: String,
        p: ThemePalette,
        trailingBadge: String? = null,
        onBack: () -> Unit
    ) {
        val ctx = requireContext()
        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, ThemeManager.dp(ctx, 2f), 0, ThemeManager.dp(ctx, 10f))
            isClickable = true
            isFocusable = true
            setOnClickListener { onBack() }
        }
        val backBtn = FrameLayout(ctx).apply {
            background = ThemeManager.navTabDrawable(ctx, p, active = false, radiusDp = 18f)
            isClickable = true
            isFocusable = true
            contentDescription = "Quay lại"
            setOnClickListener { onBack() }
            val arrow = ImageView(ctx).apply {
                setImageResource(R.drawable.ic_cs_back)
                imageTintList = ThemeManager.tintColorState(p.textMain)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val iconSize = ThemeManager.dp(ctx, 20f)
            addView(arrow, FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER))
        }
        val backBtnSize = ThemeManager.dp(ctx, 36f)
        headerRow.addView(backBtn, LinearLayout.LayoutParams(backBtnSize, backBtnSize).apply {
            marginEnd = ThemeManager.dp(ctx, 10f)
        })

        val titleView = TextView(ctx).apply {
            text = title
            textSize = 20f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(p.textMain)
            maxLines = 1
        }
        headerRow.addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        if (!trailingBadge.isNullOrBlank()) {
            val badge = TextView(ctx).apply {
                text = trailingBadge
                textSize = 11f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(p.textMuted)
                background = ThemeManager.pillDrawable(ctx, p, active = false, radiusDp = 11f)
                setPadding(
                    ThemeManager.dp(ctx, 10f),
                    ThemeManager.dp(ctx, 4f),
                    ThemeManager.dp(ctx, 10f),
                    ThemeManager.dp(ctx, 4f)
                )
            }
            headerRow.addView(badge)
        }
        binding.settingsSubtabContent.addView(headerRow)
    }

    private fun addMobileSectionHeader(label: String, p: ThemePalette, topMarginDp: Float) {
        val ctx = requireContext()
        val tv = TextView(ctx).apply {
            text = label
            textSize = 11.5f
            letterSpacing = 0.06f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(p.textMuted)
            setPadding(ThemeManager.dp(ctx, 4f), 0, ThemeManager.dp(ctx, 4f), 0)
        }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = ThemeManager.dp(ctx, topMarginDp)
            bottomMargin = ThemeManager.dp(ctx, 8f)
        }
        binding.settingsSubtabContent.addView(tv, lp)
    }

    private fun addMobileGroupedMenuCard(
        items: List<MobileSettingsMenuItem>,
        p: ThemePalette,
        enableAnimation: Boolean,
        onItemClick: (MobileSettingsMenuItem) -> Unit
    ) {
        val ctx = requireContext()
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val vPad = ThemeManager.dp(ctx, 4f)
            setPadding(0, vPad, 0, vPad)
            background = ThemeManager.glassPanelDrawable(ctx, p, radiusDp = 18f, isCard = false)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = ThemeManager.dp(ctx, 6f) }
        }

        items.forEachIndexed { idx, item ->
            if (idx > 0) {
                val divider = View(ctx).apply {
                    setBackgroundColor(p.glassSubtleBorder)
                }
                val divLp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1).apply {
                    marginStart = ThemeManager.dp(ctx, 64f)
                    marginEnd = ThemeManager.dp(ctx, 14f)
                }
                card.addView(divider, divLp)
            }

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = ThemeManager.dp(ctx, 56f)
                setPadding(
                    ThemeManager.dp(ctx, 14f),
                    ThemeManager.dp(ctx, 12f),
                    ThemeManager.dp(ctx, 14f),
                    ThemeManager.dp(ctx, 12f)
                )
                background = ThemeManager.navTabDrawable(ctx, p, active = false, radiusDp = 14f)
                isClickable = true
                isFocusable = true
                setOnClickListener { onItemClick(item) }
            }

            val iconBoxSize = ThemeManager.dp(ctx, 36f)
            val iconBox = FrameLayout(ctx).apply {
                background = ThemeManager.navFeatureIconDrawable(
                    ctx,
                    p,
                    item.accentColor,
                    active = false,
                    radiusDp = 10f
                )
                val iconImg = ImageView(ctx).apply {
                    setImageResource(item.iconRes)
                    imageTintList = ThemeManager.tintColorState(
                        if (p.isDark) Color.argb(242, 245, 245, 250) else item.accentColor
                    )
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                val innerSize = ThemeManager.dp(ctx, 18f)
                addView(iconImg, FrameLayout.LayoutParams(innerSize, innerSize, Gravity.CENTER))
            }
            row.addView(iconBox, LinearLayout.LayoutParams(iconBoxSize, iconBoxSize))

            val labelTv = TextView(ctx).apply {
                text = item.title
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.NORMAL)
                setTextColor(p.textMain)
                maxLines = 2
            }
            row.addView(
                labelTv,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = ThemeManager.dp(ctx, 14f)
                    marginEnd = ThemeManager.dp(ctx, 10f)
                }
            )

            val chevron = ImageView(ctx).apply {
                setImageResource(R.drawable.ic_chevron_down)
                rotation = -90f
                imageTintList = ThemeManager.tintColorState(p.textMuted)
                alpha = 0.72f
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val chevronSize = ThemeManager.dp(ctx, 14f)
            row.addView(chevron, LinearLayout.LayoutParams(chevronSize, chevronSize))

            if (enableAnimation) {
                row.setOnTouchListener { v, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            v.animate().cancel()
                            iconBox.animate().cancel()
                            v.animate().scaleX(0.985f).scaleY(0.985f).setDuration(80L).start()
                            iconBox.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80L).start()
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            v.animate().cancel()
                            iconBox.animate().cancel()
                            v.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
                            iconBox.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
                        }
                    }
                    false
                }
            }

            card.addView(
                row,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        binding.settingsSubtabContent.addView(card)
    }

    override fun onDestroyView() {
        lastSettingsRenderSig = null
        _binding = null
        super.onDestroyView()
    }
}
