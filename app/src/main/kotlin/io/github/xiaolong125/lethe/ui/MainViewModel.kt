package io.github.xiaolong125.lethe.ui

import android.app.Application
import android.os.Process
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.xiaolong125.lethe.IUninstallService
import io.github.xiaolong125.lethe.core.AppCounts
import io.github.xiaolong125.lethe.core.AppEntry
import io.github.xiaolong125.lethe.core.AppFilter
import io.github.xiaolong125.lethe.core.AppSort
import io.github.xiaolong125.lethe.core.OperationOutcome
import io.github.xiaolong125.lethe.core.PackageRules
import io.github.xiaolong125.lethe.core.UserSpace
import io.github.xiaolong125.lethe.core.counts
import io.github.xiaolong125.lethe.core.query
import io.github.xiaolong125.lethe.data.AppRepository
import io.github.xiaolong125.lethe.data.ConnectionState
import io.github.xiaolong125.lethe.data.IconLoader
import io.github.xiaolong125.lethe.data.ShizukuConnection
import io.github.xiaolong125.lethe.data.packageChanges
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

private const val LOG_LIMIT = 20_000
private const val LOG_KEEP = 16_000
const val ICON_DP = 44

enum class OperationKind { UNINSTALL, RESTORE }

data class Operation(val kind: OperationKind, val app: AppEntry, val space: UserSpace)

data class Notice(val text: String, val error: Boolean)

data class ListUi(
  val loading: Boolean = true,
  val visible: List<AppEntry> = emptyList(),
  val counts: AppCounts = AppCounts(),
  val query: String = "",
  val filter: AppFilter = AppFilter.ALL,
  val sort: AppSort = AppSort.NAME,
  val activeSpace: UserSpace = UserSpace.PRIMARY,
)

