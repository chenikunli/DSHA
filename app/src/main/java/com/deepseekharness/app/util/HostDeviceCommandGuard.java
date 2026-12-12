package com.deepseekharness.app.util;

import java.util.Locale;

/**
 * 本机设备命令的危险类别判定。
 *
 * <p>历史上这里直接拒绝刷机、重启、写块设备这类命令。现在只负责<b>认出</b>它们：判定结果交给
 * {@link DeviceShellPolicy} 生成「需要用户批准」的计划，批准框据此显示不可逆警告。也就是说
 * 「禁止」变成了「必须问用户」，而不是悄悄放行。
 */
public final class HostDeviceCommandGuard {
  private HostDeviceCommandGuard() {}

  /** 命中的规则文本；{@code null} 表示不在危险类别内。 */
  public static String dangerous(String command) {
    if (command == null) return null;
    String flat = command.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    if (flat.isEmpty()) return null;
    String[] rules = {
      "fastboot",
      "flash",
      "flash_image",
      "of=/dev/block",
      ">/dev/block",
      "> /dev/block",
      " reboot",
      "reboot ",
      "shutdown",
      "poweroff",
      "halt",
      "adb server",
      "adb nodaemon",
      "mkfs",
      "wipefs",
      "format",
      "erase",
      "mount ",
      "umount ",
      "update_engine_client",
      "bootctl",
      "recovery --wipe",
      "erase userdata",
      "wipe userdata"
    };
    for (String rule : rules) {
      if (flat.equals(rule.trim()) || flat.contains(rule))
        return com.deepseekharness.app.util.UiText.format(
            "命中不可逆设备操作（%s）：刷机、重启、分区或写块设备", rule.trim());
    }
    return null;
  }

  /** 旧判据的兼容视图；新代码应读 {@link #dangerous} 并转成批准流程。 */
  public static String rejection(String command) {
    String reason = dangerous(command);
    return reason == null ? null : "[POLICY_BLOCKED] " + reason;
  }

  public static boolean allowed(String command) {
    return dangerous(command) == null;
  }
}
