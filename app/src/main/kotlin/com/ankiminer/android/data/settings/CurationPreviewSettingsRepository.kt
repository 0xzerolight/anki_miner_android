package com.ankiminer.android.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

// Deliberately not a key in DataStoreAppSettingsRepository: like desktop's ui_state.ini it is
// remembered view state, so it neither travels in a settings backup nor goes back on a reset.
private val Context.ankiMinerCurationPreviewDataStore by
    preferencesDataStore(name = "anki_miner_curation_preview_v1")

/** The curation preview's remembered view choices. */
internal interface CurationPreviewSettingsRepository {
    /** Whether the cue is drawn over the video; true until turned off (burned-in subtitles). */
    val subtitlesShown: Flow<Boolean>

    suspend fun setSubtitlesShown(shown: Boolean)
}

internal class DataStoreCurationPreviewSettingsRepository internal constructor(
    private val store: DataStore<Preferences>,
) : CurationPreviewSettingsRepository {
    constructor(context: Context) : this(context.applicationContext.ankiMinerCurationPreviewDataStore)

    override val subtitlesShown: Flow<Boolean> =
        store.data
            .catch { failure -> if (failure is IOException) emit(emptyPreferences()) else throw failure }
            .map(::readShown)

    override suspend fun setSubtitlesShown(shown: Boolean) {
        store.updateData { preferences ->
            preferences.toMutablePreferences().apply { this[SUBTITLES_SHOWN] = shown }.toPreferences()
        }
    }

    private companion object {
        val SUBTITLES_SHOWN = booleanPreferencesKey("curation_subtitles_shown")

        // A value stored under the wrong type throws on read; shown is the default it falls back to.
        fun readShown(preferences: Preferences): Boolean =
            try {
                preferences[SUBTITLES_SHOWN] ?: true
            // instrumentation: silent — a mistyped view flag reads as its default
            } catch (_: ClassCastException) {
                true
            }
    }
}
