# 音源迁移回归测试

在同一台构建机上将旧版和待验证版的 11 个插件分别放入 `older/` 和 `bundles/`。每个目录每个音源只保留一个 `melox-<slug>-<数字版本>.melox-plugin`。从 Android 项目的 android 目录运行以下命令。

```sh
MELOX_MIGRATION_FIXTURES=/absolute/path/to/fixtures ./gradlew :app:testDebugUnitTest \
  --tests '*PluginManagerTest.migrationArchivesPreserveLegacyRowsAndStayIndependentOfNativeFactories'
```

没有配置环境变量时该用例会跳过。配置后，缺包、版本重复或包声明的音源身份不符都会失败。检查报告时确认此用例没有跳过。

用例使用真实归档和内存仓库。在没有内置音源工厂的环境中安装旧包、启用、更新、重建管理器、恢复、停用、卸载并重装。每次校验都使用相同编号的旧版与插件歌曲，检查收藏反序列化、播放队列身份及下载索引键。此测试不执行插件脚本，也不修改用户数据库。

设备测试使用 `com.lladlam.melox.core.plugin.PluginRcDeviceRunner`，指定 `-e migration true`。先在调试应用的缓存目录放入 `migration/old/<slug>.melox-plugin` 和 `migration/new/<slug>.melox-plugin`。此路径会启动插件运行时，核对插件声明的方法。账号授权、在线播放与真实旧版应用覆盖升级仍需分别验证。

测试通过不会自动授权插件访问旧账号、改写收藏或删除歌单。
