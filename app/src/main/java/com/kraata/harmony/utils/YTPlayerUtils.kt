/*
 * Copyright (C) 2024 z-huang/InnerTune
 * Copyright (C) 2025 OuterTune Project
 * Copyright (C) 2026 Harmony Project
 *
 * SPDX-License-Identifier: GPL-3.0
 *
 * For any other attributions, refer to the git commit history
 */

package com.kraata.harmony.utils

import android.net.ConnectivityManager
import android.util.Log
import androidx.media3.common.PlaybackException
import com.kraata.harmony.constants.AudioQuality
import com.kraata.harmony.db.entities.FormatEntity
import com.kraata.harmony.utils.YTPlayerUtils.MAIN_CLIENT
import com.kraata.harmony.utils.YTPlayerUtils.STREAM_CLIENTS
import com.kraata.harmony.utils.YTPlayerUtils.validateStatus
import com.kraata.harmony.utils.potoken.PoTokenGenerator
import com.kraata.harmony.utils.potoken.PoTokenResult
import com.zionhuang.innertube.NewPipeUtils
import com.zionhuang.innertube.YouTube
import com.zionhuang.innertube.models.YouTubeClient
import com.zionhuang.innertube.models.YouTubeClient.Companion.ANDROID_VR_NO_AUTH
import com.zionhuang.innertube.models.YouTubeClient.Companion.IOS
import com.zionhuang.innertube.models.YouTubeClient.Companion.ORIGIN_YOUTUBE_MUSIC
import com.zionhuang.innertube.models.YouTubeClient.Companion.REFERER_YOUTUBE_MUSIC
import com.zionhuang.innertube.models.YouTubeClient.Companion.VISIONOS
import com.zionhuang.innertube.models.YouTubeClient.Companion.WEB_REMIX
import com.zionhuang.innertube.models.response.PlayerResponse
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap

object YTPlayerUtils {

    private const val TAG = "YTPlayerUtils"

    private val httpClient = OkHttpClient.Builder()
        .proxy(YouTube.proxy)
        .build()

    private val poTokenGenerator = PoTokenGenerator()

    /**
     * How long a client stays skipped for a video after one of its stream urls was refused while
     * playing. Long enough to get past the refusal, short enough that a transient failure does not
     * pin the video to another client for the rest of the session.
     */
    private const val STREAM_CLIENT_FAILURE_TTL_MS = 5 * 60 * 1000L

    /** videoId -> (client whose stream was refused, when), reported back by the player. */
    private val failedStreamClients = ConcurrentHashMap<String, Pair<String, Long>>()

    /**
     * Records that [videoId]'s stream from [clientName] was refused mid-playback. Such a url passes
     * [validateStatus] at the head of the file and only fails later, so the resolver cannot tell it
     * apart on its own; the player has to report it for the next resolution to move on to another
     * client instead of the same dead end.
     */
    fun markStreamClientFailed(videoId: String, clientName: String) {
        failedStreamClients[videoId] = clientName to System.currentTimeMillis()
    }

    private fun isStreamClientRecentlyFailed(videoId: String, clientName: String): Boolean {
        val (failedClient, failedAt) = failedStreamClients[videoId] ?: return false
        if (System.currentTimeMillis() - failedAt >= STREAM_CLIENT_FAILURE_TTL_MS) {
            failedStreamClients.remove(videoId)
            return false
        }
        return failedClient == clientName
    }

    /**
     * The main client is used for metadata only.
     * Do not use other clients for this because it can result in inconsistent metadata.
     * For example other clients can have different normalization targets (loudnessDb).
     *
     * Deliberately kept out of [STREAM_CLIENTS]: it is bot/token gated and the urls it hands back
     * are capped at around 1 MB, so neither a failure nor a capped url from it may abort playback
     * or stop the stream chain on a dead end.
     *
     * [com.zionhuang.innertube.models.YouTubeClient.WEB_REMIX] should be preferred here because currently it is the only client which provides:
     * - the correct metadata (like loudnessDb)
     * - premium formats
     */
    private val MAIN_CLIENT: YouTubeClient = ANDROID_VR_NO_AUTH

    /**
     * Clients used for the stream, in order. VISIONOS is not token gated and serves whole tracks;
     * the token gated clients hand out urls cut off after about 1 MB which still pass
     * [validateStatus] at the head of the file, so they must not come first or the chain stops on
     * a dead end.
     */
    private val STREAM_CLIENTS: Array<YouTubeClient> = arrayOf(
        VISIONOS, // avoids the current ANDROID_VR SABR response and the ~1 MB data cap
        IOS, // last resort; recent api changes can produce 403 after 30 seconds
    )


