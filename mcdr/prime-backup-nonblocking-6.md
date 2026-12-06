# Prime Backup `1.14.0+roe.3.nonblocking.6`

此补丁以 Carpet ROE Addition 0.1.14 发布时随附的 `PrimeBackup-v1.14.0+roe.3.nonblocking.5-source.zip` 为底稿。该 ZIP 的 SHA-256 为 `d40f6054ee95275386608240f602c562164252145f6b4bed7dbc27622a11e51b`。配套补丁见 [ORG 常驻档案暂存](prime-backup-org-graveyard.patch)。

解压对应的完整源码包，在包含 `mcdreforged.plugin.json` 的目录运行下列命令。将路径替换为当前检出的补丁路径。打包使用 MCDReforged 2.16.2。

```text
git -c core.autocrlf=false -c core.eol=lf apply --check --whitespace=nowarn <patch-path>
git -c core.autocrlf=false -c core.eol=lf apply --whitespace=nowarn <patch-path>
python -m mcdreforged pack -o <package-directory>
```

运行中的普通 PB 备份对所选世界下的 Carpet Org 常驻档案目录 `config/carpet-org-addition/player_data/graveyard/` 先做独立暂存，核对目录清单和文件摘要，再按原来路径入库。档案轮换时在同一任务内最多尝试三次。暂存始终失败时报告错误并保留已有点。

分发 PYZ 时，随附应用补丁后的完整对应源码和其中保留的上游许可文件。安装和回档见 [Prime Backup 备份与回档手册](../docs/prime-backup-checkpoint.md)。
