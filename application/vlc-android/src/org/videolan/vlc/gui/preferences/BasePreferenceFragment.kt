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

import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.RecyclerView
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import org.videolan.resources.util.parcelable
import org.videolan.tools.Settings
import org.videolan.vlc.R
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


    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setDivider(null)
        setDividerHeight(0)
        val density = resources.displayMetrics.density
        val padH = (12 * density).toInt()
        val padV = (8 * density).toInt()
        val cardGap = (8 * density).toInt()
        val catTopGap = (10 * density).toInt()
        val cardPadH = (14 * density).toInt()
        val cardPadV = (10 * density).toInt()
        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val cardRes = if (isDark) R.drawable.modern_pref_card_dark else R.drawable.modern_pref_card_light
        val rippleRes = if (isDark) R.drawable.modern_ripple_16dp else R.drawable.modern_ripple_16dp_light
        listView?.apply {
            clipToPadding = false
            setPadding(padH, padV, padH, padV + (16 * density).toInt())
            addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
                override fun onChildViewAttachedToWindow(child: View) {
                    val vh = findContainingViewHolder(child)
                    val pos = vh?.bindingAdapterPosition ?: RecyclerView.NO_POSITION
                    val isCategory = child !is ViewGroup || child.findViewById<View>(android.R.id.summary) == null && child.findViewById<View>(android.R.id.widget_frame) == null && !child.isClickable && !child.isFocusable
                    val lp = child.layoutParams as? ViewGroup.MarginLayoutParams
                    if (lp != null) {
                        lp.topMargin = if (isCategory && pos > 0) catTopGap else 0
                        lp.bottomMargin = if (isCategory) (4 * density).toInt() else cardGap
                        child.layoutParams = lp
                    }
                    if (!isCategory && child.findViewById<View>(android.R.id.title) != null) {
                        child.setBackgroundResource(cardRes)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            child.foreground = ContextCompat.getDrawable(requireContext(), rippleRes)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                            child.clipToOutline = true
                        }
                        child.setPadding(cardPadH, cardPadV, cardPadH, cardPadV)
                        child.alpha = if (child.isEnabled) 1f else 0.55f
                        if (child.isClickable) {
                            org.videolan.vlc.gui.helpers.SpringTouchHelper.attach(child, 0.97f, 1.5f)
                        }
                    } else if (isCategory) {
                        child.background = null
                        child.alpha = 1f
                        child.setPadding((4 * density).toInt(), (6 * density).toInt(), (4 * density).toInt(), (2 * density).toInt())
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
