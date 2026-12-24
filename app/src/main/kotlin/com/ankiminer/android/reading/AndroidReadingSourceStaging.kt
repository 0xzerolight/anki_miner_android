package com.ankiminer.android.reading

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.ankiminer.android.media.CancellableProviderIo
import java.io.IOException

/**
 * Process-owned production staging graph shared by startup cleanup and reading runs. Sources are
 * staged under `noBackupFilesDir`, never `cacheDir`: a run holds its copy (up to the job byte cap)
 * through parked curation and the engine's image phase, and the OS may evict `cacheDir` at any time
 * (the [com.ankiminer.android.media.SafJobFileOwner] KDoc records the same move for video and audio).
 */
internal class AndroidReadingSourceStaging(context: Context) {
    private val applicationContext = context.applicationContext
    private val stagingRoot = readingSourceStagingRoot(applicationContext.noBackupFilesDir)

    val stager =
        ReadingSourceStager(
            stagingRoot = stagingRoot,
            inputOpener =
                ReadingSourceInputOpener { document, cancellation ->
                    CancellableProviderIo.open(cancellation) { signal ->
                        val descriptor =
                            applicationContext.contentResolver.openFileDescriptor(
                                Uri.parse(document.uri),
                                "r",
                                signal,
                            ) ?: throw IOException("The selected reading source could not be opened")
                        try {
                            OpenedReadingSource(
                                stream = ParcelFileDescriptor.AutoCloseInputStream(descriptor),
                                sizeBytes = descriptor.statSize.takeIf { it >= 0L },
                            )
                        } catch (failure: Throwable) {
                            try {
                                descriptor.close()
                            } catch (cleanupFailure: Exception) {
                                failure.addSuppressed(cleanupFailure)
                            }
                            throw failure
                        }
                    }
                },
        )

    val janitor =
        ReadingSourceStageJanitor(
            readingSourceSweepRoots(applicationContext.noBackupFilesDir, applicationContext.cacheDir),
        )
}
