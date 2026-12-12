#version 450
// Clean-room Tier-1 Liquid Glass Dual-Kawase 5-tap downsample fragment shader.
// Runs in a graphics render pass (not compute) to preserve Arm Mali AFBC tile compression.
layout(set = 0, binding = 0) uniform sampler2D uSource;
layout(push_constant) uniform KawaseParams {
    vec2 halfPixel;
    float offset;
    float _pad;
} pc;
layout(location = 0) in vec2 vUv;
layout(location = 0) out vec4 outColor;

void main() {
    vec2 d = pc.halfPixel * pc.offset;
    vec4 sum = texture(uSource, vUv) * 4.0;
    sum += texture(uSource, vUv - d);
    sum += texture(uSource, vUv + d);
    sum += texture(uSource, vUv + vec2(d.x, -d.y));
    sum += texture(uSource, vUv - vec2(d.x, -d.y));
    outColor = sum * 0.125;
}
