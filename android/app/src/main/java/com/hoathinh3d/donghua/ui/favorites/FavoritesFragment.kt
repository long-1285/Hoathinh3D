package com.hoathinh3d.donghua.ui.favorites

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
import com.hoathinh3d.donghua.databinding.FragmentFavoritesBinding
import com.hoathinh3d.donghua.databinding.ItemFavoritesHeaderBinding
import com.hoathinh3d.donghua.ui.AppHost
import com.hoathinh3d.donghua.ui.ChromeInsetsListener
import com.hoathinh3d.donghua.ui.RefreshableTab
import com.hoathinh3d.donghua.ui.common.MovieCardAdapter
import com.hoathinh3d.donghua.ui.common.MovieCardUiMeta

class FavoritesFragment : Fragment(), RefreshableTab, ChromeInsetsListener {

    private var _binding: FragmentFavoritesBinding? = null
    private val binding get() = _binding!!
    private val host: AppHost? get() = activity as? AppHost

    private lateinit var headerAdapter: FavoritesHeaderAdapter
    private lateinit var favAdapter: MovieCardAdapter
    private var headerBinding: ItemFavoritesHeaderBinding? = null
    private var currentSpan = 2
    private var lastFavThemeSig: String? = null
    private var lastFavMetaSig: String? = null
    private var latestFavCount = 0
    private var latestTotalNew = 0
    private var latestIsChecking = false
    private var latestPalette: ThemePalette? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentFavoritesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val h = host ?: return

