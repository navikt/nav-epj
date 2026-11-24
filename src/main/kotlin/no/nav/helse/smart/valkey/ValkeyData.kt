package no.nav.helse.smart.valkey

data class LaunchContext(
    val patientId: String,
    val encounterId: String,
    val hpr: String,
    val orgNumber: String,
)

data class AuthCodeContext(
    val username: String,
    val redirectUrl: String,
    val launch: LaunchContext,
    val subject: String,
    val scope: String,
    val clientId: String,
    val codeChallenge: String,
)

data class RefreshTokenContext(
    val launch: LaunchContext,
    val subject: String,
    val scope: String,
    val clientId: String,
    val expiresAtEpochSecond: Long,
)
