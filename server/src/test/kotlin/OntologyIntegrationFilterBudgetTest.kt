package ch.nokillswit

import ch.nokillswit.blueprints.BlueprintRequest
import ch.nokillswit.blueprints.BlueprintSchema
import ch.nokillswit.blueprints.OwnershipDefinition
import ch.nokillswit.blueprints.RelationDefinition
import ch.nokillswit.blueprints.SYSTEM_TEAM_BLUEPRINT
import ch.nokillswit.entities.EntityFilter
import ch.nokillswit.entities.EntityGraphFilter
import ch.nokillswit.entities.EntityRequest
import ch.nokillswit.entities.OntologyReadBudget
import ch.nokillswit.entities.ontologyErrors
import ch.nokillswit.infra.concurrency.ReadLedger
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

class OntologyIntegrationFilterBudgetTest {
    private fun page() = PageRequest(1, 20, listOf(SortField("id", false)))

    @Test
    fun `an inherited team filter reserves nothing of its own, for REST and integration alike`() = testApplication {
        usePostgresTestcontainer()
        val owner = TestUsers.seed(uniqueEmail("gql-filter-budget"), "pw")
        val marker = "gql-filter-${UUID.randomUUID()}"
        val parentBlueprint = "$marker-parent"
        val childBlueprint = "$marker-child"
        val team = "$marker-team"
        val missingTeam = "$marker-missing-team"
        val parent = "$marker-parent-entity"
        val child = "$marker-child-entity"

        try {
            TestBlueprints.service.create(
                BlueprintRequest(
                    identifier = parentBlueprint,
                    title = "Parent",
                    schema = BlueprintSchema(),
                    ownership = OwnershipDefinition(type = "Direct"),
                ),
                owner,
            )
            TestBlueprints.service.create(
                BlueprintRequest(
                    identifier = childBlueprint,
                    title = "Child",
                    schema = BlueprintSchema(),
                    relations = mapOf(
                        "parent" to RelationDefinition(
                            title = "Parent",
                            target = parentBlueprint,
                            required = false,
                            many = false,
                        ),
                    ),
                    ownership = OwnershipDefinition(type = "Inherited", path = "parent"),
                ),
                owner,
            )
            TestEntities.service.create(EntityRequest(SYSTEM_TEAM_BLUEPRINT, team, "Team"), owner)
            TestEntities.service.create(
                EntityRequest(parentBlueprint, parent, "Parent", team = JsonPrimitive(team)),
                owner,
            )
            TestEntities.service.create(
                EntityRequest(
                    childBlueprint,
                    child,
                    "Child",
                    relations = buildJsonObject { put("parent", parent) },
                ),
                owner,
            )

            // Until 2.75.1 the filter read the Inherited rows' ownership targets into the reservation first; since 2.76.0 it is SQL, so a
            // page that shows the same row holds the same room with and without it, and a page it empties holds none.
            val noTeamListLedger = ReadLedger()
            val noTeamList = EntityFilter(childBlueprint, null)
            assertEquals(1L, TestEntities.tunedService(readLedger = noTeamListLedger).list(noTeamList, page()).total)
            for (budget in listOf(null, OntologyReadBudget())) {
                val listLedger = ReadLedger()
                val listService = TestEntities.tunedService(readLedger = listLedger)
                assertEquals(0L, listService.list(EntityFilter(childBlueprint, null, missingTeam), page(), budget).total)
                assertEquals(0L, listLedger.peak)
                assertEquals(1L, listService.list(EntityFilter(childBlueprint, null, team), page(), budget).total)
                assertEquals(noTeamListLedger.peak, listLedger.peak)
            }

            val noTeamErrorsLedger = ReadLedger()
            TestEntities.tunedService(readLedger = noTeamErrorsLedger)
                .ontologyErrors(EntityGraphFilter(listOf(childBlueprint), "$marker-matches-nothing"))
            for (budget in listOf(null, OntologyReadBudget())) {
                val errorsLedger = ReadLedger()
                val report = TestEntities.tunedService(readLedger = errorsLedger)
                    .ontologyErrors(EntityGraphFilter(listOf(childBlueprint), null, missingTeam), budget)
                assertEquals(0, report.checkedEntities)
                assertEquals(noTeamErrorsLedger.peak, errorsLedger.peak)
            }
        } finally {
            TestEntities.remove(child, parent, team)
            TestBlueprints.remove(childBlueprint, parentBlueprint)
        }
    }
}
