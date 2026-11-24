package no.nav.helse.smart.api

import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import no.nav.helse.core.Environment
import no.nav.helse.helseId.loggedInUser

fun Route.fhirLaunchRoute(env: Environment, launchPreparer: LaunchPreparer) {
    route("/fhir") {
        get("/launch") {
            val appUrl =
                call.request.queryParameters["url"]
                    ?: return@get rejectDirect(HttpStatusCode.BadRequest, "missing app url")
            env.smart.clients.find { appUrl in it.launchUris }
                ?: return@get rejectDirect(
                    HttpStatusCode.BadRequest,
                    "The given launch url $appUrl is not registered for any known clients",
                )

            val launchId =
                when (val preparation = launchPreparer.prepare(loggedInUser().hpr)) {
                    is LaunchPreparation.Ready -> preparation.launchId
                    LaunchPreparation.NoActivePatient ->
                        return@get call.respond(
                            HttpStatusCode.Conflict,
                            "No active patient context for clinician",
                        )
                    LaunchPreparation.UnknownPatient ->
                        return@get call.respond(HttpStatusCode.BadRequest, "Unknown patient")
                    LaunchPreparation.NoActiveEncounter ->
                        return@get call.respond(
                            HttpStatusCode.BadRequest,
                            "Found no active encounter for patient",
                        )
                    LaunchPreparation.PatientMismatch,
                    LaunchPreparation.MissingResourceId ->
                        return@get call.respond(HttpStatusCode.InternalServerError)
                }

            call.respondRedirect(buildLaunchUrl(appUrl, env.smart.fhirServerUrl, launchId))
        }
    }
}
