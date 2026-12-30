package ch.nokillswit

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.Reach
import ch.nokillswit.query.BoundQuery
import ch.nokillswit.query.QueryBinder
import ch.nokillswit.query.QueryCode
import ch.nokillswit.query.QueryDiagnostic
import ch.nokillswit.query.parseQuery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the binder finds wrong with a parsed query, and what it infers about the kinds of its nodes: pure, no database. */
class QueryBinderTest {

    private val keys = listOf("public", "internal", "gdpr-personal", "pci-dss-cardholder")
    private val owners = listOf("payments-squad", "retail")

    private fun diagnostics(text: String): List<QueryDiagnostic> {
        val binder = QueryBinder(keys, owners, teams = true, reach = Reach.EVERYTHING)
        val bound = binder.bind(parseQuery(text))
        assertEquals(bound == null, binder.diagnostics.isNotEmpty(), "bound exactly when nothing was found: $text")
        return binder.diagnostics
    }

    private fun bound(text: String): BoundQuery =
        QueryBinder(keys, owners, teams = true, reach = Reach.EVERYTHING).bind(parseQuery(text)) ?: error("`$text` should bind")

    private fun codes(text: String) = diagnostics(text).map { it.code }

    private fun single(text: String): QueryDiagnostic = diagnostics(text).single()

    private fun kinds(text: String): Map<String?, Set<AssetKind>> = bound(text).block.nodes.associate { it.name to it.kinds }

    private val table = setOf(AssetKind.TABLE)
    private val column = setOf(AssetKind.COLUMN)

    // --- A reach that hides databases ---------------------------------------------------------------------------------------------

    private val limited = Reach.of(seesAll = false, changesAll = true, listed = mapOf(1u to false))

    private fun diagnosticsOf(text: String, reach: Reach): List<QueryDiagnostic> {
        val binder = QueryBinder(keys, owners, teams = true, reach = reach)
        binder.bind(parseQuery(text))
        return binder.diagnostics
    }

    private val partsOfAName = listOf("CONTAINS 'out'", "STARTS WITH 'service c'", "ENDS WITH 'out'", "=~ 'service c.*'")

    @Test
    fun `a reach that hides databases is refused a part or a pattern of a user's name, wherever the query has it`() {
        for (operator in partsOfAName) {
            val condition = "t.toadieUsers $operator"
            for ((query, column) in listOf(
                "MATCH (t:Table) WHERE $condition RETURN t" to 23,
                "MATCH (t:Table) WHERE NOT $condition RETURN t" to 27,
                "MATCH (t:Table) WHERE t.name = 'a' OR $condition RETURN t" to 39,
                "MATCH (c:Column) WHERE EXISTS { (t:Table)-[:HAS]->(c) WHERE $condition } RETURN c" to 61,
                "MATCH (t:Table) WHERE NOT EXISTS { (t)-[:HAS]->(c:Column) WHERE c.primaryKey AND $condition } RETURN t" to 82,
                "MATCH (s:Table)-[:DERIVED_FROM*1..3]->(t:Table) WHERE $condition RETURN s" to 55,
            )) {
                val refused = diagnosticsOf(query, limited).single()
                assertEquals(QueryCode.UNSUPPORTED.name, refused.code, query)
                assertEquals(1 to column, refused.line to refused.column, query)
                assertEquals(column + condition.length, refused.endColumn, query)
                assertTrue("'service checkout' IN t.toadieUsers" in refused.message, refused.message)
                assertEquals(emptyList(), diagnosticsOf(query, Reach.EVERYTHING), query)
            }
        }
        // Against a property too, and then this is all that is said: a written-out text would be refused as well.
        val againstProperty = diagnosticsOf("MATCH (t:Table) WHERE t.toadieUsers CONTAINS t.name RETURN t", limited)
        assertEquals(listOf(QueryCode.UNSUPPORTED.name), againstProperty.map { it.code })
    }

    @Test
    fun `a whole name, whether there is a user and the other lists stay, and so does a key that sees every database`() {
        val wholeOrNone = listOf("'service checkout' IN t.toadieUsers", "t.toadieUsers IS NULL", "t.toadieUsers IS NOT NULL")
        val otherLists = listOf("toadieSameAs", "toadieUsedBy", "classifications")
            .flatMap { list -> partsOfAName.map { "t.$list $it" } }
        for (condition in wholeOrNone + otherLists) {
            assertEquals(emptyList(), diagnosticsOf("MATCH (t:Table) WHERE $condition RETURN t", limited), condition)
        }
        // It may change one database only, and it sees them all.
        val changesOne = Reach.of(seesAll = true, changesAll = false, listed = mapOf(1u to true))
        for (operator in partsOfAName) {
            assertEquals(emptyList(), diagnosticsOf("MATCH (t:Table) WHERE t.toadieUsers $operator RETURN t", changesOne), operator)
        }
        // No other way reaches the list: not in a node's braces and not as one side of a comparison.
        for (query in listOf(
            "MATCH (t:Table {toadieUsers: 'service checkout'}) RETURN t",
            "MATCH (t:Table) WHERE t.toadieUsers = t.name RETURN t",
            "MATCH (t:Table) WHERE t.toadieUsers < 'service d' RETURN t",
            "MATCH (t:Table) WHERE t.name CONTAINS t.toadieUsers RETURN t",
        )) {
            assertEquals(listOf(QueryCode.TYPE_MISMATCH.name), diagnosticsOf(query, limited).map { it.code }, query)
        }
    }

