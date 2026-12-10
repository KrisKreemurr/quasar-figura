#version 330
#extension GL_ARB_separate_shader_objects : require
// Quasar MC: Figura avatars on the GPU. Vanilla 26.3 entity.vsh, but the mesh is uploaded once in each part's own
// space and every vertex is moved here by its part's matrix (and gets its part's color, light, overlay and UV
// transform). The CPU only sends the small per-part table each draw. Fragment shader: vanilla core/entity.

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

struct FiguraPart {
    mat4 Pose;          // part space -> camera-relative world; all zero = part hidden this draw
    vec4 Color;         // rgb tint (incl. colored light), alpha
    ivec4 LightOverlay; // block light, sky light, overlay u, overlay v
    vec4 Uv0;           // u' = dot(Uv0.xy, uv) + Uv0.z  (texture size and the part's UV matrix folded in)
    vec4 Uv1;           // v' = dot(Uv1.xy, uv) + Uv1.z
};

layout(std140) uniform FiguraParts {
    FiguraPart Parts[504];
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

void main() {
    FiguraPart part = Parts[PartIndex];
    vec4 pos = part.Pose * vec4(Position, 1.0);
    vec3 normal = normalize(mat3(part.Pose) * Normal + vec3(0.0, 0.0, 1e-9));
    vec4 color = part.Color;

    gl_Position = ProjMat * ModelViewMat * pos;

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
#endif

#if !defined(NO_OVERLAY) && !defined(OIT_ALPHA_ONLY)
    overlayColor = texelFetch(Sampler1, part.LightOverlay.zw, 0);
#endif

    texCoord0 = vec2(dot(part.Uv0.xy, UV0) + part.Uv0.z, dot(part.Uv1.xy, UV0) + part.Uv1.z);
}
