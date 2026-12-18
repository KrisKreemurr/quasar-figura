#version 330
#extension GL_ARB_separate_shader_objects : require
// Quasar MC lit-shadows-2: vanilla 26.4 entity.fsh for GPU-drawn Figura avatars in the main view, plus sun shade from
// Quasium's terrain shadow maps, looked up per pixel while the body is drawn (the same maps the terrain uses, so a
// tree's shade falls on a body exactly where it falls on the ground). Only the sun's share of the light dims (the
// vertex stage passes the block-light share), before fog. Players' shadows on bodies are not looked up here: the
// player map is a frame old and would crawl over a moving body.

#ifdef GLINT
#include <minecraft:globals.glsl>
#endif
#include <minecraft:fog.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:oit.glsl>

uniform sampler2D Sampler0;

#ifdef DISSOLVE
uniform sampler2D DissolveMaskSampler;
#endif

#ifdef GLINT
uniform sampler2D GlintSampler;
#endif

uniform sampler2D TerrainDepth;
uniform sampler2D TerrainDepth2;
uniform sampler2D FarDepth;
// character maps: a sharp sun map following each nearby player, drawn this frame from the pose on screen
uniform sampler2D Inset0;
uniform sampler2D Inset1;
uniform sampler2D Inset2;
uniform sampler2D Inset3;

// layout: Quasium's player_shadow.fsh ShadowUniforms
layout(std140) uniform ShadowUniforms {
    mat4 uInvViewProj;
    mat4 uShadowViewProj;
    vec4 uCamFrac;
    vec4 uParams;
    vec4 uScreen;
    vec4 uSun;
    vec4 uMap;
    vec4 uMap2;
    mat4 uTerrainViewProj;
    vec4 uTerrainParams;
    mat4 uTerrainViewProj2;
    mat4 uFarViewProj;
    vec4 uFarParams;
    vec4 uShadowTint;
    mat4 uInsetViewProj[4];
    vec4 uInsetParams;
    vec4 uBody;
    mat4 uEntViewProj;
    vec4 uEntParams;
    vec4 uInsetBody[4];   // self-shadow-toggle-1: each character map's body, camera-relative centre + half height
    vec4 uInsetRadius;    // and its radius; uBody.w = 1 skips a body's own map (Quasium "Self Shadows: Off")
    vec4 uFirstPerson;    // quasar-fp-1: x = on, y = head radius, z = below the eye, w = above the eye (blocks)
};
layout(std140) uniform BlockSolid { uvec4 solidBits[2048]; };
layout(std140) uniform BlockLeaves { uvec4 leafBits[2048]; };
layout(std140) uniform BlockSkyHi { uvec4 skyHiBits[2048]; };

layout(location = 0) in float sphericalVertexDistance;
layout(location = 1) in float cylindricalVertexDistance;
#ifdef PER_FACE_LIGHTING
layout(location = 2) in vec4 vertexPerFaceColorBack;
layout(location = 3) in vec4 vertexPerFaceColorFront;
#else
layout(location = 2) in vec4 vertexColor;
#endif

#ifndef EMISSIVE
layout(location = 4) in vec4 lightMapColor;
#endif

#ifndef NO_OVERLAY
layout(location = 5) in vec4 overlayColor;
#endif

layout(location = 6) in vec2 texCoord0;
#ifdef GLINT
layout(location = 7) in vec2 texCoordGlint;
#endif
layout(location = 8) in vec3 quasiumPos;
layout(location = 9) in vec3 quasiumNormal;
layout(location = 10) in float quasarSunFloor;
layout(location = 11) in vec4 quasarRawColor;

#ifndef OIT_ALPHA_ONLY
layout(location = 0) out vec4 fragColor;
#endif

bool mapBit(bool roofLayer, ivec3 c) {
    if (any(lessThan(c, ivec3(0))) || any(greaterThanEqual(c, ivec3(64)))) return false;
    int i = c.x + 64 * (c.z + 64 * c.y);
    int w = i >> 5;
    uint bit = 1u << uint(i & 31);
    uint word = roofLayer ? leafBits[w >> 2][w & 3] : solidBits[w >> 2][w & 3];
    return (word & bit) != 0u;
}

bool skyHiBit(ivec3 c) {
    if (any(lessThan(c, ivec3(0))) || any(greaterThanEqual(c, ivec3(64)))) return false;
    int i = c.x + 64 * (c.z + 64 * c.y);
    int w = i >> 5;
    return (skyHiBits[w >> 2][w & 3] & (1u << uint(i & 31))) != 0u;
}

float skyStepFactor(ivec3 c) {
    int step = (mapBit(true, c) ? 1 : 0) + (skyHiBit(c) ? 2 : 0);
    return step == 0 ? 1.0 : step == 1 ? 0.75 : step == 2 ? 0.4 : 0.0;
}

