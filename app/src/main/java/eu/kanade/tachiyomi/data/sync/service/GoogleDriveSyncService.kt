package eu.kanade.tachiyomi.data.sync.service

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.google.api.client.auth.oauth2.TokenResponseException
import com.google.api.client.googleapis.auth.oauth2.GoogleAuthorizationCodeFlow
import com.google.api.client.googleapis.auth.oauth2.GoogleAuthorizationCodeTokenRequest
import com.google.api.client.googleapis.auth.oauth2.GoogleClientSecrets
import com.google.api.client.googleapis.auth.oauth2.GoogleCredential
import com.google.api.client.googleapis.auth.oauth2.GoogleTokenResponse
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.drive.Drive
import com.google.api.services.drive.DriveScopes
import eu.kanade.domain.sync.SyncPreferences
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.sync.removableItems
import eu.kanade.tachiyomi.data.sync.removedItems
import eu.kanade.tachiyomi.data.sync.withoutItems
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import logcat.logcat
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import tachiyomi.i18n.sy.SYMR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException

class GoogleDriveSyncService(context: Context, json: Json, syncPreferences: SyncPreferences) : SyncService(
    context,
    json,
    syncPreferences,
) {
    constructor(context: Context) : this(
        context,
        Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        },
        Injekt.get<SyncPreferences>(),
    )

    enum class DeleteSyncDataStatus {
        NOT_INITIALIZED,
        NO_FILES,
        SUCCESS,
        ERROR,
    }

    // KMK -->
    private val googleDriveService by lazy { GoogleDriveService(context) }

    /** Failures are thrown, so that the job shows them and nothing is written over data that could not be read. */
    override suspend fun doSync(syncData: SyncData): Backup? = withIOContext {
        sync(openSyncFile(), syncData, checkActive = { ensureActive() })
    }

    internal fun sync(syncFile: GoogleDriveSyncFile, syncData: SyncData, checkActive: () -> Unit = {}): Backup? {
        val remoteFile = syncFile.list().firstOrNull()
        val settings = syncPreferences.getSyncSettings()
        val syncsChapters = settings.libraryEntries && settings.chapters
        val newData = if (remoteFile == null) {
            syncData
        } else {
            val remoteData = syncFile.read(remoteFile)
            val removed = syncData.backup
                ?.removedItems(syncPreferences.googleDriveKnownItems().get(), settings)
                .orEmpty()
            val hasChapters = syncPreferences.googleDriveHasChapters()
            mergeSyncData(
                syncData,
                remoteData.copy(backup = remoteData.backup?.withoutItems(removed)),
                keepLocalChapters = syncsChapters && hasChapters.get() && remoteData.deviceId == syncData.deviceId,
                keepLocalSettings = true,
            ).also {
                // From here on the file can have more than this device, until SyncManager or the restore it starts
                // confirms that it hasn't. A restore from an earlier sync can't.
                hasChapters.set(false)
                syncPreferences.googleDrivePendingRestore().delete()
            }
        }
        // The requests don't notice when the job is stopped
        checkActive()
        syncFile.write(newData, remoteFile)
        if (remoteFile == null) syncPreferences.googleDriveHasChapters().set(syncsChapters)
        syncPreferences.googleDriveKnownItems().set(syncData.backup?.removableItems().orEmpty())
        return newData.backup
    }

    /** Refreshes the sign-in first, which also moves on to the account that is signed in now. */
    private suspend fun openSyncFile(): GoogleDriveSyncFile {
        googleDriveService.refreshToken()
        val drive = googleDriveService.driveService
            ?: throw IllegalStateException(context.stringResource(SYMR.strings.google_drive_not_signed_in))
        return GoogleDriveSyncFile(drive, Injekt.get<ProtoBuf>(), File(context.cacheDir, "google_drive_sync.proto.gz"))
    }

    suspend fun deleteSyncDataFromGoogleDrive(): DeleteSyncDataStatus {
        if (syncPreferences.googleDriveRefreshToken().get().isEmpty()) return DeleteSyncDataStatus.NOT_INITIALIZED

        return withIOContext {
            try {
                val syncFile = openSyncFile()
                val files = syncFile.list()
                files.forEach(syncFile::delete)
                if (files.isEmpty()) DeleteSyncDataStatus.NO_FILES else DeleteSyncDataStatus.SUCCESS
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, throwable = e) { "Failed to delete the sync data from Google Drive" }
                DeleteSyncDataStatus.ERROR
            }
        }
    }
    // KMK <--
}

