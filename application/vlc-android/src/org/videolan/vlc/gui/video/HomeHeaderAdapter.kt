package org.videolan.vlc.gui.video

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.recyclerview.widget.RecyclerView
import org.videolan.medialibrary.Tools
import org.videolan.medialibrary.interfaces.media.MediaWrapper
import org.videolan.vlc.PlaybackService
import org.videolan.vlc.R
import org.videolan.vlc.gui.helpers.SpringTouchHelper
import org.videolan.vlc.gui.helpers.UiTools
import org.videolan.vlc.gui.helpers.loadImage
import org.videolan.vlc.gui.helpers.resolveVlcAccentColor
import org.videolan.vlc.util.generateResolutionClass

/**
 * Header adapter for the Home screen inside VideoGridFragment, rendering
 * the search pill, Now Playing / Resume hero card, quick shortcuts row, and
 * the "Your Media" section bar.
 */
class HomeHeaderAdapter(
    private val callbacks: Callbacks
) : RecyclerView.Adapter<HomeHeaderAdapter.HeaderViewHolder>() {

    interface Callbacks {
        fun onSearchClick()
        fun onDisplaySettingsClick()
        fun onHeroCardClick()
        fun onHeroPlayClick()
        fun onHeroPrevClick()
        fun onHeroNextClick()
        fun onHeroAudioClick()
        fun onHeroCastClick()
        fun onShortcutAudio()
        fun onShortcutFolders()
        fun onShortcutPlaylists()
        fun onShortcutDownloads()
        fun onShortcutNetwork()
        fun onViewModeToggle()
    }

    data class HeroState(
        val media: MediaWrapper? = null,
        val isPlaying: Boolean = false,
        val isLiveSession: Boolean = false,
        val positionMs: Long = 0L,
        val lengthMs: Long = 0L,
        val mediaCount: Int = 0,
        val sortLabel: String = "Latest",
        val isListMode: Boolean = false
    )

    private var state = HeroState()

    fun updateState(transform: (HeroState) -> HeroState) {
        state = transform(state)
        notifyItemChanged(0)
    }

    override fun getItemCount() = 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HeaderViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.home_header, parent, false)
        return HeaderViewHolder(view)
    }

    override fun onBindViewHolder(holder: HeaderViewHolder, position: Int) {
        holder.bind(state)
    }

    inner class HeaderViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val searchPill: View = view.findViewById(R.id.home_search_pill)
        private val searchMic: View = view.findViewById(R.id.home_search_mic)
        private val searchFilter: View = view.findViewById(R.id.home_search_filter)
        private val heroCard: View = view.findViewById(R.id.home_hero_card)
        private val heroCover: ImageView = view.findViewById(R.id.home_hero_cover)
        private val heroBadgeText: TextView = view.findViewById(R.id.home_hero_badge_text)
        private val heroTime: TextView = view.findViewById(R.id.home_hero_time)
        private val heroQuality: TextView = view.findViewById(R.id.home_hero_quality)
        private val heroTitle: TextView = view.findViewById(R.id.home_hero_title)
        private val heroSubtitle: TextView = view.findViewById(R.id.home_hero_subtitle)
        private val heroProgress: ProgressBar = view.findViewById(R.id.home_hero_progress)
        private val heroPrev: ImageButton = view.findViewById(R.id.home_hero_prev)
        private val heroPlayContainer: View = view.findViewById(R.id.home_hero_play_container)
        private val heroPlay: ImageView = view.findViewById(R.id.home_hero_play)
        private val heroNext: ImageButton = view.findViewById(R.id.home_hero_next)
        private val heroAudio: ImageButton = view.findViewById(R.id.home_hero_audio)
        private val heroCast: ImageButton = view.findViewById(R.id.home_hero_cast)
        private val shortcutAudio: View = view.findViewById(R.id.shortcut_audio)
        private val shortcutFolders: View = view.findViewById(R.id.shortcut_folders)
        private val shortcutPlaylists: View = view.findViewById(R.id.shortcut_playlists)
        private val shortcutDownloads: View = view.findViewById(R.id.shortcut_downloads)
        private val shortcutNetwork: View = view.findViewById(R.id.shortcut_network)
        private val mediaCount: TextView = view.findViewById(R.id.home_media_count)
        private val sortBtn: TextView = view.findViewById(R.id.home_sort_btn)
        private val viewToggle: ImageButton = view.findViewById(R.id.home_view_toggle)

        init {
            SpringTouchHelper.attach(searchPill, 0.98f, 1.5f)
            SpringTouchHelper.attach(heroCard, 0.98f, 2f)
            SpringTouchHelper.attach(heroPlayContainer, 0.88f, 1f)
            listOf(shortcutAudio, shortcutFolders, shortcutPlaylists, shortcutDownloads, shortcutNetwork).forEach {
                SpringTouchHelper.attach(it, 0.92f, 2f)
            }
            searchPill.setOnClickListener { callbacks.onSearchClick() }
            searchMic.setOnClickListener { callbacks.onSearchClick() }
            searchFilter.setOnClickListener { callbacks.onDisplaySettingsClick() }
            heroCard.setOnClickListener { callbacks.onHeroCardClick() }
            heroPlayContainer.setOnClickListener { callbacks.onHeroPlayClick() }
            heroPrev.setOnClickListener { callbacks.onHeroPrevClick() }
            heroNext.setOnClickListener { callbacks.onHeroNextClick() }
            heroAudio.setOnClickListener { callbacks.onHeroAudioClick() }
            heroCast.setOnClickListener { callbacks.onHeroCastClick() }
            shortcutAudio.setOnClickListener { callbacks.onShortcutAudio() }
            shortcutFolders.setOnClickListener { callbacks.onShortcutFolders() }
            shortcutPlaylists.setOnClickListener { callbacks.onShortcutPlaylists() }
            shortcutDownloads.setOnClickListener { callbacks.onShortcutDownloads() }
            shortcutNetwork.setOnClickListener { callbacks.onShortcutNetwork() }
            sortBtn.setOnClickListener { callbacks.onDisplaySettingsClick() }
            viewToggle.setOnClickListener { callbacks.onViewModeToggle() }
        }

        fun bind(s: HeroState) {
            val ctx = itemView.context
            ViewCompat.setBackgroundTintList(heroPlayContainer, ColorStateList.valueOf(ctx.resolveVlcAccentColor()))
            mediaCount.text = ctx.getString(R.string.home_items_count, s.mediaCount)
            sortBtn.text = "${s.sortLabel} ▾"
            viewToggle.setImageResource(if (s.isListMode) R.drawable.ic_view_grid else R.drawable.ic_view_list)

            val mw = s.media
            if (mw == null) {
                heroCover.setImageDrawable(UiTools.getDefaultVideoDrawable(ctx))
                heroBadgeText.text = ctx.getString(R.string.home_resume_badge)
                heroTime.text = ""
                heroQuality.visibility = View.GONE
                heroTitle.text = ctx.getString(R.string.home_no_playback_title)
                heroSubtitle.text = ctx.getString(R.string.home_no_playback_subtitle)
                heroProgress.progress = 0
                heroPlay.setImageResource(R.drawable.ic_play_player)
                return
            }

            loadImage(heroCover, mw)
            heroBadgeText.text = ctx.getString(if (s.isLiveSession) R.string.home_now_playing else R.string.home_resume_badge)
            val total = s.lengthMs.takeIf { it > 0L } ?: mw.length
            val pos = s.positionMs.coerceAtLeast(0L)
            heroTime.text = if (total > 0L) "${Tools.millisToString(pos)} / ${Tools.millisToString(total)}" else ""

            val res = generateResolutionClass(mw.width, mw.height)
            if (res.isNullOrBlank()) {
                heroQuality.visibility = View.GONE
            } else {
                heroQuality.visibility = View.VISIBLE
                heroQuality.text = res
            }

            heroTitle.text = mw.title
            heroSubtitle.text = buildString {
                if (!res.isNullOrBlank()) append("$res · ")
                if (pos > 0L) append("Resume playback from ${Tools.millisToString(pos)}")
                else if (total > 0L) append(Tools.millisToString(total))
                else append(mw.fileName ?: "")
            }
            heroProgress.progress = if (total > 0L) ((pos * 1000L) / total).toInt().coerceIn(0, 1000) else 0
            heroPlay.setImageResource(if (s.isPlaying) R.drawable.ic_pause_player else R.drawable.ic_play_player)
            val hasQueue = PlaybackService.hasRenderer() || s.isLiveSession
            heroPrev.alpha = if (hasQueue) 1f else 0.65f
            heroNext.alpha = if (hasQueue) 1f else 0.65f
        }
    }
}
