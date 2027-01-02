package rip.failed.daisy.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import rip.failed.daisy.android.OkHttpFetcher
import rip.failed.daisy.core.DayBucket
import rip.failed.daisy.core.DayBuckets
import rip.failed.daisy.core.DiscoverState
import rip.failed.daisy.core.Discoverer
import rip.failed.daisy.core.Favicon
import rip.failed.daisy.core.Feed
import rip.failed.daisy.core.FeedParser
import rip.failed.daisy.core.FetchResult
import rip.failed.daisy.core.Fetcher
import rip.failed.daisy.core.Item
import rip.failed.daisy.core.Merge
import rip.failed.daisy.core.Opml
import rip.failed.daisy.core.SqliteStore
import rip.failed.daisy.core.Sync
import rip.failed.daisy.core.TimeZoneInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.TimeZone

/**
 * One screen's worth of state.
 *
 * A single immutable class rather than several flows: the feed list, the item
 * list and the busy flag change together (a sync replaces two of them and
 * flips the third), and separate flows would let a frame render a half-applied
 * sync.
 */
data class UiState(
    val feeds: List<Feed> = emptyList(),
    val buckets: List<DayBucket> = emptyList(),
    val loading: Boolean = true,
    val syncing: Boolean = false,
    val discover: DiscoverState = DiscoverState.Idle,
    /** Feed id -> why its last refresh failed. Cleared by the next success. */
    val failures: Map<Long, String> = emptyMap(),
    /** Shown once, then cleared by the UI. */
    val message: String? = null,
    /**
     * When set, [buckets] holds ONLY this feed's items.
     *
     * Filtering happens in the snapshot rather than in the composable so the
     * merged and filtered views go through the same grouping code -- the day
     * headers, ordering and dedupe are identical because it is the same
     * function, not a second implementation that can drift.
     */
    val feedFilterId: Long? = null,
    /**
     * The most recent removal, while it can still be undone.
     *
     * Held here rather than in the composable so rotation does not lose it
     * mid-toast. Only ONE: a second removal replaces it, because two swipes in
     * quick succession would otherwise need two toasts and the snackbar host
     * shows one at a time -- the older one would be dropped anyway.
     */
    val undoable: RemovedFeed? = null,
) {
    val isEmpty: Boolean get() = feeds.isEmpty() && !loading
}

/**
 * A deleted feed and its items, kept in memory so the delete can be reversed.
 *
 * Not persisted. Undo is a gesture that lasts as long as its toast; after a
 * restart the feed is gone, which is the same promise a trash-less delete
 * makes everywhere. Retaining it on disk would mean a stale buffer that has to
 * be expired, validated and cleaned up -- real work for a few seconds of
 * convenience.
 */
data class RemovedFeed(val feed: Feed, val index: Int)

/**
 * The app's single source of truth.
 *
 * AndroidViewModel rather than a plain ViewModel with a factory: the store needs
 * `filesDir`, and this gets an Application without every composition site
 * wiring a factory. Construction touches nothing but a path, and all real I/O
 * is explicitly moved to Dispatchers.IO.
 *
 * Nothing here tracks read state, by design. There is no "mark seen" call and
 * no unread counter, because Daisy is stateless on purpose.
 */
class DaisyViewModel(app: Application) : AndroidViewModel(app) {

    private val store = SqliteStore(app)

    /**
     * The pending-removal timer.
     *
     * Lives here, not in the composition: the undo toast belongs to the feed
     * picker, and navigating away tore that composable down mid-toast, which
     * cancelled showSnackbar and left onRemovalShown uncalled. The feed then
     * stayed removed from the list -- filtered out in memory -- while its files
     * were never deleted, so it could never be recovered either way. The commit
     * must not depend on a screen staying on.
     */
    private var removalJob: Job? = null

    private val fetcher: Fetcher = OkHttpFetcher()

    /**
     * Serialises every write to the store's feed table.
     *
     * The item files are per-feed and need no lock. The feed list is one file
     * rewritten by both sync and remove, so an interleaved read-modify-write
     * would silently drop one of them -- that is the bug this exists to stop.
     */
    private val writeLock = Mutex()

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /**
     * Resolved per call, not captured, so a timezone change while the app is
     * backgrounded still lands items on the right day.
     */
    private val zone = object : TimeZoneInfo {
        override fun startOfDay(epochMillis: Long): Long {
            val cal = Calendar.getInstance(TimeZone.getDefault())
            cal.timeInMillis = epochMillis
            cal.set(Calendar.HOUR_OF_DAY, 0)
            cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            return cal.timeInMillis
        }
    }

