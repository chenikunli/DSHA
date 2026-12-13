package com.deepseekharness.app.util;

import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.junit.Test;

/** 批准票据：绑定命令正文、单次使用、限时、可绑代次。 */
public final class DeviceCommandApprovalsTest {

  private static final long NOW = 1_000_000L;

  @Test
  public void digestIsStableSha256OfTheExactText() throws Exception {
    String expected =
        java.util.HexFormat.of()
            .formatHex(
                MessageDigest.getInstance("SHA-256")
                    .digest("ls /".getBytes(StandardCharsets.UTF_8)));
    assertEquals(expected, DeviceCommandApprovals.digest("ls /"));
    assertEquals(DeviceCommandApprovals.digest("ls /"), DeviceCommandApprovals.digest("ls /"));
    // 空白差异算不同命令：批准 "ls /" 不等于批准 "ls  /"。
    assertNotEquals(DeviceCommandApprovals.digest("ls /"), DeviceCommandApprovals.digest("ls  /"));
    // null 与空串都按空命令处理（它们本来就属于 DENY 类，不会被批准执行）。
    assertEquals(DeviceCommandApprovals.digest(null), DeviceCommandApprovals.digest(""));
  }

  @Test
  public void ticketUnlocksExactlyOneCommandOnce() {
    var ticket = DeviceCommandApprovals.issue("rm -rf /sdcard/DCIM", 7, true, NOW);
    assertTrue(ticket.destructive);
    assertEquals(7, ticket.generation);
    assertTrue(ticket.permits("rm -rf /sdcard/DCIM", 7, NOW + 10));
    assertTrue(ticket.use("rm -rf /sdcard/DCIM", 7, NOW + 10));
    // 用过即作废：同一条命令不能第二次借票放行。
    assertFalse(ticket.use("rm -rf /sdcard/DCIM", 7, NOW + 11));
    assertFalse(ticket.permits("rm -rf /sdcard/DCIM", 7, NOW + 11));
    assertTrue(ticket.spent());
  }

  @Test
  public void ticketDoesNotTransferToAnotherCommand() {
    var ticket = DeviceCommandApprovals.issue("ls /", 0, false, NOW);
    assertFalse(ticket.use("ls /sdcard", 0, NOW));
    assertFalse(ticket.use(" ls /", 0, NOW));
    assertFalse(ticket.spent());
    assertTrue(ticket.use("ls /", 0, NOW));
  }

  @Test
  public void ticketExpires() {
    var ticket = DeviceCommandApprovals.issue("ls /", 0, false, NOW);
    long last = NOW + DeviceCommandApprovals.TTL_MILLIS - 1;
    assertTrue(ticket.permits("ls /", 0, last));
    assertFalse(ticket.permits("ls /", 0, NOW + DeviceCommandApprovals.TTL_MILLIS));
    assertFalse(ticket.use("ls /", 0, NOW + DeviceCommandApprovals.TTL_MILLIS));
  }

  @Test
  public void generationBindingRejectsAnotherBridgeRun() {
    var bound = DeviceCommandApprovals.issue("ls /", 42, false, NOW);
    assertFalse(bound.use("ls /", 43, NOW));
    assertTrue(bound.use("ls /", 42, NOW));

    // 0 表示不绑定代次；调用方不知道代次时仍可用，但票据本身仍有期限。
    var unbound = DeviceCommandApprovals.issue("ls /", 0, false, NOW);
    assertTrue(unbound.use("ls /", 99, NOW));
  }

  @Test
  public void ticketNeverMatchesADifferentOrNullCommand() {
    var ticket = DeviceCommandApprovals.issue("ls /", 0, false, NOW);
    assertFalse(ticket.permits(null, 0, NOW));
    assertFalse(ticket.use("", 0, NOW));
    assertTrue(ticket.use("ls /", 0, NOW));
  }
}
