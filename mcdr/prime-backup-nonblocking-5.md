# Prime Backup `1.14.0+roe.3.nonblocking.5`

此补丁以 Carpet ROE Addition 0.1.13 发布时随附的 `PrimeBackup-v1.14.0+roe.3.nonblocking.4-source.zip` 为底稿。该 ZIP 的 SHA-256 为 `4968644c2b6a0f0c1ef1a2e2c5eb0cbef591a73f477555e8c5fdd1a60fcd1ad6`。

把补丁放到解压得到的源码目录之外。在包含 `mcdreforged.plugin.json` 的源码目录运行下列命令。将补丁路径替换为当前检出的实际路径。打包使用 MCDReforged 2.16.2。

```text
git -c core.autocrlf=false -c core.eol=lf apply --check --whitespace=nowarn <patch-path>
git -c core.autocrlf=false -c core.eol=lf apply --whitespace=nowarn <patch-path>
python -m mcdreforged pack -o <package-directory>
```

分发 PYZ 时，随附应用补丁后的完整对应源码以及其中保留的上游许可文件。安装和回档见 [Prime Backup 备份与回档手册](../docs/prime-backup-checkpoint.md)。
