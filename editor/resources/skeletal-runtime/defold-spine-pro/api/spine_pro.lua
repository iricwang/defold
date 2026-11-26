-- Copyright 2020-2026 The Defold Foundation
-- Copyright 2014-2020 King
-- Copyright 2009-2014 Ragnar Svensson, Christian Murray
-- Licensed under the Defold License version 1.0 (the "License"); you may not use
-- this file except in compliance with the License.

---@meta

---Companion runtime APIs extending defold-spine (4.10.2+) with Spine 4.2 & DragonBones parity.
---@class spine
spine = spine or {}

---Query a PointAttachment's live world position and rotation (no create_go_bones required).
---@param url string|hash|url
---@param slot_name string
---@param point_name? string
---@return vector3|nil world_position
---@return number|nil world_rotation_degrees
function spine.get_point(url, slot_name, point_name) end

---Test whether a world-space point hits any live deformed BoundingBox attachment polygon.
---@param url string|hash|url
---@param world_x number
---@param world_y number
---@return string|nil slot_name
---@return string|nil attachment_name
function spine.hit_test(url, world_x, world_y) end

---Test whether a world-space segment intersects any live deformed BoundingBox polygon.
---@param url string|hash|url
---@param from vector3
---@param to vector3
---@return string|nil slot_name
---@return string|nil attachment_name
function spine.raycast(url, from, to) end

---Return the world-space axis-aligned bounding box of all active BoundingBox attachments.
---@param url string|hash|url
---@return vector3|nil min_pos
---@return vector3|nil max_pos
function spine.get_aabb(url) end

---Blend a track smoothly out to the setup pose using Spine's empty animation.
---@param url string|hash|url
---@param track integer 1-based track index
---@param blend_duration? number
function spine.set_empty_anim(url, track, blend_duration) end

---Queue an animation to play after the current entry on a track (with optional delay & mix).
---@param url string|hash|url
---@param anim_name string
---@param track integer 1-based track index
---@param loop? boolean
---@param delay? number Seconds (<= 0 means relative to previous animation end)
---@param blend_duration? number
---@return boolean
function spine.add_anim(url, anim_name, track, loop, delay, blend_duration) end

---Queue an empty animation to smoothly fade a track back to setup pose after a delay.
---@param url string|hash|url
---@param track integer 1-based track index
---@param blend_duration? number
---@param delay? number
---@return boolean
function spine.add_empty_anim(url, track, blend_duration, delay) end

---Immediately clear a single animation track.
---@param url string|hash|url
---@param track integer 1-based track index
---@return boolean
function spine.clear_track(url, track) end

---Immediately clear all active animation tracks.
---@param url string|hash|url
---@return boolean
function spine.clear_tracks(url) end

---Read any bone's live world position, rotation (degrees), and scale without `create_go_bones`.
---@param url string|hash|url
---@param bone_name string
---@return vector3|nil world_position
---@return number|nil world_rotation_degrees
---@return vector3|nil world_scale
function spine.get_bone_world(url, bone_name) end

---Flip the skeleton horizontally and/or vertically (`skeleton.scaleX` / `scaleY`).
---@param url string|hash|url
---@param flip_x boolean
---@param flip_y? boolean
---@return boolean
function spine.set_flip(url, flip_x, flip_y) end

---Dynamically swap or clear a slot's active attachment (pass nil or "" to hide).
---@param url string|hash|url
---@param slot_name string
---@param attachment_name? string
---@return boolean
function spine.set_slot_attachment(url, slot_name, attachment_name) end

---Set a slot's runtime RGBA light-tint color (e.g. damage flash or fade).
---@param url string|hash|url
---@param slot_name string
---@param color vector4
---@return boolean
function spine.set_slot_color(url, slot_name, color) end

---Adjust the live blend weight (0..1) of an active animation track.
---@param url string|hash|url
---@param track integer 1-based track index
---@param alpha number
---@return boolean
function spine.set_track_alpha(url, track, alpha) end

---Adjust the live playback speed multiplier of an active animation track.
---@param url string|hash|url
---@param track integer 1-based track index
---@param time_scale number
---@return boolean
function spine.set_track_time_scale(url, track, time_scale) end

---Configure clip sub-range and rotation/hold options on an active animation track.
---@param url string|hash|url
---@param track integer 1-based track index
---@param opts { animation_start?: number, animation_end?: number, hold_previous?: boolean, shortest_rotation?: boolean }
---@return boolean
function spine.set_track_range(url, track, opts) end