class GoogleDriveService(private val context: Context) {
    var driveService: Drive? = null
    companion object {
        // KMK -->
        /**
         * The scheme is the package name of the OAuth client, as Google requires, and that of GoogleDriveLoginActivity in
         * the manifest. It differs from upstream's, so a Komikku installed beside this app doesn't take the sign-in.
         */
        const val REDIRECT_URI = "app.komikku.byparr:/oauth2redirect"

        /** Google only signs in to builds that carry their own client secrets, and those are not in the source. */
        fun isAvailable(context: Context) = "client_secrets.json" in context.assets.list("").orEmpty()
        // KMK <--
    }
    private val syncPreferences = Injekt.get<SyncPreferences>()

    init {
        initGoogleDriveService()
    }

    /**
     * Initializes the Google Drive service by obtaining the access token and refresh token from the SyncPreferences
     * and setting up the service using the obtained tokens.
     */
    private fun initGoogleDriveService() {
        val accessToken = syncPreferences.googleDriveAccessToken().get()
        val refreshToken = syncPreferences.googleDriveRefreshToken().get()

        if (accessToken == "" || refreshToken == "") {
            driveService = null
            return
        }

        setupGoogleDriveService(accessToken, refreshToken)
    }

    /**
     * Launches an Intent to open the user's default browser for Google Drive sign-in.
     * The Intent carries the authorization URL, which prompts the user to sign in
     * and grant the application permission to access their Google Drive account.
     * @return An Intent configured to launch a browser for Google Drive OAuth sign-in.
     */
    fun getSignInIntent(): Intent {
        val authorizationUrl = generateAuthorizationUrl()

        return Intent(Intent.ACTION_VIEW).apply {
            data = Uri.parse(authorizationUrl)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    /**
     * Generates the authorization URL required for the user to grant the application
     * permission to access their Google Drive account.
     * Sets the approval prompt to "force" to ensure that the user is always prompted to grant access,
     * even if they have previously granted access.
     * @return The authorization URL.
     */
    private fun generateAuthorizationUrl(): String {
        val jsonFactory: GsonFactory = GsonFactory.getDefaultInstance()
        val secrets = GoogleClientSecrets.load(
            jsonFactory,
            context.assets.open("client_secrets.json").reader(),
        )

        val flow = GoogleAuthorizationCodeFlow.Builder(
            NetHttpTransport(),
            jsonFactory,
            secrets,
            listOf(DriveScopes.DRIVE_FILE, DriveScopes.DRIVE_APPDATA),
        ).setAccessType("offline").build()

        return flow.newAuthorizationUrl()
            .setRedirectUri(REDIRECT_URI)
            .setApprovalPrompt("force")
            .build()
    }
    internal suspend fun refreshToken() = withIOContext {
        val refreshToken = syncPreferences.googleDriveRefreshToken().get()

        val jsonFactory: GsonFactory = GsonFactory.getDefaultInstance()
        val secrets = GoogleClientSecrets.load(
            jsonFactory,
            context.assets.open("client_secrets.json").reader(),
        )

        val credential = GoogleCredential.Builder()
            .setJsonFactory(jsonFactory)
            .setTransport(NetHttpTransport())
            .setClientSecrets(secrets)
            .build()

        if (refreshToken == "") {
            throw Exception(context.stringResource(SYMR.strings.google_drive_not_signed_in))
        }

        credential.refreshToken = refreshToken

        try {
            credential.refreshToken()
            val newAccessToken = credential.accessToken
            // Save the new access token
            syncPreferences.googleDriveAccessToken().set(newAccessToken)
            setupGoogleDriveService(newAccessToken, credential.refreshToken)
        } catch (e: TokenResponseException) {
            if (e.details?.error == "invalid_grant") {
                // The refresh token is invalid, prompt the user to sign in again
                this@GoogleDriveService.logcat(LogPriority.ERROR, throwable = e) {
                    "Refresh token is invalid, prompt user to sign in again"
                }
                throw e.message?.let { Exception(it, e) } ?: Exception("Unknown error", e)
            } else {
                // Token refresh failed; handle this situation
                this@GoogleDriveService.logcat(LogPriority.ERROR) { "Failed to refresh access token ${e.message}" }
                this@GoogleDriveService.logcat(LogPriority.ERROR) { "Google Drive sync will be disabled" }
                throw e.message?.let { Exception(it, e) } ?: Exception("Unknown error", e)
            }
        } catch (e: IOException) {
            // Token refresh failed; handle this situation
            this@GoogleDriveService.logcat(LogPriority.ERROR, throwable = e) { "Failed to refresh access token" }
            this@GoogleDriveService.logcat(LogPriority.ERROR) { "Google Drive sync will be disabled" }
            throw e.message?.let { Exception(it, e) } ?: Exception("Unknown error", e)
        }
    }

    /**
     * Sets up the Google Drive service using the provided access token and refresh token.
     * @param accessToken The access token obtained from the SyncPreferences.
     * @param refreshToken The refresh token obtained from the SyncPreferences.
     */
    private fun setupGoogleDriveService(accessToken: String, refreshToken: String) {
        val jsonFactory: GsonFactory = GsonFactory.getDefaultInstance()
        val secrets = GoogleClientSecrets.load(
            jsonFactory,
            context.assets.open("client_secrets.json").reader(),
        )

        val credential = GoogleCredential.Builder()
            .setJsonFactory(jsonFactory)
            .setTransport(NetHttpTransport())
            .setClientSecrets(secrets)
            .build()

        credential.accessToken = accessToken
        credential.refreshToken = refreshToken

        driveService = Drive.Builder(
            NetHttpTransport(),
            jsonFactory,
            credential,
        ).setApplicationName(context.stringResource(MR.strings.app_name))
            .build()
    }

    /**
     * Handles the authorization code returned after the user has granted the application permission to access their
     * Google Drive account.
     * It obtains the access token and refresh token using the authorization code, saves the tokens to the
     * SyncPreferences, sets up the Google Drive service using the obtained tokens, and initializes the service.
     * @param authorizationCode The authorization code obtained from the OAuthCallbackServer.
     * @param activity The current activity.
     * @param onSuccess A callback function to be called on successful authorization.
     * @param onFailure A callback function to be called on authorization failure.
     */
    fun handleAuthorizationCode(
        authorizationCode: String,
        activity: Activity,
        onSuccess: () -> Unit,
        onFailure: (String) -> Unit,
    ) {
        // KMK: the request is inside the try, as an answer such as "invalid_grant" or no network would crash the app
        try {
            val jsonFactory: GsonFactory = GsonFactory.getDefaultInstance()
            val secrets = GoogleClientSecrets.load(
                jsonFactory,
                context.assets.open("client_secrets.json").reader(),
            )

            val tokenResponse: GoogleTokenResponse = GoogleAuthorizationCodeTokenRequest(
                NetHttpTransport(),
                jsonFactory,
                secrets.installed.clientId,
                secrets.installed.clientSecret,
                authorizationCode,
                REDIRECT_URI,
            ).setGrantType("authorization_code").execute()

            // Save the access token and refresh token
            val accessToken = tokenResponse.accessToken
            val refreshToken = tokenResponse.refreshToken

            // Save the tokens to SyncPreferences
            syncPreferences.googleDriveAccessToken().set(accessToken)
            syncPreferences.googleDriveRefreshToken().set(refreshToken)

            setupGoogleDriveService(accessToken, refreshToken)
            initGoogleDriveService()

            activity.runOnUiThread {
                onSuccess()
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, throwable = e) { "Failed to handle authorization code" }
            activity.runOnUiThread {
                onFailure(e.localizedMessage ?: "Unknown error")
            }
        }
    }
}
