package org.multipaz.samples.simpleissuer

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.multipaz.issuer.openid4vci.PendingAuthorization
import org.multipaz.issuer.openid4vci.PreAuthorizedOfferResult
import org.multipaz.provisioning.CredentialFormat
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

private const val PAGE_STYLE = """
  body { font-family: system-ui, -apple-system, sans-serif; max-width: 960px; margin: 24px auto; padding: 0 16px; color: #18212b; background: #f7f9fc; }
  h1, h2 { margin-top: 0; }
  .card { background: #fff; border: 1px solid #d9e2ec; border-radius: 10px; padding: 18px 20px; margin-bottom: 18px; box-shadow: 0 1px 2px rgba(0,0,0,0.04); }
  .banner { padding: 12px 16px; border-radius: 8px; margin-bottom: 16px; font-size: 0.95rem; }
  .banner-warn { background: #fff4e5; border: 1px solid #f0b429; color: #5f370e; }
  .banner-danger { background: #ffe3e3; border: 1px solid #e12d39; color: #610316; }
  .banner-ok { background: #e3f9e5; border: 1px solid #2f8132; color: #05400a; }
  .row { display: flex; flex-wrap: wrap; gap: 20px; align-items: flex-start; }
  .col { flex: 1 1 280px; }
  .qr { background: #fff; border: 1px solid #d9e2ec; border-radius: 8px; padding: 10px; display: inline-block; }
  code, pre { background: #f0f4f8; border-radius: 4px; padding: 2px 6px; font-size: 0.85rem; word-break: break-all; }
  pre { padding: 10px; overflow-x: auto; white-space: pre-wrap; }
  label { display: block; margin-top: 10px; font-weight: 600; font-size: 0.9rem; }
  select, input[type="text"] { margin-top: 4px; padding: 7px 10px; border: 1px solid #bcccdc; border-radius: 6px; width: 100%; max-width: 320px; font-size: 0.95rem; }
  button { margin-top: 12px; padding: 8px 16px; border: 0; border-radius: 6px; background: #1d4ed8; color: #fff; font-weight: 600; cursor: pointer; }
  button.danger { background: #c53030; margin-top: 0; padding: 5px 12px; font-size: 0.85rem; }
  button.secondary { background: #627d98; margin-left: 8px; }
  table { width: 100%; border-collapse: collapse; font-size: 0.9rem; }
  th, td { text-align: left; padding: 8px; border-bottom: 1px solid #e6edf3; }
  .badge { display: inline-block; padding: 2px 8px; border-radius: 999px; font-size: 0.78rem; font-weight: 600; }
  .badge-valid { background: #e3f9e5; color: #05400a; }
  .badge-revoked { background: #ffe3e3; color: #610316; }
  .muted { color: #52606d; font-size: 0.88rem; }
"""

internal fun escapeHtml(raw: String): String = buildString(raw.length) {
    for (ch in raw) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(ch)
        }
    }
}

private fun urlEncode(value: String): String =
    URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

internal fun renderQrSvg(content: String, sizePx: Int = 200): String {
    val hints = mapOf(
        EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
        EncodeHintType.MARGIN to 1,
    )
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, hints)
    val modules = matrix.width
    val path = StringBuilder()
    for (y in 0 until matrix.height) {
        for (x in 0 until matrix.width) {
            if (matrix.get(x, y)) {
                path.append("M").append(x).append(",").append(y).append("h1v1h-1z")
            }
        }
    }
    return """<svg xmlns="http://www.w3.org/2000/svg" width="$sizePx" height="$sizePx" viewBox="0 0 $modules $modules" shape-rendering="crispEdges"><rect width="$modules" height="$modules" fill="#ffffff"/><path d="$path" fill="#000000"/></svg>"""
}

private fun formatEpoch(epochSeconds: Long): String =
    DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochSecond(epochSeconds).atOffset(ZoneOffset.UTC))

