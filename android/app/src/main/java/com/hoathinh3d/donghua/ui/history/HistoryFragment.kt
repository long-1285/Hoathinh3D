package com.hoathinh3d.donghua.ui.history

import android.app.AlertDialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hoathinh3d.donghua.core.DeviceProfileResolver
import com.hoathinh3d.donghua.core.ThemeManager
import com.hoathinh3d.donghua.core.ThemePalette
import com.hoathinh3d.donghua.data.model.DonghuaMovie
import com.hoathinh3d.donghua.data.model.ResolvedDeviceProfile
import com.hoathinh3d.donghua.data.model.WatchProgress
import com.hoathinh3d.donghua.databinding.FragmentHistoryBinding
import com.hoathinh3d.donghua.databinding.ItemHistoryHeaderBinding
import com.hoathinh3d.donghua.player.PlayerUtils
import com.hoathinh3d.donghua.ui.AppHost
import com.hoathinh3d.donghua.ui.ChromeInsetsListener
import com.hoathinh3d.donghua.ui.RefreshableTab
import com.hoathinh3d.donghua.ui.common.MovieCardAdapter
import com.hoathinh3d.donghua.ui.common.MovieCardUiMeta

class HistoryFragment : Fragment(), RefreshableTab, ChromeInsetsListener {

    private var _binding: FragmentHistoryBinding? = null
    private val binding get() = _binding!!
    private val host: AppHost? get() = activity as? AppHost

