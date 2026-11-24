package no.nav.helse.smart

import com.google.fhir.model.r4.Encounter
import com.google.fhir.model.r4.Patient as FhirPatient
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.plugins.di.*
import io.ktor.server.testing.*
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.time.LocalDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import no.nav.helse.core.Environment
import no.nav.helse.core.SmartConfig
import no.nav.helse.core.ValkeyConfig
import no.nav.helse.core.utils.ConsultationStatus
import no.nav.helse.ehr.clinic.Clinic
import no.nav.helse.ehr.clinic.ClinicId
import no.nav.helse.ehr.consultation.Consultation
import no.nav.helse.ehr.consultation.ConsultationId
import no.nav.helse.ehr.consultation.ConsultationService
import no.nav.helse.ehr.patient.PatientId
import no.nav.helse.ehr.patient.PatientService as EhrPatientService
import no.nav.helse.ehr.practitioner.PractitionerHpr
import no.nav.helse.ehr.sessionorg.SessionOrgResolution
import no.nav.helse.ehr.sessionorg.SessionOrgResolver
import no.nav.helse.fhir.encounter.EncounterService
import no.nav.helse.fhir.patient.PatientInputId
import no.nav.helse.fhir.patient.PatientService
import no.nav.helse.helseId.HelseIdPrincipal
import no.nav.helse.helseId.User
import no.nav.helse.plugins.configureSerialization
import no.nav.helse.smart.api.configureSmartRouting
import no.nav.helse.smart.security.ClientAssertionVerifier
import no.nav.helse.smart.security.GrantType
import no.nav.helse.smart.security.LaunchMode
import no.nav.helse.smart.security.SmartClient
import no.nav.helse.smart.security.SmartKeys
import no.nav.helse.smart.security.TokenEndpointAuthMethod
import no.nav.helse.smart.security.parseRegisteredScopes
import no.nav.helse.smart.valkey.LaunchContext
import no.nav.helse.smart.valkey.ValkeyService
import no.nav.helse.utils.WithValkey
import no.nav.helse.utils.simpleTestEnvironment
import org.junit.Test
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue

private const val HPR = "111"
private const val ORG = "311111116"
private const val SECRET = "super-secret-client-value"
private const val ISS = "http://test/fhir"
private const val ISS_ENCODED = "http%3A%2F%2Ftest%2Ffhir"

private val clients =
    listOf(
        SmartClient(
            clientId = "syk-inn",
            redirectUris = listOf("https://sykmelding.test/callback"),
            launchUris =
                listOf("https://sykmelding.test/fhir/launch", "https://other.test/fhir/launch"),
            tokenEndpointAuthMethod = TokenEndpointAuthMethod.CLIENT_SECRET_BASIC,
            clientSecret = SECRET,
            allowedScopes = parseRegisteredScopes(listOf("openid", "launch", "patient/Patient.rs")),
            displayName = "Sykmelding",
            description = "Skriv sykmelding og send den til Nav.",
            icon = "sick-note",
            launchMode = LaunchMode.IFRAME,
        ),
        SmartClient(
            clientId = "validator",
            redirectUris = listOf("https://validator.test"),
            launchUris = listOf("https://validator.test/launch"),
            tokenEndpointAuthMethod = TokenEndpointAuthMethod.PRIVATE_KEY_JWT,
            jwksUri = "https://validator.test/jwks.json",
            allowedScopes = parseRegisteredScopes(listOf("openid", "launch")),
            displayName = "Validator",
            launchMode = LaunchMode.ASK,
        ),
    )

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
class AppRoutesTest : WithValkey() {

    private val patientService = mockk<PatientService>()
    private val encounterService = mockk<EncounterService>()
    private val sessionOrgResolver = mockk<SessionOrgResolver>()
    private val ehrPatientService =
        mockk<EhrPatientService> { coEvery { isListedAt(any(), any()) } returns true }
    private val mapper = jacksonObjectMapper()

