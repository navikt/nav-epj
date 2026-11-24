package no.nav.helse.smart.api

import com.nimbusds.oauth2.sdk.OAuth2Error
import io.ktor.http.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import java.util.*
import no.nav.helse.core.Environment
import no.nav.helse.core.utils.logger
import no.nav.helse.smart.TokenResponse
import no.nav.helse.smart.security.ClientAssertionVerifier
import no.nav.helse.smart.security.GrantType
import no.nav.helse.smart.security.ScopeContext
import no.nav.helse.smart.security.SmartClient
import no.nav.helse.smart.security.SmartKeys
import no.nav.helse.smart.security.SmartScope
import no.nav.helse.smart.security.TokenEndpointAuthMethod
import no.nav.helse.smart.security.authenticateClient
import no.nav.helse.smart.security.codeChallengeS256
import no.nav.helse.smart.security.grantScopes
import no.nav.helse.smart.security.parseScope
import no.nav.helse.smart.security.parseScopes
import no.nav.helse.smart.security.resolveAssertedClientId
import no.nav.helse.smart.security.withDetail
import no.nav.helse.smart.valkey.AuthCodeContext
import no.nav.helse.smart.valkey.ValkeyService

private val logger = logger()

// Step 4: exchange the authorisation code for an access token.
fun Route.tokenRoute(
    env: Environment,
    valkeyService: ValkeyService,
    clientAssertionVerifier: ClientAssertionVerifier,
    smartKeys: SmartKeys,
) {
    route("/oidc") {
        post("/token") {
            val params = call.receiveParameters()
            logger.debug(
                "SMART: /token called with grant_type={} client_id={}",
                params["grant_type"],
                params["client_id"],
            )

            when (val grantType = params["grant_type"]) {
                null -> rejectMissingToken("grant_type")
                GrantType.CLIENT_CREDENTIALS.value ->
                    issueClientCredentialsToken(params, env, clientAssertionVerifier, smartKeys)
                GrantType.AUTHORIZATION_CODE.value ->
                    issueAuthorizationCodeToken(
                        params,
                        env,
                        valkeyService,
                        clientAssertionVerifier,
                        smartKeys,
                    )
                else ->
                    rejectToken(
                        HttpStatusCode.BadRequest,
                        OAuth2Error.UNSUPPORTED_GRANT_TYPE.withDetail(
                            "Unexpected grant_type $grantType. Must be fixed value 'authorization_code'"
                        ),
                    )
            }
        }
    }
}

suspend fun RoutingContext.authenticateTokenClient(
    params: Parameters,
    clients: List<SmartClient>,
    clientAssertionVerifier: ClientAssertionVerifier,
): SmartClient? {
    val assertedClientId = resolveAssertedClientId(call.request, params)
    if (assertedClientId == null) {
        rejectMissingToken("client_id")
        return null
    }
    val client = clients.find { it.clientId == assertedClientId }
    if (client == null) {
        rejectToken(
            HttpStatusCode.BadRequest,
            OAuth2Error.INVALID_CLIENT.withDetail("unknown client"),
        )
        return null
    }
    val authenticationError =
        authenticateClient(call.request, client, params, clientAssertionVerifier)
    if (authenticationError != null) {
        val challenge =
            if (client.tokenEndpointAuthMethod == TokenEndpointAuthMethod.CLIENT_SECRET_BASIC) {
                "Basic"
            } else {
                null
            }
        rejectToken(HttpStatusCode.Unauthorized, authenticationError, challenge)
        return null
    }
    return client
}

