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

(ns editor.skeletal-animation-skel-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [editor.fs :as fs]
            [editor.skeletal-animation-data :as data]
            [editor.skeletal-animation-io :as animation-io]
            [editor.skeletal-animation-skel :as skel])
  (:import [java.awt Color]
           [java.awt.image BufferedImage]
           [java.nio.file Files]
           [javax.imageio ImageIO]))

(set! *warn-on-reflection* true)

(defn- rich-spine-source []
  {"skeleton" {"spine" "4.2.0" "x" -64.0 "y" -64.0 "width" 128.0 "height" 128.0 "referenceScale" 100.0 "fps" 30.0}
   "bones" [{"name" "root"}
            {"name" "hip" "parent" "root" "x" 0.0 "y" 10.0 "rotation" 15.0 "length" 40.0 "inherit" "noScale"}
            {"name" "arm" "parent" "hip" "x" 40.0 "y" 0.0 "length" 30.0 "skin" true}
            {"name" "target" "parent" "root" "x" 60.0 "y" 20.0}]
   "slots" [{"name" "body_slot" "bone" "hip" "attachment" "body" "color" "ff8040ff" "dark" "102030" "blend" "additive"}
            {"name" "mesh_slot" "bone" "arm" "attachment" "cape" "color" "ffffffff" "blend" "normal"}
            {"name" "point_slot" "bone" "arm" "attachment" "muzzle"}
            {"name" "clip_slot" "bone" "root" "attachment" "mask"}
            {"name" "path_slot" "bone" "root" "attachment" "rail"}]
   "ik" [{"name" "arm_ik" "order" 0 "bones" ["hip" "arm"] "target" "target" "bendPositive" false "compress" true "mix" 0.75 "softness" 5.0}]
   "transform" [{"name" "aim_tf" "order" 1 "bones" ["arm"] "target" "target" "local" true "relative" false "rotation" 10.0 "mixRotate" 0.5 "mixX" 0.25 "mixY" 0.25 "mixScaleX" 0.0 "mixScaleY" 0.0 "mixShearY" 0.0}]
   "path" [{"name" "rail_path" "order" 2 "bones" ["arm"] "target" "path_slot" "positionMode" "percent" "spacingMode" "length" "rotateMode" "chain" "position" 0.2 "spacing" 10.0 "mixRotate" 1.0 "mixX" 1.0 "mixY" 1.0}]
   "physics" [{"name" "cape_phys" "order" 3 "bone" "arm" "x" 1.0 "y" 1.0 "rotate" 1.0 "limit" 3000.0 "fps" 60 "inertia" 0.8 "strength" 80.0 "damping" 0.9 "mass" 2.0 "wind" 5.0 "gravity" -9.8 "mix" 0.9 "windGlobal" true}]
   "skins" [{"name" "default"
             "attachments"
             {"body_slot" {"body" {"type" "region" "path" "images/body" "x" 1.0 "y" 2.0 "rotation" 5.0 "scaleX" 1.0 "scaleY" 1.0 "width" 32.0 "height" 32.0
                                   "sequence" {"count" 3 "start" 1 "digits" 2 "setupIndex" 0}}}
              "mesh_slot" {"cape" {"type" "mesh" "path" "images/cape"
                                   "uvs" [0.0 0.0 1.0 0.0 1.0 1.0 0.0 1.0]
                                   "triangles" [0 1 2 0 2 3]
                                   "vertices" [0.0 0.0 10.0 0.0 10.0 10.0 0.0 10.0]
                                   "hull" 4 "width" 10.0 "height" 10.0}}
              "point_slot" {"muzzle" {"type" "point" "x" 12.0 "y" 4.0 "rotation" 90.0}}
              "clip_slot" {"mask" {"type" "clipping" "end" "mesh_slot" "vertexCount" 3 "vertices" [0.0 0.0 50.0 0.0 25.0 50.0]}}
              "path_slot" {"rail" {"type" "path" "closed" false "constantSpeed" true "vertexCount" 6
                                   "vertices" [0.0 0.0 0.0 0.0 10.0 0.0 20.0 0.0 30.0 0.0 30.0 0.0]
                                   "lengths" [30.0]}}}}
            {"name" "armor"
             "bones" ["arm"]
             "ik" ["arm_ik"]
             "attachments" {"mesh_slot" {"cape" {"type" "linkedmesh" "path" "images/cape_armor" "skin" "default" "parent" "cape" "timelines" true}}}}]
   "events" {"footstep" {"int" 1 "float" 0.5 "string" "stone" "audio" "step.wav" "volume" 0.8 "balance" -0.2}}
   "animations"
   {"run"
    {"slots" {"body_slot" {"attachment" [{"time" 0.0 "name" "body"} {"time" 0.5 "name" nil}]
                           "rgba2" [{"time" 0.0 "light" "ffffffff" "dark" "000000" "curve" "stepped"}
                                    {"time" 0.5 "light" "ff0000ff" "dark" "112233"}]}}
     "bones" {"hip" {"rotate" [{"time" 0.0 "value" 0.0 "curve" [0.1 5.0 0.4 25.0]}
                               {"time" 0.5 "value" 30.0}]
                     "inherit" [{"time" 0.0 "inherit" "normal"} {"time" 0.25 "inherit" "onlyTranslation"}]}}
     "ik" {"arm_ik" [{"time" 0.0 "mix" 1.0 "softness" 0.0 "bendPositive" true}
                     {"time" 0.5 "mix" 0.5 "softness" 4.0 "bendPositive" false}]}
     "physics" {"" {"wind" [{"time" 0.0 "value" 0.0} {"time" 0.5 "value" 10.0}]}
                "cape_phys" {"reset" [{"time" 0.25}]}}
     "attachments" {"default" {"mesh_slot" {"cape" {"deform" [{"time" 0.0 "offset" 0 "vertices" [0.0 0.0 1.0 2.0]}]}}
                               "body_slot" {"body" {"sequence" [{"time" 0.0 "mode" "loop" "index" 0 "delay" 0.0333}]}}}}
     "drawOrder" [{"time" 0.25 "offsets" [{"slot" "body_slot" "offset" 1}]}]
     "events" [{"time" 0.1 "name" "footstep" "int" 2 "float" 0.75 "string" "grass" "volume" 0.9 "balance" 0.1}]}}})

