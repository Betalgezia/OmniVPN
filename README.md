# OmniVPN

Universal Android VPN client based on **sing-box-lx**.

## Protocols

- VLESS
- Trojan
- Hysteria2
- AmneziaWG 2.0
- Cloudflare WARP bootstrap

Ordinary WireGuard is intentionally not exposed as a separate protocol in the OmniVPN domain model.

## Stack

- Kotlin
- Jetpack Compose
- Kotlin Coroutines / Flow
- Hilt
- Room
- Android VpnService
- sing-box-lx / libbox

## Core

Pinned target: **sing-box-lx v1.14.1-lx.3**.

AAR SHA-256:

`bc9d313b040931323a5754500e62f5cbe8f5cb09503c44118eef3d0c8cbe83fd`

The AAR is intentionally not committed to Git. Run the platform-specific fetch script before the first Gradle build:

- Linux/macOS: `./scripts/fetch-libbox.sh`
- Windows PowerShell: `./scripts/fetch-libbox.ps1`

## Core integration status

Implemented:

- `Libbox.setup`, `Libbox.checkConfig` and `Libbox.newCommandServer(handler, platform)`.
- `CommandServer.start()`, `startOrReloadService(config, OverrideOptions())` and `close()`.
- Android `VpnService` foreground lifecycle with atomic TUN ownership.
- `VpnService.protect()` for sing-box egress sockets.
- Typed VPN `StateFlow`/event bus plus guarded start/stop lifecycle.
- Network-change detection and exponential recovery starting at 5 seconds, capped at 60 seconds.
- VLESS/Trojan/Hysteria2 configuration generation.
- AmneziaWG 2.0 as a sing-box `wireguard` endpoint with peer sanitization.
- Local DNS + DoH + FakeIP with sing-box 1.14 reverse mapping/resolve routing.
- VLESS/Trojan/Hysteria2 URI import and standard Base64 URI lists.
- Mihomo/sing-box JSON/YAML import for VLESS, Trojan, Hysteria2 and WireGuard.
- WireGuard/AmneziaWG `.conf` import with multiple peers and AWG2 parameters.
- HTTPS-only subscription fetching with bounded redirects/body size and per-source Room replacement.
- Room-backed node/subscription persistence.
- Cloudflare WARP bootstrap, optional WARP+ license application and encrypted AndroidKeyStore cache.
- Steer-style WARP obfuscation autotune: Cloudflare endpoint pool + port scan, I1 mask rotation (QUIC/DNS/STUN/iCloud/SIP), real-traffic verification, Russian-exit filtering and ranked fallbacks.
- Minimal functional Compose UI and VPN permission flow.
- Gradle Wrapper 9.3.1 committed to the repository.
- GitHub Actions build/test workflow plus Gradle Wrapper integrity validation.

## Command-line build

The repository is self-contained except for the pinned `libbox.aar`, which is fetched and SHA-256 verified before the build. Active VPN configuration is encrypted at rest with Android Keystore.

### Windows PowerShell

```powershell
.\scripts\fetch-libbox.ps1
.\gradlew.bat testDebugUnitTest assembleDebug
```

### Linux/macOS

```bash
./scripts/fetch-libbox.sh
./gradlew testDebugUnitTest assembleDebug
```

To only verify the wrapper:

```text
gradlew --version
```

The project requires the Android SDK with API 36 installed and a JDK compatible with the checked-in Gradle/Android Gradle Plugin toolchain.

### Windows troubleshooting

In `local.properties`, use a direct-slash SDK path, for example `sdk.dir=C:/Users/<you>/AppData/Local/Android/Sdk`. Avoid backslashes in `sdk.dir`.

Before running `gradlew.bat`, make sure `JAVA_HOME` points to the JDK you intend Gradle to use, then open a new PowerShell window. Verify with:

```powershell
$env:JAVA_HOME
java -version
```

For the current Android build, the Kotlin/Java bytecode target is Java 17.

GitHub Actions runs on pushes to `main`, pull requests targeting `main`, and manual `workflow_dispatch`. Commits made by automation with GitHub's `GITHUB_TOKEN` do not normally create another workflow run, so for a deterministic CI check use **Run workflow** or push from a human-authenticated account. citeturn420831search0


## WARP obfuscation autotune (Steer-style)

The Settings sheet's **«Подобрать параметры»** button now uses the same selection method as
the Steer engine in [Zapret Manager](https://github.com/StressOzz/Zapret-Manager): it does
not trust a single hardcoded WARP endpoint, and it does not vary real WireGuard packets
(Cloudflare only understands vanilla WireGuard).

Instead it walks the variables that are safe to change before the handshake:

1. the current saved profile, to confirm what already works;
2. Cloudflare's published WARP `/24` pools (`.1` plus random hosts) on port `2408`;
3. the other main WARP ports (`500`, `4500`, `1701`, `987`);
4. a spread of the extended WARP port list;
5. the I1 decoy mask rotation - QUIC, fresh QUIC, DNS, STUN, iCloud DNS, SIP, no mask;
6. two alternate junk sizes (`jc/jmin/jmax`) as a last resort.

Every candidate is a real AmneziaWG-over-WARP tunnel in one sing-box engine run, checked
with an actual HTTPS request. The fastest survivors are then held open for 18 seconds
(WARP's characteristic "handshake passes, tunnel dies" DPI failure) and asked for their
exit through `speed.cloudflare.com/meta`; Russian exits are discarded, exactly like Steer's
`DME SVX LED KJA REN OVB KZN AER VVO` list. The fastest surviving non-Russian combination is
applied, and the next three are stored as fallbacks.

See [docs/warp-autotune.md](docs/warp-autotune.md) for the full algorithm and the mapping
to Steer's shell functions.

## Remaining verification

A local Windows build was successfully confirmed before the latest runtime/parser hardening with Gradle 9.3.0, AGP 8.13.0 and JDK 25.

The latest commits add additional Kotlin, parser, Room, notification and runtime changes. They have been statically audited, but they have not yet been executed by a fresh local Gradle build or on a physical Android device in this workspace. The repository CI workflows are present, but no completed run for the latest push is surfaced by the available GitHub integration.

The next validation target is a real device/emulator run covering VPN permission, TUN establishment, VLESS/Trojan/Hysteria2, AmneziaWG, WARP bootstrap, DNS/FakeIP and network handover/recovery.

The core bridge and config builder are intentionally separated: invalid or unsupported node fields are not blindly forwarded into the running sing-box document.
