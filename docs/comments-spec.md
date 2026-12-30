# Comments and reviews: specification

Komikkur shows what readers say about a title and about a chapter: from the original site where it has comments, otherwise from the most relevant site, translated on the fly. The user's own server, Manga Scores, collects and translates them; it already knows which entry of which site a title is ([scores](scores-spec.md)).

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
| 2026-12-29 | "I have a server on oracle and a minipc, so build a custom web server wouldn't cost that much and we could implement a proper infra" | The server collects and translates |

## Sites

Observed on 2026-12-29 without an account, from a home connection and from the server (KakaoPage observed on 2026-12-30).

| Site | Per | Best first | Notes |
| --- | --- | --- | --- |
| WEBTOON, Originals and Canvas, each language | chapter | three best, then newest | Language of each text, likes, replies, spoiler setting |
| Tapas | chapter | yes | Likes, replies; comments arrive as HTML |
| KakaoPage | title and chapter | yes (best and newest) | Likes, replies, spoiler marks; Korean; official, on by default |
| MangaDex | title and chapter | no, oldest first | Forum thread; reply count from the statistics |
| AniList | title | yes | Long reviews with score; 30 requests a minute; its total is not a count |
| MangaUpdates | title | yes ("useful") | Comments with count |
| MyAnimeList | title | yes | Reviews from its web page, 20 each, with recommendation, spoiler and preliminary marks |
| Kitsu | title | yes | Reviews and one-line reactions |

Not readable, so not included:

| Site | What was seen |
| --- | --- |
| Naver Webtoon | The known comment addresses answer "Matching routing target does not exist"; its pages could not be examined with the tools allowed. Titles published there get WEBTOON's comments when WEBTOON has them |
| MANGA Plus, Anime-Planet, Reddit | 403 |
| Kakao Webtoon | 510, service terminated |
| Tappytoon | Login needed |
| Manta | Its series data has no comments |
| Bilibili Comics, ComicK | Gone |
| Lezhin, Shonen Jump+, Comikey, INKR, Pocket Comics, GlobalComix | No comment address found |
| Comment boxes of scanlation sites | Each its own system, often Disqus, which needs a key |

A site can be added on the server alone: the app takes its list of sites from the server (K7) and gives a new one the same switch, place in the order and tests as the others.

## What the sites offer

| On the sites | Here |
| --- | --- |
| Text with line breaks, bold, italics, links, quotes | C3 |
| Writer's name, date, likes or "useful" count | C3 |
| Score or recommendation the reviewer gave | C3 |
| Spoilers hidden until tapped | C3 |
| Best and newest order | C2, where the site has it |
| Replies | C2 |
| Number of comments | C1, C4; where a site gives none, none is shown |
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
| Matching by link, ids, title and author; correction by hand; "no match" (for chapters: C2, "Choose the episode") | The same match; a correction or "no scores" changes both (K2) |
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
| Merged titles | Title page: the merged title's own match. Chapter: the site and address of the title the chapter really comes from, not of the merged one (K3, C4) |
| Local titles | Title: as for the scores, matched by title. Chapter: by K3, usually none |
| Downloaded chapters read without a connection | C5: what is remembered, otherwise one line of text |
| Covers in Browse, search, feeds, library | Not applicable: a comment can't be read on a cover; the scores are there |
| E-Hentai galleries | Not applicable: the request is about manga, manhwa, webtoons and comics, as with the scores; galleries are not in the data that names a title's sites, and a login to that site must not reach the server |
| History, updates, widgets, notifications | Not applicable: they open the reader or the title page, which have it |

## The server

**K1 Which sites.** For a title the server knows, it takes the ids of AniList, MyAnimeList, MangaUpdates and Kitsu from its data and the links to WEBTOON, Tapas and KakaoPage that MangaBaka lists. The app gives the ids of WEBTOON, Tapas and MangaDex when the title is read there. Without either, the server searches WEBTOON, Tapas, KakaoPage and MangaDex for the title and takes a result only if the normalized title is equal (rules of V5) and, where the site names an author who is known, the author too. What was found, and that nothing was found, is remembered. Links and ids only choose which entry is asked for: every question goes to a fixed address of that site, built from checked ids, and a redirect to another host is not followed.

**K2 Same title.** The app says which of three modes applies, because they look alike without it: `auto` (matching of the scores), `linked` (the entry the user or a tracking service names; its ids, names and authors alone count then, not those of the title it was read as), `source_only` (the user said "no scores for this title": only the site it is read from, no search, no other site). In `source_only` without a supported site the app asks nothing.

