package dev.bypass.hyper;

// 运行在 Shizuku 授权的进程里（uid 2000，或 root 启动时 uid 0）。
// 只暴露固定用途的方法，不提供任意命令执行。返回 String 的写操作：空串 = 成功，否则为失败原因。
interface IPowerService {
    void destroy() = 16777114; // Shizuku 约定的销毁事务码

    int uid() = 1;
    void attach(IBinder token) = 2;
    String getProp(String name) = 3;

    String getSetting(String ns, String key) = 10;   // 不存在时返回 null
    String putSetting(String ns, String key, String value) = 11; // value 为 null 时删除该键
    void snapshotSettings() = 12;
    String[] diffSettings() = 13;

    String halRead() = 20;
    String halWrite(String value) = 21;

    String smartNode() = 30;   // 路径；不存在返回 null
    String mcaNode() = 31;
    boolean canWrite(String node) = 32;
    String writeSmartNode(String value) = 33;
    String setMcaBypass(boolean on) = 34;

    int scene() = 40;                    // 系统当前的场景编号；读不到返回 -1
    String fakeLevel(int level) = 41;    // 让系统以为电量是 level；不续期会自动恢复
    String resetLevel() = 42;
}
