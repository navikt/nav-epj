package no.nav.helse.fhir

import com.google.fhir.model.r4.Resource
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import no.nav.helse.fhir.security.requireScope
import no.nav.helse.smart.security.Interaction
import no.nav.helse.smart.security.SmartPrincipal

fun Route.fhirResourceRoutes(
    handler: FhirResourceHandler,
    codec: FhirCodec,
    fhirContentType: ContentType,
) {
    route("/fhir/${handler.resourceType}") {
        get("/{id}") {
            call.respondFhir(
                handler.read(call.smartPrincipal(), call.uuidParameter("id")),
                codec,
                fhirContentType,
            )
        }
        get {
            call.respondFhir(
                handler.search(call.smartPrincipal(), call.parameters),
                codec,
                fhirContentType,
            )
        }
        put("/{id}") {
            val principal =
                call.smartPrincipal().also { it.requireAnyWriteScope(handler.resourceType) }
            val id = call.uuidParameter("id")
            call.respondFhir(
                handler.update(principal, id, call.receiveResource(codec)),
                codec,
                fhirContentType,
            )
        }
        delete("/{id}") {
            call.respondFhir(
                handler.delete(call.smartPrincipal(), call.uuidParameter("id")),
                codec,
                fhirContentType,
            )
        }
    }
    fhirCreateRoute(handler, codec, fhirContentType)
}

fun Route.fhirCreateRoute(
    handler: FhirResourceHandler,
    codec: FhirCodec,
    fhirContentType: ContentType,
) {
    post("/fhir/${handler.resourceType}") {
        val principal = call.smartPrincipal().requireScope(handler.resourceType, Interaction.CREATE)
        call.respondFhir(
            handler.create(principal, call.receiveResource(codec)),
            codec,
            fhirContentType,
        )
    }
}

private suspend fun ApplicationCall.respondFhir(
    result: FhirResult,
    codec: FhirCodec,
    fhirContentType: ContentType,
) {
    result.location?.let { response.header(HttpHeaders.Location, it) }
    val resource = result.resource ?: return respond(result.status)
    respondText(codec.encode(resource), fhirContentType, result.status)
}

private suspend fun ApplicationCall.receiveResource(codec: FhirCodec): Resource =
    codec.decode(receiveBoundedText())

private fun ApplicationCall.smartPrincipal(): SmartPrincipal = principal<SmartPrincipal>()!!
