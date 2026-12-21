# SimpleIssuer

A minimal standalone JVM (Ktor) OpenID4VCI 1.0 issuer sample demonstrating
[`org.multipaz:multipaz-issuer`](https://github.com/openwallet-foundation/multipaz)
with zero frontend JavaScript build step.

## What It Demonstrates

- **OpenID4VCI 1.0 (`OpenId4VciServer` + `configureOpenId4Vci()`):**
  - Authorization Code Flow (PAR, PKCE S256, RFC 9207 `iss`, consent screen at `/authorize`)
  - Pre-Authorized Offer Flow (inline QR code, optional 4-digit PIN `tx_code`)
  - Two key-bound credential types: **Mobile Driver's License** (`org.iso.18013.5.1.mDL`, legacy ES256 `-7` COSE algorithm) and **EU Personal ID** (`urn:eudi:pid:1`, SD-JWT VC)
- **IETF Token Status List Revocation (`StatusListService` + `configureStatusLists()`):**
  - Allocates status-list slots on issuance and lets you revoke any issued credential from `/`
- **Explicit Key Management:**
  - Generates and persists a P-384 IACA root and P-256 Document Signer key in SQLite (`data/simple-issuer.db`) using `MdocUtil` and `Pkcs12` (clear place to substitute a real CA or HSM)
- **Wallet Attestation Trust:**
  - Bundles `trusted_wallets.json` (Multipaz Wallet, Multipaz Wallet Dev, Multipaz Test App) using `X509WalletTrustVerifier`
  - Optional `ALLOW_UNTRUSTED_WALLETS=true` dev/test flag switching to `PermissiveWalletTrustVerifier` (never use in production)

## Prerequisites

- JDK 21
- Until `0.104.0-SNAPSHOT` is published to Maven Central snapshots (tracks `openwallet-foundation/multipaz#2388`), publish locally from a `multipaz` checkout:
  ```bash
  ./gradlew :multipaz:publishToMavenLocal :multipaz-doctypes:publishToMavenLocal :multipaz-issuer:publishToMavenLocal -Psnapshot=true -Pdisable.web.targets=true
  ```

## Running Locally

### With HTTPS on Your Laptop (Recommended for Mobile Wallets)

Multipaz wallets require `https://` for OpenID4VCI endpoints and reject loopback/private IP addresses for display images. Run `./run-with-tunnel.sh` (with no config, it uses a zero-account Cloudflare Quick Tunnel, which assigns a random `*.trycloudflare.com` hostname each run):

```bash
./run-with-tunnel.sh
```

To also test an unregistered wallet during development:

```bash
ALLOW_UNTRUSTED_WALLETS=true ./run-with-tunnel.sh
```

#### Reusing the Same Hostname Across Restarts

Cloudflare Quick Tunnels always rotate hostnames on restart. To keep a fixed HTTPS hostname every time you run `./run-with-tunnel.sh`, create a gitignored `SimpleIssuer/.tunnel.env` (run `chmod 600 .tunnel.env` if storing a token) or pass the variables on the command line (env vars override `.tunnel.env`).

- **Tailscale Funnel** (permanent `https://<machine>.<tailnet>.ts.net`, requires Tailscale with MagicDNS and Funnel enabled):
  ```env
  TUNNEL_PROVIDER=tailscale
  ```
- **Cloudflare Named Tunnel** (free with a domain on Cloudflare). One-time setup:
  ```bash
  cloudflared tunnel login
  cloudflared tunnel create simple-issuer
  cloudflared tunnel route dns simple-issuer issuer.example.com
  ```
  Then in `.tunnel.env`:
  ```env
  CLOUDFLARE_TUNNEL_NAME=simple-issuer
  ISSUER_BASE_URL=https://issuer.example.com
  ```
  *(Or for a remotely-managed dashboard tunnel, set `CLOUDFLARE_TUNNEL_TOKEN=...` instead of `CLOUDFLARE_TUNNEL_NAME` alongside `ISSUER_BASE_URL`.)*
- **ngrok static domain**:
  ```env
  NGROK_DOMAIN=your-domain.ngrok-free.app
  ```

`run-with-tunnel.sh` parses only allowlisted keys from `.tunnel.env` (never `source`s it) and stops the background tunnel process cleanly when you exit.

### Direct Local Run (HTTP)

```bash
./gradlew run
```

Open `http://localhost:8080`.

## Configuration (Environment Variables)

| Variable | Default | Description |
|---|---|---|
| `HOST` | `127.0.0.1` | Interface to bind |
| `PORT` | `8080` | TCP port (`1..65535`) |
| `ISSUER_BASE_URL` | `http://localhost:<PORT>` | Canonical external issuer URL (never auto-derived from request headers) |
| `DATA_DIR` | `./data` | Directory holding `simple-issuer.db` (keys, sessions, status lists, issued records) |
| `ALLOW_UNTRUSTED_WALLETS` | `false` | Dev/test only: use `PermissiveWalletTrustVerifier` instead of `trusted_wallets.json` |
| `TRUSTED_PROXIES` | *(empty)* | Comma-separated proxy IPs trusted for `X-Forwarded-For` |

## Running Tests

```bash
./gradlew test
```
