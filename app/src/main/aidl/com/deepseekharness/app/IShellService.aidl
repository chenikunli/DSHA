package com.deepseekharness.app;

interface IShellService {
    String exec(String cmd) = 0;
    // Native-only typed launcher; generic shell text may not invoke app_process.
    String execVirtualScreen(String command) = 1;
    // 用户当场批准过的未知/特殊命令：只有本应用签名进程可以调用，按原文本经 sh -c 执行一次。
    String execApproved(String command) = 2;
    // Shizuku 约定的销毁事务；升级或解绑时退出旧的特权服务进程。
    // AIDL adds FIRST_CALL_TRANSACTION (1) to the declared ID; preserve binder txn 16777114.
    void destroy() = 16777113;
}