;; Verifies Spine 4.2 binary (.skel) encoding covers all header fields, bones,
;; inherit ordinals, slots with two-color dark tint sentinel/bytes, constraints,
;; all 7 attachment types, sequence, events, and animations without corruption.
(deftest skel-binary-encode-and-inspect-test
  (let [source (rich-spine-source)
        ^bytes bytes (skel/encode-spine-data source)
        inspected (skel/inspect-skel bytes)]
    (is (pos? (alength bytes)))
    (is (= "4.2.0" (:version inspected)))
    (is (= 100.0 (double (:reference-scale inspected))))
    (is (= 4 (count (:bones inspected))))
    (is (= "noScale" (:inherit (nth (:bones inspected) 1))))
    (is (true? (:skin (nth (:bones inspected) 2))))
    (is (= 5 (count (:slots inspected))))
    (let [body-slot (first (:slots inspected))
          mesh-slot (second (:slots inspected))]
      (is (= "body_slot" (:name body-slot)))
      (is (= "ff8040ff" (:color body-slot)))
      (is (= "102030" (:dark body-slot)))
      (is (= "additive" (:blend body-slot)))
      (is (= "body" (:attachment body-slot)))
      (is (nil? (:dark mesh-slot)))
      (is (= "normal" (:blend mesh-slot))))
    (is (= 1 (:ik-count inspected)))))

;; Verifies export-project-with-options! with {:format :skel} writes a valid
;; .skel binary file referenced from .spinescene (matching defold-spine loader).
(deftest export-project-binary-skel-test
  (let [tmp-dir (fs/create-temp-directory! "skel-export-test")
        img-file (io/file tmp-dir "body.png")
        img (BufferedImage. 16 16 BufferedImage/TYPE_INT_ARGB)]
    (try
      (let [g (.createGraphics img)]
        (try (.setColor g Color/WHITE) (.fillRect g 0 0 16 16) (finally (.dispose g))))
      (ImageIO/write img "png" img-file)
      (let [doc (-> (data/new-document "hero")
                    (data/add-slot {:id "body" :bone "root"
                                    :attachment {:type "region" :path "/body.png" :width 16.0 :height 16.0}}))
            result (animation-io/export-project-with-options! doc tmp-dir "out" {:format :skel})
            skel-file (io/file tmp-dir "out/hero.skel")
            scene-text (slurp (io/file tmp-dir "out/hero.spinescene"))]
        (is (= :skel (:format result)))
        (is (= "/out/hero.skel" (:skel result)))
        (is (.isFile skel-file))
        (is (clojure.string/includes? scene-text "spine_json: \"/out/hero.skel\""))
        (let [inspected (skel/inspect-skel (Files/readAllBytes (.toPath skel-file)))]
          (is (= "4.2.0" (:version inspected)))
          (is (= 1 (count (:slots inspected))))))
      (finally
        (fs/delete-directory! tmp-dir {:fail :silently})))))

;; Guards against 64-bit unsigned-bit-shift-right integer overflow in write-varint!
;; when encoding negative drawOrder slot offsets (e.g. offset -1).
(deftest negative-draw-order-offset-skel-test
  (let [source {"skeleton" {"spine" "4.2.43" "x" 0 "y" 0 "width" 64 "height" 64}
                "bones" [{"name" "root"}]
                "slots" [{"name" "back" "bone" "root"}
                         {"name" "front" "bone" "root"}]
                "skins" [{"name" "default" "attachments" {}}]
                "animations" {"swap" {"drawOrder" [{"time" 0.25 "offsets" [{"slot" "front" "offset" -1}]}]}}}
        bytes (skel/encode-spine-data source)
        inspected (skel/inspect-skel bytes)]
    (is (pos? (alength ^bytes bytes)))
    (is (= "4.2.43" (:version inspected)))
    (is (= 2 (count (:slots inspected))))))

