package org.multipaz.samples.simpleissuer

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.server.application.pluginOrNull
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.origin
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveStream
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.multipaz.asn1.ASN1Integer
import org.multipaz.crypto.Algorithm
import org.multipaz.crypto.AsymmetricKey
import org.multipaz.crypto.Crypto
import org.multipaz.crypto.EcCurve
import org.multipaz.crypto.Pkcs12
import org.multipaz.crypto.X500Name
import org.multipaz.crypto.X509CertChain
import org.multipaz.issuer.identifierlist.IdentifierListService
import org.multipaz.issuer.identifierlist.IdentifierListSigner
import org.multipaz.issuer.identifierlist.StorageIdentifierListStore
import org.multipaz.issuer.ktor.IdentifierListKtorConfig
import org.multipaz.issuer.ktor.OpenId4VciKtorConfig
import org.multipaz.issuer.ktor.StatusListKtorConfig
import org.multipaz.issuer.ktor.configureIdentifierLists
import org.multipaz.issuer.ktor.configureOpenId4Vci
import org.multipaz.issuer.ktor.configureStatusLists
import org.multipaz.issuer.openid4vci.IssuanceSessionStore
import org.multipaz.issuer.openid4vci.IssuerDisplayMetadata
import org.multipaz.issuer.openid4vci.IssuerNonceStore
import org.multipaz.issuer.openid4vci.OpaqueTokenCipher
import org.multipaz.issuer.openid4vci.OpenId4VciException
import org.multipaz.issuer.openid4vci.OpenId4VciServer
import org.multipaz.issuer.openid4vci.PermissiveWalletTrustVerifier
import org.multipaz.issuer.openid4vci.PreAuthorizedOfferRequest
import org.multipaz.issuer.openid4vci.PreAuthorizedTxCodeSpec
import org.multipaz.issuer.openid4vci.WalletTrustVerifier
import org.multipaz.issuer.openid4vci.X509WalletTrustVerifier
import org.multipaz.issuer.statuslist.StatusListService
import org.multipaz.issuer.statuslist.StatusListSigner
import org.multipaz.issuer.statuslist.StorageStatusListStore
import org.multipaz.mdoc.util.MdocUtil
import org.multipaz.provisioning.CredentialFormat
import org.multipaz.storage.Storage
import org.multipaz.storage.StorageTableSpec
import org.multipaz.storage.jdbc.JdbcStorage
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions
import java.security.Security
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

private const val CSRF_PURPOSE_TAG: Byte = 20
private const val MAX_FORM_BODY_BYTES = 64 * 1024
private val SAFE_RECORD_ID_REGEX = Regex("^[A-Za-z0-9_-]{8,64}$")

private val ALLOWED_ASSETS = mapOf(
    "logo.png" to ContentType.Image.PNG,
    "card-mdl.jpg" to ContentType.Image.JPEG,
    "card-pid-sd-jwt.jpg" to ContentType.Image.JPEG,
    "offer-form.js" to ContentType.Application.JavaScript,
)

private val KEYS_TABLE_SPEC = StorageTableSpec(
    name = "sample_issuer_keys",
    supportPartitions = false,
    supportExpiration = false,
)

private const val CONTENT_SECURITY_POLICY =
    "default-src 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; " +
        "frame-ancestors 'none'; object-src 'none'; base-uri 'self'; form-action 'self'"

// /authorize redirects via 302 from a POST form back to the wallet's redirect_uri (cross-origin
// https:// App Link or custom scheme). CSP3 applies form-action across redirect chains, so omit
// form-action on /authorize only.
private const val AUTHORIZE_CONTENT_SECURITY_POLICY =
    "default-src 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; " +
        "frame-ancestors 'none'; object-src 'none'; base-uri 'self'"

/**
 * Runtime dependencies assembled for SimpleIssuer (shared between [main] and `SimpleIssuerTest`).
 */
