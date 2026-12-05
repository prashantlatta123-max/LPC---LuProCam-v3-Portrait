#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;

in vec2 vTexCoord;
out vec4 fragColor;

uniform samplerExternalOES uCameraTexture;
uniform mediump sampler3D uLutTexture;
uniform int uUseLut;
uniform float uLutIntensity;
uniform vec2 uTexelSize;

// Exposure & Tone
uniform float uEvOffset;
uniform float uWarmth;
uniform float uTint;
uniform float uContrast;
uniform float uHighlightRoll;
uniform float uShadowLift;
uniform int uMonoMode;

// Snapseed Ambiance (-1.0 to 1.0)
uniform float uAmbiance;

// Live 8-Color HSL Mixer (with fast-path skip flag)
uniform int uHasHsl;
uniform vec3 uHslAdjust[8];

// Split Toning
uniform float uSplitHiHue;
uniform float uSplitHiSat;
uniform float uSplitShHue;
uniform float uSplitShSat;

// Film Grain & Vignette
uniform float uGrain;
uniform float uVignette;
uniform float uTime;

// Live Portrait Preview (Zero-lag Mali-G52 soft edge hint; OFF during capture for true AI bokeh)
uniform int uPortraitPreview;
uniform float uPortraitBlur;

// Live Pro Overlays (Preview only; automatically OFF during photo/video capture)
uniform int uShowZebra;
uniform int uShowFocusPeaking;
uniform vec3 uPeakingColor;
uniform int uShowLoupe;
uniform vec2 uFocusPoint;

vec3 rgb2hsl(vec3 c) {
    float maxC = max(max(c.r, c.g), c.b);
    float minC = min(min(c.r, c.g), c.b);
    float l = (maxC + minC) * 0.5;
    float s = 0.0;
    float h = 0.0;
    float d = maxC - minC;
    if (d > 0.0005) {
        s = l > 0.5 ? d / (2.0 - maxC - minC) : d / (maxC + minC);
        if (maxC == c.r) {
            h = (c.g - c.b) / d + (c.g < c.b ? 6.0 : 0.0);
        } else if (maxC == c.g) {
            h = (c.b - c.r) / d + 2.0;
        } else {
            h = (c.r - c.g) / d + 4.0;
        }
        h *= 0.1666667;
    }
    return vec3(h, s, l);
}

float hue2rgb(float p, float q, float t) {
    if (t < 0.0) t += 1.0;
    if (t > 1.0) t -= 1.0;
    if (t < 0.1666667) return p + (q - p) * 6.0 * t;
    if (t < 0.5) return q;
    if (t < 0.6666667) return p + (q - p) * (0.6666667 - t) * 6.0;
    return p;
}

vec3 hsl2rgb(vec3 hsl) {
    float h = hsl.x, s = hsl.y, l = hsl.z;
    if (s <= 0.0005) return vec3(l);
    float q = l < 0.5 ? l * (1.0 + s) : l + s - l * s;
    float p = 2.0 * l - q;
    return vec3(
        hue2rgb(p, q, h + 0.3333333),
        hue2rgb(p, q, h),
        hue2rgb(p, q, h - 0.3333333)
    );
}

float bandWeight(float h, float center, float width) {
    float d = abs(h - center);
    d = min(d, 1.0 - d);
    return smoothstep(width, 0.0, d);
}

vec3 apply8ColorHSL(vec3 rgb) {
    vec3 hsl = rgb2hsl(rgb);
    if (hsl.y < 0.025) return rgb;

    float centers[8] = float[8](0.0, 0.083, 0.166, 0.333, 0.500, 0.630, 0.760, 0.880);
    float widths[8]  = float[8](0.085, 0.085, 0.100, 0.160, 0.140, 0.140, 0.130, 0.120);

    vec3 totalAdj = vec3(0.0);
    for (int i = 0; i < 8; i++) {
        float w = bandWeight(hsl.x, centers[i], widths[i]);
        totalAdj += uHslAdjust[i] * w;
    }

    hsl.x = fract(hsl.x + totalAdj.x * 0.15);
    hsl.y = clamp(hsl.y * (1.0 + totalAdj.y), 0.0, 1.0);
    hsl.z = clamp(hsl.z + totalAdj.z * 0.24 * hsl.y, 0.0, 1.0);
    return hsl2rgb(hsl);
}

float rand(vec2 co) {
    return fract(sin(dot(co.xy, vec2(12.9898, 78.233))) * 43758.5453);
}

