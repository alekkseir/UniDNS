# UniDNS

**Automatic DNS failover for Android 9 and later** · 0.2.0-alpha · English / Russian

UniDNS keeps a backup DNS resolver ready on Wi-Fi and mobile data. If a resolver stops answering, the app tries another provider. If both public resolvers fail, it closes the local VPN interface so Android can use the network’s own DNS while UniDNS checks for recovery.

The app uses Android’s VPN permission to receive DNS queries on the phone. It installs one route to a virtual DNS address. Downloads, video, games and other application traffic keep using the underlying internet connection. UniDNS does not change the system **Private DNS** field or require root, a subscription or a server of your own.

## Find your way around

- **Home** shows connection status, DNS, scope and the last responses from ChatGPT, Claude and Gemini. Tap a result for the reason, DNS and HTTPS timings, and a retry. If a recent comparison found a better response for that site, you can switch the shared server. A Gemini pin is respected.
- **Servers** lets you compare the queue, expand a server for individual results, select a provider or edit the list.
- **Log** opens Diagnostics and includes DNS statistics, up to 20 recent DNS switches in the session and optional log export.
- **Settings** includes language, appearance, routing and check intervals. Choose active / full checks every 1 / 3, 2 / 5 (default) or 5 / 15 minutes while disconnected.

## Get started

