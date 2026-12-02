package com.lordmacu.inspector.daemon

/** [prop] = `wrap.<process>`; [script] = SCRIPT_DIR/wrap-<pkg>-<i>.sh (setprop admite ≤ 91 caracteres). */
data class ProcWrap(val process: String, val prop: String, val script: String)

object ProcPlan {
    const val MAX_PROCS = 8
    const val MAX_SCRIPT = 91

    /** Principal primero (i = 0), luego [procs] en orden. Error: bad-process / script-too-long. */
    fun plan(pkg: String, procs: List<String>, scriptDir: String): Result<List<ProcWrap>> {
        if (procs.size > MAX_PROCS || procs.distinct().size != procs.size || procs.any { it == pkg || !PackageGuard.isValidProcessName(pkg, it) })
            return Result.failure(IllegalArgumentException("bad-process"))
        val all = (listOf(pkg) + procs).mapIndexed { i, p -> ProcWrap(p, "wrap.$p", "$scriptDir/wrap-$pkg-$i.sh") }
        if (all.any { it.script.length > MAX_SCRIPT }) return Result.failure(IllegalArgumentException("script-too-long"))
        return Result.success(all)
    }
}
