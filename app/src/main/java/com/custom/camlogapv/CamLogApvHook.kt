package com.custom.camlogapv

import android.app.AndroidAppHelper
import android.content.pm.ActivityInfo
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaCrypto
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Surface
import android.view.SurfaceControl
import android.view.SurfaceView
import android.view.Window
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.io.File
import java.io.FileInputStream
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

class CamLogApvHook : IXposedHookLoadPackage {

    companion object {
        private const val TAG = "[CamLogAPV]"
        private const val OUTPUT_CAM_XML_NAME = "camlogapv_camera_feature.xml"
        private const val OUTPUT_FLT_XML_NAME = "camlogapv_floating_feature.xml"

        // --- Feature Toggles (Aligned with Galaxy S26 Ultra SM-S948U) ---
        private const val ENABLE_LOG_VIDEO = true
        private const val ENABLE_HLG_HDR_ICON = true
        private const val ENABLE_APV_CODEC = true

        // Remaps non-native RecordingDrMode (1=HDR10, 3=HLG, 5=LOG10) -> 0 (MODE_SDR) and
        // clamps Camera2 DynamicRangeProfiles / YCBCR_P010 streams so S21U HAL never throws
        // "Warning: Unknown error occurred" when toggling top-bar HDR or LOG.
        private const val REMAP_UNSUPPORTED_DR_TO_SDR_FOR_HAL = true

        // Prevents Android 15/16 EDR/HDR headroom from boosting screen brightness in viewfinder
        private const val BLOCK_EDR_SCREEN_BRIGHTNESS_BOOST = true

        // Exact S26 Ultra camera-feature.xml flags for Log, Preview LUT & Pro Video tools
        private val S26U_CAMERA_BASE_FLAGS = listOf(
            "SUPPORT_PREVIEW_LUT",
            "SUPPORT_HISTOGRAM",
            "SUPPORT_PRO_VIDEO_FOCUS_PEAKING",
            "SUPPORT_PRO_WHITE_BALANCE_TINT",
            "SUPPORT_VIDEO_MODE_ZOOM_ROCKER",
            "SUPPORT_DEFAULT_HEVC",
            "SUPPORT_VIDEO_HIGH_BITRATE",
            "SUPPORT_CAMERA_ASSISTANT_TOUCH_AF_AE_IN_PRO_VIDEO_MODE",
            "SUPPORT_CAMERA_ASSISTANT_VIDEO_SOFTENING",
            "SUPPORT_CAMERA_ASSISTANT_FOCUS_PEAKING"
        )

        // Exact S26 Ultra floating_feature.xml string configs
        private val S26U_FLOATING_STRINGS = mapOf(
            "SEC_FLOATING_FEATURE_CAMERA_CONFIG_LOG_VIDEO" to "V1.0"
        )

        // Exact S26 Ultra floating_feature.xml boolean configs
        private val S26U_FLOATING_BOOLEANS = mapOf(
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

        private val loggedFloatingKeys: MutableSet<String> =
            Collections.newSetFromMap(ConcurrentHashMap())

        private val loggedDrValues: MutableSet<Int> =
            Collections.newSetFromMap(ConcurrentHashMap())

        private val hookedCallbacks: MutableSet<String> =
            Collections.newSetFromMap(ConcurrentHashMap())

        @Volatile
        private var lastDrMode: Int = 0
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.sec.android.app.camera" &&
            lpparam.packageName != "com.sec.android.gallery3d" &&
            lpparam.packageName != "com.samsung.android.video"
        ) {
            return
        }

        XposedBridge.log("$TAG hook (S26U Log+HDR+APV) loaded in ${lpparam.packageName}")

        hookSemFloatingFeature(lpparam.classLoader)
        hookFeatureXmlFiles(lpparam.packageName)

        if (lpparam.packageName == "com.sec.android.app.camera") {
            logApvCodecAvailability()
            if (BLOCK_EDR_SCREEN_BRIGHTNESS_BOOST) {
                hookDisplayHdrBoost()
            }
            hookMediaCodecMetadata()
            if (REMAP_UNSUPPORTED_DR_TO_SDR_FOR_HAL) {
                hookRecordingDrMode(lpparam.classLoader)
                hookCamera2HdrStreams()
            }
        }
    }

    private fun logApvCodecAvailability() {
        try {
            val encoders = MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
                .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals("video/apv", ignoreCase = true) } }
                .map { "${it.name}(hw=${it.isHardwareAccelerated})" }
            XposedBridge.log("$TAG MediaCodec video/apv encoders: ${encoders.ifEmpty { listOf("NONE") }}")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG MediaCodecList check failed: ${t.message}")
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

