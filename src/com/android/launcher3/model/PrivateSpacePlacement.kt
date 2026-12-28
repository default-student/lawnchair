/*
 * Copyright (C) 2024 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.launcher3.model

import android.content.ContentValues
import android.content.Context
import android.provider.BaseColumns
import android.util.LongSparseArray
import android.widget.Toast
import app.lawnchair.util.PrivateSpaceUtils
import com.android.launcher3.LauncherSettings.Favorites
import com.android.launcher3.R
import com.android.launcher3.logging.FileLog
import com.android.launcher3.model.data.ItemInfo
import com.android.launcher3.util.Executors.MAIN_EXECUTOR

/**
 * Workspace placement for private space items, kept out of [LoaderTask] so that the loader carries
 * only the call sites.
 *
 * While the private space is locked its pinned icons are not shown, so their cells look empty and
 * the user may drop something onto one. Two rows then name the same cell, and the loader's ordinary
 * overlap handling would delete whichever it reached second - by cursor order, that is usually the
 * item the user just placed. So private items claim no cell during the cursor pass; they are placed
 * here afterwards, once every visible item has settled, and relocated rather than deleted when their
 * cell has gone.
 */
object PrivateSpacePlacement {

    private const val TAG = "PrivateSpacePlacement"

    /**
     * Gives a final position to items that were read without claiming a cell.
     *
     * An item keeps its stored cell whenever that cell is still free; otherwise it moves to the
     * first free one and the move is written back so it survives the next load. Deleting instead
     * would be unrecoverable, as the app cannot be re-pinned until the space is unlocked.
     */
    @JvmStatic
    fun placeDeferredItems(context: Context, dbController: ModelDbController, c: LoaderCursor) {
        val deferred = c.deferredPlacements
        if (deferred.isEmpty()) return

        val relocated = mutableListOf<CharSequence>()

        // Every item whose stored cell is still free takes it before anything is relocated.
        // Relocating in the same pass hands a displaced item the first cell that looks vacant,
        // which may be the stored cell of a deferred item further down the list - that one then
        // has to move as well, and a single conflict shuffles icons that had no conflict at all.
        val displaced = deferred.filter { info ->
            try {
                !c.claimPlacement(info)
            } catch (t: Throwable) {
                FileLog.e(TAG, "could not place id=${info.id}, $t")
                false
            }
        }

        for (info in displaced) {
            // The whole body is guarded: this runs per item during the workspace load, and letting
            // anything escape would abort the load rather than lose a single icon.
            try {
                val coords = c.findVacantWorkspaceCell(info.spanX, info.spanY)
                FileLog.d(
                    TAG,
                    "relocating id=${info.id}" +
                        " from (${info.screenId}:${info.cellX},${info.cellY})" +
                        " to (${coords[0]}:${coords[1]},${coords[2]})",
                )
                info.container = Favorites.CONTAINER_DESKTOP
                info.screenId = coords[0]
                info.cellX = coords[1]
                info.cellY = coords[2]
                c.claimPlacement(info)
                persistPosition(dbController, info)

                // Only name an item the user can actually see. While the space is locked this icon
                // is not on the workspace at all, and announcing "moved <private app>" would hand
                // its name to whoever is holding the phone - the exact disclosure that hiding it is
                // meant to prevent, and one provokable at will by dropping icons on empty cells.
                val title = info.title
                if (title != null &&
                    !PrivateSpaceUtils.isHiddenWhileLocked(context, info)
                ) {
                    relocated.add(title)
                }
            } catch (t: Throwable) {
                // The row is left alone and gets another chance next load; if it stays
                // overlapping and later becomes visible, bind-time collision handling removes it.
                FileLog.e(TAG, "could not place id=${info.id}, $t")
            }
        }
        notifyRelocated(context, relocated)
    }

    private fun persistPosition(dbController: ModelDbController, info: ItemInfo) {
        val values = ContentValues().apply {
            put(Favorites.CONTAINER, info.container)
            put(Favorites.SCREEN, info.screenId)
            put(Favorites.CELLX, info.cellX)
            put(Favorites.CELLY, info.cellY)
        }
        dbController.update(
            values,
            "${BaseColumns._ID}= ?",
            arrayOf(info.id.toString()),
        )
    }

    /** Tells the user which icons had to move, so a shifted home screen is not a mystery. */
    private fun notifyRelocated(context: Context, relocated: List<CharSequence>) {
        if (relocated.isEmpty()) return
        val message = if (relocated.size == 1) {
            context.getString(R.string.private_space_item_relocated, relocated[0])
        } else {
            context.getString(R.string.private_space_items_relocated, relocated.size)
        }
        MAIN_EXECUTOR.execute { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
    }

    /**
     * Records every profile the loader knows about but could not query as locked.
     *
     * A hidden private profile is absent from [com.android.launcher3.pm.UserCache], so nothing else
     * fills in its entry, and its pinned deep shortcuts would then read a missing value.
     */
    @JvmStatic
    fun markUnreachableUsersLocked(
        userManagerState: UserManagerState,
        unlockedUsers: LongSparseArray<Boolean>,
    ) {
        val allUsers = userManagerState.allUsers
        for (i in allUsers.size() - 1 downTo 0) {
            val serialNo = allUsers.keyAt(i)
            if (unlockedUsers.get(serialNo) == null) {
                unlockedUsers.put(serialNo, false)
            }
        }
    }
}