float skyShadowFactor(vec3 pos) {
    if (uMap.w < 0.5) return 1.0;
    vec3 m = pos + uCamFrac.xyz + uMap.xyz - 0.5;
    ivec3 b = ivec3(floor(m));
    vec3 f = m - floor(m);
    float sum = 0.0, wsum = 0.0;
    for (int i = 0; i < 8; i++) {
        ivec3 o = ivec3(i & 1, (i >> 1) & 1, (i >> 2) & 1);
        ivec3 c = b + o;
        if (mapBit(false, c)) continue;
        vec3 wv = mix(1.0 - f, f, vec3(o));
        float w = wv.x * wv.y * wv.z;
        sum += w * skyStepFactor(c);
        wsum += w;
    }
    if (wsum < 1e-4) return skyStepFactor(ivec3(floor(pos + uCamFrac.xyz + uMap.xyz)));
    return sum / wsum;
}

// bilinear-weighted PCF: a body sliding over the world-fixed map fades through a pixel edge instead of stepping
float mapCoverageSmooth(sampler2D map, mat4 viewProj, vec3 pos, float texel, float bias) {
    vec4 sc = viewProj * vec4(pos, 1.0);
    vec3 sn = sc.xyz / sc.w;
    if (abs(sn.x) >= 1.0 || abs(sn.y) >= 1.0) return 0.0;
    vec2 uv = 0.5 + 0.5 * sn.xy;
    float ref = sn.z + bias;
    vec2 g = uv / texel - 0.5;
    vec2 b = floor(g);
    vec2 f = g - b;
    float s00 = textureLod(map, (b + vec2(0.5, 0.5)) * texel, 0.0).r > ref ? 1.0 : 0.0;
    float s10 = textureLod(map, (b + vec2(1.5, 0.5)) * texel, 0.0).r > ref ? 1.0 : 0.0;
    float s01 = textureLod(map, (b + vec2(0.5, 1.5)) * texel, 0.0).r > ref ? 1.0 : 0.0;
    float s11 = textureLod(map, (b + vec2(1.5, 1.5)) * texel, 0.0).r > ref ? 1.0 : 0.0;
    return mix(mix(s00, s10, f.x), mix(s01, s11, f.x), f.y);
}

// terrain shade on a body (Quasium's bodyTerrainCoverage): offset off the surface grows as the sun grazes it
float bodyTerrainCoverage(vec3 p, vec3 nrm, float ndl) {
    if (!(uTerrainParams.y > 0.5 || uFarParams.y > 0.5)) return 0.0;
    float slope = 1.0 + 2.0 * (1.0 - ndl);
    float dist = length(p.xz);
    float nearW = uTerrainParams.y > 0.5 ? 1.0 - smoothstep(uMap2.y - 8.0, uMap2.y, dist) : 0.0;
    float tc = 0.0;
    if (nearW > 0.0) {
        vec3 q = p + nrm * uTerrainParams.z * slope;
        float a = mapCoverageSmooth(TerrainDepth, uTerrainViewProj, q, uTerrainParams.x, uParams.y);
        if (uTerrainParams.w > 0.0)
            a = mix(a, mapCoverageSmooth(TerrainDepth2, uTerrainViewProj2, q, uTerrainParams.x, uParams.y), uTerrainParams.w);
        tc += nearW * a;
    }
    float farFade = uFarParams.y > 0.5 ? 1.0 - smoothstep(uMap2.z - 16.0, uMap2.z, dist) : 0.0;
    if (farFade > 0.0) {
        vec3 q = p + nrm * uFarParams.z * slope;
        if (nearW < 1.0)
            tc += (1.0 - nearW) * farFade * mapCoverageSmooth(FarDepth, uFarViewProj, q, uFarParams.x, uFarParams.w);
        if (nearW > 0.0)
            tc = max(tc, farFade * mapCoverageSmooth(FarDepth, uFarViewProj, q, uFarParams.x, uFarParams.w * 160.0));
    }
    return tc;
}

// this pixel's camera-relative position and face direction, rebuilt from the depth (not from the vertex outputs: a
// replayed build is moved by the transform alone, so its vertex positions are those of the frame it was built in)
vec3 gPos, gNrm;

// 3x3 PCF one map pixel apart: one stray texel at a crease can't draw a line on its own
float insetLookup(sampler2D map, mat4 viewProj, vec3 pos, float ref0) {
    vec4 sc = viewProj * vec4(pos, 1.0);
    vec3 sn = sc.xyz / sc.w;
    if (abs(sn.x) >= 0.999 || abs(sn.y) >= 0.999) return 0.0;
    vec2 uv = 0.5 + 0.5 * sn.xy;
    float ref = sn.z + ref0;
    float t = uInsetParams.y;
    float hits = 0.0;
    for (int y = -1; y <= 1; y++)
        for (int x = -1; x <= 1; x++)
            hits += textureLod(map, uv + vec2(x, y) * t, 0.0).r > ref ? 1.0 : 0.0;
    return hits / 9.0;
}

