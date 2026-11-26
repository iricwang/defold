// Copyright 2020-2026 The Defold Foundation
// Copyright 2014-2020 King
// Copyright 2009-2014 Ragnar Svensson, Christian Murray
// Licensed under the Defold License version 1.0 (the "License"); you may not use
// this file except in compliance with the License.
//
// You may obtain a copy of the License, together with FAQs at
// https://www.defold.com/license
//
// Unless required by applicable law or agreed to in writing, software distributed
// under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR
// CONDITIONS OF ANY KIND, either express or implied. See the License for the
// specific language governing permissions and limitations under the License.

// Companion Defold Native Extension extending defold-spine (4.10.2+) with
// real-time PointAttachment, SkeletonBounds hit-test/raycast/AABB, AnimationState
// empty-anim/track alpha/time_scale/range, Physics 4.2 live tuning/reset,
// constraint modulation, procedural bone offsets, and slot dark-color APIs.

#include <dmsdk/sdk.h>
#include <dmsdk/dlib/transform.h>
#include <dmsdk/dlib/vmath.h>
#include <dmsdk/gameobject/script.h>
#include <dmsdk/gamesys/gui.h>
#include <dmsdk/gui/gui.h>

#include "spine_pro_core.h"

#include <math.h>
#include <stdlib.h>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

namespace dmSpinePro
{
    using namespace dmVMath;

    static const char* SPINE_MODEL_EXT = "spinemodelc";

    // Self-contained ABI prefix verified against defold/extension-spine 4.10.2
    // (defold-spine/src/comp_spine_model.h: SpineModelComponent fields 0..5).
    struct SpineModelComponentPrefix
    {
        dmGameObject::HInstance m_Instance;
        dmTransform::Transform  m_Transform;
        dmVMath::Matrix4        m_World;
        void*                   m_Resource;
        spSkeleton*             m_SkeletonInstance;
        spAnimationState*       m_AnimationStateInstance;
    };

    static SpineModelComponentPrefix* CheckSpineComponent(lua_State* L, int index)
    {
        SpineModelComponentPrefix* component = 0;
        dmMessage::URL receiver;
        dmScript::GetComponentFromLua(L, index, SPINE_MODEL_EXT, 0, (void**)&component, &receiver);
        return component;
    }

    static Vector3 LocalToWorld(const SpineModelComponentPrefix* comp, float lx, float ly)
    {
        Vector4 p = comp->m_World * Point3(lx, ly, 0.0f);
        return Vector3(p.getX(), p.getY(), p.getZ());
    }

    static Vector3 WorldToLocal(const SpineModelComponentPrefix* comp, float wx, float wy)
    {
        Matrix4 inv = inverse(comp->m_World);
        Vector4 p = inv * Point3(wx, wy, 0.0f);
        return Vector3(p.getX(), p.getY(), p.getZ());
    }

    // spine.get_point(url, slot_name, [point_name]) -> world_pos (vector3), world_rot_deg (number)
    static int Lua_GetPoint(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 2);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        const char* slot_name = luaL_checkstring(L, 2);
        const char* point_name = lua_isstring(L, 3) ? lua_tostring(L, 3) : NULL;