    private fun setOrAppendCameraFlag(
        xml: String,
        flagName: String,
        enabled: Boolean,
        missingBuilder: StringBuilder
    ): String {
        val targetStr = if (enabled) "true" else "false"
        val regex = Regex("""(<local\s+name="$flagName"\s+value=")(true|false)(")""")
        return if (regex.containsMatchIn(xml)) {
            xml.replace(regex, "$1$targetStr$3")
        } else {
            missingBuilder.append("""    <local name="$flagName" value="$targetStr"/>""").append("\n")
            xml
        }
    }

    private fun buildPatchedCameraXml(sourceFile: File, packageName: String): File? {
        isPatching.set(true)
        return try {
            val outFile = File(resolveCacheDir(packageName), OUTPUT_CAM_XML_NAME)
            var xmlContent = sourceFile.readText(Charsets.UTF_8)

            // Match S26 Ultra camcorder resolution feature maps:
            // - hlg="true" on all profiles except 240FPS when ENABLE_HLG_HDR_ICON=true
            // - apv="true" on all profiles except 240FPS when ENABLE_APV_CODEC=true
            // - external-storage-support="true" so APV works on internal storage without USB SSD
            xmlContent = xmlContent.lines().joinToString("\n") { line ->
                if (!line.contains("_CAMCORDER_RESOLUTION_FEATURE_MAP_")) {
                    line
                } else {
                    var updated = line
                    val is240Fps = line.contains("240FPS")

                    val wantHlg = ENABLE_HLG_HDR_ICON && !is240Fps
                    val hlgVal = if (wantHlg) """hlg="true"""" else """hlg="false""""
                    updated = when {
                        updated.contains("""hlg="""") -> updated.replace(Regex("""\bhlg="(true|false)""""), hlgVal)
                        updated.contains("""hdr="""") -> updated.replace(Regex("""(hdr="(?:true|false)")"""), """$1 $hlgVal""")
                        else -> updated
                    }

                    val wantApv = ENABLE_APV_CODEC && !is240Fps
                    val apvVal = if (wantApv) """apv="true"""" else """apv="false""""
                    updated = when {
                        updated.contains("""apv="""") -> updated.replace(Regex("""\bapv="(true|false)""""), apvVal)
                        updated.contains("""hlg="""") -> updated.replace(Regex("""(hlg="(?:true|false)")"""), """$1 $apvVal""")
                        else -> updated
                    }

                    if (ENABLE_APV_CODEC && !is240Fps && updated.contains("""external-storage-support="false"""")) {
                        updated = updated.replace("""external-storage-support="false"""", """external-storage-support="true"""")
                    }

                    updated
                }
            }

            val missingTags = StringBuilder()

            xmlContent = setOrAppendCameraFlag(xmlContent, "SUPPORT_LOG_VIDEO", ENABLE_LOG_VIDEO, missingTags)
            xmlContent = setOrAppendCameraFlag(xmlContent, "SUPPORT_HLG", ENABLE_HLG_HDR_ICON, missingTags)
            xmlContent = setOrAppendCameraFlag(xmlContent, "SUPPORT_APV", ENABLE_APV_CODEC, missingTags)

            for (flag in S26U_CAMERA_BASE_FLAGS) {
                xmlContent = setOrAppendCameraFlag(xmlContent, flag, true, missingTags)
            }

            if (missingTags.isNotEmpty() && xmlContent.contains("</resources>")) {
                xmlContent = xmlContent.replace("</resources>", "$missingTags</resources>")
            }

            outFile.writeText(xmlContent, Charsets.UTF_8)
            XposedBridge.log("$TAG Patched camera-feature.xml (LOG=$ENABLE_LOG_VIDEO, HLG_ICON=$ENABLE_HLG_HDR_ICON, APV=$ENABLE_APV_CODEC)")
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

            for ((key, value) in S26U_FLOATING_STRINGS) {
                val tagRegex = Regex("""<$key>.*?</$key>""", RegexOption.DOT_MATCHES_ALL)
                if (tagRegex.containsMatchIn(xmlContent)) {
                    xmlContent = xmlContent.replace(tagRegex, "<$key>$value</$key>")
                } else {
                    missingTags.append("    <$key>$value</$key>\n")
                }
            }

            for ((key, value) in S26U_FLOATING_BOOLEANS) {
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
                        lastDrMode = value
                        if (loggedDrValues.add(value)) {
                            XposedBridge.log("$TAG RecordingDrMode observed: $value")
                        }
                        // 0 = SDR, 2 = HDR10+ (supported natively on S21U).
                        // Remap 1 (HDR10), 3 (HLG), 4, 5 (LOG10) -> 0 (SDR) so HAL stream config succeeds.
                        if (value != 0 && value != 2) {
                            param.result = 0
                        }
                    }
                }
            )
            XposedBridge.log("$TAG RecordingDrMode hook installed")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG RecordingDrMode hook skipped: ${t.message}")
        }
    }

    private fun hookCamera2HdrStreams() {
        // 1. Clamp OutputConfiguration.setDynamicRangeProfile(long) -> STANDARD (1L)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                XposedHelpers.findAndHookMethod(
                    OutputConfiguration::class.java,
                    "setDynamicRangeProfile",
                    Long::class.javaPrimitiveType,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val profile = param.args[0] as? Long ?: return
                            if (profile != DynamicRangeProfiles.STANDARD) {
                                XposedBridge.log("$TAG OutputConfiguration.setDynamicRangeProfile($profile) -> STANDARD (1L) [dr=$lastDrMode]")
                                param.args[0] = DynamicRangeProfiles.STANDARD
                            }
                        }
                    }
                )
                XposedBridge.log("$TAG OutputConfiguration.setDynamicRangeProfile hook installed")
            } catch (t: Throwable) {
                XposedBridge.log("$TAG OutputConfiguration.setDynamicRangeProfile hook skipped: ${t.message}")
            }
        }

        // 2. Intercept SessionConfiguration creation to sanitize OutputConfigurations & log session failures
        try {
            XposedHelpers.findAndHookConstructor(
                SessionConfiguration::class.java,
                Int::class.javaPrimitiveType,
                List::class.java,
                Executor::class.java,
                CameraCaptureSession.StateCallback::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val outputs = param.args[1] as? List<*> ?: return
                        val summary = ArrayList<String>(outputs.size)
                        for (item in outputs) {
                            val oc = item as? OutputConfiguration ?: continue
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                val profile = oc.dynamicRangeProfile
                                if (profile != DynamicRangeProfiles.STANDARD) {
                                    XposedBridge.log("$TAG SessionConfiguration clamped OutputConfiguration profile $profile -> 1L")
                                    oc.dynamicRangeProfile = DynamicRangeProfiles.STANDARD
                                }
                                summary.add("surf=${oc.surface != null},dr=${oc.dynamicRangeProfile}")
                            } else {
                                summary.add("surf=${oc.surface != null}")
                            }
                        }
                        if (lastDrMode != 0) {
                            XposedBridge.log("$TAG SessionConfiguration (dr=$lastDrMode, type=${param.args[0]}): $summary")
                        }

                        val cb = param.args[3] ?: return
                        val cbClass = cb.javaClass
                        if (hookedCallbacks.add(cbClass.name)) {
                            try {
                                XposedHelpers.findAndHookMethod(
                                    cbClass,
                                    "onConfigureFailed",
                                    CameraCaptureSession::class.java,
                                    object : XC_MethodHook() {
                                        override fun beforeHookedMethod(p: MethodHookParam) {
                                            XposedBridge.log("$TAG CRITICAL: onConfigureFailed fired! lastDrMode=$lastDrMode outputs=$summary")
                                        }
                                    }
                                )
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
            )
            XposedBridge.log("$TAG SessionConfiguration hook installed")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG SessionConfiguration hook skipped: ${t.message}")
        }

        // 3. Remap ImageFormat.YCBCR_P010 (54) -> YUV_420_888 (35) on ImageReader so S21U HAL accepts stream
        try {
            val p010Format = 54 // ImageFormat.YCBCR_P010
            XposedHelpers.findAndHookMethod(
                ImageReader::class.java,
                "newInstance",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val fmt = param.args[2] as? Int ?: return
                        if (fmt == p010Format) {
                            XposedBridge.log("$TAG ImageReader.newInstance(4-arg) YCBCR_P010(54) -> YUV_420_888(35) [dr=$lastDrMode]")
                            param.args[2] = ImageFormat.YUV_420_888
                        }
                    }
                }
            )
            XposedHelpers.findAndHookMethod(
                ImageReader::class.java,
                "newInstance",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val fmt = param.args[2] as? Int ?: return
                        if (fmt == p010Format) {
                            XposedBridge.log("$TAG ImageReader.newInstance(5-arg) YCBCR_P010(54) -> YUV_420_888(35) [dr=$lastDrMode]")
                            param.args[2] = ImageFormat.YUV_420_888
                        }
                    }
                }
            )
            XposedBridge.log("$TAG ImageReader P010 hook installed")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG ImageReader P010 hook skipped: ${t.message}")
        }
    }

    private fun hookDisplayHdrBoost() {
        // 1. Legacy Window.setColorMode(COLOR_MODE_HDR)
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

        // 2. Android 15/16 Window.setDesiredHdrHeadroom(float)
        try {
            XposedHelpers.findAndHookMethod(
                Window::class.java,
                "setDesiredHdrHeadroom",
                Float::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val headroom = param.args[0] as? Float ?: return
                        if (headroom > 1.0f || headroom == 0.0f) {
                            param.args[0] = 1.0f
                        }
                    }
                }
            )
        } catch (_: Throwable) {
        }

        // 3. Android 15/16 SurfaceView.setDesiredHdrHeadroom(float)
        try {
            XposedHelpers.findAndHookMethod(
                SurfaceView::class.java,
                "setDesiredHdrHeadroom",
                Float::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val headroom = param.args[0] as? Float ?: return
                        if (headroom > 1.0f || headroom == 0.0f) {
                            param.args[0] = 1.0f
                        }
                    }
                }
            )
        } catch (_: Throwable) {
        }

        // 4. Android 14/15/16 SurfaceControl.Transaction.setExtendedRangeBrightness
        try {
            XposedHelpers.findAndHookMethod(
                SurfaceControl.Transaction::class.java,
                "setExtendedRangeBrightness",
                SurfaceControl::class.java,
                Float::class.javaPrimitiveType,
                Float::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val currentRatio = param.args[1] as? Float ?: 1.0f
                        val desiredRatio = param.args[2] as? Float ?: 1.0f
                        if (currentRatio > 1.0f) param.args[1] = 1.0f
                        if (desiredRatio > 1.0f) param.args[2] = 1.0f
                    }
                }
            )
        } catch (_: Throwable) {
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

                        XposedBridge.log("$TAG MediaCodec.configure (dr=$lastDrMode) mime=$mime format=$format")

                        // Prevent HDR10+/HLG VUI tags (BT.2020 + PQ/HLG) unless native HDR10+ (dr == 2)
                        if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC && lastDrMode != 2) {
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

                            format.setInteger(
                                MediaFormat.KEY_COLOR_STANDARD,
                                MediaFormat.COLOR_STANDARD_BT709
                            )
                            format.setInteger(
                                MediaFormat.KEY_COLOR_TRANSFER,
                                MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                            )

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
                        if (lastDrMode == 2) return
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

    private fun logFloatingOnce(key: String, value: Any?) {
        if (loggedFloatingKeys.add(key)) {
            XposedBridge.log("$TAG SemFloatingFeature: $key -> $value")
        }
    }

    private fun hookSemFloatingFeature(classLoader: ClassLoader) {
        try {
            val classes = LinkedHashSet<Class<*>>()
            XposedHelpers.findClassIfExists("com.samsung.android.feature.SemFloatingFeature", classLoader)
                ?.let { classes.add(it) }
            XposedHelpers.findClassIfExists("com.samsung.android.feature.SemFloatingFeature", null)
                ?.let { classes.add(it) }

            if (classes.isEmpty()) {
                XposedBridge.log("$TAG SemFloatingFeature class not found")
                return
            }

            val boolHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val rawKey = param.args.firstOrNull() as? String ?: return
                    val key = rawKey.uppercase()

                    S26U_FLOATING_BOOLEANS[key]?.let { forced ->
                        param.result = forced
                        logFloatingOnce(key, forced)
                        return
                    }

                    when {
                        key.contains("LOG_VIDEO") || key.contains("VIDEO_LOG") ||
                            key.contains("LOG_CORRECT_COLOR") || key == "SUPPORT_LOG_VIDEO" -> {
                            param.result = ENABLE_LOG_VIDEO
                            logFloatingOnce(key, ENABLE_LOG_VIDEO)
                        }
                        key.contains("APV") -> {
                            param.result = ENABLE_APV_CODEC
                            logFloatingOnce(key, ENABLE_APV_CODEC)
                        }
                        key.contains("HLG") -> {
                            param.result = ENABLE_HLG_HDR_ICON
                            logFloatingOnce(key, ENABLE_HLG_HDR_ICON)
                        }
                    }
                }
            }

            val stringHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val rawKey = param.args.firstOrNull() as? String ?: return
                    val key = rawKey.uppercase()

                    S26U_FLOATING_STRINGS[key]?.let { forced ->
                        param.result = forced
                        logFloatingOnce(key, forced)
                        return
                    }
                }
            }

            val hookedMethods = HashSet<Method>()
            for (clazz in classes) {
                for (method in clazz.declaredMethods) {
                    if (Modifier.isAbstract(method.modifiers)) continue
                    if (!hookedMethods.add(method)) continue
                    // SemFloatingFeature.getBoolean / getString are INSTANCE methods!
                    when (method.name) {
                        "getBoolean" -> XposedBridge.hookMethod(method, boolHook)
                        "getString" -> XposedBridge.hookMethod(method, stringHook)
                    }
                }
            }
            XposedBridge.log("$TAG SemFloatingFeature hooked (${hookedMethods.size} methods)")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG SemFloatingFeature hook skipped: ${t.message}")
        }
    }
}
