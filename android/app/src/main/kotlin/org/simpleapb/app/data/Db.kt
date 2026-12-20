// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.data

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

/** A book as the phone knows it. files/chapters are JSON, "" until the book's page has been loaded. */
@Entity(tableName = "books")
data class BookEntity(
    @PrimaryKey val id: String,
    val title: String,
    val author: String,
    val narrator: String,
    val series: String,
    val seriesIndex: Double?,
    val year: Int?,
    val description: String,
    val durationMs: Long,
    val hasCover: Boolean,
    val addedAt: Long,
    val authorSort: String,
    val titleSort: String,
    val filesJson: String,
    val chaptersJson: String,
    /** In the server's library at the last refresh. */
    val present: Boolean,
) {
    val files: List<ApiFile> get() = if (filesJson.isEmpty()) emptyList() else json.decodeFromString(filesJson)
    val chapters: List<ApiChapter> get() = if (chaptersJson.isEmpty()) emptyList() else json.decodeFromString(chaptersJson)
}

/** Where the user is in a book. dirty = changed here and not yet confirmed by the server. */
@Entity(tableName = "places")
data class PlaceEntity(
    @PrimaryKey val bookId: String,
    val positionMs: Long,
    val finished: Boolean,
    val updatedAt: Long,
    val device: String,
    val dirty: Boolean,
)

@Entity(tableName = "bookmarks")
data class BookmarkEntity(
    @PrimaryKey val id: String,
    val bookId: String,
    val positionMs: Long,
    val note: String,
    val deleted: Boolean,
    val updatedAt: Long,
    val dirty: Boolean,
)

@Entity(tableName = "downloads")
data class DownloadEntity(
    @PrimaryKey val bookId: String,
    /** queued, running, done or failed */
    val state: String,
    val bytesDone: Long,
    val bytesTotal: Long,
    val error: String = "",
)

/** One file of a book in the phone's own folder: a content:// address and its length. */
@Serializable
data class LocalFile(val uri: String, val durationMs: Long, val name: String)

/**
 * A book found in the audiobook folder chosen in Settings. bookId is the
 * server book it's a copy of, or a "local-…" id of its own; places are kept
 * under bookId either way, so a matched copy's place is the server book's.
 */
@Entity(tableName = "local_books")
data class LocalBookEntity(
    /** Its path in the folder. */
    @PrimaryKey val key: String,
    val bookId: String,
    val matched: Boolean,
    val signature: String,
    val title: String,
    val author: String,
    val narrator: String,
    val series: String,
    val seriesIndex: Double?,
    val durationMs: Long,
    val filesJson: String,
) {
    val files: List<LocalFile> get() = json.decodeFromString(filesJson)
}

/** A book the user has hidden on this phone (finished and put away). */
@Entity(tableName = "hidden")
data class HiddenEntity(@PrimaryKey val bookId: String, val hiddenAt: Long)

@Dao
interface BookDao {
    @Query("SELECT * FROM books") fun books(): Flow<List<BookEntity>>

    @Query("SELECT * FROM books WHERE id = :id") fun bookFlow(id: String): Flow<BookEntity?>

    @Query("SELECT * FROM books WHERE id = :id") suspend fun book(id: String): BookEntity?

    @Upsert suspend fun upsert(books: List<BookEntity>)

    @Query("UPDATE books SET present = 0 WHERE id NOT IN (:ids)") suspend fun markAbsentExcept(ids: List<String>)

    @Query("SELECT * FROM places") fun places(): Flow<List<PlaceEntity>>

    @Query("SELECT * FROM places WHERE bookId = :id") fun placeFlow(id: String): Flow<PlaceEntity?>

    @Query("SELECT * FROM places WHERE bookId = :id") suspend fun place(id: String): PlaceEntity?

    // Phone-only books ("local-…") have no server copy, so their places are never sent.
    @Query("SELECT * FROM places WHERE dirty = 1 AND bookId NOT LIKE 'local-%'") suspend fun dirtyPlaces(): List<PlaceEntity>

    @Query("SELECT count(*) FROM places WHERE dirty = 1 AND bookId NOT LIKE 'local-%'") fun dirtyPlaceCount(): Flow<Int>

    @Upsert suspend fun upsertPlace(p: PlaceEntity)

    @Query("SELECT * FROM bookmarks WHERE bookId = :id AND deleted = 0 ORDER BY positionMs")
    fun bookmarks(id: String): Flow<List<BookmarkEntity>>

    @Query("SELECT * FROM bookmarks WHERE id = :id") suspend fun bookmark(id: String): BookmarkEntity?

