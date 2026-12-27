# YinwuTps · 中文服务器性能报告

[下载 1.0.1 版](https://github.com/YinwuPotato/YinwuTps/releases/latest) · Canvas 26.4.1 · 沿用权限 `bukkit.command.tps`

输入 `/tps` 查看服务器运行时间、在线人数、内存、区块数、实体数、线程利用率和各维度的负载。区域列表按利用率由高到低排列，方便定位负载集中在哪个区域。

## 1.0.1 更新

- 同一次全局调度前收到的 `/tps` 请求共用一轮区域采样，同一种输出只生成一次。下一批请求会重新采样。
- 当一批请求全部为 `/tps server` 时，跳过玩家分布和实体排行等详细统计。
- 插件停用时仅在仍持有 `/tps` 的情况下恢复原命令，保留其他插件后来注册的命令。

## 安装

停服后移出旧版，将 `yinwu-tps-1.0.1.jar` 放入 Canvas 后端的 `plugins/` 目录并重启。看到日志中出现“已接管 /tps”后即可使用。插件依赖 Canvas 的 `RegionTickData` 与服务端内部接口。

## 命令

| 命令 | 输出 |
|---|---|
| `/tps` | 全服性能汇总及高负载区域 |
| `/tps server` | 全服汇总和按世界统计的数据 |
| `/tps region` | 区域中心坐标、利用率、MSPT、TPS、区块、玩家及实体数 |

鼠标悬停在区域行上，可查看数量排名前十的实体类型。区域行区分普通玩家和假人。

## 配置与排查

首次启动生成 `plugins/YinwuTps/config.yml`。修改后重启服务器。

```yaml
top-regions: 7
```

`top-regions` 最小为 1。插件通过 `SimpleCommandMap` 替换 `tps` 命令项，沿用既有权限。若命令仍输出原版报告，请检查启动日志中的接管警告，以及是否有其他插件同时接管该命令。

## 从源码构建

使用 JDK 25，在项目根目录打开 Windows 命令提示符。示例中 `%USERPROFILE%\Minecraft\Van` 是已启动过的 Canvas 服务端目录，需包含 `libraries` 和 `versions`。请将路径替换为自己的目录。

```bat
set "YINWU_SERVER_ROOT=%USERPROFILE%\Minecraft"
build-javac.bat
```

构建脚本读取 Canvas API、服务端 JAR 和依赖库，使用 `javac --release 21` 编译，生成 `yinwu-tps-1.0.1.jar`。请使用与目标服务端匹配的依赖版本。
