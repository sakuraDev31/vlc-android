/*****************************************************************************
 * VLCInstance.java
 *
 * Copyright © 2011-2014 VLC authors and VideoLAN
 *
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston MA 02110-1301, USA.
 */

package org.videolan.resources

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.videolan.libvlc.FactoryManager
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.interfaces.ILibVLC
import org.videolan.libvlc.interfaces.ILibVLCFactory
import org.videolan.libvlc.util.VLCUtil
import org.videolan.medialibrary.interfaces.Medialibrary
import org.videolan.resources.VLCInstance.init
import org.videolan.resources.util.VLCCrashHandler
import org.videolan.tools.AppDiagnostics
import org.videolan.tools.SingletonHolder

object VLCInstance : SingletonHolder<ILibVLC, Context>({ init(it.applicationContext) }) {
    const val TAG = "VLC/UiTools/VLCInstance"

    @SuppressLint("StaticFieldLeak")
    private lateinit var sLibVLC: ILibVLC

    private val libVLCFactory= FactoryManager.getFactory(ILibVLCFactory.factoryId) as ILibVLCFactory

    @Throws(IllegalStateException::class)
    fun init(ctx: Context) : ILibVLC {
        Thread.setDefaultUncaughtExceptionHandler(VLCCrashHandler())
        AppDiagnostics.ensureGlobalCrashHandler()

        if (!VLCUtil.hasCompatibleCPU(ctx)) {
            Log.e(TAG, VLCUtil.getErrorMsg())
            AppDiagnostics.logEvent("APP", "LibVLC incompatible CPU", VLCUtil.getErrorMsg(), AppDiagnostics.Level.ERROR, force = true)
            throw IllegalStateException("LibVLC initialisation failed: " + VLCUtil.getErrorMsg())
        }

        // TODO change LibVLC signature to accept a List instead of an ArrayList
        sLibVLC = libVLCFactory.getFromOptions(ctx, VLCOptions.libOptions)
        AppDiagnostics.logEvent("AUDIO", "LibVLC initialized", "options=${VLCOptions.libOptions.size}")
        return sLibVLC
    }

    @Throws(IllegalStateException::class)
    suspend fun restart() = withContext(Dispatchers.IO) {
        synchronized(this@VLCInstance) {
            val ctx = AppContextProvider.appContext
            if (!VLCUtil.hasCompatibleCPU(ctx)) {
                throw IllegalStateException("LibVLC initialisation failed: " + VLCUtil.getErrorMsg())
            }
            val oldLibVLC = if (::sLibVLC.isInitialized) sLibVLC else null
            val newLibVLC = libVLCFactory.getFromOptions(ctx, VLCOptions.libOptions)
            sLibVLC = newLibVLC
            instance = newLibVLC
            Medialibrary.getInstance().setLibVLCInstance((newLibVLC as LibVLC).instance)
            oldLibVLC?.release()
            AppDiagnostics.logEvent("AUDIO", "LibVLC restarted", "reloaded audio/video options")
        }
    }

    fun testCompatibleCPU(context: Context): Boolean {
        return VLCUtil.hasCompatibleCPU(context)
    }
}
