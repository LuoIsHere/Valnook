package dev.valnook.tools.decrypt

/** What `help` and `--version` print. ASCII only, so it shows the same in any console. */
internal object Help {
    const val COPYRIGHT = "MIT License, Copyright (c) 2026 LuoIsHere"

    /** Container 1, key file 1, picture list 2: what this version opens, as the format documentation numbers them. */
    const val FORMATS = "backup container 1, key file 1, picture list 2"

    private val BANNER = """
        __     __     _      _       _   _    ___     ___    _  __
        \ \   / /    / \    | |     | \ | |  / _ \   / _ \  | |/ /
         \ \ / /    / _ \   | |     |  \| | | | | | | | | | | ' /
          \ V /    / ___ \  | |___  | |\  | | |_| | | |_| | | . \
           \_/    /_/   \_\ |_____| |_| \_|  \___/   \___/  |_|\_\
    """.trimIndent()

    private val USAGE = """
        Opens Valnook's encrypted backups and bill pictures with the passphrase or the recovery key.
        It works offline and never changes the files it reads.

        Usage:
          valnook-decrypt backup <file.val_backup> [--out <file>] [--secure <folder>]
                                 [--key-file <file|folder>] [--recovery-key] [--force]
          valnook-decrypt images <Valnook_backup folder> --out <folder> [--backup <id>]
                                 [--recovery-key] [--force]
          valnook-decrypt info <file>
          valnook-decrypt help | --version

        Commands:
          backup    Decrypt a backup into an unencrypted one that Valnook can restore.
                    Writes <name>-decrypted.val_backup next to it unless --out names another file.
                    Use the passphrase that was in effect when the backup was made, or with
                    --key-file the current one.
          images    Decrypt the bill pictures in a downloaded Valnook_backup folder, as <SHA-256>.webp.
                    Use the folder's current passphrase.
          info      Show what a backup or key file is and which key it uses. Needs no passphrase.

        Options:
          --out <file|folder>  Where to write the result. For images, a new or empty folder.
          --secure <folder>    backup: also save the card details, AI API key and price source API keys
                               the backup holds, as plain text, in this new or empty folder.
          --key-file <file|folder>
                               backup: unlock with this valnook-key.json or the one in a Valnook_backup
                               folder, so today's passphrase opens an older backup of the same key.
          --backup <id>        images: only the pictures of this backup (the name of its folder).
          --recovery-key       Ask for the recovery key instead of the passphrase.
          --force              Replace an existing output, or write into a folder that has files.

        The passphrase and the recovery key are only read from the keyboard, never from the command line.

        Exit codes: 0 done, 1 read or write error, 2 usage error, 3 wrong passphrase or recovery key,
                    4 damaged or changed file, 5 a format this version cannot read.
    """.trimIndent()

    fun versionLine(build: BuildInfo) = "valnook-decrypt ${build.version} (built ${build.builtAt})"

    fun text(build: BuildInfo) = "$BANNER\n\n${versionLine(build)}\n$COPYRIGHT\n\n$USAGE\n"

    fun version(build: BuildInfo) = "${versionLine(build)}\nReads: $FORMATS\n"
}
