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

#include "spine_pro_core.h"

#include <math.h>
#include <stdlib.h>
#include <string.h>

static int str_eq(const char* a, const char* b)
{
    return a && b && strcmp(a, b) == 0;
}

static spSlot* find_slot_by_name(spSkeleton* skeleton, const char* slot_name)
{
    if (!skeleton || !slot_name) return NULL;
    for (int i = 0; i < skeleton->slotsCount; ++i)
    {
        if (str_eq(skeleton->slots[i]->data->name, slot_name))
            return skeleton->slots[i];
    }
    return NULL;
}

static const char* find_slot_name_for_attachment(spSkeleton* skeleton, const spAttachment* att)
{
    if (!skeleton || !att) return NULL;
    for (int i = 0; i < skeleton->slotsCount; ++i)
    {
        if (skeleton->slots[i]->attachment == att)
            return skeleton->slots[i]->data->name;
    }
    return NULL;
}

extern "C" {

SpineProPointResult SpineProGetPoint(spSkeleton* skeleton, const char* slot_name, const char* point_name)
{
    SpineProPointResult out = {0.0f, 0.0f, 0.0f, 0};
    if (!skeleton || !slot_name) return out;

    spSlot* slot = find_slot_by_name(skeleton, slot_name);
    if (!slot) return out;

    spAttachment* att = NULL;
    if (point_name && point_name[0] != '\0')
    {
        att = spSkeleton_getAttachmentForSlotIndex(skeleton, slot->data->index, point_name);
    }
    else
    {
        att = slot->attachment;
    }

    if (!att || att->type != SP_ATTACHMENT_POINT) return out;

    spPointAttachment* point = (spPointAttachment*)att;
    spPointAttachment_computeWorldPosition(point, slot->bone, &out.x, &out.y);
    out.rotation = spPointAttachment_computeWorldRotation(point, slot->bone);
    out.found = 1;
    return out;
}

SpineProHitResult SpineProHitTest(spSkeleton* skeleton, float local_x, float local_y)
{
    SpineProHitResult out = {NULL, NULL, 0};
    if (!skeleton) return out;

    spSkeletonBounds* bounds = spSkeletonBounds_create();
    spSkeletonBounds_update(bounds, skeleton, 1);
    if (spSkeletonBounds_aabbContainsPoint(bounds, local_x, local_y))
    {
        spBoundingBoxAttachment* hit = spSkeletonBounds_containsPoint(bounds, local_x, local_y);
        if (hit)
        {
            out.hit = 1;
            out.attachment_name = hit->super.super.name;
            out.slot_name = find_slot_name_for_attachment(skeleton, &hit->super.super);
        }
    }
    spSkeletonBounds_dispose(bounds);
    return out;
}

SpineProHitResult SpineProRaycast(spSkeleton* skeleton, float x1, float y1, float x2, float y2)
{
    SpineProHitResult out = {NULL, NULL, 0};
    if (!skeleton) return out;

    spSkeletonBounds* bounds = spSkeletonBounds_create();
    spSkeletonBounds_update(bounds, skeleton, 1);
    if (spSkeletonBounds_aabbIntersectsSegment(bounds, x1, y1, x2, y2))
    {
        spBoundingBoxAttachment* hit = spSkeletonBounds_intersectsSegment(bounds, x1, y1, x2, y2);
        if (hit)
        {
            out.hit = 1;
            out.attachment_name = hit->super.super.name;
            out.slot_name = find_slot_name_for_attachment(skeleton, &hit->super.super);
        }
    }
    spSkeletonBounds_dispose(bounds);
    return out;
}

SpineProAABBResult SpineProGetAABB(spSkeleton* skeleton)
{
    SpineProAABBResult out = {0.0f, 0.0f, 0.0f, 0.0f, 0};
    if (!skeleton) return out;

    spSkeletonBounds* bounds = spSkeletonBounds_create();
    spSkeletonBounds_update(bounds, skeleton, 1);
    out.count = bounds->count;
    if (bounds->count > 0)
    {
        out.min_x = bounds->minX;
        out.min_y = bounds->minY;
        out.max_x = bounds->maxX;
        out.max_y = bounds->maxY;
    }
    spSkeletonBounds_dispose(bounds);
    return out;
}

spTrackEntry* SpineProSetEmptyAnim(spAnimationState* state, int track_index, float mix_duration)
{
    if (!state || track_index < 0) return NULL;
    return spAnimationState_setEmptyAnimation(state, track_index, mix_duration < 0.0f ? 0.0f : mix_duration);
}

spTrackEntry* SpineProAddAnim(spAnimationState* state, int track_index, const char* anim_name,
                              int loop, float delay, float mix_duration)
{
    if (!state || !state->data || !anim_name || track_index < 0) return NULL;
    if (!spSkeletonData_findAnimation(state->data->skeletonData, anim_name)) return NULL;
    spTrackEntry* entry = spAnimationState_addAnimationByName(state, track_index, anim_name, loop ? 1 : 0, delay);
    if (entry && mix_duration >= 0.0f)
        entry->mixDuration = mix_duration;
    return entry;
}

spTrackEntry* SpineProAddEmptyAnim(spAnimationState* state, int track_index,
                                   float mix_duration, float delay)
{
    if (!state || track_index < 0) return NULL;
    return spAnimationState_addEmptyAnimation(state, track_index, mix_duration < 0.0f ? 0.0f : mix_duration, delay);
}

int SpineProClearTrack(spAnimationState* state, int track_index)
{
    if (!state || track_index < 0) return 0;
    spAnimationState_clearTrack(state, track_index);
    return 1;
}

int SpineProClearTracks(spAnimationState* state)
{
    if (!state) return 0;
    spAnimationState_clearTracks(state);
    return 1;
}

SpineProBoneWorldResult SpineProGetBoneWorld(spSkeleton* skeleton, const char* bone_name)
{
    SpineProBoneWorldResult out = {0.0f, 0.0f, 0.0f, 1.0f, 1.0f, 0};
    if (!skeleton || !bone_name) return out;
    spBone* bone = spSkeleton_findBone(skeleton, bone_name);
    if (!bone) return out;
    out.x = bone->worldX;
    out.y = bone->worldY;
    out.rotation = spBone_getWorldRotationX(bone);
    out.scale_x = spBone_getWorldScaleX(bone);
    out.scale_y = spBone_getWorldScaleY(bone);
    out.found = 1;
    return out;
}

int SpineProSetFlip(spSkeleton* skeleton, int flip_x, int flip_y)
{
    if (!skeleton) return 0;
    float abs_x = fabsf(skeleton->scaleX);
    float abs_y = fabsf(skeleton->scaleY);
    if (abs_x < 1e-6f) abs_x = 1.0f;
    if (abs_y < 1e-6f) abs_y = 1.0f;
    skeleton->scaleX = flip_x ? -abs_x : abs_x;
    skeleton->scaleY = flip_y ? -abs_y : abs_y;
    spSkeleton_updateWorldTransform(skeleton, SP_PHYSICS_UPDATE);
    return 1;
}

int SpineProSetSlotAttachment(spSkeleton* skeleton, const char* slot_name, const char* attachment_name)
{
    if (!skeleton || !slot_name) return 0;
    return spSkeleton_setAttachment(skeleton, slot_name, (attachment_name && attachment_name[0] != '\0') ? attachment_name : NULL) ? 1 : 0;
}

int SpineProSetSlotColor(spSkeleton* skeleton, const char* slot_name,
                         float r, float g, float b, float a)
{
    spSlot* slot = find_slot_by_name(skeleton, slot_name);
    if (!slot) return 0;
    spColor_setFromFloats(&slot->color, r, g, b, a);
    return 1;
}

int SpineProSetTrackAlpha(spAnimationState* state, int track_index, float alpha)
{
    if (!state || track_index < 0) return 0;
    spTrackEntry* entry = spAnimationState_getCurrent(state, track_index);
    if (!entry) return 0;
    if (alpha < 0.0f) alpha = 0.0f;
    if (alpha > 1.0f) alpha = 1.0f;
    entry->alpha = alpha;
    return 1;
}

int SpineProSetTrackTimeScale(spAnimationState* state, int track_index, float time_scale)
{
    if (!state || track_index < 0) return 0;
    spTrackEntry* entry = spAnimationState_getCurrent(state, track_index);
    if (!entry) return 0;
    entry->timeScale = time_scale < 0.0f ? 0.0f : time_scale;
    return 1;
}

int SpineProSetTrackRange(spAnimationState* state, int track_index,
                          float animation_start, float animation_end,
                          int hold_previous, int shortest_rotation)
{
    if (!state || track_index < 0) return 0;
    spTrackEntry* entry = spAnimationState_getCurrent(state, track_index);
    if (!entry) return 0;
    if (animation_start >= 0.0f) entry->animationStart = animation_start;
    if (animation_end >= 0.0f) entry->animationEnd = animation_end;
    if (hold_previous >= 0) entry->holdPrevious = hold_previous ? 1 : 0;
    if (shortest_rotation >= 0) entry->shortestRotation = shortest_rotation ? 1 : 0;
    return 1;
}

int SpineProResetPhysics(spSkeleton* skeleton, const char* constraint_name)
{
    if (!skeleton) return 0;
    if (!constraint_name || constraint_name[0] == '\0')
    {
        for (int i = 0; i < skeleton->physicsConstraintsCount; ++i)
            spPhysicsConstraint_reset(skeleton->physicsConstraints[i]);
        return skeleton->physicsConstraintsCount > 0 ? 1 : 0;
    }
    for (int i = 0; i < skeleton->physicsConstraintsCount; ++i)
    {
        spPhysicsConstraint* pc = skeleton->physicsConstraints[i];
        if (str_eq(pc->data->name, constraint_name))
        {
            spPhysicsConstraint_reset(pc);
            return 1;
        }
    }
    return 0;
}

int SpineProSetPhysicsProperty(spSkeleton* skeleton, const char* constraint_name,
                               const char* prop_name, float value)
{
    if (!skeleton || !constraint_name || !prop_name) return 0;
    for (int i = 0; i < skeleton->physicsConstraintsCount; ++i)
    {
        spPhysicsConstraint* pc = skeleton->physicsConstraints[i];
        if (!str_eq(pc->data->name, constraint_name)) continue;
        if (str_eq(prop_name, "wind"))          { pc->wind = value; return 1; }
        if (str_eq(prop_name, "gravity"))       { pc->gravity = value; return 1; }
        if (str_eq(prop_name, "damping"))       { pc->damping = value; return 1; }
        if (str_eq(prop_name, "inertia"))       { pc->inertia = value; return 1; }
        if (str_eq(prop_name, "strength"))      { pc->strength = value; return 1; }
        if (str_eq(prop_name, "mix"))           { pc->mix = value; return 1; }
        if (str_eq(prop_name, "mass_inverse"))  { pc->massInverse = value; return 1; }
        if (str_eq(prop_name, "mass"))          { pc->massInverse = (value > 1e-6f) ? (1.0f / value) : 0.0f; return 1; }
        return 0;
    }
    return 0;
}

int SpineProSetConstraintMix(spSkeleton* skeleton, const char* kind,
                             const char* constraint_name, float mix)
{
    if (!skeleton || !kind || !constraint_name) return 0;
    if (mix < 0.0f) mix = 0.0f;
    if (mix > 1.0f) mix = 1.0f;

    if (str_eq(kind, "ik"))
    {
        for (int i = 0; i < skeleton->ikConstraintsCount; ++i)
        {
            if (str_eq(skeleton->ikConstraints[i]->data->name, constraint_name))
            {
                skeleton->ikConstraints[i]->mix = mix;
                return 1;
            }
        }
    }
    else if (str_eq(kind, "transform"))
    {
        for (int i = 0; i < skeleton->transformConstraintsCount; ++i)
        {
            spTransformConstraint* tc = skeleton->transformConstraints[i];
            if (str_eq(tc->data->name, constraint_name))
            {
                tc->mixRotate = mix;
                tc->mixX = mix;
                tc->mixY = mix;
                tc->mixScaleX = mix;
                tc->mixScaleY = mix;
                tc->mixShearY = mix;
                return 1;
            }
        }
    }
    else if (str_eq(kind, "path"))
    {
        for (int i = 0; i < skeleton->pathConstraintsCount; ++i)
        {
            spPathConstraint* pc = skeleton->pathConstraints[i];
            if (str_eq(pc->data->name, constraint_name))
            {
                pc->mixRotate = mix;
                pc->mixX = mix;
                pc->mixY = mix;
                return 1;
            }
        }
    }
    else if (str_eq(kind, "physics"))
    {
        for (int i = 0; i < skeleton->physicsConstraintsCount; ++i)
        {
            if (str_eq(skeleton->physicsConstraints[i]->data->name, constraint_name))
            {
                skeleton->physicsConstraints[i]->mix = mix;
                return 1;
            }
        }
    }
    return 0;
}

int SpineProSetPathPosition(spSkeleton* skeleton, const char* constraint_name,
                            float position, int has_spacing, float spacing)
{
    if (!skeleton || !constraint_name) return 0;
    for (int i = 0; i < skeleton->pathConstraintsCount; ++i)
    {
        spPathConstraint* pc = skeleton->pathConstraints[i];
        if (str_eq(pc->data->name, constraint_name))
        {
            pc->position = position;
            if (has_spacing) pc->spacing = spacing;
            return 1;
        }
    }
    return 0;
}

int SpineProSetBoneOffset(spSkeleton* skeleton, const char* bone_name,
                          const SpineProBoneOffset* offset)
{
    if (!skeleton || !bone_name || !offset) return 0;
    spBone* bone = spSkeleton_findBone(skeleton, bone_name);
    if (!bone) return 0;

    if (offset->has_x)        bone->x = bone->data->x + offset->x;
    if (offset->has_y)        bone->y = bone->data->y + offset->y;
    if (offset->has_rotation) bone->rotation = bone->data->rotation + offset->rotation;
    if (offset->has_scale_x)  bone->scaleX = bone->data->scaleX * offset->scale_x;
    if (offset->has_scale_y)  bone->scaleY = bone->data->scaleY * offset->scale_y;
    spSkeleton_updateWorldTransform(skeleton, SP_PHYSICS_UPDATE);
    return 1;
}

int SpineProSetSlotDarkColor(spSkeleton* skeleton, const char* slot_name,
                             float r, float g, float b)
{
    spSlot* slot = find_slot_by_name(skeleton, slot_name);
    if (!slot) return 0;
    if (!slot->darkColor)
    {
        slot->darkColor = spColor_create();
    }
    spColor_setFromFloats(slot->darkColor, r, g, b, 1.0f);
    return 1;
}

spSkin* SpineProComposeAndSetSkins(spSkeleton* skeleton,
                                   const char* const* skin_names,
                                   int skin_name_count)
{
    if (!skeleton || !skeleton->data || !skin_names || skin_name_count <= 0) return NULL;
    spSkin* combined = spSkin_create("spine_pro_combined");
    if (!combined) return NULL;

    int added = 0;
    for (int i = 0; i < skin_name_count; ++i)
    {
        if (!skin_names[i] || skin_names[i][0] == '\0') continue;
        spSkin* src = spSkeletonData_findSkin(skeleton->data, skin_names[i]);
        if (src)
        {
            spSkin_addSkin(combined, src);
            ++added;
        }
    }
    if (added == 0)
    {
        spSkin_dispose(combined);
        return NULL;
    }

    spSkeleton_setSkin(skeleton, combined);
    spSkeleton_setSlotsToSetupPose(skeleton);
    spSkeleton_updateWorldTransform(skeleton, SP_PHYSICS_UPDATE);
    return combined;
}

int SpineProSetMix(spAnimationState* state, const char* from_name, const char* to_name, float duration)
{
    if (!state || !state->data || !from_name || !to_name) return 0;
    if (!spSkeletonData_findAnimation(state->data->skeletonData, from_name)) return 0;
    if (!spSkeletonData_findAnimation(state->data->skeletonData, to_name)) return 0;
    spAnimationStateData_setMixByName(state->data, from_name, to_name, duration < 0.0f ? 0.0f : duration);
    return 1;
}

int SpineProSetDefaultMix(spAnimationState* state, float duration)
{
    if (!state || !state->data) return 0;
    state->data->defaultMix = duration < 0.0f ? 0.0f : duration;
    return 1;
}

int SpineProWorldToBoneLocal(spSkeleton* skeleton, const char* bone_name,
                             float skel_x, float skel_y,
                             float* out_local_x, float* out_local_y)
{
    if (!skeleton || !bone_name || !out_local_x || !out_local_y) return 0;
    spBone* bone = spSkeleton_findBone(skeleton, bone_name);
    if (!bone) return 0;
    spBone_worldToLocal(bone, skel_x, skel_y, out_local_x, out_local_y);
    return 1;
}

int SpineProSetIkTarget(spSkeleton* skeleton, const char* ik_constraint_name,
                        float skel_x, float skel_y)
{
    if (!skeleton || !ik_constraint_name) return 0;
    spIkConstraint* ik = NULL;
    for (int i = 0; i < skeleton->ikConstraintsCount; ++i)
    {
        if (str_eq(skeleton->ikConstraints[i]->data->name, ik_constraint_name))
        {
            ik = skeleton->ikConstraints[i];
            break;
        }
    }
    if (!ik || !ik->target) return 0;
    spBone* target = ik->target;
    if (target->parent)
    {
        float lx = 0.0f, ly = 0.0f;
        spBone_worldToLocal(target->parent, skel_x, skel_y, &lx, &ly);
        target->x = lx;
        target->y = ly;
    }
    else
    {
        target->x = skel_x;
        target->y = skel_y;
    }
    spSkeleton_updateWorldTransform(skeleton, SP_PHYSICS_UPDATE);
    return 1;
}

static int bone_index_allowed(spSkeleton* skeleton, const uint8_t* allowed_bones, int bone_idx)
{
    return bone_idx >= 0 && bone_idx < skeleton->bonesCount && allowed_bones[bone_idx] != 0;
}

static int slot_index_allowed(spSkeleton* skeleton, const uint8_t* allowed_bones, int slot_idx)
{
    if (slot_idx < 0 || slot_idx >= skeleton->slotsCount) return 0;
    int bone_idx = skeleton->slots[slot_idx]->bone->data->index;
    return bone_index_allowed(skeleton, allowed_bones, bone_idx);
}

static int timeline_matches_mask(spSkeleton* skeleton,
                                 const spTimeline* tl,
                                 const uint8_t* allowed_bones,
                                 int include_slots,
                                 int include_constraints)
{
    if (!tl) return 0;
    switch (tl->type)
    {
        case SP_TIMELINE_ROTATE:
        case SP_TIMELINE_TRANSLATE:
        case SP_TIMELINE_TRANSLATEX:
        case SP_TIMELINE_TRANSLATEY:
        case SP_TIMELINE_SCALE:
        case SP_TIMELINE_SCALEX:
        case SP_TIMELINE_SCALEY:
        case SP_TIMELINE_SHEAR:
        case SP_TIMELINE_SHEARX:
        case SP_TIMELINE_SHEARY:
        case SP_TIMELINE_INHERIT: {
            int bone_idx = (int)(tl->propertyIds[0] & 0xFFFFFFFFULL);
            return bone_index_allowed(skeleton, allowed_bones, bone_idx);
        }
        case SP_TIMELINE_ATTACHMENT:
        case SP_TIMELINE_RGBA:
        case SP_TIMELINE_RGB:
        case SP_TIMELINE_RGBA2:
        case SP_TIMELINE_RGB2:
        case SP_TIMELINE_ALPHA: {
            if (!include_slots) return 0;
            int slot_idx = (int)(tl->propertyIds[0] & 0xFFFFFFFFULL);
            return slot_index_allowed(skeleton, allowed_bones, slot_idx);
        }
        case SP_TIMELINE_DEFORM: {
            if (!include_slots) return 0;
            const spDeformTimeline* dt = (const spDeformTimeline*)tl;
            return slot_index_allowed(skeleton, allowed_bones, dt->slotIndex);
        }
        case SP_TIMELINE_SEQUENCE: {
            if (!include_slots) return 0;
            const spSequenceTimeline* st = (const spSequenceTimeline*)tl;
            return slot_index_allowed(skeleton, allowed_bones, st->slotIndex);
        }
        case SP_TIMELINE_IKCONSTRAINT: {
            if (!include_constraints) return 0;
            int idx = (int)(tl->propertyIds[0] & 0xFFFFFFFFULL);
            if (idx < 0 || idx >= skeleton->ikConstraintsCount) return 0;
            const spIkConstraint* c = skeleton->ikConstraints[idx];
            if (c->target && bone_index_allowed(skeleton, allowed_bones, c->target->data->index)) return 1;
            for (int i = 0; i < c->bonesCount; ++i)
                if (bone_index_allowed(skeleton, allowed_bones, c->bones[i]->data->index)) return 1;
            return 0;
        }
        case SP_TIMELINE_TRANSFORMCONSTRAINT: {
            if (!include_constraints) return 0;
            int idx = (int)(tl->propertyIds[0] & 0xFFFFFFFFULL);
            if (idx < 0 || idx >= skeleton->transformConstraintsCount) return 0;
            const spTransformConstraint* c = skeleton->transformConstraints[idx];
            if (c->target && bone_index_allowed(skeleton, allowed_bones, c->target->data->index)) return 1;
            for (int i = 0; i < c->bonesCount; ++i)
                if (bone_index_allowed(skeleton, allowed_bones, c->bones[i]->data->index)) return 1;
            return 0;
        }
        case SP_TIMELINE_PATHCONSTRAINTPOSITION:
        case SP_TIMELINE_PATHCONSTRAINTSPACING:
        case SP_TIMELINE_PATHCONSTRAINTMIX: {
            if (!include_constraints) return 0;
            int idx = (int)(tl->propertyIds[0] & 0xFFFFFFFFULL);
            if (idx < 0 || idx >= skeleton->pathConstraintsCount) return 0;
            const spPathConstraint* c = skeleton->pathConstraints[idx];
            if (c->target && slot_index_allowed(skeleton, allowed_bones, c->target->data->index)) return 1;
            for (int i = 0; i < c->bonesCount; ++i)
                if (bone_index_allowed(skeleton, allowed_bones, c->bones[i]->data->index)) return 1;
            return 0;
        }
        case SP_TIMELINE_PHYSICSCONSTRAINT_INERTIA:
        case SP_TIMELINE_PHYSICSCONSTRAINT_STRENGTH:
        case SP_TIMELINE_PHYSICSCONSTRAINT_DAMPING:
        case SP_TIMELINE_PHYSICSCONSTRAINT_MASS:
        case SP_TIMELINE_PHYSICSCONSTRAINT_WIND:
        case SP_TIMELINE_PHYSICSCONSTRAINT_GRAVITY:
        case SP_TIMELINE_PHYSICSCONSTRAINT_MIX:
        case SP_TIMELINE_PHYSICSCONSTRAINT_RESET: {
            if (!include_constraints) return 0;
            int idx = (int)(tl->propertyIds[0] & 0xFFFFFFFFULL);
            if (idx < 0 || idx >= skeleton->physicsConstraintsCount) return 0;
            const spPhysicsConstraint* c = skeleton->physicsConstraints[idx];
            return c->bone && bone_index_allowed(skeleton, allowed_bones, c->bone->data->index);
        }
        default:
            return 0;
    }
}

spAnimation* SpineProCreateMaskedAnimation(spSkeleton* skeleton,
                                           const spAnimation* source,
                                           const char* const* bone_names,
                                           int bone_name_count,
                                           int include_descendants,
                                           int invert,
                                           int include_slots,
                                           int include_constraints)
{
    if (!skeleton || !source || skeleton->bonesCount <= 0) return NULL;
    uint8_t* allowed = (uint8_t*)calloc((size_t)skeleton->bonesCount, 1);
    if (!allowed) return NULL;

    for (int i = 0; i < bone_name_count; ++i)
    {
        if (!bone_names || !bone_names[i]) continue;
        spBone* b = spSkeleton_findBone(skeleton, bone_names[i]);
        if (b && b->data->index >= 0 && b->data->index < skeleton->bonesCount)
            allowed[b->data->index] = 1;
    }

    if (include_descendants)
    {
        // Skeleton bones are topologically ordered (parents precede children).
        for (int i = 0; i < skeleton->bonesCount; ++i)
        {
            spBone* parent = skeleton->bones[i]->parent;
            if (parent && allowed[parent->data->index])
                allowed[i] = 1;
        }
    }

    if (invert)
    {
        for (int i = 0; i < skeleton->bonesCount; ++i)
            allowed[i] = allowed[i] ? 0 : 1;
    }

    spTimelineArray* filtered = spTimelineArray_create(source->timelines->size);
    for (int i = 0; i < source->timelines->size; ++i)
    {
        spTimeline* tl = source->timelines->items[i];
        if (timeline_matches_mask(skeleton, tl, allowed, include_slots, include_constraints))
            spTimelineArray_add(filtered, tl);
    }

    free(allowed);
    return spAnimation_create(source->name, filtered, source->duration);
}

void SpineProDisposeMaskedAnimation(spAnimation* masked)
{
    if (!masked) return;
    // Timelines are borrowed from the source spSkeletonData animation; clear before dispose.
    if (masked->timelines)
        masked->timelines->size = 0;
    spAnimation_dispose(masked);
}

SpineProBakeCache* SpineProBakeAnimation(spSkeleton* skeleton, const spAnimation* animation, float fps)
{
    if (!skeleton || !animation || skeleton->bonesCount <= 0 || fps <= 0.0f) return NULL;
    float duration = animation->duration > 0.0f ? animation->duration : 0.0f;
    int frame_count = duration > 0.0f ? ((int)ceilf(duration * fps) + 1) : 1;
    if (frame_count < 1) frame_count = 1;
    if (frame_count > 4096) frame_count = 4096;

    SpineProBakeCache* cache = (SpineProBakeCache*)calloc(1, sizeof(SpineProBakeCache));
    if (!cache) return NULL;
    cache->bones_count = skeleton->bonesCount;
    cache->slots_count = skeleton->slotsCount;
    cache->frame_count = frame_count;
    cache->fps = fps;
    cache->duration = duration;
    cache->matrices = (float*)malloc(sizeof(float) * (size_t)frame_count * (size_t)skeleton->bonesCount * 6u);
    if (skeleton->slotsCount > 0)
    {
        cache->slot_colors = (float*)calloc((size_t)frame_count * (size_t)skeleton->slotsCount * 7u, sizeof(float));
        cache->slot_has_dark = (uint8_t*)calloc((size_t)frame_count * (size_t)skeleton->slotsCount, sizeof(uint8_t));
        cache->slot_attachments = (const char**)calloc((size_t)frame_count * (size_t)skeleton->slotsCount, sizeof(const char*));
    }
    if (!cache->matrices || (skeleton->slotsCount > 0 && (!cache->slot_colors || !cache->slot_has_dark || !cache->slot_attachments)))
    {
        SpineProDisposeBakeCache(cache);
        return NULL;
    }

    spSkeleton* scratch = spSkeleton_create(skeleton->data);
    spSkeleton_setToSetupPose(scratch);
    if (skeleton->skin) spSkeleton_setSkin(scratch, skeleton->skin);

    float last_t = 0.0f;
    for (int f = 0; f < frame_count; ++f)
    {
        float t = (frame_count == 1) ? 0.0f : ((float)f / fps);
        if (t > duration) t = duration;
        spAnimation_apply(animation, scratch, last_t, t, 0, NULL, NULL, 1.0f, SP_MIX_BLEND_SETUP, SP_MIX_DIRECTION_IN);
        spSkeleton_updateWorldTransform(scratch, SP_PHYSICS_UPDATE);
        last_t = t;

        float* dst = cache->matrices + ((size_t)f * (size_t)cache->bones_count * 6u);
        for (int b = 0; b < cache->bones_count; ++b)
        {
            const spBone* bone = scratch->bones[b];
            dst[b * 6 + 0] = bone->a;
            dst[b * 6 + 1] = bone->b;
            dst[b * 6 + 2] = bone->c;
            dst[b * 6 + 3] = bone->d;
            dst[b * 6 + 4] = bone->worldX;
            dst[b * 6 + 5] = bone->worldY;
        }

        if (cache->slots_count > 0)
        {
            float* cdst = cache->slot_colors + ((size_t)f * (size_t)cache->slots_count * 7u);
            uint8_t* hdst = cache->slot_has_dark + ((size_t)f * (size_t)cache->slots_count);
            const char** adst = cache->slot_attachments + ((size_t)f * (size_t)cache->slots_count);
            for (int s = 0; s < cache->slots_count; ++s)
            {
                const spSlot* slot = scratch->slots[s];
                cdst[s * 7 + 0] = slot->color.r;
                cdst[s * 7 + 1] = slot->color.g;
                cdst[s * 7 + 2] = slot->color.b;
                cdst[s * 7 + 3] = slot->color.a;
                if (slot->darkColor)
                {
                    hdst[s] = 1;
                    cdst[s * 7 + 4] = slot->darkColor->r;
                    cdst[s * 7 + 5] = slot->darkColor->g;
                    cdst[s * 7 + 6] = slot->darkColor->b;
                }
                else
                {
                    hdst[s] = 0;
                    cdst[s * 7 + 4] = 0.0f;
                    cdst[s * 7 + 5] = 0.0f;
                    cdst[s * 7 + 6] = 0.0f;
                }
                adst[s] = slot->attachment ? slot->attachment->name : NULL;
            }
        }
    }

    spSkeleton_dispose(scratch);
    return cache;
}

int SpineProApplyBakedPose(const SpineProBakeCache* cache, spSkeleton* skeleton, float time, int loop)
{
    if (!cache || !skeleton || !cache->matrices || cache->bones_count != skeleton->bonesCount || cache->frame_count <= 0)
        return 0;

    float t = time;
    if (cache->duration > 0.0f)
    {
        if (loop)
        {
            t = fmodf(t, cache->duration);
            if (t < 0.0f) t += cache->duration;
        }
        else
        {
            if (t < 0.0f) t = 0.0f;
            if (t > cache->duration) t = cache->duration;
        }
    }
    else
    {
        t = 0.0f;
    }

    float fpos = t * cache->fps;
    int f0 = (int)floorf(fpos);
    if (f0 < 0) f0 = 0;
    if (f0 >= cache->frame_count) f0 = cache->frame_count - 1;
    int f1 = (f0 + 1 < cache->frame_count) ? (f0 + 1) : f0;
    float alpha = (f0 == f1) ? 0.0f : (fpos - (float)f0);
    if (alpha < 0.0f) alpha = 0.0f;
    if (alpha > 1.0f) alpha = 1.0f;

    const float* m0 = cache->matrices + ((size_t)f0 * (size_t)cache->bones_count * 6u);
    const float* m1 = cache->matrices + ((size_t)f1 * (size_t)cache->bones_count * 6u);
    const float inv = 1.0f - alpha;

    for (int b = 0; b < cache->bones_count; ++b)
    {
        spBone* bone = skeleton->bones[b];
        const int o = b * 6;
        bone->a      = m0[o + 0] * inv + m1[o + 0] * alpha;
        bone->b      = m0[o + 1] * inv + m1[o + 1] * alpha;
        bone->c      = m0[o + 2] * inv + m1[o + 2] * alpha;
        bone->d      = m0[o + 3] * inv + m1[o + 3] * alpha;
        bone->worldX = m0[o + 4] * inv + m1[o + 4] * alpha;
        bone->worldY = m0[o + 5] * inv + m1[o + 5] * alpha;
    }

    if (cache->slots_count > 0 && cache->slots_count == skeleton->slotsCount && cache->slot_colors && cache->slot_attachments)
    {
        const float* c0 = cache->slot_colors + ((size_t)f0 * (size_t)cache->slots_count * 7u);
        const float* c1 = cache->slot_colors + ((size_t)f1 * (size_t)cache->slots_count * 7u);
        const uint8_t* h0 = cache->slot_has_dark + ((size_t)f0 * (size_t)cache->slots_count);
        const char* const* a0 = cache->slot_attachments + ((size_t)f0 * (size_t)cache->slots_count);
        for (int s = 0; s < cache->slots_count; ++s)
        {
            spSlot* slot = skeleton->slots[s];
            const int o = s * 7;
            slot->color.r = c0[o + 0] * inv + c1[o + 0] * alpha;
            slot->color.g = c0[o + 1] * inv + c1[o + 1] * alpha;
            slot->color.b = c0[o + 2] * inv + c1[o + 2] * alpha;
            slot->color.a = c0[o + 3] * inv + c1[o + 3] * alpha;
            if (h0[s])
            {
                if (!slot->darkColor) slot->darkColor = spColor_create();
                slot->darkColor->r = c0[o + 4] * inv + c1[o + 4] * alpha;
                slot->darkColor->g = c0[o + 5] * inv + c1[o + 5] * alpha;
                slot->darkColor->b = c0[o + 6] * inv + c1[o + 6] * alpha;
                slot->darkColor->a = 1.0f;
            }
            const char* att_name = a0[s];
            spAttachment* target = att_name ? spSkeleton_getAttachmentForSlotIndex(skeleton, s, att_name) : NULL;
            if (slot->attachment != target)
                spSlot_setAttachment(slot, target);
        }
    }
    return 1;
}

void SpineProDisposeBakeCache(SpineProBakeCache* cache)
{
    if (!cache) return;
    free(cache->matrices);
    free(cache->slot_colors);
    free(cache->slot_has_dark);
    free(cache->slot_attachments);
    free(cache);
}

} // extern "C"
