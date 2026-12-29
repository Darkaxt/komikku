# Scores on covers and title pages: specification

Komikku Byparr shows what readers on several sites think of a title, on its cover and on its page, the way mdblist scores appear in Nuvio.

## Request (the owner's words, 2026-12-29)

> is there any way to get scoring system for the mangas/comics/webtoons... For example for movies and series I have mdblist which provides the score from many different platforms and that way I can discern relevant from slop, but in Komikku I don't belive I have anything similar. At most, the indexing services provide an score but that is not easy to see

> This is a sample of the presentation layer shown in Nuvio

(four pictures: three title pages with a row of site logos and scores, and one row of posters with three logo-and-percentage chips along the bottom edge of each)

> lets try it

The last answer was to this proposal: a logo row on the title page, chips on covers in browse, search, recommendations and library, a daily score list made from MangaBaka's database, no chips without a reliable match, a match that can be corrected by hand, and no dimming or hiding of low scores.

## What the original offers

Nuvio's ratings (its mdblist module, title page and posters):

| In Nuvio | Here |
| --- | --- |
| Row of logo and score per site on the title page, only sites with a score | S5 |
| Each site in its own scale (8.2, 79, 85%) | S5 |
| Turn all ratings on or off | S8 |
| Turn each site on or off | S8 |
| Change the order of the sites | S8 |
| Chips along the bottom of posters: logo and percentage, up to three | S6 |
| Sites: IMDb, TMDB, Rotten Tomatoes, Metacritic, Trakt, Letterboxd, audience score, MyAnimeList | S1: the sites that rate manga; of Nuvio's, only MyAnimeList does |
| mdblist account or API key | Not needed: the list is public (S2) |
| Ratings in the large banner of the home screen | Komikku has no such banner |
| Credit to mdblist in the licences screen | S10 |
| Scores in each site's colour | White or theme text colour instead; the logo tells the sites apart, so nothing depends on seeing colours |

## Where it applies

| Place | Requirement |
| --- | --- |
| Browse a source, popular, latest and search: compact grid, comfortable grid, list | S6 |
| Global search, feeds, a source's home rows | S6 |
| Related titles and recommendations, as a row and as a full page | S6 |
| Library: compact grid, comfortable grid, cover-only grid, list | S6 |
| Title page on phones and on tablets | S5 |
| E-Hentai's own list layout | Not applicable: galleries are not in the rating sites, and the layout already shows the site's own rating |
| History, updates, upcoming, library update errors | Not applicable: they list chapters of titles the user already follows, not titles to choose from |
| Duplicate and migration dialogs | Not applicable: every candidate is the same title, so the score says nothing about which to take |
| Search in a tracking service | Not applicable: it lists that service's own entries, with its own score |

## Requirements

**S1 Sites.** MyAnimeList, AniList, MangaUpdates, Kitsu, Anime-Planet and Anime News Network. Shikimori is left out because it lists MyAnimeList's titles and its scores nearly repeat them.

**S2 Score list.** A job in this repository's GitHub Actions makes a compact list every day from MangaBaka's public database and publishes it as a file of the prerelease `scores`. The app's updater never offers that release. The job checks the new list (number of titles, known titles and their scores) and leaves the published one alone when a check fails. A failed run is reported by GitHub. The job keeps its own schedule from being switched off when the repository is quiet.

**S3 List in the app.** The app downloads the list in the background when scores are on and it has none or its list is a week old. The first download uses any connection; later ones wait for an unmetered one, because the list is about 13 MB. It downloads only when the list changed, checks it before use and swaps it in whole: an interrupted or damaged download leaves the old list working. No network or no list means no scores and no error on the screen. Settings show the list's date and have "Update now", which reports success or failure.

**S4 Matching.** Which entry a title is, in this order: a link the user made; the ids of its tracking services; ids that the source itself gives (MangaDex); its title. Titles are compared after normalizing case, width, punctuation and spaces, against main and alternative titles, never by similarity. Novels never match. When several entries share the title, the author decides if the app knows it and exactly one entry has it. Otherwise an entry whose main title it is goes before one that has it as an alternative title, a series before a one-shot, and then one that is at least five times higher in popularity rank; if that settles nothing, there is no match. Entries without any score take part in this, so that a new comic never gets the scores of an older one with the same title: when such an entry wins, there are no scores. An author who differs never rejects the only entry, because names are written in too many ways. Measured on MangaDex titles with known ids, fewer than 1.5% of the matches in each sample are wrong. No title, id or address leaves the phone for matching.

**S5 Title page.** Below the status line, a row with logo and score of each site that is on and has a score, in the chosen order and in the site's own scale: MyAnimeList, MangaUpdates and Anime News Network out of 10 with one decimal, AniList and Kitsu in percent, Anime-Planet out of 5 with one decimal. The row wraps instead of cutting scores off. Each score reads out as site and score for screen readers. Tapping the row opens "Scores": the matched entry's title, type and year, a link to it on MangaBaka, a way to choose another entry by searching MangaBaka (this sends the typed words, and the details of the shown entry are read from there; without a connection the dialog says so and still offers the other choices), "No scores for this title", and back to automatic. Without a match the row shows only a small "Find scores" action, and nothing at all when there is no list.