vec3 processColor(vec2 uv) {
    vec3 col = texture(uCameraTexture, uv).rgb;

    if (abs(uEvOffset) > 0.005) {
        col *= exp2(uEvOffset * 0.35);
    }

    col.r *= (1.0 + uWarmth * 0.14 + uTint * 0.06);
    col.g *= (1.0 - uTint * 0.08);
    col.b *= (1.0 - uWarmth * 0.14 + uTint * 0.06);
    col = clamp(col, 0.0, 1.0);

    float luma = dot(col, vec3(0.2126, 0.7152, 0.0722));
    float shadowMask = 1.0 - smoothstep(0.0, 0.45, luma);
    float hiMask = smoothstep(0.55, 1.0, luma);
    col += vec3(uShadowLift * 0.11 * shadowMask);
    col -= vec3(uHighlightRoll * 0.11 * hiMask * (col - 0.5));
    vec3 scurve = col * col * (3.0 - 2.0 * col);
    col = clamp(mix(col, scurve, clamp(uContrast, -0.5, 0.6)), 0.0, 1.0);

    if (abs(uAmbiance) > 0.008) {
        vec2 off = uTexelSize * 3.0;
        vec3 blur = (
            texture(uCameraTexture, uv + off).rgb +
            texture(uCameraTexture, uv - off).rgb
        ) * 0.5;
        float blurLuma = dot(blur, vec3(0.2126, 0.7152, 0.0722));
        float detail = luma - blurLuma;
        float midMask = 1.0 - abs(luma - 0.5) * 2.0;
        col += vec3(detail * uAmbiance * 0.85 * (0.4 + 0.6 * midMask));
        float maxC = max(col.r, max(col.g, col.b));
        float minC = min(col.r, min(col.g, col.b));
        float vibAmt = uAmbiance * 0.44 * (1.0 - (maxC - minC));
        float newLuma = dot(col, vec3(0.2126, 0.7152, 0.0722));
        col = mix(vec3(newLuma), col, 1.0 + vibAmt);
        col += vec3(max(0.0, uAmbiance) * 0.05 * shadowMask);
        col = clamp(col, 0.0, 1.0);
    }

    if (uHasHsl == 1) {
        col = apply8ColorHSL(col);
    }

    if (uSplitHiSat > 0.005 || uSplitShSat > 0.005) {
        float splitLuma = dot(col, vec3(0.2126, 0.7152, 0.0722));
        if (uSplitHiSat > 0.005) {
            vec3 hiTint = hsl2rgb(vec3(uSplitHiHue, 0.85, 0.5));
            col = mix(col, col * (0.65 + 0.7 * hiTint), uSplitHiSat * smoothstep(0.45, 1.0, splitLuma) * 0.5);
        }
        if (uSplitShSat > 0.005) {
            vec3 shTint = hsl2rgb(vec3(uSplitShHue, 0.85, 0.5));
            col = mix(col, col * (0.65 + 0.7 * shTint), uSplitShSat * (1.0 - smoothstep(0.0, 0.55, splitLuma)) * 0.5);
        }
    }

    if (uUseLut == 1) {
        vec3 lutCol = texture(uLutTexture, col).rgb;
        col = mix(col, lutCol, uLutIntensity);
    }

    if (uMonoMode == 1) {
        float bw = dot(col, vec3(0.299, 0.587, 0.114));
        col = vec3(smoothstep(0.04, 0.96, bw));
    }

    if (uVignette > 0.005) {
        float dist = distance(uv, vec2(0.5));
        float vig = smoothstep(0.85, 0.25, dist * (1.0 + uVignette * 0.7));
        col *= mix(1.0, vig, uVignette * 0.8);
    }
    if (uGrain > 0.005) {
        float n = (rand(uv * 512.0 + vec2(uTime)) - 0.5) * uGrain * 0.14;
        col = clamp(col + vec3(n), 0.0, 1.0);
    }

    return clamp(col, 0.0, 1.0);
}

void main() {
    vec2 uv = vTexCoord;

    if (uShowLoupe == 1 && uv.x > 0.05 && uv.x < 0.35 && uv.y > 0.68 && uv.y < 0.92) {
        vec2 boxCenter = vec2(0.20, 0.80);
        vec2 local = (uv - boxCenter) * 0.25 + uFocusPoint;
        if (uv.x < 0.056 || uv.x > 0.344 || uv.y < 0.686 || uv.y > 0.914) {
            fragColor = vec4(1.0, 0.84, 0.04, 1.0);
            return;
        }
        fragColor = vec4(processColor(clamp(local, 0.0, 1.0)), 1.0);
        return;
    }

    vec3 col = processColor(uv);

    // Ultra-fast live Portrait depth-hint blur around outer frame (preview only)
    if (uPortraitPreview == 1 && uPortraitBlur > 0.02) {
        float dist = distance(uv, uFocusPoint);
        float edgeMask = smoothstep(0.26, 0.62, dist);
        if (edgeMask > 0.01) {
            vec2 stepOff = uTexelSize * (5.5 * uPortraitBlur * edgeMask);
            vec3 soft = (
                texture(uCameraTexture, uv + vec2( stepOff.x,  stepOff.y)).rgb +
                texture(uCameraTexture, uv + vec2(-stepOff.x,  stepOff.y)).rgb +
                texture(uCameraTexture, uv + vec2( stepOff.x, -stepOff.y)).rgb +
                texture(uCameraTexture, uv + vec2(-stepOff.x, -stepOff.y)).rgb
            ) * 0.25;
            col = mix(col, soft, edgeMask * 0.68);
        }
    }

    if (uShowFocusPeaking == 1) {
        vec2 t = uTexelSize * 1.5;
        float l = dot(texture(uCameraTexture, uv + vec2(-t.x, 0.0)).rgb, vec3(0.333));
        float r = dot(texture(uCameraTexture, uv + vec2( t.x, 0.0)).rgb, vec3(0.333));
        float u = dot(texture(uCameraTexture, uv + vec2(0.0, -t.y)).rgb, vec3(0.333));
        float d = dot(texture(uCameraTexture, uv + vec2(0.0,  t.y)).rgb, vec3(0.333));
        float edge = abs(r - l) + abs(d - u);
        if (edge > 0.22) {
            col = mix(col, uPeakingColor, 0.85);
        }
    }

    if (uShowZebra == 1) {
        float luma = dot(col, vec3(0.2126, 0.7152, 0.0722));
        if (luma > 0.94) {
            float stripe = step(0.5, fract((gl_FragCoord.x + gl_FragCoord.y) * 0.08 + uTime * 2.0));
            col = mix(col, vec3(stripe), 0.75);
        }
    }

    fragColor = vec4(col, 1.0);
}
