/*
 * Copyright (C) 2026 Harmony Project
 *
 * SPDX-License-Identifier: GPL-3.0
 */

package com.kraata.harmony.playback

import android.net.Uri
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DownloadFailureClassifierTest {
    @Test
    fun http403IsTransient() = assertTrue(isTransientDownloadFailure(http(403)))

    @Test
    fun http408And429And5xxAreTransient() {
        assertTrue(isTransientDownloadFailure(http(408)))
        assertTrue(isTransientDownloadFailure(http(429)))
        assertTrue(isTransientDownloadFailure(http(500)))
        assertTrue(isTransientDownloadFailure(http(503)))
    }

    @Test
    fun http404And410ArePermanent() {
        assertFalse(isTransientDownloadFailure(http(404)))
        assertFalse(isTransientDownloadFailure(http(410)))
    }

    @Test
    fun ioNetworkFailuresAreTransient() {
        assertTrue(isTransientDownloadFailure(UnknownHostException("dns")))
        assertTrue(isTransientDownloadFailure(SocketTimeoutException("timeout")))
        assertTrue(isTransientDownloadFailure(ConnectException("refused")))
    }

    @Test
    fun resolutionAndUnknownFailuresArePermanent() {
        assertFalse(isTransientDownloadFailure(Exception("Could not find stream url")))
        assertFalse(isTransientDownloadFailure(IllegalStateException("bad response")))
        assertFalse(isTransientDownloadFailure(null))
    }

    private fun http(code: Int) = InvalidResponseCodeException(
        code,
        null,
        null,
        emptyMap(),
        DataSpec(Uri.parse("https://example.com/audio.mka")),
        ByteArray(0),
    )
}
