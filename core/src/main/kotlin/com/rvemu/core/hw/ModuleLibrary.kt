package com.rvemu.core.hw

/** Hardware modules that ship with the emulator (sources under resources/rvemu/modules). */
object ModuleLibrary {
    val names = listOf("touch-lcd", "gpio-board", "keyboard", "sensors", "rtc", "framebuffer")

    fun source(name: String): String? =
        ModuleLibrary::class.java.getResourceAsStream("/rvemu/modules/$name.rvd")?.use { it.readBytes().toString(Charsets.UTF_8) }

    fun load(name: String): ModuleDef =
        ModuleDef.parse(source(name) ?: throw HwError(0, "no built-in module named '$name'"))
}
