package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        BotSettingEntity::class,
        WhatsAppSessionEntity::class,
        MessageRecordEntity::class,
        ViewOnceRecordEntity::class,
        CommandStatEntity::class,
        JobHistoryEntity::class,
        ActivityLogEntity::class,
        ChatMemoryEntity::class,
        GroupRuleEntity::class,
        AntiDeleteFilterEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class NexusDatabase : RoomDatabase() {
    abstract fun settingsDao(): SettingsDao
    abstract fun sessionDao(): SessionDao
    abstract fun messageRecordDao(): MessageRecordDao
    abstract fun viewOnceDao(): ViewOnceDao
    abstract fun commandStatDao(): CommandStatDao
    abstract fun jobHistoryDao(): JobHistoryDao
    abstract fun activityLogDao(): ActivityLogDao
    abstract fun chatMemoryDao(): ChatMemoryDao
    abstract fun groupRuleDao(): GroupRuleDao
    abstract fun antiDeleteFilterDao(): AntiDeleteFilterDao

    companion object {
        private const val DB_NAME = "nexus_whatsapp_bot.db"

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE message_records ADD COLUMN sourceLabel TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE message_records ADD COLUMN isEdited INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE message_records ADD COLUMN editedText TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE message_records ADD COLUMN editedAt INTEGER")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_message_records_isEdited` ON `message_records` (`isEdited`)")
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE viewonce_records ADD COLUMN mediaId TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE viewonce_records ADD COLUMN mimeType TEXT NOT NULL DEFAULT ''")
            }
        }

        @Volatile
        private var INSTANCE: NexusDatabase? = null

        fun getInstance(context: Context): NexusDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    NexusDatabase::class.java,
                    DB_NAME
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
