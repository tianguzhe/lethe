package io.github.xiaolong125.lethe.data

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import io.github.xiaolong125.lethe.IUninstallService
import io.github.xiaolong125.lethe.core.AppEntry
import io.github.xiaolong125.lethe.core.ServiceProtocol
import io.github.xiaolong125.lethe.core.UserSpace
import java.io.File
import java.text.Collator

private const val TAG = "AppRepository"

/**
 * Reads package metadata for user 0 directly via PackageManager, and for other user spaces (such as dual-app
 * spaces) via the Shizuku-backed [IUninstallService]. No icons are decoded here; see [IconLoader].
 * All functions block on Binder IPC and must run off the main thread.
 */
class AppRepository(context: Context) {
  private val pm = context.packageManager
  private val collator = Collator.getInstance()

  /**
   * Discovers all user spaces on the device (primary, dual-app, work/clone/private profiles) via Shizuku.
   */
  fun loadSpaces(service: IUninstallService): List<UserSpace> {
    val decoded = ServiceProtocol.decodeUsers(service.listUsers())
    val withPrimary = if (decoded.any { it.id == 0 }) decoded else listOf(UserSpace.PRIMARY) + decoded
    return UserSpace.sortSpaces(withPrimary)
  }

  /**
   * @return installed apps plus packages uninstalled for [userId] whose APK the system still keeps, sorted by name.
   */
  fun loadApps(userId: Int = 0, service: IUninstallService? = null): List<AppEntry> {
    if (userId == 0) return sortByName(installedPackages().map(::toEntry))
    val remote = checkNotNull(service) { "查看双开空间应用需要先连接并授权 Shizuku。" }
    return sortByName(ServiceProtocol.decodePackages(remote.listPackages(userId)))
  }

  /** @return the current state of [pkg] in [userId], or null when the system no longer knows it at all. */
  fun loadEntry(pkg: String, userId: Int = 0, service: IUninstallService? = null): AppEntry? {
    if (userId == 0) {
      return try {
        toEntry(packageInfo(pkg))
      } catch (gone: PackageManager.NameNotFoundException) {
        null
      }
    }
    val remote = service ?: return null
    return ServiceProtocol.decodePackages(remote.getPackage(pkg, userId)).firstOrNull()
  }

  fun sortByName(apps: List<AppEntry>): List<AppEntry> = apps.sortedWith { a, b -> collator.compare(a.name, b.name) }

  private fun installedPackages(): List<PackageInfo> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong()))
    } else {
      @Suppress("DEPRECATION")
      pm.getInstalledPackages(PackageManager.MATCH_UNINSTALLED_PACKAGES)
    }

  private fun packageInfo(pkg: String): PackageInfo =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong()))
    } else {
      @Suppress("DEPRECATION")
      pm.getPackageInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES)
    }

  private fun toEntry(info: PackageInfo): AppEntry {
    val app = info.applicationInfo
    val name = app?.let { a ->
      runCatching { pm.getApplicationLabel(a).toString() }
        .onFailure { Log.w(TAG, "label failed for ${info.packageName}", it) }
        .getOrNull()
    } ?: info.packageName
    return AppEntry(
      pkg = info.packageName,
      name = name,
      system = app != null && app.flags and ApplicationInfo.FLAG_SYSTEM != 0,
      installed = app != null && app.flags and ApplicationInfo.FLAG_INSTALLED != 0,
      enabled = app?.enabled ?: true,
      versionName = info.versionName,
      firstInstallTime = info.firstInstallTime,
      lastUpdateTime = info.lastUpdateTime,
      apkBytes = app?.let(::apkSize) ?: 0,
      sourceDir = app?.sourceDir,
      userId = 0,
    )
  }

  /** Unreadable paths count as 0 rather than failing the whole list; size is informational only. */
  private fun apkSize(app: ApplicationInfo): Long =
    (listOfNotNull(app.sourceDir) + app.splitSourceDirs.orEmpty()).sumOf { File(it).length() }
}
