package org.multipaz.samples.simpleissuer

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.multipaz.asn1.ASN1Integer
import org.multipaz.cbor.Cbor
import org.multipaz.cose.Cose
import org.multipaz.cose.CoseNumberLabel
import org.multipaz.cose.CoseSign1
import org.multipaz.crypto.Algorithm
import org.multipaz.crypto.AsymmetricKey
import org.multipaz.crypto.Crypto
import org.multipaz.crypto.EcCurve
import org.multipaz.crypto.EcPrivateKey
import org.multipaz.crypto.X500Name
import org.multipaz.crypto.X509Cert
import org.multipaz.crypto.X509CertChain
import org.multipaz.crypto.X509KeyUsage
import org.multipaz.crypto.buildX509Cert
import org.multipaz.issuer.openid4vci.CredentialMintRequest
import org.multipaz.issuer.openid4vci.IssuanceSession
import org.multipaz.issuer.openid4vci.OpenId4VciException
import org.multipaz.issuer.openid4vci.OpenId4VciServer
import org.multipaz.issuer.openid4vci.ProofPolicy
import org.multipaz.mdoc.mso.MobileSecurityObject
import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineCapability
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpProtocolVersion
import io.ktor.http.headersOf
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import org.multipaz.provisioning.AuthorizationChallenge
import org.multipaz.provisioning.AuthorizationResponse
import org.multipaz.provisioning.CredentialKeyAttestation
import org.multipaz.provisioning.KeyBindingInfo
import org.multipaz.provisioning.openid4vci.OpenID4VCI
import org.multipaz.provisioning.openid4vci.OpenID4VCIBackend
import org.multipaz.provisioning.openid4vci.OpenID4VCIClientPreferences
import org.multipaz.provisioning.openid4vci.OpenID4VCILocalBackend
import org.multipaz.revocation.CachingRevocationChecker
import org.multipaz.revocation.CompressedStatusList
import org.multipaz.revocation.IdentifierList
import org.multipaz.revocation.RevocationCheckState
import org.multipaz.revocation.RevocationStatus
import org.multipaz.rpc.backend.BackendEnvironment
import org.multipaz.sdjwt.SdJwt
import org.multipaz.securearea.CreateKeySettings
import org.multipaz.securearea.SecureAreaProvider
import org.multipaz.securearea.software.SoftwareSecureArea
import org.multipaz.storage.ephemeral.EphemeralStorage
import org.multipaz.util.fromBase64Url
import org.multipaz.util.toBase64Url
import org.multipaz.webtoken.buildJwt
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlin.reflect.KClass
import kotlin.reflect.cast
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.Uuid

private const val TEST_BASE_URL = "http://localhost:8080"

private class FixedTestClock(var current: Instant) : Clock {
    override fun now(): Instant = current
}

private data class FakeWallet(
    val name: String,
    val clientId: String,
    val walletAttKey: AsymmetricKey.X509CertifiedExplicit,
    val keyAttKey: AsymmetricKey.X509CertifiedExplicit,
    val clientPopKey: EcPrivateKey,
    val dpopKey: EcPrivateKey,
) {
    suspend fun walletAttestationJwt(now: Instant): String = buildJwt(
        type = "oauth-client-attestation+jwt",
        key = walletAttKey,
        creationTime = now,
        expiresIn = 1.hours,
    ) {
        put("iss", "https://wallet-backend.example.com")
        put("sub", clientId)
        putJsonObject("cnf") { put("jwk", clientPopKey.publicKey.toJwk()) }
    }

    suspend fun walletAttestationPopJwt(
        audience: String,
        challenge: String,
        now: Instant,
        overrideKey: EcPrivateKey = clientPopKey,
    ): String = buildJwt(
        type = "oauth-client-attestation-pop+jwt",
        key = AsymmetricKey.anonymous(overrideKey, overrideKey.curve.defaultSigningAlgorithm),
        creationTime = now,
        expiresIn = 5.minutes,
    ) {
        put("iss", clientId)
        put("aud", audience)
        put("challenge", challenge)
        put("jti", Uuid.random().toString())
    }

    suspend fun dpopJwt(
        htm: String,
        htu: String,
        now: Instant,
        nonce: String? = null,
        accessToken: String? = null,
    ): String {
        val ath = accessToken?.let {
            Crypto.digest(Algorithm.SHA256, ByteString(it.encodeToByteArray())).toBase64Url()
        }
        return buildJwt(
            type = "dpop+jwt",
            key = AsymmetricKey.anonymous(dpopKey, dpopKey.curve.defaultSigningAlgorithm),
            creationTime = now,
            expiresIn = 5.minutes,
            header = { put("jwk", dpopKey.publicKey.toJwk()) },
        ) {
            put("htm", htm)
            put("htu", htu)
            put("jti", Uuid.random().toString())
            if (nonce != null) put("nonce", nonce)
            if (ath != null) put("ath", ath)
        }
    }

    suspend fun keyAttestationProofJwt(
        cNonce: String,
        holderKey: EcPrivateKey,
        now: Instant,
    ): String = buildJwt(
        type = "key-attestation+jwt",
        key = keyAttKey,
        creationTime = now,
        expiresIn = 5.minutes,
    ) {
        put("nonce", cNonce)
        putJsonArray("attested_keys") { add(holderKey.publicKey.toJwk()) }
        putJsonArray("key_storage") { add("iso_18045_high") }
    }
}

private suspend fun createFakeWallet(name: String, now: Instant): FakeWallet {
    ensureBouncyCastleProviderRegistered()
    val wPriv = Crypto.createEcPrivateKey(EcCurve.P256)
    val kPriv = Crypto.createEcPrivateKey(EcCurve.P256)
    val wCert = buildX509Cert(
        publicKey = wPriv.publicKey,
        signingKey = AsymmetricKey.anonymous(wPriv, Algorithm.ESP256),
        serialNumber = ASN1Integer.fromRandom(128),
        subject = X500Name.fromName("CN=$name Wallet Attestation,O=Test,C=US"),
        issuer = X500Name.fromName("CN=$name Wallet Attestation,O=Test,C=US"),
        validFrom = now - 1.days,
        validUntil = now + 365.days,
    ) {
        includeSubjectKeyIdentifier()
        setKeyUsage(setOf(X509KeyUsage.DIGITAL_SIGNATURE))
    }
    val kCert = buildX509Cert(
        publicKey = kPriv.publicKey,
        signingKey = AsymmetricKey.anonymous(kPriv, Algorithm.ESP256),
        serialNumber = ASN1Integer.fromRandom(128),
        subject = X500Name.fromName("CN=$name Key Attestation,O=Test,C=US"),
        issuer = X500Name.fromName("CN=$name Key Attestation,O=Test,C=US"),
        validFrom = now - 1.days,
        validUntil = now + 365.days,
    ) {
        includeSubjectKeyIdentifier()
        setKeyUsage(setOf(X509KeyUsage.DIGITAL_SIGNATURE))
    }
    return FakeWallet(
        name = name,
        clientId = "https://wallet.example.com/$name",
        walletAttKey = AsymmetricKey.X509CertifiedExplicit(X509CertChain(listOf(wCert)), wPriv, Algorithm.ESP256),
        keyAttKey = AsymmetricKey.X509CertifiedExplicit(X509CertChain(listOf(kCert)), kPriv, Algorithm.ESP256),
        clientPopKey = Crypto.createEcPrivateKey(EcCurve.P256),
        dpopKey = Crypto.createEcPrivateKey(EcCurve.P256),
    )
}

private fun formEncode(params: List<Pair<String, String>>): String =
    params.joinToString("&") { (k, v) ->
        "${URLEncoder.encode(k, StandardCharsets.UTF_8)}=${URLEncoder.encode(v, StandardCharsets.UTF_8)}"
    }

private fun formEncode(params: Map<String, String>): String =
    formEncode(params.entries.map { it.key to it.value })

private fun parseQuery(url: String): Map<String, String> {
    val q = URI(url).rawQuery ?: return emptyMap()
    return q.split('&').filter { it.isNotEmpty() }.associate { pair ->
        val idx = pair.indexOf('=')
        URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8) to
            URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8)
    }
}

private fun unescapeHtml(raw: String): String =
    raw.replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&amp;", "&")

