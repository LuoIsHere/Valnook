# valnook-decrypt

在电脑上打开 Valnook 的加密备份和账单图片，不需要应用本身。需要备份口令或恢复密钥；全程离线，不会改动它读取的文件。工具的提示和输出只有英文。

[English](README.md)

## 运行要求

- Java 11 或更高版本。可用 `java -version` 查看。任何 JDK 或 JRE 都可以，例如 Eclipse Temurin。
- Windows、macOS 或 Linux。

## 启动

把压缩包解压到任意位置，在解压出的文件夹中打开终端，运行：

- Windows：`bin\valnook-decrypt.bat help`
- macOS 和 Linux：`bin/valnook-decrypt help`

下文的例子统一写作 `valnook-decrypt`。Windows 上请使用 PowerShell、命令提示符或 Windows 终端；在 Git Bash 等没有 Windows 控制台的终端里，输入的口令可能会显示在屏幕上。

## 用哪个口令

- **备份**用制作它时有效的口令打开，或者用当时的恢复密钥。修改口令后，之前的备份仍然要用旧口令，除非加上 `--key-file`（见 [backup](#backup解密备份)）。`info` 可以查看备份的制作时间。
- OneDrive 文件夹中的**图片**用这个文件夹当前的口令或恢复密钥打开。
- 加上 `--recovery-key` 可以改为输入恢复密钥。恢复密钥不区分大小写，空格和短横线会被忽略。

工具在检查完文件后才询问口令，并且从键盘读取（没有控制台时从标准输入读取），不接受命令行参数中的口令。

## 获取文件

- **保存在手机或电脑上的备份：**在「设置 › 备份与导出 › 创建本地备份」保存的文件。
- **OneDrive 中的备份：**Valnook 把备份放在它在 OneDrive 中的应用文件夹（位于「应用」下）里的 `Valnook_backup` 文件夹中。每份备份有一个自己的文件夹，其中的 `snapshot.val_backup` 就是备份文件，下载它即可。
- **图片：**下载整个 `Valnook_backup` 文件夹。在 OneDrive 网页上下载文件夹会得到一个 ZIP 文件，请先解压。

## 命令

### info：查看文件信息

```
valnook-decrypt info snapshot.val_backup
```

显示备份的编号、制作时间和密钥 ID，或者密钥文件的密钥 ID、修订号和状态。不需要口令，也不写入任何文件。对未加密的备份，会提示它不需要解密。

### backup：解密备份

```
valnook-decrypt backup snapshot.val_backup
valnook-decrypt backup snapshot.val_backup --out my-backup.val_backup
valnook-decrypt backup snapshot.val_backup --recovery-key
```

输出一份未加密的备份，默认是原文件旁的 `snapshot-decrypted.val_backup`。在手机上通过「设置 › 备份与导出 › 从备份恢复」恢复它。已有同名文件时，只有加上 `--force` 才会覆盖。口令错误或文件损坏时，不会写入任何文件。

卡片信息和 AI 服务密钥只保存在加密备份中，所以解密后的备份不包含它们。需要查看时，加上 `--secure` 和一个新的或空的文件夹：

```
valnook-decrypt backup snapshot.val_backup --secure secrets
```

- `cards.json`：备份中带有卡背信息的卡片，每张一项，包括编号和名称、卡号、有效期、持卡人、CVV（`cvv1`、`cvv2`，没有保存或制作备份时没有开启「包括 CVV」时为 null）和显示设置。
- `ai-key.txt`：AI 服务密钥。

备份中没有对应内容时，不会生成相应的文件。

如果忘了制作备份时的口令，可以加上 `--key-file` 和当前的密钥文件：OneDrive 中 `Valnook_backup` 文件夹里的 `valnook-key.json`，或者直接给出下载的文件夹。这样就能用现在的口令或恢复密钥打开这份备份。这只适用于用同一把密钥制作的备份；更换主密钥之前的备份，仍然要用当时的口令或恢复密钥。

```
valnook-decrypt backup snapshot.val_backup --key-file Valnook_backup
```

### images：解密账单图片

```
valnook-decrypt images Valnook_backup --out pictures
valnook-decrypt images Valnook_backup --out pictures --backup <备份编号>
```

指向下载的 `Valnook_backup` 文件夹，或包含它的文件夹。每张图片输出为 `<SHA-256>.webp`，与备份中 `data/bill_attachments.jsonl` 的 `image_key` 列一致。只有备份图片清单里列出的图片才能找到。`--backup` 只解密一份备份的图片，备份编号就是它的文件夹名。输出文件夹必须是新的或空的，除非加上 `--force`。

`bill_images` 中的图片是在加密关闭时上传的，没有加密，可以直接打开。

## 退出码

| 代码 | 含义 |
| --- | --- |
| 0 | 完成 |
| 1 | 文件无法读取或写入，或内存不足 |
| 2 | 用法错误，例如选项写错、文件不存在、输入的内容不符合 Valnook 口令或恢复密钥的格式、输出文件已存在 |
| 3 | 口令或恢复密钥错误 |
| 4 | 文件已损坏，或在 Valnook 写入后被改动过。使用 `images` 时，能打开的图片仍会写出 |
| 5 | 这个版本无法读取的格式，例如更新版本的 Valnook 生成的文件 |

## 注意事项

- 工具写出的所有文件都**没有加密**。请不要放在 OneDrive 等同步文件夹中，不再需要时请删除。
- 工具不联网，也不保存日志。
- 验证口令大约需要一秒，最多使用 128 MiB 内存。如果提示内存不足，请调高上限后重新运行：
  - Windows（PowerShell）：`$env:VALNOOK_DECRYPT_OPTS = "-Xmx1g"`
  - Windows（命令提示符）：`set VALNOOK_DECRYPT_OPTS=-Xmx1g`
  - macOS 和 Linux：`export VALNOOK_DECRYPT_OPTS=-Xmx1g`

## 许可

valnook-decrypt 以 MIT 许可证发布（见 `LICENSE`）。`lib/` 中的库遵循各自的许可证，列在 `THIRD_PARTY_NOTICES` 中。
