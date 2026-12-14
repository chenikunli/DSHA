package com.deepseekharness.app.runtime;

import android.content.Context;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 容器运行时抽象：把「怎么进 rootfs 执行命令」独立出来，让 proot 与 proroot 并存、可切换。
 *
 * <p>两条实现：
 * <ul>
 *   <li>{@link Proot} —— Termux 的 proot（APK 内置 libproot.so），默认稳定路径；</li>
 *   <li>{@link Proroot} —— coderredlab/proroot，LD_PRELOAD + 二进制补丁，零 ptrace 开销。</li>
 * </ul>
 *
 * <p>proroot 的 argv 里<b>没有</b> {@code --kill-on-exit}：{@code Process.destroy()} 只杀启动器，
 * 容器里的 node 会变孤儿继续跑 —— 所以「停止」必须按 pid 精确杀（见 {@code WebProcSel}），
 * 不能指望杀启动器传播信号。
 */
public interface ContainerRuntime {

  String id();

  String displayName();

  boolean available();

  String unavailableReason();

  /** 组装进入 rootfs 的命令前缀（不含最终要跑的 /bin/bash …）。 */
  List<String> baseArgv(File rootfsDir, boolean hardlinkSupported);

  /** Null dataDomain is an explicit independent rescue domain, never inferred from rootfs parents. */
  List<String> baseArgv(File rootfsDir, boolean hardlinkSupported, File dataDomain);

  /**
   * 组装<b>完整</b>启动 argv：引擎前缀 + 额外绑定 + guest 命令。
   *
   * <p>proot / proroot 的前缀可以直接接命令，默认实现就够；chroot 必须把命令嵌进
   * {@code su -c} 的脚本里，因此覆盖本方法。所有启动入口（Web、终端、受控命令、应急）都
   * 只经过这里，避免出现「某个入口只认得 proot 参数」的分裂。
   *
   * @param extraBinds 调用方追加的绑定（签名预加载目录、试运行数据目录等）
   * @param guestArgv 进入 rootfs 之后要执行的 argv
   * @param environment 本次进程的完整环境快照；只有需要把环境写进脚本的引擎才会使用
   */
  default List<String> launchArgv(
      File rootfsDir,
      boolean hardlinkSupported,
      File dataDomain,
      List<Bind> extraBinds,
      List<String> guestArgv,
      java.util.Map<String, String> environment) {
    List<String> argv = new ArrayList<>(baseArgv(rootfsDir, hardlinkSupported, dataDomain));
    if (extraBinds != null)
      for (Bind bind : extraBinds) {
        argv.add("-b");
        argv.add(bind.host().equals(bind.guest()) ? bind.host() : bind.host() + ":" + bind.guest());
      }
    argv.addAll(guestArgv);
    return argv;
  }

  /** 设置进程环境（LD_LIBRARY_PATH、TMPDIR 之类）。 */
  void applyEnv(ProcessBuilder pb, File baseDir, File libDir, File tmpDir)
      throws java.io.IOException;

  /** 首次使用前的准备。抛异常表示失败，调用方应回退。 */
  void prepare() throws Exception;

  // ==================================================================

  /** Termux proot，APK 内置。 */
  class Proot implements ContainerRuntime {
    private final File nativeLibProot;
    private final Context context;
    private final RuntimeHostPorts.Settings explicitSettings;

    public Proot(Context ctx, File nativeLibProot) {
      this(ctx, nativeLibProot, null);
    }

    public Proot(Context ctx, File nativeLibProot, RuntimeHostPorts.Settings settings) {
      this.nativeLibProot = nativeLibProot;
      this.context = ctx;
      this.explicitSettings = settings;
    }

    @Override
    public String id() {
      return "proot";
    }

    @Override
    public String displayName() {
      return com.deepseekharness.app.util.UiText.text("proot（内置，稳定）");
    }

