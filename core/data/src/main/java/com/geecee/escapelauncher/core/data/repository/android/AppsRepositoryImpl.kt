package com.geecee.escapelauncher.core.data.repository.android

import android.content.Context
import android.content.pm.LauncherApps
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.util.Log
import com.geecee.escapelauncher.core.data.database.ModifiedAppsDao
import com.geecee.escapelauncher.core.di.ApplicationScope
import com.geecee.escapelauncher.core.domain.repository.android.AppsRepository
import com.geecee.escapelauncher.core.model.AppShortcut
import com.geecee.escapelauncher.core.model.InstalledApp
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import jakarta.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

@OptIn(FlowPreview::class)
@Singleton
class AppsRepositoryImpl @Inject constructor(
    @param:ApplicationContext private val context: Context,
    @ApplicationScope scope: CoroutineScope,
    modifiedAppsDao: ModifiedAppsDao
) : AppsRepository {
    private val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as LauncherApps
    private val userManager = context.getSystemService(Context.USER_SERVICE) as UserManager

    // Apps as the system reports them; user aliases are applied on top in installedApps
    private val systemApps = MutableStateFlow<List<InstalledApp>>(emptyList())
    override val installedApps: StateFlow<List<InstalledApp>> = combine(
        systemApps,
        modifiedAppsDao.getRenamedAppsFlow()
    ) { apps, renamed ->
        val aliases = renamed.associate { it.packageId to it.displayName }
        apps.map { app ->
            val alias = aliases[app.packageName]?.takeIf { it.isNotBlank() }
            if (alias != null) app.copy(displayName = alias) else app
        }.sortedBy { it.displayName.lowercase() }
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = emptyList()
    )
    override val mainUserApps: StateFlow<List<InstalledApp>> = installedApps
        .map { apps ->
            apps.filter { it.user == Process.myUserHandle() }
        }
        .stateIn(
            scope = scope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

    private val refreshTrigger =
        MutableSharedFlow<Unit>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST) // Using this to debounce rapid updates

    private val callback = object : LauncherApps.Callback() {
        override fun onPackageAdded(packageName: String, user: UserHandle) = reloadApps()
        override fun onPackageRemoved(packageName: String, user: UserHandle) = reloadApps()
        override fun onPackageChanged(packageName: String, user: UserHandle) = reloadApps()
        override fun onPackagesAvailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) = reloadApps()
        override fun onPackagesUnavailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) = reloadApps()
    }

    init {
        // registerCallback creates a Handler on the calling thread, so give it an explicit looper
        // in case this repository is first constructed off the main thread (e.g. from a worker)
        launcherApps.registerCallback(callback, Handler(Looper.getMainLooper()))

        // Load the initial list straight away; the splash screen waits on it
        scope.launch { performReload() }

        // Package change callbacks are debounced so batch installs/updates only trigger one reload
        scope.launch {
            refreshTrigger
                .debounce(500.milliseconds)
                .collect { performReload() }
        }
    }

    override fun reloadApps() {
        refreshTrigger.tryEmit(Unit)
    }

    private fun performReload() {
        val allApps = mutableListOf<InstalledApp>()

        userManager.userProfiles.forEach { userHandle ->
            try {
                val activities = launcherApps.getActivityList(null, userHandle)
                activities.forEach { info ->
                    if (info.applicationInfo.packageName != context.packageName) {
                        allApps.add(
                            InstalledApp(
                                displayName = info.label.toString(),
                                packageName = info.applicationInfo.packageName,
                                componentName = info.componentName,
                                user = userHandle
                            )
                        )
                    }
                }
            } catch (_: Exception) {
                // Handle cases where a profile might be locked or inaccessible
            }
        }

        systemApps.value = allApps
            .distinctBy { it.packageName + it.user.toString() }
    }

    /**
     * Returns the app name from its package
     *
     * @param packageName Name of the package that's app name will be returned
     * @return String app name
     */
    override fun getAppNameFromPackageName(packageName: String): String {
        // Check current installed apps first
        installedApps.value.find { it.packageName == packageName }?.let {
            return it.displayName
        }
        return "null"
    }

    /**
     * Returns an InstalledApp object from a package name
     *
     * @param packageName Name of the package
     * @return InstalledApp? or null if not found
     */
    override fun getInstalledAppFromPackageName(packageName: String): InstalledApp? {
        // Check current installed apps first
        installedApps.value.find { it.packageName == packageName }?.let {
            return it
        }
        return null
    }

    /**
     * Retrieves shortcuts for the specified package.
     *
     * Uses [LauncherApps.getShortcuts] to fetch dynamic, manifest, and pinned shortcuts.
     * Requires the app to be the default launcher; otherwise, a [SecurityException]
     * will be caught and an empty list returned.
     */
    override fun getShortcuts(packageName: String): List<AppShortcut> {
        val query = LauncherApps.ShortcutQuery().apply {
            setPackage(packageName)
            setQueryFlags(
                LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or
                        LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or
                        LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED
            )
        }

        return try {
            // getShortcuts throws a SecurityException unless we are the default launcher
            if (!launcherApps.hasShortcutHostPermission()) return emptyList()

            launcherApps.getShortcuts(query, Process.myUserHandle())
                ?.sortedBy { it.rank }
                ?.map { AppShortcut(it.id, it.shortLabel?.toString() ?: "", it.rank) }
                ?: emptyList()
        } catch (e: SecurityException) {
            Log.e("AppsRepository", "SecurityException while getting shortcuts", e)
            emptyList()
        } catch (e: Exception) {
            Log.e("AppsRepository", "Error getting shortcuts", e)
            emptyList()
        }
    }

    /**
     * Starts the shortcut identified by [shortcutId] for the given [packageName].
     */
    override fun startShortcut(packageName: String, shortcutId: String) {
        try {
            launcherApps.startShortcut(packageName, shortcutId, null, null, Process.myUserHandle())
        } catch (e: Exception) {
            Log.e("AppsRepository", "Error starting shortcut", e)
        }
    }
}