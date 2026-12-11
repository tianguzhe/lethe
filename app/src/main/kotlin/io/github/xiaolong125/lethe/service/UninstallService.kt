package io.github.xiaolong125.lethe.service

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.VersionedPackage
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import io.github.xiaolong125.lethe.BuildConfig
import io.github.xiaolong125.lethe.IUninstallService
import io.github.xiaolong125.lethe.core.AppEntry
import io.github.xiaolong125.lethe.core.PackageRules
import io.github.xiaolong125.lethe.core.SHIZUKU_PACKAGE
import io.github.xiaolong125.lethe.core.ServiceProtocol
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

private const val SHELL_UID = 2000
private const val ROOT_UID = 0
private const val DELETE_SYSTEM_APP = 4
private const val DELETE_SUCCEEDED = 1
private const val RESULT_TIMEOUT_SECONDS = 25L
private const val INSTALL_SUCCEEDED = 1
private const val INSTALL_REASON_UNKNOWN = 0
/** Same default as `pm install-existing` on Android 10+. */
private const val INSTALL_ALL_WHITELIST_RESTRICTED_PERMISSIONS = 0x00400000

/**
 * Runs only inside the Shizuku shell/root process, never as an exported Android service.
 *
 * Results use a line protocol: `SUCCESS`, `ALREADY_ABSENT`, `ALREADY_INSTALLED` or `ERROR` on the first line,
 * followed by a human-readable message. See [io.github.xiaolong125.lethe.core.OperationOutcome].
 * Structured queries ([listUsers], [listPackages], [getPackage]) use [ServiceProtocol].
 */
class UninstallService(private val context: Context) : IUninstallService.Stub() {
  private val ownerUid = context.packageManager.getApplicationInfo(BuildConfig.APPLICATION_ID, 0).uid

  private fun enforceCaller() {
    val uid = Binder.getCallingUid()
    if (uid != ownerUid && uid != SHELL_UID && uid != ROOT_UID) throw SecurityException("调用方未获授权")
  }

  private fun enforcePrivilegedProcess() {
    val uid = Process.myUid()
    if (uid != SHELL_UID && uid != ROOT_UID) throw SecurityException("服务未取得 shell 权限")
  }

  override fun getUid(): Int {
    enforceCaller()
    return Process.myUid()
  }

  override fun destroy() {
    enforceCaller()
    exitProcess(0)
  }

  private fun packageManager(): Any {
    val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "package")
    return Class.forName("android.content.pm.IPackageManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!
  }

  private fun userManager(): Any {
    val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "user")
    return Class.forName("android.os.IUserManager\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!
  }

  /** Common precondition checks for mutating operations; returns the validated package name. */
  private fun checkedTarget(pkg: String?, userId: Int): String {
    require(userId >= 0) { "用户 ID 无效：$userId" }
    require(PackageRules.valid(pkg)) { "包名无效" }
    require(pkg != BuildConfig.APPLICATION_ID && pkg != SHIZUKU_PACKAGE) { "不能操作本工具或 Shizuku" }
    enforcePrivilegedProcess()
    return pkg!!
  }

  private fun errorResult(error: Exception): String {
    val cause = (error as? InvocationTargetException)?.targetException ?: error
    return "ERROR\n${cause.javaClass.simpleName}: ${cause.message}"
  }

  override fun listUsers(): String {
    enforceCaller()
    return try {
      enforcePrivilegedProcess()
      val um = userManager()
      val api = Class.forName("android.os.IUserManager")
      val bool = Boolean::class.javaPrimitiveType
      val rawList = try {
        // Android 11+ (API 30+): getUsers(excludePartial, excludeDying, excludePreCreated)
        api.getMethod("getUsers", bool, bool, bool).invoke(um, true, true, true) as List<*>
      } catch (olderApi: NoSuchMethodException) {
        // Android 9-10 (API 28-29): getUsers(excludeDying)
        api.getMethod("getUsers", bool).invoke(um, true) as List<*>
      }
      val users = rawList.mapNotNull { info ->
        if (info == null) return@mapNotNull null
        val cls = info.javaClass
        val id = cls.getField("id").getInt(info)
        val name = runCatching { cls.getField("name").get(info) as String? }.getOrNull()
        val userType = runCatching { cls.getField("userType").get(info) as String? }.getOrNull()
        ServiceProtocol.RawUser(id = id, name = name, userType = userType)
      }
      ServiceProtocol.encodeUsers(users)
    } catch (error: Exception) {
      errorResult(error)
    }
  }

