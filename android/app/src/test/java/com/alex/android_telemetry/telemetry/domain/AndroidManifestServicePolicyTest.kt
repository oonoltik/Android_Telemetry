package com.alex.android_telemetry.telemetry.domain

import com.alex.android_telemetry.BuildConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class AndroidManifestServicePolicyTest {

    @Test
    fun manifest_declares_required_telemetry_permissions() {
        val manifest = androidManifestForCurrentFlavor()

        assertTrue(
            "ACCESS_FINE_LOCATION permission must be declared for telemetry capture",
            manifest.hasUsesPermission("android.permission.ACCESS_FINE_LOCATION"),
        )

        if (BuildConfig.USES_GMS_ACTIVITY_RECOGNITION) {
            assertTrue(
                "GMS flavor must declare ACTIVITY_RECOGNITION permission for Google Activity Recognition",
                manifest.hasUsesPermission("android.permission.ACTIVITY_RECOGNITION"),
            )
        } else {
            assertFalse(
                "AOSP flavor must not declare ACTIVITY_RECOGNITION because Google Activity Recognition is not used",
                manifest.hasUsesPermission("android.permission.ACTIVITY_RECOGNITION"),
            )
        }

        assertTrue(
            "FOREGROUND_SERVICE permission must be declared for foreground telemetry service",
            manifest.hasUsesPermission("android.permission.FOREGROUND_SERVICE"),
        )
    }

    @Test
    fun manifest_declares_location_foreground_service_permission_on_android_14_plus() {
        val manifest = androidManifestForCurrentFlavor()

        assertTrue(
            "FOREGROUND_SERVICE_LOCATION must be declared for Android 14+ location foreground service policy",
            manifest.hasUsesPermission("android.permission.FOREGROUND_SERVICE_LOCATION"),
        )
    }

    @Test
    fun telemetry_foreground_service_is_declared_and_not_exported() {
        val manifest = androidManifestForCurrentFlavor()

        val service = manifest.findServiceContaining("Telemetry")

        assertTrue(
            "Telemetry foreground service must be declared in AndroidManifest.xml",
            service != null,
        )
        assertTrue(
            "Telemetry foreground service must not be exported",
            service?.androidAttribute("exported") == "false",
        )
    }

    @Test
    fun telemetry_foreground_service_declares_location_service_type() {
        val manifest = androidManifestForCurrentFlavor()

        val service = manifest.findServiceContaining("Telemetry")

        assertTrue(
            "Telemetry foreground service must declare android:foregroundServiceType=\"location\" or include location",
            service?.androidAttribute("foregroundServiceType")
                ?.split("|")
                ?.map { it.trim() }
                ?.contains("location") == true,
        )
    }
}

private fun androidManifestForCurrentFlavor(): ParsedAndroidManifest {
    val flavor = BuildConfig.PLATFORM_SERVICES

    val candidateGroups = listOf(
        listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
        ),
        listOf(
            File("src/$flavor/AndroidManifest.xml"),
            File("app/src/$flavor/AndroidManifest.xml"),
        ),
    )

    val files = candidateGroups.mapNotNull { candidates ->
        candidates.firstOrNull { it.exists() }
    }

    check(files.isNotEmpty()) {
        "AndroidManifest.xml not found for main/$flavor source sets."
    }

    val documents = files.map { file ->
        DocumentBuilderFactory
            .newInstance()
            .newDocumentBuilder()
            .parse(file)
    }

    return ParsedAndroidManifest(documents)
}

private class ParsedAndroidManifest(
    private val documents: List<org.w3c.dom.Document>,
) {
    fun hasUsesPermission(permission: String): Boolean {
        for (document in documents) {
            val nodes = document.getElementsByTagName("uses-permission")

            for (index in 0 until nodes.length) {
                val node = nodes.item(index)

                if (node.androidAttribute("name") == permission) {
                    return true
                }
            }
        }

        return false
    }

    fun findServiceContaining(namePart: String): org.w3c.dom.Node? {
        for (document in documents) {
            val nodes = document.getElementsByTagName("service")

            for (index in 0 until nodes.length) {
                val node = nodes.item(index)
                val name = node.androidAttribute("name") ?: continue

                if (name.contains(namePart, ignoreCase = true)) {
                    return node
                }
            }
        }

        return null
    }
}

private fun org.w3c.dom.Node.androidAttribute(name: String): String? {
    val attributes = attributes ?: return null

    return attributes.getNamedItem("android:$name")?.nodeValue
        ?: attributes.getNamedItem(name)?.nodeValue
}
