/*
 * Copyright (C) 2012 The Android Open Source Project
 * Copyright (C) 2018 The Dirty Unicorns Project
 * Copyright (C) 2022 The Potato Open Sauce Project
 * Copyright (C) 2026 crDroid Android Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.server.display;

import static com.android.internal.policy.TransitionAnimation.hasProtectedContent;

import android.app.ActivityManagerInternal;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.BLASTBufferQueue;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManagerInternal;
import android.hardware.display.DisplayManagerInternal.DisplayTransactionListener;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.os.UserHandle;
import android.util.Slog;
import android.view.Display;
import android.view.DisplayInfo;
import android.view.Surface;
import android.view.Surface.OutOfResourcesException;
import android.view.SurfaceControl;
import android.view.SurfaceControl.Transaction;
import android.window.ScreenCaptureInternal;

import com.android.internal.annotations.VisibleForTesting;
import com.android.server.LocalServices;
import com.android.server.display.utils.DebugUtils;
import com.android.server.policy.WindowManagerPolicy;

import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * <p>
 * Animates a screen transition from on to off by applying an effect to a screenshot:
 * a CRT-style ("electron beam") collapse, scale-down, iris close, desaturate-then-fade,
 * shutter close or power-button black hole suction.
 * </p><p>
 * This is the classic KitKat ElectronBeam effect, ported to the same surface and EGL
 * plumbing as {@link ColorFade}: a container layer with a BLAST child for GL rendering,
 * a color layer for {@link #MODE_FADE}, and OpenGL ES 2.0 shaders instead of the
 * fixed-function GLES 1.x pipeline (which is not available on ANGLE-backed devices
 * and cannot be combined with protected contexts on most drivers).
 * </p><p>
 * This component must only be created or accessed by the {@link Looper} thread
 * that belongs to the {@link DisplayPowerController}.
 * </p>
 */
final class ElectronBeam implements ScreenStateAnimator {
    private static final String TAG = "ElectronBeam";

    // To enable these logs, run:
    // 'adb shell setprop persist.log.tag.ElectronBeam DEBUG && adb reboot'
    private static final boolean DEBUG = DebugUtils.isDebuggable(TAG);

    // The layer for the electron beam surface.
    // This is currently hardcoded to be one layer above the boot animation.
    private static final int ELECTRON_BEAM_LAYER = WindowManagerPolicy.COLOR_FADE_LAYER;

    // The relative proportion of the animation to spend performing
    // the horizontal stretch effect.  The remainder is spent performing
    // the vertical stretch effect.
    private static final float HSTRETCH_DURATION = 0.5f;
    private static final float VSTRETCH_DURATION = 1.0f - HSTRETCH_DURATION;

    // The number of frames to draw when preparing the animation so that it will
    // be ready to run smoothly.  We use 3 frames because we are triple-buffered.
    private static final int DEJANK_FRAMES = 3;

    private static final int EGL_GL_COLORSPACE_KHR = 0x309D;
    private static final int EGL_GL_COLORSPACE_DISPLAY_P3_PASSTHROUGH_EXT = 0x3490;
    private static final int EGL_PROTECTED_CONTENT_EXT = 0x32C0;

    // MODE_DESATURATE: colour is fully drained once the level drops below
    // DESATURATE_SATURATION_END, and the fade to black starts below DESATURATE_FADE_START.
    // The two phases overlap slightly so the motion never stalls.
    private static final float DESATURATE_SATURATION_END = 0.35f;
    private static final float DESATURATE_FADE_START = 0.65f;

    // MODE_IRIS: width of the soft edge, as a fraction of the shorter display side.
    private static final float IRIS_FEATHER_FRACTION = 0.03f;

    // MODE_SHUTTER: brightness of the content still visible when the shutters meet.
    private static final float SHUTTER_MIN_BRIGHTNESS = 0.6f;

    // MODE_BLACKHOLE: fallback vertical position of the physical power button from the
    // natural top edge when SystemUI's device dimen is unavailable.
    private static final float DEFAULT_POWER_BUTTON_Y_FRACTION = 0.38f;

    private static final int DEFAULT_ACCENT_COLOR = 0xFFFF6E40;
    private static final float PARTICLE_GRAIN_DIVISOR = 216f;
    private static final float PARTICLE_LIFE = 0.22f;
    private static final float PARTICLE_TILT_UP = 0.75f;
    private static final float PARTICLE_TILT_DOWN = 1.35f;
    private static final float PARTICLE_LIFT = 0.7f;
    private static final int SHATTER_RINGS = 8;
    private static final int SHATTER_SECTORS = 16;
    private static final int SHATTER_STRIDE = 9;
    private static final float PEEL_RADIUS_FRACTION = 0.07f;

    // Shaders are kept inline so the feature does not need new framework raw resources.
    private static final String TEX_VERTEX_SHADER =
            "uniform mat4 u_proj;\n"
            + "uniform mat4 u_tex;\n"
            + "attribute vec2 a_pos;\n"
            + "attribute vec2 a_uv;\n"
            + "varying vec2 v_uv;\n"
            + "void main() {\n"
            + "    v_uv = (u_tex * vec4(a_uv, 0.0, 1.0)).xy;\n"
            + "    gl_Position = u_proj * vec4(a_pos, 0.0, 1.0);\n"
            + "}\n";

    private static final String TEX_FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
            + "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
            + "precision highp float;\n"
            + "#else\n"
            + "precision mediump float;\n"
            + "#endif\n"
            + "uniform samplerExternalOES u_texture;\n"
            + "uniform float u_brightness;\n"
            + "uniform float u_saturation;\n"
            + "uniform vec2 u_iris_center;\n"
            + "uniform float u_iris_radius;\n"   // < 0 disables the iris mask
            + "uniform float u_iris_feather;\n"
            + "varying vec2 v_uv;\n"
            + "void main() {\n"
            + "    vec3 c = texture2D(u_texture, v_uv).rgb;\n"
            + "    float luma = dot(c, vec3(0.2126, 0.7152, 0.0722));\n"
            + "    c = mix(vec3(luma), c, u_saturation);\n"
            + "    float mask = 1.0;\n"
            + "    if (u_iris_radius >= 0.0) {\n"
            + "        float d = distance(gl_FragCoord.xy, u_iris_center);\n"
            + "        mask = 1.0 - smoothstep(u_iris_radius - u_iris_feather,\n"
            + "                u_iris_radius, d);\n"
            + "    }\n"
            + "    gl_FragColor = vec4(c * (u_brightness * mask), 1.0);\n"
            + "}\n";

    private static final String SOLID_VERTEX_SHADER =
            "uniform mat4 u_proj;\n"
            + "attribute vec2 a_pos;\n"
            + "void main() {\n"
            + "    gl_Position = u_proj * vec4(a_pos, 0.0, 1.0);\n"
            + "}\n";

    private static final String SOLID_FRAGMENT_SHADER =
            "precision mediump float;\n"
            + "uniform vec4 u_color;\n"
            + "void main() {\n"
            + "    gl_FragColor = u_color;\n"
            + "}\n";

    // Only the fragment stage declares u_res: a uniform shared by both stages must have the
    // same precision, which fails to link on GPUs without highp fragment support.
    private static final String BLACKHOLE_VERTEX_SHADER =
            "uniform mat4 u_proj;\n"
            + "attribute vec2 a_pos;\n"
            + "varying vec2 v_pos;\n"
            + "void main() {\n"
            + "    v_pos = a_pos;\n"
            + "    gl_Position = u_proj * vec4(a_pos, 0.0, 1.0);\n"
            + "}\n";

    private static final String BLACKHOLE_FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
            + "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
            + "precision highp float;\n"
            + "#else\n"
            + "precision mediump float;\n"
            + "#endif\n"
            + "uniform samplerExternalOES u_texture;\n"
            + "uniform mat4 u_screen_to_tex;\n"
            + "uniform vec2 u_res;\n"
            + "uniform vec2 u_anchor;\n"
            + "uniform float u_min_dim;\n"
            + "uniform float u_max_r;\n"
            + "uniform float u_collapse;\n"
            + "uniform float u_suction;\n"
            + "uniform float u_swirl;\n"
            + "uniform float u_chroma;\n"
            + "uniform float u_horizon;\n"
            + "uniform float u_glow;\n"
            + "uniform float u_feather;\n"
            + "uniform float u_brightness;\n"
            + "varying vec2 v_pos;\n"
            + "vec3 sampleWarped(vec2 qVec) {\n"
            + "    vec2 srcNorm = (u_anchor + qVec * u_min_dim) / u_res;\n"
            + "    vec2 edgeDist = min(srcNorm, 1.0 - srcNorm);\n"
            + "    float minEdge = min(edgeDist.x, edgeDist.y);\n"
            + "    float mask = (u_feather <= 0.0)\n"
            + "            ? step(0.0, minEdge)\n"
            + "            : smoothstep(0.0, u_feather, minEdge);\n"
            + "    vec2 clamped = clamp(srcNorm, 0.0, 1.0);\n"
            + "    vec2 uv = (u_screen_to_tex * vec4(clamped, 0.0, 1.0)).xy;\n"
            + "    return texture2D(u_texture, uv).rgb * mask;\n"
            + "}\n"
            + "void main() {\n"
            + "    if (u_brightness <= 0.0001) {\n"
            + "        gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    vec2 p = (v_pos - u_anchor) / u_min_dim;\n"
            + "    float dist = length(p);\n"
            + "    float rn = dist / u_max_r;\n"
            + "    float invScale = 1.0 / max(1.0 - u_collapse, 0.0001);\n"
            + "    float grav = 1.0 + 1.15 * u_suction * exp(-2.2 * rn);\n"
            + "    vec2 q = p * (invScale * grav);\n"
            + "    float neck = 1.0 + 0.75 * u_suction * exp(-2.0 * abs(p.x));\n"
            + "    q.y *= neck;\n"
            + "    float angle = u_swirl * exp(-1.6 * rn);\n"
            + "    float ca = cos(angle);\n"
            + "    float sa = sin(angle);\n"
            + "    q = vec2(q.x * ca - q.y * sa, q.x * sa + q.y * ca);\n"
            + "    vec3 c;\n"
            + "    if (u_chroma > 0.0001) {\n"
            + "        c.r = sampleWarped(q * (1.0 - u_chroma)).r;\n"
            + "        c.g = sampleWarped(q).g;\n"
            + "        c.b = sampleWarped(q * (1.0 + u_chroma)).b;\n"
            + "    } else {\n"
            + "        c = sampleWarped(q);\n"
            + "    }\n"
            + "    float horizon = (u_horizon <= 0.0) ? 1.0 : smoothstep(0.0, u_horizon, dist);\n"
            + "    c *= horizon * u_brightness;\n"
            + "    if (u_glow > 0.0001) {\n"
            + "        float rimDist = (dist - u_horizon * 1.35) / 0.04;\n"
            + "        float rim = exp(-rimDist * rimDist) * u_glow;\n"
            + "        c = min(c + vec3(rim), vec3(1.0));\n"
            + "    }\n"
            + "    gl_FragColor = vec4(c, 1.0);\n"
            + "}\n";

    private static final String FRAGMENT_PRECISION =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
            + "precision highp float;\n"
            + "#else\n"
            + "precision mediump float;\n"
            + "#endif\n";

    private static final String NOISE_GLSL =
            "float hash12(vec2 p) {\n"
            + "    vec3 p3 = fract(vec3(p.xyx) * 0.1031);\n"
            + "    p3 += dot(p3, p3.yzx + 33.33);\n"
            + "    return fract((p3.x + p3.y) * p3.z);\n"
            + "}\n"
            + "float vnoise(vec2 p) {\n"
            + "    vec2 i = floor(p);\n"
            + "    vec2 f = fract(p);\n"
            + "    vec2 u = f * f * (3.0 - 2.0 * f);\n"
            + "    float a = hash12(i);\n"
            + "    float b = hash12(i + vec2(1.0, 0.0));\n"
            + "    float c = hash12(i + vec2(0.0, 1.0));\n"
            + "    float d = hash12(i + vec2(1.0, 1.0));\n"
            + "    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);\n"
            + "}\n"
            + "float fbm(vec2 p) {\n"
            + "    float v = 0.0;\n"
            + "    float a = 0.5;\n"
            + "    for (int i = 0; i < 4; i++) {\n"
            + "        v += a * vnoise(p);\n"
            + "        p = p * 2.03 + vec2(17.1, 9.7);\n"
            + "        a *= 0.5;\n"
            + "    }\n"
            + "    return v / 0.9375;\n"
            + "}\n";

    private static final String BURN_FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
            + FRAGMENT_PRECISION
            + "uniform samplerExternalOES u_texture;\n"
            + "uniform mat4 u_screen_to_tex;\n"
            + "uniform vec2 u_res;\n"
            + "uniform vec2 u_anchor;\n"
            + "uniform float u_min_dim;\n"
            + "uniform float u_max_r;\n"
            + "uniform float u_front;\n"
            + "uniform float u_time;\n"
            + "uniform vec3 u_accent;\n"
            + "uniform float u_brightness;\n"
            + "varying vec2 v_pos;\n"
            + NOISE_GLSL
            + "void main() {\n"
            + "    if (u_brightness <= 0.0001) {\n"
            + "        gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    float d = length(v_pos - u_anchor) / (u_min_dim * u_max_r);\n"
            + "    if (u_front - d > 0.5) {\n"
            + "        gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    vec2 srcNorm = v_pos / u_res;\n"
            + "    if (u_front - d < -0.27) {\n"
            + "        vec2 uv = (u_screen_to_tex * vec4(srcNorm, 0.0, 1.0)).xy;\n"
            + "        gl_FragColor = vec4(texture2D(u_texture, uv).rgb * u_brightness, 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    vec2 np = v_pos / u_min_dim;\n"
            + "    float n = fbm(np * 4.0);\n"
            + "    float fine = vnoise(np * 26.0);\n"
            + "    float s = d + (n - 0.5) * 0.24 + (fine - 0.5) * 0.05;\n"
            + "    float e = u_front - s;\n"
            + "    vec3 c;\n"
            + "    if (e < 0.0) {\n"
            + "        float heat = smoothstep(-0.12, 0.0, e);\n"
            + "        if (heat > 0.0) {\n"
            + "            vec2 warp = (vec2(vnoise(np * 18.0 + vec2(0.0, u_time * 3.0)),\n"
            + "                    vnoise(np * 18.0 + vec2(7.3, -u_time * 3.0))) - 0.5)\n"
            + "                    * (0.006 * heat);\n"
            + "            srcNorm = clamp(srcNorm + warp, 0.0, 1.0);\n"
            + "        }\n"
            + "        vec2 uv = (u_screen_to_tex * vec4(srcNorm, 0.0, 1.0)).xy;\n"
            + "        c = texture2D(u_texture, uv).rgb;\n"
            + "        c = mix(c, c * 0.55 + u_accent * 0.12, heat * 0.7);\n"
            + "        c *= 1.0 - 0.85 * smoothstep(-0.035, -0.004, e);\n"
            + "        c += u_accent * (exp(e / 0.006) * 0.9);\n"
            + "    } else {\n"
            + "        float rim = exp(-e / 0.010);\n"
            + "        float glow = exp(-e / 0.045) * 0.55;\n"
            + "        float flick = 0.65 + 0.7 * vnoise(np * 30.0 + vec2(0.0, u_time * 8.0));\n"
            + "        c = u_accent * ((rim * 1.3 + glow) * flick);\n"
            + "        c = mix(c, vec3(1.0, 0.96, 0.88),\n"
            + "                clamp(rim * flick - 0.6, 0.0, 1.0) * 0.8);\n"
            + "        vec2 cg = np * 60.0;\n"
            + "        vec2 cell = floor(cg);\n"
            + "        float h = hash12(cell);\n"
            + "        if (h > 0.965) {\n"
            + "            float spark = smoothstep(0.38, 0.08, length(fract(cg) - 0.5));\n"
            + "            float life = 1.0\n"
            + "                    - smoothstep(0.0, 0.12 + 0.2 * hash12(cell + 3.1), e);\n"
            + "            float tw = 0.6 + 0.4 * sin(u_time * 40.0 + h * 90.0);\n"
            + "            c += u_accent * (spark * life * tw * 1.6);\n"
            + "        }\n"
            + "    }\n"
            + "    gl_FragColor = vec4(min(c, vec3(1.0)) * u_brightness, 1.0);\n"
            + "}\n";