    init {
        load()
        // Fetch on launch, once per app instance.
        //
        // Here rather than in a LaunchedEffect in DaisyApp: the ViewModel
        // survives a configuration change, a composable effect does not. An
        // effect keyed on Unit would re-sync on every rotation.
        //
        // Deliberately not silent. sync() sets `syncing`, so the pull-to-
        // refresh indicator shows while the startup fetch runs -- the user
        // asked for that, and it also means a startup sync that hangs is
        // visible rather than looking like a dead app.
        //
        // sync() re-reads the feed list from disk under the write lock, so
        // this is safe against load() still being in flight; the list it
        // fetches from comes from disk, not from the state load() publishes.
        sync(quietIfEmpty = true, minIntervalMs = LAUNCH_SYNC_FLOOR_MS)
    }

    /**
     * Read everything from disk and publish it.
     *
     * Takes NO lock, deliberately. This is a pure read with nothing to
     * interleave: it loads a snapshot and publishes that same snapshot, so a
     * writer landing mid-read can only mean the next load shows the newer list.
     * A writer that must read back its OWN write is a different case and reads
     * inside [writeLock] (see [removeFeed]).
     *
     * Note it does not suspend -- it launches. Anything that needs the result
     * before moving on must not call this.
     */
    fun load() {
        viewModelScope.launch {
            // loadAllItems is already newest-first (Merge sorted it);
            // DayBuckets requires that order and deliberately does not sort.
            val filter = _state.value.feedFilterId
            val snapshot = withContext(Dispatchers.IO) { snapshotLocked(filter) }
            _state.update {
                it.copy(feeds = snapshot.first, buckets = snapshot.second, loading = false)
            }
        }
    }

    /**
     * Refresh every feed.
     *
     * Sequential on purpose: twenty feeds in parallel is more sockets than the
     * pool wants, and it makes the failure list nondeterministic. Each feed's
     * ITEMS are saved as it finishes, so a sync killed halfway keeps the
     * articles it already fetched. The feed list is written once at the end,
     * reconciled against whatever is on disk by then.
     */
    /**
     * Refresh feeds.
     *
     * When a single feed is being viewed, only that feed is fetched. Pressing
     * the list was doing a full sync, which is wrong in two ways: it hits
     * every subscription for one screen's worth of content, and a failure on
     * an unrelated feed reports an error under a list that did not ask for it.
     * The filter is read here rather than passed in so every caller -- pull,
     * tab, gesture -- inherits the same rule without remembering it.
     */
    fun sync(quietIfEmpty: Boolean = false, minIntervalMs: Long = 0L) {
        if (_state.value.syncing) return
        val filter = _state.value.feedFilterId

        viewModelScope.launch {
            _state.update { it.copy(syncing = true, message = null) }
            // The feed list is read from DISK here, under the lock, not off
            // state before the coroutine starts. subscribe() writes the feed row
            // and the state publish that follows it is a separate update, so
            // a refresh fired immediately after adding a feed could capture
            // the pre-add list from state, find nothing new to fetch, and
            // skip the feed it was asked about. It worked on the second try
            // because state had caught up by then. Disk under the lock is the
            // only read that cannot be behind a pending write.
            val stamp = System.currentTimeMillis()
            val feeds = withContext(Dispatchers.IO) {
                writeLock.withLock {
                    val all = store.loadFeeds()
                    val scoped = if (filter == null) all else all.filter { it.id == filter }
                    // A non-zero floor is the automatic (launch) path; a manual
                    // pull passes 0 and always fetches.
                    if (minIntervalMs <= 0L) scoped
                    else scoped.filter { Sync.shouldRetry(it.lastFetched, stamp, minIntervalMs) }
                }
            }
            if (feeds.isEmpty()) {
                // An empty result is not always "no subscriptions": a launch inside
                // the floor skips every feed, which must stay silent rather than
                // claim there is nothing to read.
                _state.update {
                    it.copy(
                        message = if (quietIfEmpty) null else "No feeds yet",
                        syncing = false,
                    )
                }
                return@launch
            }
            try {
                runSync(feeds)
            } finally {
                // Belt and braces. runSync clears this on every normal path, and
                // each feed is already guarded -- but a stuck `true` here makes
                // Refresh permanently dead with no visible cause, so the flag is
                // cleared unconditionally.
                _state.update { it.copy(syncing = false) }
            }
        }
    }

