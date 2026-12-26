# Byparr support: specification

A fork of [Komikku](https://github.com/komikku-app/komikku) in which sources blocked by a Cloudflare challenge keep working by asking a self-hosted [Byparr](https://github.com/Darkaxt/Byparr) (or another FlareSolverr-compatible service) for the page.

## Background (measured 2026-12-26)

- Komikku solves challenges in a hidden WebView for at most 30 seconds and gives up when the challenge asks for a click. When it works it leaves a clearance cookie, and everything after it, images included, is as fast as normal.
- Byparr returned a challenged search page in full in about 20 seconds. Its clearance cookie, replayed with its user agent from another exit address, was challenged again. A phone is normally on another exit address, so the app has to use the page Byparr returns, not its cookie.
- Byparr runs one browser at a time (8 to 30 seconds per call), and an image request ends in a timeout. On the tested site the images come from another host that is not challenged, so they load directly.
- Extensions add their interceptors (image descrambling, rate limits, headers) after Komikku's Cloudflare interceptor. An answer returned by that interceptor alone would skip them.

## Requirements

**R1 Setting.** Settings > Advanced > Networking has a "Byparr address" entry. It accepts an http(s) base address with or without a trailing slash or `/v1`, rejects anything else with a message, and applies without a restart. "Remove Byparr address" turns the feature off. "Test Byparr" reports whether the service answers.

**R2 Off by default.** Without an address, network behaviour is upstream's.

**R3 WebView first, then Byparr.** A challenge goes to Komikku's WebView solver first. When that fails, or the request is still challenged afterwards, Byparr fetches the page, and its status, body, content type and final URL are given to the source as if the site had answered. This covers GET, and POST with a text body, for browsing, reading, library updates and downloads.

**R4 No repeated waiting.** After the WebView failed for a host, challenges from that host go straight to Byparr for 30 minutes. A request that is not challenged never goes to Byparr.

**R5 Extension interceptors run.** Application and network interceptors that an extension or a per-call client added after the Cloudflare interceptor run on Byparr's answers too, in OkHttp's order.

**R6 Images.** Requests for images are not sent to Byparr, which cannot return them. They keep upstream's behaviour.

**R7 Errors.** When Byparr fails too, the user sees Komikku's usual Cloudflare message followed by Byparr's reason.

**R8 Cancellation and time.** Cancelling a request cancels its Byparr call. The source's own call timeout still applies.

**R9 Privacy.** Only challenged requests are sent to Byparr, with the source's headers but without the app's cookies. The address is not logged. Byparr's cookies are not stored in the app.

**R10 Own app.** The fork installs beside the original (own application id, name and signing key), and its updater follows this repository's releases. Releases are built and signed in GitHub Actions. Telemetry is off.

**R11 Maintainable.** Changes stay small and marked, so upstream releases merge easily. The branch `byparr` starts at a stable upstream tag.

## Plan

| Stage | Covers | Verification |
| --- | --- | --- |
| 1. App changes and tests | R1 to R9; R10 identity, updater and workflow | unit tests with fake site and Byparr servers; format check; release build in Actions |
| 2. Live check | R3, R5 against a real Byparr | the client from a JVM test against a challenged site; then the app with an extension on Android |
| 3. Release | R10, R11 | audit; signed APK verified (id, version, certificate); updater sees the release; a watch on upstream releases |

Status is in this repository's issues.

### Design

- `ByparrClient` (core/common) speaks FlareSolverr's `/v1` over its own plain `OkHttpClient`: no cookie jar, cache or Cloudflare interceptor. POST sets `replayPostOnChallenge`, because a challenged POST never reached the site.
- `CloudflareInterceptor` keeps upstream's code as the first attempt and calls Byparr after it.
- `ByparrChain` implements `Interceptor.Chain`. It takes the calling client from OkHttp's `RealCall`, runs the application interceptors after the Cloudflare interceptor, then the network interceptors, and ends in Byparr instead of a connection.

### Review focus

1. A source that changes responses in an interceptor gets them for Byparr's answers too.
2. Byparr unreachable (phone off the tailnet): a clear error soon, not an endless wait.
3. A library update with many challenged requests to one host: they queue in Byparr, and the call timeout does not fail them all.
4. A POST body that can be read only once is not sent to Byparr.
5. A source that parses JSON: Byparr returns the raw text, not HTML around it.

### Not included

- Fetching images through Byparr, and handing its clearance to the app, for the reasons above. A site whose image host is itself challenged works only when the WebView solver or a manual solve in the app's WebView succeeds.
- Logged-in sessions through Byparr: it starts a fresh browser for each call.
