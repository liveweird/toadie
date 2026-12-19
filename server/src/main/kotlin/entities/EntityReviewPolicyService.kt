package ch.nokillswit.entities

import io.ktor.util.AttributeKey
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

val EntityReviewPolicyServiceKey = AttributeKey<EntityReviewPolicyService>("EntityReviewPolicyService")

/**
 * The global review thresholds (2.72.0, V65): after `shouldReviewAfterDays` an entity is due for review, after `mustReviewAfterDays`
 * it is overdue. One row, seeded 90/180 by the migration and UPDATEd in place by an ADMIN (`.claude/docs/persistence.md` "V65: entity
 * review"; a settings row of the V39 `ontology_revision` class, not a business entity, so nothing soft-deletes). Changing it touches
 * no entity and no ontology revision: status is computed per request from the cutoffs this row gives.
 */
class EntityReviewPolicyService(private val database: R2dbcDatabase, private val clock: () -> Long = System::currentTimeMillis) {

    object Policy : Table("entity_review_policy") {
        val id = short("id")
        val shouldReviewAfterDays = integer("should_review_after_days")
        val mustReviewAfterDays = integer("must_review_after_days")
        val updatedAt = long("updated_at")
        val updatedBy = integer("updated_by").nullable()
        override val primaryKey = PrimaryKey(id)
    }

    private val onlyRow = Policy.id eq 1.toShort()

    /** The thresholds in force. */
    suspend fun get(): EntityReviewPolicyResponse = suspendTransaction(database) { read() }

    private suspend fun read(forUpdate: Boolean = false): EntityReviewPolicyResponse {
        val query = Policy.selectAll().where { onlyRow }
        val row = (if (forUpdate) query.forUpdate() else query).toList().singleOrNull()
            ?: error("the entity review policy row is missing (V65 seeds it)")
        return EntityReviewPolicyResponse(row[Policy.shouldReviewAfterDays], row[Policy.mustReviewAfterDays], row[Policy.updatedAt])
    }

    /**
     * Replaces both thresholds (validated here whoever calls) and returns what they were, for the audit. The old values are read in
     * the same transaction as the write, so two overlapping saves each report the state they actually replaced.
     */
    suspend fun update(request: EntityReviewPolicyRequest, byUserId: UInt): EntityReviewPolicyResponse {
        validateEntityReviewPolicy(request)
        return suspendTransaction(database) {
            val before = read(forUpdate = true)
            Policy.update({ onlyRow }) {
                it[shouldReviewAfterDays] = request.shouldReviewAfterDays
                it[mustReviewAfterDays] = request.mustReviewAfterDays
                it[updatedAt] = clock()
                it[updatedBy] = byUserId.toInt()
            }
            before
        }
    }
}
