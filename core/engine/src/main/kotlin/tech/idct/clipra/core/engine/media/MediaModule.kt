package tech.idct.clipra.core.engine.media

import android.content.Context
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import tech.idct.clipra.core.engine.export.ExportManager
import tech.idct.clipra.core.model.export.RunningExport
import java.io.File
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object MediaModule {
    @Provides
    @Singleton
    fun mediaCache(@ApplicationContext context: Context): MediaCache =
        MediaCache(File(context.cacheDir, "media"))

    @Provides
    fun lastingAccess(@ApplicationContext context: Context): LastingAccess =
        LastingAccess.of(context)
}

/** The seams the features reach the device's media work through, so a JVM test can fake them. */
@Module
@InstallIn(SingletonComponent::class)
abstract class MediaBindings {
    /** Follow face's search (#336). */
    @Binds
    abstract fun faceFinder(tracks: FaceTracks): FaceFinder

    /** What core:data asks before it deletes files an export may read (#494). */
    @Binds
    abstract fun runningExport(exports: ExportManager): RunningExport
}
