package no.nav.helse.smart.valkey

import glide.api.GlideClient
import glide.api.models.commands.SetOptions
import java.time.Instant
import kotlinx.coroutines.future.await
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue

private const val AUTH_CODE_TTL_SECONDS = 60L
private const val LAUNCH_CONTEXT_TTL_SECONDS = 300L
private const val ACTIVE_PATIENT_TTL_SECONDS = 8 * 60 * 60L

data class ActivePatient(val patientId: String, val expiresAt: Instant)

class ValkeyService(private val glideClient: GlideClient) {
    private val mapper = jacksonObjectMapper()

    suspend fun saveLaunchContext(launchId: String, context: LaunchContext) {
        glideClient
            .set(
                launchKey(launchId),
                mapper.writeValueAsString(context),
                SetOptions.builder()
                    .expiry(SetOptions.Expiry.Seconds(LAUNCH_CONTEXT_TTL_SECONDS))
                    .build(),
            )
            .await()
    }

    suspend fun getAndDeleteLaunchContext(launchId: String): LaunchContext? =
        glideClient.getdel(launchKey(launchId)).await()?.let { mapper.readValue<LaunchContext>(it) }

    suspend fun setActivePatient(hpr: String, orgNumber: String, patientId: String) {
        glideClient
            .set(
                activePatientKey(hpr, orgNumber),
                patientId,
                SetOptions.builder()
                    .expiry(SetOptions.Expiry.Seconds(ACTIVE_PATIENT_TTL_SECONDS))
                    .build(),
            )
            .await()
    }

    suspend fun clearActivePatient(hpr: String, orgNumber: String) {
        glideClient.del(arrayOf(activePatientKey(hpr, orgNumber))).await()
    }

    suspend fun getActivePatient(hpr: String, orgNumber: String): String? =
        glideClient.get(activePatientKey(hpr, orgNumber)).await()

    suspend fun getActivePatientWithExpiry(hpr: String, orgNumber: String): ActivePatient? {
        val patientId = getActivePatient(hpr, orgNumber) ?: return null
        val remainingSeconds = glideClient.ttl(activePatientKey(hpr, orgNumber)).await()
        if (remainingSeconds <= 0) return null
        return ActivePatient(patientId, Instant.now().plusSeconds(remainingSeconds))
    }

    suspend fun setSessionOrg(hpr: String, orgNumber: String) {
        glideClient
            .set(
                sessionOrgKey(hpr),
                orgNumber,
                SetOptions.builder()
                    .expiry(SetOptions.Expiry.Seconds(ACTIVE_PATIENT_TTL_SECONDS))
                    .build(),
            )
            .await()
    }

    suspend fun refreshSessionOrg(hpr: String) {
        glideClient.expire(sessionOrgKey(hpr), ACTIVE_PATIENT_TTL_SECONDS).await()
    }

    suspend fun getSessionOrg(hpr: String): String? = glideClient.get(sessionOrgKey(hpr)).await()

    suspend fun saveAuthCode(code: String, authCode: AuthCodeContext) {
        glideClient
            .set(
                authCodeKey(code),
                mapper.writeValueAsString(authCode),
                SetOptions.builder()
                    .expiry(SetOptions.Expiry.Seconds(AUTH_CODE_TTL_SECONDS))
                    .build(),
            )
            .await()
    }

    suspend fun getAndDeleteAuthCode(code: String): AuthCodeContext? =
        glideClient.getdel(authCodeKey(code)).await()?.let { mapper.readValue<AuthCodeContext>(it) }

    suspend fun saveRefreshToken(token: String, context: RefreshTokenContext, ttlSeconds: Long) {
        glideClient
            .set(
                refreshTokenKey(token),
                mapper.writeValueAsString(context),
                SetOptions.builder().expiry(SetOptions.Expiry.Seconds(ttlSeconds)).build(),
            )
            .await()
    }

    suspend fun getRefreshToken(token: String): RefreshTokenContext? =
        glideClient.get(refreshTokenKey(token)).await()?.let {
            mapper.readValue<RefreshTokenContext>(it)
        }

    suspend fun getAndDeleteRefreshToken(token: String): RefreshTokenContext? =
        glideClient.getdel(refreshTokenKey(token)).await()?.let {
            mapper.readValue<RefreshTokenContext>(it)
        }

    suspend fun setIfAbsent(key: String, value: String, ttlSeconds: Long): Boolean =
        glideClient
            .set(
                key,
                value,
                SetOptions.builder()
                    .conditionalSet(SetOptions.ConditionalSet.ONLY_IF_DOES_NOT_EXIST)
                    .expiry(SetOptions.Expiry.Seconds(ttlSeconds))
                    .build(),
            )
            .await() != null
}

private fun authCodeKey(code: String) = "smart:code:$code"

private fun refreshTokenKey(token: String) = "smart:refresh:$token"

private fun launchKey(launchId: String) = "smart:launch:$launchId"

private fun activePatientKey(hpr: String, orgNumber: String) =
    "smart:active-patient:$hpr:$orgNumber"

private fun sessionOrgKey(hpr: String) = "ehr:session-org:$hpr"