class SimpleIssuerApp(
    val issuerBaseUrl: String,
    val allowUntrustedWallets: Boolean,
    val iacaKey: AsymmetricKey.X509CertifiedExplicit,
    val dsKey: AsymmetricKey.X509CertifiedExplicit,
    val tokenCipher: OpaqueTokenCipher,
    val sessionStore: IssuanceSessionStore,
    val statusListStore: StorageStatusListStore,
    val statusListService: StatusListService,
    val identifierListStore: StorageIdentifierListStore,
    val identifierListService: IdentifierListService,
    val issuedRecordStore: IssuedRecordStore,
    val server: OpenId4VciServer,
    val trustedProxies: Set<String> = emptySet(),
) : AutoCloseable {
    override fun close() {
        runCatching { dsKey.privateKey.close() }
        runCatching { iacaKey.privateKey.close() }
        runCatching { tokenCipher.close() }
    }
}

internal fun ensureBouncyCastleProviderRegistered() {
    if (Security.getProviders().firstOrNull()?.name != BouncyCastleProvider.PROVIDER_NAME) {
        Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
        Security.insertProviderAt(BouncyCastleProvider(), 1)
    }
}

private fun validateBaseUrl(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    val uri = URI(trimmed)
    val scheme = uri.scheme?.lowercase()
    require(scheme == "http" || scheme == "https") { "ISSUER_BASE_URL must use http or https" }
    require(!uri.host.isNullOrBlank()) { "ISSUER_BASE_URL must include a host" }
    require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) {
        "ISSUER_BASE_URL must not include userinfo, query, or fragment"
    }
    require(uri.rawPath.isNullOrEmpty() || uri.rawPath == "/") {
        "ISSUER_BASE_URL must not include a path prefix (SimpleIssuer mounts at root)"
    }
    return trimmed
}

private fun parseTrustedProxies(raw: String?): Set<String> =
    raw?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet().orEmpty()

internal fun resolveClientIp(
    remoteHost: String,
    xForwardedForValues: List<String>,
    trustedProxies: Set<String>,
): String {
    if (remoteHost !in trustedProxies || xForwardedForValues.isEmpty()) {
        return remoteHost
    }
    val hops = xForwardedForValues
        .flatMap { it.split(',') }
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    return hops.lastOrNull { it !in trustedProxies } ?: remoteHost
}

/**
 * Generates or reloads explicit P-384 IACA and P-256 DS keys persisted as PKCS#12 in [storage].
 *
 * In production, replace this with your CA or HSM-backed signing key.
 */
suspend fun loadOrCreateIacaAndDsKeys(
    storage: Storage,
    issuerBaseUrl: String,
    clock: Clock = Clock.System,
): Pair<AsymmetricKey.X509CertifiedExplicit, AsymmetricKey.X509CertifiedExplicit> {
    val table = storage.getTable(KEYS_TABLE_SPEC)
    val now = clock.now()

    val existingIaca = table.get("iaca_p384")
    val iacaKey = if (existingIaca != null) {
        val p12 = Pkcs12.fromDer(existingIaca, passphrase = null)
        AsymmetricKey.X509CertifiedExplicit(p12.certChain, p12.privateKey, Algorithm.ESP384)
    } else {
        val priv = Crypto.createEcPrivateKey(EcCurve.P384)
        val cert = MdocUtil.generateIacaCertificate(
            iacaKey = AsymmetricKey.anonymous(priv, Algorithm.ESP384),
            subject = X500Name.fromName("CN=Multipaz SimpleIssuer IACA,O=Multipaz,C=US"),
            serial = ASN1Integer.fromRandom(128),
            validFrom = now - 1.days,
            validUntil = now + 3650.days,
            issuerAltNameUrl = issuerBaseUrl,
        )
        val chain = X509CertChain(listOf(cert))
        table.insert(key = "iaca_p384", data = Pkcs12(priv, chain).toDer(passphrase = null))
        AsymmetricKey.X509CertifiedExplicit(chain, priv, Algorithm.ESP384)
    }

    val existingDs = table.get("ds_p256")
    val dsKey = if (existingDs != null) {
        val p12 = Pkcs12.fromDer(existingDs, passphrase = null)
        val cert = p12.certChain.certificates.first()
        val matchesIaca = p12.certChain.certificates.lastOrNull() == iacaKey.certChain.certificates.first()
        if (matchesIaca && (cert.validityNotAfter - now) > 30.days) {
            AsymmetricKey.X509CertifiedExplicit(p12.certChain, p12.privateKey, Algorithm.ESP256)
        } else {
            p12.privateKey.close()
            generateAndPersistDs(table, iacaKey, now, replace = true)
        }
    } else {
        generateAndPersistDs(table, iacaKey, now, replace = false)
    }
    return iacaKey to dsKey
}

