package com.example.data.local

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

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
    version = 1,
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

        @Volatile
        private var INSTANCE: NexusDatabase? = null

        fun getInstance(context: Context): NexusDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    NexusDatabase::class.java,
                    DB_NAME
                )
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
