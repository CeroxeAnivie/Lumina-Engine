#version 450

layout(location = 0, binding = 0) uniform sampler2D InSampler;
layout(location = 1, binding = 1) uniform sampler2D DepthSampler;
layout(location = 2, binding = 2) uniform sampler2D NativeSampler;
layout(location = 0) out vec4 fragColor;

vec3 linearColor(vec3 v) {
    return mix(pow((v + 0.055) / 1.055, vec3(2.4)), v / 12.92, lessThanEqual(v, vec3(0.04045)));
}

vec3 displayColor(vec3 v) {
    v = max(v, 0.0);
    return mix(1.055 * pow(v, vec3(1.0 / 2.4)) - 0.055, v * 12.92, lessThanEqual(v, vec3(0.0031308)));
}

void main() {
    // GL main target is bottom-row first; imported D3D12 output is top-row first.
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    ivec2 nativePixel = ivec2(pixel.x, textureSize(InSampler, 0).y - 1 - pixel.y);
    vec4 world = texelFetch(InSampler, nativePixel, 0);
    vec4 background = texelFetch(NativeSampler, pixel, 0);
    float remain = 1.0 - clamp(world.a, 0.0, 1.0);
    fragColor = world.a <= 0.0 ? background :
        vec4(displayColor(world.rgb + linearColor(background.rgb) * remain), world.a + background.a * remain);
    gl_FragDepth = clamp(texelFetch(DepthSampler, nativePixel, 0).r, 0.0, 1.0);
}
