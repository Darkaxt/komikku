# Comments and reviews: specification

Komikku Byparr shows what readers say about a title and about a chapter: from the original site where it has comments, otherwise from the most relevant site, translated on the device. The user's own server, Manga Scores, collects them; it already knows which entry of which site a title is ([scores](scores-spec.md)).

## Request (the owner's words, 2026-12-29)

> Although Komikku could benefit from showing the comments from the original source, or the most relevant one (and translate them on the fly)

"Original source" is read in both senses it can have, in this order: the site the title is read from, when that site has readable comments (WEBTOON, Tapas, MangaDex); then the site that first published it or publishes its official translation.

### Standing requests about the product

| Date | His words | Meaning here |
| --- | --- | --- |
| 2026-12-26 | "I don't think there is any need to do live testing for this. I will just validate the actual release" | No device test before the release; he validates it |
| 2026-12-26 | "where is the google sync setting?" | A setting is where one looks for it, and the settings search finds it |
| 2026-12-27 | "While reading several chapters I have detected a annoying sync toast message." | Nothing pops up while reading |
| 2026-12-28 | "potential battery saving gains without affecting the overall sync and performance" | Nothing is asked before it is wanted; no background work |
| 2026-12-29 | "that way I can discern relevant from slop" | Best comments first, with likes and the score the writer gave |
| 2026-12-29 | "that is not easy to see" | Visible on the title page without searching a menu |
| 2026-12-29 | "I have a server on oracle and a minipc, so build a custom web server wouldn't cost that much and we could implement a proper infra" | The server does the collecting |

## Sites

Observed on 2026-12-29 without an account, from a home connection and from the server.

| Site | Per | Best first | Notes |
| --- | --- | --- | --- |
| WEBTOON, Originals and Canvas, each language | chapter | three best, then newest | Language of each text, likes, replies, spoiler setting |
| Tapas | chapter | yes | Likes, replies; comments arrive as HTML |
| MangaDex | title and chapter | no, oldest first | Forum thread; reply count from the statistics |
| AniList | title | yes | Long reviews with score; 30 requests a minute; its total is not a count |
| MangaUpdates | title | yes ("useful") | Comments with count |
| MyAnimeList | title | yes | Reviews from its web page, 20 each, with recommendation, spoiler and preliminary marks |
| Kitsu | title | yes | Reviews and one-line reactions |

Not readable, so not included:

| Site | What was seen |
| --- | --- |
| Naver Webtoon | The known comment addresses answer "Matching routing target does not exist"; its pages could not be examined with the tools allowed. Titles published there get WEBTOON's comments when WEBTOON has them |
| KakaoPage, MANGA Plus, Anime-Planet, Reddit | 403 |
| Kakao Webtoon | 510, service terminated |
| Tappytoon | Login needed |
| Manta | Its series data has no comments |
| Bilibili Comics, ComicK | Gone |
| Lezhin, Shonen Jump+, Comikey, INKR, Pocket Comics, GlobalComix | No comment address found |
| Comment boxes of scanlation sites | Each its own system, often Disqus, which needs a key |

A site can be added on the server alone; the app shows sites it doesn't know by the name the server sends.

## What the sites offer

| On the sites | Here |
| --- | --- |
| Text with line breaks, bold, italics, links, quotes | C3 |
| Writer's name, date, likes or "useful" count | C3 |
| Score or recommendation the reviewer gave | C3 |
| Spoilers hidden until tapped | C3 |
| Best and newest order | C2, where the site has it |
| Replies | C2 |
| Number of comments | C1, C4 |
| More pages | C2 |
| Pictures and stickers inside a comment | C3, as a mark that opens the site |
| Profile pictures | Not shown: the server would have to pass on strangers' pictures; the name identifies the writer |
| Writing, liking, reporting | Needs the reader's account at each site; "Open on the site" leads there (C2) |

## In parity with the scores

| The scores have | The comments get |
| --- | --- |
| Own server, one address and key, "Test" | The same ones (C6) |
| Main switch that keeps the choices | C6 |
| A switch per place | C6 |
| Each site on or off, and their order | C6 |
| Matching by link, ids, title and author; correction by hand; "no match" | The same match; a correction changes both (K2) |
| Remembered answers, one question per title, a pause when the server is away | C5 |
| Row on the title page, entry in its menu, phone and tablet | C1 |
| Backup and sync of settings, private address | C6 |
| Found by the settings search | C6 |
| State of the server's sources in `/health` | K5 |
| Credits | C7 |
| Own files, marked calls, no database migration, nothing without a server | C8 |

