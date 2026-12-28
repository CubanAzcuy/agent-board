package board

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The terminal the sessions run in. Through it the board can type into a session's pane, read its screen and bring it to the front.
 * Everything here acts on a pane only after [claudeIn] has seen that Claude Code is still what runs there: typed into a bare shell, words would be commands.
 */
object Rex {
    private val program: String? by lazy {
        val named = System.getenv("BOARD_REX")?.takeIf { it.isNotBlank() }
        val known = System.getProperty("user.home") + "/Library/Application Support/com.superlogical.rex/RexServer/Versions/Current/Rex Server.app/Contents/MacOS/rex"
        (listOfNotNull(named) + System.getenv("PATH").orEmpty().split(File.pathSeparator).map { "$it/rex" } + known).firstOrNull { File(it).canExecute() }
    }

    private fun run(vararg args: String): Pair<Int, String> {
        val rex = program ?: throw Problem(409, "Rex is not installed on the board's computer")
        val p = ProcessBuilder(rex, "--timeout", "5s", *args).redirectErrorStream(true).start()
        p.outputStream.close()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(8, TimeUnit.SECONDS)) { p.destroyForcibly(); throw Problem(504, "Rex did not answer") }
        return p.exitValue() to out
    }

    /** True while process [pid] is Claude Code. A session reports the pid it runs as; when that is gone, so is whoever would read. */
    fun claudeIn(pid: Long): Boolean {
        if (pid <= 1) return false
        val p = ProcessBuilder("/bin/ps", "-o", "command=", "-p", pid.toString()).redirectErrorStream(true).start()
        val name = p.inputStream.bufferedReader().readText().trim()
        p.waitFor(3, TimeUnit.SECONDS)
        return name.substringBefore(' ').substringAfterLast('/') == "claude"
    }

    private fun pane(se: Session): String {
        if (!se.rex.matches(Regex("block:[0-9a-f-]{36}"))) throw Problem(409, "This session does not run in a Rex pane the board knows")
        if (!claudeIn(se.pid)) throw Problem(409, "Claude Code is no longer running in that pane, so nothing was typed there")
        return se.rex
    }

    /** Types [text] into the session's prompt and presses Enter. One line, nothing but text: no key can ride along. */
    fun say(se: Session, text: String) {
        val line = text.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim()
        val block = pane(se)
        val (code, out) = run("send", "-b", block, "--", line)
        if (code != 0) throw Problem(502, "Rex could not type into the pane: ${out.lines().firstOrNull().orEmpty()}")
        run("send-key", "-b", block, "enter")
    }

    /** What the pane shows now: the end of its screen. */
    fun screen(se: Session): String {
        val (code, out) = run("capture", "-b", pane(se), "--trim")
        if (code != 0) throw Problem(502, "Rex could not read the pane")
        return out.lines().takeLast(120).joinToString("\n")
    }

    /** Brings the session's pane to the front in the Rex app. */
    fun show(se: Session) {
        if (run("focus", pane(se)).first != 0) throw Problem(502, "Rex could not show the pane")
    }

    /** Opens a tab that follows a record as it is written: the only window a helper can have. */
    fun follow(name: String, watcher: File, record: File) {
        if (run("window", "new", name, "--", "/usr/bin/python3", watcher.absolutePath, record.absolutePath).first != 0) throw Problem(502, "Rex could not open a tab")
    }
}
