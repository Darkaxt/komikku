# Privacy policy: Komikkur

This policy covers the Android app Komikkur, published in [this repository's releases](https://github.com/Darkaxt/komikku/releases).

The developer runs no server for this app and receives none of your data. The app has no ads, analytics or crash reporting.

## Google Drive sync

This is optional and off until you choose it and sign in to Google.

- **What the app can access:** its own hidden application data folder in your Google Drive, and Drive files you use with this app. It can't see the rest of your Drive.
- **What it stores there:** one compressed sync file with the data you chose to sync, such as your library, categories, chapters, reading history, tracking links and app settings. "Choose what to sync" lists it all. Sensitive settings, such as logins to trackers and other sync services, are part of it unless you turn them off there.
- **What it is used for:** only to keep that data the same on your own devices. It goes directly between the app and Google. It isn't sold, shared, used for advertising, used to train AI models or read by the developer.
- **Your sign-in:** the access keys Google gives the app are kept in the app's private storage on your device. The app never sees your Google password.
- **How to delete it:** choose "Clear Sync Data from Google Drive" in the app's sync settings, and remove the app's access at [myaccount.google.com/connections](https://myaccount.google.com/connections).

The app's use of information received from Google APIs follows the [Google API Services User Data Policy](https://developers.google.com/terms/api-services-user-data-policy), including the Limited Use requirements.

## Scores and comments

This is optional and off until you enter the address and key of your own Manga Scores server. The developer doesn't run it and receives nothing from it.

- **What the app sends to that server for comments:** the title and author of what you open, its ids at tracking services and at the site you read it from, and for a chapter also its name and number. It also sends the sites you switched off, the language to translate into, and which comments to translate. It doesn't send the address of the page you read or your logins.
- **When:** when you open a title's page, reach the page after a chapter or open the comments, and only while comments are switched on for that place.
- **What the server does with it:** it asks WEBTOON, Tapas, KakaoPage, MangaDex, AniList, MyAnimeList, MangaUpdates and Kitsu for the comments, and translates them itself with open models (Tencent's Hy-MT3, and Firefox Translations through MTranServer). No translation service gets the texts. Those sites see your server, not your device.
- **Automatic tracking:** when a title is added to the library, or its page is opened while it is in the library, the app sends the title, author and ids to your own Manga Scores server, and adds the entry to the lists of the tracking services you are logged in to. This is on by default once a server is set and can be switched off in Settings > Tracking.
- **What stays on the device:** a limited number of answers, so that they needn't be asked for again.
- **Opening a comment at its site** opens that site's page, which then sees your visit like any other.

## Other connections

The app connects to the sources and extensions you use, to trackers and sync services you sign in to, to GitHub to look for updates, and to the Byparr server you set, if any. Each receives what it needs to answer, such as the address of the page you open.

## Questions

Open an [issue](https://github.com/Darkaxt/komikku/issues). Issues are public, so don't include private data. Changes to this policy appear in this file's history.
