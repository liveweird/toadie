package ch.nokillswit

import ch.nokillswit.entityquery.PropertyReads
import ch.nokillswit.entityquery.SubjectReads
import ch.nokillswit.entityquery.parseEntityQuery
import ch.nokillswit.entityquery.propertyKeys
import ch.nokillswit.entityquery.propertyReads
import ch.nokillswit.entityquery.resolve
import ch.nokillswit.entityquery.subjectReads
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** `Query.subjectReads()`: what an "undetermined entities" count is measured against (`.claude/docs/conformance.md`). Pure. */
class QueryReadsTest {
    private fun reads(text: String): SubjectReads? = parseEntityQuery(text).subjectReads()

    @Test
    fun `reads are the subject's WHERE properties and inline keys`() {
        assertEquals(
            SubjectReads(listOf("service"), setOf("languages", "frameworks")),
            reads("MATCH (s:service) WHERE 'java' IN s.languages AND 'quarkus' IN s.frameworks RETURN s"),
        )
        assertEquals(SubjectReads(listOf("service"), setOf("tier")), reads("MATCH (s:service {tier: 'gold'}) RETURN s"))
    }

    @Test
    fun `every comparison form counts, under NOT, OR and parentheses`() {
        val text = "MATCH (s:service) WHERE NOT (s.a = 'x' OR s.b > 1) AND s.c CONTAINS 'y' AND s.d IS NULL AND s.e RETURN s"
        assertEquals(setOf("a", "b", "c", "d", "e"), reads(text)?.keys)
    }

    @Test
    fun `an operand on either side of a comparison counts`() {
        assertEquals(setOf("a", "b"), reads("MATCH (s:service) WHERE s.a = s.b RETURN s")?.keys)
    }

    @Test
    fun `meta properties are not reads`() {
        val text = "MATCH (s:service) WHERE s.\$team = 'x' AND s.\$identifier STARTS WITH 'p' AND s.a = 1 RETURN s"
        assertEquals(setOf("a"), reads(text)?.keys)
        assertEquals(emptySet(), reads("MATCH (s:service {\$identifier: 'x'}) RETURN s")?.keys)
    }

    @Test
    fun `other variables are not the subject's reads`() {
        val text = "MATCH (s:service)-[:owns]->(t:team) WHERE t.name = 'x' AND s.a = 1 RETURN s"
        assertEquals(setOf("a"), reads(text)?.keys)
    }

    @Test
    fun `the inner WHERE of an EXISTS block counts, and an OPTIONAL MATCH does not`() {
        assertEquals(
            setOf("a", "b"),
            reads("MATCH (s:service) WHERE s.a = 1 AND EXISTS { (s)-[:owns]->(t:team) WHERE s.b = 2 } RETURN s")?.keys,
        )
        assertEquals(
            setOf("a"),
            reads("MATCH (s:service) WHERE s.a = 1 OPTIONAL MATCH (s)-[:owns]->(t:team) WHERE s.b = 2 RETURN s")?.keys,
        )
    }

    @Test
    fun `the labels come from the subject's first labelled mention`() {
        assertEquals(listOf("service", "library"), reads("MATCH (s:service|library) WHERE s.a = 1 RETURN s")?.labels)
        assertEquals(listOf("service"), reads("MATCH (s)-[:owns]->(t:team), (s:service) WHERE s.a = 1 RETURN s")?.labels)
    }

    @Test
    fun `no variable or no label means no subject`() {
        assertNull(reads("MATCH (:service) RETURN *"))
        assertNull(reads("MATCH (s) RETURN s"))
        assertNull(reads("MATCH (s)-[:owns]->(t:team) WHERE s.a = 1 RETURN t"))
    }

    @Test
    fun `a query without a WHERE reads nothing but still has a subject`() {
        assertEquals(SubjectReads(listOf("service"), emptySet()), reads("MATCH (s:service) RETURN s"))
    }

    private fun propertyReads(text: String): PropertyReads = parseEntityQuery(text).propertyReads()

    private fun blueprints(vararg labels: String) = PropertyReads.Blueprints(labels.toSet())

    @Test
    fun `a traversal that reads no property decodes none`() {
        assertEquals(PropertyReads.None, propertyReads("MATCH (s:service)-[:owns]->(t:team) RETURN s, t"))
        assertEquals(PropertyReads.None, propertyReads("MATCH (s:service {\$identifier: 'x'}) OPTIONAL MATCH (s)-[*1..2]-(m) RETURN s, m"))
    }

    @Test
    fun `the metas that need no document are not property reads`() {
        val text = "MATCH (s:service) WHERE s.\$team = 'x' AND s.\$title CONTAINS 'p' AND s.\$tier = 1 " +
            "AND 'r' IN s.\$rules AND 'r' IN s.\$violations RETURN s"
        assertEquals(PropertyReads.None, propertyReads(text))
    }

    @Test
    fun `a labelled property read names that blueprint`() {
        assertEquals(blueprints("service"), propertyReads("MATCH (s:service) WHERE s.tier = 'gold' RETURN s"))
        assertEquals(blueprints("service"), propertyReads("MATCH (s:service {tier: 'gold'}) RETURN s"))
        assertEquals(blueprints("service", "api"), propertyReads("MATCH (s:service|api) WHERE s.tier = 'gold' RETURN s"))
        assertEquals(
            blueprints("service", "team"),
            propertyReads("MATCH (s:service)-[:owns]->(t:team) WHERE s.a = 1 AND t.b = 2 RETURN s"),
        )
    }