## Where it applies

| Place | Requirement |
| --- | --- |
| Title page, phone and tablet, from the library and from Browse | C1 |
| Title page's menu | C1 |
| End of a chapter: between chapters and after the last one, paged readers in each direction and the long strip | C4 |
| Reader's menu bar, any time while reading | C4 |
| Chapter picked on the comments page | C2, instead of one more entry in the actions for selected chapters, which act on many at once |
| Local titles | As for the scores: matched by title |
| Downloaded chapters read without a connection | C5: what is remembered, otherwise one line of text |
| Covers in Browse, search, feeds, library | Not applicable: a comment can't be read on a cover; the scores are there |
| E-Hentai galleries | Not applicable: the request is about manga, manhwa, webtoons and comics, as with the scores; galleries are not in the data that names a title's sites, and a login to that site must not reach the server |
| History, updates, widgets, notifications | Not applicable: they open the reader or the title page, which have it |

## The server

**K1 Which sites.** For a title the server knows, it takes the ids of AniList, MyAnimeList, MangaUpdates and Kitsu from its data and the links to WEBTOON and Tapas that MangaBaka lists. The address of the title or chapter in the app gives the ids directly for WEBTOON, Tapas and MangaDex. Without either, it searches WEBTOON, Tapas and MangaDex for the title and takes a result only if the normalized title is equal (rules of V5) and, where the site names an author who is known, the author too. What was found, and that nothing was found, is remembered.

**K2 Same title.** Matching is that of the scores, including the user's correction, which the app sends as an id. A title marked "no scores" in the app gets comments only from the site it is read from.

**K3 Same chapter.** Read from WEBTOON, Tapas or MangaDex, the chapter's address names it. For another source the server compares the chapter's number with the numbers in the site's list of episodes, together with the season when both name one. If not exactly one episode fits, there are no comments for that chapter; it never guesses.

**K4 Order.** First the site the title is read from; then the original's official sites, in the app's language, then English, then any other; then the other sites in the user's order. A site with fewer than three comments goes behind those with more, but isn't dropped. Every site with comments is in the answer; the first is what the title page shows.

**K5 Asking the sites.** Only for a title or chapter somebody opens; no crawling. An honest User-Agent. Each site has its own rate limit, below its published one, its own pause after refusals or errors, and its own state in `/health`. One question at a time for the same thing. Answers are kept: a title's six hours, a chapter's one hour while the chapter is younger than a week, otherwise a day; older ones for up to 30 days are shown when the site fails. The store has a fixed size and can be deleted. A site that is slow or broken doesn't hold up the others: the answer comes after at most eight seconds with what is there and names the sites still open.

**K6 Text.** Each site's HTML, Markdown or BBCode becomes one small format: paragraphs, bold, italics, quotes, links (http and https only), spoilers, a mark for a picture. Deleted and blocked comments are left out. Lengths, number of replies and nesting are limited. The language is the site's own statement, otherwise empty.

**K7 Calls.** Behind the key, like the others:

- `POST /comments`: `{ref, id?, title, author?, ids?, source_url?, chapter_url?, chapter?, season?, sites?, languages}`; without `chapter` or `chapter_url` it is about the title. Answer: `{groups: [{site, name, scope: "title"|"chapter", label, language, count|null, url, orders, items, next|null}], pending: [site]}` with up to ten comments per group.
- `POST /comments/page`: `{site, ref, order, cursor}` for the next page, another order or a comment's replies. `ref` and `cursor` come from an earlier answer and are checked against that site's pattern; addresses are never accepted, so the server can't be sent elsewhere.
- A comment: `{id, author, text, language|null, created, likes|null, score|null, recommendation|null, spoiler, replies, replies_ref|null, url}`.

Titles asked for are not logged. A server without these calls answers 404, and the app hides the comments.

For a title, a site that only has comments per chapter gives those of its first chapter, labelled so. A later one could give the story away.

## The app

