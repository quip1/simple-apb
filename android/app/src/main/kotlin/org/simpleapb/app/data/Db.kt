// SPDX-License-Identifier: AGPL-3.0-or-later

package org.simpleapb.app.data

import android.content.Context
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

    @Query("SELECT * FROM places WHERE dirty = 1") suspend fun dirtyPlaces(): List<PlaceEntity>

    @Query("SELECT count(*) FROM places WHERE dirty = 1") fun dirtyPlaceCount(): Flow<Int>

    @Upsert suspend fun upsertPlace(p: PlaceEntity)

    @Query("SELECT * FROM bookmarks WHERE bookId = :id AND deleted = 0 ORDER BY positionMs")
    fun bookmarks(id: String): Flow<List<BookmarkEntity>>

    @Query("SELECT * FROM bookmarks WHERE id = :id") suspend fun bookmark(id: String): BookmarkEntity?

    @Query("SELECT * FROM bookmarks WHERE dirty = 1") suspend fun dirtyBookmarks(): List<BookmarkEntity>

    @Upsert suspend fun upsertBookmark(b: BookmarkEntity)

    @Query("SELECT * FROM downloads") fun downloads(): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM downloads WHERE bookId = :id") fun downloadFlow(id: String): Flow<DownloadEntity?>

    @Query("SELECT * FROM downloads WHERE bookId = :id") suspend fun download(id: String): DownloadEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putDownload(d: DownloadEntity)

    @Query("DELETE FROM downloads WHERE bookId = :id") suspend fun deleteDownload(id: String)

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
    entities = [BookEntity::class, PlaceEntity::class, BookmarkEntity::class, DownloadEntity::class],
    version = 1,
    exportSchema = true,
)
abstract class AppDb : RoomDatabase() {
    abstract fun dao(): BookDao

    companion object {
        // A new name: the 0.6 app's database (if any) is left alone, not misread.
        fun open(context: Context): AppDb = Room.databaseBuilder(context, AppDb::class.java, "simpleapb-07.db").build()
    }
}