**K3 Same chapter.** Read from WEBTOON, Tapas or MangaDex, the chapter's own ids name it. In a merged title these are the ids of the title the chapter comes from. For a chapter from another source an equal number is never enough, also when both lists run 1, 2, 3 without gaps: one side may count a prologue, split an episode or start again with each season. The server takes an episode only if

- its title, without number and season, is distinctive, occurs once in the site's list and equals the chapter's title; or
- the user picked the episode for this very chapter, known by its address at the source and not by its number; or for another chapter of this title (C2). Later and earlier chapters then keep the same distance, as long as the numbers of both lists between the picked and the asked chapter are whole and without gaps, doubles or a new season; beyond that, he is asked again. An episode with an equal distinctive title goes before the distance, and the user's choice for the very chapter before both. Where a site has a chapter several times, by language and group (MangaDex), the distance counts within the picked release only.

Otherwise there are no comments for that chapter, and the answer says so and names the list the user can pick from. It never falls back to the title's comments or another chapter's. The episode's own name on the site is always shown, so a wrong one can be recognized.

**K4 Order.** Sites the user switched off are neither asked nor returned; a switch counts for a site in all its languages. The rest: first the site the title is read from; then official sites (WEBTOON, Tapas, KakaoPage), the edition in the target language first, then English, then the others by number of comments, and two series of one site in the same language by number of comments too; then the remaining sites in the user's order. Within that order, groups with at least three comments go before those with fewer; where a site gives no number, the comments received count. Every group is in the answer; the first is what the title page shows.

**K5 Asking the sites.** Only for a title or chapter somebody opens; no crawling. An honest User-Agent. Each site has its own rate limit, below its published one, its own pause after refusals or errors, and its own state in `/health`. One question at a time for the same thing. Answers are kept: a title's six hours, a chapter's one hour while the chapter is younger than a week, otherwise a day; older ones for up to 30 days are shown when the site fails. The store has a fixed size and can be deleted. A site that is slow or broken doesn't hold up the others: the answer comes after at most five seconds with what is there and names the sites still open (the app waits eight, so the rest is left for the way), and the open questions go on and are remembered.

**K6 Text.** Each site's HTML, Markdown or BBCode becomes one small format: paragraphs, bold, italics, quotes, links (http and https only), spoilers, a mark for a picture. Deleted and blocked comments are left out. Lengths, number of replies and nesting are limited. The language is the site's own statement, otherwise empty.

**K7 Calls.** Behind the key, like the others. The bodies below are the interface of both stages: a set of example questions and answers lives in the server's repository, its tests produce them, and the app's tests read the same files.

- `GET /comments/sites`: `[{site, name, scopes, official, orders, default_on}]`, all sites the server has.
- `POST /comments`: `{mode, id?, title, author?, ids?, source?, scope: "title"|"chapter", chapter?, off, order, target}`.
  - `source`: `{site, series, edition?, chapter?}`, ids only, taken by the app from the stored address, relative or whole. Raw addresses are never sent.
  - `chapter`: `{name, number?, picked?: [{site, series, edition, episode, number?, exact, unbroken}]}`; `picked` has at most one entry per site, as the user can pick on several; its `number` is that of the chapter picked for, not the episode's; `exact` says that the episode was picked for this very chapter; `unbroken` says that the source's own list has no gap, double, half number or new season between the picked chapter and this one.
  - Answer: `{groups, sites}`. `sites` has one entry for every site asked: `{site, state: "ok"|"empty"|"no_chapter"|"failed"|"pending", retry_after?, pick?: {series, edition}}`; `pick` comes with `no_chapter` when the site has the title.
  - Group: `{ref, site, name, scope, label, language|null, count|null, url, orders, order, items, next|null, fetched, fresh_until, stale}` with about ten comments; where a site's own page has more, up to twenty. `ref` names the site, edition and title, chapter or thread, stays the same between answers, and is checked against that site's pattern.