    // --- Labels and relationships -------------------------------------------------------------------------------------------------

    @Test
    fun `an unknown label is placed at its node and suggests the nearest`() {
        val text = "MATCH (a:Tabel) RETURN a"
        val found = single(text)
        assertEquals(QueryCode.UNKNOWN_LABEL.name, found.code)
        assertEquals(placeOf(text, "(a:Tabel)"), found.place())
        assertEquals("Unknown label `Tabel`. Did you mean `Table`?", found.message)
        assertEquals("Unknown label `Frobnicate`", single("MATCH (a:Frobnicate) RETURN a").message)
    }

    @Test
    fun `labels and relationship types are read without regard to case`() {
        bound("MATCH (a:table)-[:has]->(b:COLUMN) RETURN a")
        bound("MATCH (a:Column)-[:duplicates]-(b:Column) RETURN a")
        bound("MATCH (a:Column)-[:References|references]->(b:Column) RETURN a")
    }

    @Test
    fun `an unknown relationship is placed at its arrow and suggests the nearest`() {
        val text = "MATCH (a:Table)-[:REFERENCE]->(b:Table) RETURN a"
        val found = single(text)
        assertEquals(QueryCode.UNKNOWN_RELATIONSHIP.name, found.code)
        assertEquals(placeOf(text, "-[:REFERENCE]->"), found.place())
        assertEquals("Unknown relationship `REFERENCE`. Did you mean `REFERENCES`?", found.message)
        assertEquals(2, diagnostics("MATCH (a:Table)-[:NOPE|NEVER]->(b:Table) RETURN a").size)
    }

    @Test
    fun `an arrow without a type, or HAS beside other types, is unsupported`() {
        val text = "MATCH (a:Table)-->(b:Table) RETURN a"
        val untyped = single(text)
        assertEquals(QueryCode.UNSUPPORTED.name, untyped.code)
        assertEquals(placeOf(text, "-->"), untyped.place())
        assertEquals("Name the relationship: [:HAS], [:REFERENCES], [:DERIVED_FROM], [:DUPLICATES]", untyped.message)
        val mixed = single("MATCH (a:Table)-[:HAS|REFERENCES]->(b:Table) RETURN a")
        assertEquals(QueryCode.UNSUPPORTED.name, mixed.code)
        assertEquals("[:HAS] cannot be an alternative to the other relationships", mixed.message)
    }

    @Test
    fun `a relationship named twice is one relationship`() {
        assertEquals(listOf(AssetKind.TABLE), bound("MATCH (a:Table)-[:HAS|has]->(b:Column) RETURN a").block.nodes.first().kinds.toList())
        assertEquals(1, bound("MATCH (a:Column)-[:REFERENCES|references]->(b:Column) RETURN a").block.edges.single().links.size)
    }

    // --- Kinds ---------------------------------------------------------------------------------------------------------------------

    @Test
    fun `containment gives an unlabelled end the kind it must be`() {
        assertEquals(table, kinds("MATCH (a)-[:HAS]->(c:Column) RETURN a")["a"])
        assertEquals(column, kinds("MATCH (a:Table)-[:HAS]->(b) RETURN b")["b"])
        assertEquals(table, kinds("MATCH (c:Column)<-[:HAS]-(a) RETURN a")["a"])
        assertEquals(table, kinds("MATCH (a)<-[:HAS]-(s:Schema) RETURN a")["a"])
        assertEquals(setOf(AssetKind.DATABASE, AssetKind.TABLE), kinds("MATCH (a)-[:HAS]-(s:Schema) RETURN a")["a"])
        assertEquals(
            setOf(AssetKind.DATABASE, AssetKind.SCHEMA, AssetKind.TABLE),
            kinds("MATCH (a)-[:HAS*]->(c:Column) RETURN a")["a"],
        )
        val open = kinds("MATCH (a)-[:HAS]->(b) RETURN a")
        assertEquals(setOf(AssetKind.DATABASE, AssetKind.SCHEMA, AssetKind.TABLE), open["a"])
        assertEquals(setOf(AssetKind.SCHEMA, AssetKind.TABLE, AssetKind.COLUMN), open["b"])
    }

    @Test
    fun `kinds propagate along a chain until nothing narrows further`() {
        assertEquals(
            mapOf<String?, Set<AssetKind>>(
                "d" to setOf(AssetKind.DATABASE), "s" to setOf(AssetKind.SCHEMA), "t" to table, "c" to column,
            ),
            kinds("MATCH (d:Database)-[:HAS]->(s)-[:HAS]->(t)-[:HAS]->(c) RETURN c"),
        )
        val fromTheEnd = kinds("MATCH (a)-[:HAS]->(b)-[:HAS]->(c:Column) RETURN a")
        assertEquals(setOf(AssetKind.SCHEMA), fromTheEnd["a"])
        assertEquals(table, fromTheEnd["b"])
    }

