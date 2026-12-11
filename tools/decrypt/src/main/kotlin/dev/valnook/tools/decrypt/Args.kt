package dev.valnook.tools.decrypt

/**
 * One command's arguments: what follows the command name, split into positional arguments, options that take a value
 * and flags. Each command names the options it knows; any other argument starting with "-" is refused, so a mistyped
 * option is never taken for a file name. "--" ends the options.
 */
internal class Args private constructor(
    val positional: List<String>,
    private val values: Map<String, String>,
    private val flags: Set<String>,
) {
    fun value(name: String): String? = values[name]

    fun flag(name: String): Boolean = name in flags

    /** The only positional argument, or a usage error naming [what] it should be. */
    fun single(command: String, what: String): String =
        positional.singleOrNull() ?: throw Stop(Exit.USAGE, "$command needs exactly one $what. $SEE_HELP")

    companion object {
        const val SEE_HELP = "Run valnook-decrypt help for the usage."

        fun parse(args: List<String>, valueOptions: Set<String> = emptySet(), flagOptions: Set<String> = emptySet()): Args {
            val positional = mutableListOf<String>()
            val values = mutableMapOf<String, String>()
            val flags = mutableSetOf<String>()
            var i = 0
            while (i < args.size) {
                val arg = args[i]
                when {
                    arg == "--" -> {
                        positional += args.subList(i + 1, args.size)
                        break
                    }
                    arg in valueOptions -> {
                        val value = args.getOrNull(i + 1) ?: throw Stop(Exit.USAGE, "$arg needs a value. $SEE_HELP")
                        if (values.put(arg, value) != null) throw Stop(Exit.USAGE, "$arg is given twice.")
                        i++
                    }
                    arg in flagOptions -> flags += arg
                    arg.startsWith("-") && arg.length > 1 -> throw Stop(Exit.USAGE, "Unknown option $arg. $SEE_HELP")
                    else -> positional += arg
                }
                i++
            }
            return Args(positional, values, flags)
        }
    }
}
