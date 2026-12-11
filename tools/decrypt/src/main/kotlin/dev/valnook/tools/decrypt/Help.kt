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
        Opens Valnook's encrypted backups with the passphrase or the recovery key.
        It works offline and never changes the files it reads.

        Usage:
          valnook-decrypt info <file>
          valnook-decrypt help | --version

        Commands:
          info      Show what a backup or key file is and which key it uses. Needs no passphrase.

        The passphrase and the recovery key are only read from the keyboard, never from the command line.

        Exit codes: 0 done, 1 read or write error, 2 usage error, 3 wrong passphrase or recovery key,
                    4 damaged or changed file, 5 a format this version cannot read.
    """.trimIndent()

    fun versionLine(build: BuildInfo) = "valnook-decrypt ${build.version} (built ${build.builtAt})"

    fun text(build: BuildInfo) = "$BANNER\n\n${versionLine(build)}\n$COPYRIGHT\n\n$USAGE\n"

    fun version(build: BuildInfo) = "${versionLine(build)}\nReads: $FORMATS\n"
}
