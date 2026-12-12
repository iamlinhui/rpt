# RPT OpenWrt 插件 (openwrt-pkg)

为标准 OpenWrt（21.02 / 22.03 / 23.05 / 24.10 及 ImmortalWrt 等基于 LuCI JS 的系统）打包 `rpt-client-go` + `luci-app-rpt` IPK 安装包。

## 目录结构

```text
openwrt-pkg/
├── build.py              # 一键构建脚本（多架构交叉编译 + IPK 打包）
├── build_ipk.py          # IPK 打包底层与纯 Python po2lmo 编译工具
├── po/
│   └── zh_Hans/rpt.po    # LuCI 简体中文翻译（构建时编译为 rpt.zh-cn.lmo）
├── data/                 # 安装包文件树（纯源码，构建时复制到 staging/）
│   ├── rpt-client-go/    # 后端：procd init 脚本、UCI 默认配置、gen-config.sh
│   └── luci-app-rpt/     # 前端：LuCI menu.d / rpcd ACL / JS 视图
├── ctl/                  # IPK 控制文件（control / conffiles / postinst / prerm）
├── staging/              # 构建暂存目录（gitignore）
└── out/                  # 构建产物（gitignore）
```

## 支持架构

在路由器 SSH 中执行 `opkg print-architecture` 即可查看当前设备匹配的架构名。

| OpenWrt 架构 | Go 目标平台 | 典型设备 / 芯片 |
| :--- | :--- | :--- |
| `x86_64` | `linux/amd64` | 软路由、PC、虚拟机（PVE / ESXi） |
| `aarch64_generic` | `linux/arm64` | 通用 ARM64（树莓派 4/5、NanoPi、RK3568/3588） |
| `aarch64_cortex-a53` | `linux/arm64` | MT7981、MT7986、树莓派 3 |
| `aarch64_cortex-a72` | `linux/arm64` | 树莓派 4、Marvell CN9130 |
| `arm_cortex-a7_neon-vfpv4` | `linux/arm` (GOARM=7) | IPQ40xx、MT7623 |
| `arm_cortex-a9` | `linux/arm` (GOARM=7) | Marvell Armada、树莓派 2 |
| `mipsel_24kc` | `linux/mipsle` (softfloat) | MT7621、MT7628 |
| `mips_24kc` | `linux/mips` (softfloat) | Atheros AR71xx / ath79 |

## 构建

依赖：Go 1.20+（仅编译 `rpt-client-go` 需要）、Python 3（打包与翻译编译）。

```bash
# 查看所有预设架构
python openwrt-pkg/build.py --list-arch

# 构建默认架构（x86_64 + aarch64_generic）及 luci-app-rpt
python openwrt-pkg/build.py

# 构建指定架构（支持逗号分隔或重复 --arch）
python openwrt-pkg/build.py --arch aarch64_cortex-a53
python openwrt-pkg/build.py --arch x86_64,mipsel_24kc

# 构建全部预设架构
python openwrt-pkg/build.py --all

# 仅打包前端 luci-app-rpt（无需 Go 环境）
python openwrt-pkg/build.py --luci-only

# 使用预编译二进制，并指定任意 OpenWrt 架构名
python openwrt-pkg/build.py --arch riscv64_riscv64 --bin /path/to/rpt-client-go
```

产物位于 `openwrt-pkg/out/`：
- `rpt-client-go_<version>_<arch>.ipk`
- `luci-app-rpt_<version>_all.ipk`

版本号默认自动从仓库根目录 `pom.xml` 读取（如 `2.8.3-1`），也可通过 `--version` 显式指定。

## 安装

### 方式一：SSH 安装（推荐）

将对应架构的 `rpt-client-go` 与 `luci-app-rpt` 上传至路由器 `/tmp/` 后执行：

```sh
opkg install /tmp/rpt-client-go_<version>_<arch>.ipk
opkg install /tmp/luci-app-rpt_<version>_all.ipk
```

### 方式二：LuCI Web 上传

进入 OpenWrt 后台 **系统 → 软件包 → 上传软件包**，依次上传安装 `rpt-client-go` 和 `luci-app-rpt`。

> 说明：包内已内置 `rpt-client-go/conf/` 下的测试证书用于演示，生产环境请务必在网页端或 `/etc/rpt/` 中替换为自己服务端签发的正式证书。

## 使用与管理

安装完成后刷新浏览器进入 LuCI 菜单：**服务 → RPT 内网穿透**（英文界面为 **Services → RPT**）：

1. **基本设置**：
   - 顶部实时显示服务运行状态与 PID，支持一键 **启动 / 重启 / 停止**
   - 填写服务端地址、端口（默认 `6167`）与 `ClientKey`，勾选 **启用**
   - 在 **代理隧道** 表格中按类型（`TCP` / `UDP` / `HTTP` / `SOCKS5`）添加或启停规则
2. **客户端证书**：
   - 直接粘贴 PEM 文本或点击 **从文件加载...** 上传 `ca.crt`、`client.crt`、`pkcs8_client.key`
   - 私钥自动以 `0600` 权限保存至 `/etc/rpt/pkcs8_client.key`
3. **运行日志**：
   - 实时查看 `logread -e rpt-client` 输出，支持 5 秒自动刷新与手动刷新

### 命令行管理

```sh
# 启用并启动服务
uci set rpt.main.enabled='1'
uci commit rpt
/etc/init.d/rpt-client restart

# 查看生成的 YAML 配置与运行日志
cat /etc/rpt/client.yml
logread -e rpt-client
```
