/*
 * Copyright (C) 2026 Harmony Project
 *
 * SPDX-License-Identifier: GPL-3.0
 */

package com.kraata.harmony.playback

import android.content.Context
import android.os.Looper
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.test.core.app.ApplicationProvider
import com.kraata.harmony.db.InternalDatabase
import com.kraata.harmony.db.MusicDatabase
import com.kraata.harmony.db.entities.SongEntity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadUtilTest {
    private lateinit var context: Context
    private lateinit var database: MusicDatabase
    private lateinit var util: DownloadUtil

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = InternalDatabase.newTestInstance(context, "download-util-test.db")
        val databaseProvider = StandaloneDatabaseProvider(context)
        util = DownloadUtil(
            context,
            database,
            databaseProvider,
            SimpleCache(context.filesDir.resolve("dl-cache"), NoOpCacheEvictor(), databaseProvider),
            SimpleCache(context.filesDir.resolve("player-cache"), NoOpCacheEvictor(), databaseProvider),
        )
    }

    @After
    fun tearDown() {
        // drain runnables DownloadManager queued on the main looper
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun deleteClearsStuckEntryEvenWithoutFile() = runBlocking {
        awaitInitialRescan()
        // stuck state: row with a localPath, file gone, invisible to rescan
        database.awaitTransaction {
            insert(SongEntity(id = "stuck1", title = "gone", localPath = "/nonexistent/gone.mka"))
        }
        util.downloads.value = mapOf("stuck1" to DownloadUtil.STATE_DOWNLOADING)

        util.delete(SongEntity(id = "stuck1", title = "gone", localPath = "/nonexistent/gone.mka"))

        assertFalse(util.downloads.value.containsKey("stuck1"))
        withTimeout(3000) {
            while (database.song("stuck1").first()?.song?.localPath != null) delay(20)
        }
    }

    /** init() launches rescanDownloads once; wait so it cannot race with the test. */
    private suspend fun awaitInitialRescan() {
        val deadline = System.currentTimeMillis() + 3000
        var seen = false
        while (System.currentTimeMillis() < deadline) {
            if (util.isProcessingDownloads.value) seen = true
            else if (seen) return
            delay(5)
        }
    }
}