package org.multipaz.samples.simpleissuer

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.multipaz.cbor.Bstr
import org.multipaz.cbor.Cbor
import org.multipaz.cbor.RawCbor
import org.multipaz.cbor.Simple
import org.multipaz.cbor.Tagged
import org.multipaz.cbor.Tstr
import org.multipaz.cbor.buildCborMap
import org.multipaz.cbor.toDataItem
import org.multipaz.cbor.toDataItemFullDate
import org.multipaz.cose.Cose
import org.multipaz.cose.CoseLabel
import org.multipaz.cose.CoseNumberLabel
import org.multipaz.crypto.Algorithm
import org.multipaz.crypto.AsymmetricKey
import org.multipaz.crypto.Crypto
import org.multipaz.crypto.PublicKey
import org.multipaz.crypto.X509CertChain
import org.multipaz.documenttype.knowntypes.DrivingLicense
import org.multipaz.issuer.identifierlist.IdentifierAllocationRequest
import org.multipaz.issuer.identifierlist.IdentifierListEntry
import org.multipaz.issuer.identifierlist.IdentifierListService
import org.multipaz.issuer.identifierlist.IdentifierListStore
import org.multipaz.issuer.openid4vci.CredentialMintRequest
import org.multipaz.issuer.openid4vci.CredentialMintResult
import org.multipaz.issuer.openid4vci.IssuanceSessionStore
import org.multipaz.issuer.openid4vci.OpenId4VciCredentialConfiguration
import org.multipaz.issuer.openid4vci.OpenId4VciCredentialMinter
import org.multipaz.issuer.openid4vci.OpenId4VciException
import org.multipaz.issuer.statuslist.StatusListService
import org.multipaz.issuer.statuslist.StatusListSlot
import org.multipaz.issuer.statuslist.StatusListStore
import org.multipaz.issuer.statuslist.StatusListTokenFormat
import org.multipaz.issuer.statuslist.StatusSlotAllocationRequest
import org.multipaz.mdoc.issuersigned.IssuerNamespaces
import org.multipaz.mdoc.issuersigned.buildIssuerNamespaces
import org.multipaz.mdoc.mso.MobileSecurityObject
import org.multipaz.provisioning.CredentialFormat
import org.multipaz.revocation.RevocationStatus
import org.multipaz.sdjwt.SdJwt
import org.multipaz.storage.Storage
import org.multipaz.storage.StorageTable
import org.multipaz.storage.StorageTableSpec
import org.multipaz.util.fromHex
import org.multipaz.util.toBase64Url
import org.multipaz.util.toHex
import kotlinx.datetime.LocalDate
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * Sample credential configuration identifiers exposed by SimpleIssuer.
 */
object SampleConfigIds {
    const val MDL = "mDL"
    const val EU_PID_SDJWT = "eu_pid_sdjwt"
    const val EU_PID_VCT = "urn:eudi:pid:1"
    const val STATUS_GROUP_DEFAULT = "default"
}

/**
 * Built-in synthetic identity used for demo issuance.
 */
data class DemoHolder(
    val id: String,
    val displayName: String,
    val familyName: String,
    val givenName: String,
    val birthDate: LocalDate,
    val portraitResource: String,
    val issuingAuthority: String,
    val issuingCountry: String,
    val nationality: String,
    val residentCity: String,
)

val DEMO_HOLDERS: List<DemoHolder> = listOf(
    DemoHolder(
        id = "erika",
        displayName = "Erika Mustermann",
        familyName = "Mustermann",
        givenName = "Erika",
        birthDate = LocalDate.parse("1983-08-12"),
        portraitResource = "/assets/portrait-erika.jpg",
        issuingAuthority = "Republic of Utopia",
        issuingCountry = "UT",
        nationality = "UT",
        residentCity = "Utopia City",
    ),
    DemoHolder(
        id = "max",
        displayName = "Max Mustermann",
        familyName = "Mustermann",
        givenName = "Max",
        birthDate = LocalDate.parse("1990-04-03"),
        portraitResource = "/assets/portrait-max.jpg",
        issuingAuthority = "Republic of Utopia",
        issuingCountry = "UT",
        nationality = "UT",
        residentCity = "Utopia City",
    ),
)

