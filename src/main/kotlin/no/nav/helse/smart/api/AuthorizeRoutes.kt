package no.nav.helse.smart.api

import com.nimbusds.oauth2.sdk.OAuth2Error
import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import java.util.*
import no.nav.helse.core.Environment
import no.nav.helse.core.utils.logger
import no.nav.helse.ehr.sessionorg.SessionOrgResolution
import no.nav.helse.ehr.sessionorg.SessionOrgResolver
import no.nav.helse.helseId.loggedInUser
import no.nav.helse.smart.security.grantScopes
import no.nav.helse.smart.security.parseScopes
import no.nav.helse.smart.security.serialize
import no.nav.helse.smart.security.withDetail
import no.nav.helse.smart.valkey.AuthCodeContext
import no.nav.helse.smart.valkey.ValkeyService

private val logger = logger()

fun Route.authorizeRoute(
    env: Environment,
    valkeyService: ValkeyService,
    sessionOrgResolver: SessionOrgResolver,
) {
    val clients = env.smart.clients
    route("/oidc") {
        get("/authorize") {
            val query = call.request.queryParameters
            logger.debug(
                "/oidc/authorize request client_id={} response_type={}",
                query["client_id"],
                query["response_type"],
            )

            val redirectUri =
                query["redirect_uri"]
                    ?: return@get rejectDirect(HttpStatusCode.BadRequest, "missing redirect_uri")

            val clientId =
                query["client_id"]
                    ?: return@get rejectDirect(HttpStatusCode.BadRequest, "missing client_id")

            val acceptedClient =
                clients.find { it.clientId == clientId }
                    ?: return@get rejectDirect(
                        HttpStatusCode.BadRequest,
                        "Unexpected client with id $clientId is not permitted",
                    )
            if (redirectUri !in acceptedClient.redirectUris) {
                return@get rejectDirect(
                    HttpStatusCode.BadRequest,
                    "The given redirect uri $redirectUri is not permitted for $clientId",
                )
            }

            val state =
                query["state"]
                    ?: return@get rejectDirect(HttpStatusCode.BadRequest, "missing state")

            val scope =
                query["scope"] ?: return@get rejectMissingViaRedirect(redirectUri, state, "scope")

            val launchId =
                query["launch"] ?: return@get rejectMissingViaRedirect(redirectUri, state, "launch")

            // verdier som trengs for OAuth/SMART-flow
            val responseType =
                query["response_type"]
                    ?: return@get rejectMissingViaRedirect(redirectUri, state, "response_type")
            val aud = query["aud"] ?: return@get rejectMissingViaRedirect(redirectUri, state, "aud")
            val codeChallenge =
                query["code_challenge"]
                    ?: return@get rejectMissingViaRedirect(redirectUri, state, "code_challenge")
            val codeChallengeMethod =
                query["code_challenge_method"]
                    ?: return@get rejectMissingViaRedirect(
                        redirectUri,
                        state,
                        "code_challenge_method",
                    )

            if (responseType != "code") {
                return@get rejectViaRedirect(
                    redirectUri = redirectUri,
                    state = state,
                    error =
                        OAuth2Error.UNSUPPORTED_RESPONSE_TYPE.withDetail(
                            "Unexpected response type $responseType. Must be fixed value 'code'"
                        ),
                )
            }

            if (aud != env.smart.fhirServerUrl) {
                return@get rejectViaRedirect(
                    redirectUri = redirectUri,
                    state = state,
                    error =
                        OAuth2Error.INVALID_REQUEST.withDetail("Unexpected $aud is not permitted"),
                )
            }

            if (codeChallengeMethod != "S256") {
                return@get rejectViaRedirect(
                    redirectUri = redirectUri,
                    state = state,
                    error =
                        OAuth2Error.INVALID_REQUEST.withDetail(
                            "Unexpected code $codeChallengeMethod"
                        ),
                )
            }
            val user = loggedInUser()

            val launchContext =
                valkeyService.getAndDeleteLaunchContext(launchId)
                    ?: return@get rejectViaRedirect(
                        redirectUri = redirectUri,
                        state = state,
                        error =
                            OAuth2Error.INVALID_REQUEST.withDetail(
                                "Opaque launch token was missing, wrong or already used."
                            ),
                    )

            if (launchContext.hpr != user.hpr) {
                return@get rejectViaRedirect(
                    redirectUri = redirectUri,
                    state = state,
                    error =
                        OAuth2Error.INVALID_REQUEST.withDetail(
                            "Launch token was not issued to the authenticated clinician."
                        ),
                )
            }

            val sessionOrg =
                (sessionOrgResolver.resolve(user.hpr) as? SessionOrgResolution.Resolved)
                    ?.org
                    ?.orgNumber
            if (launchContext.orgNumber != sessionOrg) {
                return@get rejectViaRedirect(
                    redirectUri = redirectUri,
                    state = state,
                    error =
                        OAuth2Error.INVALID_REQUEST.withDetail(
                            "Launch token was issued for another organisation."
                        ),
                )
            }

            /**
             * The scopes granted may differ from those requested (SMART app-launch:
             * https://build.fhir.org/ig/HL7/smart-app-launch/scopes-and-launch-context.html)
             */
            val grantedScope = grantScopes(parseScopes(scope), acceptedClient.allowedScopes)

            val code = UUID.randomUUID().toString()

            valkeyService.saveAuthCode(
                code,
                AuthCodeContext(
                    username = user.name,
                    redirectUrl = redirectUri,
                    launch = launchContext,
                    subject = user.hpr,
                    scope = grantedScope.serialize(),
                    clientId = clientId,
                    codeChallenge = codeChallenge,
                ),
            )
            call.respondRedirect(
                URLBuilder(redirectUri)
                    .apply {
                        parameters.append("code", code)
                        parameters.append("state", state)
                    }
                    .buildString()
            )
        }
    }
}
