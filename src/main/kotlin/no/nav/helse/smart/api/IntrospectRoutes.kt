package no.nav.helse.smart.api

import com.auth0.jwt.JWT
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import no.nav.helse.core.Environment
import no.nav.helse.smart.IntrospectionResponse
import no.nav.helse.smart.security.ClientAssertionVerifier
import no.nav.helse.smart.security.SmartKeys

private val INACTIVE_TOKEN = IntrospectionResponse(active = false)

// RFC 7662: lets a resource server check whether an access token it was handed is
// still valid, without needing to understand the token format itself.
fun Route.introspectRoute(
    env: Environment,
    clientAssertionVerifier: ClientAssertionVerifier,
    smartKeys: SmartKeys,
) {
    route("/oidc") {
        post("/introspect") {
            val params = call.receiveParameters()
            val token = params["token"] ?: return@post rejectMissingToken("token")
            authenticateTokenClient(params, env.smart.clients, clientAssertionVerifier)
                ?: return@post

            call.respond(introspectAccessToken(token, env, smartKeys))
        }
    }
}

private fun introspectAccessToken(
    token: String,
    env: Environment,
    smartKeys: SmartKeys,
): IntrospectionResponse {
    val verifier =
        JWT.require(smartKeys.algorithm)
            .withIssuer(env.smart.issuerBaseUrl)
            .withAudience(env.smart.fhirServerUrl)
            .build()
    val decoded = runCatching { verifier.verify(token) }.getOrNull() ?: return INACTIVE_TOKEN
    if (decoded.type != "at+jwt") return INACTIVE_TOKEN

    return IntrospectionResponse(
        active = true,
        scope = decoded.getClaim("scope").asString(),
        sub = decoded.subject,
        exp = decoded.expiresAtAsInstant?.epochSecond,
        iat = decoded.issuedAtAsInstant?.epochSecond,
        patient = decoded.getClaim("patient").asString(),
        encounter = decoded.getClaim("encounter").asString(),
    )
}
