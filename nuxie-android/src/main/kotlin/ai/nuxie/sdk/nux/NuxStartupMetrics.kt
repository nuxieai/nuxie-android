package ai.nuxie.sdk.nux

import ai.nuxie.sdk.logging.NuxieLog
import android.os.SystemClock

/**
 * Lightweight, lock-protected internal startup telemetry span tracker.
 *
 * Captures monotonic timestamps (`SystemClock.elapsedRealtimeNanos()` on Android,
 * falling back to `System.nanoTime()` on plain JVM test stubs) and wall-clock epoch
 * millis (`Long` — never `java.time`) across launch hydration, sync, Screen-1 open,
 * warm-cache shimmer visibility, and first vblank paint.
 *
 * All one-shot launch milestones are first-write-wins so later syncs or screen
 * transitions never overwrite initial startup timings. Emits zero PII and zero
 * network traffic.
 */
internal class NuxStartupMetrics(
    private val elapsedNanos: () -> Long = ::defaultElapsedNanos,
    private val epochMillis: () -> Long = System::currentTimeMillis,
) {
    /** Immutable point-in-time snapshot of recorded startup timing spans. */
    data class Snapshot(
        val t0Configure: Long? = null,
        val t0ConfigureEpochMillis: Long? = null,
        val tCacheHydrated: Long? = null,
        val tGfxReady: Long? = null,
        val tSyncStarted: Long? = null,
        val tSyncFinished: Long? = null,
        val tScreen1Opened: Long? = null,
        val tFirstVblankPainted: Long? = null,
        val warmCacheShimmerShown: Boolean = false,
        val syncRoundTripsBeforePaint: Int = 0,
        val blockingSyncWaitsBeforePaint: Int = 0,
        val negotiatedProtocol: String? = null,
    ) {
        /** Elapsed milliseconds from [t0Configure] to [tCacheHydrated], or `null` if unavailable. */
        val cacheHydrationDurationMillis: Long?
            get() = elapsedMillisBetween(t0Configure, tCacheHydrated)

        /** Elapsed milliseconds from [t0Configure] to [tGfxReady], or `null` if unavailable. */
        val gfxInitDurationMillis: Long?
            get() = elapsedMillisBetween(t0Configure, tGfxReady)

        /** Elapsed milliseconds from [tSyncStarted] to [tSyncFinished], or `null` if unavailable. */
        val syncDurationMillis: Long?
            get() = elapsedMillisBetween(tSyncStarted, tSyncFinished)

        /** Elapsed milliseconds from [t0Configure] to [tScreen1Opened], or `null` if unavailable. */
        val screen1OpenDurationMillis: Long?
            get() = elapsedMillisBetween(t0Configure, tScreen1Opened)

        /** Elapsed milliseconds from [t0Configure] to [tFirstVblankPainted], or `null` if unavailable. */
        val firstVblankPaintDurationMillis: Long?
            get() = elapsedMillisBetween(t0Configure, tFirstVblankPainted)
    }

    private val lock = Any()
    private var t0Configure: Long? = null
    private var t0ConfigureEpochMillis: Long? = null
    private var tCacheHydrated: Long? = null
    private var tGfxReady: Long? = null
    private var tSyncStarted: Long? = null
    private var tSyncFinished: Long? = null
    private var tScreen1Opened: Long? = null
    private var tFirstVblankPainted: Long? = null
    private var warmCacheShimmerShown: Boolean = false
    private var syncRoundTripsBeforePaint: Int = 0
    private var blockingSyncWaitsBeforePaint: Int = 0
    private var hadWarmCatalogAtHydration: Boolean = false
    private var negotiatedProtocol: String? = null

    /** Records SDK setup/configure entry (`t0Configure`). First call wins. */
    fun markConfigureStarted(
        atNanos: Long = elapsedNanos(),
        atEpochMillis: Long = epochMillis(),
    ) {
        synchronized(lock) {
            if (t0Configure == null) {
                t0Configure = atNanos
                t0ConfigureEpochMillis = atEpochMillis
            }
        }
    }

    /**
     * Records completion of synchronous Frame-0 local cache hydration (`tCacheHydrated`).
     * [hasWarmCatalog] tracks whether persisted published catalog data was present on disk.
     */
    fun markCacheHydrated(
        hasWarmCatalog: Boolean = false,
        atNanos: Long = elapsedNanos(),
    ) {
        synchronized(lock) {
            if (tCacheHydrated == null) {
                tCacheHydrated = atNanos
                hadWarmCatalogAtHydration = hasWarmCatalog
            }
        }
    }

    /** Records completion of launch-time shared Vulkan Gfx initialization (`tGfxReady`). */
    fun markGfxReady(atNanos: Long = elapsedNanos()) {
        synchronized(lock) {
            if (tGfxReady == null) {
                tGfxReady = atNanos
            }
        }
    }

    /**
     * Records the start of a `POST /v1/sync` wire round-trip (`tSyncStarted` on the first
     * call) and increments [Snapshot.syncRoundTripsBeforePaint] while first paint has not
     * yet occurred.
     */
    fun markSyncStarted(atNanos: Long = elapsedNanos()) {
        synchronized(lock) {
            if (tSyncStarted == null) {
                tSyncStarted = atNanos
            }
            if (tFirstVblankPainted == null) {
                syncRoundTripsBeforePaint += 1
            }
        }
    }

    /**
     * Records a queued Experience start that had to wait for `/v1/sync` currency before
     * first paint (`blocking_sync_waits_before_paint`, separate from background wire syncs).
     */
    fun recordBlockingSyncWait() {
        synchronized(lock) {
            if (tFirstVblankPainted == null) {
                blockingSyncWaitsBeforePaint += 1
            }
        }
    }

    /** Records completion of the first committed `POST /v1/sync` response (`tSyncFinished`). */
    fun markSyncFinished(atNanos: Long = elapsedNanos()) {
        synchronized(lock) {
            if (tSyncFinished == null) {
                tSyncFinished = atNanos
            }
        }
    }

    /** Records when Screen 1 of the first Experience opens its native page runtime. */
    fun markScreen1Opened(atNanos: Long = elapsedNanos()) {
        synchronized(lock) {
            if (tScreen1Opened == null) {
                tScreen1Opened = atNanos
            }
        }
    }

    /**
     * Records that a loading shimmer overlay became visible before first paint.
     *
     * When [isWarmCache] is omitted, uses the warm-catalog signal captured at
     * [markCacheHydrated]. Only marks [Snapshot.warmCacheShimmerShown] when the
     * cache was warm and first vblank paint has not yet landed.
     */
    fun markShimmerShown(isWarmCache: Boolean? = null) {
        synchronized(lock) {
            if (tFirstVblankPainted != null) return
            val warm = isWarmCache ?: hadWarmCatalogAtHydration
            if (warm) {
                warmCacheShimmerShown = true
            }
        }
    }

    /**
     * Records the first negotiated HTTP transport protocol (`"h3"`, `"h2"`, or `"h1"`).
     * First non-blank write wins so startup diagnostics capture the initial connection protocol.
     */
    fun markTransportProtocol(protocol: String) {
        val trimmed = protocol.trim()
        if (trimmed.isEmpty()) return
        synchronized(lock) {
            if (negotiatedProtocol == null) {
                negotiatedProtocol = trimmed
            }
        }
    }

    /**
     * Records the first presented vblank (`tFirstVblankPainted`) and emits a structured,
     * zero-PII diagnostic log entry once per launch.
     */
    fun markFirstVblankPainted(atNanos: Long = elapsedNanos()) {
        val paintedSnapshot = synchronized(lock) {
            if (tFirstVblankPainted != null) return
            tFirstVblankPainted = atNanos
            snapshotLocked()
        }
        emitFirstPaintDiagnostic(paintedSnapshot)
    }

    /** Returns an immutable snapshot of all recorded startup timing spans. */
    fun snapshot(): Snapshot = synchronized(lock) { snapshotLocked() }

    /** Clears all recorded milestones (intended for tests). */
    fun reset() {
        synchronized(lock) {
            t0Configure = null
            t0ConfigureEpochMillis = null
            tCacheHydrated = null
            tGfxReady = null
            tSyncStarted = null
            tSyncFinished = null
            tScreen1Opened = null
            tFirstVblankPainted = null
            warmCacheShimmerShown = false
            syncRoundTripsBeforePaint = 0
            blockingSyncWaitsBeforePaint = 0
            hadWarmCatalogAtHydration = false
            negotiatedProtocol = null
        }
    }

    private fun snapshotLocked(): Snapshot = Snapshot(
        t0Configure = t0Configure,
        t0ConfigureEpochMillis = t0ConfigureEpochMillis,
        tCacheHydrated = tCacheHydrated,
        tGfxReady = tGfxReady,
        tSyncStarted = tSyncStarted,
        tSyncFinished = tSyncFinished,
        tScreen1Opened = tScreen1Opened,
        tFirstVblankPainted = tFirstVblankPainted,
        warmCacheShimmerShown = warmCacheShimmerShown,
        syncRoundTripsBeforePaint = syncRoundTripsBeforePaint,
        blockingSyncWaitsBeforePaint = blockingSyncWaitsBeforePaint,
        negotiatedProtocol = negotiatedProtocol,
    )

    private fun emitFirstPaintDiagnostic(snapshot: Snapshot) {
        NuxieLog.d(
            LOG_TAG,
            "Recorded startup first vblank paint timing spans",
            null,
            NuxieLog.status("cacheHydrationMs", snapshot.cacheHydrationDurationMillis ?: -1L),
            NuxieLog.status("gfxInitMs", snapshot.gfxInitDurationMillis ?: -1L),
            NuxieLog.status("syncDurationMs", snapshot.syncDurationMillis ?: -1L),
            NuxieLog.status("screen1OpenMs", snapshot.screen1OpenDurationMillis ?: -1L),
            NuxieLog.status("firstVblankPaintMs", snapshot.firstVblankPaintDurationMillis ?: -1L),
            NuxieLog.status("warmCacheShimmerShown", if (snapshot.warmCacheShimmerShown) 1 else 0),
            NuxieLog.status("syncRoundTripsBeforePaint", snapshot.syncRoundTripsBeforePaint),
            NuxieLog.status("blockingSyncWaitsBeforePaint", snapshot.blockingSyncWaitsBeforePaint),
            NuxieLog.status("transportProtocolVersion", protocolVersionCode(snapshot.negotiatedProtocol)),
        )
    }

    internal companion object {
        private const val LOG_TAG = "NuxStartup"
        private const val NANOS_PER_MILLI = 1_000_000L

        private fun protocolVersionCode(protocol: String?): Int = when (protocol) {
            "h3" -> 3
            "h2" -> 2
            "h1" -> 1
            else -> 0
        }

        internal fun defaultElapsedNanos(): Long {
            val androidNanos = try {
                SystemClock.elapsedRealtimeNanos()
            } catch (_: Throwable) {
                0L
            }
            return if (androidNanos > 0L) androidNanos else System.nanoTime()
        }

        private fun elapsedMillisBetween(startNanos: Long?, endNanos: Long?): Long? {
            if (startNanos == null || endNanos == null) return null
            return (endNanos - startNanos).coerceAtLeast(0L) / NANOS_PER_MILLI
        }
    }
}
