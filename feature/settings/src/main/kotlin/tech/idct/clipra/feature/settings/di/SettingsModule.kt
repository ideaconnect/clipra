package tech.idct.clipra.feature.settings.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import tech.idct.clipra.feature.settings.AppCompatLanguages
import tech.idct.clipra.feature.settings.AppLanguages

@Module
@InstallIn(SingletonComponent::class)
abstract class SettingsModule {
    @Binds
    abstract fun appLanguages(languages: AppCompatLanguages): AppLanguages
}