private data class ListSource(
  val apps: List<AppEntry> = emptyList(),
  val loading: Boolean = true,
  val query: String = "",
  val filter: AppFilter = AppFilter.ALL,
  val sort: AppSort = AppSort.NAME,
  val activeSpace: UserSpace = UserSpace.PRIMARY,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
  private val selfPackage = application.packageName
  private val repository = AppRepository(application)
  val icons = IconLoader(application, ICON_DP)

  private val source = MutableStateFlow(ListSource())
  private val _spaces = MutableStateFlow(listOf(UserSpace.PRIMARY))
  private val _spacesLoaded = MutableStateFlow(false)
  private val _logs = MutableStateFlow("")
  private val _operation = MutableStateFlow<Operation?>(null)
  private val _confirm = MutableStateFlow<Operation?>(null)
  private val _selected = MutableStateFlow<Pair<Int, String>?>(null)
  private val notices = Channel<Notice>(Channel.BUFFERED)
  private val shizuku = ShizukuConnection(::report)

  private var loadJob: Job? = null
  private var pendingDualSwitch = false

  /** Must run in primary user 0 so Shizuku binding and local user-0 PackageManager queries match. */
  val ownerUser: Boolean = Process.myUid() / 100_000 == 0

  val list: StateFlow<ListUi> = source
    .map { s -> ListUi(s.loading, s.apps.query(s.query, s.filter, s.sort), s.apps.counts(), s.query, s.filter, s.sort, s.activeSpace) }
    .flowOn(Dispatchers.Default)
    .stateIn(viewModelScope, SharingStarted.Eagerly, ListUi())
  val spaces: StateFlow<List<UserSpace>> = _spaces.asStateFlow()
  val spacesLoaded: StateFlow<Boolean> = _spacesLoaded.asStateFlow()
  val connection: StateFlow<ConnectionState> = shizuku.state
  val logs: StateFlow<String> = _logs.asStateFlow()
  /** The operation currently running in the service, if any. Only one runs at a time. */
  val operation: StateFlow<Operation?> = _operation.asStateFlow()
  /** An operation waiting for the user's confirmation. */
  val confirm: StateFlow<Operation?> = _confirm.asStateFlow()
  val selected: StateFlow<AppEntry?> = combine(source, _selected) { s, key ->
    key?.let { (userId, pkg) -> s.apps.find { it.userId == userId && it.pkg == pkg } }
  }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
  val noticeFlow: Flow<Notice> = notices.receiveAsFlow()

  init {
    shizuku.start()
    loadApps()
    viewModelScope.launch { packageChanges(application).collect { syncPackage(it, 0) } }
    viewModelScope.launch {
      connection
        .map { it.connected }
        .distinctUntilChanged()
        .collect { connected ->
          if (connected) {
            loadSpaces()
          } else {
            _spacesLoaded.value = false
          }
        }
    }
  }

  fun isProtected(app: AppEntry): Boolean = PackageRules.isProtected(app.pkg, selfPackage)

  fun spaceOf(userId: Int): UserSpace = _spaces.value.find { it.id == userId } ?: UserSpace.fromRaw(userId, null, null)

  fun onQueryChange(query: String) = source.update { it.copy(query = query) }
  fun onFilterChange(filter: AppFilter) = source.update { it.copy(filter = filter) }
  fun onSortChange(sort: AppSort) = source.update { it.copy(sort = sort) }
  fun select(app: AppEntry?) = _selected.update { app?.let { it.userId to it.pkg } }
  fun refreshConnection() = shizuku.refresh()

  /** Connecting is independent of list loading and running operations: binding never touches app state. */
  fun connect() {
    if (ownerUser) shizuku.connect()
  }

  /** Called when the user taps the dual-space pill before Shizuku is connected. */
  fun requestDualSpace() {
    if (!ownerUser) return report("本工具只支持在主用户中运行。", true)
    pendingDualSwitch = true
    if (shizuku.service != null && Shizuku.pingBinder()) {
      loadSpaces()
    } else {
      shizuku.connect()
    }
  }

  fun onSpaceChange(space: UserSpace) {
    if (source.value.activeSpace.id == space.id) return
    _selected.value = null
    source.update { it.copy(activeSpace = space, apps = emptyList(), loading = true) }
    loadApps()
  }

  fun loadSpaces() {
    val service = shizuku.service ?: return
    viewModelScope.launch {
      try {
        val discovered = withContext(Dispatchers.IO) { repository.loadSpaces(service) }
        _spaces.value = discovered
        _spacesLoaded.value = true
        log("已发现 ${discovered.size} 个用户空间：${discovered.joinToString("、") { it.displayLabel }}")
        val currentId = source.value.activeSpace.id
        val matchedCurrent = discovered.find { it.id == currentId }
        if (matchedCurrent == null) {
          source.update { it.copy(activeSpace = UserSpace.PRIMARY, apps = emptyList()) }
          loadApps()
        } else if (matchedCurrent != source.value.activeSpace) {
          source.update { it.copy(activeSpace = matchedCurrent) }
        }
        if (pendingDualSwitch) {
          pendingDualSwitch = false
          val target = discovered.firstOrNull { it.isDual } ?: discovered.firstOrNull { !it.isPrimary }
          if (target != null) {
            onSpaceChange(target)
          } else {
            report("未检测到双开空间或其他用户空间。", false)
          }
        }
      } catch (e: Exception) {
        pendingDualSwitch = false
        report("读取用户空间失败：${e.message}", true)
      }
    }
  }

  fun refreshAll() {
    if (shizuku.service != null && Shizuku.pingBinder()) loadSpaces()
    loadApps()
  }

  fun loadApps() {
    if (!ownerUser) return report("本工具只支持在主用户中运行，请在主用户中安装打开。", true)
    loadJob?.cancel()
    val space = source.value.activeSpace
    if (space.id != 0 && (shizuku.service == null || !Shizuku.pingBinder())) {
      source.update { it.copy(loading = false) }
      report("查看${space.name}应用需要先连接并授权 Shizuku。", true)
      return
    }
    source.update { it.copy(loading = true) }
    loadJob = viewModelScope.launch {
      try {
        val loaded = withContext(Dispatchers.IO) { repository.loadApps(space.id, shizuku.service) }
        if (source.value.activeSpace.id != space.id) return@launch
        source.update { it.copy(apps = loaded) }
        log("已读取 ${space.displayLabel} 的 ${loaded.size} 个应用。")
      } catch (e: Exception) {
        if (source.value.activeSpace.id == space.id) {
          report("读取 ${space.displayLabel} 应用列表失败：${e.message}", true)
        }
      } finally {
        if (source.value.activeSpace.id == space.id) {
          source.update { it.copy(loading = false) }
        }
      }
    }
  }

  private suspend fun syncPackage(pkg: String, userId: Int) {
    if (source.value.activeSpace.id != userId) return
    icons.evict(pkg)
    val entry = try {
      withContext(Dispatchers.IO) { repository.loadEntry(pkg, userId, shizuku.service) }
    } catch (e: Exception) {
      log("同步 $pkg（用户 $userId）状态失败：${e.message}")
      return
    }
    source.update { s ->
      if (s.activeSpace.id != userId) return@update s
      val rest = s.apps.filterNot { it.pkg == pkg }
      s.copy(apps = if (entry == null) rest else repository.sortByName(rest + entry))
    }
  }

  /** Validates preconditions and, if they hold, asks the UI to confirm. */
  fun request(kind: OperationKind, app: AppEntry) {
    if (_operation.value != null) return report("请等待当前操作完成。", true)
    if (isProtected(app)) return report("此应用不能通过本工具操作。", true)
    if (shizuku.service == null || !Shizuku.pingBinder()) return report("请先连接并授权 Shizuku。", true)
    _confirm.value = Operation(kind, app, spaceOf(app.userId))
  }

  fun dismissConfirm() {
    _confirm.value = null
  }

  fun confirm() {
    val op = _confirm.value ?: return
    _confirm.value = null
    val target = shizuku.service
    if (_operation.value != null || target == null) return report("Shizuku 服务不可用，请重新连接。", true)
    _operation.value = op
    val verb = if (op.kind == OperationKind.UNINSTALL) "卸载" else "恢复"
    log("开始${verb}（${op.space.detailedLabel}）：${op.app.name} (${op.app.pkg})")
    viewModelScope.launch {
      val raw = try {
        withContext(Dispatchers.IO) { call(target, op) }
      } catch (e: Exception) {
        "ERROR\n服务已断开或调用失败，请刷新核对应用状态：${e.message}"
      }
      val outcome = OperationOutcome.parse(raw)
      // Reflect the verified end state immediately; for user 0, the package broadcast will refine it shortly after.
      if (outcome.done) syncPackage(op.app.pkg, op.app.userId)
      if (outcome.done && op.kind == OperationKind.UNINSTALL) _selected.value = null
      _operation.value = null
      report(outcome.message, !outcome.done)
    }
  }

  private fun call(target: IUninstallService, op: Operation): String = when (op.kind) {
    OperationKind.UNINSTALL -> target.uninstall(op.app.pkg, op.app.userId)
    OperationKind.RESTORE -> target.restore(op.app.pkg, op.app.userId)
  }

  /** Logs and shows [text] to the user. */
  private fun report(text: String, error: Boolean) {
    log(text)
    notices.trySend(Notice(text, error))
  }

  private fun log(text: String) {
    val line = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date()) + "  " + text + "\n"
    _logs.update { (it + line).let { all -> if (all.length > LOG_LIMIT) all.takeLast(LOG_KEEP) else all } }
  }

  override fun onCleared() {
    shizuku.close()
  }
}