    @Test
    fun `every comparison form on either side counts`() {
        val text = "MATCH (s:service)-->(t:team) WHERE NOT (s.a = 1 OR 1 < t.b) AND 'x' IN t.c AND s.d IS NULL AND t.e RETURN s"
        assertEquals(blueprints("service", "team"), propertyReads(text))
        assertEquals(blueprints("team"), propertyReads("MATCH (s:service)-->(t:team) WHERE 1 = t.b RETURN s"))
    }

    @Test
    fun `a variable with no labelled mention reads every blueprint`() {
        assertEquals(PropertyReads.All, propertyReads("MATCH (s) WHERE s.tier = 'gold' RETURN s"))
        assertEquals(PropertyReads.All, propertyReads("MATCH (s)-->(t:team) WHERE s.tier = 'gold' RETURN s"))
        assertEquals(PropertyReads.All, propertyReads("MATCH ({tier: 'gold'}) RETURN *"))
        // One unlabelled read is enough, whatever else the query names.
        assertEquals(PropertyReads.All, propertyReads("MATCH (s:service)-->(t) WHERE s.a = 1 AND t.b = 2 RETURN s"))
    }

    @Test
    fun `a variable's labels are its introducing clause's, and later clauses narrow nothing the earlier WHERE saw`() {
        // The first WHERE runs while `s` is still any blueprint; the later `(s:service)` mention cannot undo that.
        assertEquals(
            PropertyReads.All,
            propertyReads("MATCH (s)-->(t:team) WHERE s.notes IS NOT NULL MATCH (s:service) RETURN s"),
        )
        assertEquals(PropertyReads.All, propertyReads("MATCH (s)-->(t:team) MATCH (s:service) WHERE s.a = 1 RETURN s"))
        assertEquals(
            PropertyReads.All,
            propertyReads("MATCH (a) WHERE a.notes IS NOT NULL OPTIONAL MATCH (a:service)-->(b) RETURN a"),
        )
        assertEquals(
            PropertyReads.All,
            propertyReads("MATCH (a) WHERE EXISTS { (a:service)-->(b:team) WHERE a.notes = 'x' } RETURN a"),
        )
        // A labelled introduction stays narrowed, whatever a later clause names.
        assertEquals(
            blueprints("service"),
            propertyReads("MATCH (s:service)-->(t) WHERE s.notes IS NOT NULL MATCH (s)-->(u:team) RETURN s"),
        )
        assertEquals(
            blueprints("service"),
            propertyReads("MATCH (s)-->(t:team), (s:service) WHERE s.notes IS NOT NULL RETURN s"),
        )
        // An unlabelled inline map reads the rows its variable was introduced with, or everything when it introduces it.
        assertEquals(blueprints("service"), propertyReads("MATCH (s:service) MATCH (s {tier: 'x'})-->(t) RETURN s"))
        assertEquals(PropertyReads.All, propertyReads("MATCH (s {tier: 'x'})-->(t), (s:service) RETURN s"))
    }

    @Test
    fun `OPTIONAL MATCH and EXISTS labels name the rows they themselves introduce`() {
        assertEquals(
            blueprints("team"),
            propertyReads("MATCH (s:service) OPTIONAL MATCH (s)-->(t:team) WHERE t.name = 'x' RETURN s, t"),
        )
        assertEquals(
            blueprints("team"),
            propertyReads("MATCH (s:service) WHERE EXISTS { (s)-->(t:team) WHERE t.name = 'x' } RETURN s"),
        )
        assertEquals(
            blueprints("team"),
            propertyReads("MATCH (s:service) WHERE EXISTS { (s)-->(t:team {name: 'x'}) } RETURN s"),
        )
    }

    @Test
    fun `fillTier reads the document`() {
        assertEquals(blueprints("service"), propertyReads("MATCH (s:service) WHERE s.\$fillTier >= 2 RETURN s"))
        assertEquals(PropertyReads.All, propertyReads("MATCH (s) WHERE s.\$fillTier >= 2 RETURN s"))
        assertEquals(blueprints("service"), propertyReads("MATCH (s:service {\$fillTier: 1}) RETURN s"))
    }

    @Test
    fun `propertyKeys names every property of any variable, wherever it is read, and no meta`() {
        fun keys(text: String) = parseEntityQuery(text).propertyKeys()
        assertEquals(emptySet(), keys("MATCH (s:service {\$identifier: 'x'}) WHERE s.\$title = 'y' AND s.\$fillTier > 1 RETURN s"))
        assertEquals(
            setOf("a", "b", "c", "d", "e", "f", "g", "h", "i", "j"),
            keys(
                "MATCH (s:service {a: 1})-[r]->(t) WHERE NOT (s.b = t.c OR 'x' IN t.d) AND s.e CONTAINS 'y' AND s.f IS NULL " +
                    "AND r.\$tier = 1 AND EXISTS { (s)-->(u {g: 1}) WHERE u.h } OPTIONAL MATCH (s)-->(v {i: 1}) WHERE v.j = 1 RETURN s",
            ),
        )
    }

    @Test
    fun `resolve maps labels onto blueprint identifiers case-insensitively, or onto all of them`() {
        val identifiers = setOf("service", "team", "api")
        assertEquals(emptySet(), PropertyReads.None.resolve(identifiers))
        assertEquals(identifiers, PropertyReads.All.resolve(identifiers))
        assertEquals(setOf("service", "api"), blueprints("Service", "api").resolve(identifiers))
        assertEquals(identifiers, blueprints("service", "nowhere").resolve(identifiers))
    }
}
