#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>
#include <minecraft:sample_lightmap.glsl>

layout(std140) uniform BorealiumParticleCamera {
    vec4 BasisRightXYZ;
    vec4 BasisUpXYZ;
    vec4 BasisRightY;
    vec4 BasisUpY;
};

layout(location = 0) in vec3 InstPos;
layout(location = 1) in float InstSize;
layout(location = 2) in vec4 InstUvRect;
layout(location = 3) in vec4 InstColor;
layout(location = 4) in uint InstLightRoll;

uniform sampler2D Sampler2;

layout(location = 0) out vec2 bore_fogDistances;
layout(location = 1) out vec2 texCoord0;
layout(location = 2) out vec4 vertexColor;

void main() {
    // 4-vertex TRIANGLE_STRIP billboard matching vanilla QUADS corners and CCW winding:
    //   idx 0: (+1, -1), (u1, v1)  [vanilla corner 0]
    //   idx 1: (+1, +1), (u1, v0)  [vanilla corner 1]
    //   idx 2: (-1, -1), (u0, v1)  [vanilla corner 3]
    //   idx 3: (-1, +1), (u0, v0)  [vanilla corner 2]
    int idx = gl_VertexIndex & 3;
    float lx = ((idx & 2) == 0) ? 1.0 : -1.0;
    float ly = ((idx & 1) == 0) ? -1.0 : 1.0;

    uint rollU = InstLightRoll >> 17u;
    float rx = lx;
    float ry = ly;
    if (rollU != 0u) {
        int rollSigned = (rollU >= 16384u) ? (int(rollU) - 32768) : int(rollU);
        float angle = float(rollSigned) * (3.14159265358979323846 / 16383.0);
        float c = cos(angle);
        float s = sin(angle);
        rx = lx * c - ly * s;
        ry = lx * s + ly * c;
    }

    bool useLookatY = (InstLightRoll & 0x10000u) != 0u;
    vec3 right = useLookatY ? BasisRightY.xyz : BasisRightXYZ.xyz;
    vec3 up = useLookatY ? BasisUpY.xyz : BasisUpXYZ.xyz;

    vec3 pos = InstPos + (rx * right + ry * up) * InstSize;
    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);

    bore_fogDistances = vec2(fog_spherical_distance(pos), fog_cylindrical_distance(pos));
    texCoord0 = vec2(
        ((idx & 2) == 0) ? InstUvRect.y : InstUvRect.x,
        ((idx & 1) == 0) ? InstUvRect.w : InstUvRect.z
    );

    ivec2 uv2 = ivec2(int(InstLightRoll & 0xFFu), int((InstLightRoll >> 8u) & 0xFFu));
    vertexColor = InstColor * sample_lightmap(Sampler2, uv2);
}
