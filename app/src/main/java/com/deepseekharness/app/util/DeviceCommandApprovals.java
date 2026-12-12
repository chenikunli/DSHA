package com.deepseekharness.app.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * 「未知/特殊命令」的一次性批准票据。
 *
 * <p>DSHA 过去对白名单外的命令直接拒绝（{@code [POLICY_BLOCKED]} + 126，没有「仍然允许」）。现在改为
 * 先问用户：用户当场批准后签发一张票据，执行层凭票放行**同一条命令一次**。
 *
 * <p>为什么不是布尔开关：
 * <ul>
 *   <li>票据绑定命令正文的 SHA-256，批准 A 不能拿去跑 B；</li>
 *   <li>票据单次使用，{@link Ticket#use} 之后自动作废，不会留着给下一条命令；</li>
 *   <li>票据有绝对期限（默认 120 秒），确认框放久了自动失效；</li>
 *   <li>可绑定桥运行代次，Web 重启或换代后旧票据一律不认。</li>
 * </ul>
 *
 * <p>票据是<b>对象</b>而不是进程内注册表：批准发生在原生侧，票据直接交给执行层，中间没有「按命令文本
 * 查表放行」的环节，也就不存在同一文本被两次命中的窗口。跨进程通道（Shizuku）只把摘要当审计字段带走，
 * 授权来自「调用者是本应用签名进程」这条 Binder 判据。
 */
public final class DeviceCommandApprovals {

  /** 批准的有效期：确认框关掉后不该在几分钟后突然生效。 */
  public static final long TTL_MILLIS = 120_000;

  /** 一张批准票据；{@link #use} 前可反复核对，用掉即作废。 */
  public static final class Ticket {
    public final String digest;
    public final boolean destructive;
    public final long generation;
    public final long expiresAt;
    private boolean used;

    Ticket(String digest, boolean destructive, long generation, long expiresAt) {
      this.digest = digest;
      this.destructive = destructive;
      this.generation = generation;
      this.expiresAt = expiresAt;
    }

    public boolean expired(long now) {
      return now >= expiresAt;
    }

    /** 只核对不消费：确认框、诊断或日志可以安全地问「这张票现在有效吗」。 */
    public synchronized boolean permits(String command, long generation, long now) {
      if (used || expired(now)) return false;
      if (this.generation != 0 && generation != 0 && this.generation != generation) return false;
      return digest.equals(digest(command));
    }

    /**
     * 消费：第一次且只在命令、代次、期限都对得上时返回 true，之后永久作废。
     *
     * <p>执行层只能通过这里拿到放行；返回 false 就必须回到「需要用户批准」，不能自行放宽。
     */
    public synchronized boolean use(String command, long generation, long now) {
      if (!permits(command, generation, now)) return false;
      used = true;
      return true;
    }

    public synchronized boolean spent() {
      return used;
    }
  }

  private DeviceCommandApprovals() {}

  /** 命令正文的稳定摘要；空白差异也算不同命令，避免「看起来一样」的绕过。 */
  public static String digest(String command) {
    try {
      MessageDigest sha = MessageDigest.getInstance("SHA-256");
      byte[] raw = sha.digest((command == null ? "" : command).getBytes(StandardCharsets.UTF_8));
      StringBuilder hex = new StringBuilder(raw.length * 2);
      for (byte value : raw) hex.append(String.format(Locale.ROOT, "%02x", value));
      return hex.toString();
    } catch (java.security.NoSuchAlgorithmException missing) {
      throw new IllegalStateException("APPROVAL_DIGEST_UNAVAILABLE", missing);
    }
  }

  /**
   * 用户批准后签发票据。
   *
   * @param generation 桥运行代次；{@code <= 0} 表示不绑定代次
   * @param destructive 是否命中不可逆类别（确认框必须已经显示过这个事实）
   */
  public static Ticket issue(String command, long generation, boolean destructive, long now) {
    return new Ticket(digest(command), destructive, Math.max(generation, 0), now + TTL_MILLIS);
  }
}
