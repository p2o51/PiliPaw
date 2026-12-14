package com.gpo.pilipala.feature.player.cdn

import android.net.Uri
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException

/** Thrown to end a read so ExoPlayer retries on the line the router just switched to. */
class CdnSwitchException : IOException("CDN line switched")

/**
 * Wraps the media DataSource: every open goes through [CdnRouter.route], video
 * reads are measured for the router, and a router switch ends the current read
 * (ExoPlayer retries at once from the same position, now on the new line).
 */
class CdnDataSource(private val upstream: DataSource) : DataSource {
    private companion object {
        const val BusyGapNanos = 250_000_000L
        const val MinMeasureNanos = 300_000_000L
        const val MinMeasureBytes = 512L * 1024
    }

    class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = CdnDataSource(upstream.createDataSource())
    }

    @Volatile private var original: String = ""
    @Volatile private var host: String = ""
    @Volatile private var isVideo = false
    private var generation = 0
    private var openedAt = 0L
    @Volatile private var position = 0L
    @Volatile private var bytes = 0L

    // 多线程加载: a parallel stream reports its own download goodput (read-side timing
    // would see bursts from already-downloaded pieces).
    private val parallel = (upstream as? ParallelRangeDataSource)?.also { p ->
        p.goodputSink = { b, ms -> if (isVideo) CdnRouter.onVideoProgress(original, host, position + bytes, b, ms) }
    }
    private var lastReportAt = 0L
    // Goodput counts wall time while the loader is busy: the time inside read() plus
    // short gaps between reads (parsing). A long gap means ExoPlayer paused loading
    // (buffer full) — not the line's fault — so it is left out. Counting only the
    // time inside read() overstates speed (data already in socket buffers returns at once).
    private var activeNanos = 0L
    private var lastReadEnd = 0L
    private var windowBytes = 0L
    private val samples = ArrayDeque<LongArray>() // [bytes, activeNanos] per report

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        original = dataSpec.uri.toString()
        val routed = CdnRouter.route(original)
        host = CdnHosts.hostOf(routed)
        isVideo = CdnRouter.isVideoUrl(original)
        generation = CdnRouter.abortGeneration()
        position = dataSpec.position
        bytes = 0
        activeNanos = 0
        lastReadEnd = 0L
        windowBytes = 0
        samples.clear()
        openedAt = System.currentTimeMillis()
        lastReportAt = openedAt
        val spec = if (routed == original) dataSpec else dataSpec.buildUpon().setUri(Uri.parse(routed)).build()
        return try {
            upstream.open(spec).also { CdnRouter.onOpened(host) }
        } catch (e: CdnSwitchException) {
            throw e
        } catch (e: IOException) {
            // A dead line goes on the down list here, so ExoPlayer's retry is routed elsewhere.
            CdnRouter.onOpenError(original, host, e)
            throw e
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (isVideo && CdnRouter.abortGeneration() != generation) {
            val next = CdnHosts.hostOf(CdnRouter.route(original))
            generation = CdnRouter.abortGeneration()
            if (next != host) throw CdnSwitchException()
        }
        val n = try {
            upstream.read(buffer, offset, length)
        } catch (e: CdnSwitchException) {
            throw e // a deliberate reopen, not the line's fault
        } catch (e: IOException) {
            CdnRouter.onError(original, host)
            throw e
        }
        if (n > 0) {
            bytes += n
            if (isVideo && parallel?.isParallel != true) {
                // Goodput = bytes over wall time while the loader keeps asking for data.
                // A pause longer than BusyGapNanos means ExoPlayer stopped loading (buffer
                // full) — that idle time is cut out. Time inside read() alone can't be used:
                // OkHttp fills its buffer in the background and read() drains it at memory
                // speed, which reported 300–900 Mbps.
                val now = System.nanoTime()
                val gap = if (lastReadEnd == 0L) Long.MAX_VALUE else now - lastReadEnd
                if (gap < BusyGapNanos) activeNanos += gap
                lastReadEnd = now
                windowBytes += n
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastReportAt >= 1_000) {
                    lastReportAt = nowMs
                    samples.addLast(longArrayOf(windowBytes, activeNanos))
                    windowBytes = 0
                    activeNanos = 0
                    // Keep the most recent ~8 s of transfer or 4 MB.
                    var b = 0L
                    var t = 0L
                    val keep = ArrayDeque<LongArray>()
                    for (sample in samples.reversed()) {
                        if (t >= 8_000_000_000L || b >= 4L * 1024 * 1024) break
                        keep.addFirst(sample)
                        b += sample[0]
                        t += sample[1]
                    }
                    samples.clear()
                    samples.addAll(keep)
                    // Only judge a window with real transfer behind it.
                    if (t >= MinMeasureNanos && b >= MinMeasureBytes) {
                        CdnRouter.onVideoProgress(original, host, position + bytes, b, t / 1_000_000)
                    }
                }
            }
        }
        return n
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() = upstream.close()
}

/**
 * Retries a read the router ended on purpose ([CdnSwitchException]) at once, and
 * gives every load a few more attempts than the default so a line switch (one
 * interrupted read) can't add up to a fatal playback error.
 */
class CdnLoadErrorPolicy : androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        var e: Throwable? = loadErrorInfo.exception
        while (e != null) {
            if (e is CdnSwitchException) return 0L
            e = e.cause
        }
        return super.getRetryDelayMsFor(loadErrorInfo)
    }

    override fun getMinimumLoadableRetryCount(dataType: Int): Int =
        super.getMinimumLoadableRetryCount(dataType) + 4
}