val DEMO_HOLDERS_BY_ID: Map<String, DemoHolder> = DEMO_HOLDERS.associateBy { it.id }

fun loadResourceBytes(path: String): ByteArray =
    SampleCredentialMinter::class.java.getResourceAsStream(path)?.use { it.readAllBytes() }
        ?: error("Missing bundled resource: $path")

fun sampleCredentialConfigurations(issuerBaseUrl: String): List<OpenId4VciCredentialConfiguration> {
    val base = issuerBaseUrl.trimEnd('/')
    return listOf(
        OpenId4VciCredentialConfiguration(
            configurationId = SampleConfigIds.MDL,
            scope = SampleConfigIds.MDL,
            format = CredentialFormat.Mdoc(DrivingLicense.MDL_DOCTYPE),
            displayName = "Mobile Driver's License",
            displayLocale = "en-US",
            logoUri = "$base/assets/card-mdl.jpg",
            supportsKeyless = false,
            credentialSigningAlgValues = listOf(JsonPrimitive(-7)),
        ),
        OpenId4VciCredentialConfiguration(
            configurationId = SampleConfigIds.EU_PID_SDJWT,
            scope = SampleConfigIds.EU_PID_SDJWT,
            format = CredentialFormat.SdJwt(SampleConfigIds.EU_PID_VCT),
            displayName = "EU Personal ID (SD-JWT VC)",
            displayLocale = "en-US",
            logoUri = "$base/assets/card-pid-sd-jwt.jpg",
            supportsKeyless = false,
            credentialSigningAlgValues = listOf(JsonPrimitive("ES256")),
        ),
    )
}

@Serializable
data class IssuedCredentialRecord(
    val id: String,
    @SerialName("session_id") val sessionId: String,
    @SerialName("configuration_id") val configurationId: String,
    @SerialName("holder_name") val holderName: String,
    @SerialName("status_list_id") val statusListId: String? = null,
    @SerialName("status_list_index") val statusListIndex: Int? = null,
    @SerialName("identifier_list_id") val identifierListId: String? = null,
    @SerialName("identifier_list_identifier_hex") val identifierListIdentifierHex: String? = null,
    @SerialName("issued_at_epoch_seconds") val issuedAtEpochSeconds: Long,
    @SerialName("expires_at_epoch_seconds") val expiresAtEpochSeconds: Long,
    @SerialName("revoked_at_epoch_seconds") val revokedAtEpochSeconds: Long? = null,
)

class IssuedRecordNotFoundException(message: String) : NoSuchElementException(message)

class IssuedRecordNotRevocableException(message: String) : IllegalArgumentException(message)

class SessionRevokedDuringMintException(message: String) : IllegalStateException(message)

/**
 * Minimal SQLite-backed store listing issued credentials on `/` and coordinating permanent
 * one-way revocation with `:multipaz-issuer`'s [StatusListStore], [IdentifierListStore], and
 * [IssuanceSessionStore].
 */
