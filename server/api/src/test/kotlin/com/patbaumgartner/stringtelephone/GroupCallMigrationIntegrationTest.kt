package com.patbaumgartner.stringtelephone

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import org.springframework.jdbc.core.simple.JdbcClient
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GroupCallMigrationIntegrationTest {
    @Test
    fun `legacy duplicate active calls are closed before V19 creates its unique index`() {
        val properties = TestPostgres.springArgs()
        val dataSource = HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = properties.getValue("spring.datasource.url")
                username = properties.getValue("spring.datasource.username")
                password = properties.getValue("spring.datasource.password")
                maximumPoolSize = 4
            },
        )
        try {
            Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").target("18").load().migrate()
            val db = JdbcClient.create(dataSource)
            db.sql("INSERT INTO users(id, username, display_name, active, api_token_hash, created_at) VALUES('alice-id', 'alice', 'Alice', 1, 'unused', 0)").update()
            db.sql("INSERT INTO groups(id, name, creator, created_at, updated_at) VALUES('group-1', 'Legacy', 'alice', 0, 0)").update()
            insertCall(db, "conf-first", startedAt = 10)
            insertCall(db, "conf-second", startedAt = 20)

            Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate()

            assertEquals(
                listOf("conf-first"),
                db.sql("SELECT bridge_id FROM group_calls WHERE ended_at IS NULL").query(String::class.java).list(),
            )
            assertEquals(
                listOf(-1L, 20L),
                db.sql("SELECT COALESCE(ended_at, -1) FROM group_calls ORDER BY started_at").query(Long::class.java).list(),
            )
            assertEquals(
                0,
                db.sql("SELECT count(*) FROM group_call_participants WHERE bridge_id = 'conf-second' AND left_at IS NULL")
                    .query(Int::class.java).single(),
            )
            val indexes = db.sql("SELECT indexname FROM pg_indexes WHERE tablename = 'group_calls'")
                .query(String::class.java).list()
            assertTrue("idx_group_calls_one_active" in indexes)
        } finally {
            dataSource.close()
        }
    }

    @Test
    fun `V18_1 applies safely out of order to an existing V19 database`() {
        val properties = TestPostgres.springArgs()
        val dataSource = HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = properties.getValue("spring.datasource.url")
                username = properties.getValue("spring.datasource.username")
                password = properties.getValue("spring.datasource.password")
                maximumPoolSize = 4
            },
        )
        val v19FileName = "V19__group_call_reconciliation.sql"
        val legacyV19Directory = Files.createTempDirectory("string-telephone-v19")
        val v19Script = legacyV19Directory.resolve(v19FileName)
        try {
            Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").target("18").load().migrate()
            // Flyway 12 cannot ignore one version by pattern. Apply the original
            // V19 script alone to construct the legacy state with its real checksum.
            requireNotNull(javaClass.getResourceAsStream("/db/migration/$v19FileName")).use { input ->
                Files.copy(input, v19Script)
            }
            Flyway.configure()
                .dataSource(dataSource)
                .locations("filesystem:$legacyV19Directory")
                .ignoreMigrationPatterns("versioned:missing")
                .load()
                .migrate()
            val db = JdbcClient.create(dataSource)
            val historyBefore = migrationHistory(db)
            assertEquals("19", historyBefore.last().version)
            assertTrue(historyBefore.none { it.version == "18.1" })

            val flyway = Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").outOfOrder(true).load()
            val migrateResult = flyway.migrate()
            val validateResult = flyway.validateWithResult()

            assertEquals(1, migrateResult.migrationsExecuted)
            assertTrue(validateResult.validationSuccessful)
            val historyAfter = migrationHistory(db)
            assertEquals(historyBefore, historyAfter.filterNot { it.version == "18.1" })
            assertEquals(1, historyAfter.count { it.version == "18.1" && it.success })
        } finally {
            Files.deleteIfExists(v19Script)
            Files.deleteIfExists(legacyV19Directory)
            dataSource.close()
        }
    }

    private fun migrationHistory(db: JdbcClient): List<MigrationHistoryRow> =
        db.sql(
            "SELECT installed_rank, version, checksum, success " +
                "FROM flyway_schema_history ORDER BY installed_rank",
        ).query { resultSet, _ ->
            MigrationHistoryRow(
                installedRank = resultSet.getInt("installed_rank"),
                version = resultSet.getString("version"),
                checksum = resultSet.getInt("checksum").takeUnless { resultSet.wasNull() },
                success = resultSet.getBoolean("success"),
            )
        }.list()

    private data class MigrationHistoryRow(
        val installedRank: Int,
        val version: String?,
        val checksum: Int?,
        val success: Boolean,
    )

    private fun insertCall(db: JdbcClient, bridgeId: String, startedAt: Long) {
        db.sql(
            "INSERT INTO group_calls(bridge_id, group_id, starter, with_video, started_at) " +
                "VALUES(:bridgeId, 'group-1', 'alice', FALSE, :startedAt)",
        ).param("bridgeId", bridgeId).param("startedAt", startedAt).update()
        db.sql(
            "INSERT INTO group_call_participants(bridge_id, username, joined_at) " +
                "VALUES(:bridgeId, 'alice', :startedAt)",
        ).param("bridgeId", bridgeId).param("startedAt", startedAt).update()
    }
}
