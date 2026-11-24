package no.nav.helse.smart

import com.auth0.jwt.JWT
import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.contentType
import io.ktor.http.formUrlEncode
import io.ktor.server.application.Application
import io.ktor.server.auth.authentication
import io.ktor.server.plugins.di.dependencies
import io.ktor.server.testing.testApplication
import io.mockk.mockk
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import no.nav.helse.core.Environment
import no.nav.helse.core.SmartConfig
import no.nav.helse.core.ValkeyConfig
import no.nav.helse.ehr.patient.PatientService as EhrPatientService
import no.nav.helse.ehr.sessionorg.SessionOrgResolver
import no.nav.helse.fhir.encounter.EncounterService
import no.nav.helse.fhir.patient.PatientService
import no.nav.helse.helseId.HelseIdPrincipal
import no.nav.helse.helseId.User
import no.nav.helse.plugins.configureSerialization
import no.nav.helse.smart.api.configureSmartRouting
import no.nav.helse.smart.security.ClientAssertionVerifier
import no.nav.helse.smart.security.GrantType
import no.nav.helse.smart.security.SmartClient
import no.nav.helse.smart.security.SmartKeys
import no.nav.helse.smart.security.TokenEndpointAuthMethod
import no.nav.helse.smart.security.codeChallengeS256
import no.nav.helse.smart.security.parseRegisteredScopes
import no.nav.helse.smart.valkey.AuthCodeContext
import no.nav.helse.smart.valkey.LaunchContext
import no.nav.helse.smart.valkey.RefreshTokenContext
import no.nav.helse.smart.valkey.ValkeyService
import no.nav.helse.utils.TEST_PRIVATE_KEY_JWK
import no.nav.helse.utils.WithValkey
import org.junit.Test
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue

private const val ISSUER = "http://test/oidc"
private const val FHIR_URL = "http://test/fhir"
private const val PUBLIC_CLIENT = "public-app"
private const val BASIC_CLIENT = "basic-app"
private const val BASIC_SECRET = "basic-secret"
private const val BACKEND_CLIENT = "backend"
private const val JWT_CLIENT = "jwt-app"
private const val ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"
private const val REDIRECT_URI = "http://test/callback"
private const val SCOPE = "openid launch offline_access patient/Patient.rs patient/Observation.rs"

class RefreshTokenRouteTest : WithValkey() {
    private val mapper = jacksonObjectMapper()
    private val jwtKey = ECKeyGenerator(Curve.P_384).keyID("jwt-kid").generate()
    private val launch = LaunchContext("patient-1", "encounter-1", "111", "311111116")

    private val clients =
        listOf(
            SmartClient(
                clientId = PUBLIC_CLIENT,
                redirectUris = listOf(REDIRECT_URI),
                launchUris = listOf("http://test/launch"),
                tokenEndpointAuthMethod = TokenEndpointAuthMethod.NONE,
                allowedScopes = parseRegisteredScopes(SCOPE.split(" ")),
            ),
            SmartClient(
                clientId = BASIC_CLIENT,
                redirectUris = listOf(REDIRECT_URI),
                launchUris = listOf("http://test/launch"),
                tokenEndpointAuthMethod = TokenEndpointAuthMethod.CLIENT_SECRET_BASIC,
                clientSecret = BASIC_SECRET,
                allowedScopes = parseRegisteredScopes(SCOPE.split(" ")),
            ),
            SmartClient(
                clientId = JWT_CLIENT,
                redirectUris = listOf(REDIRECT_URI),
                launchUris = listOf("http://test/launch"),
                tokenEndpointAuthMethod = TokenEndpointAuthMethod.PRIVATE_KEY_JWT,
                inlineJwkSet = JWKSet(jwtKey.toPublicJWK()),
                allowedScopes = parseRegisteredScopes(SCOPE.split(" ")),
            ),
            SmartClient(
                clientId = BACKEND_CLIENT,
                redirectUris = emptyList(),
                launchUris = emptyList(),
                tokenEndpointAuthMethod = TokenEndpointAuthMethod.CLIENT_SECRET_BASIC,
                clientSecret = BASIC_SECRET,
                allowedScopes = parseRegisteredScopes(listOf("system/Patient.rs")),
                grantTypes = setOf(GrantType.CLIENT_CREDENTIALS),
            ),
        )