    @Override
    public boolean available() {
      return nativeLibProot != null && nativeLibProot.isFile() && nativeLibProot.length() > 0;
    }

    @Override
    public String unavailableReason() {
      return available()
          ? ""
          : com.deepseekharness.app.util.UiText.text("APK 内的 libproot.so 缺失（安装包可能损坏，建议重装）");
    }

    @Override
    public List<String> baseArgv(File rootfsDir, boolean hardlinkSupported) {
      if (context == null) throw new IllegalStateException("DATA_DOMAIN_CONTEXT_MISSING");
      return baseArgv(rootfsDir, hardlinkSupported, context.getFilesDir());
    }

    @Override
    public List<String> baseArgv(File rootfsDir, boolean hardlinkSupported, File dataDomain) {
      List<String> argv = new ArrayList<>();
      argv.add(nativeLibProot.getAbsolutePath());
      // 只有文件系统不支持硬链接时才需要 link2symlink 模拟（会破坏 dsh write 工具）。
      // Android app 私有目录（/data/…，ext4/f2fs）本来就支持硬链接，扩展纯属多余。
      if (!hardlinkSupported) {
        argv.add("--link2symlink");
        // L2S 链保存宿主绝对路径，容器必须能按同一路径访问，否则 dpkg 的 chown/stat 报 ENOENT。
        File l2s = new File(rootfsDir, ".l2s");
        l2s.mkdirs();
        argv.add("-b");
        argv.add(l2s.getAbsolutePath() + ":" + l2s.getAbsolutePath());
      }
      argv.add("-L");
      argv.add("--kill-on-exit");
      argv.add("-0");
      argv.add("--rootfs=" + rootfsDir.getAbsolutePath());
      argv.add("--cwd=/root");
      // 运行根自镜像：guest 内按 /proc/self/maps 回读自身文件依赖它，见 rootfsSelfMirror()。
      argv.add("-b");
      argv.add(rootfsSelfMirror(rootfsDir));
      for (Bind b : binds(com.deepseekharness.app.StorageAccess.granted(context))) {
        if (!new File(b.host()).exists()) {
          if (context != null)
            RuntimeHostPorts.fromOwner(context.getApplicationContext())
                .record("BIND_SKIPPED", b.host() + ": missing or inaccessible");
          continue;
        }
        argv.add("-b");
        argv.add(b.host().equals(b.guest()) ? b.host() : b.host() + ":" + b.guest());
      }
      if (dataDomain != null) UserDataBindings.append(argv, rootfsDir, dataDomain);
      return argv;
    }

    /**
     * 运行根自我镜像绑定：guest 内按 {@code /proc/self/maps} 记录的宿主绝对路径回读自身文件。
     *
     * <p>proot 用宿主路径 exec/mmap，maps 里是内核解析后的 canonical 路径；而运行根通常以
     * {@code /data/user/0} 别名传入，maps 却是 {@code /data/data}。不绑定的话，guest 的 open
     * 会被翻译成 {@code <rootfs>/data/data/...}（通常不存在或只有骨架目录）并报 ENOENT。
     * 历史 maintenance proot 也在 {@code RecoveryToolchain} 里绑定同类自镜像。
     */
    private static String rootfsSelfMirror(File rootfsDir) {
      File canonical = rootfsDir;
      try {
        canonical = rootfsDir.getCanonicalFile();
      } catch (java.io.IOException ignored) {
        // 路径暂不可解析时退回传入路径，不阻断启动。
      }
      return canonical.getAbsolutePath() + ":" + canonical.getAbsolutePath();
    }