- `POST /comments/page`: `{ref, order, cursor|null, parent?}`: the next page, the first page of another order (`cursor` null), or the replies to the comment `parent`. Answer: `{ref, order, parent?, items, next|null, fetched, fresh_until, stale}`. A cursor the site no longer takes, a page that is gone or an unknown `parent` answers `409`; the server forgets what it kept of that list, and the app starts again at the first page. A failing site answers `502`, one that isn't ready in time `503`, both with `retry_after`, here and for the episodes.
- `POST /comments/episodes`: `{site, series, edition, near?, start?, release?}`: for picking, up to 50 episodes with id, number, name, date and `release` (language and group, empty at most sites), around the number `near` or from the position `start`. Answer: `{episodes, start, total, releases}`, so every episode can be reached, also where numbers repeat. `releases` has `{release, count}` for each, those with most chapters first, and is empty where the site has none; with `release` only its chapters are listed and counted, as a title can have thousands of uploads.
- `POST /comments/translate`: `{ref, items: [{id, rev, reveal: [n]}], target, source?}`: comments the server has given out, by id, so it is no translator for other text. `rev` is the one the comment came with; if the writer has changed it since, the state is `gone` and nothing is translated, as a passage's number may now mean another one. Hidden passages in a text are numbered. Without `reveal` the answer has the visible text, with each hidden passage as an empty numbered mark; with it, only the passages named. Hidden passages not named don't reach the translator. Answer: `{items: [{id, state: "ok"|"same"|"unsure"|"unsupported"|"pending"|"failed"|"gone", from?, text?, passages?: [{n, text}]}]}`. A comment marked as spoiler as a whole is passage 0. What is not translated after five seconds is `pending` and goes on; the app asks for it again after `retry_after` seconds while it is in view.
- `GET /comments/languages`: the languages it can translate from and to.
- A comment: `{id, rev, author, text, language|null, created, likes|null, score|null, recommendation|null, spoiler, replies, url}`.

`pending`: the app asks the same question again after three seconds, at most twice, then shows what there is with "Try again". `failed` and `empty` are different lines on the page. Titles asked for are not logged. A server without these calls answers 404, and the app hides the comments until its next start.

For a title, a site that only has comments per chapter gives those of the first episode in its own list, labelled with that episode's name. A later one could give the story away.

**K8 Translation.** By the server, with open models, in a second container without a way in from outside and without a way out. The server already has the comments, so nothing more is given away, and the phone needs no library, no language downloads and no extra battery. Two engines in that container, chosen by a trial with 80 real comments in eight languages on the server's own processor: Hy-MT3 1.8B for ordinary comments, as it understands slang (7 of 80 wrong into English, Firefox's models 20) but needs one to four seconds each; the models of Firefox for long texts, mostly reviews, which would take it minutes. Both cover every language WEBTOON has (English, Chinese, Thai, Indonesian, Spanish, French, German) and Korean and Japanese. With Firefox's models a pair without English goes through English. All models are fetched once at installation, checked against a hash written in the repository and kept; no program that reports its use gets a connection for that. The site's own language counts, otherwise it is recognized; below a set certainty the answer is `unsure`. A paragraph is translated as a whole: links, pictures and hidden passages stay in their place and part the text; bold and italics stay where they cover a whole paragraph. What a comment says is text to translate, never an instruction. Finished translations are kept with the comment. Limits: 512 MB for the server as now; 3 GB and three processor cores for the translator, which gives way to everything else on the machine and lets go of the memory five to ten minutes after its last use; one text at a time, short ones first; a time limit per text, counted from when its turn comes. Translation that is slow or broken never delays or empties the comments. Its state is in `/health`.

## The app

**C1 Title page.** Below the description, "Comments" with the site's name and number, the best comment of the first group in up to four lines, and a tap that opens all. Without comments nothing is shown and nothing jumps: the place appears once the answer is there, below what the user is looking at. "Comments" is also in the page's menu whenever a server is set and comments are on. Asked after the page is open, once per visit.

**C2 The comments page.** A chip per site that has comments, with number; best or newest where the site has both; a choice of chapter for sites with comments per chapter; for a chapter without a proven match, "Choose the episode" with the site's list opened near the same number (where the site has releases, first the language and group, those in the target language on top), remembered for this title and site, changed or removed in the same place; more when scrolling to the end; replies unfold; "Open on the site". It says plainly: none found, site not reachable, no connection. It keeps its place when the device is turned.

**C3 A comment.** Name, date, likes, the score or recommendation given, and the text in the app's fonts and colours. Long reviews are folded after about twelve lines. Spoilers stay covered until tapped and a screen reader announces them as hidden; a comment marked as spoiler as a whole is covered as a whole, also on the title page and at the end of a chapter.

**C4 While reading.** On the page between chapters and after the last one, a button "Comments" for the chapter just finished, with the number once known; going backwards there is none. The question is asked when that page is really in view, not when the reader prepares it ahead, and never while turning pages. Where the reader is set to go from chapter to chapter without such a page, it stays so, and the button in the reader's bar is the way in. The bar's button is for the chapter whose page is in view and can be hidden like the others there. Both open the same page as a sheet over the reader; closing it, turning the device or losing the connection keeps chapter and page. Chapter and title are those of the source the chapter comes from, also in merged titles. A chapter without a match says so and offers "Choose the episode" (C2) and the title's comments, named as such; after one choice the following chapters open by themselves. No message, no sound, no shift of the page.

