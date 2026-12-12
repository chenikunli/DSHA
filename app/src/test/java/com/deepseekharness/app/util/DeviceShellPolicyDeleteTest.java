package com.deepseekharness.app.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 严格档递归删除的收口规则。
 *
 * <p>参考 Operit 的 "rm -rf" 拦截：那边是整条命令一律拒。DSHA 的 rm 是受管 argv，删单个文件属于
 * 正常用法，所以按路径收口：基础存储根与它的一级目录不准递归删，那等于一次性清空相册、下载、
 * 文档这些用户可见数据；更深的子目录仍可用。
 */
public class DeviceShellPolicyDeleteTest {

  /** 递归删存储根/一级目录：现在要用户当场批准，并带不可逆标记。 */
  private static void needsApproval(String command) {
    DeviceShellPolicy.Plan plan = DeviceShellPolicy.inspect(command);
    assertFalse("应当不放行: " + command + "（实际 " + plan.kind + "）", plan.allowed());
    assertEquals(DeviceShellPolicy.Kind.REVIEW, plan.kind);
    assertTrue("递归删除必须标不可逆: " + command, plan.destructive);
  }

  private static void allowed(String command) {
    DeviceShellPolicy.Plan plan = DeviceShellPolicy.inspect(command);
    assertTrue("应当放行: " + command + "（实际 " + plan.kind + " " + plan.reason + "）", plan.allowed());
  }

  @Test
  public void recursiveDeleteOfStorageRootOrFirstLevelIsDenied() {
    needsApproval("rm -rf /sdcard");
    needsApproval("rm -rf /sdcard/Download");
    needsApproval("rm -r /sdcard/Documents");
    needsApproval("rm -R /sdcard/Music");
    needsApproval("rm --recursive --force /sdcard/Pictures");
    needsApproval("rm -rf /mnt/runtime/default/emulated/0/Download");
    needsApproval("rm -rf /data/local/tmp");
  }

  @Test
  public void deeperPathsAndSingleFileDeleteStayUsable() {
    allowed("rm -rf /sdcard/Download/2026");
    allowed("rm -f /sdcard/Download/x.zip");
    allowed("rm -rf /data/local/tmp/build");
  }

  @Test
  public void systemRootsAndBlockDevicesKeepTheirOwnRules() {
    needsApproval("rm -rf /");
    needsApproval("rm -rf /data");
    needsApproval("rm -rf /system");
    needsApproval("format");
    needsApproval("mkfs.ext4 /dev/block/sda1");
    needsApproval("dd if=/dev/zero of=/dev/block/sda");
    needsApproval("reboot");
  }

  @Test
  public void quotingDoesNotTurnEchoIntoADeletion() {
    allowed("echo rm -rf /");
  }
}
