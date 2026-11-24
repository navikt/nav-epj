package no.nav.helse.smart.api

import com.auth0.jwt.JWT
import java.util.*
import no.nav.helse.core.SmartConfig
import no.nav.helse.smart.security.SmartKeys
import no.nav.helse.smart.security.SmartScope
import no.nav.helse.smart.valkey.AuthCodeContext
import no.nav.helse.smart.valkey.LaunchContext

const val AUTHORIZATION_CODE_LIFETIME_SECONDS = 3600
const val CLIENT_CREDENTIALS_LIFETIME_SECONDS = 300
const val REFRESH_TOKEN_LIFETIME_SECONDS = 24 * 60 * 60L

fun buildAccessToken(
    smart: SmartConfig,
    smartKeys: SmartKeys,
    subject: String,
    grantedScope: String,
    launch: LaunchContext?,
    now: Date,
    lifetimeSeconds: Int,
): String =
    JWT.create()
        .withHeader(mapOf("typ" to "at+jwt"))
        .withIssuer(smart.issuerBaseUrl)
        .withAudience(
            smart.fhirServerUrl
        ) // RFC 9068 2.2: resource server(s) this token is valid for
        .withSubject(subject)
        .withKeyId(smartKeys.keyId)
        .withIssuedAt(now)
        .withExpiresAt(Date.from(now.toInstant().plusSeconds(lifetimeSeconds.toLong())))
        .withJWTId(
            UUID.randomUUID().toString()
        ) // RFC 9068 2.2: unique identifier for revocation/logging
        .withClaim("scope", grantedScope)
        .apply {
            launch?.let {
                withClaim("patient", it.patientId)
                withClaim("encounter", it.encounterId)
                withClaim("orgnr", it.orgNumber)
            }
        }
        .sign(smartKeys.algorithm)

fun buildIdToken(
    smart: SmartConfig,
    smartKeys: SmartKeys,
    ctx: AuthCodeContext,
    grantedScopes: Set<SmartScope>,
    now: Date,
    lifetimeSeconds: Int,
): String =
    JWT.create()
        .apply {
            if (SmartScope.Other("profile") in grantedScopes)
                withClaim("profile", "Practitioner/${ctx.subject}")
            if (SmartScope.Other("fhirUser") in grantedScopes)
                withClaim("fhirUser", "Practitioner/${ctx.subject}")
        }
        .withIssuer(smart.issuerBaseUrl)
        .withAudience(ctx.clientId)
        .withSubject(ctx.subject)
        .withIssuedAt(now)
        .withExpiresAt(Date.from(now.toInstant().plusSeconds(lifetimeSeconds.toLong())))
        .sign(smartKeys.algorithm)
