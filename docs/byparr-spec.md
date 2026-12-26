# Byparr relay: specification

A fork of [Komikku](https://github.com/komikku-app/komikku) in which sources blocked by a Cloudflare challenge keep working by going through a self-hosted [Byparr](https://github.com/Darkaxt/Byparr) service.

## Background (measured 2026-12-26)

- Komikku solves challenges in a hidden WebView for at most 30 seconds and gives up when the challenge asks for a click.
- Byparr solved a challenged source in 20 seconds, but its clearance cookie, replayed with its user agent from another exit address, was challenged again. A phone is normally on another exit address, so copying the cookie into the app (the FlareSolverr method, also used by Suwayomi) is not a solution. Byparr has to fetch the content.
- Byparr's existing `/v1` starts a browser for every call and fails on images. The relay endpoint is specified in [Byparr issue 7](https://github.com/Darkaxt/Byparr/issues/7), which is the wire contract for this document.
- Extensions add their interceptors (image descrambling, rate limits, headers) after Komikku's Cloudflare interceptor. An answer returned by that interceptor alone would skip them.

## Requirements

**R1 Setting.** Settings > Advanced > Networking has a "Byparr address" entry. It accepts an http(s) base address, with or without a trailing slash or path, rejects anything else with a message, can be emptied to turn the feature off, and applies without a restart. A "Test Byparr" entry reports whether the service answers.

**R2 Off by default.** Without an address, network behaviour is upstream's.

**R3 Relay on challenge.** With an address set, a request answered by a Cloudflare challenge is fetched through the relay and its answer (status, headers, body, final URL) is given to the source as if the site had answered. This covers pages, JSON, form posts and images, for browsing, reading, library updates and downloads.

**R4 Extension interceptors run.** Application and network interceptors that an extension or a per-call client added after the Cloudflare interceptor run on relayed requests, in OkHttp's order.

**R5 Cookies.** The app's cookies for the site are sent, and the site's new cookies are stored, as on a direct connection.

**R6 Speed.** After a challenge, further requests to that host go straight to the relay for 30 minutes, without first collecting another 403. After that the direct route is tried again.

**R7 Fallback.** When the relay is unreachable or reports a failure, Komikku's own WebView solver runs as before, and its error is the one shown when that fails too. A host in relay mode whose relay fails is tried directly again.

**R8 Cancellation and time.** Cancelling a request cancels its relay request. The source's own call timeout still applies.

**R9 Privacy.** Only requests to challenged hosts are sent to Byparr. The address and cookies are not logged.

**R10 Own app.** The fork installs beside the original (own application id, name and signing key), and its updater follows this repository's releases, not upstream's. Releases are built and signed in GitHub Actions. Telemetry is off.

**R11 Maintainable.** Changes stay small and marked, so upstream releases merge easily. The branch `byparr` starts at a stable upstream tag.

## Plan

| Stage | Covers | Verification |
| --- | --- | --- |
| 1. App changes and tests | R1 to R9 in source; R10 identity, updater and workflow | unit tests against a local HTTP server standing in for the site and the relay; format check; release build in Actions |
| 2. Live check | R3, R4, R6 against the deployed relay | the real interceptor from a JVM test against a challenged site: a page and images; then the app itself with an extension on Android |
| 3. Release | R10, R11 | audit, signed APK verified (id, version, certificate), updater sees the release, a watch on upstream releases |

Stage 2 depends on the relay from Byparr issue 7. Status is in this repository's issues.

### Design

- `ByparrClient` (core/common) speaks the relay contract over its own plain `OkHttpClient`: no cookie jar, cache or Cloudflare interceptor.
- `CloudflareInterceptor` decides: relay mode or challenge goes to the relay, everything else is upstream's code.
- `RelayChain` implements `Interceptor.Chain`. It takes the calling client from OkHttp's `RealCall`, runs the application interceptors that follow the Cloudflare interceptor, applies cookies as OkHttp's bridge does, runs the network interceptors, and ends in the relay instead of a connection.

### Review focus

1. A source that descrambles images in an interceptor: pages come out readable.
2. The phone loses the tailnet while a host is in relay mode: reading falls back within the call timeout, no endless error.
3. Thirty images requested at once right after the first challenge: one solve, no duplicate work.
4. A post with a body that can be read only once: not sent twice.
5. A source whose interceptor retries or calls `proceed` more than once.

### Not included

- Handing clearance cookies to the app, for the reason above.
- The in-app WebView screen: it shows the site directly and solves by hand, as before.