internal fun renderHomePage(
    issuerBaseUrl: String,
    credentialIssuerMetadataUrl: String,
    oauthMetadataUrl: String,
    allowUntrustedWallets: Boolean,
    csrfToken: String,
    records: List<IssuedCredentialRecord>,
    latestOffer: PreAuthorizedOfferResult? = null,
    notice: String? = null,
): String {
    val isHttp = issuerBaseUrl.startsWith("http://", ignoreCase = true)
    val escBase = escapeHtml(issuerBaseUrl)
    val escCsrf = escapeHtml(csrfToken)

    val mdlOfferJson = buildJsonObject {
        put("credential_issuer", issuerBaseUrl)
        putJsonArray("credential_configuration_ids") { add(SampleConfigIds.MDL) }
        putJsonObject("grants") { putJsonObject("authorization_code") {} }
    }.toString()
    val pidOfferJson = buildJsonObject {
        put("credential_issuer", issuerBaseUrl)
        putJsonArray("credential_configuration_ids") { add(SampleConfigIds.EU_PID_SDJWT) }
        putJsonObject("grants") { putJsonObject("authorization_code") {} }
    }.toString()
    val mdlOfferLink = "openid-credential-offer://?credential_offer=${urlEncode(mdlOfferJson)}"
    val pidOfferLink = "openid-credential-offer://?credential_offer=${urlEncode(pidOfferJson)}"
    val mdlOfferQrSvg = renderQrSvg(mdlOfferLink, sizePx = 190)
    val pidOfferQrSvg = renderQrSvg(pidOfferLink, sizePx = 190)

    val offerSectionHtml = if (latestOffer != null) {
        val qr = renderQrSvg(latestOffer.offerUri, sizePx = 220)
        val pinBlock = if (latestOffer.txCode != null) {
            """<p><strong>PIN (<code>tx_code</code>):</strong> <code>${escapeHtml(latestOffer.txCode!!)}</code> <span class="muted">(${escapeHtml(latestOffer.txCodeDescription.orEmpty())})</span></p>"""
        } else {
            ""
        }
        """
        <div class="banner banner-ok" style="margin-top:16px">
          <div class="row">
            <div class="qr">$qr</div>
            <div class="col">
              <p><strong>Pre-Authorized Offer Created</strong> for <code>${escapeHtml(latestOffer.configurationId)}</code></p>
              $pinBlock
              <p><a href="${escapeHtml(latestOffer.offerUri)}">Open in Wallet</a></p>
              <p class="muted">Expires: ${escapeHtml(formatEpoch(latestOffer.expiresAtEpochSeconds))}</p>
              <pre>${escapeHtml(latestOffer.offerJson)}</pre>
            </div>
          </div>
        </div>
        """.trimIndent()
    } else {
        ""
    }

    val rowsHtml = if (records.isEmpty()) {
        """<tr><td colspan="6" class="muted">No credentials issued yet.</td></tr>"""
    } else {
        records.joinToString("\n") { r ->
            val badge = if (r.revokedAtEpochSeconds != null) {
                """<span class="badge badge-revoked">Revoked</span>"""
            } else {
                """<span class="badge badge-valid">Valid</span>"""
            }
            val hasStatus = r.statusListId != null && r.statusListIndex != null
            val hasId = r.identifierListId != null && !r.identifierListIdentifierHex.isNullOrBlank()
            val isRevocable = hasStatus || hasId
            val revCell = buildString {
                if (hasStatus) {
                    append("""<div><code>${escapeHtml(r.statusListId)}#${r.statusListIndex}</code></div>""")
                }
                if (hasId) {
                    val hex = r.identifierListIdentifierHex
                    val shortHex = if (hex.length > 12) "${hex.take(12)}…" else hex
                    append("""<div><code>${escapeHtml(r.identifierListId)} (${escapeHtml(shortHex)})</code></div>""")
                }
                if (!isRevocable) {
                    append("""<span class="muted">None</span>""")
                }
            }
            val action = when {
                r.revokedAtEpochSeconds != null -> {
                    """<span class="muted">${escapeHtml(formatEpoch(r.revokedAtEpochSeconds))}</span>"""
                }
                !isRevocable -> {
                    """<span class="muted">Unrevocable</span>"""
                }
                else -> {
                    """
                    <form method="post" action="/revoke" style="margin:0">
                      <input type="hidden" name="csrf" value="$escCsrf">
                      <input type="hidden" name="record_id" value="${escapeHtml(r.id)}">
                      <button type="submit" class="danger">Revoke</button>
                    </form>
                    """.trimIndent()
                }
            }
            """
            <tr>
              <td><code>${escapeHtml(r.configurationId)}</code></td>
              <td>${escapeHtml(r.holderName)}</td>
              <td>$revCell</td>
              <td>${escapeHtml(formatEpoch(r.issuedAtEpochSeconds))}</td>
              <td>$badge</td>
              <td>$action</td>
            </tr>
            """.trimIndent()
        }
    }

    val holderOptions = DEMO_HOLDERS.joinToString("\n") { h ->
        """<option value="${escapeHtml(h.id)}">${escapeHtml(h.displayName)} (${h.birthDate})</option>"""
    }

    return """<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>Multipaz SimpleIssuer</title>
  <style>$PAGE_STYLE</style>
</head>
<body>
  <div style="display:flex;align-items:center;gap:12px;margin-bottom:14px">
    <img src="/assets/logo.png" alt="Multipaz" width="40" height="40">
    <div>
      <h1 style="margin:0;font-size:1.5rem">Multipaz SimpleIssuer</h1>
      <div class="muted">Minimal OpenID4VCI 1.0 + Identifier List &amp; Token Status List sample powered by <code>:multipaz-issuer</code></div>
    </div>
  </div>
  ${if (isHttp) """<div class="banner banner-warn"><strong>HTTP Mode:</strong> Multipaz wallets require <code>https://</code> for OpenID4VCI and reject loopback/private URLs for images. Run <code>./run-with-tunnel.sh</code> on your laptop to expose this server over a temporary HTTPS tunnel.</div>""" else ""}
  ${if (allowUntrustedWallets) """<div class="banner banner-danger"><strong>DEV MODE (ALLOW_UNTRUSTED_WALLETS=true):</strong> Wallet and key attestation CA pinning is disabled (<code>PermissiveWalletTrustVerifier</code>). Never enable this in production.</div>""" else ""}
  ${if (!notice.isNullOrBlank()) """<div class="banner banner-ok">${escapeHtml(notice)}</div>""" else ""}

  <div class="card">
    <h2>Issuer Endpoints</h2>
    <p><strong>Issuer URL:</strong> <code>$escBase</code></p>
    <ul>
      <li><a href="${escapeHtml(credentialIssuerMetadataUrl)}">OpenID4VCI Credential Issuer Metadata</a></li>
      <li><a href="${escapeHtml(oauthMetadataUrl)}">OAuth Authorization Server Metadata</a></li>
      <li><a href="/iaca.pem">IACA Root Certificate (PEM)</a> — trust this root in your verifier or wallet</li>
    </ul>
  </div>

  <div class="card">
    <h2>Authorization Code Flow</h2>
    <p>Scan a QR code or tap a link below to start OpenID4VCI Authorization Code issuance:</p>
    <div class="row">
      <div class="col" style="text-align:center">
        <p style="margin:0 0 8px"><strong>Mobile Driver's License</strong> <span class="muted">(ISO mdoc)</span></p>
        <img src="/assets/card-mdl.jpg" alt="mDL" width="140" style="border-radius:8px;border:1px solid #d9e2ec;margin-bottom:8px"><br>
        <div class="qr">$mdlOfferQrSvg</div>
        <p style="margin:8px 0 0"><a href="${escapeHtml(mdlOfferLink)}">Open mDL in Wallet</a></p>
      </div>
      <div class="col" style="text-align:center">
        <p style="margin:0 0 8px"><strong>EU Personal ID</strong> <span class="muted">(SD-JWT VC)</span></p>
        <img src="/assets/card-pid-sd-jwt.jpg" alt="EU PID SD-JWT VC" width="140" style="border-radius:8px;border:1px solid #d9e2ec;margin-bottom:8px"><br>
        <div class="qr">$pidOfferQrSvg</div>
        <p style="margin:8px 0 0"><a href="${escapeHtml(pidOfferLink)}">Open EU PID in Wallet</a></p>
      </div>
    </div>
    <p class="muted" style="margin:12px 0 0">You can also add <code>$escBase</code> manually in wallets that accept an issuer URL directly.</p>
  </div>

  <div class="card">
    <h2>Pre-Authorized Offer Flow</h2>
    <form method="post" action="/offer">
      <input type="hidden" name="csrf" value="$escCsrf">
      <label for="cfg">Credential Type</label>
      <select id="cfg" name="configuration_id">
        <option value="${SampleConfigIds.MDL}">Mobile Driver's License (ISO mdoc)</option>
        <option value="${SampleConfigIds.EU_PID_SDJWT}">EU Personal ID (SD-JWT VC)</option>
      </select>
      <label for="holder">Demo Holder</label>
      <select id="holder" name="holder_id">
        $holderOptions
      </select>
      <label style="font-weight:400">
        <input type="checkbox" name="require_pin" value="1"> Require 4-digit PIN (<code>tx_code</code>)
      </label>
      <input type="hidden" name="revocation_options_submitted" value="1">
      <div style="margin-top:10px">
        <div style="font-weight:600;font-size:0.9rem">Revocation Lists</div>
        <label style="font-weight:400;margin-top:6px">
          <input id="use_identifier_list" type="checkbox" name="use_identifier_list" value="1" checked>
          ISO Identifier List (<code>identifier_list</code>, ISO mdoc only)
        </label>
        <label style="font-weight:400;margin-top:6px">
          <input id="use_status_list" type="checkbox" name="use_status_list" value="1">
          Token Status List (<code>status_list</code>)
        </label>
      </div>
      <button type="submit">Create Credential Offer</button>
    </form>
    <script src="/assets/offer-form.js" defer></script>
    $offerSectionHtml
  </div>

  <div class="card">
    <h2>Issued Credentials &amp; Revocation</h2>
    <p class="muted">Revoking updates the credential's entry in the signed ISO Identifier List and/or IETF Token Status List and revokes the backing issuance session.</p>
    <table>
      <thead>
        <tr>
          <th>Type</th>
          <th>Holder</th>
          <th>Revocation Lists</th>
          <th>Issued (UTC)</th>
          <th>Status</th>
          <th>Action</th>
        </tr>
      </thead>
      <tbody>
        $rowsHtml
      </tbody>
    </table>
  </div>
</body>
</html>
"""
}

internal fun renderAuthorizePage(
    pending: PendingAuthorization,
    csrfToken: String,
): String {
    val isMdoc = pending.configuration.format is CredentialFormat.Mdoc
    val holderOptions = DEMO_HOLDERS.joinToString("\n") { h ->
        """<option value="${escapeHtml(h.id)}">${escapeHtml(h.displayName)} (${h.birthDate})</option>"""
    }
    val idListAttrs = if (isMdoc) "checked" else "disabled"
    val statusListAttrs = if (!isMdoc) "checked" else ""
    val idListSuffix = if (isMdoc) "" else " &mdash; ISO mdoc only"
    return """<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>Authorize Credential Issuance</title>
  <style>$PAGE_STYLE</style>
</head>
<body>
  <div class="card" style="max-width:520px;margin:40px auto">
    <h1>Authorize Issuance</h1>
    <p><strong>Credential:</strong> ${escapeHtml(pending.configuration.displayName)} (<code>${escapeHtml(pending.configuration.configurationId)}</code>)</p>
    <p><strong>Wallet:</strong> ${escapeHtml(pending.session.walletDisplayName.orEmpty())}</p>
    <p><strong>Client ID:</strong> <code>${escapeHtml(pending.session.clientId.orEmpty())}</code></p>
    <p><strong>Redirect Host:</strong> <code>${escapeHtml(pending.redirectHost)}</code></p>
    <form method="post" action="/authorize">
      <input type="hidden" name="csrf" value="${escapeHtml(csrfToken)}">
      <input type="hidden" name="request_uri" value="${escapeHtml(pending.requestUri)}">
      <label for="holder">Demo Holder</label>
      <select id="holder" name="holder_id">
        $holderOptions
      </select>
      <label for="given_name">Override Given Name (optional)</label>
      <input id="given_name" type="text" name="given_name" maxlength="80" placeholder="Leave blank for holder default">
      <label for="family_name">Override Family Name (optional)</label>
      <input id="family_name" type="text" name="family_name" maxlength="80" placeholder="Leave blank for holder default">
      <input type="hidden" name="revocation_options_submitted" value="1">
      <div style="margin-top:10px">
        <div style="font-weight:600;font-size:0.9rem">Revocation Lists</div>
        <label style="font-weight:400;margin-top:6px">
          <input type="checkbox" name="use_identifier_list" value="1" $idListAttrs>
          ISO Identifier List (<code>identifier_list</code>)$idListSuffix
        </label>
        <label style="font-weight:400;margin-top:6px">
          <input type="checkbox" name="use_status_list" value="1" $statusListAttrs>
          Token Status List (<code>status_list</code>)
        </label>
      </div>
      <div style="margin-top:16px">
        <button type="submit" name="decision" value="approve">Approve</button>
        <button type="submit" name="decision" value="deny" class="secondary">Deny</button>
      </div>
    </form>
  </div>
</body>
</html>
"""
}

internal fun renderErrorPage(title: String, message: String): String = """<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>${escapeHtml(title)}</title>
  <style>$PAGE_STYLE</style>
</head>
<body>
  <div class="card" style="max-width:520px;margin:40px auto">
    <h1>${escapeHtml(title)}</h1>
    <p>${escapeHtml(message)}</p>
    <p><a href="/">Back to SimpleIssuer</a></p>
  </div>
</body>
</html>
"""