    /**
     * refreshOne, with the failure guard attached.
     *
     * A feed that throws must not take the whole sync down with it. Without
     * this, one pathological body kills the coroutine and `syncing` stays true
     * forever because the code that clears it never runs -- the app then looks
     * dead and refuses every later refresh.
     *
     * Pulled out of the loop so the concurrent and single-feed paths cannot
     * drift into handling failure differently.
     */
    private suspend fun safeRefresh(feed: Feed, now: Long): Sync.Outcome = try {
        refreshOne(feed, now)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Sync.Outcome.Failed(feed.id, e.message ?: e.javaClass.simpleName)
    }

    private suspend fun runSync(feeds: List<Feed>) {
        val now = System.currentTimeMillis()
        val failures = LinkedHashMap<Long, String>()
        var inserted = 0

        // The refreshed fields, keyed by feed id, accumulated as the fold runs.
        // This used to be the whole list, rebuilt with a map per feed just to
        // be flattened back into a lookup at the end -- n list copies to
        // produce one map. Only the refreshed columns are needed: the merge
        // below re-reads disk for everything else.
        //
        // Each feed used to re-read and rewrite the whole feed list in the loop,
        // which is a read-modify-write of the entire list per feed; the last
        // writer otherwise wins and silently discards the others' lastFetched.
        val refreshed = HashMap<Long, Feed>(feeds.size)

        // Fetch every feed CONCURRENTLY, then fold the results in list order.
        //
        // This loop used to be strictly sequential, so eleven feeds meant
        // eleven round-trips end to end: at ~300-800ms per request that is
        // several seconds of doing nothing but waiting, and adding a feed made
        // a refresh slower in a way that felt like the app degrading. The time
        // is almost entirely network latency, not CPU, so overlapping the
        // requests is nearly free.
        //
        // refreshOne is safe to run in parallel: it writes only its own feed's
        // items file and returns an outcome rather than mutating anything
        // shared. All accumulation happens below, single-threaded, in list
        // order -- so `refreshed`, `failures` and `inserted` need no lock and
        // the resulting state does not depend on which request finished first.
        //
        // Every child is guarded by safeRefresh, which is what keeps one feed
        // clearing its siblings: a throw inside a child becomes a Failed
        // outcome, not a cancelled parent. That is the same promise the
        // sequential loop made -- one pathological body cannot take the sync
        // down or leave `syncing` stuck true. A SupervisorJob would be the
        // usual way to express this, but it is redundant here because nothing
        // is allowed to throw in the first place; the guard is also what makes
        // the sequential and concurrent paths behave identically.
        val results: List<Pair<Feed, Sync.Outcome>> =
            if (feeds.size <= 1) {
                // Nothing to overlap, and the single-feed path is the one a
                // filtered refresh takes.
                feeds.map { feed -> feed to safeRefresh(feed, now) }
            } else {
                coroutineScope {
                    // Six in flight, however long the list is, so a large
                    // subscription set cannot open dozens of sockets at once.
                    //
                    // No dispatcher on async(): refreshOne already hops to
                    // Dispatchers.IO for the fetch and for the disk work, so
                    // dispatching here as well would hop twice and hold the
                    // permit across both. Starting on the caller's dispatcher
                    // keeps the permit covering exactly the work it is meant
                    // to bound.
                    //
                    // OkHttp's own dispatcher caps at 5 requests per host, so
                    // this is the binding limit for a list of feeds on
                    // different hosts, which is the normal case.
                    val gate = Semaphore(minOf(feeds.size, MAX_PARALLEL_FETCHES))
                    feeds.map { feed ->
                        async { gate.withPermit { feed to safeRefresh(feed, now) } }
                    }.map { it.await() }
                }
            }

        for ((feed, outcome) in results) {
            when (outcome) {
                is Sync.Outcome.Updated -> {
                    refreshed[feed.id] = feed.copy(
                        title = outcome.title ?: feed.title,
                        lastFetched = Sync.stamp(now),
                        etag = outcome.etag,
                        lastModified = outcome.lastModified,
                    )
                    withContext(Dispatchers.IO) { store.saveItems(feed.id, outcome.items) }
                    inserted += outcome.inserted
                }
                // 304: unchanged, but the feed was still checked, so the stamp
                // moves. No item write -- that is the whole point of the 304.
                is Sync.Outcome.Unchanged -> {
                    refreshed[feed.id] = feed.copy(
                        lastFetched = Sync.stamp(now),
                        etag = outcome.etag,
                        lastModified = outcome.lastModified,
                    )
                }
                is Sync.Outcome.Failed -> failures[feed.id] = outcome.reason
            }
        }

        // One write for the whole sync, after every feed has settled.
        //
        // Reconciled rather than written from `refreshed` alone. The list was
        // read before the first request and a sync can run for a minute, so a
        // feed removed or added during that window must survive: the list on
        // disk is authoritative for which feeds EXIST, and `refreshed` only
        // supplies the columns this sync actually computed.
        //
        // The re-read is INSIDE the lock, with the write it follows. Reading
        // after releasing it left a window: a remove could take the lock, delete
        // a feed and publish a clean list, and this re-read -- still holding the
        // list from a moment earlier -- would then publish the feed back. The
        // row returned from nowhere and stayed until the next load.
        //
        // Re-reading rather than publishing the accumulated map is still
        // right: the write below reconciled against disk, so the UI has to
        // show THAT list, not the one this sync started from.
        val snapshot = withContext(Dispatchers.IO) {
            writeLock.withLock {
                val current = store.loadFeeds().map { stored ->
                    refreshed[stored.id]?.let { new ->
                        stored.copy(
                            title = new.title,
                            lastFetched = new.lastFetched,
                            etag = new.etag,
                            lastModified = new.lastModified,
                        )
                    } ?: stored
                }
                store.saveFeeds(current)
                // The FILTER matters. snapshotLocked() with no argument
                // returns the merged stream, so a sync started from one
                // feed's view rebuilt the buckets for every feed and the
                // screen silently became the all-entries list. Read the
                // filter from state at this point rather than trusting a
                // captured one: it is what the UI is displaying now.
                snapshotLocked(_state.value.feedFilterId)
            }
        }

        // Only claim everything failed when everything was actually tried.
        // A single-feed refresh whose one feed threw hit this branch and
        // reported "All feeds failed", which reads as a whole-app outage
        // for a one-feed error.
        val summary = when {
            failures.isEmpty() -> if (inserted == 0) "No new items" else "$inserted new"
            feeds.size == 1 -> "Refresh failed: ${failures.values.first()}"
            failures.size == feeds.size -> "All feeds failed: ${failures.values.first()}"
            else -> "$inserted new, ${failures.size} failed"
        }

        _state.update {
            it.copy(
                feeds = snapshot.first,
                buckets = snapshot.second,
                failures = failures,
                message = summary,
            )
        }
    }