    private val env =
        Environment(
            postgres = mockk(relaxed = true),
            smart =
                SmartConfig(
                    issuerBaseUrl = ISSUER,
                    fhirServerUrl = FHIR_URL,
                    clients = clients,
                    privateKeyJwk = TEST_PRIVATE_KEY_JWK,
                ),
            valkey = ValkeyConfig("valkey", 8080, false, null, null),
        )

    private fun Application.testModule() {
        configureSerialization()
        dependencies {
            provide<Environment> { env }
            provide<ValkeyService> { valkeyService }
            provide<EncounterService> { mockk(relaxed = true) }
            provide<PatientService> { mockk(relaxed = true) }
            provide<EhrPatientService> { mockk(relaxed = true) }
            provide<SessionOrgResolver> { mockk(relaxed = true) }
            provide<SmartKeys> { SmartKeys(TEST_PRIVATE_KEY_JWK) }
            provide<ClientAssertionVerifier> {
                ClientAssertionVerifier(
                    env = env,
                    jtiStore = valkeyService,
                    jwkSetProvider = { throw AssertionError("unexpected jwks fetch") },
                )
            }
        }
        authentication {
            provider("wonderwall-helseid") {
                authenticate { ctx ->
                    ctx.principal(HelseIdPrincipal(User(name = "Test", hpr = "111")))
                }
            }
        }
        configureSmartRouting()
    }

    private fun app(block: suspend HttpClient.() -> Unit) = testApplication {
        application { testModule() }
        client.block()
    }

    private suspend fun HttpClient.post(
        params: Parameters,
        basicSecret: String? = null,
        basicClient: String = BASIC_CLIENT,
    ): HttpResponse =
        post("/oidc/token") {
            basicSecret?.let {
                val credentials =
                    Base64.getEncoder().encodeToString("$basicClient:$it".toByteArray())
                header(HttpHeaders.Authorization, "Basic $credentials")
            }
            contentType(ContentType.Application.FormUrlEncoded)
            setBody(params.formUrlEncode())
        }

    private fun body(response: String): Map<String, Any?> = mapper.readValue(response)

    private fun refreshParams(
        token: String,
        clientId: String? = PUBLIC_CLIENT,
        scope: String? = null,
    ) = Parameters.build {
        append("grant_type", "refresh_token")
        append("refresh_token", token)
        clientId?.let { append("client_id", it) }
        scope?.let { append("scope", it) }
    }

    private fun storeRefreshToken(
        clientId: String = PUBLIC_CLIENT,
        scope: String = SCOPE,
        expiresAt: Instant = Instant.now().plusSeconds(3600),
    ): String {
        val token = UUID.randomUUID().toString()
        runBlocking {
            valkeyService.saveRefreshToken(
                token,
                RefreshTokenContext(launch, "111", scope, clientId, expiresAt.epochSecond),
                600,
            )
        }
        return token
    }

    private suspend fun HttpClient.issueInitialToken(
        scope: String,
        clientId: String = PUBLIC_CLIENT,
    ): Map<String, Any?> {
        val code = UUID.randomUUID().toString()
        val verifier = "v".repeat(50)
        valkeyService.saveAuthCode(
            code,
            AuthCodeContext(
                "Test",
                REDIRECT_URI,
                launch,
                "111",
                scope,
                clientId,
                codeChallengeS256(verifier),
            ),
        )
        val response =
            post(
                Parameters.build {
                    append("grant_type", "authorization_code")
                    append("code", code)
                    append("redirect_uri", REDIRECT_URI)
                    append("code_verifier", verifier)
                    append("client_id", clientId)
                }
            )
        assertEquals(HttpStatusCode.OK, response.status)
        return body(response.bodyAsText())
    }

