# Releasing Komikku Byparr

This fork is Komikku's stable release plus Byparr support ([specification](docs/byparr-spec.md)). Work happens on the branch `byparr`. `master` is upstream's and is never pushed to.

## Take in a new upstream release

1. `git fetch upstream --tags`, then merge the stable tag (`vX.Y.Z`) into `byparr`. Our changes in upstream's files are between `KMK -->` and `KMK <--` marks or in `Byparr*` files.
2. Delete upstream's workflows again if the merge brings any back. `.github/workflows/release.yml` is ours.
3. Check these by hand, because a clean merge can still break them:
   - `NetworkHelper.sourceClient`: `ByparrInterceptor` is right before `CloudflareInterceptor`, and only `HttpSource` uses this client.
   - `CloudflareInterceptor`: it honours `ByparrAttempt`, and each of its failures carries the challenged request (`CloudflareBypassException`).
   - `ByparrInterceptor` uses OkHttp's internal `RealCall.client`. An OkHttp update that moves it fails the build.
   - Page and cover requests are still marked with `asImageRequest`.
   - `app/build.gradle.kts`: application id `app.komikku.byparr`, and the updater follows this repository.
4. Take upstream's Gradle, Android Gradle plugin and Kotlin versions with the merge. When upstream's plugins support the newest stable Gradle, set the wrapper to that (`distributionUrl` and `distributionSha256Sum`) in the same change. Don't move the toolchain between merges.
5. Set the version in `app/build.gradle.kts`: `versionName` is upstream's with a fourth part (`1.14.2` becomes `1.14.2.1`), `versionCode` is upstream's times 100 plus that part.

## Check

A push to `byparr` runs the format check, the app tests and the library tests. `ByparrLiveTest` runs only where `BYPARR_URL` holds a Byparr address; it needs a site that is challenged at the time.

## Release

1. Push the reviewed commit and wait for its checks.
2. Tag that commit `v<versionName>` and push the tag. The workflow refuses a tag that differs from `versionName`. It builds and signs the APKs and creates a draft release.
3. Verify the draft's APKs: application id, version, and the signing certificate, SHA-256 `B5:C8:41:3D:3F:CE:FF:81:96:E6:BE:5F:ED:ED:C2:3B:FA:07:D4:2B:CA:E9:F8:EC:0B:F9:46:63:32:6C:AD:E0`. An APK with another certificate can't update an installed app.
4. Write the notes and publish. The app's updater only sees published releases.

The signing key is in the repository's Actions secrets `SIGNING_KEY`, `ALIAS`, `KEY_STORE_PASSWORD` and `KEY_PASSWORD`. The maintainer keeps the original; the secrets can't be read back.
