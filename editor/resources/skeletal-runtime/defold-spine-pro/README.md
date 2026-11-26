# defold-spine-pro (Companion Runtime Extension for Defold `extension-spine` 4.10.2+)

Adds full Spine 4.2 & DragonBones runtime Lua APIs on top of `defold/extension-spine` (`4.10.2+`) for both **Game Objects (`spine.*`)** and **GUI Spine Nodes (`gui.*`)**:

- **Point & BoundingBox queries**:
  - `spine.get_point`, `spine.hit_test`, `spine.raycast`, `spine.get_aabb`
  - `gui.get_spine_point`, `gui.spine_hit_test`, `gui.spine_raycast`, `gui.get_spine_aabb`
- **AnimationState queues, tracks & crossfade mix table**:
  - `spine.set_empty_anim`, `spine.add_anim`, `spine.add_empty_anim`, `spine.clear_track`, `spine.clear_tracks`
  - `spine.set_track_alpha`, `spine.set_track_time_scale`, `spine.set_track_range`, `spine.set_mix`, `spine.set_default_mix`
  - `gui.set_spine_empty_anim`, `gui.add_spine_anim`, `gui.add_spine_empty_anim`, `gui.clear_spine_track`, `gui.clear_spine_tracks`, `gui.set_spine_track_alpha`, `gui.set_spine_track_time_scale`, `gui.set_spine_track_range`, `gui.set_spine_mix`, `gui.set_spine_default_mix`
- **Multi-skin paper-doll composition & live slot control**:
  - `spine.set_skins`, `spine.set_slot_attachment`, `spine.set_slot_color`, `spine.set_slot_dark_color`
  - `gui.set_spine_skins`, `gui.set_spine_slot_attachment`, `gui.set_spine_slot_color`, `gui.set_spine_slot_dark_color`
- **Zero-GO bone transforms, flip, IK targeting & constraints**:
  - `spine.get_bone_world`, `spine.world_to_local`, `spine.set_bone_offset`, `spine.set_flip`, `spine.set_ik_target`, `spine.set_constraint_mix`, `spine.set_path_position`
  - `gui.get_spine_bone_world`, `gui.set_spine_bone_offset`, `gui.set_spine_flip`, `gui.set_spine_ik_target`, `gui.set_spine_constraint_mix`, `gui.set_spine_path_position`
- **Physics 4.2 live control**:
  - `spine.reset_physics`, `spine.set_physics_property` (`wind`, `gravity`, `damping`, `inertia`, `strength`, `mix`, `mass`, `mass_inverse`)
  - `gui.reset_spine_physics`, `gui.set_spine_physics_property`
- **DragonBones parity (Bone Mask & Shared Animation Bake Cache)**:
  - `spine.play_masked_anim`, `spine.bake_animation_cache`, `spine.apply_baked_pose`, `spine.release_baked_cache`
  - `gui.play_spine_masked_anim`, `gui.bake_spine_animation_cache`, `gui.apply_spine_baked_pose`
- **Two-Color Tint (`darkcolor`) materials**:
  - GO: `assets/spine_tint_black.material`
  - GUI: `assets/gui_spine_tint_black.material`

## Usage
1. Depend on `https://github.com/defold/extension-spine/archive/refs/tags/4.10.2.zip` in `game.project`.
2. Copy this `defold-spine-pro/` folder into your project (or enable **Emit C++ runtime extension** in the Skeletal Animation Editor export menu).
3. Call any `spine.*` or `gui.*` function directly in Lua (full EmmyLua annotations in `api/spine_pro.lua`).