class IssuedRecordStore private constructor(
    private val table: StorageTable,
    private val statusListStore: StatusListStore,
    private val identifierListStore: IdentifierListStore,
    private val sessionStore: IssuanceSessionStore,
    private val clock: Clock,
    private val random: Random,
    private val records: MutableMap<String, IssuedCredentialRecord>,
) {
    private val mutex = Mutex()

    suspend fun recordBatch(
        entries: List<IssuedCredentialRecord>,
        isSessionRevoked: suspend () -> Boolean,
    ) = mutex.withLock {
        if (entries.isEmpty()) return@withLock
        if (isSessionRevoked()) {
            val statusSlots = entries.mapNotNull { entry ->
                val listId = entry.statusListId
                val index = entry.statusListIndex
                if (listId != null && index != null) StatusListSlot(listId, index) else null
            }
            if (statusSlots.isNotEmpty()) {
                statusListStore.revokeSlots(statusSlots)
            }
            val idEntries = entries.mapNotNull { entry ->
                val listId = entry.identifierListId
                val hex = entry.identifierListIdentifierHex
                if (listId != null && !hex.isNullOrBlank()) {
                    IdentifierListEntry(listId, hex.fromHex())
                } else {
                    null
                }
            }
            if (idEntries.isNotEmpty()) {
                identifierListStore.revokeIdentifiers(idEntries)
            }
            throw SessionRevokedDuringMintException("Issuance session was revoked or missing while minting")
        }
        for (entry in entries) {
            val bytes = ByteString(json.encodeToString(IssuedCredentialRecord.serializer(), entry).encodeToByteArray())
            table.insert(key = entry.id, data = bytes)
            records[entry.id] = entry
        }
    }

    suspend fun listAll(): List<IssuedCredentialRecord> = mutex.withLock {
        records.values.sortedWith(
            compareByDescending<IssuedCredentialRecord> { it.issuedAtEpochSeconds }.thenBy { it.id }
        )
    }

    suspend fun revoke(recordId: String): IssuedCredentialRecord {
        val sessionId = mutex.withLock {
            val current = records[recordId] ?: throw IssuedRecordNotFoundException("Record '$recordId' not found")
            val hasStatus = current.statusListId != null && current.statusListIndex != null
            val hasId = current.identifierListId != null && !current.identifierListIdentifierHex.isNullOrBlank()
            if (!hasStatus && !hasId) {
                throw IssuedRecordNotRevocableException(
                    "Record '$recordId' was issued without a revocation list and cannot be revoked individually"
                )
            }
            current.sessionId
        }
        // Revoke session first to close the mint-vs-revoke race window.
        sessionStore.revokeSession(sessionId)
        return mutex.withLock {
            val current = records[recordId] ?: throw IssuedRecordNotFoundException("Record '$recordId' not found")
            val statusSlot = if (current.statusListId != null && current.statusListIndex != null) {
                StatusListSlot(current.statusListId, current.statusListIndex)
            } else {
                null
            }
            val idEntry = if (current.identifierListId != null && !current.identifierListIdentifierHex.isNullOrBlank()) {
                IdentifierListEntry(current.identifierListId, current.identifierListIdentifierHex.fromHex())
            } else {
                null
            }
            if (statusSlot == null && idEntry == null) {
                throw IssuedRecordNotRevocableException(
                    "Record '$recordId' was issued without a revocation list and cannot be revoked individually"
                )
            }
            if (current.revokedAtEpochSeconds != null) {
                return@withLock current
            }
            if (statusSlot != null) {
                statusListStore.revokeSlots(listOf(statusSlot))
            }
            if (idEntry != null) {
                identifierListStore.revokeIdentifiers(listOf(idEntry))
            }
            val updated = current.copy(revokedAtEpochSeconds = clock.now().epochSeconds)
            val bytes = ByteString(json.encodeToString(IssuedCredentialRecord.serializer(), updated).encodeToByteArray())
            table.update(key = updated.id, data = bytes)
            records[updated.id] = updated
            updated
        }
    }

    fun newRecordId(): String = ByteString(random.nextBytes(12)).toBase64Url()

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val tableSpecs = ConcurrentHashMap<String, StorageTableSpec>()

        private fun specFor(name: String): StorageTableSpec =
            tableSpecs.computeIfAbsent(name) {
                StorageTableSpec(name = it, supportPartitions = false, supportExpiration = false)
            }

        suspend fun create(
            storage: Storage,
            statusListStore: StatusListStore,
            identifierListStore: IdentifierListStore,
            sessionStore: IssuanceSessionStore,
            tableName: String = "sample_issued_credentials",
            clock: Clock = Clock.System,
            random: Random = Crypto.secureRandom,
        ): IssuedRecordStore {
            val table = storage.getTable(specFor(tableName))
            val loaded = mutableMapOf<String, IssuedCredentialRecord>()
            for ((id, raw) in table.enumerateWithData()) {
                val rec = try {
                    json.decodeFromString(IssuedCredentialRecord.serializer(), raw.toByteArray().decodeToString())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw IllegalStateException("Corrupt issued credential record '$id'", e)
                }
                loaded[id] = rec
            }
            return IssuedRecordStore(
                table = table,
                statusListStore = statusListStore,
                identifierListStore = identifierListStore,
                sessionStore = sessionStore,
                clock = clock,
                random = random,
                records = loaded,
            )
        }
    }
}