    @Override
    public void applyEnv(ProcessBuilder pb, File baseDir, File libDir, File tmpDir)
        throws java.io.IOException {
      prepare();
      File directory = nativeLibProot.getParentFile();
      String loader = "libprootloader.so";
      if (!new File(libDir, "libtalloc.so.2").isFile()
          || !new File(libDir, "libandroid-shmem.so").isFile())
        throw new java.io.IOException("PROOT_DEPENDENCIES_MISSING");
      if (seccompDisabled()) pb.environment().put("PROOT_NO_SECCOMP", "1");
      else pb.environment().remove("PROOT_NO_SECCOMP");
      pb.environment().put("PROOT_TMP_DIR", tmpDir.getAbsolutePath());
      pb.environment().put("PROOT_LOADER", new File(directory, loader).getAbsolutePath());
      File loader32 = new File(directory, "libprootloader32.so");
      if (loader32.isFile()) pb.environment().put("PROOT_LOADER_32", loader32.getAbsolutePath());
      else pb.environment().remove("PROOT_LOADER_32");
      pb.environment()
          .put("LD_LIBRARY_PATH", libDir.getAbsolutePath() + ":" + directory.getAbsolutePath());
    }

    /** 与 applyEnv 同一来源：本次启动是否带 PROOT_NO_SECCOMP（无 seccomp 过滤的兼容档）。 */
    public boolean seccompDisabled() {
      RuntimeHostPorts.Settings settings =
          explicitSettings == null
              ? RuntimeHostPorts.fromOwner(context.getApplicationContext()).settings()
              : explicitSettings;
      return settings.disableProotSeccomp;
    }

    @Override
    public void prepare() throws java.io.IOException {
      if (!available()) throw new java.io.IOException("PROOT_EXECUTABLE_MISSING");
      String loader = "libprootloader.so";
      if (!new File(nativeLibProot.getParentFile(), loader).isFile())
        throw new java.io.IOException("PROOT_LOADER_MISSING");
    }
  }

  /** coderredlab/proroot，LD_PRELOAD 路径翻译，零 ptrace。 */
  class Proroot implements ContainerRuntime {
    private static final String COMPAT_PROXY = "libdsha-proroot-compat.so";
    private static final String COMPAT_ENTRY = "libdsha-proroot-linker.so";

    /** 五个 .so 都得在同一目录，启动器靠 /proc/self/exe 的 dirname 找同伴。 */
    public static final String[] LIBS = {
      "libproroot.so",
      "libproroot-runtime.so",
      "libproroot-linker.so",
      "libproroot-stub-loader.so",
      "libproroot-bridge.so",
    };

    private final Context ctx;
    private final File dir;
    private final boolean staticLoader;

    public Proroot(Context ctx, File dir) {
      this(
          ctx,
          dir,
          RuntimeHostPorts.fromOwner(ctx.getApplicationContext()).settings().staticLoader);
    }

    public Proroot(Context ctx, File dir, boolean staticLoader) {
      this.ctx = ctx;
      this.dir = dir;
      this.staticLoader = staticLoader;
    }

    /**
     * 存放目录：APK 的 jniLibs 提取目录（nativeLibraryDir）。
     * <b>不能放 filesDir</b>：Android 10+ 的 W^X 策略不允许从应用可写目录执行代码。
     */
    public static File defaultDir(Context ctx) {
      return new File(ctx.getApplicationInfo().nativeLibraryDir);
    }

    @Override
    public String id() {
      return "proroot";
    }

    @Override
    public String displayName() {
      return com.deepseekharness.app.util.UiText.text("proroot（实验，零 ptrace 开销）");
    }

    @Override
    public boolean available() {
      for (String n : LIBS) {
        File f = new File(dir, n);
        if (!f.isFile() || f.length() == 0) return false;
      }
      File proxy = new File(dir, COMPAT_PROXY);
      File entry = new File(dir, COMPAT_ENTRY);
      return proxy.isFile() && proxy.length() > 0 && entry.isFile() && entry.length() > 0;
    }