    @Test
    fun `granted offline access issues a persisted refresh token bound to the original grant`() =
        app {
            val json = issueInitialToken(SCOPE)

            val stored = valkeyService.getRefreshToken(json["refresh_token"] as String)
            assertNotNull(stored)
            assertEquals(PUBLIC_CLIENT, stored.clientId)
            assertEquals(SCOPE, stored.scope)
            assertEquals(launch, stored.launch)
        }

    @Test
    fun `no refresh token is issued without offline access`() = app {
        val json = issueInitialToken("openid launch patient/Patient.rs")

        assertFalse(json.containsKey("refresh_token"))
    }

    @Test
    fun `refresh without scope keeps the launch claims and rotates the token`() = app {
        val token = storeRefreshToken()

        val response = post(refreshParams(token))

        assertEquals(HttpStatusCode.OK, response.status)
        val json = body(response.bodyAsText())
        assertEquals(SCOPE, json["scope"])
        assertEquals("patient-1", json["patient"])
        assertEquals("encounter-1", json["encounter"])
        val jwt = JWT.decode(json["access_token"] as String)
        assertEquals("patient-1", jwt.getClaim("patient").asString())
        assertEquals("311111116", jwt.getClaim("orgnr").asString())
        val successor = json["refresh_token"] as String
        assertNotEquals(token, successor)
        assertNotNull(valkeyService.getRefreshToken(successor))
        assertNull(valkeyService.getRefreshToken(token))
    }

    @Test
    fun `the rotated token keeps the original expiry`() = app {
        val expiresAt = Instant.now().plusSeconds(1200)
        val token = storeRefreshToken(expiresAt = expiresAt)

        val json = body(post(refreshParams(token)).bodyAsText())

        val successor = valkeyService.getRefreshToken(json["refresh_token"] as String)
        assertEquals(expiresAt.epochSecond, successor?.expiresAtEpochSecond)
        assertTrue((json["expires_in"] as Int) <= 1200)
    }

    @Test
    fun `an expired refresh token is rejected`() = app {
        val token = storeRefreshToken(expiresAt = Instant.now().minusSeconds(1))

        val response = post(refreshParams(token))

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals("invalid_grant", body(response.bodyAsText())["error"])
    }

    @Test
    fun `a narrowed scope is kept by the successor and cannot be widened later`() = app {
        val token = storeRefreshToken()

        val narrowed =
            body(
                post(refreshParams(token, scope = "launch offline_access patient/Patient.rs"))
                    .bodyAsText()
            )

        assertEquals("launch offline_access patient/Patient.rs", narrowed["scope"])
        val widen = post(refreshParams(narrowed["refresh_token"] as String, scope = SCOPE))
        assertEquals(HttpStatusCode.BadRequest, widen.status)
        assertEquals("invalid_scope", body(widen.bodyAsText())["error"])
    }

    @Test
    fun `a scope outside the original grant is rejected without consuming the token`() = app {
        val token = storeRefreshToken()

        val response = post(refreshParams(token, scope = "$SCOPE patient/Condition.rs"))

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals("invalid_scope", body(response.bodyAsText())["error"])
        assertNotNull(valkeyService.getRefreshToken(token))
    }

    @Test
    fun `a replayed refresh token is rejected`() = app {
        val token = storeRefreshToken()

        assertEquals(HttpStatusCode.OK, post(refreshParams(token)).status)
        val replay = post(refreshParams(token))

        assertEquals(HttpStatusCode.BadRequest, replay.status)
        assertEquals("invalid_grant", body(replay.bodyAsText())["error"])
    }

    @Test
    fun `concurrent refreshes let only one succeed`() = app {
        val token = storeRefreshToken()

        val statuses = coroutineScope {
            (1..8).map { async { post(refreshParams(token)).status } }.awaitAll()
        }

        assertEquals(1, statuses.count { it == HttpStatusCode.OK })
        assertEquals(7, statuses.count { it == HttpStatusCode.BadRequest })
    }

