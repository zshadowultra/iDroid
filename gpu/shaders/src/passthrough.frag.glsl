#version 450
// Clean-room transparent-safe fragment quarantine fallback shader for warm-bad.txt pipelines.
layout(location = 0) out vec4 outColor;

void main() {
    outColor = vec4(0.0, 0.0, 0.0, 0.0);
}