    private fun testApp(
        registered: List<SmartClient> = clients,
        block: suspend HttpClient.() -> Unit,
    ) = testApplication {
        val environment =
            Environment(
                postgres = simpleTestEnvironment.postgres,
                smart =
                    SmartConfig(
                        issuerBaseUrl = "http://test/oidc",
                        fhirServerUrl = ISS,
                        clients = registered,
                        privateKeyJwk = simpleTestEnvironment.smart.privateKeyJwk,
                    ),
                valkey = ValkeyConfig("valkey", 8080, false, null, null),
            )
        application {
            configureSerialization()
            dependencies {
                provide<Environment> { environment }
                provide<ValkeyService> { valkeyService }
                provide<EncounterService> { encounterService }
                provide<PatientService> { patientService }
                provide<EhrPatientService> { ehrPatientService }
                provide<SessionOrgResolver> { sessionOrgResolver }
                provide<ClientAssertionVerifier> { mockk(relaxed = true) }
                provide<SmartKeys> { SmartKeys(environment.smart.privateKeyJwk) }
            }
            authentication {
                provider("wonderwall-helseid") {
                    authenticate { ctx ->
                        ctx.principal(HelseIdPrincipal(User(name = "Test", hpr = HPR)))
                    }
                }
            }
            configureSmartRouting()
        }
        redirectClient = createClient { followRedirects = false }
        client.block()
    }

    private fun sessionOrg(orgNumber: String?) {
        coEvery { sessionOrgResolver.resolve(HPR) } returns
            if (orgNumber == null) SessionOrgResolution.NeedsChoice
            else
                SessionOrgResolution.Resolved(
                    Clinic(ClinicId(kotlin.uuid.Uuid.generateV4()), "Org", orgNumber, null),
                    derived = true,
                )
    }

    init {
        sessionOrg(ORG)
    }

    private lateinit var redirectClient: HttpClient

    private fun noRedirects() = redirectClient

    private var currentPatient = UUID.randomUUID().toString()

    private suspend fun HttpClient.launch(appId: String, patientId: String = currentPatient) =
        post("/api/launch") {
            contentType(ContentType.Application.Json)
            setBody("""{"appId":"$appId","patientId":"$patientId"}""")
        }

    private fun patientWithId(patientId: String) =
        mockk<FhirPatient> { every { id } returns patientId }

    private fun encounterWithId(encounterId: String) =
        mockk<Encounter> { every { id } returns encounterId }

    private fun consultation(patientId: PatientId, hpr: String) =
        Consultation(
            id = ConsultationId(kotlin.uuid.Uuid.generateV4()),
            patientId = patientId,
            clinicId = ClinicId(kotlin.uuid.Uuid.generateV4()),
            hpr = listOf(hpr),
            clinicalNotes = emptyList(),
            diagnoses = emptyList(),
            startedAt = LocalDateTime.now().minusHours(1),
            endedAt = null,
            status = ConsultationStatus.IN_PROGRESS,
            reasonForVisit = null,
        )

    private fun useRealEncounterService(consultationService: ConsultationService) {
        val real = EncounterService(consultationService)
        coEvery {
            encounterService.getActiveEncounterByPatient(
                any<PatientInputId>(),
                any<PractitionerHpr>(),
                any<String>(),
            )
        } coAnswers
            {
                real.getActiveEncounterByPatient(
                    PatientInputId(arg<kotlin.uuid.Uuid>(0)),
                    PractitionerHpr(arg<String>(1)),
                    arg<String>(2),
                )
            }
    }

    private fun tree(text: String): Map<String, String> = mapper.readValue(text)

    private fun activePatient(id: String = UUID.randomUUID().toString()): String {
        runBlocking { valkeyService.setActivePatient(HPR, ORG, id) }
        currentPatient = id
        return id
    }

    private fun launchKeys(): Set<String> = runBlocking {
        val keys = glideClient.customCommand(arrayOf("KEYS", "smart:launch:*")).get()
        (keys as Array<*>).map { it.toString() }.toSet()
    }

    private fun clearActivePatient() {
        runBlocking { glideClient.del(arrayOf("smart:active-patient:$HPR:$ORG")).get() }
    }

