package org.skepsun.kototoro.video.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.skepsun.kototoro.core.prefs.AppSettings
import org.skepsun.kototoro.core.prefs.TriStateOption
import org.skepsun.kototoro.download.ui.worker.DownloadTask
import org.skepsun.kototoro.download.ui.worker.DownloadWorker
import org.skepsun.kototoro.download.ui.worker.ExecutionChapterRef
import org.skepsun.kototoro.history.data.HistoryRepository
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import javax.inject.Inject

@HiltViewModel
class VideoPageViewModel @Inject constructor(
    private val historyRepository: HistoryRepository,
    private val downloadScheduler: DownloadWorker.Scheduler,
    private val settings: AppSettings,
) : ViewModel() {

    /** 0..1 progress when this exact chapter was partly watched, otherwise null. */
    var progress by mutableFloatStateOf(0f)
        private set

    var isDownloading by mutableStateOf(false)
        private set

    fun loadProgress(manga: Content, chapterId: Long?) {
        if (chapterId == null) return
        viewModelScope.launch(Dispatchers.IO) {
            val history = runCatching { historyRepository.getOne(manga) }.getOrNull()
            if (history != null && history.chapterId == chapterId && history.percent > 0f) {
                progress = history.percent
            }
        }
    }

    fun download(manga: Content, chapter: ContentChapter, onDone: (Boolean) -> Unit) {
        if (isDownloading) return
        isDownloading = true
        val task = DownloadTask.createExecutionTask(
            executionMangaId = manga.id,
            displayMangaId = manga.id,
            isPaused = false,
            isSilent = false,
            executionChapterIds = longArrayOf(chapter.id),
            executionChapterRefs = listOf(ExecutionChapterRef.fromChapter(chapter)),
            destination = null,
            format = null,
            allowMeteredNetwork = settings.allowDownloadOnMeteredNetwork != TriStateOption.DISABLED,
        )
        viewModelScope.launch(Dispatchers.IO) {
            val ok = runCatching { downloadScheduler.schedule(setOf(manga to task)) }.isSuccess
            isDownloading = false
            onDone(ok)
        }
    }
}
