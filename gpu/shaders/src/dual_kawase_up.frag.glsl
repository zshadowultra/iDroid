#version 450
// Clean-room Tier-1 Liquid Glass Dual-Kawase 9-tap upsample fragment shader.
// Replaces high-tap separable compute blurs while preserving Arm Mali AFBC compression.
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
    vec4 sum = texture(uSource, vUv + vec2(-d.x * 2.0, 0.0));
    sum += texture(uSource, vUv + vec2(-d.x, d.y)) * 2.0;
    sum += texture(uSource, vUv + vec2(0.0, d.y * 2.0));
    sum += texture(uSource, vUv + vec2(d.x, d.y)) * 2.0;
    sum += texture(uSource, vUv + vec2(d.x * 2.0, 0.0));
    sum += texture(uSource, vUv + vec2(d.x, -d.y)) * 2.0;
    sum += texture(uSource, vUv + vec2(0.0, -d.y * 2.0));
    sum += texture(uSource, vUv + vec2(-d.x, -d.y)) * 2.0;
    outColor = sum / 12.0;
}
