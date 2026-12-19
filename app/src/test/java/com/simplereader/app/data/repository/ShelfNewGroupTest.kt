package com.simplereader.app.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.simplereader.app.data.db.SimpleReaderDatabase
import com.simplereader.app.data.entity.Book
import com.simplereader.app.data.entity.BookGroup
import com.simplereader.app.data.entity.ReadProgress
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ShelfNewGroupTest {
    private lateinit var database: SimpleReaderDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, SimpleReaderDatabase::class.java).build()
    }

    @After
    fun tearDown() = database.close()

    @Test
    fun groupsOnlySelectedBooksAndPreservesFileAndProgress() = runBlocking {
        val first = insertBook("one")
        val second = insertBook("two")
        val unselected = insertBook("three")
        val original = checkNotNull(database.bookDao().getBook(first))
        val progress = ReadProgress(bookId = first, position = "128")
        database.readProgressDao().insert(progress)

        BookGroupRepository.groupUngroupedBooks(database, setOf(first, second), "  New group  ")

        val group = database.bookGroupDao().getAllGroups().first().single()
        assertEquals("New group", group.displayName)
        assertNull(group.sourceTreeUri)
        assertEquals(setOf(first, second), database.bookDao().getShelfBooksByGroup(group.id).first().map { it.id }.toSet())
        assertEquals(original.copy(groupId = group.id), database.bookDao().getBook(first))
        assertEquals(progress, database.readProgressDao().getProgress(first))
        assertNull(database.bookDao().getBook(unselected)?.groupId)

        BookGroupRepository(database.bookGroupDao()).rename(group.id, "Renamed")
        val fourth = insertBook("four")
        BookGroupRepository.groupUngroupedBooks(database, setOf(unselected, fourth), "New group")
        assertNotEquals(group.id, database.bookDao().getBook(unselected)?.groupId)
    }

    @Test
    fun rollsBackWhenASelectedBookIsNoLongerUngrouped() = runBlocking {
        val existing = database.bookGroupDao().insert(BookGroup(name = "Existing"))
        val first = insertBook("one")
        val alreadyGrouped = insertBook("two", existing)

        val result = runCatching {
            BookGroupRepository.groupUngroupedBooks(database, setOf(first, alreadyGrouped), "New group")
        }

        assertTrue(result.isFailure)
        assertEquals(existing, database.bookGroupDao().getAllGroups().first().single().id)
        assertNull(database.bookDao().getBook(first)?.groupId)
        assertEquals(existing, database.bookDao().getBook(alreadyGrouped)?.groupId)
    }

    @Test
    fun doesNotMergeIntoAnExistingSameNameGroup() = runBlocking {
        val existing = database.bookGroupDao().insert(BookGroup(name = "Existing"))
        val selected = setOf(insertBook("one"), insertBook("two"))
        val result = runCatching {
            BookGroupRepository.groupUngroupedBooks(database, selected, " existing ")
        }
        assertTrue(result.isFailure)
        assertEquals(existing, database.bookGroupDao().getAllGroups().first().single().id)
        assertTrue(selected.all { database.bookDao().getBook(it)?.groupId == null })
    }

    private suspend fun insertBook(name: String, groupId: Long? = null): Long =
        database.bookDao().insert(Book(title = name, filePath = "content://books/$name.txt", format = "TXT", groupId = groupId))
}