        headerAdapter = FavoritesHeaderAdapter()
        favAdapter = MovieCardAdapter(
            fixedWidthDp = null,
            onSelect = { h.openMovieDetail(it) },
            onToggleFavorite = { h.toggleFavorite(it.id) },
            onLongSelect = { movie -> showFavoriteActions(h, movie) }
        )
        currentSpan = DeviceProfileResolver.gridSpanCount(h.getState().resolvedDevice)
        val glm = GridLayoutManager(requireContext(), currentSpan).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int): Int = if (position == 0) currentSpan else 1
            }
        }
        binding.rvFavorites.layoutManager = glm
        binding.rvFavorites.adapter = ConcatAdapter(headerAdapter, favAdapter)
        binding.rvFavorites.setItemViewCacheSize(if (DeviceProfileResolver.isUltraLowRamDevice(requireContext())) 6 else 10)
        if (DeviceProfileResolver.shouldUseReducedMotion(requireContext(), h.getState().resolvedDevice, h.getState().settings.reducedMotion)) {
            binding.rvFavorites.itemAnimator = null
        }

        binding.rvFavorites.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                host?.onMainContentScroll(dy, recyclerView.computeVerticalScrollOffset())
            }
        })
        refreshUi()
    }

    override fun onChromeInsetsChanged(topPx: Int, bottomPx: Int) {
        val b = _binding ?: return
        val h = host ?: return
        val hPad = ThemeManager.dp(
            requireContext(),
            when (h.getState().resolvedDevice) {
                com.hoathinh3d.donghua.data.model.ResolvedDeviceProfile.TV -> 22f
                com.hoathinh3d.donghua.data.model.ResolvedDeviceProfile.TABLET -> 18f
                com.hoathinh3d.donghua.data.model.ResolvedDeviceProfile.MOBILE -> 14f
            }
        )
        b.rvFavorites.setPadding(hPad, topPx, hPad, bottomPx)
    }

    private fun showFavoriteActions(h: AppHost, movie: com.hoathinh3d.donghua.data.model.DonghuaMovie) {
        val options = arrayOf(
            "▶ Xem ngay",
            "ℹ Chi tiết & Danh sách tập",
            "♡ Bỏ khỏi Yêu thích"
        )
        androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle(movie.title)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val prog = h.getState().watchHistory[movie.id]
                        if (prog != null) {
                            h.quickPlayMovie(movie, prog.episode, -1, prog.currentTime)
                        } else {
                            h.quickPlayMovie(movie, 1)
                        }
                    }
                    1 -> h.openMovieDetail(movie)
                    2 -> h.toggleFavorite(movie.id)
                }
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun bindHeaderViews(
        hb: ItemFavoritesHeaderBinding,
        p: ThemePalette,
        favCount: Int,
        totalNew: Int,
        isChecking: Boolean
    ) {
        val ctx = hb.root.context
        hb.favHeaderPanel.background = ThemeManager.glassPanelDrawable(ctx, p, 22f)
        hb.txtFavTitle.setTextColor(p.textMain)
        hb.txtFavSub.text = "$favCount phim đang theo dõi"
        hb.txtFavSub.setTextColor(p.textMuted)
        hb.txtFavNewBadge.visibility = if (totalNew > 0) View.VISIBLE else View.GONE
        hb.txtFavNewBadge.text = "+$totalNew tập mới"
        hb.txtFavNewBadge.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = ThemeManager.dp(ctx, 10f).toFloat()
            setColor(android.graphics.Color.parseColor("#10B981"))
        }

        hb.btnCheckFavUpdates.isEnabled = !isChecking && favCount > 0
        hb.btnCheckFavUpdates.text = if (isChecking) "Đang kiểm tra..." else "Kiểm tra tập mới"
        hb.btnCheckFavUpdates.background = ThemeManager.pillDrawable(ctx, p, false, 14f)
        hb.btnCheckFavUpdates.setTextColor(p.accentFrom)

        if (favCount == 0) {
            hb.txtEmptyFavorites.visibility = View.VISIBLE
            hb.txtEmptyFavorites.setTextColor(p.textMuted)
        } else {
            hb.txtEmptyFavorites.visibility = View.GONE
        }
    }

    override fun refreshUi() {
        val b = _binding ?: return
        val h = host ?: return
        val st = h.getState()
        val p = h.getPalette()
        val isTv = st.resolvedDevice == com.hoathinh3d.donghua.data.model.ResolvedDeviceProfile.TV
        val isLite = DeviceProfileResolver.shouldUseReducedMotion(
            requireContext(),
            st.resolvedDevice,
            st.settings.reducedMotion
        )
        val hPad = ThemeManager.dp(
            requireContext(),
            when (st.resolvedDevice) {
                com.hoathinh3d.donghua.data.model.ResolvedDeviceProfile.TV -> 22f
                com.hoathinh3d.donghua.data.model.ResolvedDeviceProfile.TABLET -> 18f
                com.hoathinh3d.donghua.data.model.ResolvedDeviceProfile.MOBILE -> 14f
            }
        )
        val (chromeTop, chromeBot) = h.getChromeInsets()
        b.rvFavorites.setPadding(hPad, chromeTop, hPad, chromeBot)

        val livePool = st.allMovies + st.trendingTop10 + st.activeGenreMovies.orEmpty() + st.remoteSearchResults
        val favMovies = st.favorites.distinct().map { favId ->
            val live = livePool.firstOrNull { it.id == favId || it.slug == favId }
            val snap = st.favoriteMoviesMap[favId]
            when {
                live != null -> if (live.id == favId) live else live.copy(id = favId)
                snap != null -> if (snap.id == favId) snap else snap.copy(id = favId)
                st.watchHistory[favId] != null -> h.resolveMovieForProgress(st.watchHistory.getValue(favId)).copy(id = favId)
                else -> com.hoathinh3d.donghua.data.model.DonghuaMovie(
                    id = favId,
                    title = favId.replace('-', ' ').ifBlank { "Hoạt Hình 3D" },
                    originalTitle = "Đã lưu Yêu thích",
                    slug = favId,
                    studio = st.activeSourceId,
                    latestEp = 1,
                    totalEp = 1,
                    rating = 9.5,
                    views = "Yêu thích",
                    viewsNum = 1.0,
                    quality = "HD",
                    audioModes = listOf("Thuyết Minh", "Vietsub"),
                    sources = listOf(st.activeSourceId),
                    genres = listOf("Tu Tiên"),
                    scheduleDay = "Hàng ngày",
                    scheduleTime = "10:00",
                    poster = ""
                )
            }
        }
        val totalNew = favMovies.sumOf { st.favoriteMetaMap[it.id]?.newEpCount ?: 0 }

        latestFavCount = favMovies.size
        latestTotalNew = totalNew
        latestIsChecking = st.isCheckingFavUpdates
        latestPalette = p

        val desiredSpan = DeviceProfileResolver.gridSpanCount(st.resolvedDevice)
        if (desiredSpan != currentSpan) {
            currentSpan = desiredSpan
            (b.rvFavorites.layoutManager as? GridLayoutManager)?.spanCount = desiredSpan
        }

        headerBinding?.let {
            bindHeaderViews(
                it,
                p,
                latestFavCount,
                latestTotalNew,
                latestIsChecking
            )
        }

        favAdapter.palette = p
        favAdapter.isTvMode = isTv
        favAdapter.reducedMotion = isLite
        favAdapter.metaProvider = { m, _ ->
            MovieCardUiMeta(
                isFavorite = true,
                progressPct = st.watchHistory[m.id]?.progressPct,
                newEpBadge = st.favoriteMetaMap[m.id]?.newEpCount
            )
        }
        val favIdSet = st.favorites.toSet()
        val themeSig = "${p.preset.wireValue}|${p.isDark}|${p.glassOpacityPct}|$isTv|$isLite"
        val metaSig = buildString {
            append(favIdSet.joinToString(",") { id -> "$id:${st.watchHistory[id]?.progressPct ?: -1}" }).append('|')
            append(st.favoriteMetaMap.entries.filter { favIdSet.contains(it.key) }.joinToString(",") { "${it.key}:${it.value.newEpCount}" })
        }
        favAdapter.submitList(favMovies) {
            if (_binding == null) return@submitList
            when {
                themeSig != lastFavThemeSig -> {
                    lastFavThemeSig = themeSig
                    lastFavMetaSig = metaSig
                    favAdapter.notifyDataSetChanged()
                }
                metaSig != lastFavMetaSig -> {
                    lastFavMetaSig = metaSig
                    if (favAdapter.itemCount > 0) {
                        favAdapter.notifyItemRangeChanged(0, favAdapter.itemCount, MovieCardAdapter.PAYLOAD_META)
                    }
                }
            }
        }
    }

    private inner class FavoritesHeaderAdapter : RecyclerView.Adapter<FavoritesHeaderAdapter.VH>() {
        inner class VH(val hb: ItemFavoritesHeaderBinding) : RecyclerView.ViewHolder(hb.root)

        override fun getItemCount(): Int = 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val hb = ItemFavoritesHeaderBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            headerBinding = hb
            hb.btnCheckFavUpdates.setOnClickListener { host?.checkFavoritesNewEpisodes() }
            return VH(hb)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val h = host ?: return
            val p = latestPalette ?: h.getPalette()
            bindHeaderViews(holder.hb, p, latestFavCount, latestTotalNew, latestIsChecking)
        }
    }

    override fun onDestroyView() {
        lastFavThemeSig = null
        lastFavMetaSig = null
        headerBinding = null
        _binding = null
        super.onDestroyView()
    }
}
