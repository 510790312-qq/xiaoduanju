package app.iduanju.music

import org.junit.Assert.assertEquals
import org.junit.Test

class MusicDownloadTest {
    private fun task(id: String, state: MusicDownloadState) =
        MusicDownloadTask(id = id, title = id, artist = "a", state = state)

    @Test fun tabCountsAndFilter() {
        val tasks = listOf(
            task("1", MusicDownloadState.QUEUED),
            task("2", MusicDownloadState.DOWNLOADING),
            task("3", MusicDownloadState.SUCCESS),
            task("4", MusicDownloadState.SUCCESS),
            task("5", MusicDownloadState.FAILED),
        )
        assertEquals(listOf(5, 1, 1, 2, 1), downloadTabCounts(tasks))
        assertEquals(5, filterDownloadTasks(tasks, 0).size)
        assertEquals(listOf("3", "4"), filterDownloadTasks(tasks, 3).map { it.id })
        assertEquals(listOf("5"), filterDownloadTasks(tasks, 4).map { it.id })
        assertEquals(listOf(0, 0, 0, 0, 0), downloadTabCounts(emptyList()))
    }
}
