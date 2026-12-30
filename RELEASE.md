# Releasing Komikkur

This fork is Komikku's stable release plus Byparr support ([specification](docs/byparr-spec.md)). Work happens on the branch `byparr`. `master` is upstream's and is never pushed to.

## Take in a new upstream release

1. `git fetch upstream --tags`, then merge the stable tag (`vX.Y.Z`) into `byparr`. Our changes in upstream's files are between `KMK -->` and `KMK <--` marks or in `Byparr*` files.
2. Delete upstream's workflows again if the merge brings any back. `.github/workflows/release.yml` is ours.
3. Check these by hand, because a clean merge can still break them:
   - `NetworkHelper.sourceClient`: `ByparrInterceptor` is right before `CloudflareInterceptor`, and only `HttpSource` uses this client.
   - Trackers that call a server with its source's client (Komga, Suwayomi, MangaDex) take it through `withoutByparr()`. `MdList` searches and reads details through the MangaDex extension, inside `withoutByparr { }`, which works because `sourceClient` has the listener `WithoutByparr`. Look for new ones: `grep -rn "\.client\b" app/src/main/java/eu/kanade/tachiyomi/data/track`.
   - `CloudflareInterceptor`: it honours `ByparrAttempt`, and each of its failures carries the challenged request (`CloudflareBypassException`).
   - `ByparrInterceptor` uses OkHttp's internal `RealCall.client`. An OkHttp update that moves it fails the build.
   - Page and cover requests are still marked with `asImageRequest`.
   - Google Drive: `GoogleDriveService.REDIRECT_URI` and the scheme of `GoogleDriveLoginActivity` in the manifest are both `app.komikku.byparr`, not upstream's.
   - `MangaRestorer.restoreChapters`: in a sync, a chapter that `hasProgressSince` the synced copy is skipped before anything else is compared.
   - `ExtensionApi.checkForUpdates` uses `ExtensionManager.loadedExtensions` and doesn't load all extensions again.
   - Scores ([specification](docs/scores-spec.md)): every place that shows covers of titles (Browse, global search, feeds, related titles, recommendations, library) still hands its title to the score code (`grep -rn "ScorePlacement\." app/src/main`), and a new place of upstream's gets it too. With no server set nothing changes: `ScorePicturesTest` compares the pictures with scores off.
   - Comments ([specification](docs/comments-spec.md)): the title page on phone and tablet still shows the preview below the description and "Comments" in its menu; the page between chapters has its button in the paged and the strip viewers, and the reader's bar has its own (`grep -rnE "TitleCommentsPreview|ChapterEndComments|CommentsSheet|CommentsScreen\(" app/src/main`). `ReaderCommentsTest` runs the viewers.
   - Automatic tracking ([specification](docs/tracking-spec.md)): every place that adds a title to the library, and the opening of a title's page, still calls `linkInBackground` after the title is saved (`grep -rn "linkInBackground\|bindEnhancedTrackers" app/src/main`); a new way of upstream's gets it too. `TrackInfoDialog` still remembers a removed link.
   - `app/build.gradle.kts`: application id `app.komikku.byparr`, and the updater follows this repository.
4. Take upstream's Gradle, Android Gradle plugin and Kotlin versions with the merge. When upstream's plugins support the newest stable Gradle, set the wrapper to that (`distributionUrl` and `distributionSha256Sum`) in the same change. Don't move the toolchain between merges. Android Gradle plugin 8.13 fails on Gradle 9.6 and newer, so with it the newest 9.5 is the limit.
5. Set the version in `app/build.gradle.kts`: `versionName` is upstream's with a fourth part that counts our releases and starts at 1 again for each upstream version (`1.14.2.6`, then `1.14.3.1`). `versionCode` goes up by one with every release and never starts again.

## Check

A push to `byparr` runs the format check, the app tests and the library tests. `ByparrLiveTest` runs only where `BYPARR_URL` holds a Byparr address; it needs a site that is challenged at the time.

## Release

1. Push the reviewed commit and wait for its checks.
2. Tag that commit `v<versionName>` and push the tag. The workflow refuses a tag that differs from `versionName`. It builds and signs the APKs and creates a draft release.
3. Verify the draft's APKs: application id, version, and the signing certificate, SHA-256 `B5:C8:41:3D:3F:CE:FF:81:96:E6:BE:5F:ED:ED:C2:3B:FA:07:D4:2B:CA:E9:F8:EC:0B:F9:46:63:32:6C:AD:E0`. An APK with another certificate can't update an installed app.
4. Write the notes and publish. The app's updater only sees published releases.

## Google sign-in

Google Drive sync uses the OAuth client "Komikkur Android" in the Google Cloud project `komikkur`: type Android, package `app.komikku.byparr`, SHA-1 of the signing certificate `9D:26:5D:2C:50:45:B1:62:71:53:C3:A7:FF:0C:91:26:C3:A5:14:D8`, custom URI scheme on. The consent screen is in production, asks only for `drive.appdata` and `drive.file`, and links to [the privacy policy](docs/privacy.md), so that file has to stay where it is. The client's JSON is the Actions secret `GOOGLE_CLIENT_SECRETS`, which the workflow writes to `app/src/main/assets/client_secrets.json`; it can be downloaded again from the project. A client of this type has no password.

## Signing key

The signing key is in the repository's Actions secrets `SIGNING_KEY`, `ALIAS`, `KEY_STORE_PASSWORD` and `KEY_PASSWORD`. The maintainer keeps the original; the secrets can't be read back.