---Reset one or all Physics 4.2 constraints (call after teleporting a character to avoid stretching).
---@param url string|hash|url
---@param constraint_name? string
---@return boolean
function spine.reset_physics(url, constraint_name) end

---Modify a Physics 4.2 constraint property at runtime (`wind`, `gravity`, `damping`, `inertia`, `strength`, `mix`, `mass`, `mass_inverse`).
---@param url string|hash|url
---@param constraint_name string
---@param prop_name string
---@param value number
---@return boolean
function spine.set_physics_property(url, constraint_name, prop_name, value) end

---Adjust live constraint mix (`kind` is `"ik"`, `"transform"`, `"path"`, or `"physics"`).
---@param url string|hash|url
---@param kind "ik"|"transform"|"path"|"physics"
---@param constraint_name string
---@param mix number
---@return boolean
function spine.set_constraint_mix(url, kind, constraint_name, mix) end

---Adjust a Path constraint's live position and optional spacing.
---@param url string|hash|url
---@param constraint_name string
---@param position number
---@param spacing? number
---@return boolean
function spine.set_path_position(url, constraint_name, position, spacing) end

---Apply a lightweight procedural offset to a bone without enabling `create_go_bones`.
---@param url string|hash|url
---@param bone_name string
---@param offset { x?: number, y?: number, rotation?: number, scale_x?: number, scale_y?: number }
---@return boolean
function spine.set_bone_offset(url, bone_name, offset) end

---Set a slot's runtime dark-tint color for two-color (`darkcolor`) materials.
---@param url string|hash|url
---@param slot_name string
---@param color vector4
---@return boolean
function spine.set_slot_dark_color(url, slot_name, color) end

---Play an animation filtered to a bone mask subtree (DragonBones `addBoneMask` parity).
---@param url string|hash|url
---@param anim_name string
---@param track integer 1-based track index
---@param bone_names string[]
---@param opts? { loop?: boolean, include_descendants?: boolean, invert?: boolean, include_slots?: boolean, include_constraints?: boolean, blend_duration?: number, alpha?: number, playback_rate?: number }
---@return boolean
function spine.play_masked_anim(url, anim_name, track, bone_names, opts) end

---Compose and apply multiple skins dynamically (paper-doll / dress-up).
---@param url string|hash|url
---@param skin_names string[]
---@return boolean
function spine.set_skins(url, skin_names) end

---Configure the transition crossfade duration between two animations.
---@param url string|hash|url
---@param from_anim string
---@param to_anim string
---@param duration number
---@return boolean
function spine.set_mix(url, from_anim, to_anim, duration) end

---Set the default crossfade duration for all animation transitions.
---@param url string|hash|url
---@param duration number
---@return boolean
function spine.set_default_mix(url, duration) end

---Convert a world-space position into a bone's local coordinate space.
---@param url string|hash|url
---@param bone_name string
---@param world_pos vector3
---@return vector3|nil local_pos
function spine.world_to_local(url, bone_name, world_pos) end

---Move an IK constraint's target bone directly to a world-space position (aiming / Foot IK).
---@param url string|hash|url
---@param ik_constraint_name string
---@param world_pos vector3
---@return boolean
function spine.set_ik_target(url, ik_constraint_name, world_pos) end

---Pre-bake all bone world matrices and slot attachment/color states for an animation at fixed FPS into a shared cache (DragonBones SHARED_CACHE parity).
---@param url string|hash|url
---@param anim_name string
---@param fps? number Defaults to 30
---@return integer|nil cache_id
function spine.bake_animation_cache(url, anim_name, fps) end

---Apply a pre-baked bone + slot pose from a shared cache in O(bones + slots) without running IK/physics solvers.
---@param url string|hash|url
---@param cache_id integer
---@param time number
---@param loop? boolean Defaults to true
---@return boolean
function spine.apply_baked_pose(url, cache_id, time, loop) end

---Dispose a previously baked shared animation cache.
---@param cache_id integer
function spine.release_baked_cache(cache_id) end

---@class gui
gui = gui or {}

---@param node node
---@param slot_name string
---@param point_name? string
---@return vector3|nil local_position
---@return number|nil rotation_degrees
function gui.get_spine_point(node, slot_name, point_name) end

---@param node node
---@param local_x number
---@param local_y number
---@return string|nil slot_name
---@return string|nil attachment_name
function gui.spine_hit_test(node, local_x, local_y) end