    @Test
    fun `GET api apps returns the registered clients in config order`() = testApp {
        val response = get("/api/apps")

        assertEquals(HttpStatusCode.OK, response.status)
        val apps = mapper.readValue<List<Map<String, Any?>>>(response.bodyAsText())
        assertEquals(listOf("syk-inn", "validator"), apps.map { it["clientId"] })

        assertEquals(
            mapOf(
                "clientId" to "syk-inn",
                "name" to "Sykmelding",
                "description" to "Skriv sykmelding og send den til Nav.",
                "icon" to "sick-note",
                "launchMode" to "iframe",
                "launchUri" to "https://sykmelding.test/fhir/launch",
                "tokenEndpointAuthMethod" to "client_secret_basic",
                "jwksUri" to null,
                "redirectUris" to listOf("https://sykmelding.test/callback"),
                "scopes" to listOf("openid", "launch", "patient/Patient.rs"),
            ),
            apps[0],
        )
        assertEquals(
            mapOf(
                "clientId" to "validator",
                "name" to "Validator",
                "description" to "",
                "icon" to "window",
                "launchMode" to "ask",
                "launchUri" to "https://validator.test/launch",
                "tokenEndpointAuthMethod" to "private_key_jwt",
                "jwksUri" to "https://validator.test/jwks.json",
                "redirectUris" to listOf("https://validator.test"),
                "scopes" to listOf("openid", "launch"),
            ),
            apps[1],
        )
    }

    @Test
    fun `GET api apps omits clients that cannot be launched`() {
        val backend =
            SmartClient(
                clientId = "backend",
                redirectUris = emptyList(),
                launchUris = emptyList(),
                tokenEndpointAuthMethod = TokenEndpointAuthMethod.PRIVATE_KEY_JWT,
                jwksUri = "https://backend.test/jwks.json",
                allowedScopes = parseRegisteredScopes(listOf("system/Patient.rs")),
                grantTypes = setOf(GrantType.CLIENT_CREDENTIALS),
            )
        val noLaunchUri = clients[1].copy(clientId = "no-launch-uri", launchUris = emptyList())

        testApp(listOf(backend, noLaunchUri, clients[0])) {
            val apps = mapper.readValue<List<Map<String, Any?>>>(get("/api/apps").bodyAsText())

            assertEquals(listOf("syk-inn"), apps.map { it["clientId"] })
        }
    }

    @Test
    fun `GET api apps never exposes the client secret`() = testApp {
        val body = get("/api/apps").bodyAsText()

        assertFalse(SECRET in body)
        assertFalse("clientSecret" in body, "clientSecret must not be a field in the response")
        assertFalse("inlineJwkSet" in body)
    }

    @Test
    fun `POST api launch creates a single-use launch context and returns the launch url`() =
        testApp {
            activePatient()
            coEvery { patientService.getPatient(any<PatientInputId>()) } returns
                patientWithId("patient-1")
            coEvery {
                encounterService.getActiveEncounterByPatient(
                    any<PatientInputId>(),
                    PractitionerHpr(HPR),
                    ORG,
                )
            } returns encounterWithId("encounter-1")

            val response = launch("syk-inn")

            assertEquals(HttpStatusCode.OK, response.status)
            val launchUrl = tree(response.bodyAsText()).getValue("launchUrl")
            val prefix = "https://sykmelding.test/fhir/launch?iss=$ISS_ENCODED&launch="
            assertTrue(launchUrl.startsWith(prefix), launchUrl)
            val launchId = launchUrl.removePrefix(prefix)
            assertEquals(
                LaunchContext("patient-1", "encounter-1", HPR, ORG),
                valkeyService.getAndDeleteLaunchContext(launchId),
            )
            assertNull(valkeyService.getAndDeleteLaunchContext(launchId))
        }

    @Test
    fun `POST api launch without a session org returns 409 NO_ACTIVE_PATIENT`() = testApp {
        activePatient()
        sessionOrg(null)

        val response = launch("syk-inn")

        assertEquals(HttpStatusCode.Conflict, response.status)
        assertEquals("NO_ACTIVE_PATIENT", tree(response.bodyAsText())["code"])
    }