    @Override
    public String unavailableReason() {
      List<String> missing = new ArrayList<>();
      for (String n : LIBS) {
        File f = new File(dir, n);
        if (!f.isFile() || f.length() == 0) missing.add(n);
      }
      File proxy = new File(dir, COMPAT_PROXY);
      if (!proxy.isFile() || proxy.length() == 0) missing.add(COMPAT_PROXY);
      File entry = new File(dir, COMPAT_ENTRY);
      if (!entry.isFile() || entry.length() == 0) missing.add(COMPAT_ENTRY);
      if (missing.isEmpty()) return "";
      return com.deepseekharness.app.util.UiText.format(
          "缺 %s 个运行时文件（%s 等）", missing.size(), missing.get(0));
    }

    @Override
    public List<String> baseArgv(File rootfsDir, boolean hardlinkSupported) {
      return baseArgv(rootfsDir, hardlinkSupported, ctx.getFilesDir());
    }

    @Override
    public List<String> baseArgv(File rootfsDir, boolean hardlinkSupported, File dataDomain) {
      List<String> argv = new ArrayList<>();
      argv.add(new File(dir, "libproroot.so").getAbsolutePath());
      argv.add(staticLoader ? "--static-loader" : "--no-static-loader");
      argv.add("-r");
      argv.add(rootfsDir.getAbsolutePath());
      argv.add("-0");
      argv.add("-w");
      argv.add("/root");
      // 运行根自镜像不在这里重复绑定：当前 v1.2.8 已把 -r 解析后的 canonical rootfs 绑进 guest
      // （见 util/GhHostRoot 与 build343 真机实测）；重复 -b 的 vendor 行为未验证，升级 proroot 时复核。
      for (Bind b : binds(com.deepseekharness.app.StorageAccess.granted(ctx))) {
        if (!new File(b.host()).exists()) {
          RuntimeHostPorts.fromOwner(ctx.getApplicationContext())
              .record("BIND_SKIPPED", b.host() + ": missing or inaccessible");
          continue;
        }
        argv.add("-b");
        argv.add(b.host() + ":" + b.guest());
      }
      File shm = shmDir();
      //noinspection ResultOfMethodCallIgnored
      shm.mkdirs();
      argv.add("-b");
      argv.add(shm.getAbsolutePath() + ":/dev/shm");
      argv.add("--link2symlink");
      if (dataDomain != null) UserDataBindings.append(argv, rootfsDir, dataDomain);
      return argv;
    }

    File shmDir() {
      return new File(ctx.getCacheDir(), "shm");
    }

    @Override
    public void applyEnv(ProcessBuilder pb, File baseDir, File libDir, File tmpDir)
        throws java.io.IOException {
      File proxy = new File(dir, COMPAT_PROXY);
      if (!proxy.isFile() || proxy.length() == 0)
        throw new java.io.IOException("PROROOT_COMPAT_PROXY_MISSING");
      File entry = new File(dir, COMPAT_ENTRY);
      if (!entry.isFile() || entry.length() == 0)
        throw new java.io.IOException("PROROOT_COMPAT_ENTRY_MISSING");
      pb.environment().put("PROROOT_TMP_DIR", tmpDir.getAbsolutePath());
      // Keep the original runtime a direct preload so its path hooks stay in lookup scope.
      pb.environment()
          .put("PROROOT_LIB_PATH", new File(dir, "libproroot-runtime.so").getAbsolutePath());
      pb.environment().put("PROROOT_LINKER_PATH", entry.getAbsolutePath());
      if (staticLoader)
        pb.environment()
            .put(
                "PROROOT_STUB_LOADER",
                new File(dir, "libproroot-stub-loader.so").getAbsolutePath());
      else pb.environment().remove("PROROOT_STUB_LOADER");
    }

    @Override
    public void prepare() throws Exception {
      for (String n : LIBS) {
        if (!new File(dir, n).isFile()) {
          throw new IllegalStateException(
              com.deepseekharness.app.util.UiText.format("proroot 运行时缺 %s", n));
        }
      }
      File proxy = new File(dir, COMPAT_PROXY);
      if (!proxy.isFile() || proxy.length() == 0)
        throw new java.io.IOException("PROROOT_COMPAT_PROXY_MISSING");
      File entry = new File(dir, COMPAT_ENTRY);
      if (!entry.isFile() || entry.length() == 0)
        throw new java.io.IOException("PROROOT_COMPAT_ENTRY_MISSING");
      //noinspection ResultOfMethodCallIgnored
      shmDir().mkdirs();
    }
  }

