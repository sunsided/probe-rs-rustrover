package dev.markusmayer.proberover.openocd

import java.io.File
import java.nio.file.Files

/** Executables that stand in for OpenOCD and defmt-print: shell wrappers around the Python scripts in the test resources. */
object FakeTools {
    fun openOcd(): String = wrapper("fake_openocd.py", "openocd")
    fun defmtPrint(): String = wrapper("fake_defmt_print.py", "defmt-print")

    private fun wrapper(resource: String, name: String): String {
        val script = File(FakeTools::class.java.getResource("/$resource")!!.toURI())
        val dir = Files.createTempDirectory("fake-$name").toFile().apply { deleteOnExit() }
        return File(dir, name).apply {
            writeText("#!/bin/sh\nexec python3 -u '${script.path}' \"$@\"\n")
            setExecutable(true)
            deleteOnExit()
        }.path
    }
}
