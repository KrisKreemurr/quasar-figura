#version 330
#extension GL_ARB_separate_shader_objects : require
// Quasar MC: Figura avatars on the GPU. Vanilla 26.4 entity.vsh, but the mesh is uploaded once in each part's own
// space and every vertex is moved here by its part's matrix (and gets its part's color, light, overlay and UV
// transform). Skinned meshes are uploaded in their armature's rest space with up to 4 bone influences and bent here
// (linear blend, or dual quaternions for "Preserve Volume" meshes), the same math as SkinnedMesh.deform on the CPU.
// The CPU only sends the small per-part and per-bone tables. Fragment shader: vanilla core/entity.

#if defined(PER_FACE_LIGHTING) || !defined(NO_CARDINAL_LIGHTING)
#include <minecraft:light.glsl>
#endif
#include <minecraft:fog.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>
#include <minecraft:sample_lightmap.glsl>

layout(location = 0) in vec3 Position;
layout(location = 1) in vec2 UV0;
layout(location = 2) in vec3 Normal;
layout(location = 3) in int PartIndex;
layout(location = 4) in ivec4 BoneIndex;
layout(location = 5) in vec4 BoneWeight;

struct FiguraPart {
    mat4 Pose;          // part space -> camera-relative world; all zero = part hidden this draw
    vec4 Color;         // rgb tint (incl. colored light), alpha
    ivec4 LightOverlay; // block light, sky light, overlay u, overlay v
    vec4 Uv0;           // u' = dot(Uv0.xy, uv) + Uv0.z  (texture size and the part's UV matrix folded in); w = skinning mode
    vec4 Uv1;           // v' = dot(Uv1.xy, uv) + Uv1.z
};

struct FiguraBone {
    mat4 Skin;  // armature space: current transform x inverse rest transform
    vec4 Real;  // the same as a unit dual quaternion (rotation) ...
    vec4 Dual;  // ... and its dual part (translation)
    vec4 Scale; // per-axis scale (xyz)
};

layout(std140) uniform FiguraParts {
    FiguraPart Parts[504];
};

layout(std140) uniform FiguraBones {
    FiguraBone Bones[256];
};

#if !defined(NO_OVERLAY) && !defined(OIT_ALPHA_ONLY)
uniform sampler2D Sampler1;
#endif

#if !defined(EMISSIVE) && !defined(OIT_ALPHA_ONLY)
uniform sampler2D Sampler2;
#endif

layout(location = 0) out float sphericalVertexDistance;
layout(location = 1) out float cylindricalVertexDistance;

#ifdef PER_FACE_LIGHTING
layout(location = 2) out vec4 vertexPerFaceColorBack;
layout(location = 3) out vec4 vertexPerFaceColorFront;
#else
layout(location = 2) out vec4 vertexColor;
#endif

#ifndef EMISSIVE
layout(location = 4) out vec4 lightMapColor;
#endif

#ifndef NO_OVERLAY
layout(location = 5) out vec4 overlayColor;
#endif

layout(location = 6) out vec2 texCoord0;
// Quasium's player-shadow data pass reads these (its fragment shader replaces the entity one there)
layout(location = 8) out vec3 quasiumPos;
layout(location = 9) out vec3 quasiumNormal;
// lit-shadows-2 (gpu_avatar_lit.fsh): the share of this part's light a sun shadow can't take away (block light)
layout(location = 10) out float quasarSunFloor;
// avatar-light-1 (gpu_avatar_lit.fsh): the part colour before vanilla's two fixed entity lights, so lit avatars can be
// lit by the sun instead
layout(location = 11) out vec4 quasarRawColor;

// linear blend skinning
void skinLinear(inout vec3 p, inout vec3 n) {
    mat4 m = Bones[BoneIndex.x].Skin * BoneWeight.x
           + Bones[BoneIndex.y].Skin * BoneWeight.y
           + Bones[BoneIndex.z].Skin * BoneWeight.z
           + Bones[BoneIndex.w].Skin * BoneWeight.w;
    p = (m * vec4(p, 1.0)).xyz;
    n = mat3(m) * n;
}

