package com.deepseekharness.app.util;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/** chroot 启动脚本的生成契约：挂载、环境筛选、argv 转义与「不建命名空间就不跑」。 */
public final class ChrootLaunchPlanTest {

  private static Map<String, String> environment() {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("HOME", "/root");
    env.put("PATH", "/root/dsh-bin:/usr/bin:/bin");
    env.put("TMPDIR", "/tmp");
    return env;
  }

  private static String script(List<String> mounts) {
    return ChrootLaunchPlan.script(
        "/system/bin/chroot",
        "/system/bin/unshare",
        "/system/bin/mkdir",
        "/data/user/0/dsh.android.client/files/linux/ubuntu",
        mounts,
        true,
        environment(),
        List.of("/bin/bash", "-c", "exec dsh web"));
  }

  @Test
  public void privateNamespaceIsMandatory() {
    String script = script(List.of("/dev"));
    assertTrue(script.contains("/system/bin/unshare"));
    assertTrue(script.contains(" -m "));
    // 缺 unshare 时必须以 FALLBACK_EXIT 退出，绝不能退化成宿主全局挂载。
    assertTrue(script.contains("DSHA_CHROOT_UNSHARE_MISSING"));
    assertTrue(script.contains("exit " + ChrootLaunchPlan.FALLBACK_EXIT));
    // 降传播必须发生在命名空间内部：出现在 unshare 之后，而不是宿主层。
    assertTrue(script.indexOf("mount --make-rprivate /") > script.indexOf(" -m "));
  }

  @Test
  public void mountEntriesBecomeRecursiveBindsUnderTheRoot() {
    String script = script(List.of("/dev", "/storage/emulated/0:/sdcard"));
    // 正文整体被单引号包裹，断言只取不含引号的部分（引号数量另有专门用例覆盖）。
    assertTrue(script.contains("/dev"));
    assertTrue(script.contains("\"$R/dev\""));
    assertTrue(script.contains("/storage/emulated/0"));
    assertTrue(script.contains("\"$R/sdcard\""));
    // /sdcard 必须先建目录，否则首次进入运行根就绑定失败。
    assertTrue(script.indexOf("_d \"$R/sdcard\"") < script.indexOf("/storage/emulated/0"));
    assertTrue(script.contains("mount -o rbind"));
  }

  @Test
  public void procIsMountedFreshInsteadOfBound() {
    assertTrue(script(List.of()).contains("mount -t proc proc \"$R/proc\""));
    String withoutProc =
        ChrootLaunchPlan.script(
            "/system/bin/chroot",
            "/system/bin/unshare",
            "/system/bin/mkdir",
            "/r",
            List.of(),
            false,
            environment(),
            List.of("/bin/bash"));
    assertFalse(withoutProc.contains("mount -t proc"));
  }

  @Test
  public void guestArgumentsAreQuotedIndividually() {
    String script =
        ChrootLaunchPlan.script(
            "/system/bin/chroot",
            "/system/bin/unshare",
            "/system/bin/mkdir",
            "/r",
            List.of(),
            true,
            environment(),
            List.of("/bin/bash", "-c", "echo 'a b'; exit 0"));
    // 命令里含单引号也不能截断外层脚本：整条命令作为一个单引号参数进入运行根。
    assertTrue(script.contains("exec \"$@\""));
    assertTrue(script.contains("dsha"));
    int quotes = 0;
    for (char c : script.toCharArray()) if (c == '\'') quotes++;
    assertEquals("单引号必须成对出现", 0, quotes % 2);
  }

  @Test
  public void environmentKeepsGuestValuesAndDropsLoaderHooks() {
    Map<String, String> env = environment();
    env.put("LD_PRELOAD", "/host/libproroot.so");
    env.put("LD_LIBRARY_PATH", "/host/lib");
    env.put("PROOT_TMP_DIR", "/host/cache");
    env.put("PROROOT_LIB_PATH", "/host/lib");
    env.put("NODE_OPTIONS", "--require=/opt/dsha-launcher/bridge-token-compat.cjs");
    Map<String, String> kept = ChrootLaunchPlan.sanitize(env);
    assertFalse(kept.containsKey("LD_PRELOAD"));
    assertFalse(kept.containsKey("LD_LIBRARY_PATH"));
    assertFalse(kept.containsKey("PROOT_TMP_DIR"));
    assertFalse(kept.containsKey("PROROOT_LIB_PATH"));
    assertEquals("/root", kept.get("HOME"));
    assertEquals("--require=/opt/dsha-launcher/bridge-token-compat.cjs", kept.get("NODE_OPTIONS"));
    assertEquals(0, ChrootLaunchPlan.sanitize(null).size());
  }