    private static final String PARTICLE_RELEASE_GLSL =
            "uniform vec2 u_anchor;\n"
            + "uniform vec2 u_tilt;\n"
            + "uniform float u_s_range;\n"
            + "uniform float u_grain;\n"
            + "uniform float u_min_dim;\n"
            + "uniform float u_t;\n"
            + NOISE_GLSL
            + "float releaseTime(vec2 cell) {\n"
            + "    vec2 center = (cell + 0.5) * u_grain;\n"
            + "    vec2 dv = center - u_anchor;\n"
            + "    dv.y *= (dv.y > 0.0) ? u_tilt.x : u_tilt.y;\n"
            + "    float s = clamp(length(dv) / u_s_range, 0.0, 1.0);\n"
            + "    float ragged = vnoise(center / (u_min_dim * 0.07));\n"
            + "    return 0.01 + s * 0.62 + (hash12(cell) * 0.6 + ragged * 0.4) * 0.15;\n"
            + "}\n";

    private static final String PARTICLE_FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
            + FRAGMENT_PRECISION
            + "uniform samplerExternalOES u_texture;\n"
            + "uniform mat4 u_screen_to_tex;\n"
            + "uniform vec2 u_res;\n"
            + "uniform float u_brightness;\n"
            + "varying vec2 v_pos;\n"
            + PARTICLE_RELEASE_GLSL
            + "void main() {\n"
            + "    vec2 cell = floor(v_pos / u_grain);\n"
            + "    float rel = releaseTime(cell);\n"
            + "    if (u_brightness <= 0.0001 || u_t >= rel) {\n"
            + "        gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    vec2 uv = (u_screen_to_tex * vec4(v_pos / u_res, 0.0, 1.0)).xy;\n"
            + "    vec3 c = texture2D(u_texture, uv).rgb;\n"
            + "    float pre = smoothstep(rel - 0.07, rel, u_t) * smoothstep(0.0, 0.02, u_t);\n"
            + "    float luma = dot(c, vec3(0.2126, 0.7152, 0.0722));\n"
            + "    float spark = step(0.55, hash12(cell + 5.7));\n"
            + "    c = mix(c, vec3(luma) * 1.3 + 0.1 * spark, pre * 0.55);\n"
            + "    c *= 1.0 - pre * 0.6 * (1.0 - spark);\n"
            + "    gl_FragColor = vec4(min(c, vec3(1.0)) * u_brightness, 1.0);\n"
            + "}\n";

    private static final String GRAIN_VERTEX_SHADER =
            "uniform mat4 u_proj;\n"
            + "uniform mat4 u_screen_to_tex;\n"
            + "uniform vec2 u_res;\n"
            + "uniform float u_life;\n"
            + "uniform vec2 u_wind;\n"
            + "uniform float u_drift;\n"
            + "attribute vec2 a_cell;\n"
            + "varying vec2 v_uv;\n"
            + "varying float v_alpha;\n"
            + "varying float v_lp;\n"
            + PARTICLE_RELEASE_GLSL
            + "void main() {\n"
            + "    float lp = (u_t - releaseTime(a_cell)) / u_life;\n"
            + "    if (lp < 0.0 || lp >= 1.0) {\n"
            + "        v_uv = vec2(0.0);\n"
            + "        v_alpha = 0.0;\n"
            + "        v_lp = 0.0;\n"
            + "        gl_PointSize = 1.0;\n"
            + "        gl_Position = vec4(-2.0, -2.0, 0.0, 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    vec2 center = (a_cell + 0.5) * u_grain;\n"
            + "    float r1 = hash12(a_cell + 19.19);\n"
            + "    float r2 = hash12(a_cell + 73.31);\n"
            + "    vec2 away = center - u_anchor;\n"
            + "    vec2 base = normalize(away / max(length(away), 1.0) + u_wind);\n"
            + "    float ang = (r1 - 0.5) * 1.1;\n"
            + "    float ca = cos(ang);\n"
            + "    float sa = sin(ang);\n"
            + "    vec2 dir = vec2(base.x * ca - base.y * sa, base.x * sa + base.y * ca);\n"
            + "    float travel = u_drift * (0.35 + 0.9 * r2) * lp * (0.3 + 0.7 * lp);\n"
            + "    float wobble = sin(lp * 9.0 + r1 * 6.2832) * u_grain * 1.5 * lp;\n"
            + "    vec2 pos = center + dir * travel + vec2(-dir.y, dir.x) * wobble;\n"
            + "    v_uv = (u_screen_to_tex * vec4(center / u_res, 0.0, 1.0)).xy;\n"
            + "    v_alpha = pow(1.0 - lp, 0.9);\n"
            + "    v_lp = lp;\n"
            + "    gl_PointSize = max(1.0, u_grain * mix(1.0, 0.5, lp));\n"
            + "    gl_Position = u_proj * vec4(pos, 0.0, 1.0);\n"
            + "}\n";

    private static final String GRAIN_FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
            + FRAGMENT_PRECISION
            + "uniform samplerExternalOES u_texture;\n"
            + "uniform float u_brightness;\n"
            + "varying vec2 v_uv;\n"
            + "varying float v_alpha;\n"
            + "varying float v_lp;\n"
            + "void main() {\n"
            + "    vec3 c = texture2D(u_texture, v_uv).rgb;\n"
            + "    float luma = dot(c, vec3(0.2126, 0.7152, 0.0722));\n"
            + "    c = mix(c, vec3(luma) * 1.3 + 0.12, 0.4 + 0.4 * v_lp);\n"
            + "    float a = v_alpha * u_brightness;\n"
            + "    gl_FragColor = vec4(min(c, vec3(1.0)) * a, a);\n"
            + "}\n";

    private static final String FX_HEADER =
            "#extension GL_OES_EGL_image_external : require\n"
            + FRAGMENT_PRECISION
            + "uniform samplerExternalOES u_texture;\n"
            + "uniform mat4 u_screen_to_tex;\n"
            + "uniform vec2 u_res;\n"
            + "uniform vec2 u_anchor;\n"
            + "uniform float u_min_dim;\n"
            + "uniform float u_max_r;\n"
            + "uniform float u_t;\n"
            + "uniform vec3 u_accent;\n"
            + "uniform vec2 u_corner;\n"
            + "uniform vec2 u_dir;\n"
            + "uniform float u_front;\n"
            + "uniform float u_radius;\n"
            + "varying vec2 v_pos;\n"
            + NOISE_GLSL
            + "vec3 tex(vec2 pos) {\n"
            + "    vec2 n = clamp(pos / u_res, 0.0, 1.0);\n"
            + "    return texture2D(u_texture, (u_screen_to_tex * vec4(n, 0.0, 1.0)).xy).rgb;\n"
            + "}\n"
            + "float radialAt(vec2 pos) {\n"
            + "    return clamp(length(pos - u_anchor) / (u_min_dim * u_max_r), 0.0, 1.0);\n"
            + "}\n"
            + "float luma(vec3 c) {\n"
            + "    return dot(c, vec3(0.2126, 0.7152, 0.0722));\n"
            + "}\n";

    private static final String NEON_FRAGMENT_SHADER =
            FX_HEADER
            + "void main() {\n"
            + "    vec3 c = tex(v_pos);\n"
            + "    float lt = clamp((u_t - radialAt(v_pos) * 0.35) / 0.65, 0.0, 1.0);\n"
            + "    if (lt <= 0.0) {\n"
            + "        gl_FragColor = vec4(c, 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    if (lt >= 1.0) {\n"
            + "        gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    float k = max(1.5, u_min_dim / 540.0);\n"
            + "    float s00 = luma(tex(v_pos + vec2(-k, -k)));\n"
            + "    float s10 = luma(tex(v_pos + vec2(0.0, -k)));\n"
            + "    float s20 = luma(tex(v_pos + vec2(k, -k)));\n"
            + "    float s01 = luma(tex(v_pos + vec2(-k, 0.0)));\n"
            + "    float s21 = luma(tex(v_pos + vec2(k, 0.0)));\n"
            + "    float s02 = luma(tex(v_pos + vec2(-k, k)));\n"
            + "    float s12 = luma(tex(v_pos + vec2(0.0, k)));\n"
            + "    float s22 = luma(tex(v_pos + vec2(k, k)));\n"
            + "    float gx = (s20 + 2.0 * s21 + s22) - (s00 + 2.0 * s01 + s02);\n"
            + "    float gy = (s02 + 2.0 * s12 + s22) - (s00 + 2.0 * s10 + s20);\n"
            + "    float edge = clamp(length(vec2(gx, gy)) * 1.6, 0.0, 1.0);\n"
            + "    float fill = 1.0 - smoothstep(0.0, 0.4, lt);\n"
            + "    float glow = smoothstep(0.0, 0.25, lt) * (1.0 - smoothstep(0.55, 1.0, lt));\n"
            + "    float flick = 0.85 + 0.15 * sin(u_t * 90.0 + v_pos.y * 0.05);\n"
            + "    vec3 col = c * fill + u_accent * (edge * glow * 1.6 * flick)\n"
            + "            + vec3(edge * edge * edge * glow * 0.6);\n"
            + "    gl_FragColor = vec4(min(col, vec3(1.0)), 1.0);\n"
            + "}\n";

    private static final String HALFTONE_FRAGMENT_SHADER =
            FX_HEADER
            + "void main() {\n"
            + "    vec3 c = tex(v_pos);\n"
            + "    if (u_t <= 0.0) {\n"
            + "        gl_FragColor = vec4(c, 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    float g = max(6.0, u_min_dim / 46.0);\n"
            + "    vec2 q = vec2(0.8660254 * v_pos.x + 0.5 * v_pos.y,\n"
            + "            -0.5 * v_pos.x + 0.8660254 * v_pos.y) / g;\n"
            + "    vec2 cell = floor(q) + 0.5;\n"
            + "    vec2 center = vec2(0.8660254 * cell.x - 0.5 * cell.y,\n"
            + "            0.5 * cell.x + 0.8660254 * cell.y) * g;\n"
            + "    float lt = clamp((u_t - radialAt(center) * 0.4) / 0.6, 0.0, 1.0);\n"
            + "    if (lt <= 0.0) {\n"
            + "        gl_FragColor = vec4(c, 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    if (lt >= 1.0) {\n"
            + "        gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    vec3 cc = tex(center);\n"
            + "    float l = luma(cc);\n"
            + "    float radius = (0.15 + 0.85 * sqrt(l)) * 0.62\n"
            + "            * (1.0 - smoothstep(0.35, 1.0, lt));\n"
            + "    float aa = 1.2 / g;\n"
            + "    float dist = length(fract(q) - 0.5);\n"
            + "    float mask = 1.0 - smoothstep(radius - aa, radius + aa, dist);\n"
            + "    vec3 ink = mix(cc, u_accent * (0.35 + 0.9 * l), 0.55)\n"
            + "            * (mask * (1.0 - smoothstep(0.85, 1.0, lt)));\n"
            + "    vec3 col = mix(c, min(ink, vec3(1.0)), smoothstep(0.0, 0.3, lt));\n"
            + "    gl_FragColor = vec4(col, 1.0);\n"
            + "}\n";

    private static final String FLASH_FRAGMENT_SHADER =
            FX_HEADER
            + "void main() {\n"
            + "    vec3 c = tex(v_pos);\n"
            + "    if (u_t <= 0.0) {\n"
            + "        gl_FragColor = vec4(c, 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    float lt = clamp((u_t - radialAt(v_pos) * 0.3) / 0.7, 0.0, 1.0);\n"
            + "    float expo = smoothstep(0.0, 0.4, lt);\n"
            + "    vec3 col = 1.0 - pow(max(1.0 - c, vec3(0.0)), vec3(1.0 + 7.0 * expo));\n"
            + "    col = mix(col, vec3(1.0), expo * expo);\n"
            + "    col = mix(col, u_accent, smoothstep(0.4, 0.7, lt));\n"
            + "    float r = length(v_pos - u_anchor) / u_min_dim;\n"
            + "    float pop = sin(clamp(u_t / 0.6, 0.0, 1.0) * 3.14159265);\n"
            + "    col += u_accent * (exp(-r * 3.0) * pop * 0.5);\n"
            + "    col *= 1.0 - smoothstep(0.55, 1.0, lt);\n"
            + "    gl_FragColor = vec4(min(col, vec3(1.0)), 1.0);\n"
            + "}\n";

    private static final String THERMAL_FRAGMENT_SHADER =
            FX_HEADER
            + "vec3 thermal(float h) {\n"
            + "    vec3 a = mix(vec3(0.0), vec3(0.32, 0.0, 0.45), smoothstep(0.0, 0.2, h));\n"
            + "    a = mix(a, vec3(0.85, 0.05, 0.25), smoothstep(0.2, 0.45, h));\n"
            + "    a = mix(a, vec3(1.0, 0.5, 0.0), smoothstep(0.45, 0.7, h));\n"
            + "    a = mix(a, vec3(1.0, 0.92, 0.3), smoothstep(0.7, 0.88, h));\n"
            + "    return mix(a, vec3(1.0), smoothstep(0.88, 1.0, h));\n"
            + "}\n"
            + "void main() {\n"
            + "    vec3 c = tex(v_pos);\n"
            + "    float lt = clamp((u_t - radialAt(v_pos) * 0.3) / 0.7, 0.0, 1.0);\n"
            + "    if (lt <= 0.0) {\n"
            + "        gl_FragColor = vec4(c, 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    if (lt >= 1.0) {\n"
            + "        gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    float cool = smoothstep(0.25, 1.0, lt);\n"
            + "    vec2 np = v_pos / (u_min_dim * 0.02) + vec2(0.0, u_t * 6.0);\n"
            + "    float shimmer = (vnoise(np) - 0.5) * 0.06;\n"
            + "    float heat = max((luma(c) * 0.85 + 0.15 + shimmer) * (1.0 - cool), 0.0);\n"
            + "    gl_FragColor = vec4(mix(c, thermal(heat), smoothstep(0.0, 0.3, lt)), 1.0);\n"
            + "}\n";