// dual quaternion skinning (rotations blended, so bent and twisted joints keep their volume)
void skinDualQuat(inout vec3 p, inout vec3 n) {
    vec4 first = Bones[BoneIndex.x].Real;
    vec4 r = vec4(0.0), d = vec4(0.0);
    vec3 s = vec3(0.0);
    for (int k = 0; k < 4; k++) {
        float w = BoneWeight[k];
        if (w <= 0.0) continue;
        FiguraBone b = Bones[BoneIndex[k]];
        // keep every rotation on the same side as the first one, so blends take the short way around
        float ws = dot(b.Real, first) < 0.0 ? -w : w;
        r += ws * b.Real;
        d += ws * b.Dual;
        s += w * b.Scale.xyz;
    }
    float len = length(r);
    if (len < 1e-12) return;
    r /= len;
    d /= len;
    // translation = 2 * dual * conjugate(real)
    vec3 t = 2.0 * (-d.w * r.xyz + r.w * d.xyz + cross(r.xyz, d.xyz));
    // rotation matrix (columns), scale applied before the rotation like in the skin matrices
    mat3 rot = mat3(
        1.0 - 2.0 * (r.y * r.y + r.z * r.z), 2.0 * (r.x * r.y + r.z * r.w), 2.0 * (r.x * r.z - r.y * r.w),
        2.0 * (r.x * r.y - r.z * r.w), 1.0 - 2.0 * (r.x * r.x + r.z * r.z), 2.0 * (r.y * r.z + r.x * r.w),
        2.0 * (r.x * r.z + r.y * r.w), 2.0 * (r.y * r.z - r.x * r.w), 1.0 - 2.0 * (r.x * r.x + r.y * r.y));
    p = rot * (s * p) + t;
    n = rot * (s * n);
}

void main() {
    FiguraPart part = Parts[PartIndex];
    vec3 p = Position;
    vec3 n = Normal;
    float mode = part.Uv0.w;
    float total = BoneWeight.x + BoneWeight.y + BoneWeight.z + BoneWeight.w;
    if (mode > 0.5 && total > 0.0) {
        if (mode > 1.5) skinDualQuat(p, n);
        else skinLinear(p, n);
    }

    vec4 pos = part.Pose * vec4(p, 1.0);
    // normals by the cofactor matrix (inverse transpose up to scale): right under non-uniform part scales too
    mat3 pm = mat3(part.Pose);
    mat3 cof = mat3(cross(pm[1], pm[2]), cross(pm[2], pm[0]), cross(pm[0], pm[1]));
    float det = dot(pm[0], cof[0]);
    vec3 normal = normalize(cof * n * (det < 0.0 ? -1.0 : 1.0) + vec3(0.0, 0.0, 1e-9));
    vec4 color = part.Color;
    quasarRawColor = color;

    gl_Position = ProjMat * ModelViewMat * pos;
    quasiumPos = pos.xyz;
    quasiumNormal = normal;

    sphericalVertexDistance = fog_spherical_distance(pos.xyz);
    cylindricalVertexDistance = fog_cylindrical_distance(pos.xyz);

#ifdef PER_FACE_LIGHTING
    vec2 light = minecraft_compute_light(Light0_Direction, Light1_Direction, normal);
    vertexPerFaceColorBack = minecraft_mix_light_separate(-light, color);
    vertexPerFaceColorFront = minecraft_mix_light_separate(light, color);
#elif defined(NO_CARDINAL_LIGHTING)
    vertexColor = color;
#else
    vertexColor = minecraft_mix_light(Light0_Direction, Light1_Direction, normal, color);
#endif

#if !defined(EMISSIVE) && !defined(OIT_ALPHA_ONLY)
    lightMapColor = sample_lightmap(Sampler2, part.LightOverlay.xy);
    vec3 blockOnly = sample_lightmap(Sampler2, ivec2(part.LightOverlay.x, 0)).rgb;
    float allMax = max(lightMapColor.r, max(lightMapColor.g, lightMapColor.b));
    quasarSunFloor = allMax > 1e-4 ? clamp(max(blockOnly.r, max(blockOnly.g, blockOnly.b)) / allMax, 0.0, 1.0) : 1.0;
#else
    quasarSunFloor = 1.0;
#endif

#if !defined(NO_OVERLAY) && !defined(OIT_ALPHA_ONLY)
    overlayColor = texelFetch(Sampler1, part.LightOverlay.zw, 0);
#endif

    texCoord0 = vec2(dot(part.Uv0.xy, UV0) + part.Uv0.z, dot(part.Uv1.xy, UV0) + part.Uv1.z);
}
