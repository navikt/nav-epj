package no.nav.helse.fhir.practitionerrole

import com.google.fhir.model.r4.FhirR4Json
import io.ktor.http.*
import io.ktor.server.plugins.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import no.nav.helse.fhir.security.clinicalOrgNumber
import no.nav.helse.fhir.security.requireFhirScope
import no.nav.helse.smart.security.Interaction

fun Route.practitionerRoleRoutes(
    practitionerRoleService: PractitionerRoleService,
    fhirR4Json: FhirR4Json,
    fhirContentType: ContentType,
) {
    route("/fhir") {
        get("/PractitionerRole") {
            val practitionerRef =
                call.parameters["practitioner"]
                    ?: throw BadRequestException("Mangler parameteren 'practitioner'")
            val principal = call.requireFhirScope("PractitionerRole", Interaction.SEARCH)

            val hpr = practitionerRef.substringAfterLast('/')
            val orgNumber = principal.clinicalOrgNumber()
            val bundle =
                practitionerRoleService.getPractitionerRolesByPractitioner(
                    hpr,
                    orgNumber.takeIf { hpr == principal.subject },
                )
            call.respondText(fhirR4Json.encodeToString(bundle), fhirContentType)
        }
    }
}
