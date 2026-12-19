# valnook-decrypt

无需在手机上安装 Valnook，可在电脑端离线解密加密备份与账单图片。运行时须提供备份口令或恢复密钥；工具不联网，亦不修改原始文件。命令行提示与输出信息均为英文。

[English](README.md)

## 运行要求

- Java 11 或更高版本（可通过 `java -version` 查看；任何 JDK 或 JRE 均可，例如 Eclipse Temurin）。
- Windows、macOS 或 Linux。

## 启动方式

将压缩包解压到任意位置，在解压后的目录中打开终端，运行：

- Windows：`bin\valnook-decrypt.bat help`
- macOS 和 Linux：`bin/valnook-decrypt help`

下文示例统一简写为 `valnook-decrypt`。Windows 下建议使用 PowerShell、命令提示符或 Windows 终端；在 Git Bash 等没有 Windows 控制台的终端里，输入的口令可能会明文显示在屏幕上。

## 用哪个口令或恢复密钥

- **备份文件**：使用制作该备份时有效的口令，或当时的恢复密钥。修改口令后，打开此前的备份仍需使用旧口令；若配合 `--key-file` 指定当前密钥文件（见 [backup](#backup解密备份)），则可用当前的口令或恢复密钥打开。`info` 命令可查看备份的制作时间。
- **账单图片**：使用 OneDrive 中该 `Valnook_backup` 文件夹当前的口令或恢复密钥。
- 添加 `--recovery-key` 可改为输入恢复密钥。恢复密钥不区分大小写，空格和短横线会被忽略。

工具在校验文件后才会提示输入口令或恢复密钥，且仅从键盘读取（无控制台时从标准输入读取），不支持通过命令行参数直接传入。

## 获取文件

- **本地备份文件**：通过应用内「设置 › 备份与导出 › 创建本地备份」导出的文件。
- **OneDrive 备份**：位于 OneDrive「应用」目录下的 `Valnook_backup` 文件夹中。每份备份各占一个子文件夹，下载其中的 `snapshot.val_backup`。
- **账单图片**：下载整个 `Valnook_backup` 文件夹。若通过网页端下载为 ZIP 文件，使用前须先解压。

## 命令说明

### info：查看文件信息

```
valnook-decrypt info snapshot.val_backup
```

显示备份的编号、制作时间和密钥 ID，或密钥文件的密钥 ID、修订号和状态。不需要口令，也不会写入任何文件。若传入的是未加密备份，则会直接提示无需解密。

### backup：解密备份

```
valnook-decrypt backup snapshot.val_backup
```

生成一份未加密的备份文件，默认保存在原文件同目录下，命名为 `snapshot-decrypted.val_backup`。可在手机端通过「设置 › 备份与导出 › 从备份恢复」导入该文件。

加密备份中可选包含的卡片背面信息、AI 的 API Key 及价格数据源的 API Key 默认不导出。如需导出，可指定 `--secure` 及新建或空目录：

```
valnook-decrypt backup snapshot.val_backup --secure secure-out
```

输出内容包括：
- `cards.json`：每张保存过背面信息的卡片，含卡号、持卡人姓名、有效期、CVV（`cvv1`、`cvv2`；若未保存或备份时未开启「包括 CVV」，则为 `null`）以及外观配色等显示设置。
- `ai-key.txt`：AI 服务的 API Key。
- `quote-keys.txt`：价格数据源的 API Key，每个已保存的服务商占一行，格式为 `EODHD=<key>`、`FINNHUB=<key>`。

仅导出备份中实际包含的文件。

若遗忘制作该备份时的旧口令，可通过 `--key-file` 指定当前密钥文件（`Valnook_backup` 文件夹中的 `valnook-key.json`，或直接传入 `Valnook_backup` 文件夹），以当前口令或恢复密钥解密。此方式仅适用于同一主密钥生成的备份；若此后曾更换主密钥，旧备份仍须使用当时的口令或恢复密钥。

### images：解密账单图片

```
valnook-decrypt images Valnook_backup --out pictures
```

请传入下载的 `Valnook_backup` 文件夹（或其上级文件夹）路径。解密后的图片会以 `<SHA-256>.webp` 保存到输出文件夹中，每张图片都会校验完整性。工具仅能导出备份图片清单中记录的图片；添加 `--backup <备份编号>` 可限定只解密某一份备份的图片（备份编号即该备份的子文件夹名）。

## 常用选项

| 选项 | 说明 |
| --- | --- |
| `--out <文件\|文件夹>` | 指定输出路径；用于 `images` 时，目标文件夹必须为新建或空目录。 |
| `--secure <文件夹>` | 用于 `backup`：同时以明文导出卡片信息、AI 的 API Key 和价格数据源的 API Key。 |
| `--key-file <文件\|文件夹>` | 用于 `backup`：配合当前的 `valnook-key.json` 或 `Valnook_backup` 文件夹，使用当前口令或恢复密钥打开同一主密钥的旧备份。 |
| `--backup <备份编号>` | 用于 `images`：只解密指定备份用到的图片。 |
| `--recovery-key` | 改为输入恢复密钥。 |
| `--force` | 允许覆盖已存在的输出文件，或写入非空文件夹。 |

## 退出码

| 退出码 | 含义 |
| --- | --- |
| `0` | 成功。 |
| `1` | 口令或恢复密钥错误。 |
| `2` | 用法错误，或目标路径已存在且未指定 `--force`。 |
| `3` | 文件已损坏，或在 Valnook 生成后曾被篡改。执行 `images` 命令时，其余能够正常解密的图片仍会保存至输出目录。 |
| `4` | 当前版本不支持的文件格式（例如由更新版本的 Valnook 生成的文件）。 |

## 安全提示

- 解密后的备份文件及 `--secure` 导出内容均为明文，不会自动删除。请勿置于云盘同步目录，使用完毕后及时删除。
- 若 `valnook-decrypt` 与 Valnook 处理同一文件的结果不一致，请先核对版本是否匹配；反馈问题时切勿上传备份文件、口令或恢复密钥。

## 许可

Valnook 及 `valnook-decrypt` 按 MIT 许可证开源，见 [LICENSE](LICENSE) 与 [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES)。
