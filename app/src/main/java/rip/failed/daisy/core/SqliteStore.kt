package rip.failed.daisy.core

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * The store, backed by SQLite.
 *
 * Same eight operations as [Store], which this replaces outright. There is no
 * migration from the JSON files: nothing but feed order lives there, and feeds
 * are re-added from OPML. Items carry no read state, so a re-subscribe refetches
 * everything that matters and the old files are simply abandoned.
 *
 * Why the move: the JSON layout read every feed file at launch to interleave
 * them for the date separators, and nothing pruned an item file, so both the
 * launch cost and the per-feed write cost grew without limit. Neither is
 * visible at twenty feeds; both are structural.
 *
 * Threading: every method here does real I/O and MUST NOT run on the main
 * thread. Callers already dispatch -- [Store] was documented the same way --
 * and that contract is unchanged.
 */
class SqliteStore(context: Context) {

    private companion object {
        const val DB_NAME = "daisy.db"
        const val DB_VERSION = 2

        const val FEEDS = "feeds"
        const val ITEMS = "items"
    }

    private val helper = object : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            // AUTOINCREMENT on feeds.id, not just INTEGER PRIMARY KEY: a rowid
            // can be reused after the highest row is deleted, and a reused feed
            // id would let a stale item adopt a different feed's identity. Ids
            // are never recycled here.
            db.execSQL(
                """
                CREATE TABLE $FEEDS (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    url TEXT NOT NULL,
                    title TEXT NOT NULL,
                    siteUrl TEXT,
                    faviconUrl TEXT,
                    lastFetched INTEGER,
                    etag TEXT,
                    lastModified TEXT,
                    position INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            db.execSQL(
                """
                CREATE TABLE $ITEMS (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    feedId INTEGER NOT NULL,
                    guid TEXT NOT NULL,
                    title TEXT NOT NULL,
                    link TEXT,
                    summary TEXT,
                    imageUrl TEXT,
                    published INTEGER,
                    fetchedAt INTEGER NOT NULL,
                    UNIQUE(feedId, guid)
                )
                """.trimIndent(),
            )
            // The list screen reads every item and sorts newest-first; without
            // this the whole table is scanned and sorted on each publish.
            db.execSQL("CREATE INDEX idx_items_published ON $ITEMS(published)")
            db.execSQL("CREATE INDEX idx_items_feed ON $ITEMS(feedId)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // ALTER rather than dropping: the items are the user's library and a
            // destructive upgrade would empty the app.
            if (oldVersion < 2) {
                db.execSQL("ALTER TABLE $FEEDS ADD COLUMN etag TEXT")
                db.execSQL("ALTER TABLE $FEEDS ADD COLUMN lastModified TEXT")
            }
        }
    }

    // --- feed list -----------------------------------------------------------

    /**
     * The feed list, in subscription order.
     *
     * A read failure returns an empty list rather than throwing, matching the
     * JSON store: an app that cannot read its list should come up empty and let
     * the user re-import, not crash on launch.
     */
    fun loadFeeds(): List<Feed> = runCatching {
        val out = ArrayList<Feed>()
        helper.readableDatabase.rawQuery(
            "SELECT id, url, title, siteUrl, faviconUrl, lastFetched, etag, lastModified " +
                "FROM $FEEDS ORDER BY position ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    Feed(
                        id = c.getLong(0),
                        url = c.getString(1),
                        title = c.getString(2),
                        siteUrl = if (c.isNull(3)) null else c.getString(3),
                        faviconUrl = if (c.isNull(4)) null else c.getString(4),
                        lastFetched = if (c.isNull(5)) null else c.getLong(5),
                        etag = if (c.isNull(6)) null else c.getString(6),
                        lastModified = if (c.isNull(7)) null else c.getString(7),
                    ),
                )
            }
        }
        out
    }.getOrDefault(emptyList())

    /**
     * Replaces the feed list.
     *
     * Order IS the stored order, carried in a `position` column -- an id
     * ordering cannot hold it, since moveFeed reorders without changing any
     * id. The whole table is rewritten in one transaction rather than diffed,
     * because reordering is the common case. The item rows are left alone -- a feed removed here keeps its items until [deleteFeed],
     * because the caller's undo path needs them to survive the rewrite.
     */
    fun saveFeeds(feeds: List<Feed>) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            db.delete(FEEDS, null, null)
            feeds.forEachIndexed { index, f ->
                db.insertOrThrow(FEEDS, null, ContentValues().apply {
                    put("id", f.id)
                    put("url", f.url)
                    put("title", f.title)
                    put("siteUrl", f.siteUrl)
                    put("faviconUrl", f.faviconUrl)
                    put("lastFetched", f.lastFetched)
                    put("etag", f.etag)
                    put("lastModified", f.lastModified)
                    put("position", index)
                })
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // --- one feed's items ----------------------------------------------------

    /**
     * Items for [feedId], oldest-first as stored.
     *
     * Deliberately NOT sorted: [Merge] owns ordering rules and has tests for
     * them. Sorting in two places means two answers to "which came first" the
     * first time they disagree.
     */
    fun loadItems(feedId: Long): List<Item> = runCatching {
        val out = ArrayList<Item>()
        helper.readableDatabase.rawQuery(
            "SELECT id, guid, title, link, summary, imageUrl, published, fetchedAt " +
                "FROM $ITEMS WHERE feedId = ? ORDER BY id ASC",
            arrayOf(feedId.toString()),
        ).use { c ->
            while (c.moveToNext()) out.add(readItem(c, feedId))
        }
        out
    }.getOrDefault(emptyList())

    /**
     * Replaces one feed's items.
     *
     * One transaction, so a kill mid-write leaves the previous set intact
     * rather than a half-replaced history.
     */
    fun saveItems(feedId: Long, items: List<Item>) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            db.delete(ITEMS, "feedId = ?", arrayOf(feedId.toString()))
            for (it in items) {
                db.insertWithOnConflict(
                    ITEMS,
                    null,
                    ContentValues().apply {
                        put("feedId", feedId)
                        put("guid", it.guid)
                        put("title", it.title)
                        put("link", it.link)
                        put("summary", it.summary)
                        put("imageUrl", it.imageUrl)
                        put("published", it.published)
                        put("fetchedAt", it.fetchedAt)
                    },
                    SQLiteDatabase.CONFLICT_IGNORE,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Removes a feed and its items.
     *
     * One DELETE per table inside one transaction, rather than the old
     * read-list, rewrite-list, delete-items sequence. That sequence was a port
     * of the JSON shape into SQL and it was not atomic with the item delete:
     * a kill in between left the feed row present with no items, and the
     * rewrite re-inserted every other row, so a concurrent subscribe could be
     * dropped. SQL can delete one row; it should be allowed to.
     */
    fun deleteFeed(feedId: Long) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            db.delete(ITEMS, "feedId = ?", arrayOf(feedId.toString()))
            db.delete(FEEDS, "id = ?", arrayOf(feedId.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // --- whole-library reads -------------------------------------------------

    /**
     * Every item from every feed, in one list.
     *
     * Order is by id per the query; combine with [Merge.merge] or sort at the
     * call site, because the ordering rules live there.
     */
    fun loadAllItems(): List<Item> = runCatching {
        val out = ArrayList<Item>()
        helper.readableDatabase.rawQuery(
            "SELECT id, feedId, guid, title, link, summary, imageUrl, published, fetchedAt " +
                "FROM $ITEMS ORDER BY id ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) out.add(readAllItem(c))
        }
        out
    }.getOrDefault(emptyList())

    /**
     * The next free feed id.
     *
     * Read from sqlite_sequence, NOT MAX(id). After the newest feed is deleted,
     * MAX(id) is below the AUTOINCREMENT high-water mark, so deriving from it
     * hands out an id that a removed feed already owned -- and that feed's item
     * rows are still in the table until the delete commits. A re-added feed
     * then adopts the old feed's items, which is why a removed-then-readded
     * feed showed up on the main list but not the feed list.
     *
     * sqlite_sequence is maintained by SQLite for exactly this reason and is
     * never lowered by a delete.
     */
    fun nextFeedId(): Long = runCatching {
        helper.readableDatabase.rawQuery(
            "SELECT IFNULL((SELECT seq FROM sqlite_sequence WHERE name = ?), 0)",
            arrayOf(FEEDS),
        ).use { c ->
            if (c.moveToFirst()) c.getLong(0) + 1L else 1L
        }
    }.getOrDefault(1L)

    /**
     * Both queries above select the same eight item columns, in this order:
     * id, guid, title, link, summary, imageUrl, published, fetchedAt. feedId is
     * passed in rather than selected by loadItems (it is the query argument)
     * but IS selected by loadAllItems, which appends it -- see readAllItem.
     */
    private fun readItem(c: android.database.Cursor, feedId: Long) = Item(
        id = c.getLong(0),
        feedId = feedId,
        guid = c.getString(1),
        title = c.getString(2),
        link = if (c.isNull(3)) null else c.getString(3),
        summary = if (c.isNull(4)) null else c.getString(4),
        imageUrl = if (c.isNull(5)) null else c.getString(5),
        published = if (c.isNull(6)) null else c.getLong(6),
        fetchedAt = c.getLong(7),
    )

    /** loadAllItems' layout: id, feedId, then the same seven as readItem. */
    private fun readAllItem(c: android.database.Cursor) = Item(
        id = c.getLong(0),
        feedId = c.getLong(1),
        guid = c.getString(2),
        title = c.getString(3),
        link = if (c.isNull(4)) null else c.getString(4),
        summary = if (c.isNull(5)) null else c.getString(5),
        imageUrl = if (c.isNull(6)) null else c.getString(6),
        published = if (c.isNull(7)) null else c.getLong(7),
        fetchedAt = c.getLong(8),
    )
}
