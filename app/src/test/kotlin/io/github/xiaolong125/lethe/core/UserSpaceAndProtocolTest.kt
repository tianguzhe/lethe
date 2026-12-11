package io.github.xiaolong125.lethe.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UserSpaceAndProtocolTest {
  @Test fun classifiesCommonDualAndProfileSpaces() {
    val primary = UserSpace.fromRaw(0, "Owner", "android.os.usertype.full.SYSTEM")
    assertTrue(primary.isPrimary)
    assertFalse(primary.isDual)
    assertEquals("主空间", primary.displayLabel)

    val miui = UserSpace.fromRaw(999, "XSpace", null)
    assertTrue(miui.isDual)
    assertEquals("双开空间 (999)", miui.displayLabel)

    val samsung = UserSpace.fromRaw(95, "Dual Messenger", null)
    assertTrue(samsung.isDual)
    assertEquals("双开空间 (95)", samsung.displayLabel)

    val huawei = UserSpace.fromRaw(128, "App Twin", null)
    assertTrue(huawei.isDual)
    assertEquals("双开空间 (128)", huawei.displayLabel)

    val aospClone = UserSpace.fromRaw(11, "Clone", "android.os.usertype.profile.CLONE")
    assertTrue(aospClone.isDual)
    assertEquals("双开空间 (11)", aospClone.displayLabel)

    val work = UserSpace.fromRaw(10, "Work profile", "android.os.usertype.profile.MANAGED")
    assertFalse(work.isDual)
    assertEquals("工作空间 (10)", work.displayLabel)
  }

  @Test fun sortsPrimaryThenDualThenOthers() {
    val sorted = UserSpace.sortSpaces(
      listOf(
        UserSpace.fromRaw(10, "Work", "android.os.usertype.profile.MANAGED"),
        UserSpace.fromRaw(999, "XSpace", null),
        UserSpace.fromRaw(0, "Owner", null),
        UserSpace.fromRaw(12, "Clone", "android.os.usertype.profile.CLONE"),
      ),
    )
    assertEquals(listOf(0, 12, 999, 10), sorted.map { it.id })
  }

  @Test fun roundTripsUsersProtocol() {
    val encoded = ServiceProtocol.encodeUsers(
      listOf(
        ServiceProtocol.RawUser(0, "Owner", "android.os.usertype.full.SYSTEM"),
        ServiceProtocol.RawUser(999, "XSpace\t双开", null),
      ),
    )
    val decoded = ServiceProtocol.decodeUsers(encoded)
    assertEquals(2, decoded.size)
    assertEquals(0, decoded[0].id)
    assertEquals(999, decoded[1].id)
    assertTrue(decoded[1].isDual)
  }

  @Test fun roundTripsPackagesWithSpecialCharacters() {
    val entries = listOf(
      AppEntry(
        pkg = "com.tencent.mm",
        name = "微信\t双开\n测试\\1",
        system = false,
        installed = true,
        enabled = true,
        versionName = "8.0.50",
        firstInstallTime = 1000L,
        lastUpdateTime = 2000L,
        apkBytes = 123456L,
        sourceDir = "/data/app/com.tencent.mm/base.apk",
        userId = 999,
      ),
      AppEntry(
        pkg = "com.android.system",
        name = "System App",
        system = true,
        installed = false,
        enabled = false,
        versionName = null,
        firstInstallTime = 0L,
        lastUpdateTime = 0L,
        apkBytes = 0L,
        sourceDir = null,
        userId = 999,
      ),
    )
    val encoded = ServiceProtocol.encodePackages(entries)
    val decoded = ServiceProtocol.decodePackages(encoded)
    assertEquals(entries, decoded)
  }

  @Test(expected = IllegalStateException::class)
  fun decodeThrowsOnErrorResponse() {
    ServiceProtocol.decodePackages(ServiceProtocol.error("SecurityException: denied"))
  }
}