    @Test
    fun `a link joins tables and columns, and a label alternative narrows to what fits`() {
        assertEquals(listOf("AMBIGUOUS_KIND"), codes("MATCH (a:Table)-[:REFERENCES]->(b:Table|Column) RETURN a"))
        assertEquals(column, kinds("MATCH (a:Column)-[:DERIVED_FROM*]->(b:Table|Column) RETURN a")["b"])
        assertEquals(table, kinds("MATCH (a:Table)-[:DERIVED_FROM*]->(b:Table|Column) RETURN a")["b"])
    }

    @Test
    fun `a node of a relationship that could be a table or a column has to say which`() {
        val text = "MATCH (a)-[:REFERENCES]->(b) RETURN a"
        val found = diagnostics(text)
        assertEquals(listOf(QueryCode.AMBIGUOUS_KIND.name, QueryCode.AMBIGUOUS_KIND.name), found.map { it.code })
        assertEquals(placeOf(text, "(a)"), found[0].place())
        assertEquals("Say whether `a` is a :Table or a :Column", found[0].message)
        assertEquals(placeOf(text, "(b)"), found[1].place())
        assertEquals("Say whether `b` is a :Table or a :Column", found[1].message)
        val half = diagnostics("MATCH (a:Table)-[:REFERENCES]->(b) RETURN a")
        assertEquals(1, half.size)
        assertEquals("Say whether `b` is a :Table or a :Column", half.single().message)
        assertEquals("Say whether this node is a :Table or a :Column", single("MATCH (x:Table)-[:DUPLICATES]-() RETURN x").message)
    }

    @Test
    fun `containment never needs the question, and a label alternative that is settled by the other end is fine`() {
        bound("MATCH (a)-[:HAS]->(b) RETURN a")
        bound("MATCH (a:Table)-[:REFERENCES]->(b:Table) WHERE b.name = 'x' RETURN a")
        assertEquals(
            listOf(QueryCode.AMBIGUOUS_KIND.name, QueryCode.AMBIGUOUS_KIND.name),
            codes("MATCH (a:Table|Column)-[:DERIVED_FROM*]->(b:Table|Column) RETURN a"),
        )
    }

    @Test
    fun `ends that cannot be what the relationship joins are a mismatch at its arrow`() {
        val text = "MATCH (d:Database)-[:HAS]->(c:Column) RETURN d"
        val found = single(text)
        assertEquals(QueryCode.KIND_MISMATCH.name, found.code)
        assertEquals(placeOf(text, "-[:HAS]->"), found.place())
        assertTrue(found.message.startsWith("Nothing fits: a database has schemas"))
        val link = single("MATCH (s:Schema)-[:REFERENCES]->(t:Table) RETURN s")
        assertEquals(QueryCode.KIND_MISMATCH.name, link.code)
        assertEquals("Nothing fits: REFERENCES connects tables and columns only", link.message)
        val chain = single("MATCH (a:Column)-[:REFERENCES*]->(b:Table) RETURN a")
        assertTrue(chain.message.endsWith("a chain only runs from table to table or from column to column"))
        val single = single("MATCH (s:Schema)-[:REFERENCES*1]->(t:Table) RETURN s")
        assertEquals(link.message, single.message, "one step is no chain")
        assertEquals(
            "Nothing fits: DERIVED_FROM and DUPLICATES connects tables and columns only",
            single("MATCH (s:Database)-[:DERIVED_FROM|DUPLICATES]-(t:Table) RETURN s").message,
        )
        for (text in listOf(
            "MATCH (c:Column)-[:HAS]->(t:Table) RETURN c",
            "MATCH (t:Table)-[:HAS]->(t2:Table) RETURN t",
            "MATCH (a:Column)-[:REFERENCES*]->(b:Table) RETURN a",
            "MATCH (c:Column)<-[:HAS*0..1]-(d:Database) RETURN c",
            "MATCH (s:Schema)-[:DUPLICATES]-(s2:Schema) RETURN s",
        )) {
            assertEquals(listOf(QueryCode.KIND_MISMATCH.name), codes(text), text)
        }
        bound("MATCH (t:Table)-[:HAS*0..1]->(t2:Table) RETURN t")
        bound("MATCH (d:Database)-[:HAS*]->(c:Column) RETURN d")
    }

    // --- Variables -----------------------------------------------------------------------------------------------------------------

    @Test
    fun `a variable that is not there is placed where it is used and suggests the nearest`() {
        val text = "MATCH (table1:Table) WHERE tabel1.name = 'x' RETURN table1"
        val found = single(text)
        assertEquals(QueryCode.UNKNOWN_VARIABLE.name, found.code)
        assertEquals(placeOf(text, "tabel1.name"), found.place())
        assertEquals("Unknown variable `tabel1`. Did you mean `table1`?", found.message)
        assertEquals("Unknown variable `zzzzzz`", single("MATCH (a:Table) WHERE zzzzzz.name = 'x' RETURN a").message)
    }

    @Test
    fun `RETURN names variables that exist and are nodes`() {
        val text = "MATCH (table1:Table) RETURN tabel1"
        val missing = single(text)
        assertEquals(QueryCode.UNKNOWN_VARIABLE.name, missing.code)
        assertEquals(placeOf(text, "RETURN tabel1"), missing.place())
        assertEquals("Unknown variable `tabel1`. Did you mean `table1`?", missing.message)
        val edge = single("MATCH (a:Table)-[r:HAS]->(b:Column) RETURN r")
        assertEquals(QueryCode.RELATIONSHIP_VARIABLE.name, edge.code)
        assertEquals("`r` is a relationship: RETURN gives assets", edge.message)
        assertEquals(listOf("b", "a"), bound("MATCH (a:Table)-[:HAS]->(b:Column) RETURN b, a, b").returned.map { it.name })
    }

