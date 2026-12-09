# Changelog

User-facing changes for this fork. The maintainer keeps the day-by-day engineering
record (commands, measurements, failed attempts) locally; it is not published here.

## 未发布

### 中文

- **首页「2MB 块」**：运行环境卡新增一行，显示当前有多少空闲内存是 2 MB 连续块，
  以及本机 Gunyah 虚拟机需要的目标值。不足时只有「可用 X」这个数值标红，并提示
  此时不建议启动虚拟机——碎片化会让启动卡在黑屏后面，只有整机重启能拼回连续块。
- **启动前碎片预检**：Gunyah 虚拟机启动前检查 2 MB 连续块是否够整块内存；不够时先
  尝试一次缓存回收，仍不够就弹出说明并提供「仍要启动」，不再直接卡在黑屏。
- **虚拟机控制台复制**：控制台标题栏新增「复制」，把终端当前的滚动内容（含当前筛选）
  复制到剪贴板。
- **深色页面图标**：控制台、原生显示、磁盘/Agent 操作页的标题栏改用真正的 Material3
  深色主题，返回箭头和菜单图标固定为白色，不再在浅色模式下几乎看不见。

### English

- **2 MB blocks on the home card**: the runtime card now shows how much free RAM sits in
  2 MB blocks next to the target its Gunyah VM needs. When it is short, only the available
  figure turns red and a hint says starting the VM is not recommended — fragmentation stalls
  the start behind a black screen, and only a full reboot puts the blocks back together.
- **Pre-start fragmentation check**: a Gunyah start now checks 2 MB blocks against the whole
  guest RAM first; if it is short, it tries one reclaim pass and then explains the problem
  with a "Start anyway" button instead of stalling on a black screen.
- **VM console copy**: the console toolbar can copy the terminal's current contents
  (respecting an active filter) to the clipboard.
- **Dark-page icons**: the console, native display and disk/agent operation toolbars now use
  a real Material3 dark theme with white back and menu icons, instead of inheriting light-mode
  control colours that made them nearly invisible.

## 1.0.0-beta — 2026-12-09

### 中文

- **首个 beta 版本**：版本号改为 `1.0.0-beta`（versionCode 10002，可直接覆盖安装 1.0.1），
  基于本地最新提交构建并发布为 GitHub 预发布。
- **Gunyah 启动诊断**：启动日志出现 `MEM_ACCEPT (error 0x15)` 时，退出对话框和首页卡片
  显示具体错误与退出码，并说明软重启无效、必须整机重启；VM 成功 SHIM hand-off 后自动
  清除旧的警告，正常进入桌面不再显示“需要整机重启”。
- **优雅停止**：优先发送 crosvm `Exit`，最多再发一次 SIGTERM；10 秒后只报告卡在 D
  状态的 crosvm，不再反复强杀。停止超时会给出首页提示。
- **日志复制**：日志页标题栏新增“复制”，把当前屏幕上显示的行复制到剪贴板。
- **指针与显示**：本地指针 20dp；TABLET 绝对、MOUSE 触摸板相对、TOUCH 不显示；
  修复 DisplayProvider 关闭后收到迟到回调导致的崩溃。
- **设置说明**：Root 与大页改成白话，明确软重启和整机重启的区别；临时 root 的大页提示
  只在 VM 真正使用 LEND 时出现。

### English

- **First beta**: the version is now `1.0.0-beta` (versionCode 10002, so it installs over
  1.0.1) and is built from the latest local commit and published as a GitHub pre-release.
- **Gunyah start diagnosis**: when stderr contains `MEM_ACCEPT (error 0x15)`, the exit dialog
  and the home card show the exact error and exit code and explain that a soft reboot is not
  enough. A successful SHIM hand-off clears the stale warning automatically, so a VM that
  reaches the desktop no longer shows the full-reboot card.
- **Graceful stop**: send crosvm `Exit` first and at most one SIGTERM; after 10 s only report a
  crosvm stuck in D state instead of killing it repeatedly. A stop timeout raises a home hint.
- **Log copy**: the log viewer toolbar can copy the lines currently on screen to the clipboard.
- **Pointer and display**: 20dp local pointer; TABLET absolute, MOUSE relative touchpad, TOUCH
  hidden; fixed a DisplayProvider crash from a late callback after the page closed.
- **Settings wording**: Root and huge pages now explain the difference between a soft reboot and
  a full reboot; the temporary-root huge-page warning appears only when a VM really uses LEND.

## 1.0.1 — 2026-11-25

### 中文

- **首页运行环境卡**：显示 ROOT、虚拟化和大页池实时容量，提供「释放大页 / 获取大页」；
  移除普通内存行和旧的「释放内存」按钮。
- **修复 VM 列表重复项**：自动识别此前只检查启动镜像；已挂到现有 VM 的第二块盘会被
  自动建成一个 512 MB 的 `(N)` 副本，删掉后下次刷新又会出现。现在检查全部磁盘路径。
- **VM 包导入加固**（独立修复）：磁盘负载未落盘的包不再注册残缺 VM；启动时清理旧残留。
- **验证**：zlib 压缩的 Windows 11 盘可启动到桌面；GXDE ISO 与 Windows 盘同时挂载时，
  固件优先启动 ISO 的 GRUB。
- **更新检查**：改为读取本仓库的 GitHub Releases；设置页新增本地更新日志。
- **构建**：`libvncserver` 内置并带 16 KB 页对齐；构建目录和签名可用环境变量覆盖。

### English

- Home runtime card: ROOT, virtualization and the live huge-page pool, with
  Release/Acquire huge pages. The ordinary-memory row and Free memory action are gone.
- VM list duplicate fix: auto-detect now checks every disk of every VM, not only the
  boot image, so an OS disk attached next to a boot ISO is no longer auto-created as a
  512 MB `(N)` copy (deleting it made the next refresh recreate it).
- VM package import hardening (separate fix): a package whose disk payload did not land
  is rejected, and old malformed leftovers are cleaned on startup.
- Verified: the zlib-compressed Windows 11 disk boots to the desktop; with the GXDE ISO
  and the Windows disk attached, the firmware boots the ISO GRUB first.
- Update check reads this repository's GitHub Releases; the settings page has a local
  changelog.
- Build: `libvncserver` is vendored with 16 KB page alignment; build directory and
  release signing can be overridden with environment variables.