**C1 Title page.** Below the description, "Comments" with the site's name and number, the best comment of the first group in up to four lines, and a tap that opens all. Without comments nothing is shown and nothing jumps: the place appears once the answer is there, below what the user is looking at. "Comments" is also in the page's menu whenever a server is set and comments are on. Asked after the page is open, once per visit.

**C2 The comments page.** A chip per site that has comments, with number; best or newest where the site has both; a choice of chapter for sites with comments per chapter; more when scrolling to the end; replies unfold; "Open on the site". It says plainly: none found, site not reachable, no connection. It keeps its place when the device is turned.

**C3 A comment.** Name, date, likes, the score or recommendation given, and the text in the app's fonts and colours. Long reviews are folded after about twelve lines. Spoilers stay covered until tapped and a screen reader announces them as hidden; a comment marked as spoiler as a whole is covered as a whole, also on the title page and at the end of a chapter.

**C4 While reading.** On the page between chapters and after the last one, a button "Comments" for the chapter just finished, with the number once known. In the reader's bar a button for the current chapter. Both open the same page as a sheet over the reader; closing it returns to the same place. The question is asked when the page between chapters is shown or the button is tapped, never while turning pages. No message, no sound, no shift of the page. The bar's button can be hidden like the others there.

**C5 Asking.** Answers are remembered on the device within a fixed size and shown at once, then refreshed when older than the server's times. The rules of the scores apply: no question twice at a time, a pause when the server doesn't answer, nothing on the main thread, nothing asked with comments off or without a server.

**C6 Settings.** Settings > Appearance > Scores and comments (one page, one server): "Show comments", and below it title page and reader separately, each site with a switch and their order, and translation: automatic or on tap, target language (the app's by default), "Download languages on Wi-Fi only", and the downloaded languages with their size and "Delete". The switch keeps the choices. Changes apply without a restart. Kept in backup and sync like the other settings. The settings search finds "comments", "reviews" and "translate".

**C7 Translation.** On the device, with Google ML Kit; the text is not sent anywhere. A comment in another language than the target is translated when it comes on the screen, with "Translated from Korean · Show original" below. If the site doesn't name the language, the device recognizes it; when unsure, the text stays as it is with a "Translate" button. The first comment in a new language offers the download (about 30 MB): by itself on Wi-Fi, after a tap on mobile data. Names, links and spoiler covers survive. A failure leaves the original. Finished translations are remembered with the comment. Google's library would also report usage figures to Google; its reporting service is taken out of the app, and a test of the finished manifest proves it. The privacy page names the user's own server and the language downloads from Google. Settings and README name the sites and ML Kit.

**C8 Maintainable.** As S11 of the scores: own files, small calls between `KMK -->` and `KMK <--`, no database migration. Other users of the public app see nothing until they enter a server. The app may grow by at most 15 MB per processor type (Google's two libraries hold about 7 MB for each); more needs a separate decision.

## Plan

Status is in this repository's issues.

| Stage | Covers | Verification |
| --- | --- | --- |
| A. Server | K1 to K7 | First: MangaBaka's nightly file is checked for the links; if it lacks them, they are read with the title (V1's refresh). Unit tests with recorded answers of each site, and broken ones; the first chapter, a season, a missing and a doubled number; equal titles by different authors; a slow and a failing site beside good ones; addresses in `ref` and `cursor`. Then, installed, 24 known titles from outside, each site at least twice |
| B. App | C1 to C8; needs K7 | Unit tests with a fake server and a fake translator; pictures of the title page, the comments page, the sheet and the page between chapters: phone and tablet, light and dark, large text, right to left, each empty and error state; pictures with comments off are unchanged; size of the APKs |
| C. Release | all | Every row of the tables above compared with the finished app; audits; signed build checked as RELEASE.md says; the owner validates it on his device |

Between the stages: K7 is the interface. The server is audited and installed before the app is released, and an app without that server version hides the comments.

### Review focus

1. A chapter numbered differently at the source than on the official site: no comments rather than the wrong chapter's.
2. A best comment that gives the story away on the title page or at the end of a chapter.
3. One site changes its page: that site goes quiet and shows in `/health`, the rest works.
4. Leaving the reader or turning the device while comments load or a language downloads.
5. Text in several languages in one list, right to left included.