        SpineProPointResult res = SpineProGetPoint(comp->m_SkeletonInstance, slot_name, point_name);
        if (!res.found)
        {
            lua_pushnil(L);
            lua_pushnil(L);
            return 2;
        }
        Vector3 world_pos = LocalToWorld(comp, res.x, res.y);
        dmScript::PushVector3(L, world_pos);
        lua_pushnumber(L, res.rotation);
        return 2;
    }

    // spine.hit_test(url, world_x, world_y) -> slot_name, attachment_name (or nil, nil)
    static int Lua_HitTest(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 2);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        float wx = (float)luaL_checknumber(L, 2);
        float wy = (float)luaL_checknumber(L, 3);
        Vector3 local = WorldToLocal(comp, wx, wy);

        SpineProHitResult res = SpineProHitTest(comp->m_SkeletonInstance, local.getX(), local.getY());
        if (!res.hit)
        {
            lua_pushnil(L);
            lua_pushnil(L);
            return 2;
        }
        lua_pushstring(L, res.slot_name ? res.slot_name : "");
        lua_pushstring(L, res.attachment_name ? res.attachment_name : "");
        return 2;
    }

    // spine.raycast(url, from_vec3, to_vec3) -> slot_name, attachment_name (or nil, nil)
    static int Lua_Raycast(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 2);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        Vector3* from = dmScript::CheckVector3(L, 2);
        Vector3* to = dmScript::CheckVector3(L, 3);
        Vector3 lf = WorldToLocal(comp, from->getX(), from->getY());
        Vector3 lt = WorldToLocal(comp, to->getX(), to->getY());

        SpineProHitResult res = SpineProRaycast(comp->m_SkeletonInstance, lf.getX(), lf.getY(), lt.getX(), lt.getY());
        if (!res.hit)
        {
            lua_pushnil(L);
            lua_pushnil(L);
            return 2;
        }
        lua_pushstring(L, res.slot_name ? res.slot_name : "");
        lua_pushstring(L, res.attachment_name ? res.attachment_name : "");
        return 2;
    }

    // spine.get_aabb(url) -> min_vec3, max_vec3 (or nil, nil)
    static int Lua_GetAABB(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 2);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        SpineProAABBResult aabb = SpineProGetAABB(comp->m_SkeletonInstance);
        if (aabb.count <= 0)
        {
            lua_pushnil(L);
            lua_pushnil(L);
            return 2;
        }
        dmScript::PushVector3(L, LocalToWorld(comp, aabb.min_x, aabb.min_y));
        dmScript::PushVector3(L, LocalToWorld(comp, aabb.max_x, aabb.max_y));
        return 2;
    }

    // spine.set_empty_anim(url, track, [blend_duration])
    static int Lua_SetEmptyAnim(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 0);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        int track = (int)luaL_checkinteger(L, 2) - 1; // Defold tracks are 1-based
        float blend = lua_isnumber(L, 3) ? (float)lua_tonumber(L, 3) : 0.2f;
        SpineProSetEmptyAnim(comp->m_AnimationStateInstance, track, blend);
        return 0;
    }

    // spine.set_track_alpha(url, track, alpha)
    static int Lua_SetTrackAlpha(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        int track = (int)luaL_checkinteger(L, 2) - 1;
        float alpha = (float)luaL_checknumber(L, 3);
        lua_pushboolean(L, SpineProSetTrackAlpha(comp->m_AnimationStateInstance, track, alpha));
        return 1;
    }

    // spine.set_track_time_scale(url, track, time_scale)
    static int Lua_SetTrackTimeScale(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        int track = (int)luaL_checkinteger(L, 2) - 1;
        float speed = (float)luaL_checknumber(L, 3);
        lua_pushboolean(L, SpineProSetTrackTimeScale(comp->m_AnimationStateInstance, track, speed));
        return 1;
    }

    // spine.set_track_range(url, track, opts)
    static int Lua_SetTrackRange(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        int track = (int)luaL_checkinteger(L, 2) - 1;
        luaL_checktype(L, 3, LUA_TTABLE);
        float start = -1.0f, end = -1.0f;
        int hold = -1, shortest = -1;
        lua_getfield(L, 3, "animation_start"); if (lua_isnumber(L, -1)) start = (float)lua_tonumber(L, -1); lua_pop(L, 1);
        lua_getfield(L, 3, "animation_end");   if (lua_isnumber(L, -1)) end   = (float)lua_tonumber(L, -1); lua_pop(L, 1);
        lua_getfield(L, 3, "hold_previous");   if (lua_isboolean(L, -1)) hold = lua_toboolean(L, -1); lua_pop(L, 1);
        lua_getfield(L, 3, "shortest_rotation"); if (lua_isboolean(L, -1)) shortest = lua_toboolean(L, -1); lua_pop(L, 1);
        lua_pushboolean(L, SpineProSetTrackRange(comp->m_AnimationStateInstance, track, start, end, hold, shortest));
        return 1;
    }

    // spine.reset_physics(url, [constraint_name])
    static int Lua_ResetPhysics(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        const char* name = lua_isstring(L, 2) ? lua_tostring(L, 2) : NULL;
        lua_pushboolean(L, SpineProResetPhysics(comp->m_SkeletonInstance, name));
        return 1;
    }

    // spine.set_physics_property(url, constraint_name, prop_name, value)
    static int Lua_SetPhysicsProperty(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        const char* name = luaL_checkstring(L, 2);
        const char* prop = luaL_checkstring(L, 3);
        float val = (float)luaL_checknumber(L, 4);
        lua_pushboolean(L, SpineProSetPhysicsProperty(comp->m_SkeletonInstance, name, prop, val));
        return 1;
    }

    // spine.set_constraint_mix(url, kind, constraint_name, mix)
    static int Lua_SetConstraintMix(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        const char* kind = luaL_checkstring(L, 2);
        const char* name = luaL_checkstring(L, 3);
        float mix = (float)luaL_checknumber(L, 4);
        lua_pushboolean(L, SpineProSetConstraintMix(comp->m_SkeletonInstance, kind, name, mix));
        return 1;
    }

    // spine.set_path_position(url, constraint_name, position, [spacing])
    static int Lua_SetPathPosition(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        const char* name = luaL_checkstring(L, 2);
        float pos = (float)luaL_checknumber(L, 3);
        int has_spacing = lua_isnumber(L, 4) ? 1 : 0;
        float spacing = has_spacing ? (float)lua_tonumber(L, 4) : 0.0f;
        lua_pushboolean(L, SpineProSetPathPosition(comp->m_SkeletonInstance, name, pos, has_spacing, spacing));
        return 1;
    }

    // spine.set_bone_offset(url, bone_name, { x = ..., y = ..., rotation = ..., scale_x = ..., scale_y = ... })
    static int Lua_SetBoneOffset(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        const char* bone_name = luaL_checkstring(L, 2);
        luaL_checktype(L, 3, LUA_TTABLE);
        SpineProBoneOffset off = {};
        lua_getfield(L, 3, "x");        if (lua_isnumber(L, -1)) { off.has_x = 1; off.x = (float)lua_tonumber(L, -1); } lua_pop(L, 1);
        lua_getfield(L, 3, "y");        if (lua_isnumber(L, -1)) { off.has_y = 1; off.y = (float)lua_tonumber(L, -1); } lua_pop(L, 1);
        lua_getfield(L, 3, "rotation"); if (lua_isnumber(L, -1)) { off.has_rotation = 1; off.rotation = (float)lua_tonumber(L, -1); } lua_pop(L, 1);
        lua_getfield(L, 3, "scale_x");  if (lua_isnumber(L, -1)) { off.has_scale_x = 1; off.scale_x = (float)lua_tonumber(L, -1); } lua_pop(L, 1);
        lua_getfield(L, 3, "scale_y");  if (lua_isnumber(L, -1)) { off.has_scale_y = 1; off.scale_y = (float)lua_tonumber(L, -1); } lua_pop(L, 1);
        lua_pushboolean(L, SpineProSetBoneOffset(comp->m_SkeletonInstance, bone_name, &off));
        return 1;
    }

    // spine.set_slot_dark_color(url, slot_name, color_vec4)
    static int Lua_SetSlotDarkColor(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        const char* slot_name = luaL_checkstring(L, 2);
        Vector4* color = dmScript::CheckVector4(L, 3);
        lua_pushboolean(L, SpineProSetSlotDarkColor(comp->m_SkeletonInstance, slot_name, color->getX(), color->getY(), color->getZ()));
        return 1;
    }

    // spine.play_masked_anim(url, anim_name, track, bone_names_table, [opts])
    // Note: masked animation instances are cached per component+key and disposed on extension finalize.
    struct MaskedAnimRecord { spAnimation* anim; };
    static dmArray<MaskedAnimRecord> g_MaskedAnimations;

    static void TrackDisposedMaskedAnimations()
    {
        for (uint32_t i = 0; i < g_MaskedAnimations.Size(); ++i)
            SpineProDisposeMaskedAnimation(g_MaskedAnimations[i].anim);
        g_MaskedAnimations.SetSize(0);
    }

    static int Lua_PlayMaskedAnim(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        const char* anim_name = luaL_checkstring(L, 2);
        int track = (int)luaL_checkinteger(L, 3) - 1;
        luaL_checktype(L, 4, LUA_TTABLE);

        int loop = 0, include_descendants = 1, invert = 0, include_slots = 1, include_constraints = 1;
        float blend_duration = 0.0f, alpha = 1.0f, time_scale = 1.0f;
        if (lua_istable(L, 5))
        {
            lua_getfield(L, 5, "loop");                if (lua_isboolean(L, -1)) loop = lua_toboolean(L, -1); lua_pop(L, 1);
            lua_getfield(L, 5, "include_descendants"); if (lua_isboolean(L, -1)) include_descendants = lua_toboolean(L, -1); lua_pop(L, 1);
            lua_getfield(L, 5, "invert");              if (lua_isboolean(L, -1)) invert = lua_toboolean(L, -1); lua_pop(L, 1);
            lua_getfield(L, 5, "include_slots");       if (lua_isboolean(L, -1)) include_slots = lua_toboolean(L, -1); lua_pop(L, 1);
            lua_getfield(L, 5, "include_constraints"); if (lua_isboolean(L, -1)) include_constraints = lua_toboolean(L, -1); lua_pop(L, 1);
            lua_getfield(L, 5, "blend_duration");      if (lua_isnumber(L, -1)) blend_duration = (float)lua_tonumber(L, -1); lua_pop(L, 1);
            lua_getfield(L, 5, "alpha");               if (lua_isnumber(L, -1)) alpha = (float)lua_tonumber(L, -1); lua_pop(L, 1);
            lua_getfield(L, 5, "playback_rate");       if (lua_isnumber(L, -1)) time_scale = (float)lua_tonumber(L, -1); lua_pop(L, 1);
        }

        spAnimation* src = spSkeletonData_findAnimation(comp->m_SkeletonInstance->data, anim_name);
        if (!src)
        {
            lua_pushboolean(L, 0);
            return 1;
        }

        int n = (int)lua_objlen(L, 4);
        const char** names = n > 0 ? (const char**)malloc(sizeof(char*) * (size_t)n) : NULL;
        int count = 0;
        for (int i = 1; i <= n; ++i)
        {
            lua_rawgeti(L, 4, i);
            if (lua_isstring(L, -1))
                names[count++] = lua_tostring(L, -1);
            lua_pop(L, 1);
        }

        spAnimation* masked = SpineProCreateMaskedAnimation(
            comp->m_SkeletonInstance, src, names, count,
            include_descendants, invert, include_slots, include_constraints);
        if (names) free(names);
        if (!masked)
        {
            lua_pushboolean(L, 0);
            return 1;
        }

        if (g_MaskedAnimations.Full()) g_MaskedAnimations.OffsetCapacity(16);
        MaskedAnimRecord rec = {masked};
        g_MaskedAnimations.Push(rec);

        spTrackEntry* entry = spAnimationState_setAnimation(comp->m_AnimationStateInstance, track, masked, loop);
        if (entry)
        {
            entry->mixDuration = blend_duration;
            entry->alpha = alpha;
            entry->timeScale = time_scale;
        }
        lua_pushboolean(L, entry != NULL ? 1 : 0);
        return 1;
    }

    // -------------------------------------------------------------------------
    // GUI Spine Node parity (matches InternalGuiNode layout in gui_node_spine.cpp)
    // -------------------------------------------------------------------------
    static const uint32_t GUI_SPINE_NODE_TYPE = dmHashString32("Spine");

    struct GuiSpineNodePrefix
    {
        dmhash_t            m_SpinePath;
        void*               m_SpineScene;
        spSkeleton*         m_SkeletonInstance;
        spAnimationState*   m_AnimationStateInstance;
    };

    static GuiSpineNodePrefix* CheckGuiSpineNode(lua_State* L, int index)
    {
        dmGui::HScene scene = dmGui::LuaCheckScene(L);
        dmGui::HNode node = dmGui::LuaCheckNode(L, index);
        if (dmGui::GetNodeCustomType(scene, node) != GUI_SPINE_NODE_TYPE)
        {
            luaL_error(L, "Expected a GUI Spine node.");
            return NULL;
        }
        return (GuiSpineNodePrefix*)dmGui::GetNodeCustomData(scene, node);
    }

    static int Lua_GuiGetPoint(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 2);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        const char* slot_name = luaL_checkstring(L, 2);
        const char* point_name = lua_isstring(L, 3) ? lua_tostring(L, 3) : NULL;
        SpineProPointResult res = SpineProGetPoint(g ? g->m_SkeletonInstance : NULL, slot_name, point_name);
        if (!res.found) { lua_pushnil(L); lua_pushnil(L); return 2; }
        dmScript::PushVector3(L, Vector3(res.x, res.y, 0.0f));
        lua_pushnumber(L, res.rotation);
        return 2;
    }

    static int Lua_GuiHitTest(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 2);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        float lx = (float)luaL_checknumber(L, 2);
        float ly = (float)luaL_checknumber(L, 3);
        SpineProHitResult res = SpineProHitTest(g ? g->m_SkeletonInstance : NULL, lx, ly);
        if (!res.hit) { lua_pushnil(L); lua_pushnil(L); return 2; }
        lua_pushstring(L, res.slot_name ? res.slot_name : "");
        lua_pushstring(L, res.attachment_name ? res.attachment_name : "");
        return 2;
    }

    static int Lua_GuiRaycast(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 2);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        Vector3* from = dmScript::CheckVector3(L, 2);
        Vector3* to = dmScript::CheckVector3(L, 3);
        SpineProHitResult res = SpineProRaycast(g ? g->m_SkeletonInstance : NULL, from->getX(), from->getY(), to->getX(), to->getY());
        if (!res.hit) { lua_pushnil(L); lua_pushnil(L); return 2; }
        lua_pushstring(L, res.slot_name ? res.slot_name : "");
        lua_pushstring(L, res.attachment_name ? res.attachment_name : "");
        return 2;
    }

    static int Lua_GuiGetAABB(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 2);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        SpineProAABBResult aabb = SpineProGetAABB(g ? g->m_SkeletonInstance : NULL);
        if (aabb.count <= 0) { lua_pushnil(L); lua_pushnil(L); return 2; }
        dmScript::PushVector3(L, Vector3(aabb.min_x, aabb.min_y, 0.0f));
        dmScript::PushVector3(L, Vector3(aabb.max_x, aabb.max_y, 0.0f));
        return 2;
    }

    static int Lua_GuiSetEmptyAnim(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 0);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        int track = (int)luaL_checkinteger(L, 2) - 1;
        float blend = lua_isnumber(L, 3) ? (float)lua_tonumber(L, 3) : 0.2f;
        if (g) SpineProSetEmptyAnim(g->m_AnimationStateInstance, track, blend);
        return 0;
    }

    static int Lua_GuiSetTrackAlpha(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        int track = (int)luaL_checkinteger(L, 2) - 1;
        float alpha = (float)luaL_checknumber(L, 3);
        lua_pushboolean(L, g ? SpineProSetTrackAlpha(g->m_AnimationStateInstance, track, alpha) : 0);
        return 1;
    }

    static int Lua_GuiSetTrackTimeScale(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        int track = (int)luaL_checkinteger(L, 2) - 1;
        float speed = (float)luaL_checknumber(L, 3);
        lua_pushboolean(L, g ? SpineProSetTrackTimeScale(g->m_AnimationStateInstance, track, speed) : 0);
        return 1;
    }

    static int Lua_GuiResetPhysics(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        const char* name = lua_isstring(L, 2) ? lua_tostring(L, 2) : NULL;
        lua_pushboolean(L, g ? SpineProResetPhysics(g->m_SkeletonInstance, name) : 0);
        return 1;
    }

    static int Lua_GuiSetPhysicsProperty(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        const char* name = luaL_checkstring(L, 2);
        const char* prop = luaL_checkstring(L, 3);
        float val = (float)luaL_checknumber(L, 4);
        lua_pushboolean(L, g ? SpineProSetPhysicsProperty(g->m_SkeletonInstance, name, prop, val) : 0);
        return 1;
    }

    static int Lua_GuiSetConstraintMix(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        const char* kind = luaL_checkstring(L, 2);
        const char* name = luaL_checkstring(L, 3);
        float mix = (float)luaL_checknumber(L, 4);
        lua_pushboolean(L, g ? SpineProSetConstraintMix(g->m_SkeletonInstance, kind, name, mix) : 0);
        return 1;
    }

    static int Lua_GuiSetBoneOffset(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        const char* bone_name = luaL_checkstring(L, 2);
        luaL_checktype(L, 3, LUA_TTABLE);
        SpineProBoneOffset off = {};
        lua_getfield(L, 3, "x");        if (lua_isnumber(L, -1)) { off.has_x = 1; off.x = (float)lua_tonumber(L, -1); } lua_pop(L, 1);
        lua_getfield(L, 3, "y");        if (lua_isnumber(L, -1)) { off.has_y = 1; off.y = (float)lua_tonumber(L, -1); } lua_pop(L, 1);
        lua_getfield(L, 3, "rotation"); if (lua_isnumber(L, -1)) { off.has_rotation = 1; off.rotation = (float)lua_tonumber(L, -1); } lua_pop(L, 1);
        lua_getfield(L, 3, "scale_x");  if (lua_isnumber(L, -1)) { off.has_scale_x = 1; off.scale_x = (float)lua_tonumber(L, -1); } lua_pop(L, 1);
        lua_getfield(L, 3, "scale_y");  if (lua_isnumber(L, -1)) { off.has_scale_y = 1; off.scale_y = (float)lua_tonumber(L, -1); } lua_pop(L, 1);
        lua_pushboolean(L, g ? SpineProSetBoneOffset(g->m_SkeletonInstance, bone_name, &off) : 0);
        return 1;
    }

    static int Lua_GuiSetSlotDarkColor(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        const char* slot_name = luaL_checkstring(L, 2);
        Vector4* color = dmScript::CheckVector4(L, 3);
        lua_pushboolean(L, g ? SpineProSetSlotDarkColor(g->m_SkeletonInstance, slot_name, color->getX(), color->getY(), color->getZ()) : 0);
        return 1;
    }

    // Shared Animation Bake Cache + Composed Skins tracking
    static dmArray<SpineProBakeCache*> g_BakeCaches;
    static dmArray<spSkin*> g_ComposedSkins;

    static void ReleaseAllBakeCaches()
    {
        for (uint32_t i = 0; i < g_BakeCaches.Size(); ++i)
        {
            if (g_BakeCaches[i])
                SpineProDisposeBakeCache(g_BakeCaches[i]);
        }
        g_BakeCaches.SetSize(0);
    }

    static void ReleaseAllComposedSkins()
    {
        for (uint32_t i = 0; i < g_ComposedSkins.Size(); ++i)
        {
            if (g_ComposedSkins[i])
                spSkin_dispose(g_ComposedSkins[i]);
        }
        g_ComposedSkins.SetSize(0);
    }

    static int SetSkinsHelper(lua_State* L, spSkeleton* skeleton, int table_index)
    {
        if (!skeleton) return 0;
        luaL_checktype(L, table_index, LUA_TTABLE);
        int n = (int)lua_objlen(L, table_index);
        if (n <= 0) return 0;
        const char** names = (const char**)malloc(sizeof(char*) * (size_t)n);
        if (!names) return 0;
        int count = 0;
        for (int i = 1; i <= n; ++i)
        {
            lua_rawgeti(L, table_index, i);
            if (lua_isstring(L, -1))
                names[count++] = lua_tostring(L, -1);
            lua_pop(L, 1);
        }
        spSkin* composed = SpineProComposeAndSetSkins(skeleton, names, count);
        free(names);
        if (!composed) return 0;
        if (g_ComposedSkins.Full()) g_ComposedSkins.OffsetCapacity(16);
        g_ComposedSkins.Push(composed);
        return 1;
    }

    // spine.set_skins(url, { "skin_a", "skin_b", ... }) -> boolean
    static int Lua_SetSkins(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        lua_pushboolean(L, SetSkinsHelper(L, comp->m_SkeletonInstance, 2));
        return 1;
    }

    // spine.set_mix(url, from_anim, to_anim, duration) -> boolean
    static int Lua_SetMix(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        const char* from_name = luaL_checkstring(L, 2);
        const char* to_name = luaL_checkstring(L, 3);
        float duration = (float)luaL_checknumber(L, 4);
        lua_pushboolean(L, SpineProSetMix(comp->m_AnimationStateInstance, from_name, to_name, duration));
        return 1;
    }

    // spine.set_default_mix(url, duration) -> boolean
    static int Lua_SetDefaultMix(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        float duration = (float)luaL_checknumber(L, 2);
        lua_pushboolean(L, SpineProSetDefaultMix(comp->m_AnimationStateInstance, duration));
        return 1;
    }

    // spine.world_to_local(url, bone_name, world_pos_vec3) -> local_pos_vec3 or nil
    static int Lua_WorldToLocal(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        const char* bone_name = luaL_checkstring(L, 2);
        Vector3* wp = dmScript::CheckVector3(L, 3);
        Vector3 skel_p = WorldToLocal(comp, wp->getX(), wp->getY());
        float lx = 0.0f, ly = 0.0f;
        if (!SpineProWorldToBoneLocal(comp->m_SkeletonInstance, bone_name, skel_p.getX(), skel_p.getY(), &lx, &ly))
        {
            lua_pushnil(L);
            return 1;
        }
        dmScript::PushVector3(L, Vector3(lx, ly, 0.0f));
        return 1;
    }

    // spine.set_ik_target(url, ik_constraint_name, world_pos_vec3) -> boolean
    static int Lua_SetIkTarget(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        const char* ik_name = luaL_checkstring(L, 2);
        Vector3* wp = dmScript::CheckVector3(L, 3);
        Vector3 skel_p = WorldToLocal(comp, wp->getX(), wp->getY());
        lua_pushboolean(L, SpineProSetIkTarget(comp->m_SkeletonInstance, ik_name, skel_p.getX(), skel_p.getY()));
        return 1;
    }

    // spine.bake_animation_cache(url, anim_name, [fps]) -> cache_id (1-based integer) or nil
    static int Lua_BakeAnimationCache(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        const char* anim_name = luaL_checkstring(L, 2);
        float fps = lua_isnumber(L, 3) ? (float)lua_tonumber(L, 3) : 30.0f;
        spAnimation* anim = spSkeletonData_findAnimation(comp->m_SkeletonInstance->data, anim_name);
        if (!anim) { lua_pushnil(L); return 1; }
        SpineProBakeCache* cache = SpineProBakeAnimation(comp->m_SkeletonInstance, anim, fps);
        if (!cache) { lua_pushnil(L); return 1; }
        if (g_BakeCaches.Full()) g_BakeCaches.OffsetCapacity(16);
        g_BakeCaches.Push(cache);
        lua_pushinteger(L, (lua_Integer)g_BakeCaches.Size());
        return 1;
    }

    // spine.apply_baked_pose(url, cache_id, time, [loop]) -> boolean
    static int Lua_ApplyBakedPose(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        int id = (int)luaL_checkinteger(L, 2) - 1;
        float time = (float)luaL_checknumber(L, 3);
        int loop = lua_isboolean(L, 4) ? lua_toboolean(L, 4) : 1;
        if (id < 0 || (uint32_t)id >= g_BakeCaches.Size() || !g_BakeCaches[id])
        {
            lua_pushboolean(L, 0);
            return 1;
        }
        lua_pushboolean(L, SpineProApplyBakedPose(g_BakeCaches[id], comp->m_SkeletonInstance, time, loop));
        return 1;
    }

    // spine.release_baked_cache(cache_id)
    static int Lua_ReleaseBakedCache(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 0);
        int id = (int)luaL_checkinteger(L, 1) - 1;
        if (id >= 0 && (uint32_t)id < g_BakeCaches.Size() && g_BakeCaches[id])
        {
            SpineProDisposeBakeCache(g_BakeCaches[id]);
            g_BakeCaches[id] = NULL;
        }
        return 0;
    }

    // Additional GUI parity bindings matching GO spine.* APIs
    static int Lua_GuiSetSkins(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        lua_pushboolean(L, g ? SetSkinsHelper(L, g->m_SkeletonInstance, 2) : 0);
        return 1;
    }

    static int Lua_GuiSetMix(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        const char* from_name = luaL_checkstring(L, 2);
        const char* to_name = luaL_checkstring(L, 3);
        float duration = (float)luaL_checknumber(L, 4);
        lua_pushboolean(L, g ? SpineProSetMix(g->m_AnimationStateInstance, from_name, to_name, duration) : 0);
        return 1;
    }

    static int Lua_GuiSetDefaultMix(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        float duration = (float)luaL_checknumber(L, 2);
        lua_pushboolean(L, g ? SpineProSetDefaultMix(g->m_AnimationStateInstance, duration) : 0);
        return 1;
    }

    static int Lua_GuiSetTrackRange(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        int track = (int)luaL_checkinteger(L, 2) - 1;
        luaL_checktype(L, 3, LUA_TTABLE);
        float start = -1.0f, end = -1.0f;
        int hold = -1, shortest = -1;
        lua_getfield(L, 3, "animation_start");   if (lua_isnumber(L, -1)) start = (float)lua_tonumber(L, -1); lua_pop(L, 1);
        lua_getfield(L, 3, "animation_end");     if (lua_isnumber(L, -1)) end   = (float)lua_tonumber(L, -1); lua_pop(L, 1);
        lua_getfield(L, 3, "hold_previous");     if (lua_isboolean(L, -1)) hold = lua_toboolean(L, -1); lua_pop(L, 1);
        lua_getfield(L, 3, "shortest_rotation"); if (lua_isboolean(L, -1)) shortest = lua_toboolean(L, -1); lua_pop(L, 1);
        lua_pushboolean(L, g ? SpineProSetTrackRange(g->m_AnimationStateInstance, track, start, end, hold, shortest) : 0);
        return 1;
    }

    static int Lua_GuiSetPathPosition(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        const char* name = luaL_checkstring(L, 2);
        float pos = (float)luaL_checknumber(L, 3);
        int has_spacing = lua_isnumber(L, 4) ? 1 : 0;
        float spacing = has_spacing ? (float)lua_tonumber(L, 4) : 0.0f;
        lua_pushboolean(L, g ? SpineProSetPathPosition(g->m_SkeletonInstance, name, pos, has_spacing, spacing) : 0);
        return 1;
    }

    static int Lua_GuiSetIkTarget(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        const char* ik_name = luaL_checkstring(L, 2);
        Vector3* lp = dmScript::CheckVector3(L, 3);
        lua_pushboolean(L, g ? SpineProSetIkTarget(g->m_SkeletonInstance, ik_name, lp->getX(), lp->getY()) : 0);
        return 1;
    }

    static int Lua_GuiPlayMaskedAnim(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        const char* anim_name = luaL_checkstring(L, 2);
        int track = (int)luaL_checkinteger(L, 3) - 1;
        luaL_checktype(L, 4, LUA_TTABLE);
        if (!g || !g->m_SkeletonInstance || !g->m_AnimationStateInstance) { lua_pushboolean(L, 0); return 1; }
        int loop = 0, include_descendants = 1, invert = 0, include_slots = 1, include_constraints = 1;
        float blend_duration = 0.0f, alpha = 1.0f, time_scale = 1.0f;
        if (lua_istable(L, 5))
        {
            lua_getfield(L, 5, "loop");                if (lua_isboolean(L, -1)) loop = lua_toboolean(L, -1); lua_pop(L, 1);
            lua_getfield(L, 5, "include_descendants"); if (lua_isboolean(L, -1)) include_descendants = lua_toboolean(L, -1); lua_pop(L, 1);
            lua_getfield(L, 5, "invert");              if (lua_isboolean(L, -1)) invert = lua_toboolean(L, -1); lua_pop(L, 1);
            lua_getfield(L, 5, "include_slots");       if (lua_isboolean(L, -1)) include_slots = lua_toboolean(L, -1); lua_pop(L, 1);
            lua_getfield(L, 5, "include_constraints"); if (lua_isboolean(L, -1)) include_constraints = lua_toboolean(L, -1); lua_pop(L, 1);
            lua_getfield(L, 5, "blend_duration");      if (lua_isnumber(L, -1)) blend_duration = (float)lua_tonumber(L, -1); lua_pop(L, 1);
            lua_getfield(L, 5, "alpha");               if (lua_isnumber(L, -1)) alpha = (float)lua_tonumber(L, -1); lua_pop(L, 1);
            lua_getfield(L, 5, "playback_rate");       if (lua_isnumber(L, -1)) time_scale = (float)lua_tonumber(L, -1); lua_pop(L, 1);
        }
        spAnimation* src = spSkeletonData_findAnimation(g->m_SkeletonInstance->data, anim_name);
        if (!src) { lua_pushboolean(L, 0); return 1; }
        int n = (int)lua_objlen(L, 4);
        const char** names = n > 0 ? (const char**)malloc(sizeof(char*) * (size_t)n) : NULL;
        int count = 0;
        for (int i = 1; i <= n; ++i)
        {
            lua_rawgeti(L, 4, i);
            if (lua_isstring(L, -1)) names[count++] = lua_tostring(L, -1);
            lua_pop(L, 1);
        }
        spAnimation* masked = SpineProCreateMaskedAnimation(
            g->m_SkeletonInstance, src, names, count,
            include_descendants, invert, include_slots, include_constraints);
        if (names) free(names);
        if (!masked) { lua_pushboolean(L, 0); return 1; }
        if (g_MaskedAnimations.Full()) g_MaskedAnimations.OffsetCapacity(16);
        MaskedAnimRecord rec = {masked};
        g_MaskedAnimations.Push(rec);
        spTrackEntry* entry = spAnimationState_setAnimation(g->m_AnimationStateInstance, track, masked, loop);
        if (entry)
        {
            entry->mixDuration = blend_duration;
            entry->alpha = alpha;
            entry->timeScale = time_scale;
        }
        lua_pushboolean(L, entry != NULL ? 1 : 0);
        return 1;
    }

    static int Lua_GuiBakeAnimationCache(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        const char* anim_name = luaL_checkstring(L, 2);
        float fps = lua_isnumber(L, 3) ? (float)lua_tonumber(L, 3) : 30.0f;
        if (!g || !g->m_SkeletonInstance) { lua_pushnil(L); return 1; }
        spAnimation* anim = spSkeletonData_findAnimation(g->m_SkeletonInstance->data, anim_name);
        if (!anim) { lua_pushnil(L); return 1; }
        SpineProBakeCache* cache = SpineProBakeAnimation(g->m_SkeletonInstance, anim, fps);
        if (!cache) { lua_pushnil(L); return 1; }
        if (g_BakeCaches.Full()) g_BakeCaches.OffsetCapacity(16);
        g_BakeCaches.Push(cache);
        lua_pushinteger(L, (lua_Integer)g_BakeCaches.Size());
        return 1;
    }

    static int Lua_GuiApplyBakedPose(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        int id = (int)luaL_checkinteger(L, 2) - 1;
        float time = (float)luaL_checknumber(L, 3);
        int loop = lua_isboolean(L, 4) ? lua_toboolean(L, 4) : 1;
        if (!g || id < 0 || (uint32_t)id >= g_BakeCaches.Size() || !g_BakeCaches[id])
        {
            lua_pushboolean(L, 0);
            return 1;
        }
        lua_pushboolean(L, SpineProApplyBakedPose(g_BakeCaches[id], g->m_SkeletonInstance, time, loop));
        return 1;
    }

    // spine.add_anim(url, anim_name, track, [loop], [delay], [blend_duration]) -> boolean
    static int Lua_AddAnim(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        const char* anim_name = luaL_checkstring(L, 2);
        int track = (int)luaL_checkinteger(L, 3) - 1;
        int loop = lua_isboolean(L, 4) ? lua_toboolean(L, 4) : 0;
        float delay = lua_isnumber(L, 5) ? (float)lua_tonumber(L, 5) : 0.0f;
        float mix = lua_isnumber(L, 6) ? (float)lua_tonumber(L, 6) : -1.0f;
        lua_pushboolean(L, SpineProAddAnim(comp->m_AnimationStateInstance, track, anim_name, loop, delay, mix) != NULL);
        return 1;
    }

    // spine.add_empty_anim(url, track, [blend_duration], [delay]) -> boolean
    static int Lua_AddEmptyAnim(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        int track = (int)luaL_checkinteger(L, 2) - 1;
        float blend = lua_isnumber(L, 3) ? (float)lua_tonumber(L, 3) : 0.2f;
        float delay = lua_isnumber(L, 4) ? (float)lua_tonumber(L, 4) : 0.0f;
        lua_pushboolean(L, SpineProAddEmptyAnim(comp->m_AnimationStateInstance, track, blend, delay) != NULL);
        return 1;
    }

    // spine.clear_track(url, track) -> boolean
    static int Lua_ClearTrack(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        int track = (int)luaL_checkinteger(L, 2) - 1;
        lua_pushboolean(L, SpineProClearTrack(comp->m_AnimationStateInstance, track));
        return 1;
    }

    // spine.clear_tracks(url) -> boolean
    static int Lua_ClearTracks(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        lua_pushboolean(L, SpineProClearTracks(comp->m_AnimationStateInstance));
        return 1;
    }

    // spine.get_bone_world(url, bone_name) -> world_pos (vector3), rot_deg (number), scale (vector3)
    static int Lua_GetBoneWorld(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 3);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        const char* bone_name = luaL_checkstring(L, 2);
        SpineProBoneWorldResult res = SpineProGetBoneWorld(comp->m_SkeletonInstance, bone_name);
        if (!res.found)
        {
            lua_pushnil(L);
            lua_pushnil(L);
            lua_pushnil(L);
            return 3;
        }
        dmScript::PushVector3(L, LocalToWorld(comp, res.x, res.y));
        lua_pushnumber(L, res.rotation);
        dmScript::PushVector3(L, Vector3(res.scale_x, res.scale_y, 1.0f));
        return 3;
    }

    // spine.set_flip(url, flip_x, [flip_y]) -> boolean
    static int Lua_SetFlip(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        int flip_x = lua_toboolean(L, 2);
        int flip_y = lua_isboolean(L, 3) ? lua_toboolean(L, 3) : 0;
        lua_pushboolean(L, SpineProSetFlip(comp->m_SkeletonInstance, flip_x, flip_y));
        return 1;
    }

    // spine.set_slot_attachment(url, slot_name, [attachment_name]) -> boolean
    static int Lua_SetSlotAttachment(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        const char* slot_name = luaL_checkstring(L, 2);
        const char* att_name = lua_isstring(L, 3) ? lua_tostring(L, 3) : NULL;
        lua_pushboolean(L, SpineProSetSlotAttachment(comp->m_SkeletonInstance, slot_name, att_name));
        return 1;
    }

    // spine.set_slot_color(url, slot_name, color_vec4) -> boolean
    static int Lua_SetSlotColor(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        SpineModelComponentPrefix* comp = CheckSpineComponent(L, 1);
        const char* slot_name = luaL_checkstring(L, 2);
        Vector4* color = dmScript::CheckVector4(L, 3);
        lua_pushboolean(L, SpineProSetSlotColor(comp->m_SkeletonInstance, slot_name, color->getX(), color->getY(), color->getZ(), color->getW()));
        return 1;
    }

    // GUI parity for animation queue, clear track, bone query, flip, slot attachment & slot color
    static int Lua_GuiAddAnim(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        const char* anim_name = luaL_checkstring(L, 2);
        int track = (int)luaL_checkinteger(L, 3) - 1;
        int loop = lua_isboolean(L, 4) ? lua_toboolean(L, 4) : 0;
        float delay = lua_isnumber(L, 5) ? (float)lua_tonumber(L, 5) : 0.0f;
        float mix = lua_isnumber(L, 6) ? (float)lua_tonumber(L, 6) : -1.0f;
        lua_pushboolean(L, g && SpineProAddAnim(g->m_AnimationStateInstance, track, anim_name, loop, delay, mix) != NULL);
        return 1;
    }

    static int Lua_GuiAddEmptyAnim(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        int track = (int)luaL_checkinteger(L, 2) - 1;
        float blend = lua_isnumber(L, 3) ? (float)lua_tonumber(L, 3) : 0.2f;
        float delay = lua_isnumber(L, 4) ? (float)lua_tonumber(L, 4) : 0.0f;
        lua_pushboolean(L, g && SpineProAddEmptyAnim(g->m_AnimationStateInstance, track, blend, delay) != NULL);
        return 1;
    }

    static int Lua_GuiClearTrack(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        int track = (int)luaL_checkinteger(L, 2) - 1;
        lua_pushboolean(L, g ? SpineProClearTrack(g->m_AnimationStateInstance, track) : 0);
        return 1;
    }

    static int Lua_GuiClearTracks(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        lua_pushboolean(L, g ? SpineProClearTracks(g->m_AnimationStateInstance) : 0);
        return 1;
    }

    static int Lua_GuiGetBoneWorld(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 3);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        const char* bone_name = luaL_checkstring(L, 2);
        SpineProBoneWorldResult res = SpineProGetBoneWorld(g ? g->m_SkeletonInstance : NULL, bone_name);
        if (!res.found) { lua_pushnil(L); lua_pushnil(L); lua_pushnil(L); return 3; }
        dmScript::PushVector3(L, Vector3(res.x, res.y, 0.0f));
        lua_pushnumber(L, res.rotation);
        dmScript::PushVector3(L, Vector3(res.scale_x, res.scale_y, 1.0f));
        return 3;
    }

    static int Lua_GuiSetFlip(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        int flip_x = lua_toboolean(L, 2);
        int flip_y = lua_isboolean(L, 3) ? lua_toboolean(L, 3) : 0;
        lua_pushboolean(L, g ? SpineProSetFlip(g->m_SkeletonInstance, flip_x, flip_y) : 0);
        return 1;
    }

    static int Lua_GuiSetSlotAttachment(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        const char* slot_name = luaL_checkstring(L, 2);
        const char* att_name = lua_isstring(L, 3) ? lua_tostring(L, 3) : NULL;
        lua_pushboolean(L, g ? SpineProSetSlotAttachment(g->m_SkeletonInstance, slot_name, att_name) : 0);
        return 1;
    }

    static int Lua_GuiSetSlotColor(lua_State* L)
    {
        DM_LUA_STACK_CHECK(L, 1);
        GuiSpineNodePrefix* g = CheckGuiSpineNode(L, 1);
        const char* slot_name = luaL_checkstring(L, 2);
        Vector4* color = dmScript::CheckVector4(L, 3);
        lua_pushboolean(L, g ? SpineProSetSlotColor(g->m_SkeletonInstance, slot_name, color->getX(), color->getY(), color->getZ(), color->getW()) : 0);
        return 1;
    }

    static const luaL_reg SPINE_PRO_FUNCTIONS[] =
    {
        {"get_point",            Lua_GetPoint},
        {"hit_test",             Lua_HitTest},
        {"raycast",              Lua_Raycast},
        {"get_aabb",             Lua_GetAABB},
        {"set_empty_anim",       Lua_SetEmptyAnim},
        {"add_anim",             Lua_AddAnim},
        {"add_empty_anim",       Lua_AddEmptyAnim},
        {"clear_track",          Lua_ClearTrack},
        {"clear_tracks",         Lua_ClearTracks},
        {"set_track_alpha",      Lua_SetTrackAlpha},
        {"set_track_time_scale", Lua_SetTrackTimeScale},
        {"set_track_range",      Lua_SetTrackRange},
        {"reset_physics",        Lua_ResetPhysics},
        {"set_physics_property", Lua_SetPhysicsProperty},
        {"set_constraint_mix",   Lua_SetConstraintMix},
        {"set_path_position",    Lua_SetPathPosition},
        {"set_bone_offset",      Lua_SetBoneOffset},
        {"get_bone_world",       Lua_GetBoneWorld},
        {"set_flip",             Lua_SetFlip},
        {"set_slot_attachment",  Lua_SetSlotAttachment},
        {"set_slot_color",       Lua_SetSlotColor},
        {"set_slot_dark_color",  Lua_SetSlotDarkColor},
        {"play_masked_anim",     Lua_PlayMaskedAnim},
        {"set_skins",            Lua_SetSkins},
        {"set_mix",              Lua_SetMix},
        {"set_default_mix",      Lua_SetDefaultMix},
        {"world_to_local",       Lua_WorldToLocal},
        {"set_ik_target",        Lua_SetIkTarget},
        {"bake_animation_cache", Lua_BakeAnimationCache},
        {"apply_baked_pose",     Lua_ApplyBakedPose},
        {"release_baked_cache",  Lua_ReleaseBakedCache},
        {0, 0}
    };

    static const luaL_reg GUI_SPINE_PRO_FUNCTIONS[] =
    {
        {"get_spine_point",            Lua_GuiGetPoint},
        {"spine_hit_test",             Lua_GuiHitTest},
        {"spine_raycast",              Lua_GuiRaycast},
        {"get_spine_aabb",             Lua_GuiGetAABB},
        {"set_spine_empty_anim",       Lua_GuiSetEmptyAnim},
        {"add_spine_anim",             Lua_GuiAddAnim},
        {"add_spine_empty_anim",       Lua_GuiAddEmptyAnim},
        {"clear_spine_track",          Lua_GuiClearTrack},
        {"clear_spine_tracks",         Lua_GuiClearTracks},
        {"set_spine_track_alpha",      Lua_GuiSetTrackAlpha},
        {"set_spine_track_time_scale", Lua_GuiSetTrackTimeScale},
        {"set_spine_track_range",      Lua_GuiSetTrackRange},
        {"reset_spine_physics",        Lua_GuiResetPhysics},
        {"set_spine_physics_property", Lua_GuiSetPhysicsProperty},
        {"set_spine_constraint_mix",   Lua_GuiSetConstraintMix},
        {"set_spine_path_position",    Lua_GuiSetPathPosition},
        {"set_spine_bone_offset",      Lua_GuiSetBoneOffset},
        {"get_spine_bone_world",       Lua_GuiGetBoneWorld},
        {"set_spine_flip",             Lua_GuiSetFlip},
        {"set_spine_slot_attachment",  Lua_GuiSetSlotAttachment},
        {"set_spine_slot_color",       Lua_GuiSetSlotColor},
        {"set_spine_slot_dark_color",  Lua_GuiSetSlotDarkColor},
        {"set_spine_skins",            Lua_GuiSetSkins},
        {"set_spine_mix",              Lua_GuiSetMix},
        {"set_spine_default_mix",      Lua_GuiSetDefaultMix},
        {"set_spine_ik_target",        Lua_GuiSetIkTarget},
        {"play_spine_masked_anim",     Lua_GuiPlayMaskedAnim},
        {"bake_spine_animation_cache", Lua_GuiBakeAnimationCache},
        {"apply_spine_baked_pose",     Lua_GuiApplyBakedPose},
        {0, 0}
    };

    static void RegisterIntoGlobalTable(lua_State* L, const char* name, const luaL_reg* funcs)
    {
        lua_getglobal(L, name);
        if (lua_istable(L, -1))
        {
            for (const luaL_reg* reg = funcs; reg->name != 0; ++reg)
            {
                lua_pushcfunction(L, reg->func);
                lua_setfield(L, -2, reg->name);
            }
        }
        else
        {
            lua_pop(L, 1);
            luaL_register(L, name, funcs);
        }
        lua_pop(L, 1);
    }

    static dmExtension::Result InitializeSpinePro(dmExtension::Params* params)
    {
        lua_State* L = params->m_L;
        DM_LUA_STACK_CHECK(L, 0);
        RegisterIntoGlobalTable(L, "spine", SPINE_PRO_FUNCTIONS);
        RegisterIntoGlobalTable(L, "gui", GUI_SPINE_PRO_FUNCTIONS);
        return dmExtension::RESULT_OK;
    }

    static dmExtension::Result FinalizeSpinePro(dmExtension::Params* params)
    {
        (void)params;
        TrackDisposedMaskedAnimations();
        ReleaseAllBakeCaches();
        ReleaseAllComposedSkins();
        return dmExtension::RESULT_OK;
    }
}

DM_DECLARE_EXTENSION(SpineProRuntime, "SpineProRuntime", 0, 0, dmSpinePro::InitializeSpinePro, 0, 0, dmSpinePro::FinalizeSpinePro)