    @Test
    fun `another client cannot use or consume the token`() = app {
        val token = storeRefreshToken(clientId = PUBLIC_CLIENT)

        val response = post(refreshParams(token, clientId = null), BASIC_SECRET)

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals("invalid_grant", body(response.bodyAsText())["error"])
        assertNotNull(valkeyService.getRefreshToken(token))
    }

    @Test
    fun `a confidential client refreshes with Basic authentication`() = app {
        val token = storeRefreshToken(clientId = BASIC_CLIENT)

        assertEquals(
            HttpStatusCode.Unauthorized,
            post(refreshParams(token, clientId = null), "wrong").status,
        )
        assertEquals(
            HttpStatusCode.OK,
            post(refreshParams(token, clientId = null), BASIC_SECRET).status,
        )
    }

    @Test
    fun `a client without the authorization_code grant cannot refresh`() = app {
        val token = storeRefreshToken(clientId = BACKEND_CLIENT, scope = "system/Patient.rs")

        val response =
            post(refreshParams(token, clientId = null), BASIC_SECRET, basicClient = BACKEND_CLIENT)

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals("unauthorized_client", body(response.bodyAsText())["error"])
    }

    @Test
    fun `a private_key_jwt client refreshes with a client assertion for the token endpoint`() =
        app {
            val token = storeRefreshToken(clientId = JWT_CLIENT)

            val wrongAudience =
                post(
                    refreshParams(token, clientId = null).withAssertion(audience = "$ISSUER/other")
                )
            assertEquals(HttpStatusCode.Unauthorized, wrongAudience.status)
            val response = post(refreshParams(token, clientId = null).withAssertion())

            assertEquals(HttpStatusCode.OK, response.status)
            assertNotNull(body(response.bodyAsText())["refresh_token"])
        }

    @Test
    fun `narrowing away offline_access issues no successor and the old token is spent`() = app {
        val token = storeRefreshToken()

        val response = post(refreshParams(token, scope = "launch patient/Patient.rs"))

        assertEquals(HttpStatusCode.OK, response.status)
        assertFalse(body(response.bodyAsText()).containsKey("refresh_token"))
        assertEquals(HttpStatusCode.BadRequest, post(refreshParams(token)).status)
    }

    @Test
    fun `a refresh needs no live access token`() = app {
        val initial = issueInitialToken(SCOPE)
        val issuedAt = JWT.decode(initial["access_token"] as String).issuedAt

        val response = post(refreshParams(initial["refresh_token"] as String))

        assertEquals(HttpStatusCode.OK, response.status)
        val refreshedAt = JWT.decode(body(response.bodyAsText())["access_token"] as String)
        assertTrue(refreshedAt.expiresAt.after(issuedAt))
    }

    private fun Parameters.withAssertion(audience: String = "$ISSUER/token"): Parameters {
        val header =
            JWSHeader.Builder(JWSAlgorithm.ES384)
                .type(JOSEObjectType.JWT)
                .keyID(jwtKey.keyID)
                .build()
        val claims =
            JWTClaimsSet.Builder()
                .issuer(JWT_CLIENT)
                .subject(JWT_CLIENT)
                .audience(audience)
                .expirationTime(Date(System.currentTimeMillis() + 60_000))
                .jwtID(UUID.randomUUID().toString())
                .build()
        val assertion = SignedJWT(header, claims).apply { sign(ECDSASigner(jwtKey)) }.serialize()
        return Parameters.build {
            appendAll(this@withAssertion)
            append("client_assertion_type", ASSERTION_TYPE)
            append("client_assertion", assertion)
        }
    }

    @Test
    fun `a missing refresh token is rejected`() = app {
        val response =
            post(
                Parameters.build {
                    append("grant_type", "refresh_token")
                    append("client_id", PUBLIC_CLIENT)
                }
            )

        assertEquals(HttpStatusCode.BadRequest, response.status)
    }
}
