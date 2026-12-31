# 待测清单（OPEN_QUESTIONS 待验证 / 待测项汇总）

> 汇总日期：2026-12-31。来源：docs/OPEN_QUESTIONS.md 的 Q68、Q70、Q71（已实现，待真机验证）与 Q69、Q72、Q73（仅登记，未动代码）。
> 勾选后用「实机端」写清设备/系统（如 Linux 4183 浏览器、Windows Edge、start.sh Debian 终端）。
> 验证完一项，回写对应 Q 的「状态」并把勾打上。

## A. 已实现 · 待真机验证

### A1. Q68 启动脚本（start.sh / start.ps1 / start.bat）

- [ ] **start.sh**（Debian / Ubuntu / Arch / Mint 任一真实终端）：菜单 → 填 BaseURL / API key / Inworld / 百炼 → 保存 → 启动开发版（Gradle bootRun）→ `/api/terminal/config` 有响应。
- [ ] **start.ps1 + Windows PowerShell 5.1**：菜单中文不乱码；`.env` 写入；`gradlew.bat --offline bootRun` 启动；Java 检测与下载引导。
- [ ] **start.ps1 + PowerShell 7**：同上。
- [ ] **start.bat**：`chcp 65001` 与 `where pwsh` 分支（无 pwsh 时回落 powershell）。
- [ ] **首次使用**（无 config/nori-backend.json、无 .env）：引导创建默认配置、备份命名正确、密钥不进 JSON。

### A2. Q70 + Q71 终端拟真（游戏内终端）

**目录树与挂载**

- [ ] `/` 下是 Linux 样式：`/bin /boot /dev /etc /home /lib /media /mnt /opt /proc /root /run /sbin /srv /sys /tmp /usr /var` 等（不再是四个文件夹直接挂根）。
- [ ] 桌面 / 下载 / 文稿 / 图片 在 `/home/researcher001/` 下；`~` 指向 `/home/researcher001`。
- [ ] `system.repaired` 之前，文件相关命令（ls/cd/cat/open/download/bat/vim…）报 `/home 子卷挂载失败（Btrfs）`；system repair 之后恢复正常。
- [ ] `/mnt/RSRCH-COLD-VOL`：未装 QFR9000 时访问报「未知文件系统类型」；装了报 qsfs（`/proc/filesystems`、`/etc/fstab`、`lsblk -f`、`mount`、`df` 同步）。
- [ ] 归档区文件 owner 统一 `researcher001`；`接入控制台.exe` 带 x 权限（`-rwxr-xr-x`）。

**权限与写入**

- [ ] 未解密文件（cipher 且无正文）：`cat` / `open` / 编辑器一律 `Permission denied（文件尚未解密，root 也被拒绝）`；`sudo` 后（root）也一样被拒。
- [ ] 编辑归档区文件保存（`:wq` 或 Ctrl+S）报 `文件系统拒绝写入请求：只读文件系统（root 也不例外）`，且留在编辑器不退出。
- [ ] `/etc`、`/root` 仅 root 可写；他人 `/home` 只读；`/proc /sys /dev /boot` 报只读拒绝。

**命令与编辑器**

- [ ] 新命令可用：`rm rmdir mkdir touch cp mv chmod chown bat less more head tail wc grep find tree du stat file mount umount blkid`；`rm/mkdir/touch/cp/mv` 真改虚拟文件层（会话内保存）。
- [ ] `nvim` / `vim` / `vi` 全屏编辑器：行号 + `~` 空行 + 状态行 + 命令行；`i a I A o O` 插入、`h j k l`、`x D dd`、`gg G`、Esc、Ctrl+S 保存、Ctrl+X 保存退出、`:w :q :wq :wq! :x :e :e!` 与行号跳转。
- [ ] vim/nvim 错误码：脏文件 `:q` 报 `E37: 有未保存的修改 (加 ! 强制退出)`；未知命令 `E492`；写入失败 `E212: 无法打开或写入文件 '<abs>': <error>` 且留屏。
- [ ] `nano` 逐行输入，`.` 结束，保存询问 y/n；写入失败提示 `[ Error writing <abs>: 文件系统拒绝写入请求：只读文件系统（root 也不例外） ]` 且留在编辑器。
- [ ] `su` 按 man 语义：`su [选项] [-] [用户|UID [参数...]]`；`-l/--login`、`-c/--command`、`-s`、`-m/-p`、`--help`、`--version`；无参或 `-` 切 root；UID 0/1000；未知用户/无效选项报错；`exit` 恢复切换前身份与 cwd。
- [ ] `sudo` / `reboot` / `shutdown` / `poweroff` / `su` 文案不再出现「视觉模拟」。