  /**
   * 两个运行时共用的 bind 列表，写在一处（避免「改了 proot 忘了改 proroot」）。
   * Bundled Termux Python 要用 Android 的 linker 和 APEX 库，所以映射 /system、/apex。
   *
   * <p>注意：<b>不</b>映射 /linkerconfig —— app 进程对它无权限（selinux），
   * proot 每次启动都会打 {@code can't sanitize binding "/linkerconfig": Permission denied}，
   * 污染终端/日志；而且 bind 失败 = 从没绑上，映射它是纯负收益。
   */
  record Bind(String host, String guest) {}

  /**
   * chroot 运行方式：经 {@code su -c} 在 root 域里建私有挂载命名空间、挂载、chroot 再 exec。
   *
   * <p>和前两个引擎的本质区别：proot / proroot 在应用 UID 内做路径翻译，是「影子根」；
   * chroot 是真的换根 + 真的挂载，宿主的 {@code /data/app}、{@code /system} 不再以宿主路径
   * 出现在 guest 的路径空间里。代价是必须有真实 root（{@code CAP_SYS_CHROOT} 与
   * {@code CAP_SYS_ADMIN}），所以可用性同时取决于：root 通道已开启、命令拦截档位为
   * 「完全放宽」、以及宿主 {@code chroot/unshare} 助手存在。
   *
   * <p>停进程语义与 proroot 相同：脚本里没有「随启动器退出而清场」的机制，{@code Process.destroy()}
   * 只结束 su 这一层，guest 里的 node 会成为孤儿 —— 因此停止仍按 pid 文件 + 出生身份核验，
   * 由 {@code WebProcessManager} 负责，不能指望杀启动器传播信号。
   */
  class Chroot implements ContainerRuntime {
    private final Context ctx;
    private final String chrootBinary, unshareBinary, mkdirBinary;

    public Chroot(Context ctx) {
      this(
          ctx,
          com.deepseekharness.app.util.ChrootLaunchPlan.DEFAULT_CHROOT_BINARY,
          com.deepseekharness.app.util.ChrootLaunchPlan.DEFAULT_UNSHARE_BINARY,
          "/system/bin/mkdir");
    }

    public Chroot(Context ctx, String chrootBinary, String unshareBinary, String mkdirBinary) {
      this.ctx = ctx;
      this.chrootBinary = chrootBinary;
      this.unshareBinary = unshareBinary;
      this.mkdirBinary = mkdirBinary;
      if (ctx == null) throw new IllegalArgumentException("CHROOT_CONTEXT_MISSING");
    }

    @Override
    public String id() {
      return "chroot";
    }

    @Override
    public String displayName() {
      return com.deepseekharness.app.util.UiText.text("chroot（需 root，真实文件系统隔离）");
    }

    /** root 通道与档位都写入同一份 SharedPreferences；这里只读，不发 su、不改状态。 */
    @Override
    public boolean available() {
      return unavailableReason().isEmpty();
    }

    @Override
    public String unavailableReason() {
      if (!com.deepseekharness.app.RootShell.enabled(ctx))
        return com.deepseekharness.app.util.UiText.text("未开启 root 通道：chroot 需要真实 root");
      if (com.deepseekharness.app.RootShell.executablePath() == null)
        return com.deepseekharness.app.util.UiText.text("未找到可用的 su：chroot 需要真实 root");
      if (new com.deepseekharness.app.core.ConfigStore(ctx).rootPolicyMode()
          != com.deepseekharness.app.util.DeviceShellPolicy.Mode.FULL)
        return com.deepseekharness.app.util.UiText.text("命令拦截档位不是「完全放宽」：chroot 以真实 root 运行");
      List<String> missing = new ArrayList<>();
      if (!new File(chrootBinary).exists()) missing.add(chrootBinary);
      if (!new File(unshareBinary).exists()) missing.add(unshareBinary);
      if (!missing.isEmpty())
        return com.deepseekharness.app.util.UiText.format(
            "缺少宿主助手（%s）：当前系统无法建立私有挂载命名空间", missing.get(0));
      return "";
    }

