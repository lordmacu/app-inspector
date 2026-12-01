package com.lordmacu.inspector.daemon

/** Único texto que el daemon escribe como script: agentPath lo calcula el daemon y process es un paquete validado. */
object WrapScript {
    fun build(agentPath: String, options: AgentOptions): String =
        "#!/system/bin/sh\n" +
            "cmd=\$1\n" +
            "shift\n" +
            "exec \$cmd -Xplugin:libopenjdkjvmti.so '-agentpath:$agentPath=${options.encode()}' \"\$@\"\n"
}