    @Test
    fun `POST api launch does not use the active patient of another org`() = testApp {
        activePatient()
        sessionOrg("311111132")

        val response = launch("syk-inn")

        assertEquals(HttpStatusCode.Conflict, response.status)
        assertEquals("NO_ACTIVE_PATIENT", tree(response.bodyAsText())["code"])
    }

    private suspend fun HttpClient.authorize(
        launchId: String,
        state: String = "s",
        scope: String = "openid launch",
    ) =
        noRedirects().get("/oidc/authorize") {
            parameter("response_type", "code")
            parameter("client_id", "syk-inn")
            parameter("redirect_uri", "https://sykmelding.test/callback")
            parameter("scope", scope)
            parameter("state", state)
            parameter("aud", ISS)
            parameter("launch", launchId)
            parameter("code_challenge", "challenge")
            parameter("code_challenge_method", "S256")
        }

    @Test
    fun `authorize accepts a launch context created for the current org`() = testApp {
        valkeyService.saveLaunchContext("launch-same-org", LaunchContext("p", "e", HPR, ORG))

        val response = authorize("launch-same-org")

        assertTrue(response.headers[HttpHeaders.Location].orEmpty().contains("code="))
    }

    @Test
    fun `authorize encodes state in the success redirect`() = testApp {
        valkeyService.saveLaunchContext("launch-state", LaunchContext("p", "e", HPR, ORG))

        val response = authorize("launch-state", state = "a b&c=d")

        val location = Url(response.headers[HttpHeaders.Location].orEmpty())
        assertEquals("a b&c=d", location.parameters["state"])
        assertEquals(setOf("code", "state"), location.parameters.names())
    }

    @Test
    fun `authorize does not grant online_access`() = testApp {
        valkeyService.saveLaunchContext("launch-online", LaunchContext("p", "e", HPR, ORG))

        val response = authorize("launch-online", scope = "openid launch online_access")

        val code = Url(response.headers[HttpHeaders.Location].orEmpty()).parameters["code"]
        assertEquals("openid launch", valkeyService.getAndDeleteAuthCode(code.orEmpty())?.scope)
    }

    @Test
    fun `authorize without scope does not redirect to an unregistered redirect uri`() = testApp {
        val response =
            noRedirects().get("/oidc/authorize") {
                parameter("client_id", "syk-inn")
                parameter("redirect_uri", "https://evil.test/callback")
                parameter("state", "s")
            }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertNull(response.headers[HttpHeaders.Location])
    }

    @Test
    fun `authorize rejects a launch context created for another org`() = testApp {
        valkeyService.saveLaunchContext("launch-other-org", LaunchContext("p", "e", HPR, ORG))
        sessionOrg("311111132")

        val response = authorize("launch-other-org")

        val location = response.headers[HttpHeaders.Location].orEmpty()
        assertTrue(location.contains("error=invalid_request"), location)
        assertTrue(!location.contains("code="), location)
    }

    @Test
    fun `POST api launch creates a new launch id on every call`() = testApp {
        activePatient()
        coEvery { patientService.getPatient(any<PatientInputId>()) } returns
            patientWithId("patient-1")
        coEvery {
            encounterService.getActiveEncounterByPatient(
                any<PatientInputId>(),
                PractitionerHpr(HPR),
                ORG,
            )
        } returns encounterWithId("encounter-1")

        val first = tree(launch("validator").bodyAsText()).getValue("launchUrl")
        val second = tree(launch("validator").bodyAsText()).getValue("launchUrl")

        assertTrue(first != second)
    }

    @Test
    fun `POST api launch without an active patient returns 409 NO_ACTIVE_PATIENT`() = testApp {
        clearActivePatient()

        val response = launch("syk-inn")

        assertEquals(HttpStatusCode.Conflict, response.status)
        val body = tree(response.bodyAsText())
        assertEquals("NO_ACTIVE_PATIENT", body["code"])
        assertEquals("syk-inn", body["appId"])
        assertTrue(body.getValue("message").isNotBlank())
    }

