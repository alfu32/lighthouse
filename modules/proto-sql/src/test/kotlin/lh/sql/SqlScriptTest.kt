package lh.sql

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SqlScriptTest {
    private fun texts(s: String, f: SqlFlavor = SqlFlavor.GENERIC) = SqlScript.split(s, f).map { it.text }

    @Test fun `splits on semicolons and ignores empty and comment-only statements`() {
        assertEquals(listOf("select 1", "select 2"), texts("select 1;; -- nothing\n ; select 2;  /* tail */"))
    }

    @Test fun `never splits inside strings identifiers or comments`() {
        assertEquals(listOf("select 'a;b', \"c;d\", `e;f` from t -- x;y\n"  .trim(), "select 2"), texts("select 'a;b', \"c;d\", `e;f` from t -- x;y\n; select 2"))
        assertEquals(listOf("select 'it''s; fine'"), texts("select 'it''s; fine';"))
        assertEquals(listOf("select 1 /* ; */ + 2"), texts("select 1 /* ; */ + 2"))
    }

    @Test fun `postgres dollar quoting and nested comments`() {
        val s = "create function f() returns int as \$\$ begin return 1; end; \$\$ language plpgsql; select \$tag\$ a; b \$tag\$; select /* a /* nested ; */ ; */ 3"
        val r = texts(s, SqlFlavor.POSTGRES)
        assertEquals(3, r.size, r.toString())
        assertTrue(r[0].endsWith("language plpgsql"))
        assertEquals("select \$tag\$ a; b \$tag\$", r[1])
        // outside PostgreSQL a dollar sign is just a character
        assertEquals(2, texts("select 1 \$\$ x; y \$\$").size)
    }

    @Test fun `named parameters become question marks and are recorded in order`() {
        val st = SqlScript.split("select * from t where a = :id and b = :name and c = :id")[0]
        assertEquals("select * from t where a = ? and b = ? and c = ?", st.prepared)
        assertEquals(listOf("id", "name", "id"), st.bindings)
    }

    @Test fun `marker offsets point at every parameter question mark in the prepared text`() {
        val st = SqlScript.split("  select '?' as q, :b , :a, x::int where y = :a  ;  select 2")[0]
        assertEquals(st.bindings.size, st.markers.size)
        assertTrue(st.markers.all { st.prepared[it] == '?' }, st.prepared + st.markers)
        assertEquals(3, st.markers.size)
        assertEquals("select '?' as q, ", st.prepared.substring(0, st.markers[0]))
        val tail = SqlScript.split("select 1;\n  select :x")[1]
        assertEquals(listOf(7), tail.markers.also { assertEquals('?', tail.prepared[it[0]]) })
    }

    @Test fun `parameters inside strings comments and quoted identifiers are ignored`() {
        val st = SqlScript.split("select ':a', \":b\" -- :c\n, 1 /* :d */ where x = :e")[0]
        assertEquals(listOf("e"), st.bindings)
        assertTrue(st.prepared.contains("':a'") && st.prepared.contains("\":b\""))
    }

    @Test fun `double colon casts are not parameters`() {
        val st = SqlScript.split("select a::int, :x::text, b ::numeric from t", SqlFlavor.POSTGRES)[0]
        assertEquals(listOf("x"), st.bindings)
        assertEquals("select a::int, ?::text, b ::numeric from t", st.prepared)
    }

    @Test fun `positional parameters are numbered across the script`() {
        val st = SqlScript.split("insert into t values (?, ?); select * from t where a = ?")
        assertEquals(listOf("1", "2"), st[0].bindings)
        assertEquals(listOf("3"), st[1].bindings)
    }

    @Test fun `mixing named and positional parameters in one statement is rejected`() {
        assertFailsWith<SqlScriptException> { SqlScript.split("select ? , :a") }
    }

    @Test fun `postgres double question mark is the jsonb operator escape`() {
        val st = SqlScript.split("select '{}'::jsonb ?? 'a', ?", SqlFlavor.POSTGRES)[0]
        assertEquals(listOf("1"), st.bindings)
    }

    @Test fun `begin end blocks keep their inner semicolons`() {
        val proc = "create procedure p() begin insert into t values (1); if x then select 1; end if; select case when 1 = 1 then 2 end; end"
        val r = texts("$proc; select 9")
        assertEquals(listOf(proc, "select 9"), r)
        val trig = "create trigger trg after insert on t begin update u set a = 1; update u set b = 2; end"
        assertEquals(listOf(trig, "select 1"), texts("$trig; select 1"))
    }

    @Test fun `plain begin transaction is not a block`() {
        assertEquals(listOf("begin", "insert into t values (1)", "commit"), texts("begin; insert into t values (1); commit;"))
        assertEquals(listOf("begin transaction", "select 1"), texts("begin transaction; select 1"))
    }

    @Test fun `custom delimiter lines`() {
        val s = "-- delimiter: //\ncreate procedure p() begin select 1; select 2; end //\nselect 3 //\n-- delimiter: ;\nselect 4;"
        val r = texts(s)
        assertEquals(3, r.size, r.toString())
        assertTrue(r[0].startsWith("create procedure") && r[0].contains("select 1; select 2;"))
        assertEquals("select 3", r[1]); assertEquals("select 4", r[2])
        assertEquals(listOf("select 1;select 2"), texts("DELIMITER \$\$\nselect 1;select 2 \$\$").map { it.trim() })
    }

    @Test fun `slash line ends a plsql block`() {
        val r = texts("begin\n  null;\nend;\n/\nselect 1 from dual", SqlFlavor.ORACLE)
        assertEquals(2, r.size, r.toString())
    }

    @Test fun `statement lines and first keyword`() {
        val st = SqlScript.split("-- c\n\nselect 1;\n\n  insert into t values (1)")
        assertEquals(listOf(3, 5), st.map { it.line })
        assertEquals(listOf("SELECT", "INSERT"), st.map { it.firstKeyword })
    }

    @Test fun `mysql backslash escapes and hash comments`() {
        assertEquals(listOf("select 'a\\'b;c'", "select 2"), texts("select 'a\\'b;c'; select 2", SqlFlavor.MYSQL))
        assertEquals(listOf("select 1 # x; y\n, 2".trim()), texts("select 1 # x; y\n, 2", SqlFlavor.MYSQL))
    }

    @Test fun `sqlserver bracket identifiers`() {
        assertEquals(2, texts("select [a;b] from t; select 2", SqlFlavor.SQLSERVER).size)
    }

    @Test fun `placeholders listing`() {
        val p = SqlScript.placeholders("select :a, :b from t where c = :a")
        assertEquals(listOf("a", "b"), p.named); assertEquals(0, p.positional)
        assertEquals(2, SqlScript.placeholders("select ?, ?").positional)
    }

    @Test fun `unterminated constructs do not hang or throw`() {
        assertEquals(1, texts("select 'oops; select 2").size)
        assertEquals(1, texts("select 1 /* never closed ; select 2").size)
    }
}
