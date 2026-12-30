package eu.kanade.tachiyomi.data.track

/** The service was reached, but the user's list there doesn't have the entry, or no longer. */
class NotInListException : Exception("Could not find manga")
