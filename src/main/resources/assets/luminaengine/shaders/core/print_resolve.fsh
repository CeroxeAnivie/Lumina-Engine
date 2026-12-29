#version 330
#moj_import <luminaengine:weather_field.glsl>
#moj_import <luminaengine:print_response.glsl>
uniform sampler2D InSampler;
uniform sampler2D SceneSampler;
in vec2 texCoord;
out vec4 fragColor;
void main() {
    ivec2 pixel=ivec2(gl_FragCoord.xy);
    vec4 lens=texture(InSampler,texCoord);
    vec2 response=vec2(1.+3.*lens.a,Finish.y);
    vec4 scene=texelFetch(SceneSampler,pixel,0);
    fragColor = vec4(printResponse(scene.rgb,lens.rgb,response.x,response.y), scene.a);
}