/**
 * Mints key-bound ISO mDL (`org.iso.18013.5.1.mDL`, legacy ES256 `-7` COSE algorithm) and
 * EU PID SD-JWT VC (`urn:eudi:pid:1`) credentials with configurable ISO Identifier List and/or
 * IETF Token Status List revocation references.
 */
class SampleCredentialMinter(
    private val issuerBaseUrl: String,
    private val dsSigningKey: AsymmetricKey.X509CertifiedExplicit,
    private val statusListStore: StatusListStore,
    private val statusListService: StatusListService,
    private val identifierListStore: IdentifierListStore,
    private val identifierListService: IdentifierListService,
    private val issuedRecordStore: IssuedRecordStore,
    private val sessionStore: IssuanceSessionStore,
) : OpenId4VciCredentialMinter {

    private val normalizedBaseUrl = issuerBaseUrl.trimEnd('/')

    override suspend fun mintCredentials(request: CredentialMintRequest): CredentialMintResult {
        val appData = request.session.applicationData
        val holderId = (appData?.get("holder_id") as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: DEMO_HOLDERS.first().id
        val holder = DEMO_HOLDERS_BY_ID[holderId] ?: DEMO_HOLDERS.first()
        val givenName = sanitizeDisplayValue(
            (appData?.get("given_name") as? JsonPrimitive)?.takeIf { it.isString }?.content,
            fallback = holder.givenName,
        )
        val familyName = sanitizeDisplayValue(
            (appData?.get("family_name") as? JsonPrimitive)?.takeIf { it.isString }?.content,
            fallback = holder.familyName,
        )
        val portraitBytes = loadResourceBytes(holder.portraitResource)
        val now = Instant.fromEpochSeconds(request.now.epochSeconds, 0)
        val validUntil = now + 30.days

        val format = request.configuration.format
        val isMdoc = format is CredentialFormat.Mdoc
        val useStatusList = (appData?.get("use_status_list") as? JsonPrimitive)?.booleanOrNull ?: !isMdoc
        val useIdentifierList = (appData?.get("use_identifier_list") as? JsonPrimitive)?.booleanOrNull ?: isMdoc
        if (!isMdoc && useIdentifierList) {
            throw OpenId4VciException(
                400,
                "invalid_request",
                "Identifier list revocation is only supported for ISO mdoc credentials",
            )
        }

        val tokenFormat = when (format) {
            is CredentialFormat.Mdoc -> StatusListTokenFormat.CWT
            is CredentialFormat.SdJwt -> StatusListTokenFormat.JWT
        }
        val statusSlots = if (useStatusList) {
            statusListStore.allocateSlots(
                request.authenticationKeys.map {
                    StatusSlotAllocationRequest(
                        groupKey = SampleConfigIds.STATUS_GROUP_DEFAULT,
                        defaultFormat = tokenFormat,
                    )
                }
            )
        } else {
            List(request.authenticationKeys.size) { null }
        }
        val idEntries = if (useIdentifierList && isMdoc) {
            identifierListStore.allocateIdentifiers(
                request.authenticationKeys.map {
                    IdentifierAllocationRequest(groupKey = SampleConfigIds.STATUS_GROUP_DEFAULT)
                }
            )
        } else {
            List(request.authenticationKeys.size) { null }
        }

        val credentials = mutableListOf<String>()
        val records = mutableListOf<IssuedCredentialRecord>()
        for (i in request.authenticationKeys.indices) {
            val authKey = request.authenticationKeys[i]
                ?: throw OpenId4VciException(400, "invalid_proof", "Holder key binding is required")
            val statusSlot = statusSlots[i]
            val idEntry = idEntries[i]
            val statusRef = statusSlot?.let {
                RevocationStatus.StatusList(
                    idx = it.index,
                    uri = statusListService.statusListUri(it.listId),
                    certificate = null,
                )
            }
            val idRef = idEntry?.let {
                RevocationStatus.IdentifierList(
                    id = it.identifier,
                    uri = identifierListService.identifierListUri(it.listId),
                    certificate = null,
                )
            }
            val revocationStatus: RevocationStatus? = when {
                statusRef != null && idRef != null -> RevocationStatus.Combined(statusRef, idRef)
                statusRef != null -> statusRef
                idRef != null -> idRef
                else -> null
            }
            val encoded = when (format) {
                is CredentialFormat.Mdoc -> mintMdl(
                    holder = holder,
                    givenName = givenName,
                    familyName = familyName,
                    portraitBytes = portraitBytes,
                    authKey = authKey,
                    now = now,
                    validUntil = validUntil,
                    revocationStatus = revocationStatus,
                )
                is CredentialFormat.SdJwt -> mintEuPidSdJwt(
                    holder = holder,
                    givenName = givenName,
                    familyName = familyName,
                    portraitBytes = portraitBytes,
                    authKey = authKey,
                    now = now,
                    validUntil = validUntil,
                    revocationStatus = revocationStatus,
                )
            }
            credentials.add(encoded)
            records.add(
                IssuedCredentialRecord(
                    id = issuedRecordStore.newRecordId(),
                    sessionId = request.session.id,
                    configurationId = request.configuration.configurationId,
                    holderName = "$givenName $familyName",
                    statusListId = statusSlot?.listId,
                    statusListIndex = statusSlot?.index,
                    identifierListId = idEntry?.listId,
                    identifierListIdentifierHex = idEntry?.identifier?.toHex(),
                    issuedAtEpochSeconds = now.epochSeconds,
                    expiresAtEpochSeconds = validUntil.epochSeconds,
                )
            )
        }

        try {
            issuedRecordStore.recordBatch(
                entries = records,
                isSessionRevoked = { sessionStore.getSession(request.session.id)?.revoked != false },
            )
        } catch (_: SessionRevokedDuringMintException) {
            throw OpenId4VciException(401, "invalid_token", "Issuance session has been revoked")
        }

        return CredentialMintResult(credentials = credentials)
    }

    private suspend fun mintMdl(
        holder: DemoHolder,
        givenName: String,
        familyName: String,
        portraitBytes: ByteArray,
        authKey: PublicKey,
        now: Instant,
        validUntil: Instant,
        revocationStatus: RevocationStatus?,
    ): String {
        val docNumber = "UT-${holder.id.uppercase()}-${now.epochSeconds % 100000}"
        val issuerNamespaces: IssuerNamespaces = buildIssuerNamespaces {
            addNamespace(DrivingLicense.MDL_NAMESPACE) {
                addDataElement("family_name", Tstr(familyName))
                addDataElement("given_name", Tstr(givenName))
                addDataElement("birth_date", holder.birthDate.toDataItemFullDate())
                addDataElement("issue_date", LocalDate.parse("2025-01-01").toDataItemFullDate())
                addDataElement("expiry_date", LocalDate.parse("2035-01-01").toDataItemFullDate())
                addDataElement("issuing_country", Tstr(holder.issuingCountry))
                addDataElement("issuing_authority", Tstr(holder.issuingAuthority))
                addDataElement("document_number", Tstr(docNumber))
                addDataElement("portrait", Bstr(ByteString(portraitBytes)))
                addDataElement("un_distinguishing_sign", Tstr("UT"))
                addDataElement("age_over_18", Simple.TRUE)
                addDataElement("age_over_21", Simple.TRUE)
            }
        }
        val mso = MobileSecurityObject(
            version = "1.0",
            docType = DrivingLicense.MDL_DOCTYPE,
            signedAt = now,
            validFrom = now,
            validUntil = validUntil,
            expectedUpdate = null,
            digestAlgorithm = Algorithm.SHA256,
            valueDigests = issuerNamespaces.getValueDigests(Algorithm.SHA256),
            deviceKey = authKey,
            deviceKeyAuthorizedNamespaces = listOf(DrivingLicense.MDL_NAMESPACE),
            deviceKeyAuthorizedDataElements = emptyMap(),
            revocationStatus = revocationStatus,
        )
        val taggedEncodedMso = Cbor.encode(
            Tagged(Tagged.ENCODED_CBOR, Bstr(Cbor.encode(mso.toDataItem())))
        )
        // Use legacy COSE ES256 (-7) per ISO/IEC 18013-5.
        val legacyAlg = dsSigningKey.algorithm.curve?.defaultSigningAlgorithm
            ?: dsSigningKey.algorithm
        val algId = legacyAlg.coseAlgorithmIdentifier
            ?: error("DS signing algorithm $legacyAlg has no COSE identifier")
        val protectedHeaders = mapOf<CoseLabel, org.multipaz.cbor.DataItem>(
            CoseNumberLabel(Cose.COSE_LABEL_ALG) to algId.toDataItem(),
        )
        val dsOnlyChain = X509CertChain(listOf(dsSigningKey.certChain.certificates.first()))
        val unprotectedHeaders = mapOf<CoseLabel, org.multipaz.cbor.DataItem>(
            CoseNumberLabel(Cose.COSE_LABEL_X5CHAIN) to dsOnlyChain.toDataItem(),
        )
        val encodedIssuerAuth = Cbor.encode(
            Cose.coseSign1Sign(
                signingKey = dsSigningKey,
                message = taggedEncodedMso,
                includeMessageInPayload = true,
                protectedHeaders = protectedHeaders,
                unprotectedHeaders = unprotectedHeaders,
            ).toDataItem()
        )
        val issuerSigned = buildCborMap {
            put("nameSpaces", issuerNamespaces.toDataItem())
            put("issuerAuth", RawCbor(encodedIssuerAuth))
        }
        return Cbor.encode(issuerSigned).toBase64Url()
    }

    private suspend fun mintEuPidSdJwt(
        holder: DemoHolder,
        givenName: String,
        familyName: String,
        portraitBytes: ByteArray,
        authKey: PublicKey,
        now: Instant,
        validUntil: Instant,
        revocationStatus: RevocationStatus?,
    ): String {
        val sdClaims = buildJsonObject {
            put("family_name", familyName)
            put("given_name", givenName)
            put("birthdate", holder.birthDate.toString())
            put("issuing_authority", holder.issuingAuthority)
            put("issuing_country", holder.issuingCountry)
            put("nationality", holder.nationality)
            put("place_of_birth", holder.residentCity)
            put("age_equal_or_over", buildJsonObject {
                put("18", true)
                put("21", true)
            })
            put("picture", ByteString(portraitBytes).toBase64Url())
        }
        val nonSdClaims = buildJsonObject {
            put("iss", normalizedBaseUrl)
            put("vct", SampleConfigIds.EU_PID_VCT)
            put("iat", now.epochSeconds)
            put("nbf", now.epochSeconds)
            put("exp", validUntil.epochSeconds)
            if (revocationStatus != null) {
                put("status", revocationStatus.toJson())
            }
        }
        val sdJwt = SdJwt.create(
            issuerKey = dsSigningKey,
            kbKey = authKey,
            claims = sdClaims,
            nonSdClaims = nonSdClaims,
            digestAlgorithm = Algorithm.SHA256,
        )
        return sdJwt.compactSerialization
    }
}

internal fun sanitizeDisplayValue(raw: String?, fallback: String): String {
    val cleaned = raw
        ?.trim()
        ?.filter { it.code >= 0x20 && it.code != 0x7F }
        ?.take(80)
    return cleaned?.takeIf { it.isNotEmpty() } ?: fallback
}