private fun extractCsrf(html: String): String =
    Regex("""name="csrf" value="([^"]+)"""").find(html)?.groupValues?.get(1)
        ?.let(::unescapeHtml)
        ?: error("CSRF token not found in HTML")

private fun extractRecordId(html: String): String =
    Regex("""name="record_id" value="([^"]+)"""").find(html)?.groupValues?.get(1)
        ?.let(::unescapeHtml)
        ?: error("record_id not found in HTML")

private fun extractOfferJson(html: String): String =
    Regex("""<pre>([^<]+)</pre>""").find(html)?.groupValues?.get(1)
        ?.let(::unescapeHtml)
        ?: error("Offer JSON <pre> not found in HTML")

private fun extractTxCode(html: String): String =
    Regex("""tx_code</code>\):</strong>\s*<code>(\d+)</code>""").find(html)?.groupValues?.get(1)
        ?: error("tx_code not found in HTML")

private suspend fun pkceChallenge(verifier: String): String =
    Crypto.digest(Algorithm.SHA256, ByteString(verifier.encodeToByteArray())).toBase64Url()

private suspend fun issueAuthCodeTokens(
    client: HttpClient,
    wallet: FakeWallet,
    clock: FixedTestClock,
    scope: String,
    givenNameOverride: String? = null,
    familyNameOverride: String? = null,
    useStatusList: Boolean? = null,
    useIdentifierList: Boolean? = null,
): Pair<String, String> {
    val chResp = client.post("/challenge")
    assertEquals(HttpStatusCode.OK, chResp.status)
    val challenge = Json.parseToJsonElement(chResp.bodyAsText())
        .jsonObject["attestation_challenge"]!!.jsonPrimitive.content

    val verifier = "v".repeat(43)
    val redirectUri = "https://wallet.example.com/cb"
    val parResp = client.post("/par") {
        contentType(ContentType.Application.FormUrlEncoded)
        header("OAuth-Client-Attestation", wallet.walletAttestationJwt(clock.current))
        header("OAuth-Client-Attestation-PoP", wallet.walletAttestationPopJwt(TEST_BASE_URL, challenge, clock.current))
        header("DPoP", wallet.dpopJwt("POST", "$TEST_BASE_URL/par", clock.current))
        setBody(
            formEncode(
                mapOf(
                    "client_id" to wallet.clientId,
                    "response_type" to "code",
                    "scope" to scope,
                    "redirect_uri" to redirectUri,
                    "code_challenge" to pkceChallenge(verifier),
                    "code_challenge_method" to "S256",
                    "state" to "st-1",
                )
            )
        )
    }
    assertEquals(HttpStatusCode.Created, parResp.status, parResp.bodyAsText())
    val requestUri = Json.parseToJsonElement(parResp.bodyAsText())
        .jsonObject["request_uri"]!!.jsonPrimitive.content
    val challenge2 = assertNotNull(parResp.headers["OAuth-Client-Attestation-Challenge"])
    val dpopNonce1 = assertNotNull(parResp.headers["DPoP-Nonce"])

    val authGet = client.get("/authorize?request_uri=${URLEncoder.encode(requestUri, StandardCharsets.UTF_8)}")
    assertEquals(HttpStatusCode.OK, authGet.status)
    val csrf = extractCsrf(authGet.bodyAsText())

    val approveParams = buildMap {
        put("csrf", csrf)
        put("request_uri", requestUri)
        put("decision", "approve")
        put("holder_id", "erika")
        if (givenNameOverride != null) put("given_name", givenNameOverride)
        if (familyNameOverride != null) put("family_name", familyNameOverride)
        if (useStatusList != null || useIdentifierList != null) {
            put("revocation_options_submitted", "1")
            if (useStatusList == true) put("use_status_list", "1")
            if (useIdentifierList == true) put("use_identifier_list", "1")
        }
    }
    val noRedirectClient = client.config { followRedirects = false }
    val authPost = noRedirectClient.post("/authorize") {
        contentType(ContentType.Application.FormUrlEncoded)
        setBody(formEncode(approveParams))
    }
    assertEquals(HttpStatusCode.Found, authPost.status)
    val location = assertNotNull(authPost.headers[HttpHeaders.Location])
    val query = parseQuery(location)
    assertEquals("st-1", query["state"])
    assertEquals(TEST_BASE_URL, query["iss"])
    val code = assertNotNull(query["code"])

    val tokenResp = client.post("/token") {
        contentType(ContentType.Application.FormUrlEncoded)
        header("OAuth-Client-Attestation", wallet.walletAttestationJwt(clock.current))
        header("OAuth-Client-Attestation-PoP", wallet.walletAttestationPopJwt(TEST_BASE_URL, challenge2, clock.current))
        header("DPoP", wallet.dpopJwt("POST", "$TEST_BASE_URL/token", clock.current, nonce = dpopNonce1))
        setBody(
            formEncode(
                mapOf(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "redirect_uri" to redirectUri,
                    "code_verifier" to verifier,
                )
            )
        )
    }
    assertEquals(HttpStatusCode.OK, tokenResp.status, tokenResp.bodyAsText())
    val tokJson = Json.parseToJsonElement(tokenResp.bodyAsText()).jsonObject
    return tokJson["access_token"]!!.jsonPrimitive.content to
        tokJson["refresh_token"]!!.jsonPrimitive.content
}

private suspend fun fetchCredential(
    client: HttpClient,
    wallet: FakeWallet,
    clock: FixedTestClock,
    accessToken: String,
    configurationId: String,
): String {
    val nonceResp = client.post("/nonce")
    assertEquals(HttpStatusCode.OK, nonceResp.status)
    val cNonce = Json.parseToJsonElement(nonceResp.bodyAsText())
        .jsonObject["c_nonce"]!!.jsonPrimitive.content
    val rsNonce = assertNotNull(nonceResp.headers["DPoP-Nonce"])
    val holderKey = Crypto.createEcPrivateKey(EcCurve.P256)
    val credResp = client.post("/credential") {
        contentType(ContentType.Application.Json)
        header(HttpHeaders.Authorization, "DPoP $accessToken")
        header(
            "DPoP",
            wallet.dpopJwt("POST", "$TEST_BASE_URL/credential", clock.current, nonce = rsNonce, accessToken = accessToken),
        )
        setBody(
            buildJsonObject {
                put("credential_configuration_id", configurationId)
                putJsonObject("proofs") {
                    putJsonArray("attestation") {
                        add(wallet.keyAttestationProofJwt(cNonce, holderKey, clock.current))
                    }
                }
            }.toString()
        )
    }
    assertEquals(HttpStatusCode.OK, credResp.status, credResp.bodyAsText())
    return Json.parseToJsonElement(credResp.bodyAsText())
        .jsonObject["credentials"]!!.jsonArray[0]
        .jsonObject["credential"]!!.jsonPrimitive.content
}

class SimpleIssuerTest {

    @Test
    fun metadataAssetsAndHomeBanners() = testApplication {
        ensureBouncyCastleProviderRegistered()
        val clock = FixedTestClock(Instant.fromEpochSeconds(1_760_000_000L))
        val app = createSimpleIssuerApp(
            storage = EphemeralStorage(clock = clock),
            issuerBaseUrl = TEST_BASE_URL,
            allowUntrustedWallets = true,
            clock = clock,
        )
        try {
            application { configureSimpleIssuer(app) }

            val issuerMetaResp = client.get("/.well-known/openid-credential-issuer")
            assertEquals(HttpStatusCode.OK, issuerMetaResp.status)
            val issuerMeta = Json.parseToJsonElement(issuerMetaResp.bodyAsText()).jsonObject
            assertEquals(TEST_BASE_URL, issuerMeta["credential_issuer"]!!.jsonPrimitive.content)
            val configs = issuerMeta["credential_configurations_supported"]!!.jsonObject
            assertTrue(SampleConfigIds.MDL in configs)
            assertTrue(SampleConfigIds.EU_PID_SDJWT in configs)

            val oauthMetaResp = client.get("/.well-known/oauth-authorization-server")
            assertEquals(HttpStatusCode.OK, oauthMetaResp.status)
            assertEquals(
                TEST_BASE_URL,
                Json.parseToJsonElement(oauthMetaResp.bodyAsText()).jsonObject["issuer"]!!.jsonPrimitive.content,
            )

            val iacaPemResp = client.get("/iaca.pem")
            assertEquals(HttpStatusCode.OK, iacaPemResp.status)
            val iacaCert = X509Cert.fromPem(iacaPemResp.bodyAsText())
            assertEquals(app.iacaKey.certChain.certificates.first(), iacaCert)

            val logoResp = client.get("/assets/logo.png")
            assertEquals(HttpStatusCode.OK, logoResp.status)
            assertEquals(ContentType.Image.PNG, logoResp.contentType()?.withoutParameters())
            assertTrue(logoResp.bodyAsBytes().isNotEmpty())

            val offerJsResp = client.get("/assets/offer-form.js")
            assertEquals(HttpStatusCode.OK, offerJsResp.status)
            assertEquals(ContentType.Application.JavaScript, offerJsResp.contentType()?.withoutParameters())
            assertTrue(offerJsResp.bodyAsText().contains("syncRevocationDefaults"))

            assertEquals(HttpStatusCode.NotFound, client.get("/assets/secret.txt").status)
            assertEquals(HttpStatusCode.NotFound, client.get("/assets/..%2Ftrusted_wallets.json").status)

            val homeResp = client.get("/")
            assertEquals(HttpStatusCode.OK, homeResp.status)
            assertEquals("nosniff", homeResp.headers["X-Content-Type-Options"])
            assertEquals("DENY", homeResp.headers["X-Frame-Options"])
            assertEquals("no-referrer", homeResp.headers["Referrer-Policy"])
            val homeCsp = assertNotNull(homeResp.headers["Content-Security-Policy"])
            assertTrue(homeCsp.contains("form-action 'self'"), "Expected form-action 'self' on /")
            val html = homeResp.bodyAsText()
            assertTrue(html.contains("HTTP Mode:"), "Expected HTTP warning banner")
            assertTrue(html.contains("ALLOW_UNTRUSTED_WALLETS=true"), "Expected dev banner")
            val offerLinks = Regex("""href="(openid-credential-offer://[^"]+)"""").findAll(html).toList()
            assertEquals(2, offerLinks.size, "Expected two Auth Code offer links on /")
            assertEquals(2, Regex("""<div class="qr"><svg """).findAll(html).count(), "Expected two offer QR SVGs on /")
        } finally {
            app.close()
        }
    }

    @Test
    fun authCodeFlowIssuesValidMdlAndEuPidSdJwt() = testApplication {
        ensureBouncyCastleProviderRegistered()
        val clock = FixedTestClock(Instant.fromEpochSeconds(1_760_000_000L))
        val wallet = createFakeWallet("devwallet", clock.current)
        val app = createSimpleIssuerApp(
            storage = EphemeralStorage(clock = clock),
            issuerBaseUrl = TEST_BASE_URL,
            allowUntrustedWallets = true,
            clock = clock,
        )
        try {
            application { configureSimpleIssuer(app) }
            val iacaCert = app.iacaKey.certChain.certificates.first()

            // 1. mDL (ISO mdoc with legacy ES256 -7 and Token Status List CWT reference).
            val (mdlToken, _) = issueAuthCodeTokens(client, wallet, clock, SampleConfigIds.MDL)
            val mdlB64 = fetchCredential(client, wallet, clock, mdlToken, SampleConfigIds.MDL)
            val issuerSigned = Cbor.decode(mdlB64.fromBase64Url())
            val coseSign1 = CoseSign1.fromDataItem(issuerSigned["issuerAuth"])
            val algId = coseSign1.protectedHeaders[CoseNumberLabel(Cose.COSE_LABEL_ALG)]!!.asNumber.toInt()
            assertEquals(-7, algId, "ISO mDL must use legacy ES256 (-7) COSE alg")
            val dsChain = X509CertChain.fromDataItem(coseSign1.unprotectedHeaders[CoseNumberLabel(Cose.COSE_LABEL_X5CHAIN)]!!)
            val fullMdlChain = X509CertChain(dsChain.certificates + iacaCert)
            fullMdlChain.validate(validateAt = clock.current)
            Cose.coseSign1Check(
                publicKey = dsChain.certificates.first().ecPublicKey,
                detachedData = null,
                signature = coseSign1,
                signatureAlgorithm = Algorithm.fromCoseAlgorithmIdentifier(algId),
            )
            val mso = MobileSecurityObject.fromDataItem(Cbor.decode(coseSign1.payload!!).asTaggedEncodedCbor)
            // Default ISO mDL revocation uses Identifier List only.
            val mdlStatus = assertIs<RevocationStatus.IdentifierList>(mso.revocationStatus)
            assertTrue(mdlStatus.uri.startsWith("$TEST_BASE_URL/identifier-list/"))

            // 2. EU PID SD-JWT VC (with Token Status List reference).
            val (pidToken, _) = issueAuthCodeTokens(client, wallet, clock, SampleConfigIds.EU_PID_SDJWT)
            val pidCompact = fetchCredential(client, wallet, clock, pidToken, SampleConfigIds.EU_PID_SDJWT)
            val sdJwt = SdJwt.fromCompactSerialization(pidCompact)
            val pidChain = X509CertChain.fromX5c(assertNotNull(sdJwt.jwtHeader["x5c"]))
            assertEquals(app.dsKey.certChain.certificates.first(), pidChain.certificates.first())
            val fullPidChain = X509CertChain(pidChain.certificates + iacaCert)
            fullPidChain.validate(validateAt = clock.current)
            val claims = sdJwt.verify(pidChain.certificates.first().ecPublicKey)
            assertEquals(SampleConfigIds.EU_PID_VCT, claims["vct"]!!.jsonPrimitive.content)
            val statusListClaim = claims["status"]!!.jsonObject["status_list"]!!.jsonObject
            assertTrue(statusListClaim["uri"]!!.jsonPrimitive.content.startsWith("$TEST_BASE_URL/status-list/"))
            assertTrue(statusListClaim["idx"]!!.jsonPrimitive.int >= 0)
        } finally {
            app.close()
        }
    }

    @Test
    fun preAuthorizedOfferWithPinAndCredentialIssuance() = testApplication {
        ensureBouncyCastleProviderRegistered()
        val clock = FixedTestClock(Instant.fromEpochSeconds(1_760_000_000L))
        val wallet = createFakeWallet("preauthwallet", clock.current)
        val app = createSimpleIssuerApp(
            storage = EphemeralStorage(clock = clock),
            issuerBaseUrl = TEST_BASE_URL,
            allowUntrustedWallets = true,
            clock = clock,
        )
        try {
            application { configureSimpleIssuer(app) }
            val csrf = extractCsrf(client.get("/").bodyAsText())
            val offerResp = client.post("/offer") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(
                    formEncode(
                        mapOf(
                            "csrf" to csrf,
                            "configuration_id" to SampleConfigIds.MDL,
                            "holder_id" to "max",
                            "require_pin" to "1",
                        )
                    )
                )
            }
            assertEquals(HttpStatusCode.OK, offerResp.status)
            val offerHtml = offerResp.bodyAsText()
            val offerJson = Json.parseToJsonElement(extractOfferJson(offerHtml)).jsonObject
            val preAuthCode = offerJson["grants"]!!.jsonObject[OpenId4VciServer.PRE_AUTHORIZED_GRANT_TYPE]!!
                .jsonObject["pre-authorized_code"]!!.jsonPrimitive.content
            val pin = extractTxCode(offerHtml)
            assertEquals(4, pin.length)

            val chResp = client.post("/challenge")
            val challenge = Json.parseToJsonElement(chResp.bodyAsText())
                .jsonObject["attestation_challenge"]!!.jsonPrimitive.content
            val tokenResp = client.post("/token") {
                contentType(ContentType.Application.FormUrlEncoded)
                header("OAuth-Client-Attestation", wallet.walletAttestationJwt(clock.current))
                header("OAuth-Client-Attestation-PoP", wallet.walletAttestationPopJwt(TEST_BASE_URL, challenge, clock.current))
                header("DPoP", wallet.dpopJwt("POST", "$TEST_BASE_URL/token", clock.current))
                setBody(
                    formEncode(
                        mapOf(
                            "grant_type" to OpenId4VciServer.PRE_AUTHORIZED_GRANT_TYPE,
                            "pre-authorized_code" to preAuthCode,
                            "tx_code" to pin,
                        )
                    )
                )
            }
            assertEquals(HttpStatusCode.OK, tokenResp.status, tokenResp.bodyAsText())
            val accessToken = Json.parseToJsonElement(tokenResp.bodyAsText())
                .jsonObject["access_token"]!!.jsonPrimitive.content

            val credB64 = fetchCredential(client, wallet, clock, accessToken, SampleConfigIds.MDL)
            assertTrue(credB64.isNotEmpty())
        } finally {
            app.close()
        }
    }

    @Test
    fun revocationFlipsStatusListBitAndRejectsRefreshToken() = testApplication {
        ensureBouncyCastleProviderRegistered()
        val clock = FixedTestClock(Instant.fromEpochSeconds(1_760_000_000L))
        val wallet = createFakeWallet("revokewallet", clock.current)
        val app = createSimpleIssuerApp(
            storage = EphemeralStorage(clock = clock),
            issuerBaseUrl = TEST_BASE_URL,
            allowUntrustedWallets = true,
            clock = clock,
        )
        try {
            application { configureSimpleIssuer(app) }
            val iacaCert = app.iacaKey.certChain.certificates.first()
            // Request both Status List and Identifier List explicitly so this test exercises both.
            val (accessToken, refreshToken) = issueAuthCodeTokens(
                client,
                wallet,
                clock,
                SampleConfigIds.MDL,
                useStatusList = true,
                useIdentifierList = true,
            )
            val mdlB64 = fetchCredential(client, wallet, clock, accessToken, SampleConfigIds.MDL)
            val issuerSigned = Cbor.decode(mdlB64.fromBase64Url())
            val coseSign1 = CoseSign1.fromDataItem(issuerSigned["issuerAuth"])
            val mso = MobileSecurityObject.fromDataItem(Cbor.decode(coseSign1.payload!!).asTaggedEncodedCbor)
            val combined = assertIs<RevocationStatus.Combined>(mso.revocationStatus)
            val status = combined.statusList
            val idStatus = combined.identifierList
            val listPath = URI(status.uri).rawPath
            val idListPath = URI(idStatus.uri).rawPath

            // Before revocation: status bit == 0 and identifier absent.
            val beforeResp = client.get(listPath)
            assertEquals(HttpStatusCode.OK, beforeResp.status)
            val beforeList = CompressedStatusList.fromCwt(
                ByteString(beforeResp.bodyAsBytes()),
                trustedRootCert = iacaCert,
                atTime = clock.current,
            )
            assertEquals(0, beforeList.decompress()[status.idx])

            val beforeIdResp = client.get(idListPath)
            assertEquals(HttpStatusCode.OK, beforeIdResp.status)
            assertEquals("application/identifierlist+cwt", beforeIdResp.contentType()?.withoutParameters()?.toString())
            val beforeIdList = IdentifierList.fromCwt(
                ByteString(beforeIdResp.bodyAsBytes()),
                trustedRootCert = iacaCert,
                atTime = clock.current,
            )
            assertFalse(beforeIdList.contains(idStatus.id))

            // Unified aggregation manifest contains both status-list and identifier-list URIs.
            val aggResp = client.get("/status-list/aggregation/default")
            assertEquals(HttpStatusCode.OK, aggResp.status)
            val aggUris = Json.parseToJsonElement(aggResp.bodyAsText()).jsonObject["status_lists"]!!.jsonArray
                .map { it.jsonPrimitive.content }
            assertTrue(status.uri in aggUris, "Expected status list URI in unified aggregation manifest: $aggUris")
            assertTrue(idStatus.uri in aggUris, "Expected identifier list URI in unified aggregation manifest: $aggUris")
            val idAggResp = client.get("/identifier-list/aggregation/default")
            assertEquals(HttpStatusCode.OK, idAggResp.status)
            assertTrue(idAggResp.bodyAsText().contains(idStatus.uri))

            val checker = createBridgeChecker(client)
            val beforeCheck = checker.check(
                revocationStatus = combined,
                issuerCert = iacaCert,
                onlyTrusted = true,
                atTime = clock.current,
            )
            assertEquals(RevocationCheckState.VALID, beforeCheck.state)

            // Revoke via POST /revoke using record_id and CSRF scraped from /.
            val homeHtml = client.get("/").bodyAsText()
            val csrf = extractCsrf(homeHtml)
            val recordId = extractRecordId(homeHtml)
            val revokeResp = client.post("/revoke") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(formEncode(mapOf("csrf" to csrf, "record_id" to recordId)))
            }
            assertEquals(HttpStatusCode.OK, revokeResp.status)
            assertTrue(revokeResp.bodyAsText().contains("Revoked"))

            // After revocation: status bit == 1 and identifier present in CWT.
            val afterResp = client.get(listPath)
            assertEquals(HttpStatusCode.OK, afterResp.status)
            val afterList = CompressedStatusList.fromCwt(
                ByteString(afterResp.bodyAsBytes()),
                trustedRootCert = iacaCert,
                atTime = clock.current,
            )
            assertEquals(1, afterList.decompress()[status.idx])

            val afterIdResp = client.get(idListPath)
            assertEquals(HttpStatusCode.OK, afterIdResp.status)
            val afterIdList = IdentifierList.fromCwt(
                ByteString(afterIdResp.bodyAsBytes()),
                trustedRootCert = iacaCert,
                atTime = clock.current,
            )
            assertTrue(afterIdList.contains(idStatus.id))

            val afterCheck = checker.check(
                revocationStatus = combined,
                issuerCert = iacaCert,
                onlyTrusted = true,
                atTime = clock.current,
                bypassCache = false,
            )
            assertEquals(RevocationCheckState.INVALID, afterCheck.state)
            assertEquals(
                RevocationCheckState.INVALID,
                checker.check(idStatus, iacaCert, onlyTrusted = true, atTime = clock.current, bypassCache = false).state,
            )

            // JWT negotiation also serves bit == 1 chaining to IACA.
            val afterJwtResp = client.get(listPath) {
                header(HttpHeaders.Accept, "application/statuslist+jwt")
            }
            assertEquals(HttpStatusCode.OK, afterJwtResp.status)
            assertEquals("application/statuslist+jwt", afterJwtResp.contentType()?.toString())
            val afterJwtList = CompressedStatusList.fromJwt(
                afterJwtResp.bodyAsText(),
                trustedRootCert = iacaCert,
                atTime = clock.current,
            )
            assertEquals(1, afterJwtList.decompress()[status.idx])

            // Backing session is revoked so refresh_token fails with invalid_grant.
            val chResp = client.post("/challenge")
            val challenge = Json.parseToJsonElement(chResp.bodyAsText())
                .jsonObject["attestation_challenge"]!!.jsonPrimitive.content
            val refreshResp = client.post("/token") {
                contentType(ContentType.Application.FormUrlEncoded)
                header("OAuth-Client-Attestation", wallet.walletAttestationJwt(clock.current))
                header("OAuth-Client-Attestation-PoP", wallet.walletAttestationPopJwt(TEST_BASE_URL, challenge, clock.current))
                header("DPoP", wallet.dpopJwt("POST", "$TEST_BASE_URL/token", clock.current))
                setBody(formEncode(mapOf("grant_type" to "refresh_token", "refresh_token" to refreshToken)))
            }
            assertEquals(HttpStatusCode.BadRequest, refreshResp.status)
            assertEquals(
                "invalid_grant",
                Json.parseToJsonElement(refreshResp.bodyAsText()).jsonObject["error"]!!.jsonPrimitive.content,
            )
        } finally {
            app.close()
        }
    }

    @Test
    fun walletTrustStrictVsPermissiveAndInvalidPopRejected() {
        ensureBouncyCastleProviderRegistered()
        val clock = FixedTestClock(Instant.fromEpochSeconds(1_760_000_000L))

        // 1. Default strict mode (allowUntrustedWallets = false) rejects untrusted wallet.
        testApplication {
            val untrustedWallet = createFakeWallet("rogue", clock.current)
            val strictApp = createSimpleIssuerApp(
                storage = EphemeralStorage(clock = clock),
                issuerBaseUrl = TEST_BASE_URL,
                allowUntrustedWallets = false,
                clock = clock,
            )
            try {
                application { configureSimpleIssuer(strictApp) }
                val ch = Json.parseToJsonElement(client.post("/challenge").bodyAsText())
                    .jsonObject["attestation_challenge"]!!.jsonPrimitive.content
                val parResp = client.post("/par") {
                    contentType(ContentType.Application.FormUrlEncoded)
                    header("OAuth-Client-Attestation", untrustedWallet.walletAttestationJwt(clock.current))
                    header("OAuth-Client-Attestation-PoP", untrustedWallet.walletAttestationPopJwt(TEST_BASE_URL, ch, clock.current))
                    header("DPoP", untrustedWallet.dpopJwt("POST", "$TEST_BASE_URL/par", clock.current))
                    setBody(
                        formEncode(
                            mapOf(
                                "client_id" to untrustedWallet.clientId,
                                "response_type" to "code",
                                "scope" to SampleConfigIds.MDL,
                                "redirect_uri" to "https://wallet.example.com/cb",
                                "code_challenge" to pkceChallenge("a".repeat(43)),
                                "code_challenge_method" to "S256",
                            )
                        )
                    )
                }
                assertEquals(HttpStatusCode.BadRequest, parResp.status)
                assertEquals(
                    "invalid_client_attestation",
                    Json.parseToJsonElement(parResp.bodyAsText()).jsonObject["error"]!!.jsonPrimitive.content,
                )
            } finally {
                strictApp.close()
            }
        }

        // 2. Permissive mode accepts valid PoP from untrusted wallet, rejects forged PoP.
        testApplication {
            val untrustedWallet = createFakeWallet("rogue", clock.current)
            val devApp = createSimpleIssuerApp(
                storage = EphemeralStorage(clock = clock),
                issuerBaseUrl = TEST_BASE_URL,
                allowUntrustedWallets = true,
                clock = clock,
            )
            try {
                application { configureSimpleIssuer(devApp) }
                val ch = Json.parseToJsonElement(client.post("/challenge").bodyAsText())
                    .jsonObject["attestation_challenge"]!!.jsonPrimitive.content
                val wrongPopKey = Crypto.createEcPrivateKey(EcCurve.P256)
                val badPopResp = client.post("/par") {
                    contentType(ContentType.Application.FormUrlEncoded)
                    header("OAuth-Client-Attestation", untrustedWallet.walletAttestationJwt(clock.current))
                    header(
                        "OAuth-Client-Attestation-PoP",
                        untrustedWallet.walletAttestationPopJwt(TEST_BASE_URL, ch, clock.current, overrideKey = wrongPopKey),
                    )
                    header("DPoP", untrustedWallet.dpopJwt("POST", "$TEST_BASE_URL/par", clock.current))
                    setBody(
                        formEncode(
                            mapOf(
                                "client_id" to untrustedWallet.clientId,
                                "response_type" to "code",
                                "scope" to SampleConfigIds.MDL,
                                "redirect_uri" to "https://wallet.example.com/cb",
                                "code_challenge" to pkceChallenge("a".repeat(43)),
                                "code_challenge_method" to "S256",
                            )
                        )
                    )
                }
                assertEquals(HttpStatusCode.BadRequest, badPopResp.status)
                assertEquals(
                    "invalid_client_attestation",
                    Json.parseToJsonElement(badPopResp.bodyAsText()).jsonObject["error"]!!.jsonPrimitive.content,
                )

                val (tok, _) = issueAuthCodeTokens(client, untrustedWallet, clock, SampleConfigIds.MDL)
                assertTrue(tok.isNotEmpty())
            } finally {
                devApp.close()
            }
        }
    }

    @Test
    fun csrfXssDuplicateParamsAndOversizedBodyRejected() = testApplication {
        ensureBouncyCastleProviderRegistered()
        val clock = FixedTestClock(Instant.fromEpochSeconds(1_760_000_000L))
        val wallet = createFakeWallet("secwallet", clock.current)
        val app = createSimpleIssuerApp(
            storage = EphemeralStorage(clock = clock),
            issuerBaseUrl = TEST_BASE_URL,
            allowUntrustedWallets = true,
            clock = clock,
        )
        try {
            application { configureSimpleIssuer(app) }

            // 1. Missing/invalid CSRF returns 403 on all state-changing forms.
            for (path in listOf("/offer", "/revoke", "/authorize")) {
                val missing = client.post(path) {
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody("configuration_id=mDL")
                }
                assertEquals(HttpStatusCode.Forbidden, missing.status, "Missing CSRF on $path")

                val invalid = client.post(path) {
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody("csrf=not-a-valid-token&configuration_id=mDL")
                }
                assertEquals(HttpStatusCode.Forbidden, invalid.status, "Invalid CSRF on $path")
            }

            // 2. HTML escaping on custom given_name/family_name rendered on /.
            val (accessToken, _) = issueAuthCodeTokens(
                client = client,
                wallet = wallet,
                clock = clock,
                scope = SampleConfigIds.MDL,
                givenNameOverride = "<script>alert(1)</script>",
                familyNameOverride = "\"OnLoad\" & Co",
            )
            fetchCredential(client, wallet, clock, accessToken, SampleConfigIds.MDL)
            val homeHtml = client.get("/").bodyAsText()
            assertFalse(homeHtml.contains("<script>alert(1)</script>"), "Raw script tag leaked into HTML")
            assertTrue(homeHtml.contains("&lt;script&gt;alert(1)&lt;/script&gt;"), "Expected escaped script tag")
            assertTrue(homeHtml.contains("&quot;OnLoad&quot; &amp; Co"), "Expected escaped quotes and ampersand")

            // 3. Duplicate form parameter returns 400.
            val csrf = extractCsrf(homeHtml)
            val dupResp = client.post("/offer") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(
                    formEncode(
                        listOf(
                            "csrf" to csrf,
                            "configuration_id" to SampleConfigIds.MDL,
                            "configuration_id" to SampleConfigIds.EU_PID_SDJWT,
                        )
                    )
                )
            }
            assertEquals(HttpStatusCode.BadRequest, dupResp.status)

            // 4. Oversized form body (> 64 KiB) returns 413.
            val tooBig = "csrf=$csrf&pad=${"x".repeat(70 * 1024)}"
            val bigResp = client.post("/offer") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(tooBig)
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, bigResp.status)

            // 5. Malformed percent-encoding returns 400.
            val malformedResp = client.post("/offer") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody("csrf=abc&holder_id=%ZZ")
            }
            assertEquals(HttpStatusCode.BadRequest, malformedResp.status)

            // 6. Cross-scope CSRF replay: home CSRF token is rejected on POST /authorize.
            val ch = Json.parseToJsonElement(client.post("/challenge").bodyAsText())
                .jsonObject["attestation_challenge"]!!.jsonPrimitive.content
            val parResp = client.post("/par") {
                contentType(ContentType.Application.FormUrlEncoded)
                header("OAuth-Client-Attestation", wallet.walletAttestationJwt(clock.current))
                header("OAuth-Client-Attestation-PoP", wallet.walletAttestationPopJwt(TEST_BASE_URL, ch, clock.current))
                header("DPoP", wallet.dpopJwt("POST", "$TEST_BASE_URL/par", clock.current))
                setBody(
                    formEncode(
                        mapOf(
                            "client_id" to wallet.clientId,
                            "response_type" to "code",
                            "scope" to SampleConfigIds.MDL,
                            "redirect_uri" to "https://wallet.example.com/cb",
                            "code_challenge" to pkceChallenge("s".repeat(43)),
                            "code_challenge_method" to "S256",
                        )
                    )
                )
            }
            assertEquals(HttpStatusCode.Created, parResp.status)
            val reqUri = Json.parseToJsonElement(parResp.bodyAsText())
                .jsonObject["request_uri"]!!.jsonPrimitive.content
            val crossScopeResp = client.post("/authorize") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(
                    formEncode(
                        mapOf(
                            "csrf" to csrf,
                            "request_uri" to reqUri,
                            "decision" to "approve",
                        )
                    )
                )
            }
            assertEquals(HttpStatusCode.Forbidden, crossScopeResp.status)

            // 7. Subpath ISSUER_BASE_URL is rejected since SimpleIssuer mounts at root.
            assertFailsWith<IllegalArgumentException> {
                createSimpleIssuerApp(
                    storage = EphemeralStorage(clock = clock),
                    issuerBaseUrl = "https://example.com/subpath",
                    allowUntrustedWallets = true,
                    clock = clock,
                )
            }

            // 8. POST /authorize with decision=deny and omitted decision redirect with access_denied.
            val noRedirectClient = client.config { followRedirects = false }
            for (decisionParam in listOf("deny", null)) {
                val chDeny = Json.parseToJsonElement(client.post("/challenge").bodyAsText())
                    .jsonObject["attestation_challenge"]!!.jsonPrimitive.content
                val parDeny = client.post("/par") {
                    contentType(ContentType.Application.FormUrlEncoded)
                    header("OAuth-Client-Attestation", wallet.walletAttestationJwt(clock.current))
                    header("OAuth-Client-Attestation-PoP", wallet.walletAttestationPopJwt(TEST_BASE_URL, chDeny, clock.current))
                    header("DPoP", wallet.dpopJwt("POST", "$TEST_BASE_URL/par", clock.current))
                    setBody(
                        formEncode(
                            mapOf(
                                "client_id" to wallet.clientId,
                                "response_type" to "code",
                                "scope" to SampleConfigIds.MDL,
                                "redirect_uri" to "https://wallet.example.com/cb",
                                "code_challenge" to pkceChallenge("d".repeat(43)),
                                "code_challenge_method" to "S256",
                                "state" to "deny-state",
                            )
                        )
                    )
                }
                assertEquals(HttpStatusCode.Created, parDeny.status)
                val denyReqUri = Json.parseToJsonElement(parDeny.bodyAsText())
                    .jsonObject["request_uri"]!!.jsonPrimitive.content
                val denyGet = client.get("/authorize?request_uri=${URLEncoder.encode(denyReqUri, StandardCharsets.UTF_8)}")
                val denyCsrf = extractCsrf(denyGet.bodyAsText())
                val denyParams = buildMap {
                    put("csrf", denyCsrf)
                    put("request_uri", denyReqUri)
                    if (decisionParam != null) put("decision", decisionParam)
                }
                val denyPost = noRedirectClient.post("/authorize") {
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody(formEncode(denyParams))
                }
                assertEquals(HttpStatusCode.Found, denyPost.status)
                val denyQuery = parseQuery(assertNotNull(denyPost.headers[HttpHeaders.Location]))
                assertEquals("access_denied", denyQuery["error"])
                assertEquals("deny-state", denyQuery["state"])
            }

            // 9. POST /revoke rejects malformed record_id (400) and unknown record_id (404).
            val badRevokeResp = client.post("/revoke") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(formEncode(mapOf("csrf" to csrf, "record_id" to "bad!")))
            }
            assertEquals(HttpStatusCode.BadRequest, badRevokeResp.status)

            val missingRevokeResp = client.post("/revoke") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(formEncode(mapOf("csrf" to csrf, "record_id" to "AbCdEfGhIjKlMnOp")))
            }
            assertEquals(HttpStatusCode.NotFound, missingRevokeResp.status)

            // 10. GET /authorize rejects mismatched client_id query param and omits CSP form-action.
            val chClient = Json.parseToJsonElement(client.post("/challenge").bodyAsText())
                .jsonObject["attestation_challenge"]!!.jsonPrimitive.content
            val parClient = client.post("/par") {
                contentType(ContentType.Application.FormUrlEncoded)
                header("OAuth-Client-Attestation", wallet.walletAttestationJwt(clock.current))
                header("OAuth-Client-Attestation-PoP", wallet.walletAttestationPopJwt(TEST_BASE_URL, chClient, clock.current))
                header("DPoP", wallet.dpopJwt("POST", "$TEST_BASE_URL/par", clock.current))
                setBody(
                    formEncode(
                        mapOf(
                            "client_id" to wallet.clientId,
                            "response_type" to "code",
                            "scope" to SampleConfigIds.MDL,
                            "redirect_uri" to "https://wallet.example.com/cb",
                            "code_challenge" to pkceChallenge("c".repeat(43)),
                            "code_challenge_method" to "S256",
                        )
                    )
                )
            }
            assertEquals(HttpStatusCode.Created, parClient.status)
            val clientReqUri = Json.parseToJsonElement(parClient.bodyAsText())
                .jsonObject["request_uri"]!!.jsonPrimitive.content
            val mismatchedResp = client.get(
                "/authorize?request_uri=${URLEncoder.encode(clientReqUri, StandardCharsets.UTF_8)}&client_id=wrong-client"
            )
            assertEquals(HttpStatusCode.BadRequest, mismatchedResp.status)
            val authGetOk = client.get(
                "/authorize?request_uri=${URLEncoder.encode(clientReqUri, StandardCharsets.UTF_8)}&client_id=${URLEncoder.encode(wallet.clientId, StandardCharsets.UTF_8)}"
            )
            assertEquals(HttpStatusCode.OK, authGetOk.status)
            val authGetCsp = assertNotNull(authGetOk.headers["Content-Security-Policy"])
            assertFalse(authGetCsp.contains("form-action"), "CSP on GET /authorize must omit form-action")
            assertTrue(authGetCsp.contains("default-src 'self'"))
            assertTrue(authGetCsp.contains("frame-ancestors 'none'"))
            assertTrue(authGetCsp.contains("object-src 'none'"))
            assertTrue(authGetCsp.contains("base-uri 'self'"))
            assertEquals("no-store", authGetOk.headers[HttpHeaders.CacheControl])
            val authPostResp = noRedirectClient.post("/authorize") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(
                    formEncode(
                        mapOf(
                            "csrf" to extractCsrf(authGetOk.bodyAsText()),
                            "request_uri" to clientReqUri,
                            "decision" to "approve",
                        )
                    )
                )
            }
            assertEquals(HttpStatusCode.Found, authPostResp.status)
            val authPostCsp = assertNotNull(authPostResp.headers["Content-Security-Policy"])
            assertFalse(authPostCsp.contains("form-action"), "CSP on POST /authorize must omit form-action")
            assertTrue(authPostCsp.contains("default-src 'self'"))
            assertEquals("no-store", authPostResp.headers[HttpHeaders.CacheControl])
        } finally {
            app.close()
        }
    }

    @Test
    fun multipazOpenId4VciClientAuthCodeFlowEndToEnd() = testApplication {
        ensureBouncyCastleProviderRegistered()
        val httpsBaseUrl = "https://issuer.example.com"
        val now = Instant.fromEpochSeconds(kotlin.time.Clock.System.now().epochSeconds)
        val app = createSimpleIssuerApp(
            storage = EphemeralStorage(clock = kotlin.time.Clock.System),
            issuerBaseUrl = httpsBaseUrl,
            allowUntrustedWallets = true,
            clock = kotlin.time.Clock.System,
        )
        try {
            externalServices {
                hosts(httpsBaseUrl) {
                    configureSimpleIssuer(app)
                }
            }
            val iacaCert = app.iacaKey.certChain.certificates.first()
            val homeHtml = client.get("$httpsBaseUrl/").bodyAsText()
            val offerLinks = Regex("""href="(openid-credential-offer://[^"]+)"""").findAll(homeHtml)
                .map { unescapeHtml(it.groupValues[1]) }
                .toList()
            assertEquals(2, offerLinks.size, "Expected mDL and EU PID Auth Code offer links on /")

            val attPriv = Crypto.createEcPrivateKey(EcCurve.P256)
            val attCert = buildX509Cert(
                publicKey = attPriv.publicKey,
                signingKey = AsymmetricKey.anonymous(attPriv, Algorithm.ESP256),
                serialNumber = ASN1Integer.fromRandom(128),
                subject = X500Name.fromName("CN=E2E Wallet,O=Test,C=US"),
                issuer = X500Name.fromName("CN=E2E Wallet,O=Test,C=US"),
                validFrom = now - 1.days,
                validUntil = now + 365.days,
            ) {
                includeSubjectKeyIdentifier()
                setKeyUsage(setOf(X509KeyUsage.DIGITAL_SIGNATURE))
            }
            val clientAssertionPriv = Crypto.createEcPrivateKey(EcCurve.P256)
            val walletBackend = OpenID4VCILocalBackend(
                clientAssertionKey = AsymmetricKey.anonymous(clientAssertionPriv, Algorithm.ESP256),
                attestationKey = AsymmetricKey.X509CertifiedExplicit(
                    X509CertChain(listOf(attCert)),
                    attPriv,
                    Algorithm.ESP256,
                ),
                clientId = "https://wallet.example.com/e2e",
                walletName = "E2E Test Wallet",
                walletLink = "https://wallet.example.com",
            )
            val clientPreferences = OpenID4VCIClientPreferences(
                clientId = walletBackend.clientId,
                redirectUrl = "https://wallet.example.com/cb",
                locales = listOf("en-US"),
                signingAlgorithms = listOf(Algorithm.ESP256, Algorithm.ES256),
            )
            val secureArea = SoftwareSecureArea.create(EphemeralStorage())
            val secureAreaProvider = SecureAreaProvider(Dispatchers.Default) { secureArea }
            val testHttpClient = client
            val backendEnv = object : BackendEnvironment {
                override fun <T : Any> getInterface(clazz: KClass<T>): T? =
                    when (clazz) {
                        HttpClient::class -> clazz.cast(testHttpClient)
                        OpenID4VCIBackend::class -> clazz.cast(walletBackend)
                        OpenID4VCIClientPreferences::class -> clazz.cast(clientPreferences)
                        SecureAreaProvider::class -> clazz.cast(secureAreaProvider)
                        else -> null
                    }
            }
            val noRedirectClient = client.config { followRedirects = false }

            withContext(backendEnv) {
                for ((idx, offerUri) in offerLinks.withIndex()) {
                    val provClient = OpenID4VCI.createClientFromOffer(offerUri, clientPreferences)
                    val challenges = provClient.getAuthorizationChallenges()
                    assertEquals(1, challenges.size)
                    val oauth = assertIs<AuthorizationChallenge.OAuth>(challenges.first())
                    assertTrue(
                        oauth.url.startsWith("$httpsBaseUrl/authorize?"),
                        "Expected /authorize URL, got ${oauth.url}",
                    )
                    val authGet = testHttpClient.get(oauth.url)
                    assertEquals(HttpStatusCode.OK, authGet.status, authGet.bodyAsText())
                    val authGetCsp = assertNotNull(authGet.headers["Content-Security-Policy"])
                    assertFalse(authGetCsp.contains("form-action"), "GET /authorize CSP must omit form-action")
                    val authHtml = authGet.bodyAsText()
                    val csrf = extractCsrf(authHtml)
                    val reqUri = parseQuery(oauth.url).getValue("request_uri")

                    val authPost = noRedirectClient.post("$httpsBaseUrl/authorize") {
                        contentType(ContentType.Application.FormUrlEncoded)
                        setBody(
                            formEncode(
                                mapOf(
                                    "csrf" to csrf,
                                    "request_uri" to reqUri,
                                    "decision" to "approve",
                                    "holder_id" to if (idx == 0) "erika" else "max",
                                )
                            )
                        )
                    }
                    assertEquals(HttpStatusCode.Found, authPost.status)
                    val authPostCsp = assertNotNull(authPost.headers["Content-Security-Policy"])
                    assertFalse(authPostCsp.contains("form-action"), "POST /authorize CSP must omit form-action")
                    val redirectLocation = assertNotNull(authPost.headers[HttpHeaders.Location])
                    assertTrue(redirectLocation.startsWith("https://wallet.example.com/cb?"))

                    provClient.authorize(
                        AuthorizationResponse.OAuth(
                            id = oauth.id,
                            parameterizedRedirectUrl = redirectLocation,
                        )
                    )
                    val cNonce = provClient.getKeyBindingChallenge()
                    assertTrue(cNonce.isNotEmpty())
                    val keyInfo = secureArea.createKey(alias = null, createKeySettings = CreateKeySettings())
                    val credentials = provClient.obtainCredentials(
                        KeyBindingInfo.Attestation(
                            listOf(CredentialKeyAttestation("cred-$idx", keyInfo.attestation))
                        )
                    )
                    assertEquals(1, credentials.certifications.size)
                    val rawCred = credentials.certifications.first().issuerData
                    assertTrue(rawCred.size > 0)
                    if (idx == 0) {
                        val issuerSigned = Cbor.decode(rawCred)
                        val coseSign1 = CoseSign1.fromDataItem(issuerSigned["issuerAuth"])
                        val dsChain = X509CertChain.fromDataItem(
                            coseSign1.unprotectedHeaders[CoseNumberLabel(Cose.COSE_LABEL_X5CHAIN)]!!
                        )
                        X509CertChain(dsChain.certificates + iacaCert).validate(validateAt = now)
                        val mso = MobileSecurityObject.fromDataItem(Cbor.decode(coseSign1.payload!!).asTaggedEncodedCbor)
                        assertIs<RevocationStatus.IdentifierList>(mso.revocationStatus)
                    } else {
                        val sdJwt = SdJwt.fromCompactSerialization(rawCred.toByteArray().decodeToString())
                        val pidChain = X509CertChain.fromX5c(assertNotNull(sdJwt.jwtHeader["x5c"]))
                        X509CertChain(pidChain.certificates + iacaCert).validate(validateAt = now)
                        val claims = sdJwt.verify(pidChain.certificates.first().ecPublicKey)
                        assertEquals(SampleConfigIds.EU_PID_VCT, claims["vct"]!!.jsonPrimitive.content)
                    }
                }
            }

            val updatedHome = client.get("$httpsBaseUrl/").bodyAsText()
            assertTrue(updatedHome.contains("Erika Mustermann"))
            assertTrue(updatedHome.contains("Max Mustermann"))
        } finally {
            app.close()
        }
    }

    @Test
    fun resolveClientIpRejectsSpoofedMultiHeaderXForwardedFor() {
        val trusted = setOf("10.0.0.1", "10.0.0.2")
        // Untrusted direct peer cannot spoof via X-Forwarded-For.
        assertEquals(
            "198.51.100.9",
            resolveClientIp("198.51.100.9", listOf("203.0.113.7"), trusted),
        )
        // Single comma-separated header from trusted proxy walks right-to-left past trusted hops.
        assertEquals(
            "203.0.113.5",
            resolveClientIp("10.0.0.1", listOf("1.2.3.4, 203.0.113.5, 10.0.0.2"), trusted),
        )
        // Separate repeated X-Forwarded-For headers (client spoof first, proxy append second).
        assertEquals(
            "203.0.113.5",
            resolveClientIp("10.0.0.1", listOf("1.2.3.4", "203.0.113.5"), trusted),
        )
        // If every hop is trusted, fall back to remoteHost.
        assertEquals(
            "10.0.0.1",
            resolveClientIp("10.0.0.1", listOf("10.0.0.2", "10.0.0.1"), trusted),
        )
    }

    @Test
    fun mintCredentialsFailsClosedWhenSessionMissingOrRevoked() = testApplication {
        ensureBouncyCastleProviderRegistered()
        val clock = FixedTestClock(Instant.fromEpochSeconds(1_760_000_000L))
        val app = createSimpleIssuerApp(
            storage = EphemeralStorage(clock = clock),
            issuerBaseUrl = TEST_BASE_URL,
            allowUntrustedWallets = true,
            clock = clock,
        )
        try {
            val minter = SampleCredentialMinter(
                issuerBaseUrl = TEST_BASE_URL,
                dsSigningKey = app.dsKey,
                statusListStore = app.statusListStore,
                statusListService = app.statusListService,
                identifierListStore = app.identifierListStore,
                identifierListService = app.identifierListService,
                issuedRecordStore = app.issuedRecordStore,
                sessionStore = app.sessionStore,
            )
            val mdlConfig = sampleCredentialConfigurations(TEST_BASE_URL)
                .first { it.configurationId == SampleConfigIds.MDL }
            val holderKey = Crypto.createEcPrivateKey(EcCurve.P256)
            val iacaCert = app.iacaKey.certChain.certificates.first()
            val bothAppData = buildJsonObject {
                put("holder_id", "erika")
                put("use_status_list", true)
                put("use_identifier_list", true)
            }

            // 1. Missing session (never stored or evicted/expired concurrently during minting).
            val missingSession = IssuanceSession(
                id = "missing-session-id",
                flowType = IssuanceSession.FLOW_AUTH_CODE,
                configurationId = SampleConfigIds.MDL,
                scope = SampleConfigIds.MDL,
                applicationData = bothAppData,
                expiresAtEpochSeconds = (clock.current + 1.hours).epochSeconds,
            )
            val missingErr = assertFailsWith<OpenId4VciException> {
                minter.mintCredentials(
                    CredentialMintRequest(
                        session = missingSession,
                        configuration = mdlConfig,
                        proofPolicy = ProofPolicy(),
                        authenticationKeys = listOf(holderKey.publicKey),
                        startCredentialIndex = 0L,
                        isRefresh = false,
                        clientIp = "127.0.0.1",
                        now = clock.current,
                    )
                )
            }
            assertEquals(401, missingErr.statusCode)
            assertEquals("invalid_token", missingErr.error)
            assertTrue(app.issuedRecordStore.listAll().isEmpty())

            // 2. Revoked session stored in sessionStore.
            val storedSession = app.sessionStore.createSession { id ->
                IssuanceSession(
                    id = id,
                    flowType = IssuanceSession.FLOW_AUTH_CODE,
                    configurationId = SampleConfigIds.MDL,
                    scope = SampleConfigIds.MDL,
                    applicationData = bothAppData,
                    expiresAtEpochSeconds = (clock.current + 1.hours).epochSeconds,
                )
            }
            app.sessionStore.revokeSession(storedSession.id)
            val revokedErr = assertFailsWith<OpenId4VciException> {
                minter.mintCredentials(
                    CredentialMintRequest(
                        session = storedSession,
                        configuration = mdlConfig,
                        proofPolicy = ProofPolicy(),
                        authenticationKeys = listOf(holderKey.publicKey),
                        startCredentialIndex = 0L,
                        isRefresh = false,
                        clientIp = "127.0.0.1",
                        now = clock.current,
                    )
                )
            }
            assertEquals(401, revokedErr.statusCode)
            assertEquals("invalid_token", revokedErr.error)
            assertTrue(app.issuedRecordStore.listAll().isEmpty())

            // Both allocated status-list slots must have been revoked (bit == 1) on rollback.
            val listIds = app.statusListStore.listStatusListIdsForGroup(SampleConfigIds.STATUS_GROUP_DEFAULT)
            assertEquals(1, listIds.size)
            val snap = assertNotNull(app.statusListStore.getStatusListSnapshot(listIds.first()))
            assertEquals(2, snap.revokedIndices.size)
            application { configureSimpleIssuer(app) }
            val listResp = client.get("/status-list/${listIds.first()}")
            assertEquals(HttpStatusCode.OK, listResp.status)
            val bits = CompressedStatusList.fromCwt(
                ByteString(listResp.bodyAsBytes()),
                trustedRootCert = iacaCert,
                atTime = clock.current,
            ).decompress()
            for (idx in snap.revokedIndices) {
                assertEquals(1, bits[idx], "Expected rolled-back slot $idx to be revoked")
            }

            // Both allocated identifier-list entries must also have been revoked on rollback.
            val idListIds = app.identifierListStore.listIdentifierListIdsForGroup(SampleConfigIds.STATUS_GROUP_DEFAULT)
            assertEquals(1, idListIds.size)
            val idSnap = assertNotNull(app.identifierListStore.getIdentifierListSnapshot(idListIds.first()))
            assertEquals(2, idSnap.revokedIdentifiers.size)
            val idResp = client.get("/identifier-list/${idListIds.first()}")
            assertEquals(HttpStatusCode.OK, idResp.status)
            val revokedList = IdentifierList.fromCwt(
                ByteString(idResp.bodyAsBytes()),
                trustedRootCert = iacaCert,
                atTime = clock.current,
            )
            for (revId in idSnap.revokedIdentifiers) {
                assertTrue(revokedList.contains(revId), "Expected rolled-back identifier to be revoked")
            }
        } finally {
            app.close()
        }
    }

    @OptIn(InternalAPI::class)
    private fun createBridgeChecker(serverClient: HttpClient): CachingRevocationChecker {
        val engine = object : HttpClientEngineBase("simple-issuer-bridge") {
            override val config: HttpClientEngineConfig = HttpClientEngineConfig()
            override val supportedCapabilities: Set<HttpClientEngineCapability<*>> = setOf(HttpTimeoutCapability)

            override suspend fun execute(data: HttpRequestData): HttpResponseData {
                val context = callContext()
                val path = URI(data.url.toString()).rawPath
                val resp = serverClient.get(path) {
                    data.headers[HttpHeaders.Accept]?.let { header(HttpHeaders.Accept, it) }
                    data.headers[HttpHeaders.IfNoneMatch]?.let { header(HttpHeaders.IfNoneMatch, it) }
                }
                val headerMap = mutableListOf<Pair<String, List<String>>>()
                resp.headers[HttpHeaders.ContentType]?.let { headerMap.add(HttpHeaders.ContentType to listOf(it)) }
                resp.headers[HttpHeaders.ETag]?.let { headerMap.add(HttpHeaders.ETag to listOf(it)) }
                resp.headers[HttpHeaders.LastModified]?.let { headerMap.add(HttpHeaders.LastModified to listOf(it)) }
                val bodyBytes = resp.bodyAsBytes()
                return HttpResponseData(
                    statusCode = resp.status,
                    requestTime = GMTDate(),
                    headers = headersOf(*headerMap.toTypedArray()),
                    version = HttpProtocolVersion.HTTP_1_1,
                    body = if (bodyBytes.isEmpty()) ByteReadChannel.Empty else ByteReadChannel(bodyBytes),
                    callContext = context,
                )
            }
        }
        return CachingRevocationChecker(
            storage = EphemeralStorage(),
            httpClient = HttpClient(engine),
        )
    }

    @Test
    fun revocationOptionsModesAndValidationOnOfferAndAuthorize() = testApplication {
        ensureBouncyCastleProviderRegistered()
        val clock = FixedTestClock(Instant.fromEpochSeconds(1_760_000_000L))
        val wallet = createFakeWallet("modeswallet", clock.current)
        val app = createSimpleIssuerApp(
            storage = EphemeralStorage(clock = clock),
            issuerBaseUrl = TEST_BASE_URL,
            allowUntrustedWallets = true,
            clock = clock,
        )
        try {
            application { configureSimpleIssuer(app) }
            val iacaCert = app.iacaKey.certChain.certificates.first()
            val checker = createBridgeChecker(client)
            val homeCsrf = extractCsrf(client.get("/").bodyAsText())

            suspend fun issuePreAuthMdl(useStatus: Boolean, useId: Boolean): RevocationStatus? {
                val params = buildMap {
                    put("csrf", homeCsrf)
                    put("configuration_id", SampleConfigIds.MDL)
                    put("holder_id", "erika")
                    put("revocation_options_submitted", "1")
                    if (useStatus) put("use_status_list", "1")
                    if (useId) put("use_identifier_list", "1")
                }
                val offerResp = client.post("/offer") {
                    contentType(ContentType.Application.FormUrlEncoded)
                    setBody(formEncode(params))
                }
                assertEquals(HttpStatusCode.OK, offerResp.status)
                val offerJson = Json.parseToJsonElement(extractOfferJson(offerResp.bodyAsText())).jsonObject
                val preAuthCode = offerJson["grants"]!!.jsonObject[OpenId4VciServer.PRE_AUTHORIZED_GRANT_TYPE]!!
                    .jsonObject["pre-authorized_code"]!!.jsonPrimitive.content
                val ch = Json.parseToJsonElement(client.post("/challenge").bodyAsText())
                    .jsonObject["attestation_challenge"]!!.jsonPrimitive.content
                val tokResp = client.post("/token") {
                    contentType(ContentType.Application.FormUrlEncoded)
                    header("OAuth-Client-Attestation", wallet.walletAttestationJwt(clock.current))
                    header("OAuth-Client-Attestation-PoP", wallet.walletAttestationPopJwt(TEST_BASE_URL, ch, clock.current))
                    header("DPoP", wallet.dpopJwt("POST", "$TEST_BASE_URL/token", clock.current))
                    setBody(
                        formEncode(
                            mapOf(
                                "grant_type" to OpenId4VciServer.PRE_AUTHORIZED_GRANT_TYPE,
                                "pre-authorized_code" to preAuthCode,
                            )
                        )
                    )
                }
                assertEquals(HttpStatusCode.OK, tokResp.status, tokResp.bodyAsText())
                val accessToken = Json.parseToJsonElement(tokResp.bodyAsText())
                    .jsonObject["access_token"]!!.jsonPrimitive.content
                val mdlB64 = fetchCredential(client, wallet, clock, accessToken, SampleConfigIds.MDL)
                val issuerSigned = Cbor.decode(mdlB64.fromBase64Url())
                val coseSign1 = CoseSign1.fromDataItem(issuerSigned["issuerAuth"])
                return MobileSecurityObject.fromDataItem(Cbor.decode(coseSign1.payload!!).asTaggedEncodedCbor).revocationStatus
            }

            // 1. NONE mode -> null revocationStatus, table shows None/Unrevocable, POST /revoke returns 400 without revoking session.
            assertNull(issuePreAuthMdl(useStatus = false, useId = false))
            val noneRecord = app.issuedRecordStore.listAll().single()
            assertNull(noneRecord.statusListId)
            assertNull(noneRecord.identifierListId)
            val homeWithNone = client.get("/").bodyAsText()
            assertTrue(homeWithNone.contains("None"))
            assertTrue(homeWithNone.contains("Unrevocable"))
            val badRevoke = client.post("/revoke") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(formEncode(mapOf("csrf" to homeCsrf, "record_id" to noneRecord.id)))
            }
            assertEquals(HttpStatusCode.BadRequest, badRevoke.status)
            assertFalse(assertNotNull(app.sessionStore.getSession(noneRecord.sessionId)).revoked)

            // 2. STATUS_LIST only.
            assertIs<RevocationStatus.StatusList>(issuePreAuthMdl(useStatus = true, useId = false))

            // 3. IDENTIFIER_LIST only (also verify CachingRevocationChecker transitions VALID -> INVALID on revoke).
            val idOnly = assertIs<RevocationStatus.IdentifierList>(issuePreAuthMdl(useStatus = false, useId = true))
            assertEquals(
                RevocationCheckState.VALID,
                checker.check(idOnly, iacaCert, onlyTrusted = true, atTime = clock.current).state,
            )
            val idRecord = app.issuedRecordStore.listAll().first { it.statusListId == null && it.identifierListId != null }
            val okRevoke = client.post("/revoke") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(formEncode(mapOf("csrf" to homeCsrf, "record_id" to idRecord.id)))
            }
            assertEquals(HttpStatusCode.OK, okRevoke.status)
            assertEquals(
                RevocationCheckState.INVALID,
                checker.check(idOnly, iacaCert, onlyTrusted = true, atTime = clock.current, bypassCache = false).state,
            )

            // 4. BOTH (Combined).
            assertIs<RevocationStatus.Combined>(issuePreAuthMdl(useStatus = true, useId = true))

            // 5. POST /offer rejects use_identifier_list=1 for eu_pid_sdjwt with 400.
            val badOffer = client.post("/offer") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(
                    formEncode(
                        mapOf(
                            "csrf" to homeCsrf,
                            "configuration_id" to SampleConfigIds.EU_PID_SDJWT,
                            "holder_id" to "erika",
                            "revocation_options_submitted" to "1",
                            "use_identifier_list" to "1",
                        )
                    )
                )
            }
            assertEquals(HttpStatusCode.BadRequest, badOffer.status)

            // 6. POST /authorize rejects use_identifier_list=1 for eu_pid_sdjwt with 400.
            val ch = Json.parseToJsonElement(client.post("/challenge").bodyAsText())
                .jsonObject["attestation_challenge"]!!.jsonPrimitive.content
            val parResp = client.post("/par") {
                contentType(ContentType.Application.FormUrlEncoded)
                header("OAuth-Client-Attestation", wallet.walletAttestationJwt(clock.current))
                header("OAuth-Client-Attestation-PoP", wallet.walletAttestationPopJwt(TEST_BASE_URL, ch, clock.current))
                header("DPoP", wallet.dpopJwt("POST", "$TEST_BASE_URL/par", clock.current))
                setBody(
                    formEncode(
                        mapOf(
                            "client_id" to wallet.clientId,
                            "response_type" to "code",
                            "scope" to SampleConfigIds.EU_PID_SDJWT,
                            "redirect_uri" to "https://wallet.example.com/cb",
                            "code_challenge" to pkceChallenge("e".repeat(43)),
                            "code_challenge_method" to "S256",
                        )
                    )
                )
            }
            assertEquals(HttpStatusCode.Created, parResp.status)
            val reqUri = Json.parseToJsonElement(parResp.bodyAsText())
                .jsonObject["request_uri"]!!.jsonPrimitive.content
            val authGet = client.get("/authorize?request_uri=${URLEncoder.encode(reqUri, StandardCharsets.UTF_8)}")
            val authHtml = authGet.bodyAsText()
            assertTrue(authHtml.contains("ISO mdoc only"), "Expected disabled note on SD-JWT /authorize page")
            val badAuth = client.post("/authorize") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody(
                    formEncode(
                        mapOf(
                            "csrf" to extractCsrf(authHtml),
                            "request_uri" to reqUri,
                            "decision" to "approve",
                            "holder_id" to "erika",
                            "revocation_options_submitted" to "1",
                            "use_identifier_list" to "1",
                        )
                    )
                )
            }
            assertEquals(HttpStatusCode.BadRequest, badAuth.status)
        } finally {
            app.close()
        }
    }
}
