package ru.profstroyservices.armdriver.data.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

// С версии 3 миграции настоящие, а не destructive: снос базы при обновлении
// приложения уносит вместе с ней неотправленную очередь событий, а это факты
// смены, которых больше нигде нет (в 1С они ещё не дошли).
val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE pending_events ADD COLUMN lastError TEXT")
    }
}

val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE pending_events ADD COLUMN cancelled INTEGER NOT NULL DEFAULT 0")
    }
}

// Отказ загрузки фото (1С временно недоступна и т.п.) раньше проглатывался
// молча — та же дыра, что была у событий до lastError, только для фото.
val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE pending_photos ADD COLUMN lastError TEXT")
        // Существующие строки старше самой миграции — 0 сортирует их как
        // самые старые, точная дата тут не важна.
        db.execSQL("ALTER TABLE pending_photos ADD COLUMN enqueuedAt INTEGER NOT NULL DEFAULT 0")
    }
}

val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE pending_events ADD COLUMN assignmentVersion INTEGER")
    }
}

// Разовая геометка к событию — контракт 1С, architecture.md §14, п.9.
val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE pending_events ADD COLUMN latitude REAL")
        db.execSQL("ALTER TABLE pending_events ADD COLUMN longitude REAL")
        db.execSQL("ALTER TABLE pending_events ADD COLUMN locationAccuracy INTEGER")
        db.execSQL("ALTER TABLE pending_events ADD COLUMN locationFixTime TEXT")
    }
}

// Несколько фото на этап: к какому событию снимок и что на нём.
val MIGRATION_8_9 = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE pending_photos ADD COLUMN eventId TEXT")
        db.execSQL("ALTER TABLE pending_photos ADD COLUMN kind TEXT")
    }
}

val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE pending_events ADD COLUMN reason TEXT")
        db.execSQL("ALTER TABLE cached_assignments ADD COLUMN ackRequiredVersion INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE cached_assignments ADD COLUMN changedUnloadTripIds TEXT NOT NULL DEFAULT ''")
    }
}

val MIGRATION_10_11 = object : Migration(10, 11) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE pending_events ADD COLUMN reasonCode TEXT")
    }
}

val MIGRATION_11_12 = object : Migration(11, 12) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE pending_photos ADD COLUMN comment TEXT")
    }
}

val MIGRATION_12_13 = object : Migration(12, 13) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE pending_events ADD COLUMN slotId TEXT")
    }
}

val MIGRATION_13_14 = object : Migration(13, 14) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE pending_events ADD COLUMN sendNotBefore INTEGER")
        db.execSQL("ALTER TABLE pending_events ADD COLUMN firstAttemptAt TEXT")
        db.execSQL("ALTER TABLE pending_events ADD COLUMN confirmedAt TEXT")
    }
}

val MIGRATION_14_15 = object : Migration(14, 15) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE pending_events ADD COLUMN workIntervalId TEXT")
        db.execSQL("ALTER TABLE pending_events ADD COLUMN workResultVersions TEXT")
    }
}
