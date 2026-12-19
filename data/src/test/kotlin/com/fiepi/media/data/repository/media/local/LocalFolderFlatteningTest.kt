/*
 * IsekaiPlayer - Sovereign above myriad realms; shatter every mortal cipher.
 * Copyright (C) 2026 onlymash
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.fiepi.media.data.repository.media.local

import com.fiepi.media.data.repository.media.MediaFileSorter
import com.fiepi.media.domain.model.media.MediaFile
import com.fiepi.media.domain.model.preferences.MediaOptions
import com.fiepi.media.domain.model.preferences.SortOrder
import com.fiepi.media.domain.model.preferences.SortType
import com.fiepi.media.domain.model.source.SourceType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalFolderFlatteningTest {

    @Test
    fun resolveFlatLeafFolders_flattensNestedAndIsolatesVolumes() {
        val allParents = setOf(
            "/storage/emulated/0",
            "/storage/emulated/0/Movies/Anime/ShowA/Season1",
            "/storage/emulated/0/Movies/Anime/ShowA/Season1/",
            "/storage/emulated/0/Movies/Anime",
            "/storage/emulated/0/DCIM/Camera",
            "/storage/1234-5678/Videos/Clips",
            ""
        )

        val internalFolders = resolveFlatLeafFolders(allParents, "/storage/emulated/0/")
        assertEquals(
            setOf(
                "/storage/emulated/0/Movies/Anime/ShowA/Season1",
                "/storage/emulated/0/Movies/Anime",
                "/storage/emulated/0/DCIM/Camera"
            ),
            internalFolders.toSet()
        )
        assertEquals(3, internalFolders.size)

        val sdFolders = resolveFlatLeafFolders(allParents, "/storage/1234-5678")
        assertEquals(listOf("/storage/1234-5678/Videos/Clips"), sdFolders)
    }

    @Test
    fun resolveFlatLeafFolders_nullRootIncludesAllNonBlankNormalizedFolders() {
        val allParents = setOf(
            "/storage/emulated/0/Download/",
            "/storage/1234-5678/Movies",
            ""
        )
        val result = resolveFlatLeafFolders(allParents, null)
        assertEquals(
            setOf("/storage/emulated/0/Download", "/storage/1234-5678/Movies"),
            result.toSet()
        )
    }

    @Test
    fun isLocalRootView_handlesNullTrailingSlashesAndSubdirectories() {
        assertTrue(isLocalRootView(null, "/storage/emulated/0"))
        assertTrue(isLocalRootView("", "/storage/emulated/0"))
        assertTrue(isLocalRootView("/storage/emulated/0", "/storage/emulated/0"))
        assertTrue(isLocalRootView("/storage/emulated/0/", "/storage/emulated/0"))
        assertTrue(isLocalRootView("/storage/emulated/0", "/storage/emulated/0/"))
        assertFalse(isLocalRootView("/storage/emulated/0/Movies", "/storage/emulated/0"))
        assertFalse(isLocalRootView("/storage/emulated/0/Movies", null))
    }

    @Test
    fun mediaFileSorter_tieBreaksSameNamedFoldersByPath() {
        val showBSeason1 = MediaFile.Folder(
            path = "/storage/emulated/0/ShowB/Season1",
            name = "Season1",
            sourceType = SourceType.Local
        )
        val showASeason1 = MediaFile.Folder(
            path = "/storage/emulated/0/ShowA/Season1",
            name = "Season1",
            sourceType = SourceType.Local
        )

        val sortedAsc = MediaFileSorter.sort(
            listOf(showBSeason1, showASeason1),
            MediaOptions(sortType = SortType.Name, sortOrder = SortOrder.Ascending)
        )
        assertEquals(listOf(showASeason1, showBSeason1), sortedAsc)

        val sortedDesc = MediaFileSorter.sort(
            listOf(showASeason1, showBSeason1),
            MediaOptions(sortType = SortType.Name, sortOrder = SortOrder.Descending)
        )
        assertEquals(listOf(showBSeason1, showASeason1), sortedDesc)
    }
}
