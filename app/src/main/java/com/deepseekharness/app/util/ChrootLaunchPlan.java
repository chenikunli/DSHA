package com.deepseekharness.app.util;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * chroot 运行方式的宿主脚本生成器（纯逻辑，无 Android API）。
 *
 * <p>为什么生成脚本而不是直接拼 argv：chroot(2) 需要真实 root 权限，Android 应用进程无论
 * 用 proot 还是 proroot 都只是「假 root」，拿不到 CAP_SYS_CHROOT，也拿不到挂载权限。所以
 * 这条路必须经 {@code su -c <脚本>} 在 root 域里完成「私有挂载命名空间 + 挂载 + chroot + exec」
 * 这一串动作，进程 argv 只有 {@code [su, -c, 脚本]} 三项。
 *
 * <p>三条硬约束写死在生成结果里，不做「尽力而为」的退化：
 * <ul>
 *   <li>必须有 {@code unshare -m}：挂载必须留在私有命名空间，失败直接以 78 退出。挂到宿主
 *       全局命名空间会污染系统（退出后 /proc、/dev 仍是别人的 bind），比跑不起来危险得多。</li>
 *   <li>必须能执行 {@code chroot} 助手：缺失同样以 78 退出，让上层回退 proot。</li>
 *   <li>guest 命令统一经 {@code /bin/bash -c '… exec "$@"' dsha <argv…>} 转交：既保证 cwd 落在
 *       {@code /root}，也让 argv 逐项按 POSIX 单引号转义后原样进入运行根，不经过第二层字符串拼接。</li>
 * </ul>
 *
 * <p>本类只描述「怎么进运行根」，不判断用户是否已授权 root、不判断 rootfs 是否就绪 —— 那些
 * 属于 {@code ContainerRuntime.Chroot} 与启动门禁的职责。
 */
public final class ChrootLaunchPlan {

  /** 脚本里表示「回退到 proot」的退出码：与容器启动失败区分开，便于上层记录原因。 */
  public static final int FALLBACK_EXIT = 78;

  /** guest 内的工作目录，与 proot 的 {@code --cwd=/root}、proroot 的 {@code -w /root} 对齐。 */
  public static final String GUEST_CWD = "/root";

  /** 默认的宿主 chroot 助手：Android 11+ 的 toybox 自带 applet。 */
  public static final String DEFAULT_CHROOT_BINARY = "/system/bin/chroot";

  /** 默认的命名空间助手。 */
  public static final String DEFAULT_UNSHARE_BINARY = "/system/bin/unshare";

  private static final String DEFAULT_MKDIR = "/system/bin/mkdir";

  private ChrootLaunchPlan() {}

  /**
   * 生成交给 {@code su -c} 的完整脚本。
   *
   * @param rootfs 宿主上运行根的绝对路径（chroot 的目标）
   * @param mounts 挂载清单，元素为 {@code host} 或 {@code host:guest}，均为绝对路径；源不存在时
   *     脚本跳过该项（与 proot 的 {@code BIND_SKIPPED} 语义一致）
   * @param procMount 是否在 {@code <rootfs>/proc} 上挂一份新的 procfs（chroot 必开；测试可关）
   * @param environment 需要写进 guest 的环境变量，键必须符合 POSIX 变量名
   * @param guestArgv 进入运行根后要执行的 argv，至少一项
   * @return 可直接作为 {@code su -c} 单个参数的脚本正文
   */
  public static String script(
      String rootfs,
      List<String> mounts,
      boolean procMount,
      Map<String, String> environment,
      List<String> guestArgv) {
    return script(
        DEFAULT_CHROOT_BINARY,
        DEFAULT_UNSHARE_BINARY,
        DEFAULT_MKDIR,
        rootfs,
        mounts,
        procMount,
        environment,
        guestArgv,
        "");
  }

  /** 同上，允许注入助手路径（单元测试与非常规 ROM）。 */
  public static String script(
      String chrootBinary,
      String unshareBinary,
      String mkdirBinary,
      String rootfs,
      List<String> mounts,
      boolean procMount,
      Map<String, String> environment,
      List<String> guestArgv) {
    return script(
        chrootBinary,
        unshareBinary,
        mkdirBinary,
        rootfs,
        mounts,
        procMount,
        environment,
        guestArgv,
        "");
  }