1. Open [Android builds](https://github.com/alekkseir/UniDNS/actions/workflows/android.yml), choose a successful run on `main` and download **UniDNS-debug** under **Artifacts** while signed into GitHub. Extract the ZIP and open `app-debug.apk` on your phone. This is a test build. Different debug signing keys can require uninstalling an earlier build first, which clears preferences.
2. In Android network settings, set **Private DNS** to **Automatic**. On Samsung, look under **Connections → More connection settings → Private DNS**. Leave **Block connections without VPN** off. Android allows one VPN per profile, so starting UniDNS can disconnect another VPN.
3. Open UniDNS. Tap **EN** or **RU** in the header or in **Settings** to switch languages immediately. The sun or moon in the header changes the theme. Both choices are saved.
4. Optionally open **Servers → DNS settings** to choose separate public resolvers for **Wi-Fi / Ethernet** and **Mobile data** and add trusted Smart DNS hosts. Save your changes.
5. Tap **Connect**, review the DNS disclosure and approve Android’s VPN request. Allow notifications to access **Stop** from the notification. A VPN key icon is expected.
6. Look for **DNS is active** and open a site. The query counter tracks DNS requests handled by UniDNS. Cached names and apps using their own encrypted DNS may bypass the counter.
7. Tap **Stop** to return to Android networking. You can also use **Edit** while connected. Saving resets the local DNS session and runs a new health check.

For startup after a reboot, Android’s **Always-on VPN** setting can start UniDNS on supported devices. Keep lockdown off so ordinary traffic can still travel directly. Disable Always-on before stopping permanently.

## Stopping and reconnecting

**Stop** ends DNS processing and leaves the dashboard open. Turning off Wi-Fi and mobile data should show **Waiting for internet**. UniDNS waits for a validated network, then rechecks the resolver before rebuilding the local VPN. When two usable networks overlap, UniDNS checks the new one before retiring the old tunnel. If the old network disappears first, Android handles DNS until the new network passes its initial check. A network or settings change starts a fresh session with an empty address cache.

## What changed in 0.1.7

- **Separate network preferences.** An upgrade uses your previous public provider on both network types until you change one. Your Smart DNS list, Gemini pin and extended mode stay shared. No new resolver receives your queries automatically.
- **Adaptive timeouts.** Public DNS starts with a 2.6 s timeout on Wi-Fi / Ethernet and 4.5 s on mobile. Recent response times and failures adjust these within 2–6 s and 3.5–6 s respectively. These are per-attempt limits. A full lookup can take longer.
- **Burst handling.** UniDNS runs 8–16 exchanges at a time, queues up to 112 distinct outstanding queries and caps pending packets at 256. Compatible simultaneous requests share one upstream exchange. Each caller gets its own transaction ID and port. The app attempts to return SERVFAIL on overflow or after four seconds waiting in the queue.
- **Local cache.** Up to 256 positive IPv4 and IPv6 answers are kept in memory per tunnel. Entries are specific to the resolver and query. They expire at the shortest answer TTL or five minutes, whichever comes first. The remaining TTL decreases on cache hits. Negative replies, failures, signed records and requests with EDNS options are excluded. Health checks and manual tests bypass this cache. DNS over HTTPS uses pooled connections. UniDNS can also reuse an authenticated DNS-over-TLS connection to the same host within 20 seconds of its previous exchange.
- **DNS statistics.** Expand this row below the counters to see the network session duration, reply percentage, successful response times, errors, cache hits, merged requests and last DNS switch. Device counters include cache hits and valid negative DNS replies. The provider breakdown includes live upstream attempts and health checks, grouped by rule and network type, with smoothed latency. It stays in memory across handovers until you stop or edit settings. The app does not store Wi-Fi names, carrier identifiers or browsing history in this profile.

Starting with 0.1.2, Android 11 and newer can show a previous crash or application-not-responding event near the version label. The app reads its own recent process exit history locally. It shows the latest recorded crash or freeze from the last seven days, which may belong to a previous version. The time helps distinguish an old event from a new failure. No stack trace or process history is uploaded.

## Resolver behavior

| Situation | What UniDNS does |
| --- | --- |
| Start or network change | Waits for a validated non-VPN network and checks an A record for `example.com` before opening the DNS route. |
| Ordinary lookup in default mode | Sends a DNS-over-HTTPS POST to Cloudflare or Google. The other provider serves as backup. |
| Resolver error | Tries the next provider and temporarily skips the failed endpoint for that rule, starting at five seconds and doubling up to five minutes. Ordinary DNS accepts a normal “name does not exist” reply. AI lookups can try another provider. |
| Public DNS outage | Confirms a failed routine check before closing an active tunnel. When a real lookup exhausts its choices, UniDNS checks both public providers in parallel using only `example.com`. If both fail, the tunnel closes. The service retries after 5, 10, 20, 30 and then 60 seconds. Two consecutive successful rounds are required to reconnect. Android’s fallback DNS may be unencrypted. |
| Normal operation | Checks every minute initially, then every three minutes when stable or every five minutes with the screen off. Failed lookups trigger earlier checks. |
| Internet connection lost | Waits for a validated network. Changing DNS cannot repair a radio or ISP outage. |

Public endpoints are [Cloudflare](https://cloudflare-dns.com/dns-query) and [Google Public DNS](https://dns.google/dns-query). The preferred endpoint is tried first when available. Timings are approximate and depend on Android scheduling and network timeouts.

## Smart DNS for all domains

With the VPN stopped and trusted hosts saved, enable **Use the queue for other sites too** in Settings for the Windows-style shared queue. Any saved host can then receive domain names from any app. A Gemini pin still applies to Gemini alone. Editing the queue resets this opt-in. The older extended Gemini mode takes precedence and disables this option. Public DNS health checks, fallback and Android VPN limitations still apply.

## Optional Smart DNS for AI services

Smart DNS starts **empty**. Standard DNS alone does not change your public IP or guarantee access to a service. UniDNS supports a priority list of up to eight DNS-over-TLS hosts. Existing lists retain their order.

### Manage the list

- Open **Edit**. Tap a suggested hostname to append it. The optional shortcuts include [Pereval](https://github.com/amak-tech/pereval) (`free.pereval.top`) and [MagicDNS](https://magicdns.ru/) (`dns.magicdns.ru`). These providers advertise AI support. Availability depends on your network, region, account and app. Shortcuts are not automatically tested or selected.
- Choose **Add custom DNS**, enter a single trusted hostname, then tap **Check and add**. UniDNS accepts a hostname like `dns.example.org` or the form `tls://dns.example.org:853`. The example is a placeholder. IP addresses, DoH links, credentials, duplicate entries and other ports are rejected.
- The check uses the underlying network, verifies the TLS certificate for the hostname on port 853 and asks that server alone for an IPv4 address for `example.com`. It rejects invalid replies and common blocking addresses. A successful check only confirms that this DNS exchange worked. The new host appears last in the draft.
- Use **↑** to move an entry up. Tap **Remove** and confirm the hostname to remove it from the draft. Removing a shortcut leaves it available for later selection. To restore a custom host later, add and verify it again.
- **Save** applies the draft and restarts the DNS session if active. **Cancel** discards all changes, including confirmed removals. Saving without the pinned Gemini server clears its pin and extended mode. An empty list turns off the mobile rules and leaves public DNS in use.

### How automatic switching works

The current site selection leads the eligible queue. Without a selection the saved order applies. If the first server times out or cannot establish TLS, UniDNS immediately tries the next eligible entry. After two or more consecutive failures, a recently successful backup can take priority for up to a minute. Backup ranking considers latency, reliability and recency on this network type. The saved order is unchanged. The next eligible lookup retries the preferred host when its pause and temporary demotion expire. ChatGPT and Claude share a cooldown group. Gemini and extended-mode lookups each have separate groups. A network or settings change starts a fresh session.

UniDNS stops on the first acceptable reply. For AI names, NXDOMAIN or an empty A response without a CNAME advances to the next server without a cooldown. An empty AAAA response can be intentional. If the Smart DNS list is exhausted, UniDNS tries eligible public resolvers. To avoid a long chain of timeouts, the app stops starting additional Smart DNS attempts after six seconds and additional public attempts after nine seconds from the start of the lookup. The first public rescue attempt is still allowed when eligible. In-flight attempts can finish later. A specific Gemini pin bypasses all other Smart DNS entries for Gemini. Select **Use AI list order** for the full queue.

Switching works with recording off. DNS failover and scheduled website checks run independently. UniDNS does not read app errors such as Gemini 1060 or inspect browser traffic. No Android Private DNS setting is changed.

### Test each server

While connected, tap **Test DNS servers** to check every selected provider directly, including backups. Each receives A queries for `chatgpt.com` and `claude.ai`. The Gemini test uses `robinfrontend-pa.googleapis.com` when mobile rules are on and `gemini.google.com` otherwise. A pin limits this query to the chosen provider. Results are per server with no fallback and do not change priorities, cooldowns or device counters. An IPv4 reply does not verify a login or a chat response.

### Domains

| Service | Domains and their subdomains |
| --- | --- |
| ChatGPT | `chatgpt.com`, `openai.com`, `oaistatic.com`, `oaiusercontent.com` |
| Claude | `claude.ai`, `claude.com`, `anthropic.com` |
| Gemini | `gemini.google.com` |

By default only the listed domain groups use the optional hosts. UniDNS tries the next host on failure, then uses ordinary DNS. A Smart DNS provider can return a proxy address for a selected service. That connection may pass through the provider. Only add providers you trust. Other domains, including third-party sign-in pages, follow the ordinary DNS route unless you enable all-domain routing or extended mode.

### Gemini on Android

The public Gemini website and the Android app can use different hosts. A website response does not test the Android app. To try the mobile rules on a trusted network:

1. Keep Android Private DNS on **Automatic**. Open **Edit** in UniDNS. Select a trusted hostname or choose **Add custom DNS**. The nine shortcuts are third-party services. UniDNS never enables one without your selection or imports it from Android. A provider can support DNS-over-TLS without supporting Gemini.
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

**Auto-select** is on by default. Turn it off on Home to stop future scheduled website requests. Health checks still run. With an empty Smart DNS list the comparison uses both public providers for ordinary DNS. With Smart DNS configured it selects the AI resolver and respects the ordinary DNS mode and any explicit Gemini or extended-mode pin.

- By default, the VPN service checks the queue on connection and every five minutes. Between comparisons it refreshes the active server after two minutes, including the pinned Gemini path if configured. The timer shows the next check and full comparison. Each row has its own local completion time. Tap a site to see DNS and HTTPS times. Android may defer checks during sleep or network changes. Checks use mobile data and run for up to two providers at once.
- **Check** while disconnected previews results without changing DNS. While connected it can switch the server. **Use DNS** selects a responding server until a manual check, session change or failover. Existing connections and Android caches may keep an old route.
- Checks query the named resolver directly. They do not consume live cooldowns or device counters. They use HTTPS GET without credentials, redirects or scripts and examine up to 128 KiB of HTML for common English and Russian restrictions. Only HTTP 200 pages with text and no detected error count. A login redirect or an empty response gets no credit. Checks never establish signed-in access. Timings include DNS and HTTPS. HTML and redirect destinations are not logged.
- Rank by candidate page count, then responses under 2.5 seconds, then total time of candidate pages. A timing-only change requires at least 500 ms and 20% improvement. If all fail the current choice stays. Zero candidate pages trigger immediate comparison. Two consecutive partial failures or slowdowns trigger an early comparison. A pinned Gemini result is shown only on its own server and excluded from shared ranking.

## Capture a diagnostic log

Recording is off by default. To investigate a connection problem, start with the same network and provider that showed the problem.

1. Open **Log → Diagnostic log**. Leave **Include other domain names** off for a redacted report. Enable it for one capture only if you need to identify an unknown DNS name. This may expose unrelated browsing and background app activity.
2. Tap **Start recording**. You can start before connecting to include the VPN startup, network selection and first DNS check. A new recording replaces the previous local log.
3. Reproduce the problem once. Return to UniDNS and tap **Mark a problem**. The marker records the time you tapped it. If a separate app displays an error such as Gemini 1060, note the code separately. Optionally run **Check** to compare the three websites.
4. Tap **Stop recording** and **Save as TXT**. Choose a destination with the Android document picker. Review the file before sharing it. **Delete local log** clears the copy inside UniDNS. Exported copies remain in the destination you chose.

Recording stops after ten minutes or when the process exits. It can span VPN stops and network changes. UniDNS keeps up to two 256 KiB segments in private, backup-excluded storage. Earlier lines can roll off. After a crash, reopen the app and export the previous log before starting another recording. Recent queued events may be missing. A busy writer reports dropped events.

### Reading a log

Lines carry UTC timestamps. Follow a single lookup by its local id. The elapsed time is cumulative for that lookup. A failure followed by many cooldown skips may reflect just one failed connection.

| Field or event | Meaning |
| --- | --- |
| `origin=device`, `health`, `website`, `resolver_test` | Device lookup, public DNS health check, manual site check or direct per-server DNS test |
| `CUSTOM_DNS` | Manual hostname check result, without the provider hostname |
| `group`, `target`, `type` | Selected rule, service label and DNS record type, including A and AAAA |
| `attempt`, `failure`, `skip=cooldown` | A resolver attempt, a failed exchange or a temporary skip. DoT failures can identify bootstrap, TCP port 853, TLS or DNS I/O. |
| `fallback=public`, `answer`, `matching_records`, `result=exhausted` | Switch to ordinary DNS, validated DNS reply, count of records of the requested type or exhaustion of all choices |
| `HEALTH`, `reason`, `next_ms` | Check outcome and planned delay until the next check |
| `cache=hit`, `merged`, `queue_full`, `queue_expired` | Cache reuse, duplicates combined and overload signals |
| `switch_from`, `skip=retry_budget` | Previous provider and switch reason, or a retry skipped after the time budget |
| `NETWORK`, `VPN`, `TUN` | Network selection or loss, service state and virtual interface errors |
| `HTTPS`, `MARK` | Website check or user marker |

By default, the log keeps the known AI domain group or exact configured mobile API label and replaces unrelated domains with `other`. Built-in resolver names are visible. Custom resolvers use their position in the list. The report excludes answer IPs, raw DNS packets, exception text and HTTPS content. The optional domain setting can reveal sensitive names. UniDNS cannot read other apps’ traffic, private error messages, prompts or account status. It never uploads a report automatically.

## Privacy and alpha limitations

- Language, DNS preference and optional hostnames stay in local app preferences. Counters stay in memory. There is no analytics service. The optional diagnostic log is described above.
- The active DNS provider can see queried names. Android’s underlying network resolves the names of custom DoT servers. The health check sends a lookup for `example.com`. Manual and automatic site checks contact the three sites.
- The local virtual interface accepts IPv4 UDP DNS on port 53, including AAAA queries. IPv6 application traffic stays on the underlying network. TCP DNS, fragmented packets and oversized replies are outside the alpha scope.
- Apps with built-in DNS, cached answers, captive portals, enterprise domains and strict Android Private DNS may behave differently. If connectivity breaks, stop UniDNS and check Android’s Private DNS setting.
- This version uses built-in public endpoints and user-managed Smart DNS hosts. There is no remote host catalog or automatic APK updater. Test availability on your own network.

## Build and test

Use JDK 17, Android SDK Platform 35 and Build Tools 35.0.0. Point `ANDROID_HOME` at the SDK or set `sdk.dir` in a local `local.properties`. The Gradle wrapper downloads Gradle 8.11.1 and verifies its distribution checksum.

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug
```

For a separate **UniDNS Logs** test installation, run `./gradlew -PparallelInstall assembleDebug`. It uses the application ID suffix `.diagnostics` and separate settings. Stop the original VPN before connecting with the test installation.

On Windows use `gradlew.bat testDebugUnitTest lintDebug assembleDebug`. The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. Unit tests exercise DNS response validation, resolver failover, Smart DNS isolation, hostname input and packet handling without contacting external services.

### Device smoke test

- Add a custom DoT host, test invalid input and duplicates, reorder the list and check both cancel and confirm when removing the pinned host. Save, reopen and check the order.
- Record a failed connection, mark it, stop, export, reopen the TXT and verify redaction. Clear the local log and confirm the exported copy remains.
- Switch EN → RU → EN while connected. Confirm the notification and screen change without dropping the VPN.
- Pick different public providers for Wi-Fi and mobile data. Switch networks in both directions. Check the selected provider, DNS statistics and fresh session counters. Confirm a pinned Gemini host remains selected.
- Use an unreachable test DoT host for the AI list. Ordinary sites should keep working. Clear the host after testing.
- On a controlled test network, make both public resolvers unreachable and check that Android DNS resumes. Restore connectivity for one probe, interrupt it and verify that Android DNS stays active. Restore it again and verify reconnection only after two successful rounds.
- Disable both mobile data and Wi-Fi, wait for **Waiting for internet**, then reconnect. Check that the dashboard stays open and restarts DNS.
- Stop the service and verify the VPN icon disappears and the system Private DNS preference stays unchanged.