    @Test
    fun `POST api launch for another patient than the active one returns 409 PATIENT_MISMATCH`() =
        testApp {
            activePatient()
            coEvery { patientService.getPatient(any<PatientInputId>()) } returns
                patientWithId("patient-1")
            coEvery {
                encounterService.getActiveEncounterByPatient(
                    any<PatientInputId>(),
                    PractitionerHpr(HPR),
                    ORG,
                )
            } returns encounterWithId("encounter-1")

            val response = launch("syk-inn", UUID.randomUUID().toString())

            assertEquals(HttpStatusCode.Conflict, response.status)
            val body = tree(response.bodyAsText())
            assertEquals("PATIENT_MISMATCH", body["code"])
            assertEquals("syk-inn", body["appId"])
        }

    @Test
    fun `POST api launch follows a switch of the active patient`() = testApp {
        val first = activePatient()
        coEvery { patientService.getPatient(any<PatientInputId>()) } returns
            patientWithId("patient-1")
        coEvery {
            encounterService.getActiveEncounterByPatient(
                any<PatientInputId>(),
                PractitionerHpr(HPR),
                ORG,
            )
        } returns encounterWithId("encounter-1")
        assertEquals(HttpStatusCode.OK, launch("syk-inn", first).status)

        val second = activePatient()

        assertEquals(HttpStatusCode.Conflict, launch("syk-inn", first).status)
        assertEquals(HttpStatusCode.OK, launch("syk-inn", second).status)
    }

    @Test
    fun `POST api launch with a malformed patient id returns 409 PATIENT_MISMATCH`() = testApp {
        activePatient()

        val response = launch("syk-inn", "not-a-uuid")

        assertEquals(HttpStatusCode.Conflict, response.status)
        assertEquals("PATIENT_MISMATCH", tree(response.bodyAsText())["code"])
    }

    @Test
    fun `POST api launch does not store a launch context on a mismatch`() = testApp {
        val active = activePatient()
        coEvery { patientService.getPatient(any<PatientInputId>()) } returns
            patientWithId("patient-1")
        coEvery {
            encounterService.getActiveEncounterByPatient(
                any<PatientInputId>(),
                PractitionerHpr(HPR),
                ORG,
            )
        } returns encounterWithId("encounter-1")
        val before = launchKeys()

        launch("syk-inn", UUID.randomUUID().toString())

        assertEquals(before, launchKeys())
        assertEquals(active, valkeyService.getActivePatient(HPR, ORG))
    }

    @Test
    fun `POST api launch with a stored patient that no longer exists returns 409 NO_ACTIVE_PATIENT`() =
        testApp {
            activePatient()
            coEvery { patientService.getPatient(any<PatientInputId>()) } returns null

            val response = launch("syk-inn")

            assertEquals(HttpStatusCode.Conflict, response.status)
            assertEquals("NO_ACTIVE_PATIENT", tree(response.bodyAsText())["code"])
        }

    @Test
    fun `POST api launch for a patient no longer on a list at the org returns 409 NO_ACTIVE_PATIENT`() =
        testApp {
            val id = activePatient()
            val before = launchKeys()
            coEvery {
                ehrPatientService.isListedAt(PatientId(kotlin.uuid.Uuid.parse(id)), ORG)
            } returns false

            val response = launch("syk-inn")

            assertEquals(HttpStatusCode.Conflict, response.status)
            assertEquals("NO_ACTIVE_PATIENT", tree(response.bodyAsText())["code"])
            assertEquals(before, launchKeys())
        }

    @Test
    fun `POST api launch stores the encounter of the launching hpr when another clinician also has one`() =
        testApp {
            val patientId = PatientId(kotlin.uuid.Uuid.parse(activePatient()))
            coEvery { patientService.getPatient(any<PatientInputId>()) } returns
                patientWithId("patient-1")
            val own = consultation(patientId, HPR)
            val other = consultation(patientId, "222")
            useRealEncounterService(
                mockk {
                    coEvery { getActiveConsultation(patientId, ORG) } returns other
                    coEvery { getActiveConsultation(patientId, PractitionerHpr(HPR), ORG) } returns
                        own
                }
            )

            val response = launch("syk-inn")

            assertEquals(HttpStatusCode.OK, response.status)
            val launchId =
                tree(response.bodyAsText()).getValue("launchUrl").substringAfter("launch=")
            assertEquals(
                LaunchContext("patient-1", own.id.value.toString(), HPR, ORG),
                valkeyService.getAndDeleteLaunchContext(launchId),
            )
        }

