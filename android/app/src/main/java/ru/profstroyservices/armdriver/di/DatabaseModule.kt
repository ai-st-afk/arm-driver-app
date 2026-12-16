package ru.profstroyservices.armdriver.di

import android.content.Context
import androidx.room.Room
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import ru.profstroyservices.armdriver.data.db.AppDatabase
import ru.profstroyservices.armdriver.data.db.CachedAssignmentDao
import ru.profstroyservices.armdriver.data.db.MIGRATION_3_4
import ru.profstroyservices.armdriver.data.db.MIGRATION_4_5
import ru.profstroyservices.armdriver.data.db.MIGRATION_5_6
import ru.profstroyservices.armdriver.data.db.MIGRATION_6_7
import ru.profstroyservices.armdriver.data.db.MIGRATION_7_8
import ru.profstroyservices.armdriver.data.db.MIGRATION_8_9
import ru.profstroyservices.armdriver.data.db.MIGRATION_9_10
import ru.profstroyservices.armdriver.data.db.MIGRATION_10_11
import ru.profstroyservices.armdriver.data.db.MIGRATION_11_12
import ru.profstroyservices.armdriver.data.db.MIGRATION_12_13
import ru.profstroyservices.armdriver.data.db.MIGRATION_13_14
import ru.profstroyservices.armdriver.data.db.MIGRATION_14_15
import ru.profstroyservices.armdriver.data.db.PendingEventDao
import ru.profstroyservices.armdriver.data.db.PendingPhotoDao
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Provides
    @Singleton
    fun provideAppDatabase(@ApplicationContext context: Context): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, "arm-driver.db")
            .addMigrations(MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15)
            // Схемы 1 и 2 существовали только на машинах разработки — их
            // пересоздаём. Начиная с 3 база переживает обновление приложения,
            // иначе вместе с ней уедет неотправленная очередь событий.
            .fallbackToDestructiveMigrationFrom(1, 2)
            .build()

    @Provides
    fun providePendingEventDao(db: AppDatabase): PendingEventDao = db.pendingEventDao()

    @Provides
    fun provideCachedAssignmentDao(db: AppDatabase): CachedAssignmentDao = db.cachedAssignmentDao()

    @Provides
    fun providePendingPhotoDao(db: AppDatabase): PendingPhotoDao = db.pendingPhotoDao()
}