private suspend fun generateAndPersistDs(
    table: org.multipaz.storage.StorageTable,
    iacaKey: AsymmetricKey.X509CertifiedExplicit,
    now: kotlin.time.Instant,
    replace: Boolean,
): AsymmetricKey.X509CertifiedExplicit {
    val priv = Crypto.createEcPrivateKey(EcCurve.P256)
    val cert = MdocUtil.generateDsCertificate(
        iacaKey = iacaKey,
        dsKey = priv.publicKey,
        subject = X500Name.fromName("CN=Multipaz SimpleIssuer DS,O=Multipaz,C=US"),
        serial = ASN1Integer.fromRandom(128),
        validFrom = now - 1.days,
        validUntil = now + 365.days,
    )
    val chain = X509CertChain(listOf(cert, iacaKey.certChain.certificates.first()))
    val encoded = Pkcs12(priv, chain).toDer(passphrase = null)
    if (replace) table.update(key = "ds_p256", data = encoded) else table.insert(key = "ds_p256", data = encoded)
    return AsymmetricKey.X509CertifiedExplicit(chain, priv, Algorithm.ESP256)
}

suspend fun createSimpleIssuerApp(
    storage: Storage,
    issuerBaseUrl: String,
    allowUntrustedWallets: Boolean,
    trustedProxies: Set<String> = emptySet(),
    clock: Clock = Clock.System,
): SimpleIssuerApp {
    val normalizedBase = validateBaseUrl(issuerBaseUrl)
    val (iacaKey, dsKey) = loadOrCreateIacaAndDsKeys(storage, normalizedBase, clock)
    val tokenCipher = OpaqueTokenCipher.loadOrCreate(storage, clock = clock)
    val sessionStore = IssuanceSessionStore.create(storage, clock = clock)
    val nonceStore = IssuerNonceStore(clock = clock)
    val identifierListStore = StorageIdentifierListStore.create(storage, clock = clock)
    val identifierListService = IdentifierListService(
        baseUrl = normalizedBase,
        signer = IdentifierListSigner { groupKey ->
            require(groupKey == SampleConfigIds.STATUS_GROUP_DEFAULT) {
                "Unknown identifier list group '$groupKey'"
            }
            dsKey
        },
        store = identifierListStore,
        clock = clock,
        aggregationUriProvider = { groupKey -> "$normalizedBase/status-list/aggregation/$groupKey" },
    )
    val statusListStore = StorageStatusListStore.create(storage, clock = clock)
    val statusListService = StatusListService(
        baseUrl = normalizedBase,
        signer = StatusListSigner { groupKey ->
            require(groupKey == SampleConfigIds.STATUS_GROUP_DEFAULT) {
                "Unknown status list group '$groupKey'"
            }
            dsKey
        },
        store = statusListStore,
        clock = clock,
        extraListUrisProvider = { groupKey -> identifierListService.listIdentifierListUrisForGroup(groupKey) },
    )
    val issuedRecordStore = IssuedRecordStore.create(
        storage = storage,
        statusListStore = statusListStore,
        identifierListStore = identifierListStore,
        sessionStore = sessionStore,
        clock = clock,
    )
    val walletVerifier: WalletTrustVerifier = if (allowUntrustedWallets) {
        PermissiveWalletTrustVerifier()
    } else {
        val rawJson = loadResourceBytes("/trusted_wallets.json").decodeToString()
        X509WalletTrustVerifier.fromJson(rawJson)
    }
    val minter = SampleCredentialMinter(
        issuerBaseUrl = normalizedBase,
        dsSigningKey = dsKey,
        statusListStore = statusListStore,
        statusListService = statusListService,
        identifierListStore = identifierListStore,
        identifierListService = identifierListService,
        issuedRecordStore = issuedRecordStore,
        sessionStore = sessionStore,
    )
    val server = OpenId4VciServer(
        issuerBaseUrl = normalizedBase,
        display = listOf(
            IssuerDisplayMetadata(
                name = "Multipaz SimpleIssuer",
                locale = "en-US",
                logoUri = "$normalizedBase/assets/logo.png",
            )
        ),
        configurations = sampleCredentialConfigurations(normalizedBase),
        walletTrustVerifier = walletVerifier,
        credentialMinter = minter,
        tokenCipher = tokenCipher,
        sessionStore = sessionStore,
        nonceStore = nonceStore,
        clock = clock,
    )
    return SimpleIssuerApp(
        issuerBaseUrl = normalizedBase,
        allowUntrustedWallets = allowUntrustedWallets,
        iacaKey = iacaKey,
        dsKey = dsKey,
        tokenCipher = tokenCipher,
        sessionStore = sessionStore,
        statusListStore = statusListStore,
        statusListService = statusListService,
        identifierListStore = identifierListStore,
        identifierListService = identifierListService,
        issuedRecordStore = issuedRecordStore,
        server = server,
        trustedProxies = trustedProxies,
    )
}

