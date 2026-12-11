package io.github.xiaolong125.lethe.core

import java.util.Locale

/**
 * Represents an Android user profile / space on the device (e.g. primary user 0, MIUI/ColorOS/OriginOS dual-app
 * user 999, Samsung Dual Messenger 95, Huawei/Honor App Twin 128, or AOSP Clone / Work / Private profiles).
 */
data class UserSpace(
  val id: Int,
  val name: String,
  val isPrimary: Boolean = id == 0,
  val isDual: Boolean = false,
) {
  /** Human-readable label including the numeric user ID for non-primary spaces. */
  val displayLabel: String
    get() = if (isPrimary) name else "$name ($id)"

  /** Detailed label used in dialogs and status descriptions. */
  val detailedLabel: String
    get() = "$name（用户 $id）"

  companion object {
    val PRIMARY = UserSpace(id = 0, name = "主空间", isPrimary = true, isDual = false)

    private val KNOWN_DUAL_USER_IDS = setOf(999, 95, 128)
    private val DUAL_NAME_HINTS = listOf(
      "xspace", "dual", "multiapp", "clone", "parallel", "twin", "双开", "分身",
    )

    fun fromRaw(id: Int, rawName: String?, userType: String?): UserSpace {
      if (id == 0) return PRIMARY
      val typeLower = userType?.lowercase(Locale.ROOT).orEmpty()
      val nameLower = rawName?.lowercase(Locale.ROOT).orEmpty()
      val isDual = id in KNOWN_DUAL_USER_IDS ||
        typeLower.contains("clone") ||
        DUAL_NAME_HINTS.any { nameLower.contains(it) }
      val displayName = when {
        isDual -> "双开空间"
        typeLower.contains("managed") -> "工作空间"
        typeLower.contains("private") -> "隐私空间"
        typeLower.contains("guest") -> "访客空间"
        !rawName.isNullOrBlank() -> rawName.trim()
        else -> "用户 $id"
      }
      return UserSpace(id = id, name = displayName, isPrimary = false, isDual = isDual)
    }

    /** Primary first, then dual spaces, then other profiles/users, each group ordered by user ID. */
    fun sortSpaces(spaces: List<UserSpace>): List<UserSpace> =
      spaces.distinctBy { it.id }.sortedWith(
        compareBy<UserSpace>(
          { if (it.isPrimary) 0 else if (it.isDual) 1 else 2 },
          { it.id },
        ),
      )
  }
}
