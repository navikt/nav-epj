package no.nav.helse.fhir.observation

import com.google.fhir.model.r4.Observation
import com.google.fhir.model.r4.OperationOutcome
import com.google.fhir.model.r4.Resource
import io.ktor.http.*
import no.nav.helse.fhir.FhirResourceHandler
import no.nav.helse.fhir.FhirResult
import no.nav.helse.fhir.invalidResource
import no.nav.helse.fhir.security.requireClinicalOrgNumber
import no.nav.helse.fhir.security.requirePatientMatch
import no.nav.helse.fhir.security.requireScope
import no.nav.helse.fhir.translatingWriteFailures
import no.nav.helse.smart.security.Interaction
import no.nav.helse.smart.security.SmartPrincipal

private const val OBSERVATION = "Observation"

class ObservationHandler(
    private val service: ObservationService,
    private val fhirServerUrl: String,
) : FhirResourceHandler {
    override val resourceType = OBSERVATION

    override suspend fun create(principal: SmartPrincipal, resource: Resource): FhirResult {
        principal.requireScope(resourceType, Interaction.CREATE)
        val observation =
            resource as? Observation
                ?: invalidResource(
                    OperationOutcome.IssueType.Invalid,
                    "Forespørselen er ikke en Observation",
                )
        val request = observation.toCreateMeasurementRequest()
        principal.requirePatientMatch(
            resourceType,
            Interaction.CREATE,
            request.patientId.value.toString(),
        )
        val created =
            principal.translatingWriteFailures(resourceType) {
                service.createObservation(request, principal.requireClinicalOrgNumber())
            }
        return FhirResult(
            HttpStatusCode.Created,
            created,
            "$fhirServerUrl/$resourceType/${created.id}",
        )
    }
}
