#version 140

in mediump vec2 var_texcoord0;
in lowp vec4 var_color;
in lowp vec3 var_darkcolor;

out vec4 out_fragColor;

uniform mediump sampler2D texture_sampler;
uniform fs_uniforms
{
    mediump vec4 tint;
    mediump vec4 tint_offset;
};

void main()
{
    mediump vec4 tex = texture(texture_sampler, var_texcoord0.xy);
    mediump vec4 light = var_color * tint;
    mediump float alpha = tex.a * light.a;
    mediump vec3 rgb = (tex.rgb * light.rgb + (vec3(tex.a) - tex.rgb) * var_darkcolor) * light.a + tint_offset.rgb * alpha;
    out_fragColor = vec4(rgb, alpha);
}