  /**
   * 同上，另带一段在 {@code chroot} 前执行的「属主修复」脚本片段。
   *
   * <p>为什么需要它：guest 以真实 root 运行，会把 {@code /root/.dsha-web.pid}、
   * {@code .dsha-web.identity}、{@code .dsha-stopped} 写成 root 属主；宿主侧停止屏障按本应用 uid
   * 校验这些记录，切回 proot/proroot 后就会以 {@code WEB_STOP_RECORD_FOREIGN_UID} 拒绝启动。
   * 片段由 {@code ContainerRuntime.Chroot} 生成（它知道宿主路径与本应用 uid），这里只负责把它
   * 放在 {@code exec chroot} 之前、挂载之后执行。
   */
  public static String script(
      String chrootBinary,
      String unshareBinary,
      String mkdirBinary,
      String rootfs,
      List<String> mounts,
      boolean procMount,
      Map<String, String> environment,
      List<String> guestArgv,
      String beforeChroot) {
    String root = absolutePath(rootfs, "CHROOT_ROOTFS");
    String chroot = absolutePath(chrootBinary, "CHROOT_BINARY");
    String unshare = absolutePath(unshareBinary, "CHROOT_UNSHARE");
    String mkdir = absolutePath(mkdirBinary, "CHROOT_MKDIR");
    if (guestArgv == null || guestArgv.isEmpty())
      throw new IllegalArgumentException("CHROOT_GUEST_ARGV_MISSING");
    for (String value : guestArgv)
      if (value == null) throw new IllegalArgumentException("CHROOT_GUEST_ARGV_NULL");

    StringBuilder body = new StringBuilder(1024);
    body.append("set -eu\n");
    body.append("R=").append(ShellQuote.arg(root)).append('\n');
    body.append("command -v ")
        .append(ShellQuote.arg(chroot))
        .append(" >/dev/null 2>&1 || { echo ")
        .append(ShellQuote.arg("DSHA_CHROOT_HELPER_MISSING"))
        .append(" >&2; exit ")
        .append(FALLBACK_EXIT)
        .append("; }\n");
    body.append("[ -d \"$R\" ] || { echo ")
        .append(ShellQuote.arg("DSHA_CHROOT_ROOTFS_MISSING"))
        .append(" >&2; exit ")
        .append(FALLBACK_EXIT)
        .append("; }\n");
    body.append("[ -x \"$R/bin/bash\" ] || { echo ")
        .append(ShellQuote.arg("DSHA_CHROOT_SHELL_MISSING"))
        .append(" >&2; exit ")
        .append(FALLBACK_EXIT)
        .append("; }\n");
    // 继承下来的挂载属性默认是 shared，会反向传播到宿主；先降成 private 再挂。
    body.append("mount --make-rprivate / 2>/dev/null || true\n");
    body.append("_d() { [ -d \"$1\" ] || ")
        .append(ShellQuote.arg(mkdir))
        .append(" -p \"$1\" 2>/dev/null || true; }\n");
    body.append(
        "_mb() { [ -e \"$1\" ] || return 0; mount -o rbind \"$1\" \"$2\" 2>/dev/null"
            + " || mount -o bind \"$1\" \"$2\"; }\n");
    if (procMount) {
      body.append("_d \"$R/proc\"\n");
      body.append(
          "mount -t proc proc \"$R/proc\" 2>/dev/null || mount -t proc none \"$R/proc\" 2>/dev/null || true\n");
    }
    for (String item : mounts == null ? List.<String>of() : mounts) {
      Mount mount = Mount.parse(item);
      body.append("_d \"$R").append(escapeGuest(mount.guest())).append("\"\n");
      body.append("_mb ")
          .append(ShellQuote.arg(mount.host()))
          .append(" \"$R")
          .append(escapeGuest(mount.guest()))
          .append("\"\n");
    }
    if (beforeChroot != null && !beforeChroot.isEmpty()) body.append(beforeChroot).append('\n');
    for (Map.Entry<String, String> entry : sanitize(environment).entrySet())
      body.append("export ")
          .append(entry.getKey())
          .append('=')
          .append(ShellQuote.arg(entry.getValue()))
          .append('\n');
    body.append("exec ")
        .append(ShellQuote.arg(chroot))
        .append(" \"$R\" /bin/bash -c ")
        .append(ShellQuote.arg("cd " + GUEST_CWD + " 2>/dev/null || true; exec \"$@\""))
        .append(" dsha");
    for (String value : guestArgv) body.append(' ').append(ShellQuote.arg(value));
    body.append('\n');

    // 外层只做一件事：在私有挂载命名空间里重跑同一份正文，退出即自动解锁全部挂载。
    StringBuilder script = new StringBuilder(body.length() + 128);
    script.append("set -eu\n");
    script
        .append("command -v ")
        .append(ShellQuote.arg(unshare))
        .append(" >/dev/null 2>&1 || { echo ")
        .append(ShellQuote.arg("DSHA_CHROOT_UNSHARE_MISSING"))
        .append(" >&2; exit ")
        .append(FALLBACK_EXIT)
        .append("; }\n");
    script
        .append("exec ")
        .append(ShellQuote.arg(unshare))
        .append(" -m /bin/sh -c ")
        .append(ShellQuote.arg(body.toString()));
    script.append('\n');
    return script.toString();
  }

