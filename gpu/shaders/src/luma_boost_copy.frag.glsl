#version 450
// Clean-room copy-safe luma_boost attachment read replacement resolving Adreno 750/830
// and Mali attachment self-read refusals (#2 / #3 / #6) without VK_EXT_attachment_feedback_loop.
layout(set = 0, binding = 0) uniform sampler2D uBackdropCopy;
layout(push_constant) uniform LumaParams {
    float boost;
    float clampMax;
} pc;
layout(location = 0) in vec2 vUv;
layout(location = 0) out vec4 outColor;

void main() {
    vec4 c = texture(uBackdropCopy, vUv);
    float luma = dot(c.rgb, vec3(0.2126, 0.7152, 0.0722));
    vec3 boosted = clamp(c.rgb + vec3(luma * pc.boost), 0.0, max(pc.clampMax, 1.0));
    outColor = vec4(boosted, c.a);
}