private val SecurityHeaders = createApplicationPlugin("SimpleIssuerSecurityHeaders") {
    onCall { call ->
        call.response.headers.append("X-Content-Type-Options", "nosniff")
        call.response.headers.append("X-Frame-Options", "DENY")
        call.response.headers.append("Referrer-Policy", "no-referrer")
        val path = call.request.path()
        call.response.headers.append(
            "Content-Security-Policy",
            if (path == "/authorize") AUTHORIZE_CONTENT_SECURITY_POLICY else CONTENT_SECURITY_POLICY,
        )
        if (path == "/authorize" || path == "/offer" || path == "/revoke") {
            call.response.headers.append(HttpHeaders.CacheControl, "no-store")
            call.response.headers.append(HttpHeaders.Pragma, "no-cache")
        }
    }
}

private class FormBodyException(val status: HttpStatusCode, override val message: String) : RuntimeException(message)

private suspend fun readBoundedForm(call: ApplicationCall): Map<String, String> {
    val contentLength = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    if (contentLength != null) {
        if (contentLength < 0L) throw FormBodyException(HttpStatusCode.BadRequest, "Invalid Content-Length header")
        if (contentLength > MAX_FORM_BODY_BYTES.toLong()) {
            throw FormBodyException(HttpStatusCode.PayloadTooLarge, "Request body too large")
        }
    }
    val rawBytes = withContext(Dispatchers.IO) {
        call.receiveStream().use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                if (out.size().toLong() + read.toLong() > MAX_FORM_BODY_BYTES.toLong()) {
                    throw FormBodyException(HttpStatusCode.PayloadTooLarge, "Request body too large")
                }
                out.write(buf, 0, read)
            }
            out.toByteArray()
        }
    }
    val text = rawBytes.decodeToString()
    val result = linkedMapOf<String, String>()
    if (text.isNotEmpty()) {
        for (pair in text.split('&')) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            val key = try {
                if (idx >= 0) URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8)
                else URLDecoder.decode(pair, StandardCharsets.UTF_8)
            } catch (_: IllegalArgumentException) {
                throw FormBodyException(HttpStatusCode.BadRequest, "Malformed form encoding")
            }
            val value = try {
                if (idx >= 0) URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8) else ""
            } catch (_: IllegalArgumentException) {
                throw FormBodyException(HttpStatusCode.BadRequest, "Malformed form encoding")
            }
            if (key in result) {
                throw FormBodyException(HttpStatusCode.BadRequest, "Duplicate form parameter '$key'")
            }
            result[key] = value
        }
    }
    return result
}