**S6 Covers.** Along the bottom edge of the cover, chips with logo and percentage, white on dark, for the first sites in the chosen order that have a score. Three chips fit on wide covers and two on narrow ones; a chip is never cut off, and larger text sizes show fewer chips. They don't cover the title of the compact grid, the "continue reading" button or the existing badges, and they are not part of tapping or selecting. In list layouts the chips stand before the existing badges and the title keeps at least half of the width. No match, no chips.

**S7 Speed.** Scrolling stays as smooth as without scores: lookups run off the main thread, visible covers don't jump when scores arrive, and results are kept in memory. Without scores turned on, nothing is downloaded, opened or looked up.

**S8 Settings.** Settings > Appearance > Scores: show on title pages (on), show on covers while browsing (on), show on library covers (on), the sites with a switch each and their order, the list's date with "Update now". Changes apply without a restart. Default order: MyAnimeList, AniList, MangaUpdates, Kitsu, Anime-Planet, Anime News Network, all on.

**S9 Corrections last.** Links and "no scores" choices made by hand survive list updates, app updates and a restored backup, and apply to that title of that source in the library and while browsing.

**S10 Credit.** The settings page and the README name MangaBaka as the origin of the scores.

**S11 Maintainable.** New code lives in its own files. Upstream's files only get small calls between `KMK -->` and `KMK <--` marks. The app's database gets no new migration, as its number could meet one of upstream's.

## Not included

- Dimming, hiding, sorting or filtering by score. The owner's pictures only show scores.
- Western comics: the rating sites barely cover them.

## Data file

Measured on 2026-12-29 with MangaBaka's database of 571,938 rows: 167,629 comics that are not novels have at least one of the six scores, with 902,257 title keys. As sorted binary tables that is about 13 MB to download and 19 MB on the phone; a search takes microseconds. SQLite was larger and slower. Of 500 most followed, 500 recently updated and 500 oldest MangaDex titles, 0.8%, 0.5% and 1.3% matched a wrong entry by title alone. Matched titles were 80% of 154 WEBTOON Originals and 99% of 192 titles on an aggregator.

The prerelease `scores` holds `scores.json` and the list it names. The app reads the first to learn whether there is a new list:

`{"format": 1, "file": "scores-<UTC date and time>.bin.gz", "sha256": "<of the .gz>", "size": <bytes of the .gz>, "rawSize": <bytes>, "series": n, "keys": n, "created": <Unix seconds>}`

A new list is uploaded first, then `scores.json` is replaced, then lists older than the previous one are deleted, so a running download never loses its file. The app ignores a `format` it does not know and keeps its list.

The unpacked list, little-endian, format 1:

| Part | Content |
| --- | --- |
| Header, 32 bytes | `KMSC`, u16 format, u16 zero, u32 series count S, u32 key count K, u64 created, 8 zero bytes |
| Series, S x 52 bytes, by MangaBaka id | u32 MangaBaka id, u32 MyAnimeList id, u32 AniList id, u32 Kitsu id, u64 MangaUpdates id, u16 year, u8 type (0 manga, 1 manhwa, 2 manhua, 3 OEL, 4 other), u8 zero, 6 x u8 score 1 to 100 (MyAnimeList, AniList, MangaUpdates, Kitsu, Anime-Planet, Anime News Network), u16 zero, 4 x u32 author keys. 0 means none |
| Id tables, 4 x S x u32 | series positions sorted by MyAnimeList, AniList, Kitsu and MangaUpdates id; entries without the id come first |
| Title keys, K x u64 | sorted unsigned; one title may have several |
| Key values, K x u32 | bits 0 to 27 series position, bit 31 set on the one entry that wins for this title without an author; none set means unclear |

Entries without a score are in the list only when they share a title key with a scored one. Which entry wins is decided where the list is made, so the rule can improve without an app update.

- **Title key:** NFKC; drop endings in brackets such as "(Official)" or "[Color]" from a fixed list; lower case per code point; keep only code points of the Unicode categories L and N; the first 8 bytes of the SHA-256 of the UTF-8 text, read little-endian.
- **Author key:** NFKC; lower case per code point; split at everything that is not L or N; sort the words, join them with one space; the first 4 bytes of the SHA-256, read little-endian.
- One file with examples of both is used by the tests of the maker and of the app, so the two can't drift apart.
- **Percent to a site's own scale:** MyAnimeList, MangaUpdates and Anime News Network divide by 10; Anime-Planet divides by 20.

## Plan

| Stage | Covers | Verification |
| --- | --- | --- |
| A. Score list | S1, S2, and the winner rule of S4 | tests of the maker with a small sample of the database; the MangaDex samples again, with fewer than 1.5% wrong in each; a real run publishes the list; its size, count and known titles are checked; a test that the updater ignores the release |
| B. Scores in the app | S3 to S11; needs the data file of stage A, whose format is fixed above | unit tests of the reader, matching order, download and swap, order and formatting; screen tests of the chips where the project has them; format check; pictures of the title page and covers from a local render, compared with Nuvio's |
| C. Release | all | audit of the source, then the signed build in Actions, checked as RELEASE.md says; the owner validates it on his device |

Status is in this repository's issues.

### Review focus

1. A novel and its comic with the same title: the comic's score, never the novel's.
2. Two different comics with the same title: no chips rather than a guess.
3. The list is replaced while covers are on the screen or while it is being read: no crash and no mixture of two lists.
4. First start on a slow or no connection: the app is fully usable, and scores appear on their own once the list is there.
5. Six scores with the largest text size on a narrow phone.