  override fun listPackages(userId: Int): String {
    enforceCaller()
    return try {
      require(userId >= 0) { "用户 ID 无效：$userId" }
      enforcePrivilegedProcess()
      val pm = packageManager()
      val api = Class.forName("android.content.pm.IPackageManager")
      val slice = try {
        api.getMethod("getInstalledPackages", Long::class.javaPrimitiveType, Int::class.javaPrimitiveType)
          .invoke(pm, PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong(), userId)
      } catch (olderApi: NoSuchMethodException) {
        api.getMethod("getInstalledPackages", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
          .invoke(pm, PackageManager.MATCH_UNINSTALLED_PACKAGES, userId)
      }
      val packages = if (slice == null) {
        emptyList()
      } else {
        @Suppress("UNCHECKED_CAST")
        (slice.javaClass.getMethod("getList").invoke(slice) as? List<PackageInfo>).orEmpty()
      }
      ServiceProtocol.encodePackages(packages.map { toEntry(it, userId) })
    } catch (error: Exception) {
      errorResult(error)
    }
  }

  override fun getPackage(packageName: String?, userId: Int): String {
    enforceCaller()
    return try {
      require(userId >= 0) { "用户 ID 无效：$userId" }
      require(PackageRules.valid(packageName)) { "包名无效" }
      enforcePrivilegedProcess()
      val pkg = packageName!!
      val pm = packageManager()
      val api = Class.forName("android.content.pm.IPackageManager")
      val info = try {
        api.getMethod("getPackageInfo", String::class.java, Long::class.javaPrimitiveType, Int::class.javaPrimitiveType)
          .invoke(pm, pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong(), userId) as PackageInfo?
      } catch (olderApi: NoSuchMethodException) {
        api.getMethod("getPackageInfo", String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
          .invoke(pm, pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES, userId) as PackageInfo?
      }
      ServiceProtocol.encodePackages(if (info == null) emptyList() else listOf(toEntry(info, userId)))
    } catch (error: Exception) {
      errorResult(error)
    }
  }

  @Synchronized
  override fun uninstall(packageName: String?, userId: Int): String {
    enforceCaller()
    return try {
      val pkg = checkedTarget(packageName, userId)
      val pm = packageManager()
      if (!InstalledPackageState.isInstalled(pm, pkg, userId)) return "ALREADY_ABSENT\n用户 $userId 未安装此应用，无需卸载。"
      deleteAndWait(pm, pkg, userId)
      check(!InstalledPackageState.isInstalled(pm, pkg, userId)) { "核对失败，用户 $userId 仍安装此包。" }
      "SUCCESS\n卸载成功，已确认用户 $userId 不再安装 $pkg。"
    } catch (error: Exception) {
      errorResult(error)
    }
  }

  /**
   * Re-enables a package for [userId] whose APK the system still keeps (typically a preinstalled app that was
   * uninstalled for this user). Equivalent to `pm install-existing --user <userId>`; verified by re-querying afterwards.
   */
  @Synchronized
  override fun restore(packageName: String?, userId: Int): String {
    enforceCaller()
    return try {
      val pkg = checkedTarget(packageName, userId)
      val pm = packageManager()
      if (InstalledPackageState.isInstalled(pm, pkg, userId)) return "ALREADY_INSTALLED\n用户 $userId 已安装此应用，无需恢复。"
      val code = installExisting(pm, pkg, userId)
      check(code == INSTALL_SUCCEEDED) { "恢复未成功，系统返回 $code。系统可能已不再保留此应用的安装包。" }
      check(InstalledPackageState.isInstalled(pm, pkg, userId)) { "核对失败，用户 $userId 仍未安装此包。" }
      "SUCCESS\n恢复成功，已确认用户 $userId 重新安装 $pkg。"
    } catch (error: Exception) {
      errorResult(error)
    }
  }

  private fun toEntry(info: PackageInfo, userId: Int): AppEntry {
    val app = info.applicationInfo
    val name = app?.let { a ->
      runCatching { context.packageManager.getApplicationLabel(a).toString() }.getOrNull()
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
      userId = userId,
    )
  }

  private fun apkSize(app: ApplicationInfo): Long =
    (listOfNotNull(app.sourceDir) + app.splitSourceDirs.orEmpty()).sumOf { runCatching { File(it).length() }.getOrDefault(0L) }

  private fun installExisting(pm: Any, pkg: String, userId: Int): Int {
    val api = Class.forName("android.content.pm.IPackageManager")
    val int = Int::class.javaPrimitiveType
    return try {
      // Android 10+: (packageName, userId, installFlags, installReason, whiteListedPermissions)
      api.getMethod("installExistingPackageAsUser", String::class.java, int, int, int, List::class.java)
        .invoke(pm, pkg, userId, INSTALL_ALL_WHITELIST_RESTRICTED_PERMISSIONS, INSTALL_REASON_UNKNOWN, null) as Int
    } catch (olderApi: NoSuchMethodException) {
      // Android 9 has no restricted-permission whitelist flag.
      api.getMethod("installExistingPackageAsUser", String::class.java, int, int, int)
        .invoke(pm, pkg, userId, 0, INSTALL_REASON_UNKNOWN) as Int
    }
  }

  /** Same hidden API and flags as the original Mac-side JAR: target userId, DELETE_SYSTEM_APP. */
  private fun deleteAndWait(pm: Any, pkg: String, userId: Int) {
    val descriptor = "android.content.pm.IPackageDeleteObserver2"
    val done = CountDownLatch(1)
    // Written on a binder thread; CountDownLatch publishes them to the waiting thread.
    var result = -999
    var detail: String? = ""
    val callback = object : Binder() {
      override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == INTERFACE_TRANSACTION) {
          reply?.writeString(descriptor)
          return true
        }
        data.enforceInterface(descriptor)
        when (code) {
          2 -> { // onPackageDeleted(String packageName, int returnCode, String msg)
            data.readString()
            result = data.readInt()
            detail = data.readString()
          }
          1 -> detail = "系统要求用户操作，未执行自动确认。" // onUserActionRequired(Intent)
          else -> return false
        }
        reply?.writeNoException()
        done.countDown()
        return true
      }
    }
    val observerClass = Class.forName(descriptor)
    val observer = Proxy.newProxyInstance(observerClass.classLoader, arrayOf(observerClass)) { proxy, method, args ->
      when (method.name) {
        "asBinder" -> callback
        // Object methods may be invoked by framework logging or collections; answer them instead of crashing.
        "equals" -> proxy === args?.firstOrNull()
        "hashCode" -> System.identityHashCode(proxy)
        "toString" -> "LetheDeleteObserver"
        else -> throw UnsupportedOperationException(method.name)
      }
    }
    Class.forName("android.content.pm.IPackageManager")
      .getMethod("deletePackageVersioned", VersionedPackage::class.java, observerClass, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
      .invoke(pm, VersionedPackage(pkg, -1L), observer, userId, DELETE_SYSTEM_APP)
    check(done.await(RESULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "等待卸载结果超时，请刷新列表核对应用状态。" }
    check(result == DELETE_SUCCEEDED) { "卸载未成功，系统返回 $result；$detail" }
  }
}
