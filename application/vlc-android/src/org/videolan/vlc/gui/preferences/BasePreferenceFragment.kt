/*
 * *************************************************************************
 *  BasePreferenceFragment.java
 * **************************************************************************
 *  Copyright © 2015 VLC authors and VideoLAN
 *  Author: Geoffrey Métais
 *
 *  This program is free software; you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation; either version 2 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program; if not, write to the Free Software
 *  Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston MA 02110-1301, USA.
 *  ***************************************************************************
 */

package org.videolan.vlc.gui.preferences

import android.annotation.SuppressLint
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.RecyclerView
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceGroupAdapter
import org.videolan.resources.util.parcelable
import org.videolan.tools.Settings
import org.videolan.vlc.R
import org.videolan.vlc.gui.helpers.resolveVlcAccentColor
import org.videolan.vlc.gui.preferences.hack.MultiSelectListPreferenceDialogFragmentCompat
import org.videolan.vlc.gui.preferences.search.PreferenceItem
import org.videolan.vlc.gui.view.NumberPickerPreference
import org.videolan.vlc.gui.view.NumberPickerPreferenceDialog

abstract class BasePreferenceFragment : PreferenceFragmentCompat() {

    protected abstract fun getXml(): Int
    protected abstract fun getTitleId(): Int

    override fun onCreatePreferences(bundle: Bundle?, s: String?) {
        addPreferencesFromResource(getXml())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val settings = Settings.getInstance(requireActivity())
        PreferenceVisibilityManager.manageVisibility(settings, preferenceScreen, false)
    }

    override fun onStart() {
        super.onStart()
        (activity as? PreferencesActivity)?.let {
            it.expandBar()
            if (it.supportActionBar != null && getTitleId() != 0)
                it.supportActionBar!!.title = getString(getTitleId())
        }
    }

    protected fun loadFragment(fragment: Fragment) {
        requireActivity().supportFragmentManager.beginTransaction().replace(R.id.fragment_placeholder, fragment)
                .addToBackStack("main")
                .commit()
    }

    override fun onDisplayPreferenceDialog(preference: Preference) {
        if (preference is MultiSelectListPreference) {
            val dialogFragment = MultiSelectListPreferenceDialogFragmentCompat.newInstance(preference.key)
            dialogFragment.setTargetFragment(this, 0)
            dialogFragment.show(parentFragmentManager, DIALOG_FRAGMENT_TAG)
            return
        }
        if (preference is NumberPickerPreference) {
            val dialog = NumberPickerPreferenceDialog.newInstance(preference.key)
            dialog.setTargetFragment(this, 0)
            dialog.show(parentFragmentManager, DIALOG_FRAGMENT_TAG)
            return
        }
        super.onDisplayPreferenceDialog(preference)
    }


    @SuppressLint("RestrictedApi")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setDivider(null)
        setDividerHeight(0)
        val density = resources.displayMetrics.density
        val padH = (12 * density).toInt()
        val padV = (8 * density).toInt()
        val groupGap = (10 * density).toInt()
        val catTopGap = (12 * density).toInt()
        val cardPadH = (14 * density).toInt()
        val cardPadV = (11 * density).toInt()
        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

        val singleRes = if (isDark) R.drawable.modern_pref_card_dark else R.drawable.modern_pref_card_light
        val topRes = if (isDark) R.drawable.modern_pref_group_top_dark else R.drawable.modern_pref_group_top_light
        val midRes = if (isDark) R.drawable.modern_pref_group_mid_dark else R.drawable.modern_pref_group_mid_light
        val bottomRes = if (isDark) R.drawable.modern_pref_group_bottom_dark else R.drawable.modern_pref_group_bottom_light
        val rippleRes = if (isDark) R.drawable.modern_ripple_clipped_dark else R.drawable.modern_ripple_clipped_light
        val dividerColor = if (isDark) Color.parseColor("#18FFFFFF") else Color.parseColor("#12000000")
        val dividerPaint = Paint().apply {
            color = dividerColor
            strokeWidth = density * 1f
        }

        val isCategoryAt: (RecyclerView.Adapter<*>?, Int) -> Boolean = { adapter, pos ->
            if (adapter is PreferenceGroupAdapter && pos in 0 until adapter.itemCount) {
                adapter.getItem(pos) is PreferenceCategory
            } else false
        }

