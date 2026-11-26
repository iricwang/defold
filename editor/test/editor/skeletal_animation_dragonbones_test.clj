;; Copyright 2020-2026 The Defold Foundation
;; Copyright 2014-2020 King
;; Copyright 2009-2014 Ragnar Svensson, Christian Murray
;; Licensed under the Defold License version 1.0 (the "License"); you may not use
;; this file except in compliance with the License.
;;
;; You may obtain a copy of the License, together with FAQs at
;; https://www.defold.com/license
;;
;; Unless required by applicable law or agreed to in writing, software distributed
;; under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR
;; CONDITIONS OF ANY KIND, either express or implied. See the License for the
;; specific language governing permissions and limitations under the License.

(ns editor.skeletal-animation-dragonbones-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [editor.fs :as fs]
            [editor.skeletal-animation-dragonbones :as dragonbones]
            [editor.skeletal-animation-project :as project])
  (:import [java.awt Color]
           [java.awt.image BufferedImage]
           [javax.imageio ImageIO]))

(set! *warn-on-reflection* true)

(defn- write-test-atlas! [dir stem]
  (let [sheet (BufferedImage. 64 64 BufferedImage/TYPE_INT_ARGB)
        g (.createGraphics sheet)]
    (try
      ;; Unrotated 16x12 red subtexture at (0, 0)
      (.setColor g (Color. 220 40 30 255))
      (.fillRect g 0 0 16 12)
      ;; Rotated 90 deg CW subtexture: logical 20x10 stored as 10x20 at (20, 0)
      ;; Put a distinct blue marker at top-left of logical image => top-right of rotated rect (x=29, y=0)
      (.setColor g (Color. 40 200 60 255))
      (.fillRect g 20 0 10 20)
      (.setRGB sheet 29 0 (unchecked-int 0xFF0000FF))
      (finally (.dispose g)))
    (let [png-file (io/file dir (str stem "_tex.png"))
          tex-file (io/file dir (str stem "_tex.json"))]
      (ImageIO/write sheet "png" png-file)
      (spit tex-file
            (json/write-str
              {"name" stem
               "imagePath" (.getName png-file)
               "width" 64 "height" 64
               "SubTexture" [{"name" "body" "x" 0 "y" 0 "width" 16 "height" 12
                              "frameX" -2 "frameY" -4 "frameWidth" 20 "frameHeight" 20}
                             {"name" "arm" "x" 20 "y" 0 "width" 20 "height" 10 "rotated" true}]}))
      {:png png-file :tex tex-file})))

(defn- sample-db-json []
  {"name" "Hero"
   "version" "5.5"
   "frameRate" 24
   "armature"
   [{"name" "hero"
     "frameRate" 24
     "aabb" {"x" -50 "y" -80 "width" 100 "height" 160}
     "bone" [{"name" "root"}
             {"name" "torso" "parent" "root" "length" 50
              "transform" {"x" 10 "y" -20 "skX" 30 "skY" 30 "scX" 1.0 "scY" 1.0}
              "inheritScale" false}
             {"name" "arm" "parent" "torso" "length" 40
              "transform" {"x" 50 "y" 0 "skX" 10 "skY" 25}}
             {"name" "ik_target" "parent" "root" "transform" {"x" 80 "y" -10}}]
     "slot" [{"name" "body_slot" "parent" "torso" "displayIndex" 0
              "blendMode" "add"
              "color" {"rM" 100 "gM" 50 "bM" 50 "aM" 100 "rO" 128 "gO" 0 "bO" 64}}
             {"name" "arm_slot" "parent" "arm" "displayIndex" 0 "blendMode" "normal"}
             {"name" "hit_slot" "parent" "torso" "displayIndex" 0}
             {"name" "child_slot" "parent" "torso" "displayIndex" 0}]
     "ik" [{"name" "arm_ik" "bone" "arm" "target" "ik_target" "chain" 1 "bendPositive" true "weight" 0.8}]
     "skin" [{"name" ""
              "slot" [{"name" "body_slot"
                       "display" [{"name" "body" "type" "image" "transform" {"x" 4 "y" -6 "skX" 15 "skY" 15}}]}
                      {"name" "arm_slot"
                       "display" [{"name" "arm" "type" "mesh"
                                   "vertices" [0 0 20 0 20 -10 0 -10]
                                   "uvs" [0 0 1 0 1 1 0 1]
                                   "triangles" [0 1 2 0 2 3]
                                   "weights" [1 2 1.0, 1 2 1.0, 1 2 1.0, 1 2 1.0]}]}
                      {"name" "hit_slot"
                       "display" [{"name" "hitbox" "type" "boundingBox" "subType" "rectangle" "width" 40 "height" 20}]}
                      {"name" "child_slot"
                       "display" [{"name" "weapon_fx" "type" "armature" "transform" {"x" 12 "y" -4}}]}]}]
     "animation" [{"name" "attack"
                   "duration" 24
                   "bone" [{"name" "torso"
                            "translateFrame" [{"duration" 12 "x" 0 "y" 0 "curve" [0.25 0.0 0.75 1.0]}
                                              {"duration" 12 "x" 20 "y" -10}]
                            "rotateFrame" [{"duration" 12 "rotate" 0 "tweenEasing" 0}
                                           {"duration" 12 "rotate" 45}]}]
                   "slot" [{"name" "body_slot"
                            "displayFrame" [{"duration" 12 "value" 0}
                                            {"duration" 12 "value" -1}]
                            "colorFrame" [{"duration" 12 "value" {"rM" 100 "gM" 100 "bM" 100 "aM" 100 "rO" 0 "gO" 0 "bO" 0}}
                                          {"duration" 12 "value" {"rM" 100 "gM" 50 "bM" 50 "aM" 80 "rO" 255 "gO" 0 "bO" 0}}]}]
                   "ffd" [{"skin" "" "slot" "arm_slot" "name" "arm"
                           "frame" [{"duration" 12 "offset" 0 "vertices" [0 0 2 -4]}
                                    {"duration" 12 "offset" 0 "vertices" [0 0 0 0]}]}]
                   "zOrder" {"frame" [{"duration" 12 "zOrder" [0 1]}]}
                   "frame" [{"duration" 6 "event" "hit"}
                            {"duration" 6 "sound" "slash.wav"}]}]}
    {"name" "weapon_fx"
     "frameRate" 24
     "bone" [{"name" "root"}]
     "slot" [{"name" "fx_slot" "parent" "root" "displayIndex" 0}]
     "skin" [{"name" "" "slot" [{"name" "fx_slot" "display" [{"name" "body" "type" "image"}]}]}]
     "animation" []}]})

