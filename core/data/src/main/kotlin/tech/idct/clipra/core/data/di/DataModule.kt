package tech.idct.clipra.core.data.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.room.Room
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import tech.idct.clipra.core.data.db.ClipraDatabase
import tech.idct.clipra.core.data.db.ProjectIndexDao
import tech.idct.clipra.core.data.project.ProjectFiles
import tech.idct.clipra.core.data.project.WallClock
import tech.idct.clipra.core.model.Recordings
import tech.idct.clipra.core.model.SharedCopies
import java.io.File
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DataModule {
    @Provides
    @Singleton
    fun settingsDataStore(@ApplicationContext context: Context): DataStore<Preferences> =
        PreferenceDataStoreFactory.create { context.preferencesDataStoreFile("settings") }

    @Provides
    @Singleton
    fun database(@ApplicationContext context: Context): ClipraDatabase =
        Room.databaseBuilder(context, ClipraDatabase::class.java, "clipra.db").build()

    @Provides
    fun projectIndexDao(database: ClipraDatabase): ProjectIndexDao = database.projectIndexDao()

    /** Project documents live in app storage, never in a cache: they are the user's work. */
    @Provides
    @Singleton
    fun projectFiles(@ApplicationContext context: Context): ProjectFiles =
        ProjectFiles(File(context.filesDir, "projects"))

    /**
     * Copies of shared media Clipra can't keep access to (#338): app storage, kept when the cache
     * is cleared, as recordings are; deleted with the last project that uses them, and once no
     * project links them when the last open project closes (#361). Neither happens while an
     * export runs: they stay until it has ended (#494).
     */
    @Provides
    @Singleton
    fun sharedCopies(@ApplicationContext context: Context): SharedCopies =
        SharedCopies(File(context.filesDir, SharedCopies.FOLDER))

    /**
     * Voiceovers (#41): the folder the recorder writes into and the clean-up of files no
     * project links (#361) reads, so the two can't drift apart.
     */
    @Provides
    @Singleton
    fun recordings(@ApplicationContext context: Context): Recordings =
        Recordings(File(context.filesDir, Recordings.FOLDER))

    @Provides
    fun wallClock(): WallClock = WallClock(System::currentTimeMillis)

    @Provides
    @IoDispatcher
    fun ioDispatcher(): CoroutineDispatcher = Dispatchers.IO

    @Provides
    @Singleton
    @ApplicationScope
    fun applicationScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
}