**npkm**

- [ ] `pacman` 提示已改名为 npkm；`npkm` 全命令可用（`-Syu -Ss -Si -S -Q -R -` 用法）。
- [ ] `/etc/npkm.conf` 与 `/etc/npkm.d/` 存在且可 cat / vim 编辑；`#ILoveCandy` 取消注释后 `npkm -S` / `-Syu` 出现吃豆人动画，加回注释后不出现；配置跟随账户世界（`localStorage` key `nori:npkm.conf:<用户>`）。
- [ ] `npkm -S <包>` 列出包并等 `:: Proceed with installation? [Y/n] `：y/空回车安装、n 取消、`--noconfirm` 跳过。

**下载与外观**

- [ ] 终端 `download` 进度条走到 100% 收尾，速度显示 40~85 GiB/s，完成后才真正发起下载。
- [ ] `lscpu`：L1d 16 GiB / L2 128 GiB / L3 512 GiB；`Vendor ID: BMD`；`Virtualization: BMD-V`；`/proc/cpuinfo` 的 `vendor_id` 为 BMD。
- [ ] 全终端不出现 arch 字样（`/etc/os-release` 的 `ID_LIKE=norios`、npkm.d 的 Server 路径、Platform 行等）。

**wine / 执行 / 隐藏文件 / 日期**

- [ ] `wine --version` → `wine-10.0 (NoriOS 兼容子系统)`；`wine /mnt/RSRCH-COLD-VOL/接入控制台.exe` 启动并触发 `arg.finale.started`；`.exe` 以外报 Bad EXE format；未解密先报 Permission denied；无 x 位报权限不够。
- [ ] `./xxx`、`../xxx`、`/abs/path` 直接执行：不存在 → 没有那个文件或目录、目录 → 是一个目录、无 x 位 → 权限不够、非 .exe 不可执行提示。
- [ ] 家目录隐藏配置：`.bashrc`、`.profile`、`.bash_history`、`.viminfo`、`.config/norios/terminal.conf`、`.config/npkm/npkm.conf`、`.local/bin/nori-run`、`.local/share/norios/history`、`.ssh/config`、`.ssh/known_hosts`、`.cache/norios/tts/cache.idx`；`ls` 默认不显示，`ls -a` 显示。
- [ ] 桌面/下载/文稿/图片 下不再有假的「欢迎.txt」「wallpaper.png」；只显示剧情 artifacts。
- [ ] `ls` 日期与游戏内一致：归档区「想法 0615-0915.txt」显示 `25 10月 05:46`（2026-10-25 05:46）；目录取子项最新时间；会话内新建/写入是当前时间。

## B. 仅登记 · 未实现（不是测试项，待修）

- **Q69** 终端伪造故障 / Nori 彩蛋（禁「视觉模拟」、故障等待感、`sudo rm -rf /*` 被 Nori 拦截输出 `** Nori拒绝了你的请求 **` 并让 Nori 说话）——未动代码，待定稿（6 条待明确见 Q69）。
- **Q72** Pharos 聊天钩子 + 分析芯片的 Nori 回应路由 + 台词气泡未注入 chat 卡带（`agentMessage` 无调用方）——未动代码。
- **Q73** 终端 alias 别名（跟随账户世界）——未动代码。

## 结论回写约定

验完一项就在 docs/OPEN_QUESTIONS.md 对应 Q 的「状态」里写「用户真机验证：…（日期/设备）」，并勾上本文件对应项；若发现问题，新开 Q 编号（当前最新 Q73，下一号 Q74）。