  /**
   * guest 环境筛选：丢掉宿主/容器的加载器变量，其余保持原样（顺序稳定）。
   *
   * <p>{@code LD_PRELOAD} / {@code LD_LIBRARY_PATH} 在 chroot 里指向宿主 bionic 库，留着会让
   * guest 的 glibc 程序加载错库；{@code PROOT_*}、{@code PROROOT_*} 是别的引擎的私有输入，
   * 带进真实 root 环境没有意义。
   */
  public static Map<String, String> sanitize(Map<String, String> environment) {
    Map<String, String> kept = new LinkedHashMap<>();
    if (environment == null) return kept;
    List<String> blocked = blockedPrefixes();
    for (Map.Entry<String, String> entry : environment.entrySet()) {
      String key = entry.getKey(), value = entry.getValue();
      if (key == null || value == null) continue;
      if (!key.matches("[A-Za-z_][A-Za-z0-9_]{0,99}")) continue;
      if (value.indexOf('\0') >= 0 || value.indexOf('\n') >= 0) continue;
      boolean skip = false;
      for (String prefix : blocked)
        if (key.startsWith(prefix) || key.equals(prefix)) {
          skip = true;
          break;
        }
      if (!skip) kept.put(key, value);
    }
    return kept;
  }

  private static List<String> blockedPrefixes() {
    List<String> prefixes = new ArrayList<>();
    prefixes.add("LD_");
    prefixes.add("PROOT_");
    prefixes.add("PROROOT_");
    return prefixes;
  }

  private static String absolutePath(String value, String error) {
    if (value == null) throw new IllegalArgumentException(error);
    if (value.isEmpty()
        || value.charAt(0) != '/'
        || value.indexOf('\0') >= 0
        || value.indexOf('\n') >= 0
        || value.equals("/..")
        || value.contains("/../")
        || value.endsWith("/..")) throw new IllegalArgumentException(error);
    return value;
  }

  /** guest 路径直接嵌进 {@code "$R<guest>"}，因此只接受绝对路径且不允许上跳。 */
  private static String escapeGuest(String guest) {
    if (guest == null
        || guest.isEmpty()
        || guest.charAt(0) != '/'
        || guest.indexOf('\0') >= 0
        || guest.indexOf('\n') >= 0
        || guest.indexOf('"') >= 0
        || guest.indexOf('$') >= 0
        || guest.indexOf('`') >= 0
        || guest.indexOf('\\') >= 0
        || guest.equals("/..")
        || guest.contains("/../")
        || guest.endsWith("/..")
        || guest.endsWith("/")) throw new IllegalArgumentException("CHROOT_BIND_GUEST");
    return guest;
  }

  private record Mount(String host, String guest) {
    static Mount parse(String value) {
      if (value == null) throw new IllegalArgumentException("CHROOT_BIND_MISSING");
      int split = value.lastIndexOf(':');
      String host = split < 0 ? value : value.substring(0, split);
      String guest = split < 0 ? value : value.substring(split + 1);
      if (split >= 0 && !guest.startsWith("/")) {
        // 宿主路径本身带冒号时按整条对象处理（不会出现在本项目的挂载清单里）。
        host = value;
        guest = value;
      }
      return new Mount(absolutePath(host, "CHROOT_BIND_HOST"), guest);
    }
  }
}