    /**
     * chroot 的启动形态是 {@code [su, -c, 脚本]}，没有「前缀 + 命令」这种拼法。
     * 调用方一律走 {@link #launchArgv}；真被当成 proot 用时应立刻暴露而不是拼出一条废命令。
     */
    @Override
    public List<String> baseArgv(File rootfsDir, boolean hardlinkSupported) {
      throw new IllegalStateException("CHROOT_REQUIRES_LAUNCH_ARGV");
    }

    @Override
    public List<String> baseArgv(File rootfsDir, boolean hardlinkSupported, File dataDomain) {
      throw new IllegalStateException("CHROOT_REQUIRES_LAUNCH_ARGV");
    }

    @Override
    public List<String> launchArgv(
        File rootfsDir,
        boolean hardlinkSupported,
        File dataDomain,
        List<Bind> extraBinds,
        List<String> guestArgv,
        java.util.Map<String, String> environment) {
      String su = com.deepseekharness.app.RootShell.executablePath();
      if (su == null) throw new IllegalStateException("CHROOT_ROOT_UNAVAILABLE");
      // 运行根里的 Web 停止记录（pid / identity / 停止哨兵）由 proot 与 proroot 的停止屏障按宿主
      // uid 校验。chroot 以真实 root 执行，guest 会把它们写成 uid 0；若不处理，切回 proot 后每次
      // 启动都会以 WEB_STOP_RECORD_FOREIGN_UID 失败。这里由脚本在 exec 前把这些文件的属主交还
      // 本应用 uid，并预先以本应用身份建好缺失的文件（guest 用 truncate 写入，属主不变）。
      String recordScript = chownRecordsScript(rootfsDir);
      List<Bind> mounts =
          new ArrayList<>(mounts(com.deepseekharness.app.StorageAccess.granted(ctx)));
      if (dataDomain != null) mounts.addAll(UserDataBindings.pairs(rootfsDir, dataDomain));
      if (extraBinds != null) mounts.addAll(extraBinds);
      List<String> flat = new ArrayList<>(mounts.size());
      for (Bind bind : mounts)
        flat.add(bind.host().equals(bind.guest()) ? bind.host() : bind.host() + ":" + bind.guest());
      String script =
          com.deepseekharness.app.util.ChrootLaunchPlan.script(
              chrootBinary,
              unshareBinary,
              mkdirBinary,
              rootfsDir.getAbsolutePath(),
              flat,
              true,
              environment,
              guestArgv,
              recordScript);
      return List.of(su, "-c", script);
    }

    /**
     * 停止记录的属主修复片段：guest 以真实 root 写 pid/identity/哨兵，宿主侧停止屏障按本应用 uid
     * 校验，所以 chroot 必须在 exec 前把属主交还本应用（uid/gid 都可能变）。
     *
     * <p>先以本应用身份把缺失文件建出来（{@code touch}），guest 之后的 {@code echo $$ > file}
     * 只会 truncate，属主保持本应用；已存在的 root 属主文件则直接 {@code chown} 修正，
     * 这样「先跑过 chroot、再切回 proot」不会卡在 {@code WEB_STOP_RECORD_FOREIGN_UID}。
     */
    private String chownRecordsScript(File rootfsDir) {
      java.util.List<String> lines = new java.util.ArrayList<>();
      File home = new File(rootfsDir, "root");
      for (String name : new String[] {".dsha-web.pid", ".dsha-web.identity", ".dsha-stopped"}) {
        File file = new File(home, name);
        try {
          if (!file.exists() && home.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            file.createNewFile();
          }
        } catch (java.io.IOException ignored) {
          // 建不出来就交给脚本里的 chown；两条路都不成立时停止屏障仍会 fail-closed。
        }
        if (file.exists())
          lines.add(
              "[ -e "
                  + com.deepseekharness.app.util.ShellQuote.arg(file.getAbsolutePath())
                  + " ] && chown "
                  + android.os.Process.myUid()
                  + ":"
                  + android.os.Process.myUid()
                  + " "
                  + com.deepseekharness.app.util.ShellQuote.arg(file.getAbsolutePath())
                  + " 2>/dev/null");
      }
      return String.join("\n", lines);
    }