// players' shadows on a body, its own included (an arm on the chest, hair on the back): Quasium's characterCoverage.
// lit-shadows-2d: pushed off along the FLAT face direction (a smooth normal points between the faces at a fold, where
// the push fell short and the neighbouring face shadowed a 1-pixel line along every crease), with more slope bias
// self-shadow-toggle-1: is camera-relative point p on character map i's own body (an upright cylinder around it)?
bool insetOwns(int i, vec3 p) {
    vec4 b = uInsetBody[i];
    if (b.w <= 0.0) return false;
    vec3 d = p - b.xyz;
    float r = uInsetRadius[i];
    return abs(d.y) < b.w && dot(d.xz, d.xz) < r * r;
}

float characterCoverage(vec3 p, vec3 flatN, float ndl) {
    int n = int(uInsetParams.x + 0.5);
    if (n <= 0) return 0.0;
    float fdl = max(dot(flatN, uSun.xyz), 0.05);
    float tanA = clamp(sqrt(max(0.0, 1.0 - fdl * fdl)) / fdl, 0.0, 4.0);
    // lit-shadows-2f: back to 2c's push and bias. 2d widened them for lines that turned out to be the shade gap fixed in
    // 2e; the wider push only lifted a close caster's shadow off small round parts under it
    vec3 q = p + flatN * uInsetParams.w * (1.0 + tanA);
    float bias = (0.008 + 0.012 * tanA) * uInsetParams.z;
    // each map holds one player's body: with self shadows off, a point inside that body skips that body's map, so only
    // the other players' maps shade it
    bool skipSelf = uBody.w > 0.5;
    float c = 0.0;
    if (!(skipSelf && insetOwns(0, p))) c = insetLookup(Inset0, uInsetViewProj[0], q, bias);
    if (n > 1 && !(skipSelf && insetOwns(1, p))) c = max(c, insetLookup(Inset1, uInsetViewProj[1], q, bias));
    if (n > 2 && !(skipSelf && insetOwns(2, p))) c = max(c, insetLookup(Inset2, uInsetViewProj[2], q, bias));
    if (n > 3 && !(skipSelf && insetOwns(3, p))) c = max(c, insetLookup(Inset3, uInsetViewProj[3], q, bias));
    return c;
}

// shadow debug view (Quasium "Shadow Debug", uBody.z): red = players' shadows (own body included), green = terrain and
// trees, blue = side turned away from the sun; white = sunlit. Set by quasarShade.
vec3 quasarDebug = vec3(0.0);

vec3 quasarShade() {
    if (uParams.x <= 0.0) return vec3(1.0);
    // the body's own smooth normal (the depth-rebuilt one is faceted); fall back to it if degenerate
    vec3 nrm = quasiumNormal;
    if (dot(nrm, nrm) < 1e-12) {
        if (dot(gNrm, gNrm) < 1e-20) return vec3(1.0);
        nrm = gNrm;
        if (dot(nrm, gPos) > 0.0) nrm = -nrm;
    }
    nrm = normalize(nrm);
    float ndl = dot(nrm, uSun.xyz);
    // lit-shadows-2b: the side turned away from the sun is in the body's own shadow (vanilla's entity lighting comes
    // from two fixed directions, not the sun, so it never darkened a back turned to the sun); soft at the terminator
    // avatar-light-1: a soft sun falloff (wrap lighting) instead of a hard terminator. With the sun near overhead the
    // front, back and sides are all nearly edge-on to it; the old -0.10..0.15 ramp put them half in shade, on top of
    // vanilla's two fixed lights (which dim every side face to ~60%). Faces now darken gradually as they turn away.
    float away = 1.0 - smoothstep(-0.35, 0.75, ndl);
    float cov = away;
    vec3 flatN = dot(gNrm, gNrm) > 1e-20 ? normalize(gNrm) : nrm;
    if (dot(flatN, gPos) > 0.0) flatN = -flatN; // the visible face's outward side faces the camera
    // lit-shadows-2e: looked up on every side, not only the sunward one. Faces edge-on to the sun (every crease) sat
    // between the two: only part of the back-side shade and no tree shade, a bright line on a body standing in shade
    if (uBody.z > 0.5) {
        quasarDebug = vec3(characterCoverage(gPos, flatN, max(ndl, 0.08)), bodyTerrainCoverage(gPos, nrm, max(ndl, 0.08)), away);
        return vec3(1.0);
    }
    if (cov < 1.0) cov = max(cov, characterCoverage(gPos, flatN, max(ndl, 0.08)));
    if (cov < 1.0) cov = max(cov, bodyTerrainCoverage(gPos, nrm, max(ndl, 0.08)));
    if (cov <= 0.0) return vec3(1.0);
    // indoors / in caves the sun reaches no side at all: no shade either way (sky light fade)
    cov *= skyShadowFactor(gPos + nrm * 0.5);
    vec3 shade = 1.0 - uParams.x * cov * (1.0 - uShadowTint.rgb);
    // a little more light on faces turned up to the sky than on faces turned to the ground
    shade *= 0.95 + 0.05 * nrm.y;
    return max(shade, vec3(quasarSunFloor));
}

