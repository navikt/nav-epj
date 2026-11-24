package no.nav.helse.smart.api

import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.di.*
import io.ktor.server.routing.*
import no.nav.helse.core.Environment
import no.nav.helse.ehr.patient.PatientService as EhrPatientService
import no.nav.helse.ehr.sessionorg.SessionOrgResolver
import no.nav.helse.fhir.encounter.EncounterService
import no.nav.helse.fhir.patient.PatientService
import no.nav.helse.smart.security.ClientAssertionVerifier
import no.nav.helse.smart.security.SmartKeys
import no.nav.helse.smart.valkey.ValkeyService

fun Application.configureSmartRouting() {
    val env: Environment by dependencies
    val patientService: PatientService by dependencies
    val ehrPatientService: EhrPatientService by dependencies
    val encounterService: EncounterService by dependencies
    val valkeyService: ValkeyService by dependencies
    val sessionOrgResolver: SessionOrgResolver by dependencies
    val clientAssertionVerifier: ClientAssertionVerifier by dependencies
    val smartKeys: SmartKeys by dependencies

    val launchPreparer =
        LaunchPreparer(
            valkeyService,
            patientService,
            encounterService,
            sessionOrgResolver,
            ehrPatientService,
        )

    routing {
        authenticate("wonderwall-helseid") {
            fhirLaunchRoute(env, launchPreparer)
            appRoutes(env.smart.clients, env.smart.fhirServerUrl, launchPreparer)
            authorizeRoute(env, valkeyService, sessionOrgResolver)
        }

        tokenRoute(env, valkeyService, clientAssertionVerifier, smartKeys)
        jwksRoute(smartKeys)
        introspectRoute(env, clientAssertionVerifier, smartKeys)
        discoveryRoute(env)
    }
}