private fun parseRevocationSelection(form: Map<String, String>, isMdoc: Boolean): Pair<Boolean, Boolean> {
    val explicit = "revocation_options_submitted" in form ||
        "use_status_list" in form ||
        "use_identifier_list" in form
    val useStatusList = if (explicit) form["use_status_list"] == "1" else !isMdoc
    val useIdentifierList = if (explicit) form["use_identifier_list"] == "1" else isMdoc
    if (!isMdoc && useIdentifierList) {
        throw FormBodyException(
            HttpStatusCode.BadRequest,
            "Identifier list revocation is only supported for ISO mdoc credentials.",
        )
    }
    return useStatusList to useIdentifierList
}

private fun formatRevocationNotice(revoked: IssuedCredentialRecord): String {
    val parts = buildList {
        if (revoked.statusListId != null && revoked.statusListIndex != null) {
            add("${revoked.statusListId}#${revoked.statusListIndex}")
        }
        if (revoked.identifierListId != null && !revoked.identifierListIdentifierHex.isNullOrBlank()) {
            val shortHex = if (revoked.identifierListIdentifierHex.length > 12) {
                "${revoked.identifierListIdentifierHex.take(12)}..."
            } else {
                revoked.identifierListIdentifierHex
            }
            add("${revoked.identifierListId} ($shortHex)")
        }
    }
    val detail = if (parts.isNotEmpty()) " (${parts.joinToString(", ")})" else ""
    return "Revoked ${revoked.configurationId} for ${revoked.holderName}$detail."
}

private suspend fun SimpleIssuerApp.issueCsrfToken(scope: String): String =
    tokenCipher.encrypt(CSRF_PURPOSE_TAG, "csrf:$scope", 2.hours)

private suspend fun SimpleIssuerApp.verifyCsrfToken(token: String?, expectedScope: String): Boolean {
    if (token.isNullOrBlank()) return false
    return try {
        tokenCipher.decrypt(CSRF_PURPOSE_TAG, token) == "csrf:$expectedScope"
    } catch (_: IllegalArgumentException) {
        false
    }
}

