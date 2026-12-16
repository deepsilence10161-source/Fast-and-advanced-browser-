package com.gfbrowser.core

/** Pure (Android-free) configuration shared by the agent engine and unit tests. */
data class GfConfig(
    val versionName: String = "1.2.1",
    val engine: String = "webview",
    val port: Int = 8787,
    val host: String = "127.0.0.1",
    val actionRateLimit: Int = 240,
    val actionRateWindowSeconds: Double = 60.0,
    val evalMaxResultBytes: Int = 256 * 1024,
    val evalTimeoutMs: Long = 10_000,
    val fileChunkMaxBytes: Int = 1024 * 1024,
    val screencastMaxFrames: Int = 240,
    // A live stream is bounded in time/frames; a client may start a fresh one.
    val liveStreamMaxFrames: Int = 1800,
    val liveStreamMaxDurationMs: Int = 300_000,
    val screenshotDefaultQuality: Int = 75,
    val screenshotDefaultMaxWidth: Int = 720,
    val mediaDownloadMaxBytes: Long = 52_428_800,
    val humanKeyDelayMinMs: Double = 55.0,
    val humanKeyDelayMaxMs: Double = 135.0,
    val humanMoveDelayMinMs: Double = 6.0,
    val humanMoveDelayMaxMs: Double = 16.0,
    val relayUrl: String? = null,
    val relayHmacKey: String? = null,
    val heartbeatSeconds: Int = 30,
    val defaultProfile: String = "default",
) {
    val endpointProfiles: String get() = "/v1/profiles/$defaultProfile"
}