    @Test
    fun `POST api launch without an ongoing consultation for the hpr returns 409 NO_ACTIVE_ENCOUNTER`() =
        testApp {
            val patientId = PatientId(kotlin.uuid.Uuid.parse(activePatient()))
            coEvery { patientService.getPatient(any<PatientInputId>()) } returns
                patientWithId("patient-1")
            useRealEncounterService(
                mockk {
                    coEvery { getActiveConsultation(patientId, ORG) } returns
                        consultation(patientId, "222")
                    coEvery { getActiveConsultation(patientId, PractitionerHpr(HPR), ORG) } returns
                        null
                }
            )
            val before = launchKeys()

            val response = launch("validator")

            assertEquals(HttpStatusCode.Conflict, response.status)
            val body = tree(response.bodyAsText())
            assertEquals("NO_ACTIVE_ENCOUNTER", body["code"])
            assertEquals("validator", body["appId"])
            assertEquals(before, launchKeys())
        }

    @Test
    fun `POST api launch for an unregistered app returns 404 UNKNOWN_APP`() = testApp {
        activePatient()

        val response = launch("finnes-ikke")

        assertEquals(HttpStatusCode.NotFound, response.status)
        val body = tree(response.bodyAsText())
        assertEquals("UNKNOWN_APP", body["code"])
        assertEquals("finnes-ikke", body["appId"])
    }

    @Test
    fun `GET fhir launch keeps redirecting to the app with iss and launch`() = testApp {
        activePatient()
        coEvery { patientService.getPatient(any<PatientInputId>()) } returns
            patientWithId("patient-1")
        coEvery {
            encounterService.getActiveEncounterByPatient(
                any<PatientInputId>(),
                PractitionerHpr(HPR),
                ORG,
            )
        } returns encounterWithId("encounter-1")

        val response =
            noRedirects().get("/fhir/launch") {
                parameter("url", "https://sykmelding.test/fhir/launch")
            }

        assertEquals(HttpStatusCode.Found, response.status)
        val location = response.headers[HttpHeaders.Location].orEmpty()
        assertTrue(
            location.startsWith("https://sykmelding.test/fhir/launch?iss=$ISS_ENCODED&launch="),
            location,
        )
    }

    @Test
    fun `GET fhir launch keeps its plain text errors`() = testApp {
        clearActivePatient()
        val noPatient =
            noRedirects().get("/fhir/launch") {
                parameter("url", "https://sykmelding.test/fhir/launch")
            }
        assertEquals(HttpStatusCode.Conflict, noPatient.status)
        assertEquals("No active patient context for clinician", noPatient.bodyAsText())

        activePatient()
        coEvery { patientService.getPatient(any<PatientInputId>()) } returns null
        val unknownPatient =
            noRedirects().get("/fhir/launch") {
                parameter("url", "https://sykmelding.test/fhir/launch")
            }
        assertEquals(HttpStatusCode.BadRequest, unknownPatient.status)
        assertEquals("Unknown patient", unknownPatient.bodyAsText())

        coEvery { patientService.getPatient(any<PatientInputId>()) } returns
            patientWithId("patient-1")
        coEvery {
            encounterService.getActiveEncounterByPatient(
                any<PatientInputId>(),
                PractitionerHpr(HPR),
                ORG,
            )
        } returns null
        val noEncounter =
            noRedirects().get("/fhir/launch") {
                parameter("url", "https://sykmelding.test/fhir/launch")
            }
        assertEquals(HttpStatusCode.BadRequest, noEncounter.status)
        assertEquals("Found no active encounter for patient", noEncounter.bodyAsText())
    }
}