    @Test
    fun `RETURN star returns the named nodes, and needs one`() {
        assertEquals(listOf("a", "b"), bound("MATCH (a:Table)-[:HAS]->(b:Column), (:Schema)-[:HAS]->(a) RETURN *").returned.map { it.name })
        val text = "MATCH (:Table)-[:HAS]->(:Column) RETURN *"
        val found = single(text)
        assertEquals(QueryCode.UNKNOWN_VARIABLE.name, found.code)
        assertEquals(placeOf(text, "RETURN *"), found.place())
    }

    @Test
    fun `a variable cannot be two things`() {
        val text = "MATCH (a:Table), (a:Column) RETURN a"
        val clash = single(text)
        assertEquals(QueryCode.DUPLICATE_VARIABLE.name, clash.code)
        assertEquals(placeOf(text, "(a:Column)"), clash.place())
        assertEquals("`a` is already :Table", clash.message)
        assertEquals("`a` is already :Table or :Column", single("MATCH (a:Table|Column), (a:Schema) RETURN a").message)
        val relationship = single("MATCH (x:Table)-[a:HAS]->(c:Column), (a:Table)-[:HAS]->(c) RETURN c")
        assertEquals(QueryCode.DUPLICATE_VARIABLE.name, relationship.code)
        assertEquals("`a` already names a relationship", relationship.message)
        val edges = single("MATCH (x:Table)-[r:HAS]->(c:Column)<-[r:HAS]-(y:Table) RETURN x")
        assertEquals(QueryCode.DUPLICATE_VARIABLE.name, edges.code)
        assertEquals("`r` is already in use", edges.message)
        assertEquals(listOf(QueryCode.DUPLICATE_VARIABLE.name), codes("MATCH (a:Table)-[a:HAS]->(c:Column) RETURN c"))
        assertEquals(listOf(QueryCode.DUPLICATE_VARIABLE.name), codes("MATCH (a:Table)-[c:HAS]->(c:Column) RETURN a"))
    }

    @Test
    fun `a variable used again narrows to the kinds both say`() {
        assertEquals(table, kinds("MATCH (a:Table|Column), (a:Table)-[:HAS]->(c:Column) RETURN a")["a"])
        assertEquals(1, bound("MATCH (a:Table), (a)-[:HAS]->(c:Column) RETURN a").block.nodes.count { it.name == "a" })
    }

    // --- Properties ----------------------------------------------------------------------------------------------------------------

    @Test
    fun `an unknown property is placed at its use and suggests the nearest`() {
        val text = "MATCH (c:Column) WHERE c.nam = 'x' RETURN c"
        val found = single(text)
        assertEquals(QueryCode.UNKNOWN_PROPERTY.name, found.code)
        assertEquals(placeOf(text, "c.nam"), found.place())
        assertEquals(":Column has no property `nam`. Did you mean `name`?", found.message)
        assertEquals(
            ":Database or :Schema or :Table or :Column has no property `zzz`",
            single("MATCH (a) WHERE a.zzz = 1 RETURN a").message,
        )
    }

    @Test
    fun `a property is known when any kind the node may be has it`() {
        bound("MATCH (x:Table|Column) WHERE x.tableType = 'VIEW' AND x.byteLength < 8 RETURN x")
        bound("MATCH (a) WHERE a.dataType = 'text' RETURN a")
        assertEquals(codes("MATCH (t:Table) WHERE t.dataType = 'text' RETURN t"), listOf(QueryCode.UNKNOWN_PROPERTY.name))
        assertEquals(
            ":Table has no property `dataType`",
            single("MATCH (a)-[:HAS]->(c:Column) WHERE a.dataType = 'x' RETURN a").message.substringBefore(" Did").trimEnd('.'),
        )
    }

    @Test
    fun `an inline property is checked like a condition`() {
        val text = "MATCH (t:Table {tableType: 'VIEWS'}) RETURN t"
        val value = single(text)
        assertEquals(QueryCode.UNKNOWN_VALUE.name, value.code)
        assertEquals(placeOf(text, "'VIEWS'"), value.place())
        assertEquals("`tableType` is never 'VIEWS'. Did you mean `VIEW`?", value.message)
        assertEquals(QueryCode.UNKNOWN_PROPERTY.name, single("MATCH (t:Table {nope: 1}) RETURN t").code)
        val type = single("MATCH (c:Column {name: 5}) RETURN c")
        assertEquals(QueryCode.TYPE_MISMATCH.name, type.code)
        assertEquals("Expected text, found a number", type.message)
        assertEquals("Nothing equals null: use IS NULL", single("MATCH (c:Column {name: null}) RETURN c").message)
        val list = single("MATCH (c:Column {classifications: 'x'}) RETURN c")
        assertEquals(QueryCode.TYPE_MISMATCH.name, list.code)
        assertEquals("`classifications` is a list: write 'key' IN c.classifications", list.message)
        bound("MATCH (c:Column {name: 'id', nullable: false, byteLength: 8}) RETURN c")
    }