        listView?.apply {
            clipToPadding = false
            setPadding(padH, padV, padH, padV + (18 * density).toInt())
            addItemDecoration(object : RecyclerView.ItemDecoration() {
                override fun onDrawOver(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
                    val adapter = parent.adapter ?: return
                    val inset = 14f * density
                    for (i in 0 until parent.childCount) {
                        val child = parent.getChildAt(i)
                        val pos = parent.getChildAdapterPosition(child)
                        if (pos == RecyclerView.NO_POSITION) continue
                        if (isCategoryAt(adapter, pos)) continue
                        val nextIsItem = (pos + 1 < adapter.itemCount) && !isCategoryAt(adapter, pos + 1)
                        if (nextIsItem) {
                            val y = child.bottom.toFloat()
                            c.drawLine(child.left + inset, y, child.right - inset, y, dividerPaint)
                        }
                    }
                }
            })
            addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
                override fun onChildViewAttachedToWindow(child: View) {
                    val vh = findContainingViewHolder(child)
                    val pos = vh?.bindingAdapterPosition ?: RecyclerView.NO_POSITION
                    val prefAdapter = adapter
                    val isCategory = if (prefAdapter is PreferenceGroupAdapter && pos in 0 until prefAdapter.itemCount) {
                        prefAdapter.getItem(pos) is PreferenceCategory
                    } else {
                        child !is ViewGroup || (child.findViewById<View>(android.R.id.summary) == null && !child.isClickable && !child.isFocusable)
                    }
                    val lp = child.layoutParams as? ViewGroup.MarginLayoutParams
                    if (isCategory) {
                        if (lp != null) {
                            lp.topMargin = if (pos > 0) catTopGap else 0
                            lp.bottomMargin = (4 * density).toInt()
                            child.layoutParams = lp
                        }
                        child.background = null
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            child.foreground = null
                        }
                        child.alpha = 1f
                        child.setPadding((6 * density).toInt(), (8 * density).toInt(), (6 * density).toInt(), (2 * density).toInt())
                        child.findViewById<TextView>(android.R.id.title)?.setTextColor(requireContext().resolveVlcAccentColor())
                    } else if (child.findViewById<View>(android.R.id.title) != null) {
                        val prevIsItem = pos > 0 && !isCategoryAt(prefAdapter, pos - 1)
                        val nextIsItem = prefAdapter != null && (pos + 1 < prefAdapter.itemCount) && !isCategoryAt(prefAdapter, pos + 1)
                        val bgRes = when {
                            !prevIsItem && !nextIsItem -> singleRes
                            !prevIsItem && nextIsItem -> topRes
                            prevIsItem && nextIsItem -> midRes
                            else -> bottomRes
                        }
                        if (lp != null) {
                            lp.topMargin = 0
                            lp.bottomMargin = if (nextIsItem) 0 else groupGap
                            child.layoutParams = lp
                        }
                        child.setBackgroundResource(bgRes)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            child.foreground = ContextCompat.getDrawable(requireContext(), rippleRes)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                            child.clipToOutline = true
                        }
                        child.setPadding(cardPadH, cardPadV, cardPadH, cardPadV)
                        child.alpha = if (child.isEnabled) 1f else 0.55f
                        if (child.isClickable) {
                            org.videolan.vlc.gui.helpers.SpringTouchHelper.attach(child, 0.98f, 1.0f)
                        }
                    }
                }
                override fun onChildViewDetachedFromWindow(child: View) {}
            })
        }
        arguments?.parcelable<PreferenceItem>(EXTRA_PREF_END_POINT)?.let { endPoint ->
            selectPreference(endPoint.key)
        }
    }

    companion object {

        private const val DIALOG_FRAGMENT_TAG = "android.support.v7.preference.PreferenceFragment.DIALOG"
    }

    private fun selectPreference(key: String) {
        scrollToPreference(key)
        findPreference<Preference>(key)?.isSelectable = true
        listView?.postDelayed({
            (listView?.adapter as? PreferenceGroup.PreferencePositionCallback)?.let { adapter ->
                listView?.findViewHolderForAdapterPosition(adapter.getPreferenceAdapterPosition(key))?.itemView?.let { itemView ->
                    listView?.postDelayed({
                        itemView.isPressed = true
                    }, 600)
                }
            }
        }, 200)
    }
}
