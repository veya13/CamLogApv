package com.custom.camlogapv

import android.app.AndroidAppHelper
import android.content.pm.ActivityInfo
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCrypto
import android.media.MediaFormat
import android.os.Bundle
import android.view.Surface
import android.view.Window
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File
import java.io.FileInputStream
import java.lang.reflect.Modifier

class CamLogApvHook : IXposedHookLoadPackage {

    companion object {
        private const val TAG = "[CamLogAPV]"
        private const val OUTPUT_CAM_XML_NAME = "camlogapv_camera_feature.xml"
        private const val OUTPUT_FLT_XML_NAME = "camlogapv_floating_feature.xml"

        // Set to true ONLY if tapping the LOG pill causes "Unknown error occurred" on your HAL
        private const val REMAP_LOG10_TO_SDR_FOR_HAL = false

        // Enable Log Video + Preview LUT + Pro Video tools ONLY (NO HLG / NO APV)
        private val CAMERA_ENABLE_FLAGS = listOf(
            "SUPPORT_LOG_VIDEO",
            "SUPPORT_PREVIEW_LUT",
            "SUPPORT_HISTOGRAM",
            "SUPPORT_PRO_VIDEO_FOCUS_PEAKING",
            "SUPPORT_PRO_WHITE_BALANCE_TINT",
            "SUPPORT_VIDEO_MODE_ZOOM_ROCKER",
            "SUPPORT_DEFAULT_HEVC",
            "SUPPORT_VIDEO_HIGH_BITRATE"
        )

        // Explicitly disable HLG & APV so Video mode does not auto-enable HDR (HLG) or APV streams
        private val CAMERA_DISABLE_FLAGS = listOf(
            "SUPPORT_HLG",
            "SUPPORT_APV"
        )

        // Exact floating_feature.xml string configs from S26 Ultra
        private val FLOATING_STRINGS = mapOf(
            "SEC_FLOATING_FEATURE_CAMERA_CONFIG_LOG_VIDEO" to "V1.0"
        )

        // Exact floating_feature.xml boolean configs from S26 Ultra
        private val FLOATING_BOOLEANS = mapOf(
            "SEC_FLOATING_FEATURE_GALLERY_SUPPORT_LOG_CORRECT_COLOR" to true,
            "SEC_FLOATING_FEATURE_MMFW_SUPPORT_HDR2SDR" to true,
            "SEC_FLOATING_FEATURE_MMFW_SUPPORT_HDR2SDR_MAX_8K" to true,
            "SEC_FLOATING_FEATURE_MMFW_SUPPORT_CFA_CODEC" to true,
            "SEC_FLOATING_FEATURE_MMFW_SUPPORT_HIERARCHICAL_B_ENCODING" to true,
            "SEC_FLOATING_FEATURE_MMFW_SUPPORT_LONGEXPOSURE_EFFECT_10BIT" to true
        )

        private val isPatching = object : ThreadLocal<Boolean>() {
            override fun initialValue(): Boolean = false
        }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.sec.android.app.camera" &&
            lpparam.packageName != "com.sec.android.gallery3d" &&
            lpparam.packageName != "com.samsung.android.video"
        ) {
            return
        }

        XposedBridge.log("$TAG hook v10 installed in ${lpparam.packageName}")

        hookSemFloatingFeature(lpparam.classLoader)
        hookFeatureXmlFiles(lpparam.packageName)

