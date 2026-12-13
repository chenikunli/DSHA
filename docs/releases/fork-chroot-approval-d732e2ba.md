# fork 测试包 · chroot 运行方式 + 设备命令改为当场申请（`d732e2ba`）

- Release：<https://github.com/chenikunli/DSHA-Chroot/releases/tag/fork-test-d732e2ba>（prerelease）
- 产物：`dsha-test-d732e2ba.apk`，316,741,279 B，SHA-256 `edea7e2192d99193121c0fe6f0fd2bcb1dd7398e3add59ceb853fe2a15c9594b`
- 包名 `dsh.android.client.SunsetRNE`（`.SunsetRNE` 测试变体，与正式 `dsh.android.client` 共存，不能覆盖正式包）
- 签名证书 SHA-256 `b2edcb27152d2c17992755b12661e141855d4f8fc1cd79eddea9c30f6b0cd28f`
  （`CN=DSHA Test Package (NOT FOR RELEASE), O=SunsetRNE, C=CN`，别名 `sunset-test`）
- 构建：`Test package (on demand)` 工作流 run `49096251160`，分支 `feat/approval-instead-of-block`

## 内容

1. **chroot 运行方式**（`ContainerRuntime.Chroot` + `util/ChrootLaunchPlan`）：`su -c` → `unshare -m` → 私有挂载命名空间内 `--make-rprivate`、挂 procfs、递归绑定 `/dev` `/sys` `/system` `/apex`（授权后加共享存储）→ `exec chroot <rootfs>`。缺 `unshare`/`chroot`、缺 `su`、拦截档位不是「完全放宽」时回退 proot 并记录 `RUNTIME_SELECTION_FALLBACK`。
2. **设备命令改为当场申请**（`DeviceShellPolicy.Kind.REVIEW` + `util/DeviceCommandApprovals`）：白名单外命令、未识别参数、脚本语法、受保护目录写入、格式化/刷机/写块设备等改为弹确认；批准后凭一次性票据（命令 SHA-256、单次、120 秒、可绑代次）按原文本执行一次。结构性不可执行（空命令、NUL、冒充受管 `app_process`、短信 URI 混进脚本）仍然硬拒。

## 门禁与偏差（如实记录）

| 门禁 | 结果 |
|---|---|
| `contracts` | success |
| `inputs`（固定输入还原） | success |
| `lint` | success（本提交） |
| 打包/签名/核验 | success（证书钉值、包名、`aapt2` badging、runtime/recovery/third-party/managed-assets 四项校验均过） |
| `patch-chains` 主机回归 | **failure**：`test-prompt-language.mjs`、`test-android-image-wire.mjs` 失败，与本分支 diff 无关，未修 |
| fork 偏差 | `runtime-descriptor.json` 由构建时重新生成，`_node-contracts.yml` 跳过 `verify-runtime-descriptor-source.py`；打包不把 `patch-chains` / `lint` 作为前置 |

## 未验证

chroot 的挂载、鉴权、停止语义，批准三通道（通知 / 悬浮条 / 弹窗）的实际交互，Shizuku 新增 `execApproved` 的 Binder 兼容（需重装 APK 才有新 AIDL），ADB `+su` 分支，以及覆盖升级路径，均无真机证据。本记录只是构建与签名回执。