    @Query("SELECT * FROM bookmarks WHERE dirty = 1 AND bookId NOT LIKE 'local-%'") suspend fun dirtyBookmarks(): List<BookmarkEntity>

    @Upsert suspend fun upsertBookmark(b: BookmarkEntity)

    @Query("SELECT * FROM downloads") fun downloads(): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM downloads WHERE bookId = :id") fun downloadFlow(id: String): Flow<DownloadEntity?>

    @Query("SELECT * FROM downloads WHERE bookId = :id") suspend fun download(id: String): DownloadEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putDownload(d: DownloadEntity)

    @Query("DELETE FROM downloads WHERE bookId = :id") suspend fun deleteDownload(id: String)

    @Query("SELECT * FROM books WHERE id NOT LIKE 'local-%'") suspend fun serverBooks(): List<BookEntity>

    @Query("DELETE FROM books WHERE id = :id") suspend fun deleteBook(id: String)

    /** Removes the library rows of phone-only books that are gone from the folder (or now matched). */
    @Query("DELETE FROM books WHERE id LIKE 'local-%' AND id NOT IN (:keep)") suspend fun deleteLocalBooksExcept(keep: List<String>)

    @Query("SELECT * FROM local_books") fun localBooks(): Flow<List<LocalBookEntity>>

    @Query("SELECT * FROM local_books") suspend fun allLocalBooks(): List<LocalBookEntity>

    @Query("SELECT * FROM local_books WHERE bookId = :id LIMIT 1") suspend fun localBook(id: String): LocalBookEntity?

    @Upsert suspend fun upsertLocal(books: List<LocalBookEntity>)

    @Query("DELETE FROM local_books WHERE `key` NOT IN (:keys)") suspend fun deleteLocalExcept(keys: List<String>)

    @Query("DELETE FROM local_books") suspend fun clearLocalBooks()

    @Query("SELECT * FROM hidden") fun hidden(): Flow<List<HiddenEntity>>

    @Upsert suspend fun hide(h: HiddenEntity)

    @Query("DELETE FROM hidden WHERE bookId = :id") suspend fun unhide(id: String)

    @Query("DELETE FROM places WHERE bookId = :id") suspend fun deletePlace(id: String)

    @Query("SELECT * FROM bookmarks WHERE bookId = :id") suspend fun allBookmarks(id: String): List<BookmarkEntity>

    /**
     * A phone-only book turned out to be a copy of a server book: its place
     * and bookmarks move to the server book's id. The newer place wins, as
     * everywhere (Merge); a moved one is marked unsent so the next resync
     * gives it to the server, which applies the same rule.
     */
    @Transaction
    suspend fun moveLocalData(from: String, to: String) {
        place(from)?.let { p ->
            val there = place(to)
            if (there == null || p.updatedAt > there.updatedAt) upsertPlace(p.copy(bookId = to, dirty = true))
            deletePlace(from)
        }
        for (b in allBookmarks(from)) {
            upsertBookmark(b.copy(bookId = to, dirty = true))
        }
    }

    @Query("DELETE FROM places") suspend fun clearPlaces()

    @Query("DELETE FROM bookmarks") suspend fun clearBookmarks()

    @Query("DELETE FROM books") suspend fun clearBooks()

    @Query("DELETE FROM downloads") suspend fun clearDownloads()

    /** Keeps the newest of each place and bookmark (see Merge). */
    @Transaction
    suspend fun applyServer(progress: List<ApiProgress>, bookmarks: List<ApiBookmark>) {
        for (p in progress) {
            Merge.place(place(p.bookId), p)?.let { upsertPlace(it) }
        }
        for (b in bookmarks) {
            Merge.bookmark(bookmark(b.id), b)?.let { upsertBookmark(it) }
        }
    }
}

@Database(
    entities = [
        BookEntity::class, PlaceEntity::class, BookmarkEntity::class, DownloadEntity::class,
        LocalBookEntity::class, HiddenEntity::class,
    ],
    version = 2,
    exportSchema = true,
    // Version 2 only adds tables, which Room migrates by itself. Never edit a shipped version's schema.
    autoMigrations = [AutoMigration(from = 1, to = 2)],
)
abstract class AppDb : RoomDatabase() {
    abstract fun dao(): BookDao

    companion object {
        // A new name: the 0.6 app's database (if any) is left alone, not misread.
        fun open(context: Context): AppDb = Room.databaseBuilder(context, AppDb::class.java, "simpleapb-07.db").build()
    }
}
