package com.nomad.android.data.repository

import com.nomad.android.data.local.entity.NoteEntity
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class NoteRepositoryTest {

    @Test
    fun noteEntityMapsCorrectly() {
        val entity = NoteEntity(
            id = 1,
            title = "Test",
            content = "Content",
            createdAt = 1000L,
            updatedAt = 2000L
        )
        assertEquals(1L, entity.id)
        assertEquals("Test", entity.title)
        assertEquals("Content", entity.content)
        assertEquals(1000L, entity.createdAt)
        assertEquals(2000L, entity.updatedAt)
    }

    @Test
    fun noteEntityDefaultId() {
        val entity = NoteEntity(
            title = "New",
            content = "",
            createdAt = 1000L,
            updatedAt = 1000L
        )
        assertEquals(0L, entity.id)
    }

    @Test
    fun `searchNotes escapes LIKE wildcards`() = runTest {
        val dao: com.nomad.android.data.local.dao.NoteDao = mock()
        whenever(dao.search(any())).thenReturn(kotlinx.coroutines.flow.flowOf(emptyList()))
        NoteRepository(dao).searchNotes("50%_a\\b").first()
        verify(dao).search("50\\%\\_a\\\\b")
    }
}
