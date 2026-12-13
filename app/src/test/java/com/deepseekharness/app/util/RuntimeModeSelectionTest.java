package com.deepseekharness.app.util;

import static org.junit.Assert.*;

import org.junit.Test;

/** 运行方式三档（proot / proroot / chroot）的取值收敛与草稿计数。 */
public final class RuntimeModeSelectionTest {

  @Test
  public void storedValueConvergesToKnownRuntime() {
    assertEquals("proot", RuntimeModeLabel.known(null));
    assertEquals("proot", RuntimeModeLabel.known(""));
    assertEquals("proot", RuntimeModeLabel.known("bxroot"));
    assertEquals("proroot", RuntimeModeLabel.known("proroot"));
    assertEquals("chroot", RuntimeModeLabel.known("chroot"));
    assertEquals(java.util.List.of("proot", "proroot", "chroot"), RuntimeModeLabel.ORDER);
  }

  @Test
  public void draftCountsRuntimeSwitchOnce() {
    ConfigDraft saved =
        new ConfigDraft("proot", true, "3080", "auto", false, true, false, false, true, false);
    ConfigDraft chroot =
        new ConfigDraft("chroot", true, "3080", "auto", false, true, false, false, true, false);
    assertEquals(1, chroot.changesFrom(saved));
    assertEquals(
        0,
        new ConfigDraft("proot", true, "3080", "auto", false, true, false, false, true, false)
            .changesFrom(saved));
    assertNotEquals(saved, chroot);
    assertFalse(chroot.proroot);
    assertEquals("chroot", chroot.runtime);
  }

  @Test
  public void unknownDraftRuntimeFallsBackToProot() {
    ConfigDraft draft =
        new ConfigDraft("bxroot", true, "3080", "auto", false, true, false, false, true, false);
    assertEquals("proot", draft.runtime);
    assertFalse(draft.proroot);
  }

  @Test
  public void legacyBooleanDraftStillMapsToIds() {
    ConfigDraft proroot =
        new ConfigDraft(true, true, "3080", "auto", false, true, false, false, true, false);
    assertEquals("proroot", proroot.runtime);
    assertTrue(proroot.proroot);
  }
}