        if (lpparam.packageName == "com.sec.android.app.camera") {
            hookWindowColorMode()
            hookMediaCodecMetadata()
            if (REMAP_LOG10_TO_SDR_FOR_HAL) {
                hookRecordingDrMode(lpparam.classLoader)
            }
        }
    }

    private fun isCameraFeatureXml(file: File): Boolean {
        val path = file.absolutePath
        if (file.name == OUTPUT_CAM_XML_NAME || file.name == OUTPUT_FLT_XML_NAME) return false
        if (path == "/system/cameradata/camera-feature.xml") return true
        return path.contains("camera", ignoreCase = true) &&
            path.contains("feature", ignoreCase = true) &&
            path.endsWith(".xml", ignoreCase = true)
    }

    private fun isFloatingFeatureXml(file: File): Boolean {
        val path = file.absolutePath
        if (file.name == OUTPUT_CAM_XML_NAME || file.name == OUTPUT_FLT_XML_NAME) return false
        return path.endsWith("floating_feature.xml", ignoreCase = true)
    }

    private fun hookFeatureXmlFiles(packageName: String) {
        try {
            XposedHelpers.findAndHookConstructor(
                FileInputStream::class.java,
                File::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (isPatching.get() == true) return
                        val file = param.args[0] as? File ?: return
                        when {
                            isCameraFeatureXml(file) -> {
                                val patched = buildPatchedCameraXml(file, packageName)
                                if (patched != null && patched.exists()) {
                                    param.args[0] = patched
                                }
                            }
                            isFloatingFeatureXml(file) -> {
                                val patched = buildPatchedFloatingXml(file, packageName)
                                if (patched != null && patched.exists()) {
                                    param.args[0] = patched
                                }
                            }
                        }
                    }
                }
            )

            XposedHelpers.findAndHookConstructor(
                FileInputStream::class.java,
                String::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (isPatching.get() == true) return
                        val path = param.args[0] as? String ?: return
                        val file = File(path)
                        when {
                            isCameraFeatureXml(file) -> {
                                val patched = buildPatchedCameraXml(file, packageName)
                                if (patched != null && patched.exists()) {
                                    param.args[0] = patched.absolutePath
                                }
                            }
                            isFloatingFeatureXml(file) -> {
                                val patched = buildPatchedFloatingXml(file, packageName)
                                if (patched != null && patched.exists()) {
                                    param.args[0] = patched.absolutePath
                                }
                            }
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG FileInputStream hook error: ${t.message}")
        }
    }

    private fun resolveCacheDir(packageName: String): File {
        val cacheDir = AndroidAppHelper.currentApplication()?.cacheDir
            ?: File("/data/user/0/$packageName/cache")
        if (!cacheDir.exists()) cacheDir.mkdirs()
        return cacheDir
    }

    private fun buildPatchedCameraXml(sourceFile: File, packageName: String): File? {
        isPatching.set(true)
        return try {
            val outFile = File(resolveCacheDir(packageName), OUTPUT_CAM_XML_NAME)
            var xmlContent = sourceFile.readText(Charsets.UTF_8)

            // Do NOT force hlg="true" or apv="true" on camcorder lines; keep device native profiles
            xmlContent = xmlContent
                .replace(Regex("""\bhlg="true""""), """hlg="false"""")
                .replace(Regex("""\bapv="true""""), """apv="false"""")

            val missingTags = StringBuilder()

            for (flag in CAMERA_ENABLE_FLAGS) {
                val falseRegex = Regex("""(<local\s+name="$flag"\s+value=")false(")""")
                if (xmlContent.contains("""name="$flag"""")) {
                    xmlContent = xmlContent.replace(falseRegex, "$1true$2")
                } else {
                    missingTags.append("""    <local name="$flag" value="true"/>""").append("\n")
                }
            }

            for (flag in CAMERA_DISABLE_FLAGS) {
                val trueRegex = Regex("""(<local\s+name="$flag"\s+value=")true(")""")
                if (xmlContent.contains("""name="$flag"""")) {
                    xmlContent = xmlContent.replace(trueRegex, "$1false$2")
                } else {
                    missingTags.append("""    <local name="$flag" value="false"/>""").append("\n")
                }
            }

            if (missingTags.isNotEmpty() && xmlContent.contains("</resources>")) {
                xmlContent = xmlContent.replace("</resources>", "$missingTags</resources>")
            }

            outFile.writeText(xmlContent, Charsets.UTF_8)
            XposedBridge.log("$TAG Patched camera-feature.xml (HLG=false, APV=false, LOG=true) -> ${outFile.absolutePath}")
            outFile
        } catch (t: Throwable) {
            XposedBridge.log("$TAG Camera XML patch error: ${t.message}")
            null
        } finally {
            isPatching.set(false)
        }
    }

    private fun buildPatchedFloatingXml(sourceFile: File, packageName: String): File? {
        isPatching.set(true)
        return try {
            val outFile = File(resolveCacheDir(packageName), OUTPUT_FLT_XML_NAME)
            var xmlContent = sourceFile.readText(Charsets.UTF_8)

            val missingTags = StringBuilder()

            for ((key, value) in FLOATING_STRINGS) {
                val tagRegex = Regex("""<$key>.*?</$key>""", RegexOption.DOT_MATCHES_ALL)
                if (tagRegex.containsMatchIn(xmlContent)) {
                    xmlContent = xmlContent.replace(tagRegex, "<$key>$value</$key>")
                } else {
                    missingTags.append("    <$key>$value</$key>\n")
                }
            }

            for ((key, value) in FLOATING_BOOLEANS) {
                val strVal = if (value) "TRUE" else "FALSE"
                val tagRegex = Regex("""<$key>.*?</$key>""", RegexOption.DOT_MATCHES_ALL)
                if (tagRegex.containsMatchIn(xmlContent)) {
                    xmlContent = xmlContent.replace(tagRegex, "<$key>$strVal</$key>")
                } else {
                    missingTags.append("    <$key>$strVal</$key>\n")
                }
            }

            if (missingTags.isNotEmpty() && xmlContent.contains("</SecFloatingFeatureSet>")) {
                xmlContent = xmlContent.replace(
                    "</SecFloatingFeatureSet>",
                    "$missingTags</SecFloatingFeatureSet>"
                )
            }

            outFile.writeText(xmlContent, Charsets.UTF_8)
            XposedBridge.log("$TAG Patched floating_feature.xml -> ${outFile.absolutePath}")
            outFile
        } catch (t: Throwable) {
            XposedBridge.log("$TAG Floating XML patch error: ${t.message}")
            null
        } finally {
            isPatching.set(false)
        }
    }

    private fun hookRecordingDrMode(classLoader: ClassLoader) {
        try {
            val drModeClass = XposedHelpers.findClass(
                "com.samsung.android.camera.core2.container.DeviceConfiguration\$Parameters\$RecordingDrMode",
                classLoader
            )
            XposedHelpers.findAndHookMethod(
                drModeClass,
                "a",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val value = param.result as? Int ?: return
                        if (value == 5) { // MODE_LOG10 -> MODE_SDR (0) for HAL compatibility
                            param.result = 0
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG RecordingDrMode hook skipped: ${t.message}")
        }
    }

    private fun hookWindowColorMode() {
        try {
            XposedHelpers.findAndHookMethod(
                Window::class.java,
                "setColorMode",
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val mode = param.args[0] as? Int ?: return
                        if (mode == ActivityInfo.COLOR_MODE_HDR) {
                            param.args[0] = ActivityInfo.COLOR_MODE_DEFAULT
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG Window.setColorMode hook skipped: ${t.message}")
        }
    }

    private fun hookMediaCodecMetadata() {
        try {
            XposedHelpers.findAndHookMethod(
                MediaCodec::class.java,
                "configure",
                MediaFormat::class.java,
                Surface::class.java,
                MediaCrypto::class.java,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val format = param.args[0] as? MediaFormat ?: return
                        val mime = if (format.containsKey(MediaFormat.KEY_MIME)) {
                            format.getString(MediaFormat.KEY_MIME)
                        } else null

                        if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                            val profile = if (format.containsKey(MediaFormat.KEY_PROFILE)) {
                                format.getInteger(MediaFormat.KEY_PROFILE)
                            } else 0

                            if (profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                                profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                            ) {
                                format.setInteger(
                                    MediaFormat.KEY_PROFILE,
                                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                                )
                            }

                            for (hdrKey in listOf("hdr10-plus-info", "hdr-static-info")) {
                                if (format.containsKey(hdrKey)) {
                                    try {
                                        format.setFeatureEnabled(hdrKey, false)
                                    } catch (_: Throwable) {
                                    }
                                }
                            }
                        }
                    }
                }
            )

            XposedHelpers.findAndHookMethod(
                MediaCodec::class.java,
                "setParameters",
                Bundle::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val bundle = param.args[0] as? Bundle ?: return
                        bundle.remove("hdr10-plus-info")
                        bundle.remove("hdr-static-info")
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("$TAG MediaCodec metadata hook skipped: ${t.message}")
        }
    }

    private fun hookSemFloatingFeature(classLoader: ClassLoader) {
        try {
            val floatingFeatureClass = XposedHelpers.findClass(
                "com.samsung.android.feature.SemFloatingFeature",
                classLoader
            )

            val boolHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val rawKey = param.args[0] as? String ?: return
                    val key = rawKey.uppercase()

                    FLOATING_BOOLEANS[key]?.let { forced ->
                        param.result = forced
                        return
                    }

                    when {
                        key.contains("LOG_VIDEO") || key.contains("VIDEO_LOG") ||
                            key.contains("LOG_CORRECT_COLOR") || key == "SUPPORT_LOG_VIDEO" -> {
                            param.result = true
                        }
                        key.contains("APV") || key.contains("HLG") ||
                            key.contains("HW_HDR") || key.contains("HDR_EFFECT") -> {
                            param.result = false
                        }
                    }
                }
            }

            val stringHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val rawKey = param.args[0] as? String ?: return
                    val key = rawKey.uppercase()

                    FLOATING_STRINGS[key]?.let { forced ->
                        param.result = forced
                        return
                    }

                    val current = param.result as? String ?: return
                    if (key == "SEC_FLOATING_FEATURE_CAMERA_CONFIG_SDK_FEATURE_INFO") {
                        param.result = current
                            .split(",")
                            .filterNot { it.trim().equals("video_hdr", ignoreCase = true) }
                            .joinToString(",")
                    }
                }
            }

            for (method in floatingFeatureClass.declaredMethods) {
                if (!Modifier.isStatic(method.modifiers)) continue
                when (method.name) {
                    "getBoolean" -> XposedBridge.hookMethod(method, boolHook)
                    "getString" -> XposedBridge.hookMethod(method, stringHook)
                }
            }
        } catch (t: Throwable) {
            XposedBridge.log("$TAG SemFloatingFeature hook skipped: ${t.message}")
        }
    }
}