    private companion object {
        /** How long Undo stays available. Matches SnackbarDuration.Short. */
        const val UNDO_WINDOW_MS = 4_000L

        /**
         * Minimum gap between automatic launch syncs of one feed.
         *
         * A launch inside the floor skips the feed entirely, so reopening the app
         * does not re-download everything. A manual refresh passes 0 and ignores it.
         */
        const val LAUNCH_SYNC_FLOOR_MS = 15 * 60 * 1000L

        /**
         * How many feeds may be fetching at once.
         *
         * Six is enough to hide most of the latency on a normal subscription
         * list while keeping the open-connection count modest -- phone radios
         * do not benefit from eleven sockets competing, and a burst of that
         * many handshakes is what makes a refresh feel like it stalled rather
         * than started. The value is a ceiling on sockets, not on feeds: a
         * list of fifty still only ever has six in flight.
         */
        const val MAX_PARALLEL_FETCHES = 6
    }

    /** One feed: fetch, parse, merge. Free of UI concerns. */
    private suspend fun refreshOne(feed: Feed, now: Long): Sync.Outcome {
        // Conditional GET: with a stored validator the server answers 304 and
        // we skip both the body transfer and the parse, which is the common case.
        val fetched = withContext(Dispatchers.IO) {
            fetcher.get(feed.url, feed.etag, feed.lastModified)
        }
        if (fetched is FetchResult.Failed) {
            return Sync.Outcome.Failed(feed.id, fetched.detail())
        }
        if (fetched is FetchResult.NotModified) {
            // A 304 carries no validators; the stored ones are still current.
            return Sync.Outcome.Unchanged(
                feedId = feed.id,
                etag = feed.etag,
                lastModified = feed.lastModified,
            )
        }
        // Safe by exhaustive-ness of the sealed interface: Failed and
        // NotModified returned above, and Ok is the only other branch. Left as a
        // smart cast rather than `as` so adding a fourth subtype is a compile
        // error here, not a ClassCastException at runtime.
        val ok = fetched as? FetchResult.Ok
            ?: return Sync.Outcome.Failed(feed.id, "unexpected fetch result")
        return when (val parsed = FeedParser.parse(ok.body, ok.finalUrl)) {
            is FeedParser.Result.Error ->
                Sync.Outcome.Failed(feed.id, "parse: ${parsed.reason}")

            is FeedParser.Result.Ok -> withContext(Dispatchers.IO) {
                val applied = Sync.apply(
                    feedId = feed.id,
                    title = parsed.title,
                    existing = store.loadItems(feed.id),
                    incoming = parsed.items,
                    now = now,
                )
                applied.copy(etag = ok.etag, lastModified = ok.lastModified)
            }
        }
    }