    @Test
    fun `a relationship variable has a few properties of its own, and only on a single step`() {
        bound(
            "MATCH (a:Column)-[r:REFERENCES]->(b:Column) WHERE r.provenance = 'DATABASE' AND r.name IS NOT NULL AND r.note IS NULL RETURN a"
        )
        val text = "MATCH (a:Column)-[r:REFERENCES]->(b:Column) WHERE r.nope = 'x' RETURN a"
        val unknown = single(text)
        assertEquals(QueryCode.UNKNOWN_PROPERTY.name, unknown.code)
        assertEquals(placeOf(text, "r.nope"), unknown.place())
        assertEquals("A relationship has no property `nope`. Did you mean `note`?", unknown.message)
        assertEquals("A relationship has no property `provenence`. Did you mean `provenance`?",
            single("MATCH (a:Column)-[r:REFERENCES]->(b:Column) WHERE r.provenence = 'x' RETURN a").message)
        val contained = single("MATCH (a:Table)-[r:HAS]->(b:Column) WHERE r.name = 'x' RETURN a")
        assertEquals(QueryCode.RELATIONSHIP_VARIABLE.name, contained.code)
        assertEquals("[:HAS] has no properties", contained.message)
        val ranged = single("MATCH (a:Column)-[r:DERIVED_FROM*1..3]->(b:Column) WHERE r.note = 'x' RETURN a")
        assertEquals(QueryCode.RELATIONSHIP_VARIABLE.name, ranged.code)
        assertEquals("`r` spans several links: only a single step has properties", ranged.message)
        assertEquals(
            QueryCode.UNKNOWN_VALUE.name,
            single("MATCH (a:Column)-[r:DERIVED_FROM]->(b:Column) WHERE r.transformation = 'MAGIC' RETURN a").code,
        )
    }

    // --- Conditions ----------------------------------------------------------------------------------------------------------------

    @Test
    fun `values of different types are never compared`() {
        val text = "MATCH (c:Column) WHERE c.name = 5 RETURN c"
        val found = single(text)
        assertEquals(QueryCode.TYPE_MISMATCH.name, found.code)
        assertEquals(placeOf(text, "c.name = 5"), found.place())
        assertEquals("Expected text, found a number", found.message)
        for (condition in listOf("c.byteLength < 'x'", "c.nullable = 1", "c.name = c.byteLength", "5 = c.name", "c.name > true")) {
            assertEquals(listOf(QueryCode.TYPE_MISMATCH.name), codes("MATCH (c:Column) WHERE $condition RETURN c"), condition)
        }
        for (
            condition in listOf(
                "c.byteLength < 8",
                "c.nullable = true",
                "c.name = c.schema",
                "c.name >= 'a'",
                "c.byteLength = c.charLength",
            )
        ) {
            bound("MATCH (c:Column) WHERE $condition RETURN c")
        }
    }

    @Test
    fun `null, lists and flags cannot be compared in the ways that never hold`() {
        assertEquals(
            "A comparison with null is never true: use IS NULL or IS NOT NULL",
            single("MATCH (c:Column) WHERE c.name = null RETURN c").message,
        )
        assertEquals(
            "A list cannot be compared: write 'key' IN list, or list STARTS WITH 'key'",
            single("MATCH (c:Column) WHERE c.classifications = 'x' RETURN c").message,
        )
        assertEquals("< compares numbers or text", single("MATCH (c:Column) WHERE c.nullable < false RETURN c").message)
        assertEquals("Expected true or false, found text", single("MATCH (c:Column) WHERE c.name RETURN c").message)
        bound("MATCH (c:Column) WHERE c.nullable AND NOT c.generated RETURN c")
    }

    @Test
    fun `IS NULL asks about a property`() {
        val text = "MATCH (c:Column) WHERE 'x' IS NULL RETURN c"
        val found = single(text)
        assertEquals(QueryCode.TYPE_MISMATCH.name, found.code)
        assertEquals(placeOf(text, "'x' IS NULL"), found.place())
        assertEquals("IS NULL asks about a property", found.message)
        bound("MATCH (c:Column) WHERE c.classifications IS NULL OR c.description IS NOT NULL RETURN c")
    }

    @Test
    fun `IN wants a list on its right and one text or number on its left`() {
        for (condition in listOf("c.name IN 'x'", "c.name IN c.name", "c.nullable IN [true]", "c.classifications IN c.classifications",
            "null IN ['a']", "c.byteLength IN ['a']", "c.name IN ['a', 1]")) {
            assertEquals(listOf(QueryCode.TYPE_MISMATCH.name), codes("MATCH (c:Column) WHERE $condition RETURN c"), condition)
        }
        for (condition in listOf("c.name IN ['a', 'b']", "c.byteLength IN [1, 2.5]", "c.name IN []", "'gdpr-personal' IN c.classifications",
            "c.name IN c.allowedValues", "'internal' IN c.ownClassifications")) {
            bound("MATCH (c:Column) WHERE $condition RETURN c")
        }
        val text = "MATCH (c:Column) WHERE c.name IN 'x' RETURN c"
        assertEquals(placeOf(text, "'x'"), single(text).place())
        assertEquals("IN needs a list on its right: ['a', 'b'] or a list property", single(text).message)
    }