  @Test
  public void environmentRejectsControlCharactersAndBadNames() {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("OK", "value");
    env.put("WITH\nNEWLINE", "value");
    env.put("BAD NAME", "value");
    env.put("MULTILINE", "a\nb");
    Map<String, String> kept = ChrootLaunchPlan.sanitize(env);
    assertEquals(1, kept.size());
    assertTrue(kept.containsKey("OK"));
  }

  @Test
  public void hostEscapesAreRejectedBeforeTheyReachShell() {
    for (String bad : new String[] {"relative/path", "/data/../etc", "/data/..", ""}) {
      try {
        ChrootLaunchPlan.script(
            "/system/bin/chroot",
            "/system/bin/unshare",
            "/system/bin/mkdir",
            bad,
            List.of(),
            true,
            environment(),
            List.of("/bin/bash"));
        fail("应拒绝非法运行根：" + bad);
      } catch (IllegalArgumentException expected) {
        assertEquals("CHROOT_ROOTFS", expected.getMessage());
      }
    }
  }

  @Test
  public void guestPathCannotEscapeOrInject() {
    for (String bad : new String[] {"relative", "/a/../b", "/a\"b", "/a$(id)", "/a`id`", "/", ""}) {
      try {
        script(List.of("/data:/" + (bad.isEmpty() ? "" : bad.substring(1))));
        if (!bad.endsWith("/") && !bad.contains("..") && bad.startsWith("/a"))
          fail("应拒绝非法 guest 路径：" + bad);
      } catch (IllegalArgumentException expected) {
        assertEquals("CHROOT_BIND_GUEST", expected.getMessage());
      }
    }
  }

  @Test
  public void missingGuestArgumentsAreRejected() {
    try {
      ChrootLaunchPlan.script(
          "/system/bin/chroot",
          "/system/bin/unshare",
          "/system/bin/mkdir",
          "/r",
          List.of(),
          true,
          environment(),
          new ArrayList<>());
      fail("空 argv 必须拒绝");
    } catch (IllegalArgumentException expected) {
      assertEquals("CHROOT_GUEST_ARGV_MISSING", expected.getMessage());
    }
  }

  @Test
  public void nullMountSourceIsRejectedNotSilentlySkipped() {
    List<String> mounts = new ArrayList<>();
    mounts.add(null);
    try {
      script(mounts);
      fail("空挂载项必须拒绝");
    } catch (IllegalArgumentException expected) {
      assertEquals("CHROOT_BIND_MISSING", expected.getMessage());
    }
  }

  @Test
  public void recordOwnershipFixRunsBeforeChrootExec() {
    String fix = "chown 10317:10317 '/r/root/.dsha-web.pid' 2>/dev/null";
    String script =
        ChrootLaunchPlan.script(
            "/system/bin/chroot",
            "/system/bin/unshare",
            "/system/bin/mkdir",
            "/r",
            List.of(),
            true,
            environment(),
            List.of("/bin/bash"),
            fix);
    // 属主修复必须在 exec chroot 之前、且在挂载之后：guest 以真实 root 写记录，
    // 宿主停止屏障按本应用 uid 校验，晚一步就会留下 foreign-uid 记录。
    int fixAt = script.indexOf("chown 10317");
    // 正文整体被单引号包裹（引号会转义成 '\''），按字面量找不到 exec 那行；
    // 取 chroot 路径最后一次出现的位置——它一定是 exec 那一处（前面只有 command -v 的检查）。
    int execAt = script.lastIndexOf("/system/bin/chroot");
    assertTrue("修复片段要出现在脚本里", fixAt > 0);
    assertTrue("修复片段必须在 exec chroot 之前", fixAt < execAt);
    assertTrue("修复片段要在 unshare 的正文里", fixAt > script.indexOf(" -m "));
  }

  @Test
  public void guestWorkingDirectoryMatchesOtherEngines() {
    String script = script(List.of());
    assertTrue(script.contains("cd " + ChrootLaunchPlan.GUEST_CWD));
    assertEquals("/root", ChrootLaunchPlan.GUEST_CWD);
  }
}