    /**
     * chroot 的挂载清单与 {@link #binds(boolean)} 不同：真实根下 /dev/fd 之类的自引用软链、
     * 「运行根自镜像」都不再需要（路径本来就对），而 /dev 必须递归绑定，否则 guest 拿不到
     * /dev/pts，PTY 终端会直接失效。
     */
    static List<Bind> mounts(boolean includePublicStorage) {
      List<Bind> list = new ArrayList<>();
      list.add(new Bind("/dev", "/dev"));
      list.add(new Bind("/sys", "/sys"));
      list.add(new Bind("/system", "/system"));
      list.add(new Bind("/apex", "/apex"));
      if (includePublicStorage) {
        list.add(new Bind("/storage/emulated/0", "/sdcard"));
        list.add(new Bind("/storage/emulated/0", "/storage/emulated/0"));
      }
      return List.copyOf(list);
    }

    /** 别的引擎的加载器变量进了真实根只会让 glibc 加载错库；PROOT_NO_SECCOMP 之类一律清掉。 */
    @Override
    public void applyEnv(ProcessBuilder pb, File baseDir, File libDir, File tmpDir) {
      for (String key : new ArrayList<>(pb.environment().keySet()))
        if (key.startsWith("LD_") || key.startsWith("PROOT_") || key.startsWith("PROROOT_"))
          pb.environment().remove(key);
      pb.environment().put("TMPDIR", "/tmp");
    }

    @Override
    public void prepare() throws Exception {
      String reason = unavailableReason();
      if (!reason.isEmpty()) throw new java.io.IOException("CHROOT_UNAVAILABLE: " + reason);
      // canExecute() 在 Android 上受 W^X 影响，只认文件是否存在；真正能不能执行由脚本首行复核。
      if (!new File(chrootBinary).exists())
        throw new java.io.IOException("CHROOT_EXECUTABLE_MISSING");
      if (!new File(unshareBinary).exists())
        throw new java.io.IOException("CHROOT_UNSHARE_MISSING");
      if (!new File(mkdirBinary).exists()) throw new java.io.IOException("CHROOT_MKDIR_MISSING");
    }
  }

  /**
   * 容器挂载清单。公共存储（{@code /storage/emulated/0}）只在用户已授权文件访问时挂载；
   * 未授权时容器只能读写自己的运行根与私有目录，不能读手机文件。
   */
  static java.util.List<Bind> binds(boolean includePublicStorage) {
    java.util.List<Bind> list = new java.util.ArrayList<>();
    list.add(new Bind("/dev", "/dev"));
    list.add(new Bind("/dev/urandom", "/dev/random"));
    list.add(new Bind("/proc", "/proc"));
    list.add(new Bind("/sys", "/sys"));
    list.add(new Bind("/system", "/system"));
    list.add(new Bind("/apex", "/apex"));
    list.add(new Bind("/proc/self/fd", "/dev/fd"));
    if (includePublicStorage) {
      list.add(new Bind("/storage/emulated/0", "/sdcard"));
      list.add(new Bind("/storage/emulated/0", "/storage/emulated/0"));
    }
    return java.util.List.copyOf(list);
  }
}