    @Test
    fun `classifications and references to Toadie are compared with a text written out, never with a property`() {
        val message = "Classifications and references to Toadie are compared with a key written out in quotes " +
            "('key', or 'blueprint identifier' for Toadie), not with a property"
        for (list in listOf("classifications", "ownClassifications", "toadieSameAs", "toadieUsedBy", "toadieUsers")) {
            // The list's own asset, another node's property and a link's: whatever is read once a row.
            for (other in listOf("c.name", "d.description", "r.note")) {
                val operators = listOf("CONTAINS", "STARTS WITH", "ENDS WITH")
                for (comparison in listOf("$other IN c.$list") + operators.map { "c.$list $it $other" }) {
                    val text = "MATCH (c:Column)-[r:REFERENCES]->(d:Column) WHERE $comparison RETURN c"
                    val found = single(text)
                    assertEquals(QueryCode.TYPE_MISMATCH.name, found.code, comparison)
                    assertEquals(message, found.message, comparison)
                    assertEquals(placeOf(text, other), found.place(), comparison)
                }
            }
            // A pattern was always written out, and says so in its own words.
            assertEquals(listOf(QueryCode.TYPE_MISMATCH.name), codes("MATCH (c:Column) WHERE c.$list =~ c.name RETURN c"), list)
            for (comparison in listOf("c.$list CONTAINS 'gdpr'", "c.$list STARTS WITH 'gdpr'", "c.$list =~ 'g.*'")) {
                bound("MATCH (c:Column) WHERE $comparison RETURN c")
            }
        }
        // The values of an enumeration stand in the asset's own row, so they take a property as before.
        bound("MATCH (c:Column) WHERE c.name IN c.allowedValues OR c.allowedValues CONTAINS c.name RETURN c")
    }

    @Test
    fun `text operators want text, a list on the left meaning any of its keys`() {
        bound("MATCH (c:Column) WHERE c.classifications STARTS WITH 'gdpr' AND c.name ENDS WITH '_id' AND c.name CONTAINS 'x' RETURN c")
        for (condition in listOf("c.byteLength CONTAINS 'x'", "c.name CONTAINS 5", "c.name CONTAINS c.classifications", "5 =~ 'x'")) {
            assertEquals(listOf(QueryCode.TYPE_MISMATCH.name), codes("MATCH (c:Column) WHERE $condition RETURN c"), condition)
        }
        val text = "MATCH (c:Column) WHERE c.name =~ c.description RETURN c"
        val pattern = single(text)
        assertEquals(QueryCode.TYPE_MISMATCH.name, pattern.code)
        assertEquals(placeOf(text, "c.description"), pattern.place())
        assertEquals("=~ needs its pattern written out, in quotes", pattern.message)
    }

    @Test
    fun `a value a closed property can never have is refused with the ones it can`() {
        val text = "MATCH (t:Table) WHERE t.tableType = 'VIEWS' RETURN t"
        val found = single(text)
        assertEquals(QueryCode.UNKNOWN_VALUE.name, found.code)
        assertEquals(placeOf(text, "'VIEWS'"), found.place())
        assertEquals("`tableType` is never 'VIEWS'. Did you mean `VIEW`?", found.message)
        val far = single("MATCH (t:Table) WHERE t.tableType = 'zzz' RETURN t").message
        assertTrue(far.startsWith("`tableType` is never 'zzz'. It is one of TABLE, PARTITIONED_TABLE, VIEW"), far)
        assertEquals(QueryCode.UNKNOWN_VALUE.name, single("MATCH (t:Table) WHERE 'x' = t.tableType RETURN t").code)
        assertEquals(QueryCode.UNKNOWN_VALUE.name, single("MATCH (t:Table) WHERE t.tableType IN ['VIEW', 'BAD'] RETURN t").code)
        assertEquals(
            "`origin` is never 'manual'. Did you mean `MANUAL_INPUT`?",
            single("MATCH (t:Table) WHERE t.origin = 'manual' RETURN t").message,
        )
        assertEquals(QueryCode.UNKNOWN_VALUE.name, single("MATCH (t:Table) WHERE t.engine = 'ORACLE9' RETURN t").code)
        bound("MATCH (t:Table) WHERE t.name = 'zzz' RETURN t")
    }

    @Test
    fun `a classification key that does not exist is a typo, not an empty answer`() {
        val text = "MATCH (c:Column) WHERE 'gdpr-persnal' IN c.classifications RETURN c"
        val found = single(text)
        assertEquals(QueryCode.UNKNOWN_VALUE.name, found.code)
        assertEquals(placeOf(text, "'gdpr-persnal'"), found.place())
        assertEquals("There is no classification 'gdpr-persnal'. Did you mean `gdpr-personal`?", found.message)
        assertEquals("There is no classification 'zzzzzz'", single("MATCH (c:Column) WHERE 'zzzzzz' IN c.classifications RETURN c").message)
        bound("MATCH (c:Column) WHERE 'gdpr-personal' IN c.classifications RETURN c")
        bound("MATCH (c:Column) WHERE c.classifications STARTS WITH 'nothing-like-it' RETURN c")
    }

