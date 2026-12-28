# Byparr support: specification

A fork of [Komikku](https://github.com/komikku-app/komikku) in which sources blocked by a Cloudflare challenge keep working by asking a self-hosted [Byparr](https://github.com/Darkaxt/Byparr) for the page.

## Background (measured 2026-12-26)

- Komikku solves challenges in a hidden WebView for at most 30 seconds and gives up when the challenge asks for a click. When it works it leaves a clearance cookie, and everything after it, images included, is as fast as normal.
- Byparr returned a challenged search page in full in about 20 seconds. Its clearance cookie, replayed with its user agent from another exit address, was challenged again. A phone is normally on another exit address, so the app has to use the page Byparr returns, not its cookie.
- Byparr runs one browser at a time (8 to 30 seconds per call), and an image request ends in a timeout. On the tested site the images come from another host that is not challenged, so they load directly.
- Extensions add their interceptors (image descrambling, rate limits, headers) after Komikku's Cloudflare interceptor. An answer returned by that interceptor alone would skip them.

## Requirements

**R1 Setting.** Settings > Advanced > Networking has a "Byparr address" entry. It accepts an http(s) base address with or without a trailing slash or `/v1`, rejects anything else with a message, and applies without a restart. "Remove Byparr address" turns the feature off. "Test Byparr" reports whether the service answers. The address is a private preference: backups only have it when sensitive settings are included.

**R2 Off by default.** Without an address, network behaviour is upstream's.

**R3 WebView first, then Byparr.** A challenge goes to Komikku's WebView solver first. When that fails, or the request is still challenged afterwards, Byparr fetches the page, and its status, body, content type and final URL are given to the source as if the site had answered. This covers GET, and POST with a repeatable text body, for browsing, reading, library updates and downloads. A challenge means Cloudflare stopped the request before the site saw it, so it can be sent again. A POST that the site answered with a redirect to a challenged page is not sent again, by the solver or by Byparr. When an interceptor sends several requests, Byparr gets only the one that was challenged, exactly as it was challenged, and once. JSON that the browser wrapped in a page is unwrapped.

**R4 No repeated waiting.** After the WebView failed for a host, challenges from that host go straight to Byparr for 30 minutes. The pause doubles each time the WebView fails again after one, up to a day, and starts at 30 minutes again once the site opened without Byparr. When Byparr fails, it is cut back to 30 minutes. A request that is not challenged never goes to Byparr.

**R5 Extension interceptors run.** Application interceptors that an extension added after the Cloudflare interceptor run on Byparr's answers too, in OkHttp's order. Network interceptors do not: they may count on a connection to the site, and there is none. An extension that turns the challenge into its own error before Komikku sees it behaves as in upstream.

**R6 Images.** Requests for images are not sent to Byparr, which cannot return them, and keep upstream's behaviour. Page and cover requests are marked as images where the app makes them; other requests count as images by their `Accept` header or file extension.

**R7 Errors.** When Byparr fails too, the user sees Komikku's usual Cloudflare message followed by the reason in the app's own words; what the service says is not shown, as it may contain its address.

**R8 Cancellation and time.** Cancelling a request cancels its Byparr call. The source's own call timeout (120 seconds in Komikku) still applies and covers the wait in Byparr's queue. A request that runs out of it fails with a timeout, and the next ones are not affected. Connecting to Byparr takes at most 10 seconds.

**R9 Privacy.** Only challenged requests of manga sources are sent to Byparr; trackers, sync, extension downloads and the updater never use it. They go with the source's own headers and form, which Byparr, the user's own service, passes to the site they were meant for. The app's cookies are left out, and requests with an `Authorization` header are not sent at all, nor are requests that a network interceptor changed on their way to the site (method, address, body or a login). A source that puts a token in a header of its own is not recognized as logged in. Redirects by the service are not followed. The address is not in errors or logs. Byparr's cookies are not stored in the app.

**R10 Own app.** The fork installs beside the original (own application id, name and signing key), and its updater follows this repository's releases. An update never continues in the file of another one. Releases are built and signed in GitHub Actions. Telemetry is off.

**R11 Maintainable.** Changes stay small and marked, so upstream releases merge easily. The branch `byparr` starts at a stable upstream tag.

**R12 Google Drive sync.** The released app signs in to Google with this fork's own OAuth client, which is published, so a sign-in doesn't expire after a week. It uses a return address of its own, so it and an original Komikku never take each other's sign-in. A sign-in that fails shows a message and doesn't crash the app. A build without the client says so and doesn't offer Google Drive. The sync data is separate from the original Komikku's.

**R13 Syncing while reading.** A sync in the background, whatever the service, shows its result only in the notification list, not over the page. It restores only what it brought from elsewhere, and progress made on this device while it runs is kept.

**R14 Rest when there is nothing to do.** No background job, connection or retry loop goes on without work to do: downloads end their job when they stop for any reason, and an automatic sync without a network waits for one instead of trying on a timer. This saves battery only where nothing is lost: syncs come as soon as before or sooner, and loading and downloading stay as fast.

## Plan

| Stage | Covers | Verification |
| --- | --- | --- |
| 1. App changes and tests | R1 to R9; R10 identity, updater and workflow | unit tests with fake site and Byparr servers; format check |
| 2. Live check | R3, R5 against a real Byparr | the client from a JVM test against a challenged site; then the signed release app on Android: set, test and remove the address, and read a challenged source |
| 3. Release | R10 to R14 | audit of the source, then the build in Actions; signed APK verified (id, version, certificate, no telemetry, installs beside Komikku); updater sees the release; a watch on upstream releases; Google accepts the client and return address, and a sign-in and sync on a device; unit tests of what a sync restores |

Status is in this repository's issues.

### Design

- `ByparrClient` (core/common) speaks FlareSolverr's `/v1` over its own plain `OkHttpClient`: no cookie jar, cache or Cloudflare interceptor. For a POST it has Byparr pass the challenge with a GET of the same address first, and send the form once.
- `ByparrInterceptor` sits right before `CloudflareInterceptor` in a client that only manga sources use (`NetworkHelper.sourceClient`). It lets upstream's solver try, and calls Byparr when that fails. During the pause it tags the request so that the solver returns the challenge instead of solving it.
- It then runs the application interceptors after the solver itself, with Byparr in the place of the network. The list comes from the calling client, through OkHttp's public but internal-package `RealCall.client`; an OkHttp update that moves it breaks the build, not the app. When the call is of another type, Byparr is not used.

### Review focus

1. A source that changes responses in an interceptor gets them for Byparr's answers too.
2. Byparr unreachable (phone off the tailnet): a clear error soon, not an endless wait.
3. A library update with many challenged requests to one host: they queue in Byparr, and the call timeout does not fail them all.
4. A POST body that can be read only once is not sent to Byparr, and a form the site already took is not repeated.
5. A source that parses JSON: Byparr returns the raw text, not HTML around it.

### Not included

- Fetching images through Byparr, and handing its clearance to the app, for the reasons above. A site whose image host is itself challenged works only when the WebView solver or a manual solve in the app's WebView succeeds.
- Logged-in sessions through Byparr: it starts a fresh browser for each call.
