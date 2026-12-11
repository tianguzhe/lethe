package io.github.xiaolong125.lethe.core

/**
 * Compact line/tab-delimited codec for structured queries over [io.github.xiaolong125.lethe.IUninstallService].
 * Keeping payloads minimal avoids Android Binder's 1 MB transaction limit even with hundreds of packages.
 */
object ServiceProtocol {
  private const val OK_HEADER = "OK"
  private const val ERROR_HEADER = "ERROR"

  fun ok(lines: List<String>): String =
    if (lines.isEmpty()) "$OK_HEADER\n" else "$OK_HEADER\n${lines.joinToString("\n")}"

  fun error(message: String): String = "$ERROR_HEADER\n$message"

  fun encodeUsers(users: List<RawUser>): String = ok(
    users.map { u ->
      listOf(u.id.toString(), escape(u.name.orEmpty()), escape(u.userType.orEmpty())).joinToString("\t")
    },
  )

  fun decodeUsers(raw: String): List<UserSpace> {
    val body = unwrapBody(raw)
    if (body.isEmpty()) return emptyList()
    return body.lineSequence()
      .filter { it.isNotEmpty() }
      .mapNotNull { line ->
        val cols = line.split('\t')
        if (cols.size < 3) return@mapNotNull null
        val id = cols[0].toIntOrNull() ?: return@mapNotNull null
        UserSpace.fromRaw(
          id = id,
          rawName = unescape(cols[1]).ifEmpty { null },
          userType = unescape(cols[2]).ifEmpty { null },
        )
      }
      .toList()
  }

  fun encodePackages(entries: List<AppEntry>): String = ok(
    entries.map { e ->
      listOf(
        escape(e.pkg),
        escape(e.name),
        if (e.system) "1" else "0",
        if (e.installed) "1" else "0",
        if (e.enabled) "1" else "0",
        escape(e.versionName.orEmpty()),
        e.firstInstallTime.toString(),
        e.lastUpdateTime.toString(),
        e.apkBytes.toString(),
        escape(e.sourceDir.orEmpty()),
        e.userId.toString(),
      ).joinToString("\t")
    },
  )

  fun decodePackages(raw: String): List<AppEntry> {
    val body = unwrapBody(raw)
    if (body.isEmpty()) return emptyList()
    return body.lineSequence()
      .filter { it.isNotEmpty() }
      .mapNotNull { line ->
        val cols = line.split('\t')
        if (cols.size < 11) return@mapNotNull null
        AppEntry(
          pkg = unescape(cols[0]),
          name = unescape(cols[1]),
          system = cols[2] == "1",
          installed = cols[3] == "1",
          enabled = cols[4] == "1",
          versionName = unescape(cols[5]).ifEmpty { null },
          firstInstallTime = cols[6].toLongOrNull() ?: 0L,
          lastUpdateTime = cols[7].toLongOrNull() ?: 0L,
          apkBytes = cols[8].toLongOrNull() ?: 0L,
          sourceDir = unescape(cols[9]).ifEmpty { null },
          userId = cols[10].toIntOrNull() ?: 0,
        )
      }
      .toList()
  }

  private fun unwrapBody(raw: String): String {
    val newline = raw.indexOf('\n')
    if (newline < 0) throw IllegalStateException("服务返回格式异常：$raw")
    val header = raw.substring(0, newline)
    val body = raw.substring(newline + 1)
    if (header == ERROR_HEADER) throw IllegalStateException(body.ifBlank { "服务执行失败" })
    if (header != OK_HEADER) throw IllegalStateException("服务返回未知状态：$header")
    return body
  }

  private fun escape(value: String): String = buildString(value.length) {
    for (ch in value) {
      when (ch) {
        '\\' -> append("\\\\")
        '\t' -> append("\\t")
        '\n' -> append("\\n")
        '\r' -> append("\\r")
        else -> append(ch)
      }
    }
  }

  private fun unescape(value: String): String = buildString(value.length) {
    var i = 0
    while (i < value.length) {
      val ch = value[i]
      if (ch == '\\' && i + 1 < value.length) {
        when (value[i + 1]) {
          '\\' -> append('\\')
          't' -> append('\t')
          'n' -> append('\n')
          'r' -> append('\r')
          else -> {
            append('\\')
            append(value[i + 1])
          }
        }
        i += 2
      } else {
        append(ch)
        i += 1
      }
    }
  }

  data class RawUser(val id: Int, val name: String?, val userType: String?)
}
