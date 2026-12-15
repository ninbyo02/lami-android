package io.github.ninbyo02.lami.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/** Adds durable task state alongside existing chat history. */
internal val MIGRATION_16_17: Migration = object : Migration(16, 17) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `agent_task` (
                `id` TEXT NOT NULL,
                `originKey` TEXT NOT NULL,
                `planDigest` TEXT NOT NULL,
                `chatId` INTEGER,
                `title` TEXT NOT NULL,
                `profileId` TEXT NOT NULL,
                `policyRevision` INTEGER NOT NULL,
                `planRevision` INTEGER NOT NULL,
                `state` TEXT NOT NULL,
                `blockedReason` TEXT,
                `control` TEXT NOT NULL,
                `version` INTEGER NOT NULL,
                `runVersion` INTEGER NOT NULL,
                `finalMessageId` INTEGER,
                `createdAtEpochMs` INTEGER NOT NULL,
                `updatedAtEpochMs` INTEGER NOT NULL,
                PRIMARY KEY(`id`)
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_agent_task_originKey` " +
                "ON `agent_task` (`originKey`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_agent_task_chatId` " +
                "ON `agent_task` (`chatId`)",
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `task_step` (
                `id` TEXT NOT NULL,
                `taskId` TEXT NOT NULL,
                `ordinal` INTEGER NOT NULL,
                `capabilityId` TEXT NOT NULL,
                `providerId` TEXT NOT NULL,
                `providerRevision` TEXT NOT NULL,
                `principalRef` TEXT NOT NULL,
                `targetRevision` TEXT NOT NULL,
                `destinationLabel` TEXT NOT NULL,
                `inputSchemaVersion` INTEGER NOT NULL,
                `inputJson` TEXT NOT NULL,
                `reviewText` TEXT NOT NULL,
                `effect` TEXT NOT NULL,
                `requiresApproval` INTEGER NOT NULL,
                `timeoutMs` INTEGER NOT NULL,
                `operationKey` TEXT NOT NULL,
                `subjectHash` TEXT NOT NULL,
                `state` TEXT NOT NULL,
                `fence` INTEGER NOT NULL,
                `activeAttemptId` TEXT,
                `outputText` TEXT,
                `retryable` INTEGER NOT NULL,
                PRIMARY KEY(`id`),
                FOREIGN KEY(`taskId`) REFERENCES `agent_task`(`id`)
                    ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_task_step_taskId_ordinal` " +
                "ON `task_step` (`taskId`, `ordinal`)",
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_task_step_operationKey` " +
                "ON `task_step` (`operationKey`)",
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `task_attempt` (
                `id` TEXT NOT NULL,
                `stepId` TEXT NOT NULL,
                `fence` INTEGER NOT NULL,
                `ownerSession` TEXT NOT NULL,
                `operationKey` TEXT NOT NULL,
                `state` TEXT NOT NULL,
                `startedAtEpochMs` INTEGER NOT NULL,
                `dispatchedAtEpochMs` INTEGER,
                `finishedAtEpochMs` INTEGER,
                `receiptId` TEXT,
                `resultCode` TEXT,
                PRIMARY KEY(`id`),
                FOREIGN KEY(`stepId`) REFERENCES `task_step`(`id`)
                    ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_task_attempt_stepId_fence` " +
                "ON `task_attempt` (`stepId`, `fence`)",
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `task_approval` (
                `id` TEXT NOT NULL,
                `stepId` TEXT NOT NULL,
                `subjectHash` TEXT NOT NULL,
                `planRevision` INTEGER NOT NULL,
                `processSession` TEXT NOT NULL,
                `reviewText` TEXT NOT NULL,
                `state` TEXT NOT NULL,
                `requestedAtEpochMs` INTEGER NOT NULL,
                `expiresAtEpochMs` INTEGER NOT NULL,
                `expiresAtElapsedMs` INTEGER NOT NULL,
                `decidedAtEpochMs` INTEGER,
                `decisionActor` TEXT,
                `consumedByAttemptId` TEXT,
                PRIMARY KEY(`id`),
                FOREIGN KEY(`stepId`) REFERENCES `task_step`(`id`)
                    ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_task_approval_stepId` " +
                "ON `task_approval` (`stepId`)",
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `task_event` (
                `id` TEXT NOT NULL,
                `taskId` TEXT,
                `sequence` INTEGER,
                `kind` TEXT NOT NULL,
                `summary` TEXT NOT NULL,
                `occurredAtEpochMs` INTEGER NOT NULL,
                `commandId` TEXT,
                `commandFingerprint` TEXT,
                `commandResult` TEXT,
                `taskVersionAfter` INTEGER NOT NULL,
                PRIMARY KEY(`id`),
                FOREIGN KEY(`taskId`) REFERENCES `agent_task`(`id`)
                    ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_task_event_taskId_sequence` " +
                "ON `task_event` (`taskId`, `sequence`)",
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_task_event_commandId` " +
                "ON `task_event` (`commandId`)",
        )
    }
}
