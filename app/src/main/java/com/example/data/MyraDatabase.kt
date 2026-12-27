package com.example.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        MessageEntity::class,
        UserPreferenceEntity::class,
        InteractionHistoryEntity::class,
        ExperienceEntity::class,
        LearnedSkillEntity::class,
        FailedStrategyEntity::class,
        LearnedFactEntity::class,
        TopicEntity::class
    ],
    version = 3,
    exportSchema = false
)
abstract class MyraDatabase : RoomDatabase() {
    abstract fun messageDao(): MessageDao
    abstract fun preferenceDao(): PreferenceDao
    abstract fun interactionHistoryDao(): InteractionHistoryDao
    abstract fun experienceDao(): ExperienceDao
    abstract fun learnedSkillDao(): LearnedSkillDao
    abstract fun failedStrategyDao(): FailedStrategyDao
    abstract fun learnedFactDao(): LearnedFactDao
    abstract fun topicDao(): TopicDao

    companion object {
        @Volatile
        private var INSTANCE: MyraDatabase? = null

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Version 1 to 2 migration if any
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Add columns to messages table safely without dropping history
                db.execSQL("ALTER TABLE messages ADD COLUMN messageId TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE messages ADD COLUMN conversationId TEXT NOT NULL DEFAULT 'default'")
                db.execSQL("ALTER TABLE messages ADD COLUMN role TEXT NOT NULL DEFAULT 'USER'")
                db.execSQL("ALTER TABLE messages ADD COLUMN normalizedText TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE messages ADD COLUMN topicId TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE messages ADD COLUMN topicLabel TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE messages ADD COLUMN parentMessageId TEXT DEFAULT NULL")
                db.execSQL("ALTER TABLE messages ADD COLUMN relatedRequestId INTEGER DEFAULT NULL")
                db.execSQL("ALTER TABLE messages ADD COLUMN responseSource TEXT DEFAULT NULL")

                // Backfill accurate role and stable unique messageId for pre-existing rows
                db.execSQL("UPDATE messages SET role = CASE WHEN isUser = 1 THEN 'USER' ELSE 'ASSISTANT' END")
                db.execSQL("UPDATE messages SET messageId = 'legacy_' || id WHERE messageId = ''")

                // Create topics table
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS topics (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        topicId TEXT NOT NULL,
                        topicLabel TEXT NOT NULL,
                        createdAt INTEGER NOT NULL,
                        lastActiveAt INTEGER NOT NULL,
                        topicStatus TEXT NOT NULL,
                        summary TEXT DEFAULT NULL
                    )
                """.trimIndent())
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_topics_topicId ON topics(topicId)")
            }
        }

        fun getDatabase(context: Context): MyraDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    MyraDatabase::class.java,
                    "myra_assistant_db"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .fallbackToDestructiveMigration(dropAllTables = false)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