    @Test
    fun `an owner key that does not exist is a typo like a classification key, wherever a value is compared`() {
        val text = "MATCH (t:Table) WHERE t.owner = 'payments-sqad' RETURN t"
        val found = single(text)
        assertEquals(QueryCode.UNKNOWN_VALUE.name, found.code)
        assertEquals(placeOf(text, "'payments-sqad'"), found.place())
        assertEquals("There is no owner 'payments-sqad'. Did you mean `payments-squad`?", found.message)
        assertEquals("There is no owner 'zzzzzz'", single("MATCH (t:Table) WHERE t.ownOwner <> 'zzzzzz' RETURN t").message)
        assertEquals("There is no owner 'zzzzzz'", single("MATCH (t:Table) WHERE t.owner IN ['retail', 'zzzzzz'] RETURN t").message)
        assertEquals("There is no owner 'zzzzzz'", single("MATCH (t:Table {owner: 'zzzzzz'}) RETURN t").message)
        for (fine in listOf(
            "t.owner = 'retail'", "t.owner IN ['retail', 'payments-squad']", "t.owner IS NULL", "t.owner IS NOT NULL",
            "t.owner STARTS WITH 'nothing-like-it'", "t.owner =~ '(?i).*zzz.*'", "t.ownOwner = 'retail'",
        )) {
            bound("MATCH (t:Table) WHERE $fine RETURN t")
        }
    }

    @Test
    fun `ownOwner is for what can have an owner, owner for everything`() {
        bound("MATCH (c:Column) WHERE c.owner IS NULL RETURN c")
        bound("MATCH (a:Database|Schema|Table) WHERE a.ownOwner IS NULL RETURN a")
        bound("MATCH (a:Table|Column) WHERE a.ownOwner IS NULL RETURN a")
        assertEquals(QueryCode.UNKNOWN_PROPERTY.name, single("MATCH (c:Column) WHERE c.ownOwner IS NULL RETURN c").code)
        bound("MATCH (a:Database|Schema|Table) WHERE a.toadieOwner IS NULL RETURN a")
        assertEquals(QueryCode.UNKNOWN_PROPERTY.name, single("MATCH (c:Column) WHERE c.toadieOwner IS NULL RETURN c").code)
    }

    // --- Patterns that hang together -----------------------------------------------------------------------------------------------

    @Test
    fun `patterns nothing connects would pair everything with everything`() {
        val text = "MATCH (a:Column), (b:Column) RETURN a"
        val found = single(text)
        assertEquals(QueryCode.DISCONNECTED_PATTERN.name, found.code)
        assertEquals(placeOf(text, "(b:Column)"), found.place())
        assertEquals("Nothing connects these patterns: share a variable, or compare two properties with =", found.message)
        for (text in listOf(
            "MATCH (x:Table), (:Column) RETURN x",
            "MATCH (a:Column), (b:Column) WHERE a.name <> b.name RETURN a",
            "MATCH (a:Column), (b:Column) WHERE a.name = b.name OR a.name = 'x' RETURN a",
            "MATCH (a:Column), (b:Column) WHERE a.name = 'x' AND b.name = 'x' RETURN a",
            "MATCH (a:Column) MATCH (b:Column) RETURN a",
            "MATCH (a:Column) MATCH (b:Column) WHERE NOT a.name = b.name RETURN a",
            "MATCH (a:Column), (b:Column), (c:Column) WHERE a.name = b.name RETURN a",
        )) {
            assertEquals(listOf(QueryCode.DISCONNECTED_PATTERN.name), codes(text), text)
        }
    }

    @Test
    fun `patterns are connected by a shared variable or an equality of two properties`() {
        bound("MATCH (a:Table)-[:HAS]->(c:Column), (b:Table)-[:HAS]->(c) RETURN a")
        bound("MATCH (a:Column), (b:Column) WHERE a.name = b.name RETURN a")
        bound("MATCH (a:Column), (b:Column) WHERE a.name = b.name AND a.nullable RETURN a")
        bound("MATCH (a:Column), (b:Column), (c:Column) WHERE a.name = b.name AND b.schema = c.schema RETURN a")
        bound("MATCH (a:Column), (b:Column), (c:Column) WHERE c.name = b.name AND b.name = a.name RETURN a")
        bound("MATCH (t:Table) MATCH (t)-[:HAS]->(c:Column) RETURN c")
        bound("MATCH (a:Column) MATCH (b:Column) WHERE a.name = b.name RETURN a")
    }

    @Test
    fun `an EXISTS block has to hang together with the pattern it tests`() {
        val text = "MATCH (t:Table) WHERE EXISTS { (c:Column) } RETURN t"
        val found = single(text)
        assertEquals(QueryCode.DISCONNECTED_PATTERN.name, found.code)
        assertEquals(placeOf(text, "(c:Column)"), found.place())
        bound("MATCH (t:Table) WHERE EXISTS { (t)-[:HAS]->(c:Column) } RETURN t")
        bound("MATCH (t:Table) WHERE EXISTS { (c:Column) WHERE c.name = t.name } RETURN t")
        bound("MATCH (t:Table) WHERE NOT EXISTS { (c:Column)-[:HAS*0]->(x:Column) WHERE x.name = t.name } RETURN t")
        assertEquals(
            listOf(QueryCode.DISCONNECTED_PATTERN.name),
            codes("MATCH (t:Table) WHERE EXISTS { (t)-[:HAS]->(c:Column), (d:Column) } RETURN t"),
        )
        bound("MATCH (t:Table) WHERE EXISTS { (t)-[:HAS]->(c:Column), (d:Column) WHERE d.name = c.name } RETURN t")
    }

