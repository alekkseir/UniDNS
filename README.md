# UniDNS

**Automatic DNS failover for Android 9 and later** · 0.1.4-alpha · English / Russian

UniDNS keeps a backup DNS resolver ready on Wi-Fi and mobile data. If a resolver stops answering, the app tries another provider. If both public resolvers fail, it closes the local VPN interface so Android can use the network’s own DNS while UniDNS checks for recovery.

The app uses Android’s VPN permission to receive DNS queries on the phone. It installs one route to a virtual DNS address. Downloads, video, games and other application traffic keep using the underlying internet connection. UniDNS does not change the system **Private DNS** field or require root, a subscription or a server of your own.

## Get started

1. Open [Android builds](https://github.com/alekkseir/UniDNS/actions/workflows/android.yml), choose a successful run on `main` and download **UniDNS-debug** under **Artifacts** while signed into GitHub. Extract the ZIP and open `app-debug.apk` on your phone. This is a test build. Different debug signing keys can require uninstalling an earlier build first, which clears preferences.
2. In Android network settings, set **Private DNS** to **Automatic**. On Samsung, look under **Connections → More connection settings → Private DNS**. Leave **Block connections without VPN** off. Android allows one VPN per profile, so starting UniDNS can disconnect another VPN.
3. Open UniDNS. Tap **EN** or **RU** to switch languages immediately. The app starts in English and remembers your choice.
4. Optionally tap **Edit** to select the preferred public resolver and add trusted Smart DNS hosts. Save your changes.
5. Tap **Connect**, review the DNS disclosure and approve Android’s VPN request. Allow notifications to access **Stop** from the notification. A VPN key icon is expected.
6. Look for **DNS is active** and open a site. The query counter tracks DNS requests handled by UniDNS. Cached names and apps using their own encrypted DNS may bypass the counter.
7. Tap **Stop** to return to Android networking. You can also use **Edit** while connected. Saving resets the local DNS session and runs a new health check.

For startup after a reboot, Android’s **Always-on VPN** setting can start UniDNS on supported devices. Keep lockdown off so ordinary traffic can still travel directly. Disable Always-on before stopping permanently.

## Stopping and reconnecting

**Stop** ends DNS processing and leaves the dashboard open. Turning off Wi-Fi and mobile data should show **Waiting for internet**. UniDNS waits for a validated network, then rechecks the resolver before rebuilding the local VPN. A brief transition between Wi-Fi and cellular can reset counters.

Starting with 0.1.2, Android 11 and newer can show a previous crash or application-not-responding event near the version label. The app reads its own recent process exit history locally. It shows the latest recorded crash or freeze from the last seven days, which may belong to a previous version. The time helps distinguish an old event from a new failure. No stack trace or process history is uploaded.

## Resolver behavior

| Situation | What UniDNS does |
| --- | --- |
| Start or network change | Waits for a validated non-VPN network and checks an A record for `example.com` before opening the DNS route. |
| Ordinary lookup in default mode | Sends a DNS-over-HTTPS POST to Cloudflare or Google. The other provider serves as backup. |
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

By default only the listed domain groups use the optional hosts. UniDNS tries the next host on failure, then uses ordinary DNS. A Smart DNS provider can return a proxy address for a selected service. That connection may pass through the provider. Only add providers you trust. Other domains, including third-party sign-in pages, follow the ordinary DNS route unless you explicitly enable extended mode.

### Gemini on Android

The public Gemini website and the Android app can use different hosts. A website response does not test the Android app. To try the mobile rules on a trusted network:

1. Keep Android Private DNS on **Automatic**. Open **Edit** in UniDNS. Select a trusted hostname, or type your own. The four quick options are independent third-party services. UniDNS never enables one without your selection or imports it from Android. A provider can support DNS-over-TLS without supporting Gemini.
2. Enable **Gemini on Android** and **Save**. This optional rule sends only these additional exact hostnames to the selected providers: `robinfrontend-pa.googleapis.com`, `proactivebackend-pa.googleapis.com`, `assistant-s3-pa.googleapis.com`, `assistantfrontend-pa.googleapis.com` and `generativelanguage.googleapis.com`. It does not cover all Google APIs. The list is experimental and may change.
3. On the dashboard choose **DNS for Gemini**. Select a trusted resolver that already works for you in Android Private DNS. Leave **Extended DNS mode** off for the first test. Save, wait for **DNS is active**, reopen Gemini and send a short message. Your selection affects the Gemini website and the five API hosts only. ChatGPT and Claude keep the original priority list. Choose **Use AI list order** to restore the previous behavior.
4. Return to UniDNS. The device counter covers DNS lookups for the Gemini site and the mobile API hosts. The separate **Check** button does not increment it. Other apps can query those names too. Zero means no matching lookup was seen in this session. Apps can reuse cached connections, use other domains or resolve names independently.
5. The latest lookup shows the resolver that answered. A pinned host falls back to public DNS on DNS failure instead of silently trying another Smart DNS host. Without a pin, the AI list is tried in order. A successful DNS answer does not establish that the account or service is accessible. See [Google’s explanation of code 1060](https://support.google.com/gemini/answer/18647528) and [mobile availability](https://support.google.com/gemini/answer/14579026).

### Diagnosing Gemini error 1060

Version 0.1.4 adds `robinfrontend-pa.googleapis.com` to the optional Android rules. This endpoint appears in [Android user reports](https://docs.controld.com/discuss/68e92104273457f77ba2bbb2) and the [community domain list](https://github.com/v2fly/domain-list-community/blob/master/data/google-deepmind). In 0.1.3 selective mode it used public DNS. Extended mode already covered it as an ordinary lookup. The new rule also applies to existing users with **Gemini on Android** enabled.

After connecting, reopen Gemini, send a message and check **Android API (Robin)**. [Google hosts Gemini in the Google app on Android](https://support.google.com/gemini/answer/13594961). If a connection persists, restart the Google app as well. You do not need to clear app data.

- **Zero lookups** means the VPN saw no completed DNS exchange for that exact host. It cannot tell whether an app used a cached connection, a different host or another resolver.
- **Smart DNS** or **Public fallback** identifies the resolver for the latest IPv4 or IPv6 lookup separately. An empty IPv6 answer can be normal when IPv4 is available. The counter includes other DNS record types for this same host.
- The panel uses in-memory counters and does not issue extra requests. A resolver name alone cannot tell you whether it returned a proxy address or whether Google accepted a message.

### Optional comparison with Android Private DNS

If Gemini works with a particular system Private DNS host but fails in selective mode, open **DNS for Gemini**, select that host and turn on **Extended DNS mode**. Confirm the disclosure only if you trust this provider with the domain names of other apps and sites. The provider may proxy connections. This option stays active across restarts. Turn the switch off and save to return to selective mode. Removing the host or disabling mobile rules also clears this option.

| Lookup | Selective mode with a pin | Extended mode |
| --- | --- | --- |
| Gemini website and listed APIs | Pinned host | Pinned host |
| ChatGPT and Claude | Original AI list | Original AI list |
| Other device lookups seen by UniDNS | Public DNS | Pinned host |
| Health checks and emergency fallback | Public DNS | Public DNS |

The extended counter includes requests from unrelated apps. UniDNS never attributes a lookup to a specific app. This comparison still uses a local VPN, with the transport and caching limits below. It does not exactly reproduce Android Private DNS. DNS changes cannot guarantee a change in regional availability.

### Website checks

Each website has its own DNS result. **Check** makes an unauthenticated HTTPS HEAD request to the three public sites through the selected resolver path. HTTP 200–399 means a response or redirect. HTTP 403, 405 or 429 can reflect site policy, unsupported HEAD requests or rate limits. No response can indicate a DNS, network or TLS error. These checks do not log in, send prompts, verify account eligibility or trigger a switch based on HTTP status.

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
- Disable both mobile data and Wi-Fi, wait for **Waiting for internet**, then reconnect. Check that the dashboard stays open and restarts DNS.
- Stop the service and verify the VPN icon disappears and the system Private DNS preference stays unchanged.
