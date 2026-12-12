package com.pixelfold.holo3d.render

import android.opengl.GLSurfaceView
import android.util.Log
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay

/**
 * Chooses an RGBA8888 + 16-bit+ depth + 8-bit stencil EGLConfig with 4x MSAA
 * (falling back gracefully if stencil or MSAA is unavailable) so tilted off-axis
 * hologram silhouettes and stencil-masked planar shadows render crisply.
 */
class MsaaConfigChooser : GLSurfaceView.EGLConfigChooser {

    override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
        val targets = listOf(4 to 8, 2 to 8, 4 to 0, 2 to 0, 0 to 8, 0 to 0)
        for ((samples, minStencil) in targets) {
            val specList = ArrayList<Int>(18).apply {
                add(EGL10.EGL_RED_SIZE); add(8)
                add(EGL10.EGL_GREEN_SIZE); add(8)
                add(EGL10.EGL_BLUE_SIZE); add(8)
                add(EGL10.EGL_ALPHA_SIZE); add(8)
                add(EGL10.EGL_DEPTH_SIZE); add(16)
                if (minStencil > 0) {
                    add(EGL10.EGL_STENCIL_SIZE); add(minStencil)
                }
                add(EGL10.EGL_RENDERABLE_TYPE); add(EGL_OPENGL_ES2_BIT)
                if (samples > 0) {
                    add(EGL10.EGL_SAMPLE_BUFFERS); add(1)
                    add(EGL10.EGL_SAMPLES); add(samples)
                }
                add(EGL10.EGL_NONE)
            }
            val spec = specList.toIntArray()

            val numConfig = IntArray(1)
            if (!egl.eglChooseConfig(display, spec, null, 0, numConfig)) continue
            val count = numConfig[0]
            if (count <= 0) continue

            val configs = arrayOfNulls<EGLConfig>(count)
            if (!egl.eglChooseConfig(display, spec, configs, count, numConfig)) continue

            for (cfg in configs) {
                if (cfg == null) continue
                val d = findAttr(egl, display, cfg, EGL10.EGL_DEPTH_SIZE)
                val s = findAttr(egl, display, cfg, EGL10.EGL_STENCIL_SIZE)
                val r = findAttr(egl, display, cfg, EGL10.EGL_RED_SIZE)
                val g = findAttr(egl, display, cfg, EGL10.EGL_GREEN_SIZE)
                val b = findAttr(egl, display, cfg, EGL10.EGL_BLUE_SIZE)
                val a = findAttr(egl, display, cfg, EGL10.EGL_ALPHA_SIZE)
                val cfgSamples = findAttr(egl, display, cfg, EGL10.EGL_SAMPLES)
                if (d >= 16 && s >= minStencil && r == 8 && g == 8 && b == 8 && a >= 8) {
                    Log.d("HoloRender", "Selected EGL config: RGBA$r$g$b$a depth=$d stencil=$s samples=$cfgSamples")
                    return cfg
                }
            }
        }
        throw IllegalStateException("No matching RGBA8888 depth EGLConfig found")
    }

    private fun findAttr(egl: EGL10, display: EGLDisplay, config: EGLConfig, attribute: Int): Int {
        val value = IntArray(1)
        return if (egl.eglGetConfigAttrib(display, config, attribute, value)) value[0] else 0
    }

    private companion object {
        const val EGL_OPENGL_ES2_BIT = 4
    }
}
