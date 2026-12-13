package com.deepseekharness.app.util;

import static org.junit.Assert.*;

import org.junit.Test;

/**
 * 「未知/特殊命令改为向用户申请」的分类契约。
 *
 * <p>核心不变式：白名单外、参数不识别、脚本语法、危险类别 → {@link DeviceShellPolicy.Kind#REVIEW}
 * （可批准，危险类别带 {@code destructive}）；结构性不可执行（空命令、NUL、冒充受管启动器、短信混进
 * 脚本）→ {@link DeviceShellPolicy.Kind#DENY}，批准也不放行。
 */
public final class DeviceShellPolicyReviewTest {

  private static DeviceShellPolicy.Plan review(String command) {
    DeviceShellPolicy.Plan plan = DeviceShellPolicy.inspect(command);
    assertEquals(command, DeviceShellPolicy.Kind.REVIEW, plan.kind);
    assertFalse("REVIEW 不能同时算放行: " + command, plan.allowed());
    assertEquals("批准后执行的就是用户看到的那条", command, plan.review);
    return plan;
  }

  @Test
  public void unknownCommandBecomesApprovalInsteadOfBlock() {
    for (String command :
        new String[] {
          "UNKNOWN",
          "/data/local/tmp/ls /",
          "env ls /",
          "sh -c 'rm -rf /sdcard/Pictures'",
          "python3 -c 'print(1)'",
          "node -e 'process.exit()'",
          "service call power 1",
          "cmd settings put global x 1"
        }) review(command);
  }

  @Test
  public void specialSyntaxKeepsTheOriginalText() {
    for (String command :
        new String[] {
          "ls / | head",
          "ls /; id",
          "ls / && id",
          "echo hi > /sdcard/Download/a",
          "cat $(getprop)",
          "cat `id`"
        }) assertEquals(command, review(command).review);
  }

  @Test
  public void destructiveCategoriesAreFlaggedForTheWarning() {
    for (String command :
        new String[] {
          "mkfs.ext4 /dev/block/sda",
          "dd if=/dev/zero of=/dev/block/sda",
          "fastboot devices",
          "reboot bootloader",
          "mount -o remount,rw /system",
          "setenforce 0",
          "settings put global x 1",
          "pm clear example.app",
          "rm -rf /sdcard/DCIM",
          "rm -rf /"
        }) assertTrue("必须标不可逆: " + command, review(command).destructive);
  }

  @Test
  public void dangerousActionInsideAnUnknownExecutorIsStillFlagged() {
    // `sh -c 'rm -rf /sdcard/DCIM'` 走的是「不认识 sh」，但确认框必须同样提示不可逆。
    assertTrue(review("sh -c 'rm -rf /sdcard/DCIM'").destructive);
    assertTrue(review("bash -c \"dd if=/dev/zero of=/dev/block/sda\"").destructive);
  }

  @Test
  public void ordinaryReviewCommandsCarryNoDestructiveFlag() {
    assertFalse(review("date -s 20260101").destructive);
    assertFalse(review("grep -Q x /file").destructive);
    assertFalse(review("UNKNOWN").destructive);
  }

  @Test
  public void structuralFailuresStayDeniedEvenWithApproval() {
    for (String command :
        new String[] {"", "   ", "getprop\u0000", "app_process /system/bin com.example.Main"}) {
      DeviceShellPolicy.Plan plan = DeviceShellPolicy.inspect(command);
      assertEquals(command, DeviceShellPolicy.Kind.DENY, plan.kind);
      assertFalse(plan.allowed());
    }
  }

  @Test
  public void smsSurfaceCannotBeApprovedIntoAScript() {
    for (String command :
        new String[] {
          "sh -c 'content query --uri content://sms/inbox'",
          "content query --uri content://sms/inbox"
        }) {
      DeviceShellPolicy.Plan plan = DeviceShellPolicy.inspect(command);
      assertNotEquals(
          "短信只允许单条 content query，不能被批准成脚本: " + command, DeviceShellPolicy.Kind.REVIEW, plan.kind);
    }
  }

  @Test
  public void relaxedTierStillFlagsIrreversibleAsApproval() {
    DeviceShellPolicy.Plan relaxed =
        DeviceShellPolicy.inspect("fastboot devices", DeviceShellPolicy.Mode.RELAXED);
    assertEquals(DeviceShellPolicy.Kind.REVIEW, relaxed.kind);
    assertTrue(relaxed.destructive);
    // 完全放宽档保持历史行为：整条命令作为原始 shell 执行。
    assertEquals(
        DeviceShellPolicy.Kind.SHELL,
        DeviceShellPolicy.inspect("fastboot devices", DeviceShellPolicy.Mode.FULL).kind);
  }

  @Test
  public void hostGuardOnlyClassifies() {
    assertNotNull(HostDeviceCommandGuard.dangerous("fastboot devices"));
    assertNotNull(HostDeviceCommandGuard.dangerous("dd if=x of=/dev/block/by-name/boot"));
    assertNull(HostDeviceCommandGuard.dangerous("getprop ro.product.model"));
    // 兼容视图仍返回旧前缀文本，历史调用点不用改。
    assertTrue(HostDeviceCommandGuard.rejection("reboot").startsWith("[POLICY_BLOCKED] "));
  }

  @Test
  public void approvalPlanCanBeBuiltExplicitly() {
    DeviceShellPolicy.Plan plan =
        DeviceShellPolicy.requireApproval("whatever-1", true, "命中不可逆设备操作");
    assertEquals(DeviceShellPolicy.Kind.REVIEW, plan.kind);
    assertTrue(plan.destructive);
    assertEquals("whatever-1", plan.review);
    assertTrue(plan.reason.startsWith("[APPROVAL_REQUIRED] "));
  }

  @Test
  public void whitelistedCommandsStayAutomatic() {
    assertEquals(DeviceShellPolicy.Kind.READ, DeviceShellPolicy.inspect("ls /").kind);
    assertEquals(
        DeviceShellPolicy.Kind.FILE,
        DeviceShellPolicy.inspect("mkdir -p /sdcard/Download/project").kind);
    assertEquals(
        DeviceShellPolicy.Kind.STOP, DeviceShellPolicy.inspect("am force-stop example.app").kind);
  }
}