;; Verifies DragonBones 5.5 JSON conversion math (Y-down to Y-up, skew/shear,
;; inherit modes, ColorTransform to two-color tint, IK bend inversion, mesh
;; weights, bounding boxes, nested child armature warning, and animations).
(deftest dragonbones-armature-conversion-test
  (let [db (sample-db-json)]
    (is (dragonbones/dragonbones-json? db))
    (is (not (dragonbones/dragonbones-json? {"skeleton" {"spine" "4.2.0"}})))
    (let [{:keys [name source warnings]} (dragonbones/armature->spine-json (first (get db "armature")) 24.0 {} "hero_images")]
      (is (= "hero" name))
      (is (= "4.2.0" (get-in source ["skeleton" "spine"])))
      (let [bones (into {} (map (juxt #(get % "name") identity)) (get source "bones"))
            torso (get bones "torso")
            arm (get bones "arm")]
        (is (= 10.0 (get torso "x")))
        (is (= 20.0 (get torso "y")))
        (is (= -30.0 (get torso "rotation")))
        (is (= "noScale" (get torso "inherit")))
        (is (= -25.0 (get arm "rotation")))
        (is (= 15.0 (get arm "shearY"))))
      (let [slots (into {} (map (juxt #(get % "name") identity)) (get source "slots"))
            body-slot (get slots "body_slot")]
        (is (= "additive" (get body-slot "blend")))
        (is (= "ff8080ff" (get body-slot "color")))
        (is (= "800040" (get body-slot "dark"))))
      (let [ik (first (get source "ik"))]
        (is (= ["torso" "arm"] (get ik "bones")))
        (is (= "ik_target" (get ik "target")))
        (is (false? (get ik "bendPositive")))
        (is (= 0.8 (get ik "mix"))))
      (let [atts (get-in source ["skins" 0 "attachments"])
            hit-box (get-in atts ["hit_slot" "hitbox"])
            child-pt (get-in atts ["child_slot" "weapon_fx"])
            arm-mesh (get-in atts ["arm_slot" "arm"])]
        (is (= "boundingbox" (get hit-box "type")))
        (is (= 4 (get hit-box "vertexCount")))
        (is (= "point" (get child-pt "type")))
        (is (= "mesh" (get arm-mesh "type")))
        (is (> (count (get arm-mesh "vertices")) (count (get arm-mesh "uvs")))))
      (let [attack (get-in source ["animations" "attack"])]
        (is (= 2 (count (get-in attack ["bones" "torso" "translate"]))))
        (is (= -45.0 (get-in attack ["bones" "torso" "rotate" 1 "value"])))
        (is (= 2 (count (get-in attack ["slots" "body_slot" "rgba2"]))))
        (is (= 2 (count (get-in attack ["attachments" "default" "arm_slot" "arm" "deform"]))))
        (is (= 1 (count (get attack "drawOrder"))))
        (is (= 2 (count (get attack "events"))))
        (is (= "slash.wav" (get-in source ["events" "sound_slash.wav" "audio"]))))
      (is (some #(clojure.string/includes? % "weapon_fx") warnings)))))

;; Verifies end-to-end DragonBones import with *_tex.json atlas slicing,
;; rotated subtexture un-rotation, trim frame restoration, and multi-armature
;; workspace assembly without overwriting source files.
(deftest dragonbones-import-and-atlas-slicing-test
  (let [tmp-dir (fs/create-temp-directory! "db-import-test")
        src-dir (doto (io/file tmp-dir "source") .mkdirs)
        proj-dir (doto (io/file tmp-dir "project") .mkdirs)]
    (try
      (write-test-atlas! src-dir "hero")
      (let [ske-file (io/file src-dir "hero_ske.json")]
        (spit ske-file (json/write-str (sample-db-json)))
        (let [{:keys [document files]} (dragonbones/import-file! ske-file proj-dir)]
          (is (= "hero" (:name document)))
          (is (= 2 (count (project/documents document))))
          (is (= 2 (count files)))
          (let [body-png (first (filter #(= "body.png" (.getName ^java.io.File %)) files))
                arm-png (first (filter #(= "arm.png" (.getName ^java.io.File %)) files))
                body-img (ImageIO/read ^java.io.File body-png)
                arm-img (ImageIO/read ^java.io.File arm-png)]
            ;; frameWidth=20, frameHeight=20 with frameX=-2, frameY=-4
            (is (= 20 (.getWidth body-img)))
            (is (= 20 (.getHeight body-img)))
            (is (zero? (bit-and 0xFF (unsigned-bit-shift-right (.getRGB body-img 0 0) 24))))
            (is (= 255 (bit-and 0xFF (unsigned-bit-shift-right (.getRGB body-img 2 4) 24))))
            ;; Rotated 90 deg CW stored as 10x20 restores to 20x10 with blue marker at (0, 0)
            (is (= 20 (.getWidth arm-img)))
            (is (= 10 (.getHeight arm-img)))
            (is (= (unchecked-int 0xFF0000FF) (.getRGB arm-img 0 0))))))
      (finally
        (fs/delete-directory! tmp-dir {:fail :silently})))))

;; Verifies direct DragonBones Pro .dbproj import with loose images inside a
;; sibling library/ directory when no *_tex.json texture atlas exists.
(deftest dragonbones-dbproj-library-import-test
  (let [tmp-dir (fs/create-temp-directory! "dbproj-import-test")
        src-dir (doto (io/file tmp-dir "source") .mkdirs)
        lib-dir (doto (io/file src-dir "library") .mkdirs)
        proj-dir (doto (io/file tmp-dir "project") .mkdirs)]
    (try
      (let [img (BufferedImage. 24 16 BufferedImage/TYPE_INT_ARGB)
            g (.createGraphics img)]
        (try
          (.setColor g (Color. 30 120 240 255))
          (.fillRect g 0 0 24 16)
          (finally (.dispose g)))
        (ImageIO/write img "png" (io/file lib-dir "hero_body.png")))
      (let [dbproj-file (io/file src-dir "knight.dbproj")
            dbproj {"name" "KnightProject"
                    "version" "5.5"
                    "frameRate" 24
                    "armature"
                    [{"name" "knight"
                      "frameRate" 24
                      "bone" [{"name" "root"}
                              {"name" "torso" "parent" "root" "transform" {"x" 0 "y" -10}}]
                      "slot" [{"name" "body_slot" "parent" "torso" "displayIndex" 0}]
                      "skin" [{"name" ""
                               "slot" [{"name" "body_slot"
                                        "display" [{"name" "hero_body" "type" "image"}]}]}]
                      "animation" []}]}]
        (spit dbproj-file (json/write-str dbproj))
        (let [{:keys [document files]} (dragonbones/import-file! dbproj-file proj-dir)]
          (is (= "knight" (:name document)))
          (is (= 1 (count files)))
          (let [copied (first files)
                read-img (ImageIO/read ^java.io.File copied)]
            (is (= "hero_body.png" (.getName ^java.io.File copied)))
            (is (= 24 (.getWidth read-img)))
            (is (= 16 (.getHeight read-img)))
            (is (= (unchecked-int 0xFF1E78F0) (.getRGB read-img 4 4))))))
      (finally
        (fs/delete-directory! tmp-dir {:fail :silently})))))
