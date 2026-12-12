package com.deepseekharness.app.util;

/**
 * 本次实际运行方式的展示与诊断标签：proot 区分是否带 seccomp 过滤。
 *
 * <p>无 seccomp 过滤（{@code PROOT_NO_SECCOMP=1}，首次部署探测失败时的兼容档）每个系统调用都经 ptrace
 * 拦截，启动明显更慢；启动日志与诊断导出必须能看出用户落在哪一档。只描述实际启动参数，不参与运行方式选择。
 */
public final class RuntimeModeLabel {
  private RuntimeModeLabel() {}

  /** 可持久化的运行方式 id，顺序即配置页的展示顺序（proot 默认）。 */
  public static final java.util.List<String> ORDER =
      java.util.List.of("proot", "proroot", "chroot");

  /**
   * 把任意存值收敛成已知 id。
   *
   * <p>SharedPreferences 里的值可能来自旧版本、手工迁移或测试归档；未知值一律按 proot 处理，
   * 但<b>不改写</b>存储（写回由调用方的保存动作决定），这样回滚到旧版本时行为仍可预测。
   */
  public static String known(String id) {
    // List.of 的 contains(null) 会抛 NPE，所以先挡空值再查表。
    if (id == null) return "proot";
    return ORDER.contains(id) ? id : "proot";
  }

  /** 配置页用的可读名称；未知 id 回落 proot 的名称。 */
  public static String name(String id) {
    return switch (known(id)) {
      case "proroot" ->
          UiText.choose("proroot（实验，零 ptrace 开销）", "proroot (experimental, no ptrace overhead)");
      case "chroot" -> UiText.choose("chroot（需 root，真实隔离）", "chroot (needs root, real isolation)");
      default -> UiText.choose("proot（默认，稳定）", "proot (default, stable)");
    };
  }

  /** 稳定的诊断键：proroot / proot-seccomp / proot-no-seccomp；其它运行时原样返回。 */
  public static String key(String runtimeId, boolean seccompDisabled) {
    if (!"proot".equals(runtimeId)) return String.valueOf(runtimeId);
    return seccompDisabled ? "proot-no-seccomp" : "proot-seccomp";
  }

  /** 启动日志用的可读标签；proroot 不受 seccomp 设置影响。 */
  public static String display(String runtimeId, boolean seccompDisabled) {
    if ("chroot".equals(runtimeId)) return name("chroot");
    if (!"proot".equals(runtimeId)) return String.valueOf(runtimeId);
    return seccompDisabled
        ? UiText.choose("proot（兼容模式：无 seccomp）", "proot (compatibility mode: no seccomp)")
        : UiText.choose("proot（seccomp 过滤）", "proot (seccomp filter)");
  }
}