private suspend fun RoutingContext.issueAuthorizationCodeToken(
    params: Parameters,
    env: Environment,
    valkeyService: ValkeyService,
    clientAssertionVerifier: ClientAssertionVerifier,
    smartKeys: SmartKeys,
) {
    val code = params["code"] ?: return rejectMissingToken("code")
    val redirectUri = params["redirect_uri"] ?: return rejectMissingToken("redirect_uri")
    val codeVerifier = params["code_verifier"] ?: return rejectMissingToken("code_verifier")

    val client =
        authenticateTokenClient(params, env.smart.clients, clientAssertionVerifier) ?: return

    val ctx =
        redeemAuthorizationCode(valkeyService, client, code, codeVerifier, redirectUri) ?: return

    logger.info(
        "SMART: issuing token for client={}, patient={}",
        ctx.clientId,
        ctx.launch.patientId,
    )

    val now = Date()
    val grantedScopes = parseScopes(ctx.scope)
    val accessToken =
        buildAccessToken(
            env.smart,
            smartKeys,
            ctx.subject,
            ctx.scope,
            ctx.launch,
            now,
            AUTHORIZATION_CODE_LIFETIME_SECONDS,
        )
    val idToken =
        if (SmartScope.Other("openid") in grantedScopes)
            buildIdToken(
                env.smart,
                smartKeys,
                ctx,
                grantedScopes,
                now,
                AUTHORIZATION_CODE_LIFETIME_SECONDS,
            )
        else null

    val hasLaunchContext = SmartScope.Other("launch") in grantedScopes
    call.respond(
        TokenResponse(
            accessToken = accessToken,
            idToken = idToken,
            patient = if (hasLaunchContext) ctx.launch.patientId else null,
            encounter = if (hasLaunchContext) ctx.launch.encounterId else null,
            // TODO token refresh is not implemented yet.
            refreshToken =
                if (SmartScope.Other("offline_access") in grantedScopes)
                    UUID.randomUUID().toString()
                else null,
            expiresIn = AUTHORIZATION_CODE_LIFETIME_SECONDS,
            scope = ctx.scope,
            needPatientBanner = hasLaunchContext,
        )
    )
}

private suspend fun RoutingContext.redeemAuthorizationCode(
    valkeyService: ValkeyService,
    client: SmartClient,
    code: String,
    codeVerifier: String,
    redirectUri: String,
): AuthCodeContext? {
    val ctx = valkeyService.getAndDeleteAuthCode(code)
    val invalidGrant =
        when {
            ctx == null -> "unknown or already used code"
            ctx.clientId != client.clientId -> "code was not issued to this client"
            codeChallengeS256(codeVerifier) != ctx.codeChallenge ->
                "code_verifier does not match code_challenge"
            redirectUri != ctx.redirectUrl ->
                "redirect_uri does not match the one used in the authorization request"
            else -> null
        }
    if (invalidGrant == null) return ctx
    rejectToken(HttpStatusCode.BadRequest, OAuth2Error.INVALID_GRANT.withDetail(invalidGrant))
    return null
}

private suspend fun RoutingContext.issueClientCredentialsToken(
    params: Parameters,
    env: Environment,
    clientAssertionVerifier: ClientAssertionVerifier,
    smartKeys: SmartKeys,
) {
    val client =
        authenticateTokenClient(params, env.smart.clients, clientAssertionVerifier) ?: return
    if (GrantType.CLIENT_CREDENTIALS !in client.grantTypes) {
        return rejectToken(
            HttpStatusCode.BadRequest,
            OAuth2Error.UNAUTHORIZED_CLIENT.withDetail(
                "client is not registered for grant_type client_credentials"
            ),
        )
    }
    val scopeTokens = validatedSystemScopeTokens(params, client) ?: return

    val grantedScope = scopeTokens.distinct().joinToString(" ")
    logger.info("SMART: issuing client_credentials token for client={}", client.clientId)
    call.respond(
        TokenResponse(
            accessToken =
                buildAccessToken(
                    env.smart,
                    smartKeys,
                    client.clientId,
                    grantedScope,
                    null,
                    Date(),
                    CLIENT_CREDENTIALS_LIFETIME_SECONDS,
                ),
            expiresIn = CLIENT_CREDENTIALS_LIFETIME_SECONDS,
            scope = grantedScope,
            needPatientBanner = false,
        )
    )
}

private suspend fun RoutingContext.validatedSystemScopeTokens(
    params: Parameters,
    client: SmartClient,
): List<String>? {
    val requestedScope = params["scope"]
    if (requestedScope == null) {
        rejectMissingToken("scope")
        return null
    }
    val scopeTokens = requestedScope.split(" ")
    val requested = scopeTokens.mapNotNull { parseScope(it) }.filterIsInstance<SmartScope.Fhir>()
    val invalidScopeDescription =
        when {
            scopeTokens.any { it.isEmpty() } ||
                requested.size != scopeTokens.size ||
                requested.any { it.context != ScopeContext.SYSTEM } ->
                "scope must be a space-separated list of valid system/ scopes"
            requested.any { it !in grantScopes(setOf(it), client.allowedScopes) } ->
                "scope is not pre-authorized for this client"
            else -> null
        }
    if (invalidScopeDescription != null) {
        rejectToken(
            HttpStatusCode.BadRequest,
            OAuth2Error.INVALID_SCOPE.withDetail(invalidScopeDescription),
        )
        return null
    }
    return scopeTokens
}
