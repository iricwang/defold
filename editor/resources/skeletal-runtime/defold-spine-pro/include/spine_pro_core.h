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

#ifndef DM_SPINE_PRO_CORE_H
#define DM_SPINE_PRO_CORE_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#include <spine/spine.h>

typedef struct SpineProPointResult {
    float x;
    float y;
    float rotation;
    int   found;
} SpineProPointResult;

typedef struct SpineProAABBResult {
    float min_x;
    float min_y;
    float max_x;
    float max_y;
    int   count;
} SpineProAABBResult;

typedef struct SpineProHitResult {
    const char* slot_name;
    const char* attachment_name;
    int         hit;
} SpineProHitResult;

typedef struct SpineProBoneOffset {
    float x;
    float y;
    float rotation;
    float scale_x;
    float scale_y;
    int   has_x;
    int   has_y;
    int   has_rotation;
    int   has_scale_x;
    int   has_scale_y;
} SpineProBoneOffset;

// Point attachment query (skeleton space; caller transforms by component world matrix).
SpineProPointResult SpineProGetPoint(spSkeleton* skeleton, const char* slot_name, const char* point_name);

// Real-time deformed BoundingBox polygon queries via spSkeletonBounds.
SpineProHitResult  SpineProHitTest(spSkeleton* skeleton, float local_x, float local_y);
SpineProHitResult  SpineProRaycast(spSkeleton* skeleton, float x1, float y1, float x2, float y2);
SpineProAABBResult SpineProGetAABB(spSkeleton* skeleton);

// AnimationState advanced track controls (0-based Spine track index).
spTrackEntry* SpineProSetEmptyAnim(spAnimationState* state, int track_index, float mix_duration);
spTrackEntry* SpineProAddAnim(spAnimationState* state, int track_index, const char* anim_name,
                              int loop, float delay, float mix_duration);
spTrackEntry* SpineProAddEmptyAnim(spAnimationState* state, int track_index,
                                   float mix_duration, float delay);
int SpineProClearTrack(spAnimationState* state, int track_index);
int SpineProClearTracks(spAnimationState* state);
int SpineProSetTrackAlpha(spAnimationState* state, int track_index, float alpha);
int SpineProSetTrackTimeScale(spAnimationState* state, int track_index, float time_scale);
int SpineProSetTrackRange(spAnimationState* state, int track_index,
                          float animation_start, float animation_end,
                          int hold_previous, int shortest_rotation);

// Zero-GO bone world query, skeleton flip, and live slot attachment / tint control.
typedef struct SpineProBoneWorldResult {
    float x;
    float y;
    float rotation;
    float scale_x;
    float scale_y;
    int   found;
} SpineProBoneWorldResult;

SpineProBoneWorldResult SpineProGetBoneWorld(spSkeleton* skeleton, const char* bone_name);
int SpineProSetFlip(spSkeleton* skeleton, int flip_x, int flip_y);
int SpineProSetSlotAttachment(spSkeleton* skeleton, const char* slot_name, const char* attachment_name);
int SpineProSetSlotColor(spSkeleton* skeleton, const char* slot_name,
                         float r, float g, float b, float a);

// Physics 4.2 live controls.
int SpineProResetPhysics(spSkeleton* skeleton, const char* constraint_name);
int SpineProSetPhysicsProperty(spSkeleton* skeleton, const char* constraint_name,
                               const char* prop_name, float value);

// Constraint live modulation & procedural bone offset.
int SpineProSetConstraintMix(spSkeleton* skeleton, const char* kind,
                             const char* constraint_name, float mix);
int SpineProSetPathPosition(spSkeleton* skeleton, const char* constraint_name,
                            float position, int has_spacing, float spacing);
int SpineProSetBoneOffset(spSkeleton* skeleton, const char* bone_name,
                          const SpineProBoneOffset* offset);

// Slot two-color tint dark-channel control.
int SpineProSetSlotDarkColor(spSkeleton* skeleton, const char* slot_name,
                             float r, float g, float b);

// Multi-skin runtime composition (paper-doll / dress-up).
// Creates a composed spSkin from skin_names and assigns it to skeleton (calling
// spSkeleton_setSlotsToSetupPose). Caller owns the returned spSkin and must
// dispose it with spSkin_dispose after replacing or finalizing.
spSkin* SpineProComposeAndSetSkins(spSkeleton* skeleton,
                                   const char* const* skin_names,
                                   int skin_name_count);

// AnimationStateData transition mix table helpers.
int SpineProSetMix(spAnimationState* state, const char* from_name, const char* to_name, float duration);
int SpineProSetDefaultMix(spAnimationState* state, float duration);

// Skeleton-local coordinate helper & one-call IK target positioning.
int SpineProWorldToBoneLocal(spSkeleton* skeleton, const char* bone_name,
                             float skel_x, float skel_y,
                             float* out_local_x, float* out_local_y);
int SpineProSetIkTarget(spSkeleton* skeleton, const char* ik_constraint_name,
                        float skel_x, float skel_y);

// Native runtime bone-mask filtering (DragonBones addBoneMask parity).
// Returns a lightweight filtered spAnimation referencing the source timelines;
// dispose with SpineProDisposeMaskedAnimation (never spAnimation_dispose directly).
spAnimation* SpineProCreateMaskedAnimation(spSkeleton* skeleton,
                                           const spAnimation* source,
                                           const char* const* bone_names,
                                           int bone_name_count,
                                           int include_descendants,
                                           int invert,
                                           int include_slots,
                                           int include_constraints);
void SpineProDisposeMaskedAnimation(spAnimation* masked);

// Shared Animation Bake Cache (DragonBones SHARED_CACHE parity).
// Pre-computes bone world matrices (a, b, c, d, worldX, worldY) AND per-slot
// attachment + RGBA/dark tint colors at fixed FPS so hundreds of instances can
// apply poses in O(bones + slots) without solver overhead.
typedef struct SpineProBakeCache {
    int          bones_count;
    int          slots_count;
    int          frame_count;
    float        fps;
    float        duration;
    float*       matrices;         // frame_count * bones_count * 6 floats: [a, b, c, d, worldX, worldY]
    float*       slot_colors;      // frame_count * slots_count * 7 floats: [r, g, b, a, dr, dg, db]
    uint8_t*     slot_has_dark;    // frame_count * slots_count flags
    const char** slot_attachments; // frame_count * slots_count attachment name pointers (or NULL)
} SpineProBakeCache;

SpineProBakeCache* SpineProBakeAnimation(spSkeleton* skeleton, const spAnimation* animation, float fps);
int  SpineProApplyBakedPose(const SpineProBakeCache* cache, spSkeleton* skeleton, float time, int loop);
void SpineProDisposeBakeCache(SpineProBakeCache* cache);

#ifdef __cplusplus
}
#endif

#endif // DM_SPINE_PRO_CORE_H
