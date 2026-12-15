package io.github.ninbyo02.lami.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.ninbyo02.lami.api.ssh.SshTunnels
import io.github.ninbyo02.lami.db.dao.BaseUrlDao
import io.github.ninbyo02.lami.db.dao.ModelPreferenceDao
import io.github.ninbyo02.lami.db.dao.ServerProfileDao
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.db.entity.SelectedModel
import io.github.ninbyo02.lami.db.entity.ServerHost

@Database(entities = [BaseUrl::class, SelectedModel::class, ServerHost::class], version = 4, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun baseUrlDao(): BaseUrlDao
    abstract fun modelPreferenceDao(): ModelPreferenceDao
    abstract fun serverProfileDao(): ServerProfileDao

    companion object {
        @Volatile
        private var INSTANCE: AppDatabase? = null
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `base_url_new` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `url` TEXT NOT NULL,
                        `isActive` INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `base_url_new` (`url`, `isActive`)
                    SELECT `url`, 1 FROM `base_url` LIMIT 1
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `base_url`")
                db.execSQL("ALTER TABLE `base_url_new` RENAME TO `base_url`")
            }
        }
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `selected_model` (
                        `baseUrl` TEXT NOT NULL,
                        `modelName` TEXT NOT NULL,
                        PRIMARY KEY(`baseUrl`)
                    )
                    """.trimIndent()
                )
            }
        }

        internal val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `server_host` (
                        `id` TEXT NOT NULL PRIMARY KEY,
                        `name` TEXT NOT NULL,
                        `address` TEXT NOT NULL,
                        `unloadMode` TEXT NOT NULL,
                        `codexUrl` TEXT NOT NULL,
                        `codexKey` TEXT NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("ALTER TABLE `base_url` ADD COLUMN `hostId` TEXT REFERENCES `server_host`(`id`) ON DELETE CASCADE")
                db.execSQL("ALTER TABLE `base_url` ADD COLUMN `provider` TEXT")
                db.execSQL("ALTER TABLE `base_url` ADD COLUMN `label` TEXT")
                db.execSQL("ALTER TABLE `base_url` ADD COLUMN `apiKey` TEXT")
                db.execSQL("ALTER TABLE `base_url` ADD COLUMN `unloadMode` TEXT")
                db.execSQL("ALTER TABLE `base_url` ADD COLUMN `exactApiPath` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_base_url_hostId` ON `base_url` (`hostId`)")
            }
        }

        fun getDatabase(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "app_database"
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                    .build().also {
                        SshTunnels.initialize(context)
                        INSTANCE = it
                    }
            }
        }
    }
}
