#version 300 es
layout(location = 0) in vec4 aPosition;
layout(location = 1) in vec4 aTexCoord;

uniform mat4 uTexMatrix;
uniform vec2 uCropScale; // Center-crop scale to guarantee ZERO aspect distortion

out vec2 vTexCoord;

void main() {
    gl_Position = aPosition;
    vec2 centered = (aTexCoord.xy - 0.5) * uCropScale + 0.5;
    vTexCoord = (uTexMatrix * vec4(centered, 0.0, 1.0)).xy;
}
