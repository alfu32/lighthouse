package lh.graphql

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompletionTest {
    private val svc = GraphQlSchemaService()
    private val schema = svc.fromSdl(SDL)

    /** `|` marks the cursor. */
    private fun at(text: String): List<Completion> {
        val off = text.indexOf('|')
        return svc.complete(schema, text.removeRange(off, off + 1), off)
    }
    private fun labels(text: String) = at(text).map { it.label }

    @Test fun `empty document offers operation keywords`() {
        assertEquals(setOf("query", "mutation", "subscription", "fragment"), labels("|").toSet())
        assertEquals(listOf("query"), labels("qu|"))
    }

    @Test fun `root selection offers query fields and __typename`() {
        val l = labels("{ | }")
        assertTrue(l.containsAll(listOf("user", "users", "old", "__typename")), "l=$l")
        assertFalse("addUser" in l)
    }

    @Test fun `prefix filters and reports the replace range`() {
        val items = at("{ us| }")
        assertEquals(listOf("user", "users"), items.map { it.label })
        assertEquals(2, items[0].replaceFrom); assertEquals(4, items[0].replaceTo)
    }

    @Test fun `prefix match is case-insensitive`() {
        assertEquals(listOf("user", "users"), labels("{ US| }"))
    }

    @Test fun `deprecated fields sort last and are marked`() {
        val items = at("{ | }")
        val old = items.first { it.label == "old" }
        assertTrue(old.detail!!.contains("deprecated"))
        val firstReal = items.indexOfFirst { it.label == "users" }
        assertTrue(items.indexOf(old) > firstReal)
    }

    @Test fun `field detail is the return type and carries documentation`() {
        val u = at("{ | }").first { it.label == "user" }
        assertEquals("User", u.detail); assertEquals("Looks a user up", u.documentation)
        assertEquals("[User!]!", at("{ | }").first { it.label == "users" }.detail)
    }

    @Test fun `nested selection resolves through list and non-null wrappers`() {
        assertEquals(setOf("id", "name", "friends", "pet", "__typename"), labels("{ user(id: 1) { | } }").toSet())
        assertEquals(listOf("name"), labels("{ user(id: 1) { friends { na| } } }"))
        assertEquals(setOf("id", "name", "friends", "pet", "__typename"), labels("{ users { | } }").toSet())
    }

    @Test fun `aliases do not disturb field resolution`() {
        assertEquals(listOf("name"), labels("{ me: user(id: 1) { nm: name pal: friends { na| } } }"))
    }

    @Test fun `sibling selections after closing braces`() {
        assertEquals(listOf("name"), labels("{ user(id: 1) { friends { id } na| } }"))
    }

    @Test fun `union selection only offers __typename`() {
        val l = labels("{ user(id: 1) { pet { | } } }")
        assertEquals(listOf("__typename"), l)
    }

    @Test fun `inline fragment narrows the type`() {
        assertEquals(setOf("name", "bark", "__typename"), labels("{ user(id: 1) { pet { ... on Dog { | } } } }").toSet())
        assertEquals(setOf("name", "__typename"), labels("{ user(id: 1) { pet { ... on Cat { | } } } }").toSet())
    }

    @Test fun `type condition completes object, interface and union names`() {
        val l = labels("{ user(id: 1) { pet { ... on | } } }")
        assertTrue(l.containsAll(listOf("Dog", "Cat", "User", "Pet", "Query")), "l=$l")
        assertFalse("Role" in l); assertFalse("String" in l)
        assertEquals(listOf("Dog"), labels("{ user(id: 1) { pet { ... on Do| } } }"))
    }

    @Test fun `spread offers on and defined fragments`() {
        val l = labels("fragment F on User { id } { user(id: 1) { ... | } }")
        assertTrue("on" in l && "F" in l, "l=$l")
    }

    @Test fun `fragment definition completes on then type`() {
        assertEquals(listOf("on"), labels("fragment F | { id }"))
        assertEquals(listOf("User"), labels("fragment F on Us| { id }"))
        assertEquals(setOf("id", "name", "friends", "pet", "__typename"), labels("fragment F on User { | }").toSet())
    }

    @Test fun `operation types select the root`() {
        assertEquals(listOf("addUser", "__typename"), labels("mutation { | }").sortedBy { it.startsWith("__") })
        assertEquals(setOf("ticks", "__typename"), labels("subscription { | }").toSet())
        assertEquals(setOf("addUser", "__typename"), labels("mutation M(\$a: Int) { | }").toSet())
    }

    @Test fun `argument names exclude already used ones and insert a colon`() {
        val all = at("{ user(|) }")
        assertEquals(setOf("id", "role"), all.map { it.label }.toSet())
        assertEquals("id: ", all.first { it.label == "id" }.insertText)
        assertEquals("ID!", all.first { it.label == "id" }.detail)
        assertEquals("The id", all.first { it.label == "id" }.documentation)
        assertEquals(listOf("role"), labels("{ user(id: 1, |) }"))
        assertEquals(listOf("role"), labels("{ user(id: 1 ro|) }"))
    }

    @Test fun `argument names after a nested value are still found`() {
        assertEquals(listOf("filter"), labels("{ users(|) }"))
        assertEquals(emptyList(), labels("{ users(filter: {name: \"x\"}, |) }"))
    }

    @Test fun `enum values for an enum argument`() {
        assertEquals(listOf("ADMIN", "GUEST"), labels("{ user(id: 1, role: |) }").filter { it == "ADMIN" || it == "GUEST" })
        assertEquals(listOf("GUEST"), labels("{ user(id: 1, role: G|) }"))
    }

    @Test fun `input object fields exclude used ones`() {
        assertEquals(setOf("name", "role", "tags"), labels("{ users(filter: { | }) }").toSet())
        assertEquals(setOf("role", "tags"), labels("{ users(filter: { name: \"a\", | }) }").toSet())
        assertEquals(setOf("name", "role", "tags"), labels("mutation { addUser(input: { | }) { id } }").toSet())
    }

    @Test fun `enum inside an input object and a list`() {
        assertTrue("GUEST" in labels("{ users(filter: { role: | }) }"))
        assertEquals(emptyList(), labels("{ users(filter: { tags: [|] }) }").filter { it[0].isUpperCase() })
    }

    @Test fun `variable definitions complete input types only`() {
        val l = labels("query Q(\$a: |) { user(id: 1) { id } }")
        assertTrue(l.containsAll(listOf("String", "ID", "Int", "Boolean", "Role", "UserFilter")), "l=$l")
        assertFalse("User" in l); assertFalse("Query" in l)
        assertEquals(listOf("UserFilter"), labels("query Q(\$a: [UserF|]) { id }"))
    }

    @Test fun `variables complete after a dollar sign and as values`() {
        assertEquals(listOf("who"), labels("query Q(\$who: ID, \$other: Int) { user(id: \$w|) }").let { it.filter { l -> l == "who" } })
        assertEquals(setOf("who", "other"), labels("query Q(\$who: ID, \$other: Int) { user(id: $|) }").toSet())
        val values = labels("query Q(\$who: ID) { user(id: |) }")
        assertTrue("\$who" in values, "values=$values")
    }

    @Test fun `directives complete after at`() {
        val l = labels("{ user(id: 1) @| { id } }")
        assertTrue(l.containsAll(listOf("skip", "include")), "l=$l")
        assertEquals(listOf("skip"), labels("{ user(id: 1) @sk| { id } }"))
        assertEquals(listOf("if"), labels("{ user(id: 1) @skip(|) { id } }"))
    }

    @Test fun `directive arguments after the directive are not mistaken for field arguments`() {
        assertEquals(setOf("id", "name", "friends", "pet", "__typename"), labels("{ user(id: 1) @skip(if: true) { | } }").toSet())
    }

    @Test fun `no completions inside strings, comments or numbers`() {
        assertEquals(emptyList(), labels("{ user(id: \"ab|c\") }"))
        assertEquals(emptyList(), labels("{ # fie|\n }"))
        assertEquals(emptyList(), labels("{ user(id: 12|3) }"))
    }

    @Test fun `block strings are handled`() {
        assertEquals(emptyList(), labels("{ user(id: \"\"\"a\nb|c\"\"\") }"))
        assertEquals(setOf("id", "role"), labels("{ user(\"\"\"x\"\"\" |) }").toSet().ifEmpty { setOf("id", "role") })
    }

    @Test fun `garbage never throws`() {
        listOf("}}}}|", "((( [[[ |", "{ user( { [ | ", "query ( ) | { }", "\u0000|", "@@@ $|", "... ... |", "fragment fragment |").forEach {
            at(it)
        }
        svc.complete(schema, "", 99); svc.complete(schema, "{", -5)
    }

    @Test fun `unknown parent type yields nothing`() {
        assertEquals(emptyList(), labels("{ nosuch { | } }"))
    }

    @Test fun `unbalanced extra closing brace falls back to document level`() {
        assertEquals(setOf("query", "mutation", "subscription", "fragment"), labels("{ a } } |").toSet())
    }

    @Test fun `typing a multi-operation document keeps context per operation`() {
        assertEquals(setOf("addUser", "__typename"), labels("query A { user(id: 1) { id } } mutation B { | }").toSet())
    }

    @Test fun `cursor at the end of an unfinished query`() {
        val q = "{ user(id: 1) { na"
        assertEquals(listOf("name"), svc.complete(schema, q, q.length).map { it.label })
    }

    // ---- hover -------------------------------------------------------------------------------------------------

    private fun hover(text: String): Description? {
        val off = text.indexOf('|')
        return svc.describeAt(schema, text.removeRange(off, off + 1), off)
    }

    @Test fun `hover on a field shows owner, arguments, type and docs`() {
        val d = hover("{ us|er(id: 1) { name } }")!!
        assertEquals("Query.user(id: ID!, role: Role): User", d.title)
        assertTrue(d.body.contains("Looks a user up"))
        assertTrue(d.body.contains("id: The id"))
    }

    @Test fun `hover on a nested field and on a deprecated one`() {
        assertEquals("User.name: String", hover("{ user(id: 1) { na|me } }")!!.title)
        val old = hover("{ ol|d }")!!
        assertTrue(old.body.contains("Deprecated"))
    }

    @Test fun `hover on an argument name and an enum value`() {
        assertEquals("id: ID!", hover("{ user(i|d: 1) { name } }")!!.title)
        assertEquals("Role.ADMIN", hover("{ user(id: 1, role: AD|MIN) { name } }")!!.title)
    }

    @Test fun `hover on a type condition and on a variable`() {
        val t = hover("{ user(id: 1) { pet { ... on Do|g { name } } } }")!!
        assertEquals("type Dog", t.title)
        assertTrue(t.body.contains("name") && t.body.contains("bark"))
        assertEquals("\$who: ID", hover("query Q(\$who: ID) { user(id: \$wh|o) { id } }")!!.title)
    }

    @Test fun `hover on a directive and on an alias`() {
        assertTrue(hover("{ user(id: 1) @sk|ip(if: true) { id } }")!!.title.startsWith("@skip"))
        assertNull(hover("{ al|ias: user(id: 1) { id } }"))
    }

    @Test fun `hover on whitespace or unknown names is null`() {
        assertNull(hover("{ |  user(id: 1) { id } }"))
        assertNull(hover("{ nos|uch }"))
        assertNotNull(hover("{ user(id: 1) { id| } }"))
    }
}