    data class PlaybackData(
        val audioConfig: PlayerResponse.PlayerConfig.AudioConfig?,
        val videoDetails: PlayerResponse.VideoDetails?,
        val playbackTracking: PlayerResponse.PlaybackTracking?,
        val format: PlayerResponse.StreamingData.Format,
        val streamUrl: String,
        val streamExpiresInSeconds: Int,
        /** Client that produced [streamUrl], so the player can report it back if the url is refused. */
        val streamClient: String = "unknown",
        /**
         * Headers the media request has to carry. googlevideo issues a url on behalf of a specific
         * client and expects the fetch to look like it came from that client; a request with the
         * http library's own defaults is served briefly and then refused.
         */
        val streamHeaders: Map<String, String> = emptyMap(),
    )

    /** Identifies a media request as coming from the client the stream url was issued for. */
    private fun YouTubeClient.streamHeaders(): Map<String, String> = buildMap {
        put("User-Agent", userAgent)
        put("Accept", "*/*")
        put("Accept-Language", "en-US,en;q=0.9")
        when (clientName) {
            "WEB_REMIX" -> {
                put("Referer", REFERER_YOUTUBE_MUSIC)
                put("Origin", ORIGIN_YOUTUBE_MUSIC)
            }

            "WEB_CREATOR" -> {
                put("Referer", "https://studio.youtube.com/")
                put("Origin", "https://studio.youtube.com")
            }

            else -> {
                put("Referer", "https://www.youtube.com/")
                put("Origin", "https://www.youtube.com")
            }
        }
    }

    /**
     * Custom player response intended to use for playback.
     * Metadata like audioConfig and videoDetails are from [MAIN_CLIENT].
     * Format & stream come from [STREAM_CLIENTS].
     */
    @Suppress("UNUSED_PARAMETER")
    suspend fun playerResponseForPlayback(
        videoId: String,
        playlistId: String? = null,
        playedFormat: FormatEntity? = null,
        audioQuality: AudioQuality,
        connectivityManager: ConnectivityManager,
    ): Result<PlaybackData> = runCatching {
        Log.d(TAG, "Playback info requested: $videoId")

        /**
         * This is required for some clients to get working streams however
         * it should not be forced for the [MAIN_CLIENT] because the response of the [MAIN_CLIENT]
         * is required even if the streams won't work from this client.
         * This is why it is allowed to be null.
         */
        val signatureTimestamp = getSignatureTimestampOrNull(videoId)

        val isLoggedIn = YouTube.cookie != null
        val sessionId =
            if (isLoggedIn) {
                // signed in sessions use dataSyncId as identifier
                YouTube.dataSyncId
            } else {
                // signed out sessions use visitorData as identifier
                YouTube.visitorData
            }

        Log.d(TAG, "[$videoId] signatureTimestamp: $signatureTimestamp, isLoggedIn: $isLoggedIn")

        val (webPlayerPot, webStreamingPot) = getWebClientPoTokenOrNull(videoId, sessionId)?.let {
            Pair(it.playerRequestPoToken, it.streamingDataPoToken)
        } ?: Pair(null, null).also {
            Log.w(TAG, "[$videoId] No po token")
        }

        // Metadata only, and deliberately allowed to fail: MAIN_CLIENT is bot gated, so its
        // response can be unusable and must not abort playback before the stream clients are tried.
        val mainPlayerResponse =
            YouTube.player(videoId, playlistId, MAIN_CLIENT, signatureTimestamp, webPlayerPot)
                .onFailure {
                    Log.w(TAG, "[$videoId] main client response failed, metadata degraded", it)
                }
                .getOrNull()

        val audioConfig = mainPlayerResponse?.playerConfig?.audioConfig
        val videoDetails = mainPlayerResponse?.videoDetails
        val playbackTracking = mainPlayerResponse?.playbackTracking

        var format: PlayerResponse.StreamingData.Format? = null
        var streamUrl: String? = null
        var streamExpiresInSeconds: Int? = null
        var streamClient: String? = null
        var streamHeaders: Map<String, String> = emptyMap()

        var streamPlayerResponse: PlayerResponse? = null
        for ((clientIndex, client) in STREAM_CLIENTS.withIndex()) {
            // reset for each client
            format = null
            streamUrl = null
            streamExpiresInSeconds = null
            streamClient = null

            Log.d(TAG, "Trying stream client ${clientIndex + 1}/${STREAM_CLIENTS.size}: ${client.clientName}")

            if (client.loginRequired && !isLoggedIn) {
                // skip client if it requires login but user is not logged in
                continue
            }
            if (isStreamClientRecentlyFailed(videoId, client.clientName)) {
                // the player reported this client's url as refused mid-track; give the next client
                // a chance instead of resolving the same dead end again
                Log.d(TAG, "[$videoId] skipping ${client.clientName} after a rejected stream")
                continue
            }

            streamPlayerResponse =
                YouTube.player(videoId, playlistId, client, signatureTimestamp, webPlayerPot)
                    .getOrNull()

            Log.d(TAG, "[$videoId] stream client: ${client.clientName}, " +
                    "playabilityStatus: ${streamPlayerResponse?.playabilityStatus?.let {
                        it.status + (it.reason?.let { " - $it" } ?: "")
                    }}")

            // process current client response
            if (streamPlayerResponse?.playabilityStatus?.status == "OK") {
                format =
                    findFormat(
                        streamPlayerResponse,
                        audioQuality,
                        connectivityManager,
                    ) ?: continue
                streamUrl = findUrlOrNull(format, videoId) ?: continue
                streamExpiresInSeconds =
                    streamPlayerResponse.streamingData?.expiresInSeconds ?: continue

                if (client.useWebPoTokens && webStreamingPot != null) {
                    streamUrl += "&pot=$webStreamingPot";
                }

                streamClient = client.clientName
                streamHeaders = client.streamHeaders()

                if (clientIndex == STREAM_CLIENTS.lastIndex) {
                    /** skip [validateStatus] for last client */
                    break
                }
                if (validateStatus(streamUrl, streamHeaders)) {
                    // working stream found
                    Log.i(TAG, "[$videoId] [${client.clientName}] found working stream")
                    break
                } else {
                    Log.w(TAG, "[$videoId] [${client.clientName}] got bad http status code")
                }
            }
        }

