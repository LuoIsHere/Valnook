package dev.valnook.tools.decrypt

/** The exit codes, fixed for scripts; [Help] lists them. */
internal enum class Exit(val code: Int) {
    OK(0),
    /** Reading or writing a file failed. */
    IO(1),
    /** Wrong arguments, a passphrase that cannot be a Valnook passphrase, or output that is in the way. */
    USAGE(2),
    WRONG_SECRET(3),
    /** A file failed its integrity check: changed, cut short, or not made with this key. */
    DAMAGED(4),
    /** A format this version cannot read: a newer Valnook's, or not Valnook's at all. */
    INCOMPATIBLE(5),
}

/** Ends a command with [exit]; [message] is shown to the user and never holds a secret. */
internal class Stop(val exit: Exit, message: String) : Exception(message)