    private lateinit var headerAdapter: HistoryHeaderAdapter
    private lateinit var historyAdapter: MovieCardAdapter
    private var headerBinding: ItemHistoryHeaderBinding? = null
    private var currentSpan = 3
    private var lastThemeSig: String? = null
    private var lastMetaSig: String? = null
    private var progressByMovieId: Map<String, WatchProgress> = emptyMap()
    private var latestHistorySize = 0
    private var latestPalette: ThemePalette? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHistoryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val h = host ?: return
        headerAdapter = HistoryHeaderAdapter()
        historyAdapter = MovieCardAdapter(
            fixedWidthDp = null,
            onSelect = { movie ->
                val prog = progressByMovieId[movie.id]
                if (prog != null) {
                    resumeMovieProgress(h, movie, prog)
                } else {
                    h.openMovieDetail(movie)
                }
            },
            onToggleFavorite = { movie -> h.toggleFavorite(movie.id) },
            onLongSelect = { movie -> showHistoryItemActions(h, movie) },
            onRemove = { movie -> h.removeHistoryItem(movie.id) }
        )
        currentSpan = DeviceProfileResolver.gridSpanCount(h.getState().resolvedDevice)
        val glm = GridLayoutManager(requireContext(), currentSpan).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int = if (position == 0) currentSpan else 1
            }
        }
        binding.rvHistory.layoutManager = glm
        binding.rvHistory.adapter = ConcatAdapter(headerAdapter, historyAdapter)
        binding.rvHistory.setItemViewCacheSize(if (DeviceProfileResolver.isUltraLowRamDevice(requireContext())) 6 else 10)
        if (DeviceProfileResolver.shouldUseReducedMotion(requireContext(), h.getState().resolvedDevice, h.getState().settings.reducedMotion)) {
            binding.rvHistory.itemAnimator = null
        }

        binding.rvHistory.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                host?.onMainContentScroll(dy, recyclerView.computeVerticalScrollOffset())
            }
        })
        refreshUi()
    }

    private fun resumeMovieProgress(h: AppHost, resolved: DonghuaMovie, prog: WatchProgress) {
        val matched = h.resolveMovieForProgress(prog)
        val matchedSrvIdx = matched.serverGroups
            ?.indexOfFirst { it.serverName.equals(prog.server, ignoreCase = true) }
            ?.takeIf { it >= 0 } ?: -1
        h.quickPlayMovie(if (matched.title.isNotBlank()) matched else resolved, prog.episode, matchedSrvIdx, prog.currentTime)
    }

    private fun showHistoryItemActions(h: AppHost, movie: DonghuaMovie) {
        val prog = progressByMovieId[movie.id]
        val isFav = h.getState().favorites.contains(movie.id)
        val options = arrayOf(
            if (prog != null) "▶ Tiếp tục Tập ${prog.episode}" else "▶ Xem ngay",
            "ℹ Chi tiết & Danh sách tập",
            if (isFav) "♡ Bỏ khỏi Yêu thích" else "♥ Thêm vào Yêu thích",
            "🗑 Xóa khỏi Lịch sử"
        )
        AlertDialog.Builder(requireContext())
            .setTitle(movie.title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> if (prog != null) resumeMovieProgress(h, movie, prog) else h.openMovieDetail(movie)
                    1 -> h.openMovieDetail(if (prog != null) h.resolveMovieForProgress(prog) else movie)
                    2 -> h.toggleFavorite(movie.id)
                    3 -> h.removeHistoryItem(movie.id)
                }
            }
            .setNegativeButton("Đóng", null)
            .show()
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
        b.rvHistory.setPadding(hPad, topPx, hPad, bottomPx)
    }

    private fun bindHeaderViews(hb: ItemHistoryHeaderBinding, p: ThemePalette, count: Int) {
        val ctx = hb.root.context
        hb.historyHeaderPanel.background = ThemeManager.glassPanelDrawable(ctx, p, 22f)
        hb.txtHistoryTitle.setTextColor(p.textMain)
        hb.txtHistorySub.text = "Đã lưu $count bộ phim bạn từng thưởng thức"
        hb.txtHistorySub.setTextColor(p.textMuted)
        hb.btnClearAllHistory.visibility = if (count > 0) View.VISIBLE else View.GONE
        hb.btnClearAllHistory.backgroundTintList = null
        hb.btnClearAllHistory.background = ThemeManager.tintedFocusDrawable(
            ctx,
            android.graphics.Color.parseColor("#33F43F5E"),
            12f
        )
        if (count == 0) {
            hb.txtEmptyHistory.visibility = View.VISIBLE
            hb.txtEmptyHistory.setTextColor(p.textMuted)
        } else {
            hb.txtEmptyHistory.visibility = View.GONE
        }
    }

    override fun refreshUi() {
        val b = _binding ?: return
        val h = host ?: return
        val st = h.getState()
        val p = h.getPalette()
        val isTv = st.resolvedDevice == ResolvedDeviceProfile.TV
        val isLite = DeviceProfileResolver.shouldUseReducedMotion(
            requireContext(),
            st.resolvedDevice,
            st.settings.reducedMotion
        )
        val hPad = ThemeManager.dp(
            requireContext(),
            when (st.resolvedDevice) {
                ResolvedDeviceProfile.TV -> 22f
                ResolvedDeviceProfile.TABLET -> 18f
                ResolvedDeviceProfile.MOBILE -> 14f
            }
        )
        val (chromeTop, chromeBot) = h.getChromeInsets()
        b.rvHistory.setPadding(hPad, chromeTop, hPad, chromeBot)

        val desiredSpan = DeviceProfileResolver.gridSpanCount(st.resolvedDevice)
        if (desiredSpan != currentSpan) {
            currentSpan = desiredSpan
            (b.rvHistory.layoutManager as? GridLayoutManager)?.spanCount = desiredSpan
        }

        val sortedProg = st.watchHistory.values.sortedByDescending { it.updatedAt }
        progressByMovieId = sortedProg.associateBy { it.donghuaId }
        val offlineCountByMovie = st.offlineEpisodes.values.groupingBy { it.donghuaId }.eachCount()

        val historyMovies = sortedProg.map { prog ->
            val base = h.resolveMovieForProgress(prog)
            base.copy(
                latestEp = maxOf(base.latestEp, prog.episode),
                totalEp = maxOf(base.totalEp, prog.episode),
                originalTitle = "${PlayerUtils.formatRelativeDayLabel(prog.updatedAt)} • ${PlayerUtils.formatContinueMeta(prog.episode, prog.currentTime, prog.progressPct)}"
            )
        }

        latestHistorySize = historyMovies.size
        latestPalette = p
        headerBinding?.let { bindHeaderViews(it, p, historyMovies.size) }

        historyAdapter.palette = p
        historyAdapter.isTvMode = isTv
        historyAdapter.reducedMotion = isLite
        historyAdapter.metaProvider = { m, _ ->
            val prog = progressByMovieId[m.id]
            MovieCardUiMeta(
                isFavorite = st.favorites.contains(m.id),
                progressPct = prog?.progressPct,
                offlineCount = offlineCountByMovie[m.id]
            )
        }
        val themeSig = "${p.preset.wireValue}|${p.isDark}|${p.glassOpacityPct}|$isTv|$isLite"
        val metaSig = buildString {
            append(st.favorites.joinToString(",")).append('|')
            append(sortedProg.joinToString(",") { "${it.donghuaId}:${it.episode}:${it.progressPct}" }).append('|')
            append(offlineCountByMovie.entries.joinToString(",") { "${it.key}:${it.value}" })
        }
        historyAdapter.submitList(historyMovies) {
            if (_binding == null) return@submitList
            when {
                themeSig != lastThemeSig -> {
                    lastThemeSig = themeSig
                    lastMetaSig = metaSig
                    historyAdapter.notifyDataSetChanged()
                }
                metaSig != lastMetaSig -> {
                    lastMetaSig = metaSig
                    if (historyAdapter.itemCount > 0) {
                        historyAdapter.notifyItemRangeChanged(0, historyAdapter.itemCount, MovieCardAdapter.PAYLOAD_META)
                    }
                }
            }
        }
    }

    private inner class HistoryHeaderAdapter : RecyclerView.Adapter<HistoryHeaderAdapter.VH>() {
        inner class VH(val hb: ItemHistoryHeaderBinding) : RecyclerView.ViewHolder(hb.root)

        override fun getItemCount(): Int = 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val hb = ItemHistoryHeaderBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            headerBinding = hb
            hb.btnClearAllHistory.setOnClickListener { host?.clearHistory() }
            return VH(hb)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val p = latestPalette ?: host?.getPalette() ?: return
            bindHeaderViews(holder.hb, p, latestHistorySize)
        }
    }

    override fun onDestroyView() {
        lastThemeSig = null
        lastMetaSig = null
        headerBinding = null
        _binding = null
        super.onDestroyView()
    }
}