---@param node node
---@param from vector3
---@param to vector3
---@return string|nil slot_name
---@return string|nil attachment_name
function gui.spine_raycast(node, from, to) end

---@param node node
---@return vector3|nil min_pos
---@return vector3|nil max_pos
function gui.get_spine_aabb(node) end

---@param node node
---@param track integer
---@param blend_duration? number
function gui.set_spine_empty_anim(node, track, blend_duration) end

---@param node node
---@param track integer
---@param alpha number
---@return boolean
function gui.set_spine_track_alpha(node, track, alpha) end

---@param node node
---@param track integer
---@param time_scale number
---@return boolean
function gui.set_spine_track_time_scale(node, track, time_scale) end

---@param node node
---@param constraint_name? string
---@return boolean
function gui.reset_spine_physics(node, constraint_name) end

---@param node node
---@param constraint_name string
---@param prop_name string
---@param value number
---@return boolean
function gui.set_spine_physics_property(node, constraint_name, prop_name, value) end

---@param node node
---@param kind "ik"|"transform"|"path"|"physics"
---@param constraint_name string
---@param mix number
---@return boolean
function gui.set_spine_constraint_mix(node, kind, constraint_name, mix) end

---@param node node
---@param bone_name string
---@param offset { x?: number, y?: number, rotation?: number, scale_x?: number, scale_y?: number }
---@return boolean
function gui.set_spine_bone_offset(node, bone_name, offset) end

---@param node node
---@param slot_name string
---@param color vector4
---@return boolean
function gui.set_spine_slot_dark_color(node, slot_name, color) end

---@param node node
---@param track integer
---@param opts { animation_start?: number, animation_end?: number, hold_previous?: boolean, shortest_rotation?: boolean }
---@return boolean
function gui.set_spine_track_range(node, track, opts) end

---@param node node
---@param constraint_name string
---@param position number
---@param spacing? number
---@return boolean
function gui.set_spine_path_position(node, constraint_name, position, spacing) end

---@param node node
---@param skin_names string[]
---@return boolean
function gui.set_spine_skins(node, skin_names) end

---@param node node
---@param from_anim string
---@param to_anim string
---@param duration number
---@return boolean
function gui.set_spine_mix(node, from_anim, to_anim, duration) end

---@param node node
---@param duration number
---@return boolean
function gui.set_spine_default_mix(node, duration) end

---@param node node
---@param ik_constraint_name string
---@param local_pos vector3
---@return boolean
function gui.set_spine_ik_target(node, ik_constraint_name, local_pos) end

---@param node node
---@param anim_name string
---@param track integer
---@param bone_names string[]
---@param opts? { loop?: boolean, include_descendants?: boolean, invert?: boolean, include_slots?: boolean, include_constraints?: boolean, blend_duration?: number, alpha?: number, playback_rate?: number }
---@return boolean
function gui.play_spine_masked_anim(node, anim_name, track, bone_names, opts) end

---@param node node
---@param anim_name string
---@param fps? number
---@return integer|nil cache_id
function gui.bake_spine_animation_cache(node, anim_name, fps) end

---@param node node
---@param cache_id integer
---@param time number
---@param loop? boolean
---@return boolean
function gui.apply_spine_baked_pose(node, cache_id, time, loop) end

---@param node node
---@param anim_name string
---@param track integer
---@param loop? boolean
---@param delay? number
---@param blend_duration? number
---@return boolean
function gui.add_spine_anim(node, anim_name, track, loop, delay, blend_duration) end

---@param node node
---@param track integer
---@param blend_duration? number
---@param delay? number
---@return boolean
function gui.add_spine_empty_anim(node, track, blend_duration, delay) end

---@param node node
---@param track integer
---@return boolean
function gui.clear_spine_track(node, track) end

---@param node node
---@return boolean
function gui.clear_spine_tracks(node) end

---@param node node
---@param bone_name string
---@return vector3|nil local_position
---@return number|nil rotation_degrees
---@return vector3|nil scale
function gui.get_spine_bone_world(node, bone_name) end

---@param node node
---@param flip_x boolean
---@param flip_y? boolean
---@return boolean
function gui.set_spine_flip(node, flip_x, flip_y) end

---@param node node
---@param slot_name string
---@param attachment_name? string
---@return boolean
function gui.set_spine_slot_attachment(node, slot_name, attachment_name) end

---@param node node
---@param slot_name string
---@param color vector4
---@return boolean
function gui.set_spine_slot_color(node, slot_name, color) end