**C5 Asking.** Answers are remembered on the device within a fixed size and shown at once, then refreshed after their `fresh_until`. What is remembered, open or late belongs to server, mode, entry, source, scope, sites and target language together: after a correction, "no scores", "back to automatic", a restored backup or another server, an older answer is neither shown nor stored. The rules of the scores apply: no question twice at a time, a pause when the server doesn't answer, nothing on the main thread, nothing asked with comments off or without a server.

**C6 Settings.** Settings > Appearance > Scores and comments (one page, one server): "Show comments", and below it title page and reader separately; each site with a switch, and their order; "Translate comments": automatically, on tap, or never; the target language, the app's by default. The list of sites comes from the server when the page opens or comments are first asked for, and is remembered; a site the server adds later appears there before any title has comments from it, at the end of the order and on or off as the server says. Choices for a site the server no longer names are kept. The main switch keeps the choices. Changes apply without a restart. Kept in backup and sync like the other settings; picked episodes are kept like the corrections of the scores (S9). The settings search finds "comments", "reviews" and "translate".

**C7 Translation.** A comment in another language than the target is translated when it comes into view, a few at a time, with "Translated from Korean · Show original" below. With "on tap" each has a "Translate" button. When the language is unsure, the text stays as it is with "Translate", which offers a choice of the language it is in. A language the server can't translate has no button. The original is shown until the translation is there, which can take some seconds, and stays if it fails; the change moves nothing above it. A covered passage is not translated, read out or shown in a preview before it is tapped; tapping one uncovers and translates that one only, and what is remembered is kept per passage. Settings and README name the sites and the origin of the models (Tencent's Hy-MT3, Firefox Translations, MTranServer); the privacy page says what goes to the user's own server: title, author and ids. The phone asks no one else for comments or translations.

**C8 Maintainable.** As S11 of the scores: own files, small calls between `KMK -->` and `KMK <--`, no database migration. Other users of the public app see nothing until they enter a server. No new library.

## Plan

Status is in this repository's issues.

| Stage | Covers | Verification |
| --- | --- | --- |
| A. Server | K1 to K8 | First, before the sites are written: the translator runs on the server's kind of processor within its limits, with ten real comments per language read over; the example questions and answers of K7 are written. Then unit tests with recorded answers of each site, and broken ones. Chapters: equal number after a prologue, an opening split in two with both lists running 1, 2, 3, season that starts again, half and doubled numbers, no number, merged titles; a picked episode, its distance before and after a gap, and a title that contradicts it. Translation: one of two hidden passages uncovered, checked at the translator's input. Matching: equal titles by different authors, each mode, redirects and links to other hosts. Answers: two editions of a site, one page with two orders, replies, a slow beside a good site, all failed, stale, a cursor that ran out. Then audited, installed, and asked from outside: 24 known titles, each site at least twice, each language |
| B. App | C1 to C8; needs K7 | Unit tests with the example answers and a fake server: automatic, corrected, suppressed and automatic again, with late answers, sync and restore; relative and whole addresses; a site first seen in the settings, switched off, moved, restored; pending, failed, empty, offline, 404; an episode picked, changed, removed, restored; one of two hidden passages uncovered: preview, screen reader and what is remembered. Reader, run on the build machine with the questions recorded: three paged and two strip modes, prepared but not seen, no page between chapters, forwards, backwards, last chapter, merged title, bar button hidden, each place switched off, closing and turning with an open question, page unchanged after. Pictures of the title page, the comments page, the sheet and the page between chapters: phone and tablet, light and dark, large text, right to left, each empty and error state; pictures with comments off are unchanged |
| C. Release | all | The app's own decoder reads real answers of the installed server; every row of the tables above compared with the finished app; audit; signed build checked as RELEASE.md says; the owner validates it on his device |

Between the stages: K7 is the interface. The server is audited and installed before the app is released, and an app without that server version hides the comments.

### Review focus

1. A chapter numbered differently at the source than on the official site: no comments rather than the wrong chapter's.
2. A best comment that gives the story away on the title page or at the end of a chapter.
3. One site changes its page: that site goes quiet and shows in `/health`, the rest works.
4. Leaving the reader or turning the device while comments or translations load.
5. Text in several languages in one list, right to left included.
