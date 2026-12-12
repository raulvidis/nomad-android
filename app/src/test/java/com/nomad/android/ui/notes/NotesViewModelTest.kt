package com.nomad.android.ui.notes

import com.nomad.android.data.Result
import com.nomad.android.data.local.entity.NoteEntity
import com.nomad.android.data.repository.NoteRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever

@OptIn(ExperimentalCoroutinesApi::class)
class NotesViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun searchNotes_cancelsPreviousAllNotesCollector() = runTest(dispatcher) {
        val allNotesFlow = MutableSharedFlow<Result<List<NoteEntity>>>(replay = 1)
        val searchFlow = MutableSharedFlow<Result<List<NoteEntity>>>(replay = 1)
        val repo = mock<NoteRepository>()
        whenever(repo.getAllNotes()).thenReturn(allNotesFlow)
        whenever(repo.searchNotes(any())).thenReturn(searchFlow)

        val note1 = NoteEntity(id = 1, title = "Water", content = "Boil", createdAt = 1, updatedAt = 1)
        val note2 = NoteEntity(id = 2, title = "Fire", content = "Spark", createdAt = 2, updatedAt = 2)
        allNotesFlow.emit(Result.success(listOf(note1, note2)))

        val vm = NotesViewModel(repo)
        advanceUntilIdle()
        assertEquals(2, vm.uiState.value.data.notes.size)

        searchFlow.emit(Result.success(listOf(note1)))
        vm.searchNotes("Water")
        advanceUntilIdle()
        assertEquals(listOf(1L), vm.uiState.value.data.notes.map { it.id })

        // Subsequent emission from getAllNotes() must NOT overwrite active search results.
        allNotesFlow.emit(Result.success(listOf(note1, note2)))
        advanceUntilIdle()
        assertEquals(listOf(1L), vm.uiState.value.data.notes.map { it.id })
    }
}
