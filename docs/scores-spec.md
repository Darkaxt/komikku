# Scores on covers and title pages: specification

Komikku Byparr shows what readers on several sites think of a title, on its cover and on its page. The scores and the rated covers come from the user's own server, Manga Scores, which does for manga, manhwa, webtoons and comics what mdblist (scores) and RPDB (posters with ratings) do for films and series.

## Request (the owner's words, 2026-12-29)

> is there any way to get scoring system for the mangas/comics/webtoons... For example for movies and series I have mdblist which provides the score from many different platforms and that way I can discern relevant from slop, but in Komikku I don't belive I have anything similar. At most, the indexing services provide an score but that is not easy to see

> This is a sample of the presentation layer shown in Nuvio

(four pictures: three title pages with a row of site logos and scores, and one row of posters with three logo-and-percentage chips along the bottom edge of each)

> lets try it

"lets try it" answered a proposal with a logo row on the title page, chips on covers in browse, search, recommendations and library, no chips without a reliable match, a match that can be corrected by hand, and no dimming or hiding of low scores. About where the scores come from he then said:

> why can we not make the phone resolve from that site you mentioned directly?

> I mean, I have a server on oracle and a minipc, so build a custom web server wouldn't cost that much and we could implement a proper infra.

> The idea is to have it behave like RPDB for the cover generation and IMDBList for the scoring system

The owner's standing requests about the whole product are listed in the [comments specification](comments-spec.md#standing-requests-about-the-product).

## What the originals offer

**Nuvio** (mdblist module, title page, posters):

| In Nuvio | Here |
| --- | --- |
| Row of logo and score per site on the title page, only sites with a score, each in its own scale | S5 |
| Ratings on or off as a whole, without losing the choices below it | S8 |
| Each site on or off; the order of the sites | S8 |
| Rated posters chosen per screen (home, library, search, details and so on) | S8 |
| Chips along the bottom of posters: logo and percentage, up to three | S6, V4 |
| Account or API key | S8, V2 |
| Ratings in the large banner of the home screen | Komikku has no such banner |
| Credit to mdblist | S10 |
| Scores in each site's colour | White or theme text colour; the logo tells the sites apart, so nothing depends on seeing colours |

**mdblist**, its calls about scores (watch history, lists, scrobbling, discussions and accounts are tracking or community functions; Komikku has tracking services for that, and the request is about the scores):

| In mdblist | Here |
| --- | --- |
| `GET /{provider}/{type}/{id}/`: ids, title, year, type, score, ratings per source | V3 |
| `POST /{provider}/{type}/` with up to 200 ids | V3 |
| `POST /rating/{type}/{source}`: one source for many ids | V3 |
| `GET /search/{type}`: query, year, limit, `limit_by_score`, `sort_by_score` | V3 |
| Two combined scores, `score` and `score_average` | V3 |
| `GET /catalog/{type}` with `score_min` and `score_max` (0 to 100), year, sorting and pages | V3 |
| Key as `apikey` in the address | V2 |

**RPDB**, its posters:

| In RPDB | Here |
| --- | --- |
| `/{key}/{idType}/{posterType}/{id}.jpg`; `isValid`; `requests` | V2, V4 |
| `rating-order` with `order=` | V4 |
| `fallback=true`: the plain poster when there is no rating | V4 |
| Themes (bar, blocks, rounded blocks, boxes, sharp blocks, stripes, and light ones) | V4 |
| Position, opacity, colour, type, roundness, padding, margin and stroke of the bar; skew; font size, weight, style and colour; logo style | V4 |
| Image sizes medium, large, very large | V4 |
| `custom-poster` with `img=`: ratings on a picture of one's own | V4 |
| Poster in another language (`lang`), choice of another poster | V4, where MangaBaka has more than one cover |
| Labels; badges with number and position | V4, with badges that exist for manga: type, status, year, country flag, content rating. Video quality, HDR, sound and streaming badges have no meaning for a book |
| Certificate, Metacritic and Rotten Tomatoes poster types | `rating-order` with one site does the same; those sites don't rate manga |
| Textless posters, backdrops and logos | MangaBaka has none of these pictures for manga |
| Tiers and monthly limits | One user's own server; the counter stays (V2) |

## Where it applies

| Place | Requirement |
| --- | --- |
| Browse a source, popular, latest, search in a source: compact, comfortable, panorama and list | S6 "Browse" |
| Global search, feeds, a source's home rows | S6 "Search and feeds" |
| Related titles and recommendations, as a row and as a full page, panorama too | S6 "Recommendations" |
| Library: compact, comfortable, cover-only, panorama and list | S6 "Library" |
| Title page on phones and tablets | S5 |
| E-Hentai's own list layout | Not applicable: galleries are not in the rating sites, and the layout shows the site's own rating |
| History, updates, upcoming, library update errors, widgets, notifications | Not applicable: they list titles the user already follows, not titles to choose from. They keep the source's cover |
| Duplicate and migration dialogs | Not applicable: every candidate is the same title, and the source's own cover helps to tell them apart |
| Search in a tracking service | Not applicable: it lists that service's own entries, with its own score |

