#version 450
// Clean-room safe replacement for fixed_frag_lph_cph (reims-vgpu #472 TwoPlaneBlend).
// Avoids dual-source blend / unsupported subpass self-read on mobile Vulkan GPUs.
layout(set = 0, binding = 0) uniform sampler2D uPlaneA;
layout(set = 0, binding = 1) uniform sampler2D uPlaneB;
layout(push_constant) uniform BlendParams {
    float alpha;
    float premultiplied;
} pc;
layout(location = 0) in vec2 vUv;
layout(location = 0) out vec4 outColor;

void main() {
    vec4 a = texture(uPlaneA, vUv);
    vec4 b = texture(uPlaneB, vUv);
    float factor = clamp(pc.alpha, 0.0, 1.0);
    outColor = mix(a, b, factor);
}