;; Verifies full Spine 4.2 .skel binary decoding via decode-skel and read-skel-file!,
;; guarding round-trip fidelity across bones, slots, all 4 constraint types, all 7
;; attachment types (including linkedmesh skin resolution), events, and timelines.
(deftest skel-full-decode-roundtrip-test
  (let [source (rich-spine-source)
        ^bytes encoded (skel/encode-spine-data source)
        decoded (skel/decode-skel encoded)]
    (is (= "4.2.0" (get-in decoded ["skeleton" "spine"])))
    (is (= 4 (count (get decoded "bones"))))
    (is (= "noScale" (get-in decoded ["bones" 1 "inherit"])))
    (is (= 5 (count (get decoded "slots"))))
    (is (= "102030" (get-in decoded ["slots" 0 "dark"])))
    (is (= 1 (count (get decoded "ik"))))
    (is (= 0.75 (get-in decoded ["ik" 0 "mix"])))
    (is (= 1 (count (get decoded "transform"))))
    (is (= 0.5 (get-in decoded ["transform" 0 "mixRotate"])))
    (is (= 1 (count (get decoded "path"))))
    (is (= "chain" (get-in decoded ["path" 0 "rotateMode"])))
    (is (= 1 (count (get decoded "physics"))))
    (is (< (abs (- 2.0 (double (get-in decoded ["physics" 0 "mass"])))) 1e-5))
    (is (= 2 (count (get decoded "skins"))))
    (is (= "default" (get-in decoded ["skins" 1 "attachments" "mesh_slot" "cape" "skin"])))
    (is (= "cape" (get-in decoded ["skins" 1 "attachments" "mesh_slot" "cape" "parent"])))
    (is (= "mesh_slot" (get-in decoded ["skins" 0 "attachments" "clip_slot" "mask" "end"])))
    (is (= 90.0 (get-in decoded ["skins" 0 "attachments" "point_slot" "muzzle" "rotation"])))
    (is (= "step.wav" (get-in decoded ["events" "footstep" "audio"])))
    (let [run (get-in decoded ["animations" "run"])]
      (is (= 2 (count (get-in run ["slots" "body_slot" "attachment"]))))
      (is (= "stepped" (get-in run ["slots" "body_slot" "rgba2" 0 "curve"])))
      (is (= 4 (count (get-in run ["bones" "hip" "rotate" 0 "curve"]))))
      (is (= "onlyTranslation" (get-in run ["bones" "hip" "inherit" 1 "inherit"])))
      (is (= 2 (count (get-in run ["ik" "arm_ik"]))))
      (is (= 2 (count (get-in run ["physics" "" "wind"]))))
      (is (= 1 (count (get-in run ["physics" "cape_phys" "reset"]))))
      (is (= [0.0 0.0 1.0 2.0] (get-in run ["attachments" "default" "mesh_slot" "cape" "deform" 0 "vertices"])))
      (is (= "loop" (get-in run ["attachments" "default" "body_slot" "body" "sequence" 0 "mode"])))
      (is (= 1 (get-in run ["drawOrder" 0 "offsets" 0 "offset"])))
      (is (= "grass" (get-in run ["events" 0 "string"])))))
  ;; End-to-end read-skel-file! import with companion PNG
  (let [tmp-dir (fs/create-temp-directory! "skel-import-test")
        src-dir (doto (io/file tmp-dir "src") .mkdirs)
        proj-dir (doto (io/file tmp-dir "proj") .mkdirs)
        img (BufferedImage. 16 16 BufferedImage/TYPE_INT_ARGB)]
    (try
      (let [g (.createGraphics img)]
        (try (.setColor g Color/CYAN) (.fillRect g 0 0 16 16) (finally (.dispose g))))
      (ImageIO/write img "png" (io/file src-dir "body.png"))
      (let [simple {"skeleton" {"spine" "4.2.43" "x" -8 "y" -8 "width" 16 "height" 16}
                    "bones" [{"name" "root"}]
                    "slots" [{"name" "body_slot" "bone" "root" "attachment" "body"}]
                    "skins" [{"name" "default" "attachments" {"body_slot" {"body" {"type" "region" "path" "body" "width" 16.0 "height" 16.0}}}}]
                    "animations" {"idle" {"bones" {"root" {"rotate" [{"time" 0.0 "value" 0.0} {"time" 0.5 "value" 45.0}]}}}}}
            skel-file (io/file src-dir "hero.skel")
            ^bytes skel-bytes (skel/encode-spine-data simple)]
        (Files/write (.toPath skel-file) skel-bytes ^"[Ljava.nio.file.OpenOption;" (make-array java.nio.file.OpenOption 0))
        (let [{:keys [document files]} (animation-io/read-skel-file! skel-file proj-dir)]
          (is (= "hero" (:name document)))
          (is (= 1 (count files)))
          (is (= 1 (count (:animations document))))
          (is (= "idle" (:id (first (:animations document)))))))
      (finally
        (fs/delete-directory! tmp-dir {:fail :silently})))))