## The server: Manga Scores

A repository of its own, a container on the user's server behind its existing HTTPS gateway.

**V1 Data.** Once a night it takes MangaBaka's public database (411 MB) and builds its own: titles, alternative titles, authors, type, year, status, cover addresses, ids, popularity and the scores of MyAnimeList, AniList, MangaUpdates, Kitsu, Anime-Planet and Anime News Network. Shikimori is left out because it lists MyAnimeList's titles and its scores nearly repeat them. The new database is checked (number of titles, known titles) and swapped in whole; a failed night keeps the old one and shows in `/health`. A title that somebody opens gets its current scores from MangaBaka by id, at most once an hour per title and within its request limit.

**V2 Access.** Only with a key, in the RPDB place of the address, as `apikey`, or in a header; the app uses the header. `/{key}/isValid`, `/{key}/requests`, and `/health` without a key and without details. Wrong keys are slowed down. Keys are not in logs. Titles asked for are not logged.

**V3 Scores.** The mdblist calls above with `manga` as the type and the providers `mangabaka`, `anilist`, `mal`, `mangaupdates`, `kitsu`. An answer has ids, title, year, type, `score_average` (the plain mean of the sites' percentages), `score` (the same mean, drawn towards the average of all titles when few sites or few readers rated it) and `ratings` with source, value in the site's own scale, score in percent and the link to the site. `score_min` and `score_max` include their bounds; a value outside 0 to 100 or a minimum above the maximum is refused; titles without scores are only in the catalog when no bound is given. In addition `POST /match`: up to 200 items, each with a reference, a title and, when known, author and ids; it answers all of them with the matched entry, its scores and a cover version, or "no match", or "matched, no scores yet".

**V4 Rated covers.** The RPDB addresses above with those providers as id types. The picture is MangaBaka's cover, or the one given with `img=`. Default look: dark rounded chips along the bottom with logo and percentage in white, up to three, for the first sites in the order that have a score. The parameters keep RPDB's names and values. The caller can give the shape in which the picture will be shown (`aspect`): the picture is then cut to it on the server, around its centre, before the chips are drawn, so that no later cropping takes chips away. Two chips fit and are readable on a cover 96 dp wide, three from 130 dp. Finished pictures are kept on disk up to a fixed size. `img=` only fetches pictures over http(s) from public addresses, checked again after each redirect, with limits for size, pixels and time.

**V5 Matching.** In this order: ids the caller knows; the title. Titles are compared after normalizing (NFKC, bracket endings such as "(Official)" dropped, lower case, only letters and digits), against main and alternative titles, never by similarity. Novels never match. When several entries share the title: the author decides if exactly one has it; then a series goes before a one-shot; then a main title before an alternative one; then five times better popularity rank; otherwise no match. Entries without scores take part, so that a new comic never gets the scores of an older one with the same title. An author who differs never rejects the only entry. Conflicting ids: no match by id, the title decides among those entries. Measured with 1,500 MangaDex titles of known ids: at most 1.5% wrong in each sample.

**V6 Running.** Small container, read-only, without rights, limits for memory and processor; restarts by itself; one compose file; backups are not needed as everything can be made again. A scheduled check asks `/health` every six hours and wakes the maintainer when the answer changes. Nothing else on that server is changed.

## The app

**S3 Asking the server.** The app asks once for all titles that come on the screen together, remembers answers on the device (scores for a day before asking again, kept without a connection), and never repeats a question that is still open. Opening a title always asks for that one entry with `refresh=true`, also when a remembered answer is shown meanwhile; the server asks MangaBaka at most once an hour per title. New scores replace the remembered ones everywhere, with a new cover version, so the cover follows when the user goes back. If the server doesn't answer within seconds, covers and pages look as without scores and the app waits a few minutes before trying again; there is no error message over the screen. Only the title, author and ids go to the user's own server, never to anyone else; the address of a cover goes there too, but only when the user chose the source's own picture (S6).

**S4 Which entry.** A link the user made; ids of its tracking services; ids in the source's own data (MangaDex) or in the address of a recommendation (AniList, MyAnimeList, MangaUpdates); then title and author. The first two go before anything the server guesses.

**S5 Title page.** Below the status line, a row with logo and score of each site that is on and has a score, in the chosen order and in the site's own scale: MyAnimeList, MangaUpdates and Anime News Network out of 10 with one decimal, AniList and Kitsu in percent, Anime-Planet out of 5 with one decimal. The row wraps instead of cutting scores off, and each score reads out as site and score. The app draws it, so it follows theme and text size. Tapping it opens "Scores": the matched entry with cover, title, type and year, a link to MangaBaka, choose another entry by search, "No scores for this title", and back to automatic. "Scores" is also in the page's menu whenever a server is set, so it can be reached when the row is empty, hidden or switched off.

**S6 Covers.** Where the place is switched on and the title has a match with scores, the rated cover from the server stands in for the source's cover. While it loads, when it fails, and without a match the source's cover is shown, and a cover doesn't change more than once. The app's stored cover, its address, covers the user set by hand, backups and sync stay as they are; a cover set by hand and local titles are never replaced. The rated cover keeps the size and shape of the place it stands in: the app sends that shape (upright, or wide in panorama layouts, whose shape still follows the source's cover), and a new picture never changes the layout. On covers narrower than 130 dp there are two chips, from 130 dp up to three; a site without a score is skipped, not left empty. With the picture set to the source's own, the app sends the cover's address only when it is an ordinary http(s) address without a login: no user name or key in it, no local network, and not from a source that needs headers of its own, a cookie or Byparr for its covers. The server fetches it without cookies. Anything else, and any failure, gives MangaBaka's picture, and the source's cover if that fails too. Chips stay clear of what the app draws on covers: at the bottom in general; in a column at the left edge between the badges and the title in the compact grid and wherever the "continue reading" button shows. In list layouts, whose covers are too small, the app shows up to two scores as text chips before the badges, and the title keeps at least half of the width.

**S7 Speed.** Scrolling stays as smooth as before: no question on the main thread, no jumps in the layout. Without a server or with scores off, nothing is asked, loaded or kept in memory.

**S8 Settings.** Settings > Appearance > Scores: address and key of the server with "Test" (private preferences: in a backup and in a sync only when sensitive settings are included, like the Byparr address), the main switch, then title page, Browse, Search and feeds, Recommendations and Library separately, each site with a switch, their order, the look (RPDB's themes) with a sample cover, and the picture (MangaBaka's, or the source's own with a line that says its address goes to the server). Turning the main switch off and on again keeps the choices. Changes apply without a restart. Default order: MyAnimeList, AniList, MangaUpdates, Kitsu, Anime-Planet, Anime News Network; everything on once a server is set.

**S9 Corrections last.** Links and "no scores" choices survive app updates and a restored backup, also when the restored title has another internal number, and apply to that title of that source while browsing and in the library. "Back to automatic" removes them everywhere.

**S10 Credit.** Settings and README name MangaBaka as the origin of scores and covers, and RPDB and mdblist as the models.

**S11 Maintainable.** New code lives in its own files; upstream's files only get small calls between `KMK -->` and `KMK <--`. No new database migration, as its number could meet one of upstream's. Other users of the public app see nothing of this until they enter a server.

## Not included

- Dimming, hiding, sorting or filtering by score in the app.
- A source of scores for Western comics. The sites above barely cover them; the server can take in another one without an app update.

## Plan

| Stage | Covers | Verification |
| --- | --- | --- |
| A. Server: scores | V1, V2, V3, V5 | unit tests with a small made-up database; a build from the real one with time and memory; the MangaDex samples; the mdblist calls compared with mdblist's description, score bounds at 0, 100, reversed and outside |
| B. Server: covers, and running it | V4, V6 | pictures of each theme, position and size, with short and long scores, looked at beside Nuvio's; `img=` against private addresses, redirects and huge pictures; audit; then the container on the server, asked from outside |
| C. App | S3 to S11; needs `POST /match` and the cover addresses | unit tests with a fake server: batching, memory, order of matching, failures, restore; browse, open, go back and open again, with a changed score; which cover addresses are never sent; address and key in backup and sync with and without sensitive settings; rendered pictures of every layout in the table, at 96 and 205 dp and full width, upright and wide, with a first site that has no score, badges, the continue button and large text; format check |
| D. Release | all | row-by-row comparison with the tables above; audit; signed build checked as RELEASE.md says; the owner validates it on his device |

Status is in this repository's issues.

### Review focus

1. A novel and its comic with the same title, and two different comics with the same title.
2. The server is off, slow, or answers with nonsense: covers and pages work as without scores.
3. A less popular title from an AniList recommendation whose name a famous one shares.
4. Fast scrolling through hundreds of covers: few questions, no flicker, no wrong cover on a reused tile.
5. The nightly build fails or MangaBaka changes its format: yesterday's data stays.