    @Test
    fun `an EXISTS block sees the variables outside it, and nothing outside sees its own`() {
        bound("MATCH (t:Table) WHERE EXISTS { (t)-[:HAS]->(c:Column) WHERE c.name = t.name } RETURN t")
        val text = "MATCH (t:Table) WHERE EXISTS { (t)-[:HAS]->(c:Column) } AND c.name = 'x' RETURN t"
        val found = single(text)
        assertEquals(QueryCode.UNKNOWN_VARIABLE.name, found.code)
        assertEquals(placeOf(text, "c.name"), found.place())
        assertEquals(QueryCode.UNKNOWN_VARIABLE.name, single("MATCH (t:Table) WHERE EXISTS { (t)-[:HAS]->(c:Column) } RETURN c").code)
        val clash = single("MATCH (t:Table) WHERE EXISTS { (t:Column)-[:HAS]->(c) } RETURN t")
        assertEquals(QueryCode.DUPLICATE_VARIABLE.name, clash.code)
        bound("MATCH (t:Table) WHERE EXISTS { (t:Table|Column)-[:HAS]->(c) } RETURN t")
        assertEquals(
            setOf(AssetKind.SCHEMA, AssetKind.TABLE),
            kinds("MATCH (t:Table|Schema) WHERE EXISTS { (t)-[:HAS]->(c:Column) } RETURN t")["t"],
        )
    }

    @Test
    fun `an EXISTS nested in an EXISTS sees both outer scopes`() {
        bound(
            "MATCH (s:Schema) WHERE EXISTS { (s)-[:HAS]->(t:Table) WHERE EXISTS { " +
                "(t)-[:HAS]->(c:Column) WHERE c.schema = s.name } } RETURN s"
        )
        assertEquals(
            listOf(QueryCode.UNKNOWN_VARIABLE.name),
            codes(
                "MATCH (s:Schema) WHERE EXISTS { (s)-[:HAS]->(t:Table) WHERE EXISTS { (t)-[:HAS]->(c:Column) } AND c.name = 'x' } RETURN s"
            ),
        )
    }

    // --- Caps ----------------------------------------------------------------------------------------------------------------------

    private fun chain(nodes: Int) = "MATCH (x:Column)" + "-[:DUPLICATES]-(:Column)".repeat(nodes - 1) + " RETURN x"

    @Test
    fun `no more than 32 nodes, EXISTS blocks included`() {
        bound(chain(32))
        val found = single(chain(33))
        assertEquals(QueryCode.TOO_MANY_PATTERNS.name, found.code)
        assertNull(found.line)
        assertEquals("The query has more than 32 nodes", found.message)
        val inside = "MATCH (x:Column) WHERE EXISTS { (x)" + "-[:DUPLICATES]-(:Column)".repeat(32) + " } RETURN x"
        assertEquals(listOf(QueryCode.TOO_MANY_PATTERNS.name), codes(inside))
        val nested = "MATCH (x:Column) WHERE EXISTS { (x)-[:DUPLICATES]-(y:Column) WHERE EXISTS { (y)" +
            "-[:DUPLICATES]-(:Column)".repeat(30) + " } } RETURN x"
        assertEquals(listOf(QueryCode.TOO_MANY_PATTERNS.name), codes(nested))
    }

    @Test
    fun `no more than 32 variables, relationships included`() {
        fun variables(count: Int): String {
            val nodes = (count + 1) / 2
            val text = StringBuilder("MATCH (n0:Column)")
            (1 until nodes).forEach { text.append("-[r$it:DUPLICATES]-(n$it:Column)") }
            return "$text RETURN n0"
        }
        bound(variables(31))
        val found = single(variables(33))
        assertEquals(QueryCode.TOO_MANY_VARIABLES.name, found.code)
        assertNull(found.column)
        assertEquals("The query has more than 32 variables", found.message)
    }

    // --- Several findings ----------------------------------------------------------------------------------------------------------

    @Test
    fun `everything found is reported once, in source order`() {
        val text = "MATCH (a:Tabel)-[:HAS]->(b:Column)\nWHERE b.nam = 'x' AND zz.name = 'y' AND b.name = 7 AND b.nam = 'x'\nRETURN a, q"
        val found = diagnostics(text)
        assertEquals(
            listOf("UNKNOWN_LABEL", "UNKNOWN_PROPERTY", "UNKNOWN_VARIABLE", "TYPE_MISMATCH", "UNKNOWN_PROPERTY", "UNKNOWN_VARIABLE"),
            found.map { it.code },
        )
        assertEquals(found.sortedWith(compareBy({ it.line }, { it.column })), found)
        assertEquals(placeOf(text, "RETURN a, q"), found.last().place())
    }

    @Test
    fun `a query without a place for its finding sorts first`() {
        val text = chain(33).replace("RETURN x", "WHERE x.nope = 1 RETURN x")
        assertEquals(listOf("TOO_MANY_PATTERNS", "UNKNOWN_PROPERTY"), codes(text))
    }

    @Test
    fun `the parser's own refusals never reach the binder`() {
        assertNotNull(runCatching { parseQuery("MATCH (a) WHERE a.x = RETURN a") }.exceptionOrNull())
    }
}
