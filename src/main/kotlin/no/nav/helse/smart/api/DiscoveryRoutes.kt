package no.nav.helse.smart.api

import com.nimbusds.jose.jwk.JWKSet
import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import no.nav.helse.core.Environment
import no.nav.helse.smart.SmartDiscoveryDocument
import no.nav.helse.smart.security.SUPPORTED_CLIENT_ASSERTION_ALGORITHMS
import no.nav.helse.smart.security.SmartKeys

fun Route.jwksRoute(smartKeys: SmartKeys) {
    route("/oidc") {
        get("/jwks") {
            call.respondText(
                JWKSet(smartKeys.jwk.toPublicJWK()).toString(true),
                ContentType.Application.Json,
            )
        }
    }
}

fun Route.discoveryRoute(env: Environment) {
    val issuerUrl = env.smart.issuerBaseUrl
    route("/fhir") {
        get("/.well-known/smart-configuration") {
            call.respond(
                HttpStatusCode.OK,
                SmartDiscoveryDocument(
                    issuer = issuerUrl,
                    jwksUri = "$issuerUrl/jwks",
                    authorizationEndpoint = "$issuerUrl/authorize",
                    tokenEndpoint = "$issuerUrl/token",
                    introspectionEndpoint = "$issuerUrl/introspect",
                    grantTypesSupported =
                        listOf("authorization_code", "client_credentials", "refresh_token"),
                    scopesSupported =
                        listOf(
                            "openid",
                            "fhirUser",
                            "launch",
                            "patient/*.cruds",
                            "user/*.cruds",
                            "system/Patient.rs",
                            "system/Encounter.rs",
                            "system/Condition.s",
                            "system/Observation.crs",
                            "system/Practitioner.r",
                            "system/PractitionerRole.s",
                            "system/Organization.r",
                            "system/DocumentReference.crs",
                            "offline_access",
                        ),
                    responseTypesSupported = listOf("code"),
                    codeChallengeMethodsSupported = listOf("S256"),
                    capabilities =
                        listOf(
                            "launch-ehr",
                            "permission-patient",
                            "permission-user",
                            "permission-offline",
                            "permission-system",
                            "permission-v1",
                            "permission-v2",
                            "client-public",
                            "client-confidential-symmetric",
                            "client-confidential-asymmetric",
                            "context-ehr-patient",
                            "context-ehr-encounter",
                            "context-banner",
                            "sso-openid-connect",
                        ),
                    // client_secret_post is not implemented.
                    tokenEndpointAuthMethodsSupported =
                        listOf("none", "client_secret_basic", "private_key_jwt"),
                    tokenEndpointAuthSigningAlgValuesSupported =
                        SUPPORTED_CLIENT_ASSERTION_ALGORITHMS.map { it.name },
                ),
            )
        }
    }
}
