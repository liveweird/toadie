package ch.nokillswit

import ch.nokillswit.entityquery.SubjectReads
import ch.nokillswit.entityquery.parseEntityQuery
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
}