        if (streamPlayerResponse == null) {
            throw Exception("Bad stream player response")
        }
        if (streamPlayerResponse.playabilityStatus.status != "OK") {
            throw PlaybackException(
                streamPlayerResponse.playabilityStatus.reason,
                null,
                PlaybackException.ERROR_CODE_REMOTE_ERROR
            )
        }
        if (streamExpiresInSeconds == null) {
            throw Exception("Missing stream expire time")
        }
        if (format == null) {
            throw Exception("Could not find format")
        }
        if (streamUrl == null) {
            throw Exception("Could not find stream url")
        }

        Log.d(TAG, "[$videoId] stream url: $streamUrl")

        PlaybackData(
            audioConfig,
            videoDetails,
            playbackTracking,
            format,
            streamUrl,
            streamExpiresInSeconds,
            streamClient ?: "unknown",
            streamHeaders,
        )
    }

    /**
     * Simple player response intended to use for metadata only.
     * Stream URLs of this response might not work so don't use them.
     */
    suspend fun playerResponseForMetadata(
        videoId: String,
        playlistId: String? = null,
    ): Result<PlayerResponse> =
        YouTube.player(videoId, playlistId, client = WEB_REMIX) // ANDROID_VR does not work with history

    private fun findFormat(
        playerResponse: PlayerResponse,
        audioQuality: AudioQuality,
        connectivityManager: ConnectivityManager,
    ): PlayerResponse.StreamingData.Format? =
        playerResponse.streamingData?.adaptiveFormats
            ?.filter { it.isAudio }
            ?.maxByOrNull {
                it.bitrate * when (audioQuality) {
                    AudioQuality.AUTO -> if (connectivityManager.isActiveNetworkMetered) -1 else 1
                    AudioQuality.HIGH -> 1
                    AudioQuality.LOW -> -1
                } + (if (it.mimeType.startsWith("audio/webm")) 10240 else 0) // prefer opus stream
            }

    /**
     * Checks if the stream url returns a successful status.
     * If this returns true the url is likely to work.
     * If this returns false the url might cause an error during playback.
     *
     * [headers] has to be the ones of the client that issued [url]: googlevideo expects the fetch
     * to look like it came from that client.
     */
    private fun validateStatus(url: String, headers: Map<String, String> = emptyMap()): Boolean {
        try {
            val requestBuilder = okhttp3.Request.Builder()
                .get()
                .header("Range", "bytes=0-0")
                .url(url)
            headers.forEach { (name, value) -> requestBuilder.header(name, value) }
            httpClient.newCall(requestBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    // logged at warn so release builds still show why a client was dropped
                    Log.w(TAG, "stream validation failed: HTTP ${response.code}")
                }
                return response.isSuccessful
            }
        } catch (e: Exception) {
            reportException(e)
        }
        return false
    }

    /**
     * Wrapper around the [NewPipeUtils.getSignatureTimestamp] function which reports exceptions
     */
    private fun getSignatureTimestampOrNull(
        videoId: String
    ): Int? {
        return NewPipeUtils.getSignatureTimestamp(videoId)
            .onFailure {
                reportException(it)
            }
            .getOrNull()
    }

    /**
     * Wrapper around the [NewPipeUtils.getStreamUrl] function which reports exceptions
     */
    private fun findUrlOrNull(
        format: PlayerResponse.StreamingData.Format,
        videoId: String
    ): String? {
        return NewPipeUtils.getStreamUrl(format, videoId)
            .onFailure {
                reportException(it)
            }
            .getOrNull()
    }

    /**
     * Wrapper around the [PoTokenGenerator.getWebClientPoToken] function which reports exceptions
     */
    private fun getWebClientPoTokenOrNull(videoId: String, sessionId: String?): PoTokenResult? {
        if (sessionId == null) {
            Log.d(TAG, "[$videoId] Session identifier is null")
            return null
        }
        try {
            return poTokenGenerator.getWebClientPoToken(videoId, sessionId)
        } catch (e: Exception) {
            reportException(e)
        }
        return null
    }
}