    private static final String PEEL_FRAGMENT_SHADER =
            FX_HEADER
            + "void main() {\n"
            + "    float s = dot(v_pos - u_corner, u_dir);\n"
            + "    float x = s - u_front;\n"
            + "    float r = u_radius;\n"
            + "    if (x >= r) {\n"
            + "        float shadow = 1.0 - 0.45 * (1.0 - smoothstep(0.0, r * 1.5, x - r));\n"
            + "        gl_FragColor = vec4(tex(v_pos) * shadow, 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    if (x <= -r) {\n"
            + "        gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    float phi = 3.14159265 - asin(clamp(x / r, -1.0, 1.0));\n"
            + "    float u = u_front - r * phi;\n"
            + "    if (u < 0.0) {\n"
            + "        gl_FragColor = vec4(x > 0.0 ? tex(v_pos) * 0.55 : vec3(0.0), 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    vec3 c = tex(v_pos + (u - s) * u_dir);\n"
            + "    float shade = 0.35 + 0.65 * (-cos(phi));\n"
            + "    c = c * shade * 0.9 + u_accent * (0.1 * shade);\n"
            + "    gl_FragColor = vec4(min(c, vec3(1.0)), 1.0);\n"
            + "}\n";

    private static final String RIPPLE_FRAGMENT_SHADER =
            FX_HEADER
            + "void main() {\n"
            + "    vec2 dv = v_pos - u_anchor;\n"
            + "    float r = length(dv);\n"
            + "    float rn = r / (u_min_dim * u_max_r);\n"
            + "    float front = u_t * 1.6;\n"
            + "    if (rn >= front) {\n"
            + "        gl_FragColor = vec4(tex(v_pos), 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    float k = front - rn;\n"
            + "    float sink = 1.0 - smoothstep(0.0, 0.5, k);\n"
            + "    if (sink <= 0.0) {\n"
            + "        gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    vec2 dir = r > 0.0001 ? dv / r : vec2(0.0);\n"
            + "    float amp = u_min_dim * 0.018 * exp(-k * 2.5) * smoothstep(0.0, 0.04, k);\n"
            + "    float ph = rn * 46.0 - u_t * 30.0;\n"
            + "    vec3 c = tex(v_pos + dir * (sin(ph) * amp));\n"
            + "    float spec = pow(max(cos(ph), 0.0), 6.0) * exp(-k * 3.0) * 0.35\n"
            + "            * smoothstep(0.0, 0.04, k);\n"
            + "    c = (c + mix(vec3(1.0), u_accent, 0.5) * spec) * sink;\n"
            + "    gl_FragColor = vec4(min(c, vec3(1.0)), 1.0);\n"
            + "}\n";

    private static final String SHATTER_VERTEX_SHADER =
            "uniform mat4 u_proj;\n"
            + "uniform vec2 u_anchor;\n"
            + "uniform float u_min_dim;\n"
            + "uniform float u_max_r;\n"
            + "uniform float u_t;\n"
            + "attribute vec2 a_pos;\n"
            + "attribute vec2 a_center;\n"
            + "attribute vec2 a_rand;\n"
            + "attribute vec3 a_edge;\n"
            + "varying vec2 v_src;\n"
            + "varying vec3 v_edge;\n"
            + "varying float v_shade;\n"
            + "varying float v_crack;\n"
            + "void main() {\n"
            + "    float d = length(a_center - u_anchor) / (u_min_dim * u_max_r);\n"
            + "    d = clamp(d, 0.0, 1.0);\n"
            + "    float lp = clamp((u_t - (0.12 + d * 0.38 + a_rand.x * 0.1)) / 0.4, 0.0, 1.0);\n"
            + "    float ang = (a_rand.y - 0.5) * 3.0 * lp * lp;\n"
            + "    float ca = cos(ang);\n"
            + "    float sa = sin(ang);\n"
            + "    vec2 off = a_pos - a_center;\n"
            + "    off = vec2(off.x * ca - off.y * sa, off.x * sa + off.y * ca)\n"
            + "            * (1.0 - 0.55 * lp);\n"
            + "    vec2 away = a_center - u_anchor;\n"
            + "    float al = length(away);\n"
            + "    vec2 push = al > 0.001 ? away / al : vec2(0.0);\n"
            + "    vec2 pos = a_center + off\n"
            + "            + push * (u_min_dim * (0.03 + 0.12 * a_rand.y) * lp);\n"
            + "    v_src = a_pos;\n"
            + "    v_edge = a_edge;\n"
            + "    v_shade = (1.0 - lp) * (1.0 - 0.25 * lp);\n"
            + "    v_crack = smoothstep(d * 0.35, d * 0.35 + 0.1, u_t) * (1.0 - lp);\n"
            + "    gl_Position = u_proj * vec4(pos, 0.0, 1.0);\n"
            + "}\n";

    private static final String SHATTER_FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
            + FRAGMENT_PRECISION
            + "uniform samplerExternalOES u_texture;\n"
            + "uniform mat4 u_screen_to_tex;\n"
            + "uniform vec2 u_res;\n"
            + "uniform vec3 u_accent;\n"
            + "varying vec2 v_src;\n"
            + "varying vec3 v_edge;\n"
            + "varying float v_shade;\n"
            + "varying float v_crack;\n"
            + "void main() {\n"
            + "    vec2 n = clamp(v_src / u_res, 0.0, 1.0);\n"
            + "    vec3 c = texture2D(u_texture, (u_screen_to_tex * vec4(n, 0.0, 1.0)).xy).rgb;\n"
            + "    c *= v_shade;\n"
            + "    if (v_crack > 0.0) {\n"
            + "        float e = min(min(v_edge.x, v_edge.y), v_edge.z);\n"
            + "        float line = (1.0 - smoothstep(0.6, 1.8, e)) * v_crack;\n"
            + "        float glint = (1.0 - smoothstep(1.8, 6.0, e)) * v_crack * 0.25;\n"
            + "        c += vec3(line * 0.85) + u_accent * glint;\n"
            + "    }\n"
            + "    gl_FragColor = vec4(min(c, vec3(1.0)), 1.0);\n"
            + "}\n";

    private final int mDisplayId;

    // Set to true when the animation context has been fully prepared.
    private boolean mPrepared;
    private boolean mCreatedResources;
    private int mMode;

    private final DisplayManagerInternal mDisplayManagerInternal;
    private int mDisplayLayerStack; // layer stack associated with primary display
    private int mDisplayWidth;      // real width, not rotated
    private int mDisplayHeight;     // real height, not rotated
    // True when the display is rotated by 90/270 degrees, so the "user vertical" axis
    // is the natural horizontal one. Keeps the CRT line horizontal from the user's view.
    private boolean mSwapAxes;
    private SurfaceControl mSurfaceControl;
    private Surface mSurface;
    private SurfaceControl mBLASTSurfaceControl;
    private BLASTBufferQueue mBLASTBufferQueue;
    private NaturalSurfaceLayout mSurfaceLayout;
    private EGLDisplay mEglDisplay;
    private EGLConfig mEglConfig;
    private EGLContext mEglContext;
    private EGLSurface mEglSurface;
    private boolean mSurfaceVisible;
    private float mSurfaceAlpha;
    private boolean mLastWasWideColor;
    private boolean mLastWasProtectedContent;

    // Texture names.  We only use one texture, which contains the screenshot.
    private final int[] mTexNames = new int[1];
    private boolean mTexNamesGenerated;
    private final float[] mTexMatrix = new float[16];
    private final float[] mScreenToTexMatrix = new float[16];
    private final float[] mScreenRotMatrix = new float[16];
    private final float[] mProjMatrix = new float[16];

    // Cached physical power button Y in natural OpenGL surface coordinates (bottom-up).
    private float mPowerButtonY = -1f;
    private int mCachedPowerButtonDisplayHeight = -1;

    // Textured program.
    private int mTexProgram;
    private int mTexPosLoc, mTexUvLoc, mTexProjLoc, mTexMatrixLoc, mTexUnitLoc, mBrightnessLoc;
    private int mSaturationLoc, mIrisCenterLoc, mIrisRadiusLoc, mIrisFeatherLoc;

    // Solid colour program.
    private int mSolidProgram;
    private int mSolidPosLoc, mSolidProjLoc, mSolidColorLoc;

    // Power-button black hole program.
    private int mBlackholeProgram;
    private int mBhPosLoc, mBhProjLoc, mBhResLoc, mBhScreenToTexLoc, mBhTexUnitLoc;
    private int mBhAnchorLoc, mBhMinDimLoc, mBhMaxRLoc, mBhCollapseLoc, mBhSuctionLoc;
    private int mBhSwirlLoc, mBhChromaLoc, mBhHorizonLoc, mBhGlowLoc, mBhFeatherLoc;
    private int mBhBrightnessLoc;

    private int mBurnProgram;
    private int mBurnPosLoc, mBurnProjLoc, mBurnResLoc, mBurnScreenToTexLoc, mBurnTexUnitLoc;
    private int mBurnAnchorLoc, mBurnMinDimLoc, mBurnMaxRLoc, mBurnFrontLoc, mBurnTimeLoc;
    private int mBurnAccentLoc, mBurnBrightnessLoc;
    private int mAccentColor = DEFAULT_ACCENT_COLOR;

    private int mParticleProgram;
    private int mPtPosLoc, mPtProjLoc, mPtResLoc, mPtScreenToTexLoc, mPtTexUnitLoc;
    private int mPtAnchorLoc, mPtTiltLoc, mPtSRangeLoc, mPtGrainLoc, mPtMinDimLoc;
    private int mPtTLoc, mPtBrightnessLoc;
    private int mGrainProgram;
    private int mGrCellLoc, mGrProjLoc, mGrResLoc, mGrScreenToTexLoc, mGrTexUnitLoc;
    private int mGrAnchorLoc, mGrTiltLoc, mGrSRangeLoc, mGrGrainLoc, mGrMinDimLoc;
    private int mGrTLoc, mGrLifeLoc, mGrWindLoc, mGrDriftLoc, mGrBrightnessLoc;
    private final int[] mGrainVbo = new int[1];
    private int mGrainCount;
    private float mGrainSize;
    // Grain cell positions only depend on the display size, so keep them across prepares.
    private FloatBuffer mGrainCells;
    private int mGrainCols, mGrainRows;

    private int mFxProgram;
    private int mFxPosLoc, mFxProjLoc, mFxResLoc, mFxScreenToTexLoc, mFxTexUnitLoc;
    private int mFxAnchorLoc, mFxMinDimLoc, mFxMaxRLoc, mFxTLoc, mFxAccentLoc;
    private int mFxCornerLoc, mFxDirLoc, mFxFrontLoc, mFxRadiusLoc;

    private int mShatterProgram;
    private int mShPosLoc, mShCenterLoc, mShRandLoc, mShEdgeLoc, mShProjLoc, mShResLoc;
    private int mShScreenToTexLoc, mShTexUnitLoc, mShAnchorLoc, mShMinDimLoc, mShMaxRLoc;
    private int mShTLoc, mShAccentLoc;
    private final int[] mShatterVbo = new int[1];
    private int mShatterVertexCount;

    // Vertex and corresponding texture coordinates.
    // We have 4 2D vertices, so 8 elements.  The vertices form a quad.
    private final FloatBuffer mVertexBuffer = createNativeFloatBuffer(8);
    private final FloatBuffer mTexCoordBuffer = createNativeFloatBuffer(8);

    private final Transaction mTransaction = new Transaction();

    public ElectronBeam(int displayId) {
        this(displayId, LocalServices.getService(DisplayManagerInternal.class));
    }

    @VisibleForTesting
    ElectronBeam(int displayId, DisplayManagerInternal displayManagerInternal) {
        mDisplayId = displayId;
        mDisplayManagerInternal = displayManagerInternal;
    }

    /**
     * Warms up the electron beam in preparation for turning on or off.
     * This method prepares a GL context, and captures a screen shot.
     *
     * @param mode The desired mode for the upcoming animation.
     * @return True if the electron beam is ready, false if it is uncontrollable.
     */
    @Override
    public boolean prepare(Context context, int mode) {
        if (DEBUG) {
            Slog.d(TAG, "prepare: mode=" + mode);
        }

        mMode = mode;

        DisplayInfo displayInfo = mDisplayManagerInternal.getDisplayInfo(mDisplayId);
        if (displayInfo == null) {
            // displayInfo can be null if the associated display has been removed. There
            // is a delay between the display being removed and ElectronBeam being dismissed.
            return false;
        }

        // Get the display size and layer stack.
        // This is not expected to change while the electron beam surface is showing.
        mDisplayLayerStack = displayInfo.layerStack;
        mDisplayWidth = displayInfo.getNaturalWidth();
        mDisplayHeight = displayInfo.getNaturalHeight();
        mSwapAxes = displayInfo.rotation == Surface.ROTATION_90
                || displayInfo.rotation == Surface.ROTATION_270;
        if (usesPowerButtonAnchor(mMode)) {
            resolvePowerButtonY(context, displayInfo);
        }
        if (usesAccentColor(mMode)) {
            mAccentColor = resolveAccentColor(context);
        }

        final boolean isWideColor = displayInfo.colorMode == Display.COLOR_MODE_DISPLAY_P3;
        // Set mPrepared here so if initialization fails, resources can be cleaned up.
        mPrepared = true;

        final ScreenCaptureInternal.ScreenshotHardwareBuffer hardwareBuffer = captureScreen();
        if (hardwareBuffer == null) {
            dismiss();
            return false;
        }

        final boolean isProtected = hasProtectedContent(hardwareBuffer.getHardwareBuffer());
        if (!createSurfaceControl(hardwareBuffer.containsSecureLayers())) {
            dismiss();
            return false;
        }

        // A surface left over from a previous MODE_FADE transition is a colour layer with
        // no BLAST child, so it cannot host GL rendering. Rather than tearing down the black
        // cover (which could leak a frame of content), degrade this transition to a fade.
        if (mMode != MODE_FADE && mBLASTSurfaceControl == null) {
            Slog.w(TAG, "Existing surface is a color layer, falling back to MODE_FADE");
            mMode = MODE_FADE;
        }

        // MODE_FADE use ColorLayer to implement.
        if (mMode == MODE_FADE) {
            return true;
        }

        // Don't stack GL objects if a previous GL transition was never dismissed.
        if (mCreatedResources) {
            dismissResources();
        }

        if (!(createEglContext(isProtected) && createEglSurface(isProtected, isWideColor)
                && setScreenshotTextureAndSetViewport(hardwareBuffer, displayInfo.rotation))) {
            dismiss();
            return false;
        }

        // Init GL
        if (!attachEglContext()) {
            dismiss();
            return false;
        }
        boolean glOk;
        try {
            glOk = initGLShaders() && !checkGlErrors("prepare");
        } finally {
            detachEglContext();
        }
        if (!glOk) {
            dismiss();
            return false;
        }

        // Done.
        mCreatedResources = true;
        mLastWasProtectedContent = isProtected;
        mLastWasWideColor = isWideColor;

        // Dejanking optimization.
        // Some GL drivers can introduce a lot of lag in the first few frames as they
        // initialize their state and allocate graphics buffers for rendering.
        // Work around this problem by rendering the first frame of the animation a few
        // times.  The rest of the animation should run smoothly thereafter.
        // The frames we draw here aren't visible because we are essentially just
        // painting the screenshot as-is.
        // Every GL mode except MODE_WARM_UP is a screen-off effect whose first frame
        // (level 1.0) is the unmodified screenshot.
        if (mMode != MODE_WARM_UP) {
            for (int i = 0; i < DEJANK_FRAMES; i++) {
                draw(1.0f);
            }
        }
        return true;
    }

