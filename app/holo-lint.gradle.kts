import java.io.File
import org.gradle.api.GradleException

/**
 * Custom static lint checks for FoldGram 3D ("PixelFoldHolo3D") codifying recurring 3D/foldable
 * rendering, brightness, tracking, and lifecycle bugs from v1–v31 so regressions fail fast.
 */
tasks.register("holoLint") {
    group = "verification"
    description = "Runs FoldGram 3D static architectural & shader invariant checks (HOLO001-HOLO010)."

    doLast {
        val mainJava = file("src/main/java/com/pixelfold/holo3d")
        val manifestFile = file("src/main/AndroidManifest.xml")

        val offAxisFile = File(mainJava, "math/OffAxisMath.kt")
        val oneEuroFile = File(mainJava, "tracking/OneEuroFilter.kt")
        val predictiveFile = File(mainJava, "tracking/PredictiveEyeFilter.kt")
        val rendererFile = File(mainJava, "render/HoloRenderer.kt")
        val glbLoaderFile = File(mainJava, "render/GlbLoader.kt")
        val msaaFile = File(mainJava, "render/MsaaConfigChooser.kt")
        val eyeTrackerFile = File(mainJava, "tracking/EyeTracker.kt")
        val mainActivityFile = File(mainJava, "MainActivity.kt")
        val sketchfabDialogFile = File(mainJava, "ui/SketchfabDialogFragment.kt")

        val offAxisText = offAxisFile.readText()
        val oneEuroText = oneEuroFile.readText()
        val predictiveText = predictiveFile.readText()
        val rendererText = rendererFile.readText()
        val glbLoaderText = glbLoaderFile.readText()
        val msaaText = msaaFile.readText()
        val eyeTrackerText = eyeTrackerFile.readText()
        val mainActivityText = mainActivityFile.readText()
        val sketchfabText = sketchfabDialogFile.readText()
        val manifestText = manifestFile.readText()

        val failures = mutableListOf<String>()
        val passes = mutableListOf<String>()

        fun checkRule(id: String, ok: Boolean, passMsg: String, failMsg: String) {
            if (ok) {
                passes += "[PASS] $id: $passMsg"
            } else {
                failures += "[FAIL] $id: $failMsg"
            }
        }

        fun extractKotlinRawBlock(src: String, constName: String): String {
            val marker = "private const val $constName = \"\"\""
            val start = src.indexOf(marker)
            if (start < 0) return ""
            val bodyStart = start + marker.length
            val end = src.indexOf("\"\"\"", bodyStart)
            return if (end < 0) "" else src.substring(bodyStart, end)
        }

        // HOLO001: Pure Kotlin JVM-safe isolation for math & tracking filters
        val runtimeAndroidImportRegex = Regex("""^\s*import\s+android\.(?!view\.Surface\b).*$""", RegexOption.MULTILINE)
        val logCallRegex = Regex("""\bLog\s*\.""")
        val h1Violations = mutableListOf<String>()
        listOf(
            "math/OffAxisMath.kt" to offAxisText,
            "tracking/OneEuroFilter.kt" to oneEuroText,
            "tracking/PredictiveEyeFilter.kt" to predictiveText
        ).forEach { (name, txt) ->
            if (runtimeAndroidImportRegex.containsMatchIn(txt)) {
                h1Violations += "$name imports runtime android.* API"
            }
            if (logCallRegex.containsMatchIn(txt)) {
                h1Violations += "$name calls android.util.Log"
            }
        }
        checkRule(
            "HOLO001",
            h1Violations.isEmpty(),
            "OffAxisMath, OneEuroFilter, and PredictiveEyeFilter remain JVM-test safe.",
            "${h1Violations.joinToString("; ")}. Remove Android runtime imports/Log calls so JVM unit tests never throw 'Method not mocked'."
        )

        // HOLO002: Eye-elevation-driven Auto-Face ("正对") instead of shallow hinge shear
        val h2HasAutoFace = rendererText.contains("OffAxisMath.computeAutoFacePitchDeg(")
        val h2NoLegacyHingePitch = !rendererText.contains("(renderHingeAngleDeg - 90f) * 0.72f")
        val h2NoFloorShearCall = !rendererText.contains("buildFloorLockedPitchMatrix(")
        checkRule(
            "HOLO002",
            h2HasAutoFace && h2NoLegacyHingePitch && h2NoFloorShearCall,
            "HoloRenderer uses eye-elevation computeAutoFacePitchDeg with rigid X-rotation.",
            "HoloRenderer.kt must use OffAxisMath.computeAutoFacePitchDeg(...) with rigid rotation and must not use legacy hinge shear ((renderHingeAngleDeg - 90f) * 0.72f or buildFloorLockedPitchMatrix)."
        )

        // HOLO003: Tilted foot-shadow eye-ray welding + contact shadow alignment
        val vertShader = extractKotlinRawBlock(rendererText, "PLANAR_SHADOW_VERT")
        val skinnedVertShader = extractKotlinRawBlock(rendererText, "PLANAR_SHADOW_SKINNED_VERT")
        val fragShader = extractKotlinRawBlock(rendererText, "PLANAR_SHADOW_FRAG")
        val h3VertOk = vertShader.contains("uUseEyeGrounded") && vertShader.contains("footGlass")
        val h3SkinOk = skinnedVertShader.contains("uUseEyeGrounded") && skinnedVertShader.contains("footGlass")
        val h3ContactOk = rendererText.contains("OffAxisMath.projectPointToFloorFromEye(")
        checkRule(
            "HOLO003",
            h3VertOk && h3SkinOk && h3ContactOk,
            "Both rigid and skinned shadow vertex shaders weld tilted feet via footGlass + projectPointToFloorFromEye.",
            "HoloRenderer.kt shadow ground welding incomplete (PLANAR_SHADOW_VERT=$h3VertOk, PLANAR_SHADOW_SKINNED_VERT=$h3SkinOk, contactProject=$h3ContactOk)."
        )

        // HOLO004: Zero per-frame CPU grounding vertex scan; load-time plateau baseline only
        val h4NoPerFrameGround = !rendererText.contains("computeDynamicGroundOffsetY")
        val h4NoCpuPositionsInRender = !rendererText.contains("prim.positions")
        val h4HasLoadTimePlateau = glbLoaderText.contains("selectRobustFloorY(")
        checkRule(
            "HOLO004",
            h4NoPerFrameGround && h4NoCpuPositionsInRender && h4HasLoadTimePlateau,
            "No per-frame CPU grounding scan in HoloRenderer; GlbLoader uses load-time selectRobustFloorY.",
            "Keep grounding at load time via GlbLoader.selectRobustFloorY; do not reintroduce computeDynamicGroundOffsetY or prim.positions scanning inside HoloRenderer.kt."
        )

        // HOLO005: Renderer <-> MainActivity OLED brightness defaults synced + prefs migration present
        val rAngleMatch = Regex("""angleMatchStrength:\s*Float\s*=\s*([\-0-9.]+)f""").find(rendererText)?.groupValues?.get(1)?.toFloatOrNull()
        val rBias = Regex("""upperLowerBias:\s*Float\s*=\s*([\-0-9.]+)f""").find(rendererText)?.groupValues?.get(1)?.toFloatOrNull()
        val mAngleDefaults = Regex("""KEY_ANGLE_MATCH,\s*([\-0-9.]+)f""").findAll(mainActivityText).mapNotNull { it.groupValues[1].toFloatOrNull() }.toList()
        val mBiasDefaults = Regex("""KEY_UPPER_LOWER_BIAS,\s*([\-0-9.]+)f""").findAll(mainActivityText).mapNotNull { it.groupValues[1].toFloatOrNull() }.toList()
        val mHasPrefsMigration = mainActivityText.contains("storedVer < PREFS_CAL_VERSION")
        val h5Ok = rAngleMatch != null && rBias != null &&
            mAngleDefaults.isNotEmpty() && mAngleDefaults.all { kotlin.math.abs(it - rAngleMatch) < 1e-4f } &&
            mBiasDefaults.isNotEmpty() && mBiasDefaults.all { kotlin.math.abs(it - rBias) < 1e-4f } &&
            mHasPrefsMigration
        checkRule(
            "HOLO005",
            h5Ok,
            "OLED defaults synced (angleMatch=$rAngleMatch, upperLowerBias=$rBias) with PREFS_CAL_VERSION migration.",
            "MainActivity prefs defaults ($mAngleDefaults / $mBiasDefaults) must match HoloRenderer defaults ($rAngleMatch / $rBias) and guard with 'storedVer < PREFS_CAL_VERSION'."
        )

        // HOLO006: Stencil-masked dual-plane L-stage shadows
        val h6StencilCfg = msaaText.contains("EGL10.EGL_STENCIL_SIZE")
        val h6StencilTest = rendererText.contains("GLES30.GL_STENCIL_TEST")
        val h6PlanarDraw = rendererText.contains("drawDynamicPlanarShadow(")
        checkRule(
            "HOLO006",
            h6StencilCfg && h6StencilTest && h6PlanarDraw,
            "MsaaConfigChooser requests stencil bits and renderHalfPass draws stencil-masked planar shadows.",
            "Dual-plane planar stencil shadows broken (EGL_STENCIL_SIZE=$h6StencilCfg, GL_STENCIL_TEST=$h6StencilTest, drawDynamicPlanarShadow=$h6PlanarDraw)."
        )

        // HOLO007: Fold-crease containment for stage ring & Sketchfab/Model library dialog
        val h7RingContainment = rendererText.contains("allowUpperFloorDecor = renderHingeAngleDeg >= 168f")
        val h7DialogTop = sketchfabText.contains("Gravity.TOP") && sketchfabText.contains("ARG_FOLD_RATIO")
        checkRule(
            "HOLO007",
            h7RingContainment && h7DialogTop,
            "Outer stage ring stays on lower screen when folded and Sketchfab dialog anchors in upper half.",
            "Fold-crease containment violation (allowUpperFloorDecor=$h7RingContainment, SketchfabDialogTop=$h7DialogTop)."
        )

        // HOLO008: 1:1 viewport physical dimension recompute & default autoSpin off
        val h8PhysRecompute = rendererText.contains("physicalWidthM = (viewWidthPx / xdpi") &&
            rendererText.contains("physicalHeightM = (viewHeightPx / ydpi")
        val h8AutoSpinOff = Regex("""@Volatile\s+var\s+autoSpin:\s*Boolean\s*=\s*false\b""").containsMatchIn(rendererText)
        checkRule(
            "HOLO008",
            h8PhysRecompute && h8AutoSpinOff,
            "onSurfaceChanged recomputes exact physicalWidthM/HeightM and autoSpin defaults to false.",
            "Keep physicalWidthM/HeightM DPI recompute in onSurfaceChanged ($h8PhysRecompute) and autoSpin default false ($h8AutoSpinOff)."
        )

        // HOLO009: GLSL uniform contract between bindCommonPlanarShadowUniforms and shadow shaders
        val bindMatch = Regex("""private fun bindCommonPlanarShadowUniforms[\s\S]*?\n    \}""").find(rendererText)?.value ?: ""
        val boundUniforms = Regex("""glGetUniformLocation\s*\(\s*program\s*,\s*"(u[A-Za-z0-9_]+)"\s*\)""")
            .findAll(bindMatch).map { it.groupValues[1] }.toSet()
        val unskinnedProgramSrc = "$vertShader\n$fragShader"
        val skinnedProgramSrc = "$skinnedVertShader\n$fragShader"
        val missingUniforms = mutableListOf<String>()
        if (boundUniforms.isEmpty()) {
            missingUniforms += "No uniforms parsed from bindCommonPlanarShadowUniforms"
        } else {
            for (u in boundUniforms) {
                val uDecl = Regex("""uniform\s+\w+\s+${Regex.escape(u)}\b""")
                if (!uDecl.containsMatchIn(unskinnedProgramSrc)) missingUniforms += "$u missing in PLANAR_SHADOW_VERT/FRAG"
                if (!uDecl.containsMatchIn(skinnedProgramSrc)) missingUniforms += "$u missing in PLANAR_SHADOW_SKINNED_VERT/FRAG"
            }
        }
        checkRule(
            "HOLO009",
            missingUniforms.isEmpty(),
            "All ${boundUniforms.size} planar shadow uniforms declared in both skinned & unskinned GLSL shaders.",
            "Shadow uniform mismatch: ${missingUniforms.joinToString("; ")}."
        )

        // HOLO010: Predictive low-latency eye tracking, Z-decoupled X/Y projection, & ChromeOS/Fold manifest camera feature tag
        val h10Predict = rendererText.contains("PredictiveEyeFilter.predict(")
        val h10ZDecoupled = eyeTrackerText.contains("nx * tanX * pz") &&
            !eyeTrackerText.contains("nx * tanX * rawZ")
        val h10ManifestCam = Regex("""<uses-feature[^>]*android:name="android\.hardware\.camera"[^>]*android:required="false"[^>]*/>""", RegexOption.DOT_MATCHES_ALL)
            .containsMatchIn(manifestText)
        checkRule(
            "HOLO010",
            h10Predict && h10ZDecoupled && h10ManifestCam,
            "PredictiveEyeFilter lead compensation enabled, Z-decoupled X/Y projection verified, and AndroidManifest declares optional camera feature.",
            "Tracking/manifest invariant failed (predict=$h10Predict, zDecoupledXY=$h10ZDecoupled, manifestUsesFeatureCamera=$h10ManifestCam)."
        )

        passes.forEach { println(it) }
        if (failures.isNotEmpty()) {
            failures.forEach { System.err.println(it) }
            throw GradleException("[HOLO-LINT] FAILED (${failures.size} rule violation(s)). See stderr above and HOLO_LINT_RULES.md.")
        }
        println("[HOLO-LINT] PASSED (${passes.size}/10 rules).")
    }
}
