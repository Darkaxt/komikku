# Automatic tracking: specification

A title in the library is linked to the user's tracking services by itself when it is certain which entry it is.

## Request (the owner's words, 2026-12-30)

"the sync feature has to manually click and search each source, but if we have confirmation of the source by resolving the cover, score and comments. The sync should likely also be automatic for the enabled sources once the entry has been bookmarket"

## What is there

- `AddTracks.bindEnhancedTrackers` links by itself on adding to the library, but only services that belong to a source (Komga, Kavita, Suwayomi). All others are searched and chosen one by one in the Tracking sheet.
- The match of the scores ([V5, S4](scores-spec.md)) names one MangaBaka entry, and that entry has the ids of AniList, MyAnimeList, MangaUpdates and Kitsu.
- `searchById` exists for AniList, MyAnimeList and MangaUpdates, not for Kitsu and Shikimori.

## Requirements

**T1 When.** After a title was added to the library, in every place where that can be done and `bindEnhancedTrackers` runs today: title page, Browse and global search, history, and adding several at once. A title that is already in the library is linked when its page is opened. No run over the whole library by itself: it would write hundreds of entries into the user's accounts. Nothing in incognito mode, for the app or for the source, neither when the page is opened nor when its turn comes.

**T2 Which services.** Every service the user is logged in to that has no link for this title yet: AniList, MyAnimeList, MangaUpdates, Kitsu, and Shikimori, which uses MyAnimeList's ids. Bangumi stays manual, as no id for it is known; MangaDex's own list and the services of a source stay as they are. An existing link is never replaced.

**T3 Only what is certain.** The same entry as the scores: a link by hand, the ids of services already linked, ids of the source, then title and author. Nothing for "no scores for this title", without a match, or when the entry has no id for that service. A Shikimori link counts as one of MyAnimeList, whose ids it uses; if the two contradict each other, nothing is linked. Nor when the match names another entry than an existing link does on any of the services, unless the user chose the match by hand: then only that service stays as it is. The server is asked anew each time, as a kept score may belong to an earlier name. The entry is fetched from the service by that id, never by its search. Galleries never, nor a merged title of which no other part is known.

**T4 What is written.** An entry the account already has is only linked: status, score, progress, dates and visibility are taken over, and the link writes nothing to the account, also when more chapters are read here. Its progress goes on in the ways every link has: with the next chapter read, and with "sync progress from trackers" when a title is opened. An entry the account doesn't have is added in one go with what is known here: "plan to read" with progress zero, or with chapters read "reading" with progress and start date, or completed when that is the last chapter. If a service takes the progress only in a second step and that one fails, the entry is linked with what the account has now, and its progress goes on in the ways every link has. A write never clears a date or a score that the user did not clear himself: a score goes out only when he changes it, and a date with only a year or month counts as unknown here and is not sent. A chapter read offline waits for its own entry: it is sent to no other title or service, not after the link was removed or replaced, and not when the account is further by then. Only the service's own answer that a title is not in the list counts as such: when the list or the score can't be read, nothing is written, also by hand; a refresh never adds an entry.

**T5 The user decides.** Settings > Tracking: "Link titles automatically", on by default, shown when a scores' server is set; it works with the scores themselves switched off. Switch, bookmark, match and link are looked at again after the account was read, right before an entry is added or a link is stored; an addition that has begun is completed. What the user does by hand meanwhile for the same title and service wins. A link the user removed is not made again for that title and service, on none of his devices that sync settings; of a removal and a later link by hand the later counts, however many others there are, and with every kind of sync. A migration that takes the tracking along takes removals, the link by hand and "no scores for this title" along too. Kept in backup and sync like the other tracking settings.

**T6 Quiet.** In the background after the title is in the library, which never waits for it. No pop-up; the Tracking button shows the number of links as always. When the server, the service or the connection fails, it is tried again the next time the page is opened, without a message. One question per title and service at a time.

**T7 Server.** The answer of a match and of an entry gives the ids of the four services. Older apps ignore them; the app without them in the answer does nothing.

**T8 Maintainable.** Own files, small calls between `KMK -->` and `KMK <--`, no database migration, no new library.
