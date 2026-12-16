package com.kofu.assistant

import com.kofu.assistant.data.rag.KofuRagDatabase
import com.kofu.assistant.data.rag.ReadOnlySqlValidator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReadOnlySqlTest {

    @Test
    fun `allows safe single-statement SELECT queries against whitelisted tables`() {
        val validQueries = listOf(
            "SELECT id, title FROM rag_documents LIMIT 10",
            "select count(*) from rag_documents where domain = 'AI_EDGE';",
            "SELECT title, citation FROM rag_documents_fts WHERE rag_documents_fts MATCH 'snapdragon' LIMIT 5",
            "SELECT key, value FROM rag_meta"
        )
        for (sql in validQueries) {
            val res = ReadOnlySqlValidator.validate(sql)
            assertTrue("Expected valid SELECT to pass: $sql (err=${res.exceptionOrNull()?.message})", res.isSuccess)
        }
    }

    @Test
    fun `rejects mutating, pragma, attach, multi-statement, comment, and non-whitelisted queries`() {
        val maliciousQueries = listOf(
            "",
            "   ",
            "PRAGMA table_info(rag_documents)",
            "ATTACH DATABASE '/tmp/pwn.db' AS pwn",
            "INSERT INTO rag_documents VALUES ('1','x','t','k','c','cit','S')",
            "UPDATE rag_documents SET title = 'hacked'",
            "DELETE FROM rag_documents",
            "DROP TABLE rag_documents",
            "ALTER TABLE rag_documents ADD COLUMN evil TEXT",
            "CREATE TABLE evil (id INT)",
            "SELECT * FROM rag_documents; DROP TABLE rag_documents;",
            "SELECT * FROM rag_documents -- bypass",
            "SELECT * FROM rag_documents /* block comment */",
            "SELECT * FROM sqlite_master",
            "SELECT * FROM users_private_table",
            "SELECT * FROM rag_documents\u0000"
        )
        for (sql in maliciousQueries) {
            val res = ReadOnlySqlValidator.validate(sql)
            assertFalse("Expected unsafe SQL to be rejected: $sql", res.isSuccess)
        }
    }

    @Test
    fun `in-memory KofuRagDatabase executeReadOnlySql blocks unsafe SQL and supports valid SELECT`() {
        val candidates = listOf(
            File("src/main/assets/rag/kofu_knowledge_shards.json"),
            File("app/src/main/assets/rag/kofu_knowledge_shards.json")
        )
        val shards = candidates.first { it.exists() }
        val db = KofuRagDatabase.createInMemoryForTest(shards.inputStream())

        val bad = db.executeReadOnlySql("DELETE FROM rag_documents")
        assertFalse(bad.isSuccess)
        assertTrue(bad.error != null)

        val good = db.executeReadOnlySql("SELECT id, title, domain FROM rag_documents LIMIT 5")
        assertTrue("Valid SELECT should succeed in-memory too: ${good.error}", good.isSuccess)
        assertTrue(good.rowCount in 1..5)
    }
}
