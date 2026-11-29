package com.ankiminer.android.data.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class CurationPreviewSettingsRepositoryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `subtitles show over the video until turned off`() =
        runTest {
            val repository = DataStoreCurationPreviewSettingsRepository(createDataStore(backgroundScope, "fresh"))

            assertTrue(repository.subtitlesShown.first())
        }

    @Test
    fun `the choice lives in the store`() =
        runTest {
            val dataStore = createDataStore(backgroundScope, "choice")
            DataStoreCurationPreviewSettingsRepository(dataStore).setSubtitlesShown(false)

            assertFalse(DataStoreCurationPreviewSettingsRepository(dataStore).subtitlesShown.first())

            DataStoreCurationPreviewSettingsRepository(dataStore).setSubtitlesShown(true)

            assertTrue(DataStoreCurationPreviewSettingsRepository(dataStore).subtitlesShown.first())
        }

    @Test
    fun `a value stored under the wrong type reads as shown`() =
        runTest {
            val dataStore = createDataStore(backgroundScope, "corrupt")
            dataStore.updateData { preferences ->
                preferences.toMutablePreferences().apply {
                    this[stringPreferencesKey("curation_subtitles_shown")] = "maybe"
                }.toPreferences()
            }

            assertTrue(DataStoreCurationPreviewSettingsRepository(dataStore).subtitlesShown.first())
        }

    private fun createDataStore(
        scope: CoroutineScope,
        name: String,
    ): DataStore<Preferences> =
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(temporaryFolder.root, "$name.preferences_pb") },
        )
}