fun Application.configureSimpleIssuer(app: SimpleIssuerApp) {
    if (pluginOrNull(CallLogging) == null) {
        install(CallLogging) {
            format { call ->
                val path = call.request.path()
                // Strip query strings on /authorize so request_uri tokens are never logged.
                val target = if (path == "/authorize") path else call.request.uri
                "${call.response.status()}: ${call.request.httpMethod.value} - $target"
            }
        }
    }
    if (pluginOrNull(SecurityHeaders) == null) {
        install(SecurityHeaders)
    }

    val basePath = URI(app.server.normalizedIssuerBaseUrl).rawPath.orEmpty().trimEnd('/')
    val ipResolver: (ApplicationCall) -> String = { call ->
        resolveClientIp(
            remoteHost = call.request.origin.remoteHost,
            xForwardedForValues = call.request.headers.getAll("X-Forwarded-For").orEmpty(),
            trustedProxies = app.trustedProxies,
        )
    }

    routing {
        configureOpenId4Vci(
            server = app.server,
            config = OpenId4VciKtorConfig(clientIpResolver = ipResolver),
        )
        configureStatusLists(
            service = app.statusListService,
            basePath = basePath,
            config = StatusListKtorConfig(
                clientIpResolver = ipResolver,
                groupKeyValidator = { it == SampleConfigIds.STATUS_GROUP_DEFAULT },
            ),
        )
        configureIdentifierLists(
            service = app.identifierListService,
            basePath = basePath,
            config = IdentifierListKtorConfig(
                clientIpResolver = ipResolver,
                groupKeyValidator = { it == SampleConfigIds.STATUS_GROUP_DEFAULT },
            ),
        )

        get("/iaca.pem") {
            call.response.header(HttpHeaders.CacheControl, "no-cache")
            call.respondText(
                app.iacaKey.certChain.certificates.first().toPem(),
                ContentType("application", "x-pem-file"),
                HttpStatusCode.OK,
            )
        }

        get("/assets/{name}") {
            val name = call.parameters["name"].orEmpty()
            val contentType = ALLOWED_ASSETS[name]
            if (contentType == null) {
                call.respondText("Asset not found", ContentType.Text.Plain, HttpStatusCode.NotFound)
                return@get
            }
            call.respondBytes(loadResourceBytes("/assets/$name"), contentType, HttpStatusCode.OK)
        }

        get("/") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val html = renderHomePage(
                issuerBaseUrl = app.issuerBaseUrl,
                credentialIssuerMetadataUrl = app.server.credentialIssuerMetadataUrl,
                oauthMetadataUrl = app.server.oauthAuthorizationServerMetadataUrl,
                allowUntrustedWallets = app.allowUntrustedWallets,
                csrfToken = app.issueCsrfToken("home"),
                records = app.issuedRecordStore.listAll(),
            )
            call.respondText(html, ContentType.Text.Html, HttpStatusCode.OK)
        }

        post("/offer") {
            try {
                val form = readBoundedForm(call)
                if (!app.verifyCsrfToken(form["csrf"], "home")) {
                    call.respondText(
                        renderErrorPage("Forbidden", "Invalid or expired form token. Reload and try again."),
                        ContentType.Text.Html,
                        HttpStatusCode.Forbidden,
                    )
                    return@post
                }
                val configId = form["configuration_id"].orEmpty()
                if (configId != SampleConfigIds.MDL && configId != SampleConfigIds.EU_PID_SDJWT) {
                    call.respondText(
                        renderErrorPage("Bad Request", "Unknown credential type."),
                        ContentType.Text.Html,
                        HttpStatusCode.BadRequest,
                    )
                    return@post
                }
                val holder = DEMO_HOLDERS_BY_ID[form["holder_id"].orEmpty()] ?: DEMO_HOLDERS.first()
                val isMdoc = configId == SampleConfigIds.MDL
                val (useStatusList, useIdentifierList) = parseRevocationSelection(form, isMdoc)
                val txSpec = if (form["require_pin"] == "1") {
                    PreAuthorizedTxCodeSpec(numeric = true, length = 4, description = "4-digit PIN")
                } else {
                    null
                }
                val offer = app.server.createPreAuthorizedOffer(
                    PreAuthorizedOfferRequest(
                        configurationId = configId,
                        applicationData = buildJsonObject {
                            put("holder_id", holder.id)
                            put("use_status_list", useStatusList)
                            put("use_identifier_list", useIdentifierList)
                        },
                        txCodeSpec = txSpec,
                    )
                )
                val html = renderHomePage(
                    issuerBaseUrl = app.issuerBaseUrl,
                    credentialIssuerMetadataUrl = app.server.credentialIssuerMetadataUrl,
                    oauthMetadataUrl = app.server.oauthAuthorizationServerMetadataUrl,
                    allowUntrustedWallets = app.allowUntrustedWallets,
                    csrfToken = app.issueCsrfToken("home"),
                    records = app.issuedRecordStore.listAll(),
                    latestOffer = offer,
                )
                call.respondText(html, ContentType.Text.Html, HttpStatusCode.OK)
            } catch (e: FormBodyException) {
                call.respondText(renderErrorPage("Request Error", e.message), ContentType.Text.Html, e.status)
            } catch (e: OpenId4VciException) {
                call.respondText(
                    renderErrorPage("Offer Error", e.errorDescription),
                    ContentType.Text.Html,
                    HttpStatusCode.fromValue(e.statusCode),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                call.application.log.error("Error handling POST /offer", e)
                call.respondText(
                    renderErrorPage("Server Error", "Failed to create offer."),
                    ContentType.Text.Html,
                    HttpStatusCode.InternalServerError,
                )
            }
        }

        post("/revoke") {
            try {
                val form = readBoundedForm(call)
                if (!app.verifyCsrfToken(form["csrf"], "home")) {
                    call.respondText(
                        renderErrorPage("Forbidden", "Invalid or expired form token. Reload and try again."),
                        ContentType.Text.Html,
                        HttpStatusCode.Forbidden,
                    )
                    return@post
                }
                val recordId = form["record_id"].orEmpty()
                if (!SAFE_RECORD_ID_REGEX.matches(recordId)) {
                    call.respondText(
                        renderErrorPage("Bad Request", "Invalid credential record ID."),
                        ContentType.Text.Html,
                        HttpStatusCode.BadRequest,
                    )
                    return@post
                }
                val revoked = app.issuedRecordStore.revoke(recordId)
                val html = renderHomePage(
                    issuerBaseUrl = app.issuerBaseUrl,
                    credentialIssuerMetadataUrl = app.server.credentialIssuerMetadataUrl,
                    oauthMetadataUrl = app.server.oauthAuthorizationServerMetadataUrl,
                    allowUntrustedWallets = app.allowUntrustedWallets,
                    csrfToken = app.issueCsrfToken("home"),
                    records = app.issuedRecordStore.listAll(),
                    notice = formatRevocationNotice(revoked),
                )
                call.respondText(html, ContentType.Text.Html, HttpStatusCode.OK)
            } catch (e: FormBodyException) {
                call.respondText(renderErrorPage("Request Error", e.message), ContentType.Text.Html, e.status)
            } catch (e: IssuedRecordNotRevocableException) {
                call.respondText(
                    renderErrorPage("Bad Request", e.message ?: "Credential cannot be revoked individually."),
                    ContentType.Text.Html,
                    HttpStatusCode.BadRequest,
                )
            } catch (_: IssuedRecordNotFoundException) {
                call.respondText(
                    renderErrorPage("Not Found", "Issued credential not found."),
                    ContentType.Text.Html,
                    HttpStatusCode.NotFound,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                call.application.log.error("Error handling POST /revoke", e)
                call.respondText(
                    renderErrorPage("Server Error", "Failed to revoke credential."),
                    ContentType.Text.Html,
                    HttpStatusCode.InternalServerError,
                )
            }
        }

        get("/authorize") {
            val requestUri = call.request.queryParameters["request_uri"].orEmpty()
            val clientIdParam = call.request.queryParameters["client_id"]
            try {
                val pending = app.server.getPendingAuthorization(requestUri)
                if (clientIdParam != null && clientIdParam != pending.session.clientId) {
                    call.respondText(
                        renderErrorPage("Authorization Error", "Mismatched client_id for authorization request"),
                        ContentType.Text.Html,
                        HttpStatusCode.BadRequest,
                    )
                    return@get
                }
                call.respondText(
                    renderAuthorizePage(pending, app.issueCsrfToken("authorize:${pending.requestUri}")),
                    ContentType.Text.Html,
                    HttpStatusCode.OK,
                )
            } catch (e: OpenId4VciException) {
                call.respondText(
                    renderErrorPage("Authorization Error", e.errorDescription),
                    ContentType.Text.Html,
                    HttpStatusCode.fromValue(e.statusCode),
                )
            }
        }

        post("/authorize") {
            try {
                val form = readBoundedForm(call)
                val requestUri = form["request_uri"].orEmpty()
                if (!app.verifyCsrfToken(form["csrf"], "authorize:$requestUri")) {
                    call.respondText(
                        renderErrorPage("Forbidden", "Invalid or expired form token. Reload and try again."),
                        ContentType.Text.Html,
                        HttpStatusCode.Forbidden,
                    )
                    return@post
                }
                val decision = form["decision"].orEmpty()
                val redirectUrl = if (decision == "approve") {
                    val pending = app.server.getPendingAuthorization(requestUri)
                    val isMdoc = pending.configuration.format is CredentialFormat.Mdoc
                    val (useStatusList, useIdentifierList) = parseRevocationSelection(form, isMdoc)
                    val holder = DEMO_HOLDERS_BY_ID[form["holder_id"].orEmpty()] ?: DEMO_HOLDERS.first()
                    val givenName = sanitizeDisplayValue(form["given_name"], holder.givenName)
                    val familyName = sanitizeDisplayValue(form["family_name"], holder.familyName)
                    app.server.approveAuthorization(
                        requestUri = requestUri,
                        applicationData = buildJsonObject {
                            put("holder_id", holder.id)
                            put("given_name", givenName)
                            put("family_name", familyName)
                            put("use_status_list", useStatusList)
                            put("use_identifier_list", useIdentifierList)
                        },
                    )
                } else {
                    app.server.denyAuthorization(requestUri)
                }
                call.respondRedirect(redirectUrl, permanent = false)
            } catch (e: FormBodyException) {
                call.respondText(renderErrorPage("Request Error", e.message), ContentType.Text.Html, e.status)
            } catch (e: OpenId4VciException) {
                call.respondText(
                    renderErrorPage("Authorization Error", e.errorDescription),
                    ContentType.Text.Html,
                    HttpStatusCode.fromValue(e.statusCode),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                call.application.log.error("Error handling POST /authorize", e)
                call.respondText(
                    renderErrorPage("Server Error", "Failed to process authorization decision."),
                    ContentType.Text.Html,
                    HttpStatusCode.InternalServerError,
                )
            }
        }
    }
}

private fun openDatabase(dataDir: String): JdbcStorage {
    val dirPath = Paths.get(dataDir).toAbsolutePath().normalize()
    Files.createDirectories(dirPath)
    runCatching {
        Files.setPosixFilePermissions(dirPath, PosixFilePermissions.fromString("rwx------"))
    }
    val dbPath = dirPath.resolve("simple-issuer.db")
    val ownerOnly = PosixFilePermissions.fromString("rw-------")
    if (!Files.exists(dbPath)) {
        runCatching {
            Files.createFile(dbPath, PosixFilePermissions.asFileAttribute(ownerOnly))
        }
    } else {
        runCatching {
            Files.setPosixFilePermissions(dbPath, ownerOnly)
        }
    }
    val storage = JdbcStorage(
        jdbc = "jdbc:sqlite:$dbPath",
    )
    runCatching {
        if (Files.exists(dbPath)) {
            Files.setPosixFilePermissions(dbPath, ownerOnly)
        }
    }
    return storage
}

fun main() {
    ensureBouncyCastleProviderRegistered()
    val host = System.getenv("HOST")?.trim()?.takeIf { it.isNotEmpty() } ?: "127.0.0.1"
    val portRaw = System.getenv("PORT")?.trim()?.takeIf { it.isNotEmpty() }
    val port = if (portRaw == null) {
        8080
    } else {
        portRaw.toIntOrNull()?.takeIf { it in 1..65535 }
            ?: error("Invalid PORT '$portRaw' (expected integer in 1..65535)")
    }
    val issuerBaseUrl = validateBaseUrl(
        System.getenv("ISSUER_BASE_URL")?.takeIf { it.isNotBlank() } ?: "http://localhost:$port"
    )
    val dataDir = System.getenv("DATA_DIR")?.trim()?.takeIf { it.isNotEmpty() } ?: "./data"
    val allowUntrustedWallets = System.getenv("ALLOW_UNTRUSTED_WALLETS")?.trim()?.equals("true", ignoreCase = true) == true
    val trustedProxies = parseTrustedProxies(System.getenv("TRUSTED_PROXIES"))

    if (allowUntrustedWallets) {
        println("==================================================================")
        println("WARNING: ALLOW_UNTRUSTED_WALLETS=true")
        println("Using PermissiveWalletTrustVerifier — dev/test ONLY, NEVER prod!")
        println("==================================================================")
    }
    if (issuerBaseUrl.startsWith("http://", ignoreCase = true)) {
        println("NOTE: Running over HTTP ($issuerBaseUrl). Multipaz wallets require HTTPS.")
        println("Tip: run ./run-with-tunnel.sh for an instant HTTPS tunnel on your laptop.")
    }

    val app = runBlocking {
        val storage = openDatabase(dataDir)
        createSimpleIssuerApp(
            storage = storage,
            issuerBaseUrl = issuerBaseUrl,
            allowUntrustedWallets = allowUntrustedWallets,
            trustedProxies = trustedProxies,
        )
    }
    Runtime.getRuntime().addShutdownHook(Thread { app.close() })

    println("Starting Multipaz SimpleIssuer at $issuerBaseUrl (listening on $host:$port)...")
    embeddedServer(Netty, host = host, port = port) {
        configureSimpleIssuer(app)
    }.start(wait = true)
}