    private static int loadShader(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        if (shader == 0) {
            Slog.e(TAG, "glCreateShader failed for type " + type);
            return 0;
        }
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);

        int[] compiled = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0);
        if (compiled[0] == 0) {
            Slog.e(TAG, "Could not compile shader " + shader + ", " + type + ":");
            Slog.e(TAG, GLES20.glGetShaderInfoLog(shader));
            GLES20.glDeleteShader(shader);
            shader = 0;
        }
        return shader;
    }

    private static int createProgram(String vertexSource, String fragmentSource) {
        final int vshader = loadShader(GLES20.GL_VERTEX_SHADER, vertexSource);
        final int fshader = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource);
        if (vshader == 0 || fshader == 0) {
            if (vshader != 0) GLES20.glDeleteShader(vshader);
            if (fshader != 0) GLES20.glDeleteShader(fshader);
            return 0;
        }

        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vshader);
        GLES20.glAttachShader(program, fshader);
        GLES20.glLinkProgram(program);
        // Flag shaders for deletion; they are freed together with the program.
        GLES20.glDeleteShader(vshader);
        GLES20.glDeleteShader(fshader);

        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        if (linked[0] == 0) {
            Slog.e(TAG, "Could not link program: " + GLES20.glGetProgramInfoLog(program));
            GLES20.glDeleteProgram(program);
            program = 0;
        }
        return program;
    }

    private boolean initGLShaders() {
        if (mMode == MODE_BLACKHOLE) {
            mBlackholeProgram = createProgram(BLACKHOLE_VERTEX_SHADER, BLACKHOLE_FRAGMENT_SHADER);
            GLES20.glReleaseShaderCompiler();
            if (mBlackholeProgram == 0) {
                return false;
            }
            mBhPosLoc = GLES20.glGetAttribLocation(mBlackholeProgram, "a_pos");
            mBhProjLoc = GLES20.glGetUniformLocation(mBlackholeProgram, "u_proj");
            mBhResLoc = GLES20.glGetUniformLocation(mBlackholeProgram, "u_res");
            mBhScreenToTexLoc = GLES20.glGetUniformLocation(mBlackholeProgram, "u_screen_to_tex");
            mBhTexUnitLoc = GLES20.glGetUniformLocation(mBlackholeProgram, "u_texture");
            mBhAnchorLoc = GLES20.glGetUniformLocation(mBlackholeProgram, "u_anchor");
            mBhMinDimLoc = GLES20.glGetUniformLocation(mBlackholeProgram, "u_min_dim");
            mBhMaxRLoc = GLES20.glGetUniformLocation(mBlackholeProgram, "u_max_r");
            mBhCollapseLoc = GLES20.glGetUniformLocation(mBlackholeProgram, "u_collapse");
            mBhSuctionLoc = GLES20.glGetUniformLocation(mBlackholeProgram, "u_suction");
            mBhSwirlLoc = GLES20.glGetUniformLocation(mBlackholeProgram, "u_swirl");
            mBhChromaLoc = GLES20.glGetUniformLocation(mBlackholeProgram, "u_chroma");
            mBhHorizonLoc = GLES20.glGetUniformLocation(mBlackholeProgram, "u_horizon");
            mBhGlowLoc = GLES20.glGetUniformLocation(mBlackholeProgram, "u_glow");
            mBhFeatherLoc = GLES20.glGetUniformLocation(mBlackholeProgram, "u_feather");
            mBhBrightnessLoc = GLES20.glGetUniformLocation(mBlackholeProgram, "u_brightness");

            GLES20.glUseProgram(mBlackholeProgram);
            GLES20.glUniform1i(mBhTexUnitLoc, 0);
            GLES20.glUseProgram(0);
            return true;
        }

        if (mMode == MODE_BURN) {
            return initBurnShader();
        }
        if (mMode == MODE_PARTICLE) {
            return initParticleShaders();
        }
        if (mMode == MODE_SHATTER) {
            return initShatterShader();
        }
        final String fxShader = fxFragmentShader(mMode);
        if (fxShader != null) {
            return initFxShader(fxShader);
        }

        mTexProgram = createProgram(TEX_VERTEX_SHADER, TEX_FRAGMENT_SHADER);
        mSolidProgram = createProgram(SOLID_VERTEX_SHADER, SOLID_FRAGMENT_SHADER);
        GLES20.glReleaseShaderCompiler();
        if (mTexProgram == 0 || mSolidProgram == 0) {
            return false;
        }

        mTexPosLoc = GLES20.glGetAttribLocation(mTexProgram, "a_pos");
        mTexUvLoc = GLES20.glGetAttribLocation(mTexProgram, "a_uv");
        mTexProjLoc = GLES20.glGetUniformLocation(mTexProgram, "u_proj");
        mTexMatrixLoc = GLES20.glGetUniformLocation(mTexProgram, "u_tex");
        mTexUnitLoc = GLES20.glGetUniformLocation(mTexProgram, "u_texture");
        mBrightnessLoc = GLES20.glGetUniformLocation(mTexProgram, "u_brightness");
        mSaturationLoc = GLES20.glGetUniformLocation(mTexProgram, "u_saturation");
        mIrisCenterLoc = GLES20.glGetUniformLocation(mTexProgram, "u_iris_center");
        mIrisRadiusLoc = GLES20.glGetUniformLocation(mTexProgram, "u_iris_radius");
        mIrisFeatherLoc = GLES20.glGetUniformLocation(mTexProgram, "u_iris_feather");

        mSolidPosLoc = GLES20.glGetAttribLocation(mSolidProgram, "a_pos");
        mSolidProjLoc = GLES20.glGetUniformLocation(mSolidProgram, "u_proj");
        mSolidColorLoc = GLES20.glGetUniformLocation(mSolidProgram, "u_color");

        GLES20.glUseProgram(mTexProgram);
        GLES20.glUniform1i(mTexUnitLoc, 0);
        GLES20.glUseProgram(0);
        return true;
    }

    private boolean initBurnShader() {
        mBurnProgram = createProgram(BLACKHOLE_VERTEX_SHADER, BURN_FRAGMENT_SHADER);
        GLES20.glReleaseShaderCompiler();
        if (mBurnProgram == 0) {
            return false;
        }
        mBurnPosLoc = GLES20.glGetAttribLocation(mBurnProgram, "a_pos");
        mBurnProjLoc = GLES20.glGetUniformLocation(mBurnProgram, "u_proj");
        mBurnResLoc = GLES20.glGetUniformLocation(mBurnProgram, "u_res");
        mBurnScreenToTexLoc = GLES20.glGetUniformLocation(mBurnProgram, "u_screen_to_tex");
        mBurnTexUnitLoc = GLES20.glGetUniformLocation(mBurnProgram, "u_texture");
        mBurnAnchorLoc = GLES20.glGetUniformLocation(mBurnProgram, "u_anchor");
        mBurnMinDimLoc = GLES20.glGetUniformLocation(mBurnProgram, "u_min_dim");
        mBurnMaxRLoc = GLES20.glGetUniformLocation(mBurnProgram, "u_max_r");
        mBurnFrontLoc = GLES20.glGetUniformLocation(mBurnProgram, "u_front");
        mBurnTimeLoc = GLES20.glGetUniformLocation(mBurnProgram, "u_time");
        mBurnAccentLoc = GLES20.glGetUniformLocation(mBurnProgram, "u_accent");
        mBurnBrightnessLoc = GLES20.glGetUniformLocation(mBurnProgram, "u_brightness");

        GLES20.glUseProgram(mBurnProgram);
        GLES20.glUniform1i(mBurnTexUnitLoc, 0);
        GLES20.glUseProgram(0);
        return true;
    }

    private boolean initParticleShaders() {
        mParticleProgram = createProgram(BLACKHOLE_VERTEX_SHADER, PARTICLE_FRAGMENT_SHADER);
        mGrainProgram = createProgram(GRAIN_VERTEX_SHADER, GRAIN_FRAGMENT_SHADER);
        GLES20.glReleaseShaderCompiler();
        if (mParticleProgram == 0 || mGrainProgram == 0) {
            return false;
        }
        mPtPosLoc = GLES20.glGetAttribLocation(mParticleProgram, "a_pos");
        mPtProjLoc = GLES20.glGetUniformLocation(mParticleProgram, "u_proj");
        mPtResLoc = GLES20.glGetUniformLocation(mParticleProgram, "u_res");
        mPtScreenToTexLoc = GLES20.glGetUniformLocation(mParticleProgram, "u_screen_to_tex");
        mPtTexUnitLoc = GLES20.glGetUniformLocation(mParticleProgram, "u_texture");
        mPtAnchorLoc = GLES20.glGetUniformLocation(mParticleProgram, "u_anchor");
        mPtTiltLoc = GLES20.glGetUniformLocation(mParticleProgram, "u_tilt");
        mPtSRangeLoc = GLES20.glGetUniformLocation(mParticleProgram, "u_s_range");
        mPtGrainLoc = GLES20.glGetUniformLocation(mParticleProgram, "u_grain");
        mPtMinDimLoc = GLES20.glGetUniformLocation(mParticleProgram, "u_min_dim");
        mPtTLoc = GLES20.glGetUniformLocation(mParticleProgram, "u_t");
        mPtBrightnessLoc = GLES20.glGetUniformLocation(mParticleProgram, "u_brightness");

        mGrCellLoc = GLES20.glGetAttribLocation(mGrainProgram, "a_cell");
        mGrProjLoc = GLES20.glGetUniformLocation(mGrainProgram, "u_proj");
        mGrResLoc = GLES20.glGetUniformLocation(mGrainProgram, "u_res");
        mGrScreenToTexLoc = GLES20.glGetUniformLocation(mGrainProgram, "u_screen_to_tex");
        mGrTexUnitLoc = GLES20.glGetUniformLocation(mGrainProgram, "u_texture");
        mGrAnchorLoc = GLES20.glGetUniformLocation(mGrainProgram, "u_anchor");
        mGrTiltLoc = GLES20.glGetUniformLocation(mGrainProgram, "u_tilt");
        mGrSRangeLoc = GLES20.glGetUniformLocation(mGrainProgram, "u_s_range");
        mGrGrainLoc = GLES20.glGetUniformLocation(mGrainProgram, "u_grain");
        mGrMinDimLoc = GLES20.glGetUniformLocation(mGrainProgram, "u_min_dim");
        mGrTLoc = GLES20.glGetUniformLocation(mGrainProgram, "u_t");
        mGrLifeLoc = GLES20.glGetUniformLocation(mGrainProgram, "u_life");
        mGrWindLoc = GLES20.glGetUniformLocation(mGrainProgram, "u_wind");
        mGrDriftLoc = GLES20.glGetUniformLocation(mGrainProgram, "u_drift");
        mGrBrightnessLoc = GLES20.glGetUniformLocation(mGrainProgram, "u_brightness");

        GLES20.glUseProgram(mParticleProgram);
        GLES20.glUniform1i(mPtTexUnitLoc, 0);
        GLES20.glUseProgram(mGrainProgram);
        GLES20.glUniform1i(mGrTexUnitLoc, 0);
        GLES20.glUseProgram(0);

        final float minDim = Math.max(1.0f, Math.min(mDisplayWidth, mDisplayHeight));
        mGrainSize = Math.max(2.0f, Math.round(minDim / PARTICLE_GRAIN_DIVISOR));
        final int cols = (int) Math.ceil(mDisplayWidth / mGrainSize);
        final int rows = (int) Math.ceil(mDisplayHeight / mGrainSize);
        if (mGrainCells == null || mGrainCols != cols || mGrainRows != rows) {
            final FloatBuffer cells = createNativeFloatBuffer(cols * rows * 2);
            for (int y = 0; y < rows; y++) {
                for (int x = 0; x < cols; x++) {
                    cells.put(x);
                    cells.put(y);
                }
            }
            mGrainCells = cells;
            mGrainCols = cols;
            mGrainRows = rows;
        }
        mGrainCells.position(0);
        GLES20.glGenBuffers(1, mGrainVbo, 0);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, mGrainVbo[0]);
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, cols * rows * 2 * 4, mGrainCells,
                GLES20.GL_STATIC_DRAW);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        mGrainCount = cols * rows;
        return mGrainVbo[0] != 0;
    }

    private static String fxFragmentShader(int mode) {
        switch (mode) {
            case MODE_NEON:
                return NEON_FRAGMENT_SHADER;
            case MODE_HALFTONE:
                return HALFTONE_FRAGMENT_SHADER;
            case MODE_FLASH:
                return FLASH_FRAGMENT_SHADER;
            case MODE_THERMAL:
                return THERMAL_FRAGMENT_SHADER;
            case MODE_PEEL:
                return PEEL_FRAGMENT_SHADER;
            case MODE_RIPPLE:
                return RIPPLE_FRAGMENT_SHADER;
            default:
                return null;
        }
    }

    private boolean initFxShader(String fragmentShader) {
        mFxProgram = createProgram(BLACKHOLE_VERTEX_SHADER, fragmentShader);
        GLES20.glReleaseShaderCompiler();
        if (mFxProgram == 0) {
            return false;
        }
        mFxPosLoc = GLES20.glGetAttribLocation(mFxProgram, "a_pos");
        mFxProjLoc = GLES20.glGetUniformLocation(mFxProgram, "u_proj");
        mFxResLoc = GLES20.glGetUniformLocation(mFxProgram, "u_res");
        mFxScreenToTexLoc = GLES20.glGetUniformLocation(mFxProgram, "u_screen_to_tex");
        mFxTexUnitLoc = GLES20.glGetUniformLocation(mFxProgram, "u_texture");
        mFxAnchorLoc = GLES20.glGetUniformLocation(mFxProgram, "u_anchor");
        mFxMinDimLoc = GLES20.glGetUniformLocation(mFxProgram, "u_min_dim");
        mFxMaxRLoc = GLES20.glGetUniformLocation(mFxProgram, "u_max_r");
        mFxTLoc = GLES20.glGetUniformLocation(mFxProgram, "u_t");
        mFxAccentLoc = GLES20.glGetUniformLocation(mFxProgram, "u_accent");
        mFxCornerLoc = GLES20.glGetUniformLocation(mFxProgram, "u_corner");
        mFxDirLoc = GLES20.glGetUniformLocation(mFxProgram, "u_dir");
        mFxFrontLoc = GLES20.glGetUniformLocation(mFxProgram, "u_front");
        mFxRadiusLoc = GLES20.glGetUniformLocation(mFxProgram, "u_radius");

        GLES20.glUseProgram(mFxProgram);
        GLES20.glUniform1i(mFxTexUnitLoc, 0);
        GLES20.glUseProgram(0);
        return true;
    }

    private boolean initShatterShader() {
        mShatterProgram = createProgram(SHATTER_VERTEX_SHADER, SHATTER_FRAGMENT_SHADER);
        GLES20.glReleaseShaderCompiler();
        if (mShatterProgram == 0) {
            return false;
        }
        mShPosLoc = GLES20.glGetAttribLocation(mShatterProgram, "a_pos");
        mShCenterLoc = GLES20.glGetAttribLocation(mShatterProgram, "a_center");
        mShRandLoc = GLES20.glGetAttribLocation(mShatterProgram, "a_rand");
        mShEdgeLoc = GLES20.glGetAttribLocation(mShatterProgram, "a_edge");
        mShProjLoc = GLES20.glGetUniformLocation(mShatterProgram, "u_proj");
        mShResLoc = GLES20.glGetUniformLocation(mShatterProgram, "u_res");
        mShScreenToTexLoc = GLES20.glGetUniformLocation(mShatterProgram, "u_screen_to_tex");
        mShTexUnitLoc = GLES20.glGetUniformLocation(mShatterProgram, "u_texture");
        mShAnchorLoc = GLES20.glGetUniformLocation(mShatterProgram, "u_anchor");
        mShMinDimLoc = GLES20.glGetUniformLocation(mShatterProgram, "u_min_dim");
        mShMaxRLoc = GLES20.glGetUniformLocation(mShatterProgram, "u_max_r");
        mShTLoc = GLES20.glGetUniformLocation(mShatterProgram, "u_t");
        mShAccentLoc = GLES20.glGetUniformLocation(mShatterProgram, "u_accent");

        GLES20.glUseProgram(mShatterProgram);
        GLES20.glUniform1i(mShTexUnitLoc, 0);
        GLES20.glUseProgram(0);

        final float anchorY = powerButtonAnchorY();
        final float farthest = (float) Math.hypot(mDisplayWidth,
                Math.max(anchorY, mDisplayHeight - anchorY));
        final FloatBuffer mesh = buildShatterMesh(mDisplayWidth, anchorY, farthest);
        GLES20.glGenBuffers(1, mShatterVbo, 0);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, mShatterVbo[0]);
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, mesh.capacity() * 4, mesh,
                GLES20.GL_STATIC_DRAW);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        mShatterVertexCount = mesh.capacity() / SHATTER_STRIDE;
        return mShatterVbo[0] != 0;
    }

    private static FloatBuffer buildShatterMesh(float cx, float cy, float farthest) {
        final int sectors = SHATTER_SECTORS;
        final int rings = SHATTER_RINGS;
        final float[] vx = new float[(rings + 1) * sectors];
        final float[] vy = new float[(rings + 1) * sectors];
        for (int k = 1; k <= rings; k++) {
            for (int j = 0; j < sectors; j++) {
                final boolean outer = k == rings;
                final float angleJitter = outer ? 0f : (hash01(k, j, 1) - 0.5f) * 0.6f;
                final float radius = outer ? 1.25f * farthest
                        : (float) Math.pow((float) k / rings, 1.6f)
                                * (1f + (hash01(k, j, 2) - 0.5f) * 0.16f) * farthest;
                final double angle = (j + angleJitter) * 2.0 * Math.PI / sectors;
                vx[k * sectors + j] = cx + radius * (float) Math.cos(angle);
                vy[k * sectors + j] = cy + radius * (float) Math.sin(angle);
            }
        }
        final int triangles = sectors * (2 * rings - 1);
        final FloatBuffer mesh = createNativeFloatBuffer(triangles * 3 * SHATTER_STRIDE);
        int shard = 0;
        for (int j = 0; j < sectors; j++) {
            final int b = sectors + j;
            final int c = sectors + (j + 1) % sectors;
            putShard(mesh, cx, cy, vx[b], vy[b], vx[c], vy[c], shard++);
        }
        for (int k = 1; k < rings; k++) {
            for (int j = 0; j < sectors; j++) {
                final int a = k * sectors + j;
                final int b = k * sectors + (j + 1) % sectors;
                final int c = (k + 1) * sectors + (j + 1) % sectors;
                final int d = (k + 1) * sectors + j;
                if (hash01(k, j, 3) < 0.5f) {
                    putShard(mesh, vx[a], vy[a], vx[b], vy[b], vx[c], vy[c], shard++);
                    putShard(mesh, vx[a], vy[a], vx[c], vy[c], vx[d], vy[d], shard++);
                } else {
                    putShard(mesh, vx[a], vy[a], vx[b], vy[b], vx[d], vy[d], shard++);
                    putShard(mesh, vx[b], vy[b], vx[c], vy[c], vx[d], vy[d], shard++);
                }
            }
        }
        mesh.position(0);
        return mesh;
    }

    private static void putShard(FloatBuffer mesh, float ax, float ay, float bx, float by,
            float cx, float cy, int shard) {
        final float mx = (ax + bx + cx) / 3f;
        final float my = (ay + by + cy) / 3f;
        final float r0 = hash01(shard, 7, 4);
        final float r1 = hash01(shard, 11, 5);
        final float area2 = Math.abs((bx - ax) * (cy - ay) - (by - ay) * (cx - ax));
        final float ha = area2 / Math.max((float) Math.hypot(cx - bx, cy - by), 0.001f);
        final float hb = area2 / Math.max((float) Math.hypot(ax - cx, ay - cy), 0.001f);
        final float hc = area2 / Math.max((float) Math.hypot(bx - ax, by - ay), 0.001f);
        mesh.put(ax).put(ay).put(mx).put(my).put(r0).put(r1).put(ha).put(0f).put(0f);
        mesh.put(bx).put(by).put(mx).put(my).put(r0).put(r1).put(0f).put(hb).put(0f);
        mesh.put(cx).put(cy).put(mx).put(my).put(r0).put(r1).put(0f).put(0f).put(hc);
    }

    private static float hash01(int a, int b, int c) {
        int h = a * 73856093 ^ b * 19349663 ^ c * 83492791;
        h ^= h >>> 13;
        h *= 0x5bd1e995;
        h ^= h >>> 15;
        return (h & 0xFFFFFF) / (float) 0x1000000;
    }

    private void destroyGLShaders() {
        if (mTexProgram != 0) {
            GLES20.glDeleteProgram(mTexProgram);
            mTexProgram = 0;
        }
        if (mSolidProgram != 0) {
            GLES20.glDeleteProgram(mSolidProgram);
            mSolidProgram = 0;
        }
        if (mBlackholeProgram != 0) {
            GLES20.glDeleteProgram(mBlackholeProgram);
            mBlackholeProgram = 0;
        }
        if (mBurnProgram != 0) {
            GLES20.glDeleteProgram(mBurnProgram);
            mBurnProgram = 0;
        }
        if (mParticleProgram != 0) {
            GLES20.glDeleteProgram(mParticleProgram);
            mParticleProgram = 0;
        }
        if (mGrainProgram != 0) {
            GLES20.glDeleteProgram(mGrainProgram);
            mGrainProgram = 0;
        }
        if (mGrainVbo[0] != 0) {
            GLES20.glDeleteBuffers(1, mGrainVbo, 0);
            mGrainVbo[0] = 0;
        }
        mGrainCount = 0;
        if (mFxProgram != 0) {
            GLES20.glDeleteProgram(mFxProgram);
            mFxProgram = 0;
        }
        if (mShatterProgram != 0) {
            GLES20.glDeleteProgram(mShatterProgram);
            mShatterProgram = 0;
        }
        if (mShatterVbo[0] != 0) {
            GLES20.glDeleteBuffers(1, mShatterVbo, 0);
            mShatterVbo[0] = 0;
        }
        mShatterVertexCount = 0;
        checkGlErrors("glDeleteProgram");
    }

    /**
     * Dismisses the electron beam animation resources.
     *
     * This function destroys the GL resources and the EGL surface created for the
     * animation but does not clean up the surface (the black cover stays on screen).
     */
    @Override
    public void dismissResources() {
        if (DEBUG) {
            Slog.d(TAG, "dismissResources");
        }

        // Also handles partially-initialised state from a failed prepare(): the EGL
        // surface must never outlive the BLAST Surface it was created on.
        if (mEglSurface != null) {
            if (attachEglContext()) {
                try {
                    destroyScreenshotTexture();
                    destroyGLShaders();
                } finally {
                    detachEglContext();
                }
            }
            destroyEglSurface();
        }
        // Anything we could not delete is owned by the context and goes away with it.
        mTexNamesGenerated = false;
        mTexProgram = 0;
        mSolidProgram = 0;
        mBlackholeProgram = 0;
        mBurnProgram = 0;
        mParticleProgram = 0;
        mGrainProgram = 0;
        mGrainVbo[0] = 0;
        mGrainCount = 0;
        mFxProgram = 0;
        mShatterProgram = 0;
        mShatterVbo[0] = 0;
        mShatterVertexCount = 0;
        mCreatedResources = false;
    }

    /**
     * Dismisses the electron beam animation surface and cleans up.
     *
     * To prevent stray photons from leaking out after the electron beam has been
     * turned off, it is a good idea to defer dismissing the animation until the
     * electron beam has been turned back on fully.
     */
    @Override
    public void dismiss() {
        if (DEBUG) {
            Slog.d(TAG, "dismiss");
        }

        if (mPrepared) {
            dismissResources();
            destroySurface();
            mPrepared = false;
        }
    }

    /**
     * Destroys electron beam animation and its resources, including the EGL context.
     *
     * This method should be called when the electron beam is no longer in use; i.e. when
     * the {@link #mDisplayId display} has been removed or the animator was replaced.
     */
    @Override
    public void destroy() {
        if (DEBUG) {
            Slog.d(TAG, "destroy");
        }
        dismiss();
        dismissResources();
        destroyEglContext();
    }

    /**
     * Draws an animation frame showing the electron beam activated at the
     * specified level.
     *
     * @param level The electron beam level. 1.0 is fully on, 0.0 is fully off.
     * @return True if successful.
     */
    @Override
    public boolean draw(float level) {
        if (DEBUG) {
            Slog.d(TAG, "drawFrame: level=" + level);
        }

        if (!mPrepared) {
            return false;
        }

        if (mMode == MODE_FADE) {
            return showSurface(1.0f - level);
        }

        if (!attachEglContext()) {
            return false;
        }
        try {
            // Clear frame to opaque black. The BLAST layer is TRANSLUCENT, so a non-1 alpha
            // here would let the real screen content show through around the effect.
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

            // Draw the frame. Every effect must be the plain screenshot at level 1.0 and
            // pure black at level 0.0, because the last frame stays up as the cover.
            switch (mMode) {
                case MODE_WARM_UP:
                case MODE_COOL_DOWN:
                    if (level < HSTRETCH_DURATION) {
                        drawHStretch(1.0f - (level / HSTRETCH_DURATION));
                    } else {
                        drawVStretch(1.0f - ((level - HSTRETCH_DURATION) / VSTRETCH_DURATION));
                    }
                    break;
                case MODE_SCALE_DOWN:
                    drawScaled(level);
                    break;
                case MODE_IRIS:
                    drawIris(level);
                    break;
                case MODE_DESATURATE:
                    drawDesaturate(level);
                    break;
                case MODE_SHUTTER:
                    drawShutter(level);
                    break;
                case MODE_BLACKHOLE:
                    drawBlackhole(level);
                    break;
                case MODE_BURN:
                    drawBurn(level);
                    break;
                case MODE_PARTICLE:
                    drawParticle(level);
                    break;
                case MODE_SHATTER:
                    drawShatter(level);
                    break;
                case MODE_NEON:
                case MODE_HALFTONE:
                case MODE_FLASH:
                case MODE_THERMAL:
                case MODE_PEEL:
                case MODE_RIPPLE:
                    drawFx(level);
                    break;
            }

            if (checkGlErrors("drawFrame")) {
                return false;
            }

            EGL14.eglSwapBuffers(mEglDisplay, mEglSurface);
        } finally {
            detachEglContext();
        }
        return showSurface(1.0f);
    }

    /**
     * Draws a frame where the content shrinks into the centre of the screen while dimming.
     *
     * @param level 1.0 is full size / full brightness, 0.0 is collapsed / black.
     */
    private void drawScaled(float level) {
        final float s = scurve(level, 8.0f);
        if (DEBUG) {
            Slog.d(TAG, "drawScaled: level=" + level + ", s=" + s);
        }
        final float w = mDisplayWidth * s;
        final float h = mDisplayHeight * s;
        setQuad(mVertexBuffer, (mDisplayWidth - w) * 0.5f, (mDisplayHeight - h) * 0.5f, w, h);
        // Dimming is done in the shader: no blending, so the output stays fully opaque.
        drawTexturedQuad(s);
    }

    /**
     * Draws a frame where a soft-edged circle closes onto the centre of the screen.
     *
     * @param level 1.0 is fully open, 0.0 is closed / black.
     */
    private void drawIris(float level) {
        final float feather =
                Math.max(2.0f, Math.min(mDisplayWidth, mDisplayHeight) * IRIS_FEATHER_FRACTION);
        final float halfDiagonal = 0.5f * (float) Math.hypot(mDisplayWidth, mDisplayHeight);
        // At level 1.0 the inner edge of the feather sits outside the corners, so nothing is
        // masked; at 0.0 the radius is 0 and every pixel is outside the circle.
        final float radius = (halfDiagonal + feather) * level;
        if (DEBUG) {
            Slog.d(TAG, "drawIris: level=" + level + ", radius=" + radius);
        }
        setQuad(mVertexBuffer, 0, 0, mDisplayWidth, mDisplayHeight);
        // gl_FragCoord is in surface (natural) pixels, so the centre is rotation independent.
        drawTexturedQuad(1.0f, 1.0f, radius, feather);
    }

    /**
     * Draws a frame where the colour drains out of the picture, which then fades to black.
     *
     * @param level 1.0 is the original picture, 0.0 is black.
     */
    private void drawDesaturate(float level) {
        final float saturation = smoothstep(DESATURATE_SATURATION_END, 1.0f, level);
        final float brightness = smoothstep(0.0f, DESATURATE_FADE_START, level);
        if (DEBUG) {
            Slog.d(TAG, "drawDesaturate: level=" + level + ", saturation=" + saturation
                    + ", brightness=" + brightness);
        }
        setQuad(mVertexBuffer, 0, 0, mDisplayWidth, mDisplayHeight);
        drawTexturedQuad(brightness, saturation, -1.0f, 0.0f);
    }

    /**
     * Draws a frame where black shutters slide in from the top and bottom edges (from the
     * user's point of view) and meet in the middle, while the content behind them dims.
     *
     * @param level 1.0 is fully open, 0.0 is closed / black.
     */
    private void drawShutter(float level) {
        final float userH = mSwapAxes ? mDisplayWidth : mDisplayHeight;
        // Each shutter covers half the screen when closed; round up so they always meet.
        final float panel = (float) Math.ceil(userH * 0.5f * (1.0f - level));
        if (DEBUG) {
            Slog.d(TAG, "drawShutter: level=" + level + ", panel=" + panel);
        }

        setQuad(mVertexBuffer, 0, 0, mDisplayWidth, mDisplayHeight);
        drawTexturedQuad(SHUTTER_MIN_BRIGHTNESS + (1.0f - SHUTTER_MIN_BRIGHTNESS) * level);

        if (panel <= 0.0f) {
            return;
        }
        if (mSwapAxes) {
            // The user's vertical axis is the natural horizontal one.
            setQuad(mVertexBuffer, 0, 0, panel, mDisplayHeight);
            drawSolidQuad(0f, 0f, 0f, 1f);
            setQuad(mVertexBuffer, mDisplayWidth - panel, 0, panel, mDisplayHeight);
            drawSolidQuad(0f, 0f, 0f, 1f);
        } else {
            setQuad(mVertexBuffer, 0, 0, mDisplayWidth, panel);
            drawSolidQuad(0f, 0f, 0f, 1f);
            setQuad(mVertexBuffer, 0, mDisplayHeight - panel, mDisplayWidth, panel);
            drawSolidQuad(0f, 0f, 0f, 1f);
        }
    }

    /**
     * Draws a frame where the screen content is warped and sucked into the physical power
     * button on the side edge of the display like a black hole / vacuum funnel.
     *
     * @param level 1.0 is the unmodified screenshot, 0.0 is completely collapsed / black.
     */
    private void drawBlackhole(float level) {
        final float t = 1.0f - Math.max(0.0f, Math.min(1.0f, level));
        final float collapse = t * (0.65f + 0.35f * t);
        final float suction = smoothstep(0.0f, 0.75f, t);
        final float swirl = 0.85f * smoothstep(0.0f, 0.85f, t);
        final float chroma = 0.025f * (float) Math.sin(t * Math.PI);
        final float horizon = 0.045f * smoothstep(0.15f, 0.90f, t);
        final float glow = 0.25f * (float) Math.sin(t * Math.PI)
                * smoothstep(0.0f, 0.20f, t) * (1.0f - smoothstep(0.75f, 0.96f, t));
        final float feather = 0.003f * smoothstep(0.0f, 0.05f, t);
        final float brightness = 1.0f - smoothstep(0.68f, 0.98f, t);

        final float anchorX = mDisplayWidth;
        final float anchorY = (mPowerButtonY >= 0f)
                ? mPowerButtonY : mDisplayHeight * (1.0f - DEFAULT_POWER_BUTTON_Y_FRACTION);
        final float minDim = Math.max(1.0f, Math.min(mDisplayWidth, mDisplayHeight));
        final float maxDy = Math.max(anchorY, mDisplayHeight - anchorY);
        final float maxR = Math.max(1.0f, (float) Math.hypot(mDisplayWidth, maxDy) / minDim);

        if (DEBUG) {
            Slog.d(TAG, "drawBlackhole: level=" + level + ", collapse=" + collapse
                    + ", suction=" + suction + ", brightness=" + brightness);
        }

        setQuad(mVertexBuffer, 0, 0, mDisplayWidth, mDisplayHeight);

        GLES20.glUseProgram(mBlackholeProgram);
        GLES20.glUniformMatrix4fv(mBhProjLoc, 1, false, mProjMatrix, 0);
        GLES20.glUniform2f(mBhResLoc, mDisplayWidth, mDisplayHeight);
        GLES20.glUniformMatrix4fv(mBhScreenToTexLoc, 1, false, mScreenToTexMatrix, 0);
        GLES20.glUniform2f(mBhAnchorLoc, anchorX, anchorY);
        GLES20.glUniform1f(mBhMinDimLoc, minDim);
        GLES20.glUniform1f(mBhMaxRLoc, maxR);
        GLES20.glUniform1f(mBhCollapseLoc, collapse);
        GLES20.glUniform1f(mBhSuctionLoc, suction);
        GLES20.glUniform1f(mBhSwirlLoc, swirl);
        GLES20.glUniform1f(mBhChromaLoc, chroma);
        GLES20.glUniform1f(mBhHorizonLoc, horizon);
        GLES20.glUniform1f(mBhGlowLoc, glow);
        GLES20.glUniform1f(mBhFeatherLoc, feather);
        GLES20.glUniform1f(mBhBrightnessLoc, brightness);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTexNames[0]);

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        mVertexBuffer.position(0);
        GLES20.glEnableVertexAttribArray(mBhPosLoc);
        GLES20.glVertexAttribPointer(mBhPosLoc, 2, GLES20.GL_FLOAT, false, 0, mVertexBuffer);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_FAN, 0, 4);

        GLES20.glDisableVertexAttribArray(mBhPosLoc);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);
        GLES20.glUseProgram(0);
    }

    private static boolean usesPowerButtonAnchor(int mode) {
        switch (mode) {
            case MODE_BLACKHOLE:
            case MODE_BURN:
            case MODE_PARTICLE:
            case MODE_SHATTER:
            case MODE_NEON:
            case MODE_HALFTONE:
            case MODE_FLASH:
            case MODE_THERMAL:
            case MODE_PEEL:
            case MODE_RIPPLE:
                return true;
            default:
                return false;
        }
    }

    private static boolean usesAccentColor(int mode) {
        switch (mode) {
            case MODE_BURN:
            case MODE_SHATTER:
            case MODE_NEON:
            case MODE_HALFTONE:
            case MODE_FLASH:
            case MODE_PEEL:
            case MODE_RIPPLE:
                return true;
            default:
                return false;
        }
    }

    private float powerButtonAnchorY() {
        return (mPowerButtonY >= 0f)
                ? mPowerButtonY : mDisplayHeight * (1.0f - DEFAULT_POWER_BUTTON_Y_FRACTION);
    }

    private void drawBurn(float level) {
        final float t = 1.0f - Math.max(0.0f, Math.min(1.0f, level));
        final float front = -0.28f + 1.6f * t;
        final float brightness = 1.0f - smoothstep(0.92f, 1.0f, t);

        final float anchorX = mDisplayWidth;
        final float anchorY = powerButtonAnchorY();
        final float minDim = Math.max(1.0f, Math.min(mDisplayWidth, mDisplayHeight));
        final float maxDy = Math.max(anchorY, mDisplayHeight - anchorY);
        final float maxR = Math.max(1.0f, (float) Math.hypot(mDisplayWidth, maxDy) / minDim);

        if (DEBUG) {
            Slog.d(TAG, "drawBurn: level=" + level + ", front=" + front
                    + ", brightness=" + brightness);
        }

        setQuad(mVertexBuffer, 0, 0, mDisplayWidth, mDisplayHeight);

        GLES20.glUseProgram(mBurnProgram);
        GLES20.glUniformMatrix4fv(mBurnProjLoc, 1, false, mProjMatrix, 0);
        GLES20.glUniform2f(mBurnResLoc, mDisplayWidth, mDisplayHeight);
        GLES20.glUniformMatrix4fv(mBurnScreenToTexLoc, 1, false, mScreenToTexMatrix, 0);
        GLES20.glUniform2f(mBurnAnchorLoc, anchorX, anchorY);
        GLES20.glUniform1f(mBurnMinDimLoc, minDim);
        GLES20.glUniform1f(mBurnMaxRLoc, maxR);
        GLES20.glUniform1f(mBurnFrontLoc, front);
        GLES20.glUniform1f(mBurnTimeLoc, t * 0.4f);
        GLES20.glUniform3f(mBurnAccentLoc, Color.red(mAccentColor) / 255f,
                Color.green(mAccentColor) / 255f, Color.blue(mAccentColor) / 255f);
        GLES20.glUniform1f(mBurnBrightnessLoc, brightness);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTexNames[0]);

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        mVertexBuffer.position(0);
        GLES20.glEnableVertexAttribArray(mBurnPosLoc);
        GLES20.glVertexAttribPointer(mBurnPosLoc, 2, GLES20.GL_FLOAT, false, 0, mVertexBuffer);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_FAN, 0, 4);

        GLES20.glDisableVertexAttribArray(mBurnPosLoc);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);
        GLES20.glUseProgram(0);
    }

    private void drawParticle(float level) {
        final float t = 1.0f - Math.max(0.0f, Math.min(1.0f, level));
        final float brightness = 1.0f - smoothstep(0.97f, 1.0f, t);

        final float anchorX = mDisplayWidth;
        final float anchorY = powerButtonAnchorY();
        final float minDim = Math.max(1.0f, Math.min(mDisplayWidth, mDisplayHeight));
        final float up = (mDisplayHeight - anchorY) * PARTICLE_TILT_UP;
        final float down = anchorY * PARTICLE_TILT_DOWN;
        final float sRange = Math.max(1.0f,
                (float) Math.hypot(mDisplayWidth, Math.max(up, down)));
        final float drift = 0.16f * minDim;

        if (DEBUG) {
            Slog.d(TAG, "drawParticle: level=" + level + ", grain=" + mGrainSize
                    + ", grains=" + mGrainCount + ", brightness=" + brightness);
        }

        setQuad(mVertexBuffer, 0, 0, mDisplayWidth, mDisplayHeight);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTexNames[0]);

        GLES20.glUseProgram(mParticleProgram);
        GLES20.glUniformMatrix4fv(mPtProjLoc, 1, false, mProjMatrix, 0);
        GLES20.glUniform2f(mPtResLoc, mDisplayWidth, mDisplayHeight);
        GLES20.glUniformMatrix4fv(mPtScreenToTexLoc, 1, false, mScreenToTexMatrix, 0);
        GLES20.glUniform2f(mPtAnchorLoc, anchorX, anchorY);
        GLES20.glUniform2f(mPtTiltLoc, PARTICLE_TILT_UP, PARTICLE_TILT_DOWN);
        GLES20.glUniform1f(mPtSRangeLoc, sRange);
        GLES20.glUniform1f(mPtGrainLoc, mGrainSize);
        GLES20.glUniform1f(mPtMinDimLoc, minDim);
        GLES20.glUniform1f(mPtTLoc, t);
        GLES20.glUniform1f(mPtBrightnessLoc, brightness);

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        mVertexBuffer.position(0);
        GLES20.glEnableVertexAttribArray(mPtPosLoc);
        GLES20.glVertexAttribPointer(mPtPosLoc, 2, GLES20.GL_FLOAT, false, 0, mVertexBuffer);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_FAN, 0, 4);
        GLES20.glDisableVertexAttribArray(mPtPosLoc);

        if (mGrainCount > 0 && t > 0.0f && brightness > 0.0f) {
            GLES20.glUseProgram(mGrainProgram);
            GLES20.glUniformMatrix4fv(mGrProjLoc, 1, false, mProjMatrix, 0);
            GLES20.glUniform2f(mGrResLoc, mDisplayWidth, mDisplayHeight);
            GLES20.glUniformMatrix4fv(mGrScreenToTexLoc, 1, false, mScreenToTexMatrix, 0);
            GLES20.glUniform2f(mGrAnchorLoc, anchorX, anchorY);
            GLES20.glUniform2f(mGrTiltLoc, PARTICLE_TILT_UP, PARTICLE_TILT_DOWN);
            GLES20.glUniform1f(mGrSRangeLoc, sRange);
            GLES20.glUniform1f(mGrGrainLoc, mGrainSize);
            GLES20.glUniform1f(mGrMinDimLoc, minDim);
            GLES20.glUniform1f(mGrTLoc, t);
            GLES20.glUniform1f(mGrLifeLoc, PARTICLE_LIFE);
            GLES20.glUniform2f(mGrWindLoc, 0.0f, PARTICLE_LIFT);
            GLES20.glUniform1f(mGrDriftLoc, drift);
            GLES20.glUniform1f(mGrBrightnessLoc, brightness);

            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, mGrainVbo[0]);
            GLES20.glEnableVertexAttribArray(mGrCellLoc);
            GLES20.glVertexAttribPointer(mGrCellLoc, 2, GLES20.GL_FLOAT, false, 0, 0);
            GLES20.glDrawArrays(GLES20.GL_POINTS, 0, mGrainCount);
            GLES20.glDisableVertexAttribArray(mGrCellLoc);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
            GLES20.glDisable(GLES20.GL_BLEND);
        }

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);
        GLES20.glUseProgram(0);
    }

    private float anchorMaxR(float anchorY, float minDim) {
        final float maxDy = Math.max(anchorY, mDisplayHeight - anchorY);
        return Math.max(1.0f, (float) Math.hypot(mDisplayWidth, maxDy) / minDim);
    }

    private void drawFx(float level) {
        final float t = 1.0f - Math.max(0.0f, Math.min(1.0f, level));
        final float anchorX = mDisplayWidth;
        final float anchorY = powerButtonAnchorY();
        final float minDim = Math.max(1.0f, Math.min(mDisplayWidth, mDisplayHeight));

        if (DEBUG) {
            Slog.d(TAG, "drawFx: mode=" + mMode + ", level=" + level);
        }

        setQuad(mVertexBuffer, 0, 0, mDisplayWidth, mDisplayHeight);

        GLES20.glUseProgram(mFxProgram);
        GLES20.glUniformMatrix4fv(mFxProjLoc, 1, false, mProjMatrix, 0);
        GLES20.glUniform2f(mFxResLoc, mDisplayWidth, mDisplayHeight);
        GLES20.glUniformMatrix4fv(mFxScreenToTexLoc, 1, false, mScreenToTexMatrix, 0);
        GLES20.glUniform2f(mFxAnchorLoc, anchorX, anchorY);
        GLES20.glUniform1f(mFxMinDimLoc, minDim);
        GLES20.glUniform1f(mFxMaxRLoc, anchorMaxR(anchorY, minDim));
        GLES20.glUniform1f(mFxTLoc, t);
        GLES20.glUniform3f(mFxAccentLoc, Color.red(mAccentColor) / 255f,
                Color.green(mAccentColor) / 255f, Color.blue(mAccentColor) / 255f);
        if (mMode == MODE_PEEL) {
            final float cornerY = anchorY >= mDisplayHeight * 0.5f ? mDisplayHeight : 0f;
            final float dx = -mDisplayWidth;
            final float dy = mDisplayHeight - 2f * cornerY;
            final float span = Math.max(1.0f, (float) Math.hypot(dx, dy));
            final float radius = Math.max(2.0f, PEEL_RADIUS_FRACTION * minDim);
            final float start = -2.5f * radius - 1.0f;
            GLES20.glUniform2f(mFxCornerLoc, mDisplayWidth, cornerY);
            GLES20.glUniform2f(mFxDirLoc, dx / span, dy / span);
            GLES20.glUniform1f(mFxRadiusLoc, radius);
            GLES20.glUniform1f(mFxFrontLoc, start + (span + radius + 1.0f - start) * t);
        }

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTexNames[0]);

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        mVertexBuffer.position(0);
        GLES20.glEnableVertexAttribArray(mFxPosLoc);
        GLES20.glVertexAttribPointer(mFxPosLoc, 2, GLES20.GL_FLOAT, false, 0, mVertexBuffer);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_FAN, 0, 4);

        GLES20.glDisableVertexAttribArray(mFxPosLoc);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);
        GLES20.glUseProgram(0);
    }

    private void drawShatter(float level) {
        final float t = 1.0f - Math.max(0.0f, Math.min(1.0f, level));
        final float anchorY = powerButtonAnchorY();
        final float minDim = Math.max(1.0f, Math.min(mDisplayWidth, mDisplayHeight));

        if (DEBUG) {
            Slog.d(TAG, "drawShatter: level=" + level + ", vertices=" + mShatterVertexCount);
        }

        GLES20.glUseProgram(mShatterProgram);
        GLES20.glUniformMatrix4fv(mShProjLoc, 1, false, mProjMatrix, 0);
        GLES20.glUniform2f(mShResLoc, mDisplayWidth, mDisplayHeight);
        GLES20.glUniformMatrix4fv(mShScreenToTexLoc, 1, false, mScreenToTexMatrix, 0);
        GLES20.glUniform2f(mShAnchorLoc, mDisplayWidth, anchorY);
        GLES20.glUniform1f(mShMinDimLoc, minDim);
        GLES20.glUniform1f(mShMaxRLoc, anchorMaxR(anchorY, minDim));
        GLES20.glUniform1f(mShTLoc, t);
        GLES20.glUniform3f(mShAccentLoc, Color.red(mAccentColor) / 255f,
                Color.green(mAccentColor) / 255f, Color.blue(mAccentColor) / 255f);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTexNames[0]);

        final int stride = SHATTER_STRIDE * 4;
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, mShatterVbo[0]);
        GLES20.glEnableVertexAttribArray(mShPosLoc);
        GLES20.glVertexAttribPointer(mShPosLoc, 2, GLES20.GL_FLOAT, false, stride, 0);
        GLES20.glEnableVertexAttribArray(mShCenterLoc);
        GLES20.glVertexAttribPointer(mShCenterLoc, 2, GLES20.GL_FLOAT, false, stride, 8);
        GLES20.glEnableVertexAttribArray(mShRandLoc);
        GLES20.glVertexAttribPointer(mShRandLoc, 2, GLES20.GL_FLOAT, false, stride, 16);
        GLES20.glEnableVertexAttribArray(mShEdgeLoc);
        GLES20.glVertexAttribPointer(mShEdgeLoc, 3, GLES20.GL_FLOAT, false, stride, 24);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, mShatterVertexCount);

        GLES20.glDisableVertexAttribArray(mShPosLoc);
        GLES20.glDisableVertexAttribArray(mShCenterLoc);
        GLES20.glDisableVertexAttribArray(mShRandLoc);
        GLES20.glDisableVertexAttribArray(mShEdgeLoc);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);
        GLES20.glUseProgram(0);
    }

    private int resolveAccentColor(Context context) {
        if (context == null) {
            return DEFAULT_ACCENT_COLOR;
        }
        try {
            final ActivityManagerInternal ami =
                    LocalServices.getService(ActivityManagerInternal.class);
            final Context userContext = ami != null
                    ? context.createContextAsUser(UserHandle.of(ami.getCurrentUserId()), 0)
                    : context;
            return userContext.getColor(android.R.color.system_accent1_500) | 0xFF000000;
        } catch (Exception e) {
            if (DEBUG) {
                Slog.d(TAG, "Falling back to default accent color", e);
            }
            return DEFAULT_ACCENT_COLOR;
        }
    }

    /**
     * Resolves the physical power button Y coordinate in OpenGL surface coordinates
     * (natural display pixels, origin at bottom-left). Reads SystemUI's device-overlayable
     * {@code physical_power_button_center_screen_location_y} dimen when available, falling back
     * to {@link #DEFAULT_POWER_BUTTON_Y_FRACTION} down from the natural top edge.
     */
    private void resolvePowerButtonY(Context context, DisplayInfo displayInfo) {
        if (mCachedPowerButtonDisplayHeight == mDisplayHeight && mPowerButtonY >= 0f) {
            return;
        }
        float yFromTop = mDisplayHeight * DEFAULT_POWER_BUTTON_Y_FRACTION;
        if (mDisplayId == Display.DEFAULT_DISPLAY
                && context != null && context.getPackageManager() != null) {
            try {
                final Resources sysUiRes = context.getPackageManager()
                        .getResourcesForApplication("com.android.systemui");
                final int resId = sysUiRes.getIdentifier(
                        "physical_power_button_center_screen_location_y",
                        "dimen", "com.android.systemui");
                if (resId != 0) {
                    // Device overlays give this in pixels of the panel's full resolution.
                    final float dimenPx = sysUiRes.getDimension(resId)
                            * getResolutionScale(displayInfo);
                    if (dimenPx > mDisplayHeight * 0.05f && dimenPx < mDisplayHeight * 0.95f) {
                        yFromTop = dimenPx;
                    }
                }
            } catch (Exception e) {
                if (DEBUG) {
                    Slog.d(TAG, "Falling back to default power button Y", e);
                }
            }
        }
        mPowerButtonY = mDisplayHeight - yFromTop;
        mCachedPowerButtonDisplayHeight = mDisplayHeight;
    }

    /**
     * Ratio between the current natural height and the panel's full-resolution height,
     * so pixel values from device overlays follow a lowered display resolution.
     */
    private float getResolutionScale(DisplayInfo displayInfo) {
        int maxPhysicalHeight = 0;
        if (displayInfo.supportedModes != null) {
            for (Display.Mode mode : displayInfo.supportedModes) {
                maxPhysicalHeight = Math.max(maxPhysicalHeight,
                        Math.max(mode.getPhysicalWidth(), mode.getPhysicalHeight()));
            }
        }
        final int naturalLong = Math.max(mDisplayWidth, mDisplayHeight);
        if (maxPhysicalHeight <= 0 || naturalLong >= maxPhysicalHeight) {
            return 1.0f;
        }
        return (float) naturalLong / maxPhysicalHeight;
    }

    /**
     * Draws a frame where the content of the electron beam is collapsing inwards upon
     * itself vertically with red / green / blue channels dispersing and eventually
     * merging down to a single horizontal line.
     *
     * @param stretch The stretch factor.  0.0 is no collapse, 1.0 is full collapse.
     */
    private void drawVStretch(float stretch) {
        // compute interpolation scale factors for each color channel
        final float ar = scurve(stretch, 7.5f);
        final float ag = scurve(stretch, 8.0f);
        final float ab = scurve(stretch, 8.5f);
        if (DEBUG) {
            Slog.d(TAG, "drawVStretch: stretch=" + stretch
                    + ", ar=" + ar + ", ag=" + ag + ", ab=" + ab);
        }

        // additive blending so the three channel planes recombine
        GLES20.glEnable(GLES20.GL_BLEND);
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE);

        // draw the red plane
        setVStretchQuad(ar);
        GLES20.glColorMask(true, false, false, true);
        drawTexturedQuad(1.0f);

        // draw the green plane
        setVStretchQuad(ag);
        GLES20.glColorMask(false, true, false, true);
        drawTexturedQuad(1.0f);

        // draw the blue plane
        setVStretchQuad(ab);
        GLES20.glColorMask(false, false, true, true);
        drawTexturedQuad(1.0f);

        GLES20.glColorMask(true, true, true, true);

        // draw the white highlight (we use the last vertices)
        if (mMode == MODE_COOL_DOWN) {
            drawSolidQuad(ag, ag, ag, 1.0f);
        }

        GLES20.glDisable(GLES20.GL_BLEND);
    }

    /**
     * Draws a frame where the electron beam has been stretched out into
     * a thin white horizontal line that fades as it collapses inwards.
     *
     * @param stretch The stretch factor.  0.0 is maximum stretch / no fade,
     * 1.0 is collapsed / maximum fade.
     */
    private void drawHStretch(float stretch) {
        // compute interpolation scale factor
        final float ag = scurve(stretch, 8.0f);
        if (DEBUG) {
            Slog.d(TAG, "drawHStretch: stretch=" + stretch + ", ag=" + ag);
        }

        if (stretch < 1.0f) {
            // draw narrow fading white line
            setHStretchQuad(ag);
            final float c = 1.0f - ag * 0.75f;
            drawSolidQuad(c, c, c, 1.0f);
        }
    }

    private void drawTexturedQuad(float brightness) {
        drawTexturedQuad(brightness, 1.0f, -1.0f, 0.0f);
    }

    /**
     * @param brightness multiplier applied to the colour, 0..1
     * @param saturation 1.0 keeps the original colour, 0.0 is greyscale
     * @param irisRadius radius of the visible circle in surface pixels, or < 0 to disable
     * @param irisFeather width of the soft iris edge in surface pixels (> 0 when enabled)
     */
    private void drawTexturedQuad(float brightness, float saturation, float irisRadius,
            float irisFeather) {
        GLES20.glUseProgram(mTexProgram);
        GLES20.glUniformMatrix4fv(mTexProjLoc, 1, false, mProjMatrix, 0);
        GLES20.glUniformMatrix4fv(mTexMatrixLoc, 1, false, mTexMatrix, 0);
        GLES20.glUniform1f(mBrightnessLoc, brightness);
        GLES20.glUniform1f(mSaturationLoc, saturation);
        GLES20.glUniform2f(mIrisCenterLoc, mDisplayWidth * 0.5f, mDisplayHeight * 0.5f);
        GLES20.glUniform1f(mIrisRadiusLoc, irisRadius);
        GLES20.glUniform1f(mIrisFeatherLoc, irisFeather);

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTexNames[0]);

        // Client-side arrays: the quad geometry changes every frame.
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        mVertexBuffer.position(0);
        mTexCoordBuffer.position(0);
        GLES20.glEnableVertexAttribArray(mTexPosLoc);
        GLES20.glVertexAttribPointer(mTexPosLoc, 2, GLES20.GL_FLOAT, false, 0, mVertexBuffer);
        GLES20.glEnableVertexAttribArray(mTexUvLoc);
        GLES20.glVertexAttribPointer(mTexUvLoc, 2, GLES20.GL_FLOAT, false, 0, mTexCoordBuffer);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_FAN, 0, 4);

        GLES20.glDisableVertexAttribArray(mTexPosLoc);
        GLES20.glDisableVertexAttribArray(mTexUvLoc);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);
        GLES20.glUseProgram(0);
    }

    private void drawSolidQuad(float r, float g, float b, float a) {
        GLES20.glUseProgram(mSolidProgram);
        GLES20.glUniformMatrix4fv(mSolidProjLoc, 1, false, mProjMatrix, 0);
        GLES20.glUniform4f(mSolidColorLoc, r, g, b, a);

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        mVertexBuffer.position(0);
        GLES20.glEnableVertexAttribArray(mSolidPosLoc);
        GLES20.glVertexAttribPointer(mSolidPosLoc, 2, GLES20.GL_FLOAT, false, 0, mVertexBuffer);

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_FAN, 0, 4);

        GLES20.glDisableVertexAttribArray(mSolidPosLoc);
        GLES20.glUseProgram(0);
    }

    /**
     * Collapses vertically (from the user's point of view) while widening horizontally.
     */
    private void setVStretchQuad(float a) {
        final float userW = mSwapAxes ? mDisplayHeight : mDisplayWidth;
        final float userH = mSwapAxes ? mDisplayWidth : mDisplayHeight;
        setCenteredUserQuad(userW + (userW * a), userH - (userH * a));
    }

    /**
     * A one pixel high line (from the user's point of view) that shrinks horizontally.
     */
    private void setHStretchQuad(float a) {
        final float userW = mSwapAxes ? mDisplayHeight : mDisplayWidth;
        setCenteredUserQuad(2 * userW * (1.0f - a), 1.0f);
    }

    /**
     * Sets a quad centred on the display whose extents are given in the user's
     * (rotated) frame of reference, converting them to natural display coordinates.
     */
    private void setCenteredUserQuad(float userExtentW, float userExtentH) {
        final float w = mSwapAxes ? userExtentH : userExtentW;
        final float h = mSwapAxes ? userExtentW : userExtentH;
        setQuad(mVertexBuffer, (mDisplayWidth - w) * 0.5f, (mDisplayHeight - h) * 0.5f, w, h);
    }

    private static void setQuad(FloatBuffer vtx, float x, float y, float w, float h) {
        if (DEBUG) {
            Slog.d(TAG, "setQuad: x=" + x + ", y=" + y + ", w=" + w + ", h=" + h);
        }
        vtx.put(0, x);
        vtx.put(1, y);
        vtx.put(2, x);
        vtx.put(3, y + h);
        vtx.put(4, x + w);
        vtx.put(5, y + h);
        vtx.put(6, x + w);
        vtx.put(7, y);
    }

    private void ortho(float left, float right, float bottom, float top, float znear, float zfar) {
        mProjMatrix[0] = 2f / (right - left);
        mProjMatrix[1] = 0;
        mProjMatrix[2] = 0;
        mProjMatrix[3] = 0;
        mProjMatrix[4] = 0;
        mProjMatrix[5] = 2f / (top - bottom);
        mProjMatrix[6] = 0;
        mProjMatrix[7] = 0;
        mProjMatrix[8] = 0;
        mProjMatrix[9] = 0;
        mProjMatrix[10] = -2f / (zfar - znear);
        mProjMatrix[11] = 0;
        mProjMatrix[12] = -(right + left) / (right - left);
        mProjMatrix[13] = -(top + bottom) / (top - bottom);
        mProjMatrix[14] = -(zfar + znear) / (zfar - znear);
        mProjMatrix[15] = 1f;
    }

    private boolean setScreenshotTextureAndSetViewport(
            ScreenCaptureInternal.ScreenshotHardwareBuffer screenshotBuffer,
            @Surface.Rotation int rotation) {
        if (!attachEglContext()) {
            return false;
        }
        try {
            if (!mTexNamesGenerated) {
                GLES20.glGenTextures(1, mTexNames, 0);
                if (checkGlErrors("glGenTextures")) {
                    return false;
                }
                mTexNamesGenerated = true;
            }

            final SurfaceTexture st = new SurfaceTexture(mTexNames[0]);
            final Surface s = new Surface(st);
            try {
                s.attachAndQueueBufferWithColorSpace(screenshotBuffer.getHardwareBuffer(),
                        screenshotBuffer.getColorSpace());

                st.updateTexImage();
                st.getTransformMatrix(mTexMatrix);
            } finally {
                s.release();
                st.release();
            }

            // Linear filtering: the quads are stretched/scaled, unlike ColorFade's 1:1 blit.
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, mTexNames[0]);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                    GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0);

            // if screen is rotated, map texture starting different corner
            int indexDelta = (rotation == Surface.ROTATION_90) ? 2
                            : (rotation == Surface.ROTATION_180) ? 4
                            : (rotation == Surface.ROTATION_270) ? 6 : 0;

            // Set up texture coordinates for a quad.
            // We might need to change this if the texture ends up being
            // a different size from the display for some reason.
            mTexCoordBuffer.put(indexDelta, 0f);
            mTexCoordBuffer.put(indexDelta + 1, 0f);
            mTexCoordBuffer.put((indexDelta + 2) % 8, 0f);
            mTexCoordBuffer.put((indexDelta + 3) % 8, 1f);
            mTexCoordBuffer.put((indexDelta + 4) % 8, 1f);
            mTexCoordBuffer.put((indexDelta + 5) % 8, 1f);
            mTexCoordBuffer.put((indexDelta + 6) % 8, 1f);
            mTexCoordBuffer.put((indexDelta + 7) % 8, 0f);

            // Build the combined natural-screen [0..1] -> rotated external-texture UV matrix
            // used by shaders that compute warped source coordinates in natural display space.
            final float[] rotMat = mScreenRotMatrix;
            Matrix.setIdentityM(rotMat, 0);
            if (rotation == Surface.ROTATION_90) {
                rotMat[0] = 0f;  rotMat[4] = -1f; rotMat[12] = 1f;
                rotMat[1] = 1f;  rotMat[5] = 0f;  rotMat[13] = 0f;
            } else if (rotation == Surface.ROTATION_180) {
                rotMat[0] = -1f; rotMat[4] = 0f;  rotMat[12] = 1f;
                rotMat[1] = 0f;  rotMat[5] = -1f; rotMat[13] = 1f;
            } else if (rotation == Surface.ROTATION_270) {
                rotMat[0] = 0f;  rotMat[4] = 1f;  rotMat[12] = 0f;
                rotMat[1] = -1f; rotMat[5] = 0f;  rotMat[13] = 1f;
            }
            Matrix.multiplyMM(mScreenToTexMatrix, 0, mTexMatrix, 0, rotMat, 0);

            // Set up our viewport.
            GLES20.glViewport(0, 0, mDisplayWidth, mDisplayHeight);
            ortho(0, mDisplayWidth, 0, mDisplayHeight, -1, 1);
        } finally {
            detachEglContext();
        }
        return true;
    }

    private void destroyScreenshotTexture() {
        // Must be called with the EGL context attached.
        if (mTexNamesGenerated) {
            mTexNamesGenerated = false;
            GLES20.glDeleteTextures(1, mTexNames, 0);
            checkGlErrors("glDeleteTextures");
        }
    }

    private ScreenCaptureInternal.ScreenshotHardwareBuffer captureScreen() {
        ScreenCaptureInternal.ScreenshotHardwareBuffer screenshotBuffer =
                mDisplayManagerInternal.systemScreenshot(mDisplayId);
        if (screenshotBuffer == null) {
            Slog.e(TAG, "Failed to take screenshot. Buffer is null");
            return null;
        }
        return screenshotBuffer;
    }

    private boolean createSurfaceControl(boolean isSecure) {
        if (mSurfaceControl != null) {
            mTransaction.setSecure(mSurfaceControl, isSecure);
            if (mBLASTSurfaceControl != null) {
                mTransaction.setSecure(mBLASTSurfaceControl, isSecure);
            }
            mTransaction.apply();
            return true;
        }

        try {
            final SurfaceControl.Builder builder = new SurfaceControl.Builder()
                    .setName("ElectronBeam")
                    .setSecure(isSecure)
                    .setCallsite("ElectronBeam.createSurface");
            if (mMode == MODE_FADE) {
                builder.setColorLayer();
            } else {
                builder.setContainerLayer();
            }
            mSurfaceControl = builder.build();
        } catch (OutOfResourcesException ex) {
            Slog.e(TAG, "Unable to create surface.", ex);
            return false;
        }

        mTransaction.setLayerStack(mSurfaceControl, mDisplayLayerStack);
        mTransaction.setWindowCrop(mSurfaceControl, mDisplayWidth, mDisplayHeight);
        mSurfaceLayout = new NaturalSurfaceLayout(mDisplayManagerInternal, mDisplayId,
                mSurfaceControl);
        mSurfaceLayout.onDisplayTransaction(mTransaction);
        mTransaction.apply();

        if (mMode != MODE_FADE) {
            final SurfaceControl.Builder b = new SurfaceControl.Builder()
                    .setName("ElectronBeam BLAST")
                    .setParent(mSurfaceControl)
                    .setHidden(false)
                    .setSecure(isSecure)
                    .setBLASTLayer();
            mBLASTSurfaceControl = b.build();
            mBLASTBufferQueue = new BLASTBufferQueue("ElectronBeam",
                    /*updateDestinationFrame*/ true);
            mBLASTBufferQueue.update(mBLASTSurfaceControl, mDisplayWidth, mDisplayHeight,
                    PixelFormat.TRANSLUCENT);
            mSurface = mBLASTBufferQueue.createSurface();
        }
        return true;
    }

    private boolean createEglContext(boolean isProtected) {
        if (mEglDisplay == null) {
            mEglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (mEglDisplay == EGL14.EGL_NO_DISPLAY) {
                mEglDisplay = null;
                logEglError("eglGetDisplay");
                return false;
            }

            int[] version = new int[2];
            if (!EGL14.eglInitialize(mEglDisplay, version, 0, version, 1)) {
                mEglDisplay = null;
                logEglError("eglInitialize");
                return false;
            }
        }

        if (mEglConfig == null) {
            int[] eglConfigAttribList = new int[] {
                    EGL14.EGL_RENDERABLE_TYPE,
                    EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_NONE
            };
            int[] numEglConfigs = new int[1];
            EGLConfig[] eglConfigs = new EGLConfig[1];
            if (!EGL14.eglChooseConfig(mEglDisplay, eglConfigAttribList, 0,
                    eglConfigs, 0, eglConfigs.length, numEglConfigs, 0)) {
                logEglError("eglChooseConfig");
                return false;
            }
            if (numEglConfigs[0] <= 0) {
                Slog.e(TAG, "no valid config found");
                return false;
            }

            mEglConfig = eglConfigs[0];
        }

        // The old context needs to be destroyed if the protected flag has changed. The context will
        // be recreated based on the protected flag
        if (mEglContext != null && isProtected != mLastWasProtectedContent) {
            EGL14.eglDestroyContext(mEglDisplay, mEglContext);
            mEglContext = null;
        }

        if (mEglContext == null) {
            // { CLIENT_VERSION, 2, [PROTECTED_CONTENT_EXT, TRUE,] NONE }
            int[] eglContextAttribList = new int[] {
                    EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                    EGL14.EGL_NONE, EGL14.EGL_NONE,
                    EGL14.EGL_NONE
            };
            if (isProtected) {
                eglContextAttribList[2] = EGL_PROTECTED_CONTENT_EXT;
                eglContextAttribList[3] = EGL14.EGL_TRUE;
            }
            mEglContext = EGL14.eglCreateContext(mEglDisplay, mEglConfig, EGL14.EGL_NO_CONTEXT,
                    eglContextAttribList, 0);
            // EGL14 returns EGL_NO_CONTEXT (not null) on failure.
            if (mEglContext == null || mEglContext == EGL14.EGL_NO_CONTEXT) {
                mEglContext = null;
                logEglError("eglCreateContext");
                return false;
            }
        }
        return true;
    }

    private boolean createEglSurface(boolean isProtected, boolean isWideColor) {
        // The old surface needs to be destroyed if either the protected flag or wide color flag has
        // changed. The surface will be recreated based on the new flags.
        boolean didContentAttributesChange =
                isProtected != mLastWasProtectedContent || isWideColor != mLastWasWideColor;
        if (mEglSurface != null && didContentAttributesChange) {
            EGL14.eglDestroySurface(mEglDisplay, mEglSurface);
            mEglSurface = null;
        }

        if (mEglSurface == null) {
            int[] eglSurfaceAttribList = new int[] {
                    EGL14.EGL_NONE,
                    EGL14.EGL_NONE,
                    EGL14.EGL_NONE,
                    EGL14.EGL_NONE,
                    EGL14.EGL_NONE
            };

            int index = 0;
            // If the current display is in wide color, then so is the screenshot.
            if (isWideColor) {
                eglSurfaceAttribList[index++] = EGL_GL_COLORSPACE_KHR;
                eglSurfaceAttribList[index++] = EGL_GL_COLORSPACE_DISPLAY_P3_PASSTHROUGH_EXT;
            }
            if (isProtected) {
                eglSurfaceAttribList[index++] = EGL_PROTECTED_CONTENT_EXT;
                eglSurfaceAttribList[index] = EGL14.EGL_TRUE;
            }
            // turn our SurfaceControl into a Surface
            mEglSurface = EGL14.eglCreateWindowSurface(mEglDisplay, mEglConfig, mSurface,
                    eglSurfaceAttribList, 0);
            if (mEglSurface == null || mEglSurface == EGL14.EGL_NO_SURFACE) {
                mEglSurface = null;
                logEglError("eglCreateWindowSurface");
                return false;
            }
        }
        return true;
    }

    private void destroyEglSurface() {
        if (mEglSurface != null) {
            if (!EGL14.eglDestroySurface(mEglDisplay, mEglSurface)) {
                logEglError("eglDestroySurface");
            }
            mEglSurface = null;
        }
    }

    private void destroySurface() {
        if (mSurfaceControl != null) {
            mSurfaceLayout.dispose();
            mSurfaceLayout = null;
            mTransaction.remove(mSurfaceControl).apply();
            if (mSurface != null) {
                mSurface.release();
                mSurface = null;
            }

            if (mBLASTSurfaceControl != null) {
                mBLASTSurfaceControl.release();
                mBLASTSurfaceControl = null;
                mBLASTBufferQueue.destroy();
                mBLASTBufferQueue = null;
            }

            mSurfaceControl = null;
            mSurfaceVisible = false;
            mSurfaceAlpha = 0f;
        }
    }

    private boolean showSurface(float alpha) {
        if (mSurfaceControl == null) {
            return false;
        }
        if (!mSurfaceVisible || mSurfaceAlpha != alpha) {
            mTransaction.setLayer(mSurfaceControl, ELECTRON_BEAM_LAYER)
                    .setAlpha(mSurfaceControl, alpha)
                    .show(mSurfaceControl)
                    .apply();
            mSurfaceVisible = true;
            mSurfaceAlpha = alpha;
        }
        return true;
    }

    private boolean attachEglContext() {
        if (mEglSurface == null || mEglContext == null) {
            return false;
        }
        if (!EGL14.eglMakeCurrent(mEglDisplay, mEglSurface, mEglSurface, mEglContext)) {
            logEglError("eglMakeCurrent");
            return false;
        }
        return true;
    }

    private void detachEglContext() {
        if (mEglDisplay != null) {
            EGL14.eglMakeCurrent(mEglDisplay,
                    EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
        }
    }

    private void destroyEglContext() {
        if (mEglDisplay != null && mEglContext != null) {
            EGL14.eglDestroyContext(mEglDisplay, mEglContext);
            mEglContext = null;
        }
    }

    /**
     * Interpolates a value in the range 0 .. 1 along a sigmoid curve
     * yielding a result in the range 0 .. 1 scaled such that:
     * scurve(0) == 0, scurve(0.5) == 0.5, scurve(1) == 1.
     */
    private static float scurve(float value, float s) {
        // A basic sigmoid has the form y = 1.0f / FloatMap.exp(-x * s).
        // Here we take the input datum and shift it by 0.5 so that the
        // domain spans the range -0.5 .. 0.5 instead of 0 .. 1.
        final float x = value - 0.5f;

        // Next apply the sigmoid function to the scaled value
        // which produces a value in the range 0 .. 1 so we subtract
        // 0.5 to get a value in the range -0.5 .. 0.5 instead.
        final float y = sigmoid(x, s) - 0.5f;

        // To obtain the desired boundary conditions we need to scale
        // the result so that it fills a range of -1 .. 1.
        final float v = sigmoid(0.5f, s) - 0.5f;

        // And finally remap the value back to a range of 0 .. 1.
        return y / v * 0.5f + 0.5f;
    }

    private static float sigmoid(float x, float s) {
        return 1.0f / (1.0f + (float) Math.exp(-x * s));
    }

    /**
     * GLSL-style smoothstep: 0 below edge0, 1 above edge1, smooth Hermite in between.
     */
    private static float smoothstep(float edge0, float edge1, float x) {
        float t = (x - edge0) / (edge1 - edge0);
        t = Math.max(0.0f, Math.min(1.0f, t));
        return t * t * (3.0f - 2.0f * t);
    }

    private static FloatBuffer createNativeFloatBuffer(int size) {
        ByteBuffer bb = ByteBuffer.allocateDirect(size * 4);
        bb.order(ByteOrder.nativeOrder());
        return bb.asFloatBuffer();
    }

    private static void logEglError(String func) {
        Slog.e(TAG, func + " failed: error " + EGL14.eglGetError(), new Throwable());
    }

    private static boolean checkGlErrors(String func) {
        boolean hadError = false;
        int error;
        while ((error = GLES20.glGetError()) != GLES20.GL_NO_ERROR) {
            Slog.e(TAG, func + " failed: error " + error, new Throwable());
            hadError = true;
        }
        return hadError;
    }

    @Override
    public void dump(PrintWriter pw) {
        pw.println();
        pw.println("Electron Beam State:");
        pw.println("  mPrepared=" + mPrepared);
        pw.println("  mCreatedResources=" + mCreatedResources);
        pw.println("  mMode=" + mMode);
        pw.println("  mDisplayLayerStack=" + mDisplayLayerStack);
        pw.println("  mDisplayWidth=" + mDisplayWidth);
        pw.println("  mDisplayHeight=" + mDisplayHeight);
        pw.println("  mSwapAxes=" + mSwapAxes);
        pw.println("  mPowerButtonY=" + mPowerButtonY);
        pw.println("  mAccentColor=#" + Integer.toHexString(mAccentColor));
        pw.println("  mGrainCount=" + mGrainCount);
        pw.println("  mSurfaceVisible=" + mSurfaceVisible);
        pw.println("  mSurfaceAlpha=" + mSurfaceAlpha);
    }

    /**
     * Keeps a surface aligned with the natural orientation of the device.
     * Updates the position and transformation of the matrix whenever the display
     * is rotated.  This is a little tricky because the display transaction
     * callback can be invoked on any thread, not necessarily the thread that
     * owns the electron beam.
     */
    private static final class NaturalSurfaceLayout implements DisplayTransactionListener {
        private final DisplayManagerInternal mDisplayManagerInternal;
        private final int mDisplayId;
        private SurfaceControl mSurfaceControl;

        public NaturalSurfaceLayout(DisplayManagerInternal displayManagerInternal,
                int displayId, SurfaceControl surfaceControl) {
            mDisplayManagerInternal = displayManagerInternal;
            mDisplayId = displayId;
            mSurfaceControl = surfaceControl;
            mDisplayManagerInternal.registerDisplayTransactionListener(this);
        }

        public void dispose() {
            synchronized (this) {
                mSurfaceControl = null;
            }
            mDisplayManagerInternal.unregisterDisplayTransactionListener(this);
        }

        @Override
        public void onDisplayTransaction(Transaction t) {
            synchronized (this) {
                if (mSurfaceControl == null) {
                    return;
                }

                DisplayInfo displayInfo = mDisplayManagerInternal.getDisplayInfo(mDisplayId);
                if (displayInfo == null) {
                    // displayInfo can be null if the associated display has been removed. There
                    // is a delay between the display being removed and ElectronBeam being
                    // dismissed.
                    return;
                }

                switch (displayInfo.rotation) {
                    case Surface.ROTATION_0:
                        t.setPosition(mSurfaceControl, 0, 0);
                        t.setMatrix(mSurfaceControl, 1, 0, 0, 1);
                        break;
                    case Surface.ROTATION_90:
                        t.setPosition(mSurfaceControl, 0, displayInfo.logicalHeight);
                        t.setMatrix(mSurfaceControl, 0, -1, 1, 0);
                        break;
                    case Surface.ROTATION_180:
                        t.setPosition(mSurfaceControl, displayInfo.logicalWidth,
                                displayInfo.logicalHeight);
                        t.setMatrix(mSurfaceControl, -1, 0, 0, -1);
                        break;
                    case Surface.ROTATION_270:
                        t.setPosition(mSurfaceControl, displayInfo.logicalWidth, 0);
                        t.setMatrix(mSurfaceControl, 0, 1, -1, 0);
                        break;
                }
            }
        }
    }
}
