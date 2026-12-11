# SeekerPulse — Solana Token Pulse for Seeker

**Long Tail Hackathon (CoinGecko API × Superteam) — Seeker Mobile Apps track**

A genuinely native Android app (Kotlin, plain Views, zero third-party
dependencies) that gives a Seeker owner the pulse of Solana in plain
language, with a real Mobile Wallet Adapter connect-and-sign flow.

| Tab | What it does |
|---|---|
| **Pulse** | Live watchlist (SOL, BONK, JUP, PYTH, WIF, USDC + any mint you add): price in USD or IDR, 24h change, 24h volume, total DEX liquidity. Tap a token for a detail screen with a plain-language read. Wallet connect card at the top. |
| **New Pools** | The newest Solana DEX pools as they appear, with liquidity shown up front so tiny/risky pools are obvious. |
| **Alerts** | Local price-move alerts: pick a % threshold for SOL; the phone checks roughly every 15 minutes and notifies you. No account, no server. |
| **Check** | Paste any Solana mint → price, liquidity, volume, FDV and a plain verdict ("Thin liquidity. Small trades only"). |
| **Settings** | Display currency (USD/IDR), auto-refresh interval, alert threshold, optional CoinGecko API key (on-device only), wallet connect/sign/disconnect, notifications, privacy policy, about. |

Plus a **home-screen widget** (SOL price + 24h change, tap to refresh),
bottom navigation with a proper back stack (detail screens have their own
back arrow; system Back returns to Pulse first), light/dark themes following
the system, edge-to-edge layout, adaptive launcher icon and splash screen.

> Read-only by design. The wallet flow connects and can sign a plain-text
> message; SeekerPulse never requests private keys and never sends
> transactions. Every number comes from live CoinGecko data; nothing is
> fabricated.

## Install

**`SeekerPulse-v4.apk`** in this repo root is the current build
(version 1.3, debug-signed, Android 8+ / API 26+, targetSdk 35). Download it
to the phone and tap to install (allow "install unknown apps" for your
browser/file manager if asked). It installs over earlier SeekerPulse builds.

## Screenshots

See `demo/` — UI mock renders built from the app's actual layouts and live
data values, clearly labelled as mock renders (not device captures), plus a
short captioned demo video.

## How to build

### Option A — Android Studio (easiest)
Open this folder in Android Studio (JDK 17), let Gradle sync, press Run.
`minSdk 26`, `targetSdk 35`. No API key needed.

### Option B — command line, no Gradle
Requires JDK 17, Android SDK command-line tools
(`platforms;android-34`, `build-tools;34.0.0`) and the Kotlin compiler:

```bash
export ANDROID_HOME=$HOME/Android/Sdk   # adjust to your SDK
./build-apk.sh                          # -> build/SeekerPulse-debug.apk
adb install build/SeekerPulse-debug.apk # or copy the APK to the phone
```

The script runs `aapt2` → `kotlinc` → `d8` → `zipalign` → `apksigner`
(debug key) directly. Note: `resources.arsc` is kept stored uncompressed and
page-aligned (`zipalign -p`) before signing — Android 11+ refuses to
install targetSdk 30+ APKs whose `resources.arsc` is deflated
(`INSTALL_PARSE_FAILED_RESOURCES_ARSC_COMPRESSED`).

## How CoinGecko API is used

CoinGecko data is the core of every screen:

| Endpoint | Used for |
|---|---|
| `GET api.coingecko.com/api/v3/simple/price?ids=…&vs_currencies=usd,idr&include_24hr_change=true` | Watchlist prices (USD + IDR) and 24h change for known coins, widget/alert SOL feed |
| `GET api.geckoterminal.com/api/v2/networks/solana/tokens/multi/{mints}` | Onchain price, 24h volume and total DEX liquidity per Solana mint (GeckoTerminal is CoinGecko's onchain dataset) |
| `GET api.geckoterminal.com/api/v2/networks/solana/new_pools` | Newest Solana DEX pools with reserves and volume |
| `GET api.geckoterminal.com/api/v2/networks/solana/tokens/{mint}` | Token detail + check: price, liquidity, volume, FDV |

- Works with **no API key** (public endpoints). If the user pastes their own
  CoinGecko key in Settings, it is stored only in on-device preferences and
  sent only to CoinGecko (`x-cg-demo-api-key`, or `x-cg-pro-api-key` on the
  pro host for paid plans). New Pools then uses CoinGecko's onchain
  endpoint, falling back to the keyless GeckoTerminal feed on any failure —
  a wrong key never breaks the tab. **No key is bundled in the APK or repo.**
- New Pools is cached for 60 seconds and keeps showing the last good data
  (with an auto-retry note) if a refresh hits GeckoTerminal's free-tier
  rate limit, instead of an error screen.
- Every data screen shows **"Data provided by CoinGecko"** attribution.
- If CoinGecko's public endpoint is rate-limited, the app falls back to
  GeckoTerminal prices so the watchlist still renders.

## How Solana Mobile is used

- **Mobile Wallet Adapter connect + sign.** The Wallet card (Pulse tab and
  Settings) first shows a chooser of the installed MWA wallets (icons +
  names, last choice remembered), then runs the full MWA
  local-association flow targeted at the chosen wallet package: it launches
  the wallet (Phantom, Solflare, Seeker wallet, Fake Wallet) via the
  `solana-wallet:/v1/associate/local` URI, establishes the encrypted
  session (ECDH P-256 + HKDF-SHA256 → AES-128-GCM, per the MWA 2.0 spec),
  calls `authorize` to connect and display the account address, and
  `sign_messages` to sign a plain "SeekerPulse sign-in" message on request.
  Disconnect calls `deauthorize`. No transactions are ever constructed or
  sent, and no private keys are ever requested.
- The MWA client (`MwaClient.kt`) is a from-spec implementation written for
  this app: the official `mobile-wallet-adapter-clientlib-ktx` AAR depends
  on AndroidX and coroutines and cannot be vendored into this
  zero-dependency manual build, so the protocol (association, HELLO
  handshake, encrypted JSON-RPC wrapping, WebSocket transport) is
  implemented directly against the specification.
- Tokens are identified by **Solana mint address**; liquidity, volume and
  new-pool data come from **Solana DEX pools** (Raydium, Orca, Meteora,
  PumpSwap, …) via CoinGecko's onchain dataset.
- Built for the **Solana Seeker** form factor: native Android, home-screen
  widget, local notifications — a dApp Store-style app, not a wrapped website.

## Privacy

Read-only, no account, no analytics, no tracking. Settings, watchlist,
alert threshold, connected public address/auth token and the optional API
key live only in on-device app storage. Full policy in-app:
Settings → Privacy policy.

## Honest limitations

- Alerts use inexact alarms (~15 min), so they are "soon", not real-time.
- New-pool data is raw: most brand-new pools are tiny and risky; the app
  shows liquidity precisely so that is visible, and gives no buy advice.
- Prices are only as fresh as the last successful fetch; the UI shows the
  update time and an error state instead of stale numbers pretending to
  be live.
- The APK here is debug-signed for judging/sideloading. A Play Store
  release would use a release keystore / Play App Signing and an AAB.