// avatar-light-1: how much the sun model replaces vanilla's fixed entity lights. Full outdoors by day; back to vanilla
// indoors, in caves and when there's no sun or moon to shade with (no pop at dusk: it follows the shade strength)
float quasarSunLit() {
    if (uParams.x <= 0.0) return 0.0;
    vec3 nrm = quasiumNormal;
    if (dot(nrm, nrm) < 1e-12) return 0.0;
    nrm = normalize(nrm);
    return clamp(uParams.x / 0.15, 0.0, 1.0) * skyShadowFactor(gPos + nrm * 0.5);
}

vec4 calculateFinalColor(vec4 color) {
    #ifndef NO_OVERLAY
    color.rgb = mix(overlayColor.rgb, color.rgb, overlayColor.a);
    #endif

    #ifndef EMISSIVE
    color *= lightMapColor;
    color.rgb *= quasarShade(); // only lit (non-emissive) surfaces lose sunlight
    if (uBody.z > 0.5) {
        float d = max(quasarDebug.r, max(quasarDebug.g, quasarDebug.b));
        color.rgb = mix(vec3(0.92), quasarDebug, d);
    }
    #endif

    #ifdef GLINT
    vec4 glintColor = GlintAlpha * texture(GlintSampler, texCoordGlint);
    // Matches BlendFuntion.GLINT
    color.rgb += glintColor.rgb * glintColor.rgb;
    #endif

    color = apply_fog(color, sphericalVertexDistance, cylindricalVertexDistance, FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd, FogColor);

    #ifdef OIT_ACCUMULATE
    color = sampleColorForAccumulation(color);
    #endif

    return color;
}

void main() {
    // before any discard (derivatives)
    vec2 ndc = gl_FragCoord.xy / uScreen.xy * 2.0 - 1.0;
    vec4 p4 = uInvViewProj * vec4(ndc, gl_FragCoord.z, 1.0);
    gPos = p4.xyz / p4.w;
    gNrm = cross(dFdx(gPos), dFdy(gPos));

    // quasar-fp-1: Quasium's first person draws your whole body; the head (and hair, hat) around the camera is
    // skipped here, per pixel, so the body and the shadow can share one full build
    if (uFirstPerson.x > 0.5 && dot(gPos.xz, gPos.xz) < uFirstPerson.y * uFirstPerson.y
            && gPos.y > -uFirstPerson.z && gPos.y < uFirstPerson.w) discard;

    vec4 color = texture(Sampler0, texCoord0);

    #ifdef OIT_ADDITIVE
    color.a = min(0.99, color.a);
    #endif

    #ifdef ALPHA_CUTOUT
    if (color.a < ALPHA_CUTOUT) {
        discard;
    }
    #endif

    #ifdef PER_FACE_LIGHTING
    vec4 faceVertexColor = gl_FrontFacing ? vertexPerFaceColorFront : vertexPerFaceColorBack;
    #else
    vec4 faceVertexColor = vertexColor;
    #endif

    #ifdef DISSOLVE
    if (faceVertexColor.a < texture(DissolveMaskSampler, texCoord0).a) {
        discard;
    }
    // The dissolve effect entirely replaces translucency
    faceVertexColor.a = 1.0;
    #endif

    #ifndef EMISSIVE
    // avatar-light-1: outdoors, drop vanilla's two fixed entity lights (tops bright, every side ~60%) and let the sun
    // shading below do the lighting, like a shaderpack does
    if (uBody.z < 0.5) {
        float sunLit = quasarSunLit();
        if (sunLit > 0.0) faceVertexColor.rgb = mix(faceVertexColor.rgb, quasarRawColor.rgb, sunLit);
    }
    #endif
    color *= faceVertexColor * ColorModulator;

    #ifdef GLINT
    color.a = max(color.a, GlintAlpha);
    #endif

    #ifdef OIT_ALPHA_ONLY
    executeAlphaOnlyPhase(gl_FragCoord.z, color.a);
    #else
    fragColor = calculateFinalColor(color);
    #endif
}