    /**
     * Discover what lives at an address, without subscribing to anything.
     *
     * Deliberately does NOT add on success. A found feed lands in the state as
     * [DiscoverState.Found] and waits there; the user reads the resolved URL
     * and title and calls [confirmAdd]. Subscribing straight off the back of a
     * walk meant the app could silently attach to the wrong feed -- a site
     * offers several, and which one the sniffer reached first was invisible.
     *
     * Discovery reports per-candidate progress, so the state stream is the UI's
     * only liveness signal -- there is nothing to await in the composable. The
     * guard on `Looking` stops a second tap starting a competing walk.
     */
    fun findFeed(input: String) {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return
        if (_state.value.discover is DiscoverState.Looking) return

        viewModelScope.launch {
            val found = Discoverer(fetcher).discover(
                input = trimmed,
                onState = { s -> _state.update { it.copy(discover = s) } },
                now = { System.currentTimeMillis() },
            )

            when (found) {
                is DiscoverState.Found -> _state.update { it.copy(discover = found) }
                is DiscoverState.NotFound -> _state.update { it.copy(discover = found) }
                else -> _state.update { it.copy(discover = DiscoverState.Idle) }
            }
        }
    }

    /**
     * Subscribe to what [findFeed] resolved.
     *
     * Reads the URL from the state rather than taking it as a parameter, so
     * what gets added is exactly what the UI displayed for confirmation. A
     * parameter would let a stale composition hand back a URL the user never
     * saw.
     */
    fun confirmAdd() {
        val found = _state.value.discover as? DiscoverState.Found ?: return

        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val added = withContext(Dispatchers.IO) {
                writeLock.withLock { subscribe(found.feedUrl, found.title) }
            }
            // Fetch it NOW. subscribe() leaves an empty items file, and nothing
            // else fills it until the next sync -- so a newly added feed showed
            // "No entries" and looked broken until the user refreshed by hand.
            //
            // One correction after that: refreshOne MERGES but does not save.
            // The save lives in runSync's loop, which this path never enters, so
            // calling it and dropping the outcome wrote nothing and the feed
            // stayed empty no matter how good the feed was. Persist here, under
            // the same lock, from the outcome refreshOne returns.
            var firstFailure: String? = null
            if (added != null) {
                val outcome = withContext(Dispatchers.IO) {
                    try {
                        refreshOne(added, now)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Sync.Outcome.Failed(added.id, e.message ?: e.javaClass.simpleName)
                    }
                }
                when (outcome) {
                    is Sync.Outcome.Updated -> withContext(Dispatchers.IO) {
                        writeLock.withLock {
                            store.saveItems(added.id, outcome.items)
                            // The title comes from the feed itself, which is
                            // better than the one discovery guessed from HTML.
                            store.saveFeeds(
                                store.loadFeeds().map {
                                    if (it.id == added.id) {
                                        it.copy(
                                            title = outcome.title ?: it.title,
                                            lastFetched = now,
                                            etag = outcome.etag,
                                            lastModified = outcome.lastModified,
                                        )
                                    } else it
                                },
                            )
                        }
                    }
                    // A first fetch cannot 304 (no validators are stored yet),
                    // but the branch must exist for the when to be exhaustive.
                    is Sync.Outcome.Unchanged -> Unit
                    // A first fetch that fails must not lose the feed: it is
                    // subscribed and empty, and the next sync retries. But say
                    // so, rather than reporting success and showing nothing.
                    is Sync.Outcome.Failed -> firstFailure = outcome.reason
                }

                // After the feed row exists, since subscribe() cannot suspend.
                resolveFavicons(listOf(added))
            }
            _state.update {
                it.copy(
                    discover = DiscoverState.Idle,
                    message = when {
                        added == null -> "Already subscribed"
                        firstFailure != null -> "Added, but fetch failed: $firstFailure"
                        else -> "Added"
                    },
                )
            }
            // Read back inside the lock, like every other write in this class.
            val snapshot = withContext(Dispatchers.IO) {
                writeLock.withLock { snapshotLocked() }
            }
            _state.update {
                it.copy(feeds = snapshot.first, buckets = snapshot.second, loading = false)
            }
        }
    }

    /**
     * Show all feeds, or only [feedId]'s entries.
     *
     * Re-reads rather than filtering the buckets already in state, because a
     * filtered view must reflect what is on disk for THAT feed -- including
     * items a sync added since the merged list was built.
     */
    fun selectFeed(feedId: Long?) {
        if (_state.value.feedFilterId == feedId) return
        _state.update { it.copy(feedFilterId = feedId, loading = true) }
        viewModelScope.launch {
            val snapshot = withContext(Dispatchers.IO) { snapshotLocked(feedId) }
            _state.update {
                it.copy(feeds = snapshot.first, buckets = snapshot.second, loading = false)
            }
        }
    }

    fun dismissDiscover() {
        _state.update { it.copy(discover = DiscoverState.Idle) }
    }

    fun dismissMessage() {
        _state.update { it.copy(message = null) }
    }

    /**
     * Raises a one-shot toast.
     *
     * Screens post here instead of calling SnackbarHostState.showSnackbar
     * themselves. A screen that suspends on the host loses the toast when it
     * leaves composition, which is the whole reason the undo toast was moved to
     * the root -- and the same applied to every message a screen raised about
     * itself. Going through state means the toast is owned by the root effect,
     * which no screen change can cancel.
     */
    fun postMessage(text: String) {
        _state.update { it.copy(message = text) }
    }

    /** True if added, false if already subscribed. */
    /**
     * Adds a feed unless its url is already subscribed.
     *
     * The id comes from [SqliteStore.nextFeedId], which reads SQLite's sequence
     * table rather than the feed list. Deriving it from the list's maximum was
     * wrong: deleting the newest feed lowers that maximum below the id the
     * sequence will never reissue, so a re-add could take an id whose item rows
     * were still present -- the new feed inherited the old feed's items.
     *
     * Safe to read twice: the caller holds [writeLock], so no write can land
     * between the duplicate check and the insert.
     */
    private fun subscribe(feedUrl: String, title: String?): Feed? {
        val feeds = store.loadFeeds()
        if (feeds.any { it.url == feedUrl }) return null

        val id = store.nextFeedId()
        val feed = Feed(
            id = id,
            url = feedUrl,
            title = title ?: feedUrl,
            // Resolved by the caller after insert: this runs under writeLock
            // and cannot suspend on the network. See confirmAdd.
            faviconUrl = null,
        )
        store.saveFeeds(feeds + feed)
        // An empty items file, so a feed with no items yet still reads as
        // "known and empty" rather than missing. The caller fills it straight
        // away -- see confirmAdd.
        store.saveItems(id, emptyList())
        return feed
    }

    /**
     * Removes a feed and its items.
     *
     * The meta.json rewrite is the risky half: it is a read-modify-write of the
     * whole list, and a sync writing the list at the same moment would put the
     * deleted feed back. Both paths therefore run under [writeLock], which is
     * the only thing ordering them -- the per-feed item files need no lock
     * because each feed owns its own file. The read-back runs under the same
     * lock as the writes, so the list published here is the list just written.
     */
    /**
     * Remove a feed.
     *
     * The list is NOT edited optimistically. An earlier version filtered the
     * feed out of the published state before touching disk, which gave
     * animateItem() nothing to animate -- the row simply vanished -- and raced
     * the write: two quick removals could re-read a snapshot taken before the
     * second and publish the first feed straight back.
     *
     * All the waiting lives in the UI instead (DaisyApp's confirmValueChange
     * holds the call back for the dismissal's duration), so by the time this
     * runs the row has already played its animation. What is left is the disk
     * work, done under writeLock and published from the read that follows it, so
     * concurrent removals serialise rather than overwrite each other.
     */
    fun removeFeed(feedId: Long) {
        // A removal still waiting on its toast is written off first: one undo
        // is all the snackbar can offer, so the older one is committed now
        // instead of being orphaned with its file left on disk.
        //
        // Captured before the update below rather than via commitRemoval(),
        // which clears and deletes in a launched coroutine: by the time that
        // ran, `undoable` would hold the NEW removal and it would delete the
        // feed the user just swiped.
        val previous = _state.value.undoable

        // In memory only. The row leaves the list in this same frame, and the
        // files are untouched until the snackbar closes, so Undo is a state
        // edit rather than a restore.
        _state.update { s ->
            val index = s.feeds.indexOfFirst { it.id == feedId }
            if (index < 0) return@update s
            val feed = s.feeds[index]
            s.copy(
                feeds = s.feeds.filterNot { it.id == feedId },
                buckets = s.buckets
                    .map { b -> b.copy(items = b.items.filterNot { it.feedId == feedId }) }
                    .filter { b -> b.items.isNotEmpty() },
                undoable = RemovedFeed(feed, index),
            )
        }

        if (previous != null) deleteFiles(previous.feed.id)

        // Started here rather than when the snackbar is shown: the snackbar is
        // a view of this, not the clock that drives it.
        removalJob?.cancel()
        removalJob = viewModelScope.launch {
            delay(UNDO_WINDOW_MS)
            commitRemoval()
        }
    }

    /** Puts the most recent removal back, row and all, without touching disk. */
    fun undoRemoveFeed() {
        removalJob?.cancel()
        removalJob = null
        _state.update { s ->
            val u = s.undoable ?: return@update s
            val feeds = s.feeds.toMutableList()
            // Clamped: other feeds may have arrived or gone while the toast
            // was up, so the remembered index can now be past the end.
            feeds.add(u.index.coerceIn(0, feeds.size), u.feed)
            s.copy(feeds = feeds, undoable = null)
        }
        // Its items were only ever hidden, so the buckets just need rebuilding
        // from the feed list that now includes it again.
        load()
    }

    /**
     * Writes off the removal the snackbar was offering to undo.
     *
     * Called when the snackbar closes and when another removal starts. Idempotent:
     * an emptied [UiState.undoable] means there is nothing left to commit, which
     * is also what makes Undo win a race against the timeout.
     */
    fun commitRemoval() {
        // Not cancelled here: the timeout path calls this FROM removalJob, and
        // cancelling the calling coroutine mid-body would drop the delete.
        // A late call is harmless -- undoable is already null and this returns.
        val u = _state.value.undoable ?: run {
            removalJob = null
            return
        }
        _state.update { it.copy(undoable = null) }
        deleteFiles(u.feed.id)
    }

    /**
     * Drops a feed's files.
     *
     * Only ever called once the row is gone from the list and no undo remains,
     * so nothing can be published between the delete and the write.
     */
    private fun deleteFiles(feedId: Long) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                writeLock.withLock {
                    // One targeted delete. This used to re-read the list,
                    // filter it and rewrite the whole feed table -- a port of
                    // the JSON shape that left a window between removing the
                    // items and removing the row, and rewrote every other feed
                    // as a side effect.
                    store.deleteFeed(feedId)
                }
            }
        }
    }

    /**
     * Reorders the feed list, moving the feed at [from] to [to].
     *
     * The list is the stored order -- carried in the table's position column --
     * so this is a plain rewrite of the collection and the new order survives a
     * restart for free. Same lock as [removeFeed]: it is a read-modify-write of
     * the feed list, and an unlocked read here would resurrect a removed feed or
     * drop a concurrent subscribe.
     *
     * Guarded rather than trusting the caller: a lazy list can send an index
     * that no longer exists after an unrelated removal, and the shift below
     * would silently move the wrong feed.
     */
    fun moveFeed(from: Int, to: Int) {
        if (from == to) return
        viewModelScope.launch {
            val reordered = withContext(Dispatchers.IO) {
                writeLock.withLock {
                    // Reorder the list ALREADY in state, not one re-read from
                    // disk: the caller just saw this order, and a stale disk
                    // read would move a different feed than the one dragged.
                    val feeds = _state.value.feeds.toMutableList()
                    if (from !in feeds.indices || to !in feeds.indices) return@withLock null
                    feeds.add(to, feeds.removeAt(from))
                    store.saveFeeds(feeds)
                    feeds
                }
            } ?: return@launch

            // Publish the new order WITHOUT rebuilding buckets.
            //
            // This used to call snapshotLocked(), which re-reads every items
            // file for every feed and re-parses, re-sorts and re-buckets them
            // -- for a gesture that changed no item at all. That read was the
            // visible lag: the row snapped back, the disk write finished, then
            // the list jumped. Buckets are unaffected by feed order: they are
            // grouped by day and filtered by feed id, and the ids did not move.
            _state.update { it.copy(feeds = reordered) }
        }
    }

    /**
     * Feeds plus day buckets, read from disk.
     *
     * MUST be called under [writeLock] by any writer: it is the read half of a
     * read-modify-write, and an unlocked read here is what let a removed feed
     * reappear. Dispatchers.IO is the caller's job, not this function's, so it
     * can be used inside a lock without nesting dispatchers.
     */
    private fun snapshotLocked(filterId: Long? = null): Pair<List<Feed>, List<DayBucket>> {
        // A removal waiting on its toast is still on disk, so it is filtered
        // out here rather than at each publish site -- otherwise any sync or
        // load during the window would put the row back.
        val pending = _state.value.undoable?.feed?.id
        val feeds = store.loadFeeds().filterNot { it.id == pending }
        val buckets = if (feeds.isEmpty()) {
            emptyList()
        } else {
            val items = if (filterId == null) {
                store.loadAllItems()
            } else {
                // loadItems, not loadAllItems().filter: the filtered view reads
                // exactly one file, and a filter over the merged list would
                // sort it again after the fact.
                store.loadItems(filterId)
            }
            // loadAllItems is a flatMap over feeds, so it arrives grouped BY
            // FEED. capAndSort ran per feed at merge time and says nothing
            // about the merged list, and DayBuckets.group deliberately does
            // not sort -- it documents that its input must already be newest
            // first. Without this the separators stride backwards and forwards
            // through the calendar and entries interleave by subscription
            // order.
            DayBuckets.group(items.sortedWith(Merge.ITEM_ORDER), zone)
        }
        return feeds to buckets
    }

    // --- OPML ---------------------------------------------------------------

    /**
     * The current subscriptions as an OPML document.
     *
     * Read from disk rather than from UiState: the file the user exports should
     * be what is actually stored, not whatever a screen last rendered.
     */
    suspend fun exportOpml(): String = withContext(Dispatchers.IO) {
        Opml.export(store.loadFeeds())
    }

    /**
     * Subscribes to every feed in an OPML document.
     *
     * NO discovery walk. An OPML file lists xmlUrl values -- urls that were
     * already resolved by whatever reader exported them -- so running each one
     * through discovery would spend a request per feed re-deriving an answer we
     * were handed. A url that turns out not to be a feed shows up as an empty
     * feed on the next sync rather than being rejected here, which is the same
     * trade the app makes everywhere else.
     *
     * One lock hold for the whole import, so a sync cannot interleave and a
     * half-imported list is never visible.
     */
    suspend fun importOpml(body: String) {
        val entries = Opml.parse(body)
        if (entries.isEmpty()) {
            _state.update { it.copy(message = "No feeds found in that file") }
            return
        }

        // Read back inside the lock, with the writes it follows -- the same
        // ordering removeFeed needs, and for the same reason: load() launches,
        // so calling it here would return before the subscribe writes landed
        // and the new feeds would not appear until the next load.
        var added = 0
        val fresh = mutableListOf<Feed>()
        val snapshot = withContext(Dispatchers.IO) {
            writeLock.withLock {
                // subscribe returns the new Feed (null when already present),
                // so the count is over non-null results rather than a Boolean.
                for (e in entries) {
                    subscribe(e.url, e.title)?.let {
                        fresh += it
                        added++
                    }
                }
                snapshotLocked()
            }
        }
        // subscribe() cannot suspend on the network, so icons are resolved
        // here, outside the lock, for the rows just created. Re-snapshot after,
        // or the published list carries the rows as they were before the icons.
        var shown = snapshot
        if (fresh.isNotEmpty()) {
            resolveFavicons(fresh)
            shown = withContext(Dispatchers.IO) {
                writeLock.withLock { snapshotLocked() }
            }
        }
        _state.update {
            it.copy(
                // feeds as well as buckets. Publishing only the buckets left
                // state.feeds missing every imported feed, so callers reading
                // the subscription list -- the picker, and any code deciding
                // what to fetch -- saw the pre-import list.
                feeds = shown.first,
                buckets = shown.second,
                loading = false,
                message = when (added) {
                    0 -> "All ${entries.size} already subscribed"
                    1 -> "Added 1 feed"
                    else -> "Added $added of ${entries.size} feeds"
                },
            )
        }
        // Imported feeds arrive with no items, so without this the list stays
        // empty until something else triggers a sync and the import reads as
        // having failed. sync() is not suspend and reads the feed list from
        // disk under the lock, so it cannot race the subscribe writes above.
        if (added > 0) sync()
    }

    /**
     * Resolve and store favicons for freshly added feeds.
     *
     * Best-effort per feed: no icon leaves faviconUrl null, and the row falls
     * back to the app mark -- the same result a failed fetch would give.
     */
    private suspend fun resolveFavicons(feeds: List<Feed>) {
        val icons = withContext(Dispatchers.IO) {
            feeds.mapNotNull { f ->
                runCatching { Favicon.resolve(f.url, fetcher) }.getOrNull()?.let { f.id to it }
            }
        }
        if (icons.isEmpty()) return
        withContext(Dispatchers.IO) {
            writeLock.withLock {
                val byId = icons.toMap()
                store.saveFeeds(
                    store.loadFeeds().map { f ->
                        byId[f.id]?.let { f.copy(faviconUrl = it) } ?: f
                    },
                )
            }
        }
    }

    /** One feed's items. Reads from disk; one canonical copy beats a cache. */
    suspend fun itemsFor(feedId: Long): List<Item> = withContext(Dispatchers.IO) {
        store.loadItems(feedId)
    }

    suspend fun feedById(feedId: Long): Feed? = withContext(Dispatchers.IO) {
        store.loadFeeds().firstOrNull { it.id == feedId }
    }

}
