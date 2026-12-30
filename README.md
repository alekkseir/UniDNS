# UniDNS

**Automatic DNS failover for Android 9 and later** · 0.1.0-alpha · English / Русский

UniDNS keeps a backup DNS resolver ready on Wi-Fi and mobile data. If a resolver stops answering, the app tries another provider. If both public resolvers fail, it closes the local VPN interface so Android can use the network’s own DNS while UniDNS checks for recovery.

The app uses Android’s VPN permission to receive DNS queries on the phone. It installs one route to a virtual DNS address. Downloads, video, games and other application traffic keep using the underlying internet connection. UniDNS does not change the system **Private DNS** field or require root, a subscription or a server of your own.

## Get started

1. Open [Android builds](https://github.com/alekkseir/UniDNS/actions/workflows/android.yml), choose a successful run on `main` and download **UniDNS-debug** under **Artifacts** while signed into GitHub. Extract the ZIP and open `app-debug.apk` on your phone. This is a test build. Different debug signing keys can require uninstalling an earlier build first, which clears preferences.
2. In Android network settings, set **Private DNS** to **Automatic**. On Samsung, look under **Connections → More connection settings → Private DNS**. Leave **Block connections without VPN** off. Android allows one VPN per profile, so starting UniDNS can disconnect another VPN.
3. Open UniDNS. Tap **EN** or **RU** to switch languages immediately. The app starts in English and remembers your choice.
4. Optionally tap **Edit** to select the preferred public resolver and add trusted Smart DNS hosts. Save your changes.
5. Tap **Connect**, review the DNS disclosure and approve Android’s VPN request. Allow notifications to access **Stop** from the notification. A VPN key icon is expected.
6. Look for **DNS is active** and open a site. The query counter tracks DNS requests handled by UniDNS. Cached names and apps using their own encrypted DNS may bypass the counter.
7. Tap **Stop** to return to Android networking or change providers.

For startup after a reboot, Android’s **Always-on VPN** setting can start UniDNS on supported devices. Keep lockdown off so ordinary traffic can still travel directly. Disable Always-on before stopping permanently.

## Resolver behavior

| Situation | What UniDNS does |
| --- | --- |
| Start or network change | Waits for a validated non-VPN network and checks an A record for `example.com` before opening the DNS route. |
| Ordinary lookup | Sends a DNS-over-HTTPS POST to Cloudflare or Google. The other provider serves as backup. |
| Resolver error | Tries the next provider and places the failed endpoint on a 30-second cooldown. A normal “name does not exist” reply is valid. |
| Public DNS outage | Rechecks the public resolvers, removes the VPN interface on failed health checks and retries about every 15 seconds. Android’s fallback DNS may be unencrypted. |
| Normal operation | Checks public DNS about once per minute and requests an earlier check when a lookup exhausts the pool. |
| Internet connection lost | Waits for a validated network. Changing DNS cannot repair a radio or ISP outage. |

Public endpoints are [Cloudflare](https://cloudflare-dns.com/dns-query) and [Google Public DNS](https://dns.google/dns-query). The preferred endpoint is tried first when available. Timings are approximate and depend on Android scheduling and network timeouts.

## Optional Smart DNS for AI services

Smart DNS starts **empty**. Standard DNS alone does not change your public IP or guarantee access to a service. If you already use a trusted Android Private DNS provider, copy its **hostname** into **Edit → Trusted DoT hostnames**. Enter up to four DNS-over-TLS hosts, separated by commas, in priority order. Do not enter URLs, IP addresses, passwords or tokens.

Example format using reserved placeholders only: `primary.example, backup.example`. Replace both with real servers. Each needs a valid TLS certificate for its hostname and support for port 853.

| Service | Domains and their subdomains |
| --- | --- |
| ChatGPT | `chatgpt.com`, `openai.com`, `oaistatic.com`, `oaiusercontent.com` |
| Claude | `claude.ai`, `claude.com`, `anthropic.com` |
| Gemini | `gemini.google.com` |

Only these lookups go to the optional hosts. UniDNS tries the next host on failure, then uses ordinary DNS. A Smart DNS provider can return a proxy address for a selected service. That connection may pass through the provider. Only add providers you trust. Other domains, including third-party sign-in pages, follow the ordinary DNS route.

**Check** makes an unauthenticated HTTPS HEAD request to the three public sites through the selected resolver path. HTTP 200–399 means a response or redirect. HTTP 403, 405 or 429 can reflect site policy, unsupported HEAD requests or rate limits. No response can indicate a DNS, network or TLS error. These checks do not log in, send prompts, verify account eligibility or trigger a switch based on HTTP status.

## Privacy and alpha limitations

- Language, DNS preference and optional hostnames stay in local app preferences. The app keeps counters in memory and has no analytics or query history.
- The active DNS provider can see queried names. Android’s underlying network resolves the names of custom DoT servers. The health check sends a lookup for `example.com`. Manual checks contact the three sites.
- The local virtual interface accepts IPv4 UDP DNS on port 53, including AAAA queries. IPv6 application traffic stays on the underlying network. TCP DNS, fragmented packets and oversized replies are outside the alpha scope.
- Apps with built-in DNS, cached answers, captive portals, enterprise domains and strict Android Private DNS may behave differently. If connectivity breaks, stop UniDNS and check Android’s Private DNS setting.
- This version uses built-in public endpoints and user-managed Smart DNS hosts. There is no remote host catalog or automatic APK updater. Test availability on your own network.

## Build and test

Use JDK 17, Android SDK Platform 35 and Build Tools 35.0.0. Point `ANDROID_HOME` at the SDK or set `sdk.dir` in a local `local.properties`. The Gradle wrapper downloads Gradle 8.11.1 and verifies its distribution checksum.

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug
```

On Windows use `gradlew.bat testDebugUnitTest lintDebug assembleDebug`. The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. Unit tests exercise DNS response validation, resolver failover, Smart DNS isolation, hostname input and packet handling without contacting external services.

### Device smoke test

- Switch EN → RU → EN while connected. Confirm the notification and screen change without dropping the VPN.
- Browse ordinary sites, then switch from Wi-Fi to mobile data and back. Check the resolver and query count.
- Use an unreachable test DoT host for the AI list. Ordinary sites should keep working. Clear the host after testing.
- On a controlled test network, make both public resolvers unreachable and check that Android DNS resumes. Restore connectivity and verify automatic recovery.
- Stop the service and verify the VPN icon disappears and the system Private DNS preference stays unchanged.
