package com.swupdater.util

object RootCommandUtil {

    private const val TAG = "RootCmd"
    private const val DEFAULT_TIMEOUT_MS = 15_000L

    /**
     * 执行 Root 命令。
     * stdout 与 stderr 必须由两个线程并发读取，否则任一管道缓冲区写满会导致子进程阻塞、
     * waitFor() 永久卡死（在输出较多的 dumpsys / iptables 命令上尤其常见）。
     */
    fun executeRootCommand(
        command: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): Pair<Boolean, String> {
        val process = try {
            Runtime.getRuntime().exec(arrayOf("su", "-c", command))
        } catch (e: Exception) {
            AppLog.e(TAG, "Root命令执行异常: $command", e)
            return false to (e.message ?: "执行失败")
        }

        val outputBuffer = StringBuilder()
        val errorBuffer = StringBuilder()
        val stdoutReader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { outputBuffer.append(it).append('\n') }
                }
            } catch (_: Exception) {
            }
        }
        val stderrReader = Thread {
            try {
                process.errorStream.bufferedReader().useLines { lines ->
                    lines.forEach { errorBuffer.append(it).append('\n') }
                }
            } catch (_: Exception) {
            }
        }
        val exitCode = intArrayOf(-1)
        val waiter = Thread {
            try {
                exitCode[0] = process.waitFor()
            } catch (_: Exception) {
            }
        }

        stdoutReader.start()
        stderrReader.start()
        waiter.start()

        return try {
            waiter.join(timeoutMs)
            if (waiter.isAlive) {
                process.destroy()
                stdoutReader.join(1000)
                stderrReader.join(1000)
                AppLog.e(TAG, "Root命令执行超时(${timeoutMs}ms): $command")
                return false to "命令执行超时"
            }
            stdoutReader.join(2000)
            stderrReader.join(2000)

            val output = outputBuffer.toString().trim()
            val error = errorBuffer.toString().trim()
            val result = if (exitCode[0] == 0) output else error.ifEmpty { output }
            (exitCode[0] == 0) to result
        } catch (e: Exception) {
            process.destroy()
            AppLog.e(TAG, "Root命令执行异常: $command", e)
            false to (e.message ?: "执行失败")
        }
    }

    fun executeRootCommands(
        commands: List<String>,
        tolerateErrorPatterns: List<String> = listOf("|| true", "2>/dev/null")
    ): Pair<Boolean, String> {
        val sb = StringBuilder()
        var allSuccess = true
        for (command in commands) {
            val (success, output) = executeRootCommand(command)
            val shouldTolerate = tolerateErrorPatterns.any { pattern -> command.contains(pattern) }

            if (!success && !shouldTolerate) {
                allSuccess = false
                sb.append("FAIL: $command -> $output\n")
            }
        }
        return allSuccess to sb.toString()
    }
}
