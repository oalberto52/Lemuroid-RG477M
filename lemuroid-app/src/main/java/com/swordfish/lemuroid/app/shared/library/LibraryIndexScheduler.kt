package com.swordfish.lemuroid.app.shared.library

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf

object LibraryIndexScheduler {
    val CORE_UPDATE_WORK_ID: String = CoreUpdateWork::class.java.simpleName
    val LIBRARY_INDEX_WORK_ID: String = LibraryIndexWork::class.java.simpleName

    const val DIRECTORY_URI = "rom_directory_uri"
    const val REMOVE_DIRECTORY = "remove_rom_directory"

    fun scheduleLibrarySync(applicationContext: Context, directoryUri: String? = null) {
        enqueueLibraryWork(applicationContext, directoryUri, false)
    }

    fun scheduleDirectoryRemoval(applicationContext: Context, directoryUri: String) {
        enqueueLibraryWork(applicationContext, directoryUri, true)
    }

    private fun enqueueLibraryWork(applicationContext: Context, directoryUri: String?, remove: Boolean) {
        val request = OneTimeWorkRequestBuilder<LibraryIndexWork>()
            .setInputData(workDataOf(DIRECTORY_URI to directoryUri, REMOVE_DIRECTORY to remove))
            .build()
        WorkManager
            .getInstance(applicationContext)
            .beginUniqueWork(
                LIBRARY_INDEX_WORK_ID,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request,
            ).enqueue()
    }

    fun scheduleCoreUpdate(applicationContext: Context) {
        WorkManager
            .getInstance(applicationContext)
            .beginUniqueWork(
                CORE_UPDATE_WORK_ID,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                OneTimeWorkRequestBuilder<CoreUpdateWork>().build(),
            ).enqueue()
    }

    fun cancelLibrarySync(applicationContext: Context) {
        WorkManager.getInstance(applicationContext).cancelUniqueWork(LIBRARY_INDEX_WORK_ID)
    }

    fun cancelCoreUpdate(applicationContext: Context) {
        WorkManager.getInstance(applicationContext).cancelUniqueWork(CORE_UPDATE_WORK_ID)
    }
}
