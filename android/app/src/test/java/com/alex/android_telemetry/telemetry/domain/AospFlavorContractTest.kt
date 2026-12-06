package com.alex.android_telemetry.telemetry.domain

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Static guard against accidentally reintroducing GMS imports into the AOSP source set. */
class AospFlavorContractTest {

    @Test
    fun aosp_source_set_has_no_google_play_services_imports() {
        val root = File("src/aosp")
        if (!root.exists()) return

        val offenders = root.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java" || it.extension == "xml") }
            .filter { file ->
                val text = file.readText()
                text.contains("com.google.android.gms") ||
                    text.contains("FusedLocationProviderClient") ||
                    text.contains("LocationServices.getFusedLocationProviderClient")
            }
            .toList()

        assertTrue("AOSP source set contains GMS references: $offenders", offenders.isEmpty())
    }

    @Test
    fun gms_only_sources_are_not_in_main_source_set() {
        val main = File("src/main/java")
        if (!main.exists()) return

        val offenders = main.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { it.readText().contains("com.google.android.gms") }
            .toList()

        assertTrue("Expected no GMS imports in main source set: $offenders", offenders.isEmpty())
    }
}
