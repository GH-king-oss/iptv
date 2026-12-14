// AiTV S-curve strong tier (2026-12-15): real GLSL effect, replaces reliance on
// mpv's built-in sigmoid-upscaling scaler property (a no-op whenever a
// shader chain performs the scaling, e.g. RAVU/Anime4K, and at 1x).
//
// Math: normalized logistic contrast curve on luma, RGB scaled by the
// luma ratio so hue is preserved and endpoints stay fixed (0->0, 1->1,
// no highlight blowout / black crush beyond the curve itself).
// mpv's sigmoid-upscaling constants (center 0.75, slope 6.5) describe
// a scaling linearization transform, not a contrast curve: applied
// literally as contrast they would crush mid-gray 0.5 to ~0.19.
// This shader therefore uses the same logistic family with the pivot
// at mid-gray and a gentler tiered slope (k=5.19; softened 2026-12-15, user:
// color too deep), pivot at mid-gray, endpoints pinned.
//
// HOOK OUTPUT: runs at output resolution after any upscale/downscale
// roundtrip; ordered before CAS (also OUTPUT) in the chain list.

//!HOOK OUTPUT
//!BIND HOOKED
//!DESC AiTV S-curve strong (k=5.19)

float sigmoid_curve(float x) {
    // Normalized logistic: endpoints pinned, pivot at 0.5.
    float k = 5.19;
    float lo = 1.0 / (1.0 + exp(k * 0.5));
    float hi = 1.0 / (1.0 + exp(-k * 0.5));
    float y = 1.0 / (1.0 + exp(-k * (x - 0.5)));
    return clamp((y - lo) / (hi - lo), 0.0, 1.0);
}

vec4 hook() {
    vec4 col = HOOKED_tex(HOOKED_pos);
    float luma = dot(col.rgb, vec3(0.2126, 0.7152, 0.0722));
    float curved = sigmoid_curve(luma);
    float ratio = luma > 0.001 ? curved / luma : 1.0;
    return vec4(clamp(col.rgb * ratio, 0.0, 1.0), col.a);
}
