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

(ns editor.skeletal-animation-enhancements-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as string]
            [clojure.test :refer [deftest is]]
            [editor.fs :as fs]
            [editor.skeletal-animation-atlas :as atlas]
            [editor.skeletal-animation-audio :as audio]
            [editor.skeletal-animation-curve-view :as curve-view]
            [editor.skeletal-animation-data :as data]
            [editor.skeletal-animation-dragonbones :as dragonbones]
            [editor.skeletal-animation-io :as animation-io]
            [editor.skeletal-animation-linter :as linter]
            [editor.skeletal-animation-mixing :as mixing]
            [editor.skeletal-animation-playback :as playback]
            [editor.skeletal-animation-preview-export :as preview-export]
            [editor.skeletal-animation-project :as project]
            [editor.skeletal-animation-skel :as skel]
            [editor.skeletal-animation-timeline :as timeline]
            [editor.skeletal-animation-tools-extra :as tools-extra]
            [editor.skeletal-animation-upgrade :as upgrade]
            [editor.skeletal-animation-workspace-view :as workspace-view])
  (:import [java.awt Color]
           [java.awt.image BufferedImage]
           [java.io ByteArrayInputStream ByteArrayOutputStream]
           [java.nio ByteBuffer ByteOrder]
           [java.nio.charset StandardCharsets]
           [javax.imageio ImageIO]
           [javax.sound.sampled AudioFileFormat$Type AudioFormat AudioInputStream AudioSystem]))

(set! *warn-on-reflection* true)

(defn- two-branch-doc []
  (-> (data/new-document "hero")
      (data/add-bone {:id "legs" :parent "root" :x 0.0 :y 0.0 :length 40.0})
      (data/add-bone {:id "foot" :parent "legs" :x 40.0 :y 0.0 :length 20.0})
      (data/add-bone {:id "torso" :parent "root" :x 0.0 :y 30.0 :length 50.0})
      (data/add-bone {:id "arm" :parent "torso" :x 50.0 :y 0.0 :length 30.0})
      (data/add-animation {:id "run" :duration 1.0})
      (data/set-keyframe "run" "legs" "rotation" 0.0 0.0 "linear")
      (data/set-keyframe "run" "legs" "rotation" 1.0 40.0 "linear")
      (data/set-keyframe "run" "torso" "rotation" 0.0 0.0 "linear")
      (data/set-keyframe "run" "torso" "rotation" 1.0 20.0 "linear")
      (data/add-animation {:id "attack" :duration 1.0})
      (data/set-keyframe "attack" "legs" "rotation" 0.0 90.0 "linear")
      (data/set-keyframe "attack" "torso" "rotation" 0.0 60.0 "linear")
      (data/set-keyframe "attack" "arm" "rotation" 0.0 -45.0 "linear")))

;; Verifies bone-mask filtering in multi-track stateful mixing isolates the
;; upper-body track to torso+arm so it never overwrites the lower-body run legs.
(deftest bone-mask-mixing-and-splitting-test
  (let [doc (two-branch-doc)
        initial (mixing/create-state doc {:tracks [{:animation "run" :loop true}
                                                   {:animation "attack" :loop false :bone-mask ["torso"] :include-descendants true}]})
        sample (mixing/advance-state doc initial 0.5)
        bones (into {} (map (juxt :id identity)) (get-in sample [:pose :bones]))]
    ;; legs driven purely by track 0 ("run" at t=0.5 => 20 deg), NOT track 1 ("attack" 90 deg)
    (is (< (Math/abs (- 20.0 (double (get-in bones ["legs" :rotation])))) 0.01))
    ;; torso and its child arm driven by track 1 ("attack")
    (is (< (Math/abs (- 60.0 (double (get-in bones ["torso" :rotation])))) 0.01))
    (is (< (Math/abs (- -45.0 (double (get-in bones ["arm" :rotation])))) 0.01)))
  ;; Also verify splitting into standalone upper/lower body clips for standard runtimes.
  (let [doc (two-branch-doc)
        upper-doc (tools-extra/split-animation-by-bone-mask
                    doc {:source-animation "attack" :target-name "attack_upper"
                         :bone-ids ["torso"] :include-descendants true})
        upper-anim (first (filter #(= "attack_upper" (:id %)) (:animations upper-doc)))
        lower-doc (tools-extra/split-animation-by-bone-mask
                    doc {:source-animation "attack" :target-name "attack_lower"
                         :bone-ids ["torso"] :include-descendants true :invert true})
        lower-anim (first (filter #(= "attack_lower" (:id %)) (:animations lower-doc)))]
    (is (= #{"torso" "arm"} (set (map :bone (:tracks upper-anim)))))
    (is (= #{"legs"} (set (map :bone (:tracks lower-anim)))))))

;; Verifies 2D Surface Lattice deformation smoothly interpolates mesh vertices
;; (identity at rest, non-zero smooth displacement when moving control points)
;; and generates weighted/unweighted Spine FFD offset vectors.
(deftest surface-lattice-deformer-test
  (let [verts [0.0 0.0 50.0 0.0 100.0 0.0 0.0 50.0 50.0 50.0 100.0 50.0 0.0 100.0 50.0 100.0 100.0 100.0]
        lattice (tools-extra/make-lattice verts 2 2)
        rest-eval (tools-extra/evaluate-lattice lattice)]
    (is (every? #(< (Math/abs (double %)) 1.0e-6) (map - verts rest-eval)))
    (let [moved (tools-extra/move-lattice-point lattice 1 1 [60.0 70.0])
          deformed (tools-extra/evaluate-lattice moved)
          offsets (tools-extra/lattice-deform-offsets {:vertices verts} moved)]
      ;; Center vertex (index 4 => coords 8,9) should move toward (60, 70)
      (is (< (Math/abs (- 60.0 (double (nth deformed 8)))) 1.0e-4))
      (is (< (Math/abs (- 70.0 (double (nth deformed 9)))) 1.0e-4))
      (is (= (count verts) (count offsets)))
      (is (< (Math/abs (- 10.0 (double (nth offsets 8)))) 1.0e-4))
      (is (< (Math/abs (- 20.0 (double (nth offsets 9)))) 1.0e-4)))))

;; Verifies batch Find & Replace supports literal and regex renaming with dry-run
;; preview, duplicate rejection, and full referential integrity across hierarchy.
(deftest batch-find-and-replace-test
  (let [doc (-> (two-branch-doc)
                (data/add-slot {:id "arm_slot" :bone "arm"
                                :attachment {:type "region" :path "/images/arm_left.png" :width 16.0 :height 16.0}}))
        preview (tools-extra/find-and-replace doc {:pattern "arm" :replacement "hand" :dry-run true})
        applied (tools-extra/find-and-replace doc {:pattern "arm" :replacement "hand"})]
    (is (= doc (:document preview)))
    (is (>= (count (:changes preview)) 3))
    (let [updated (:document applied)
          bone-ids (set (map :id (:bones updated)))
          slot (first (filter #(= "hand_slot" (:id %)) (:slots updated)))
          attack (first (filter #(= "attack" (:id %)) (:animations updated)))]
      (is (contains? bone-ids "hand"))
      (is (not (contains? bone-ids "arm")))
      (is (= "hand" (:bone slot)))
      (is (= "/images/hand_left.png" (get-in slot [:attachment :path])))
      (is (some #(= "hand" (:bone %)) (:tracks attack)))))
  ;; Duplicate rename must throw cleanly
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"duplicate"
                        (tools-extra/find-and-replace (two-branch-doc) {:pattern "torso" :replacement "legs"}))))

;; Verifies Curve View easing presets, continuous auto-tangent recomputation,
;; unified vs broken tangent handle editing, and slot RGBA/RGBA2 curve extraction.
(deftest curve-view-enhancements-test
  (let [seg {:key {:time 0.0 :value 0.0} :right {:time 1.0 :value 100.0}}
        overshoot (curve-view/apply-easing-preset seg :overshoot)]
    (is (= "bezier" (:interpolation overshoot)))
    (is (> (nth (:curve overshoot) 1) 100.0)))
  (let [keys [{:time 0.0 :value 0.0 :interpolation "bezier" :tangent-mode :auto}
              {:time 0.5 :value 50.0 :interpolation "bezier" :tangent-mode :auto}
              {:time 1.0 :value 0.0 :interpolation "linear"}]
        recomputed (curve-view/recompute-auto-tangents keys false)]
    (is (= 4 (count (:curve (first recomputed)))))
    (is (= 4 (count (:curve (second recomputed))))))
  (let [left-seg {:key {:time 0.0 :value 0.0 :curve [0.2 10.0 0.4 45.0]} :right {:time 0.5 :value 50.0}}
        right-seg {:key {:time 0.5 :value 50.0 :curve [0.6 55.0 0.8 10.0]} :right {:time 1.0 :value 0.0}}
        unified (curve-view/adjust-tangent-handles left-seg right-seg :outgoing [0.7 90.0] :unified)
        broken (curve-view/adjust-tangent-handles left-seg right-seg :outgoing [0.7 90.0] :broken)]
    ;; Unified mirrors slope onto left incoming handle; broken leaves left handle untouched
    (is (not= (nth (:left-curve unified) 3) 45.0))
    (is (= 45.0 (nth (:left-curve broken) 3))))
  (let [doc {:spine-source (json/write-str
                             {"animations" {"flash" {"slots" {"body" {"rgba2" [{"time" 0.0 "light" "ffffffff" "dark" "000000"}
                                                                               {"time" 0.5 "light" "ff000080" "dark" "ff8000"}]}}}}})}
        channels (curve-view/slot-color-channels doc "flash" "body")]
    (is (= 7 (count channels)))
    (is (= "dark-r" (:property-name (nth channels 4))))
    (is (= 1.0 (get-in (nth channels 4) [:keys 1 :value])))))

;; Verifies configurable ghosting view settings and multi-skeleton workspace
;; co-playback sampling peer animations synchronized with the active playhead.
(deftest ghosting-and-co-playback-test
  (let [settings (project/view-settings {:editor-view {:ghosting true :ghost-before 3 :ghost-after 2 :ghost-step 2.0 :ghost-while-playing true}})]
    (is (= 3 (:ghost-before settings)))
    (is (= 2 (:ghost-after settings)))
    (is (= 2.0 (:ghost-step settings)))
    (is (true? (:ghost-while-playing settings))))
  (let [doc-a (data/new-document "hero")
        doc-b (-> (data/new-document "enemy")
                  (data/add-bone {:id "arm" :parent "root" :x 10.0 :y 0.0 :length 30.0})
                  (data/add-animation {:id "swing" :duration 1.0})
                  (data/set-keyframe "swing" "arm" "rotation" 0.0 0.0 "linear")
                  (data/set-keyframe "swing" "arm" "rotation" 1.0 90.0 "linear"))
        workspace-doc (project/assemble [{:name "hero" :document doc-a} {:name "enemy" :document doc-b}] "hero")
        preview-setup (workspace-view/preview workspace-doc "hero"
                                              {:enabled true :zoom 1.0 :pan-x 200.0 :pan-y 200.0 :width 800.0 :height 600.0 :time 0.5 :peer-animations {}}
                                              (fn [_ _ _ _] []))
        preview-coplay (workspace-view/preview workspace-doc "hero"
                                               {:enabled true :zoom 1.0 :pan-x 200.0 :pan-y 200.0 :width 800.0 :height 600.0 :time 0.5 :peer-animations {"enemy" "swing"}}
                                               (fn [_ _ _ _] []))]
    (is (= 2 (count (:bone-lines preview-coplay))))
    ;; Animated peer arm bone endpoint differs from static setup pose at t=0.5
    (is (not= (:bone-lines preview-setup) (:bone-lines preview-coplay)))))

;; Verifies export-project-with-options! emits a companion two-color tint material
;; + shaders (clearing the default-material warning) and Lua runtime helper module.
(deftest export-two-color-material-and-runtime-helper-test
  (let [tmp-dir (fs/create-temp-directory! "spine-export-enhancements")
        img-file (io/file tmp-dir "body.png")
        img (BufferedImage. 16 16 BufferedImage/TYPE_INT_ARGB)]
    (try
      (let [g (.createGraphics img)]
        (try (.setColor g Color/WHITE) (.fillRect g 0 0 16 16) (finally (.dispose g))))
      (ImageIO/write img "png" img-file)
      (let [source {"skeleton" {"spine" "4.2.0" "images" "" "audio" ""}
                    "bones" [{"name" "root"}]
                    "slots" [{"name" "body" "bone" "root" "attachment" "body" "color" "ffffffff" "dark" "204060"}
                             {"name" "pt" "bone" "root" "attachment" "muzzle"}
                             {"name" "box" "bone" "root" "attachment" "hitbox"}]
                    "skins" [{"name" "default"
                              "attachments" {"body" {"body" {"type" "region" "path" "body" "width" 16.0 "height" 16.0}}
                                             "pt" {"muzzle" {"type" "point" "x" 10.0 "y" 5.0 "rotation" 30.0}}
                                             "box" {"hitbox" {"type" "boundingbox" "vertexCount" 4 "vertices" [-5.0 -5.0 5.0 -5.0 5.0 5.0 -5.0 5.0]}}}}]
                    "events" {"fire" {"audio" "bang.wav" "volume" 0.7 "balance" 0.1}}
                    "animations" {}}
            doc (-> (data/import-spine-json (json/write-str source))
                    (assoc :name "hero"))
            result (animation-io/export-project-with-options!
                     doc tmp-dir "out"
                     {:format :json :emit-two-color-material true :emit-runtime-helper true})
            model-text (slurp (io/file tmp-dir "out/hero.spinemodel"))
            fp-text (slurp (io/file tmp-dir "out/hero_tint_black.fp"))
            lua-text (slurp (io/file tmp-dir "out/hero_spine_runtime.lua"))]
        (is (empty? (filter #(string/includes? % "default Defold Spine material") (:warnings result))))
        (is (string/includes? model-text "material: \"/out/hero_tint_black.material\""))
        (is (string/includes? fp-text "var_darkcolor"))
        (is (string/includes? fp-text "tint_offset"))
        (is (string/includes? lua-text "M.get_point_world"))
        (is (string/includes? lua-text "M.hit_test_box"))
        (is (string/includes? lua-text "M.dispatch_event"))
        (is (string/includes? lua-text "bang.wav")))
      (finally
        (fs/delete-directory! tmp-dir {:fail :silently})))))

;; Verifies install-spine-pro-runtime! and :emit-native-extension copy the
;; bundled defold-spine-pro C++ native extension and EmmyLua annotations cleanly.
(deftest export-native-spine-pro-runtime-test
  (let [tmp-dir (fs/create-temp-directory! "spine-pro-native-ext")]
    (try
      (let [files (animation-io/install-spine-pro-runtime! tmp-dir)
            manifest (io/file tmp-dir "defold-spine-pro/ext.manifest")
            core-cpp (io/file tmp-dir "defold-spine-pro/src/spine_pro_core.cpp")
            lua-api (io/file tmp-dir "defold-spine-pro/api/spine_pro.lua")
            gui-mat (io/file tmp-dir "defold-spine-pro/assets/gui_spine_tint_black.material")]
        (is (= 12 (count files)))
        (is (.isFile manifest))
        (is (.isFile core-cpp))
        (is (.isFile lua-api))
        (is (.isFile gui-mat))
        (is (string/includes? (slurp core-cpp) "SpineProCreateMaskedAnimation"))
        (is (string/includes? (slurp lua-api) "function spine.play_masked_anim"))
        (is (string/includes? (slurp lua-api) "function gui.get_spine_point")))
      (finally
        (fs/delete-directory! tmp-dir {:fail :silently})))))

;; Verifies interactive Curve View exposes easing preset application and tangent
;; mode switching (unified / broken / auto) on the multichannel toolbar.
(deftest curve-view-interactive-preset-and-tangent-mode-test
  (let [committed (atom [])
        state (atom {:animation-name "walk"
                     :duration 1.0
                     :fps 30.0
                     :time 0.0
                     :selected-refs #{["bone:rotation" 0.0]}
                     :active-ref ["bone:rotation" 0.0]
                     :labels {"preset" "Preset" "tangent-mode" "Tangents"}
                     :channels [{:owner "bone"
                                 :property "bone:rotation"
                                 :property-name "rotation"
                                 :label "Rotate"
                                 :discrete false
                                 :keys [{:time 0.0 :value 0.0 :interpolation "linear"}
                                        {:time 1.0 :value 90.0 :interpolation "linear"}]}]})
        view (curve-view/make-multichannel-batch-view
               #(deref state)
               (fn [changes] (swap! committed conj changes)))]
    (is (= :unified ((:tangent-mode view))))
    ((:set-tangent-mode! view) :broken)
    (is (= :broken ((:tangent-mode view))))
    ((:apply-preset! view) :overshoot)
    (is (= 1 (count @committed)))
    (let [change (first (first @committed))]
      (is (= 4 (count (:curve change))))
      (is (> (nth (:curve change) 1) 90.0)))))

;; Verifies Spine 3.8 legacy JSON automatically upgrades to Spine 4.2 schema:
;; bone transform->inherit, constraint mix fields, color/twoColor, angle->value,
;; normalized Bezier curves, skin map->array, legacy deform nesting, and drawOrder.
(deftest spine-38-auto-upgrade-test
  (let [legacy {"skeleton" {"spine" "3.8.99" "width" 100 "height" 100}
                "bones" [{"name" "root"}
                         {"name" "arm" "parent" "root" "transform" "noScale"}]
                "slots" [{"name" "body" "bone" "root" "attachment" "torso"}]
                "transform" [{"name" "tf" "bones" ["arm"] "target" "root" "rotateMix" 0.5 "translateMix" 0.25}]
                "skins" {"default" {"body" {"torso" {"type" "region" "width" 32 "height" 32}}}}
                "animations" {"walk" {"bones" {"arm" {"rotate" [{"time" 0.0 "angle" 0.0 "curve" 0.25 "c2" 0.1 "c3" 0.75 "c4" 0.9}
                                                                {"time" 1.0 "angle" 90.0}]}}
                                      "slots" {"body" {"color" [{"time" 0.0 "color" "ffffffff"} {"time" 1.0 "color" "ff0000ff"}]
                                                       "twoColor" [{"time" 0.0 "light" "ffffffff" "dark" "000000"}
                                                                   {"time" 1.0 "light" "ffeeeeff" "dark" "221100"}]}}
                                      "deform" {"default" {"body" {"torso" [{"time" 0.0 "vertices" [1.0 2.0]}]}}}
                                      "draworder" [{"time" 0.5 "offsets" [{"slot" "body" "offset" 0}]}]}}}
        {:keys [source upgraded from-version warnings]} (upgrade/upgrade-spine-json legacy)]
    (is (true? upgraded))
    (is (= "3.8.99" from-version))
    (is (= 1 (count warnings)))
    (is (= "4.2.43" (get-in source ["skeleton" "spine"])))
    (is (= "noScale" (get-in source ["bones" 1 "inherit"])))
    (is (nil? (get-in source ["bones" 1 "transform"])))
    (is (= 0.5 (get-in source ["transform" 0 "mixRotate"])))
    (is (= 0.25 (get-in source ["transform" 0 "mixX"])))
    (is (vector? (get source "skins")))
    (is (= "default" (get-in source ["skins" 0 "name"])))
    (let [rot0 (get-in source ["animations" "walk" "bones" "arm" "rotate" 0])]
      (is (= 0.0 (get rot0 "value")))
      (is (nil? (get rot0 "angle")))
      (is (= [0.25 9.0 0.75 81.0] (get rot0 "curve"))))
    (is (= 2 (count (get-in source ["animations" "walk" "slots" "body" "rgba"]))))
    (is (= 2 (count (get-in source ["animations" "walk" "slots" "body" "rgba2"]))))
    (is (= 1 (count (get-in source ["animations" "walk" "attachments" "default" "body" "torso" "deform"]))))
    (is (= 1 (count (get-in source ["animations" "walk" "drawOrder"]))))))

;; Verifies DragonBones .dbbin binary container parsing ("DBDT" header + JSON
;; metadata + little-endian int16/float32 binary buffers).
(deftest dragonbones-dbbin-parser-test
  (let [int-buf (doto (ByteBuffer/allocate (* 11 2))
                  (.order ByteOrder/LITTLE_ENDIAN)
                  (.putShort (short 4))   ;; v-count
                  (.putShort (short 2))   ;; tri-count
                  (.putShort (short 0))   ;; uv-off
                  (.putShort (short 8))   ;; v-off
                  (.putShort (short -1))  ;; no weight-off
                  (.putShort (short 0)) (.putShort (short 1)) (.putShort (short 2))
                  (.putShort (short 0)) (.putShort (short 2)) (.putShort (short 3)))
        flt-buf (let [b (doto (ByteBuffer/allocate (* 16 4)) (.order ByteOrder/LITTLE_ENDIAN))]
                  (doseq [v [0.0 0.0 1.0 0.0 1.0 1.0 0.0 1.0
                             -10.0 -10.0 10.0 -10.0 10.0 10.0 -10.0 10.0]]
                    (.putFloat b (float v)))
                  b)
        int-bytes (.array int-buf)
        flt-bytes (.array flt-buf)
        meta {"frameRate" 24 "version" "5.5" "name" "bin_hero"
              "offset" [0 (alength int-bytes) (alength int-bytes) (alength flt-bytes)]
              "armature" [{"name" "hero" "bone" [{"name" "root"}] "slot" [{"name" "s" "parent" "root"}]
                           "skin" [{"name" "default"
                                    "slot" [{"name" "s" "display" [{"name" "m" "type" "mesh" "vertices" 0 "width" 20 "height" 20}]}]}]}]}
        json-bytes (.getBytes (json/write-str meta) StandardCharsets/UTF_8)
        pad (mod (- 4 (mod (alength json-bytes) 4)) 4)
        out (ByteArrayOutputStream.)]
    (.write out (.getBytes "DBDT" StandardCharsets/US_ASCII))
    (.write out (byte-array 4))
    (.write out (.array (doto (ByteBuffer/allocate 4) (.order ByteOrder/LITTLE_ENDIAN) (.putInt (alength json-bytes)))))
    (.write out json-bytes)
    (when (pos? pad) (.write out (byte-array pad)))
    (.write out int-bytes)
    (.write out flt-bytes)
    (let [raw (.toByteArray out)
          parsed (dragonbones/parse-dbbin-bytes raw)
          disp (get-in parsed ["armature" 0 "skin" 0 "slot" 0 "display" 0])]
      (is (true? (dragonbones/dragonbones-binary? raw)))
      (is (true? (dragonbones/dragonbones-json? parsed)))
      (is (= 8 (count (get disp "vertices"))))
      (is (= 8 (count (get disp "uvs"))))
      (is (= [0 1 2 0 2 3] (get disp "triangles"))))))

;; Verifies nested armature Collection prefab & bone-parenting binder script export.
(deftest nested-collection-export-test
  (let [tmp-dir (fs/create-temp-directory! "spine-nested-coll")]
    (try
      (let [res (animation-io/export-nested-collection!
                  tmp-dir "out" "rider" "/out/rider.spinemodel"
                  [{:id "weapon_fx" :bone "hand" :spinemodel "/out/flame.spinemodel" :position [4 0 0]}])
            coll-text (slurp (io/file tmp-dir "out/rider_nested.collection"))
            script-text (slurp (io/file tmp-dir "out/rider_nested_binder.script"))]
        (is (= "/out/rider_nested.collection" (:collection res)))
        (is (string/includes? coll-text "root_armature"))
        (is (string/includes? coll-text "weapon_fx"))
        (is (string/includes? coll-text "/out/flame.spinemodel"))
        (is (string/includes? script-text "spine.get_go(\"#spinemodel\", entry.bone)")))
      (finally
        (fs/delete-directory! tmp-dir {:fail :silently})))))

;; Verifies PCM WAV waveform peak extraction and MP4/WebM ffmpeg command generation.
(deftest audio-waveform-and-mp4-webm-command-test
  (let [tmp-dir (fs/create-temp-directory! "spine-waveform")
        wav-file (io/file tmp-dir "beep.wav")]
    (try
      ;; Write a 0.1s 16-bit mono 8000Hz PCM sine wave WAV via javax.sound.sampled.
      (let [sr 8000.0
            samples 800
            pcm (byte-array (* samples 2))]
        (dotimes [i samples]
          (let [v (short (* 28000.0 (Math/sin (* 2.0 Math/PI 440.0 (/ (double i) sr)))))]
            (aset-byte pcm (* 2 i) (unchecked-byte (bit-and v 0xFF)))
            (aset-byte pcm (inc (* 2 i)) (unchecked-byte (bit-and (bit-shift-right v 8) 0xFF)))))
        (let [fmt (AudioFormat. (float sr) 16 1 true false)
              ais (AudioInputStream. (ByteArrayInputStream. pcm) fmt (long samples))]
          (AudioSystem/write ais AudioFileFormat$Type/WAVE wav-file)))
      (let [wf (audio/read-waveform-peaks wav-file 32)]
        (is (some? wf))
        (is (< (abs (- 0.1 (:duration wf))) 0.005))
        (is (= 32 (count (:peaks wf))))
        (is (> (double (reduce max (:peaks wf))) 0.7)))
      (let [mp4-cmd (preview-export/ffmpeg-command "ffmpeg" :mp4 "frame_%05d.png" "out.mp4" 30
                                                   [{:file "step.wav" :time 0.25 :volume 0.8}])
            webm-cmd (preview-export/ffmpeg-command "ffmpeg" :webm "frame_%05d.png" "out.webm" 30 [])]
        (is (some #{"libx264"} mp4-cmd))
        (is (some #{"-filter_complex"} mp4-cmd))
        (is (some #(string/includes? % "adelay=250|250") mp4-cmd))
        (is (some #{"libvpx-vp9"} webm-cmd))
        (is (some #{"yuva420p"} webm-cmd)))
      (finally
        (fs/delete-directory! tmp-dir {:fail :silently})))))

;; Verifies DragonBones .dbbin binary animation timelines (frameIntArray,
;; frameFloatArray, frameArray, timelineArray), path constraint conversion,
;; and nested armature metadata recording.
(deftest dragonbones-dbbin-timelines-and-path-test
  (let [;; frameIntArray: display [0, 1] at index 0..1; color [100 100 100 100 0 0 0 0, 50 100 100 100 0 255 0 0] at 2..17
        fi-buf (let [b (doto (ByteBuffer/allocate (* 18 2)) (.order ByteOrder/LITTLE_ENDIAN))]
                 (doseq [v [0 1, 100 100 100 100 0 0 0 0, 50 100 100 100 0 255 0 0]]
                   (.putShort b (short v)))
                 b)
        ;; frameFloatArray: translate [0 0, 20 -10] at 0..3; rotate [0 0, PI/2 0] at 4..7
        ff-buf (let [b (doto (ByteBuffer/allocate (* 8 4)) (.order ByteOrder/LITTLE_ENDIAN))]
                 (doseq [v [0.0 0.0 20.0 -10.0 0.0 0.0 (/ Math/PI 2.0) 0.0]]
                   (.putFloat b (float v)))
                 b)
        ;; frameArray: f0=(pos=0, linear=1, 0) at 0..2; f1=(pos=12, stepped=0, 0) at 3..5
        fa-buf (let [b (doto (ByteBuffer/allocate (* 6 2)) (.order ByteOrder/LITTLE_ENDIAN))]
                 (doseq [v [0 1 0, 12 0 0]] (.putShort b (short v)))
                 b)
        ;; timelineArray (4 timelines, each 7 u16s: [scale, off, kfCount, valCount, valOff, f0, f1]):
        ;; tl0 (translate) at 0: valOff=0
        ;; tl1 (rotate) at 7: valOff=4
        ;; tl2 (display) at 14: valOff=0
        ;; tl3 (color) at 21: valOff=2
        tl-buf (let [b (doto (ByteBuffer/allocate (* 28 2)) (.order ByteOrder/LITTLE_ENDIAN))]
                 (doseq [v [100 0 2 2 0 0 3
                            100 0 2 2 4 0 3
                            100 0 2 1 0 0 3
                            100 0 2 8 2 0 3]]
                   (.putShort b (short v)))
                 b)
        fi-bytes (.array fi-buf)
        ff-bytes (.array ff-buf)
        fa-bytes (.array fa-buf)
        tl-bytes (.array tl-buf)
        o4 0
        o6 (+ o4 (alength fi-bytes))
        o8 (+ o6 (alength ff-bytes))
        o10 (+ o8 (alength fa-bytes))
        meta {"frameRate" 24 "version" "5.5" "name" "bin_anim"
              "offset" [0 0 0 0 o4 (alength fi-bytes) o6 (alength ff-bytes) o8 (alength fa-bytes) o10 (alength tl-bytes)]
              "armature" [{"name" "hero"
                           "bone" [{"name" "root"} {"name" "arm" "parent" "root"}]
                           "slot" [{"name" "s" "parent" "arm"}
                                   {"name" "rail_slot" "parent" "root"}
                                   {"name" "fx_slot" "parent" "arm"}]
                           "path" [{"name" "arm_path" "bones" ["arm"] "target" "rail_slot" "position" 0.25 "rotateMix" 0.8 "translateMix" 0.6}]
                           "skin" [{"name" "default"
                                    "slot" [{"name" "s" "display" [{"name" "a" "type" "image"} {"name" "b" "type" "image"}]}
                                            {"name" "rail_slot" "display" [{"name" "rail" "type" "path" "vertices" [0 0 10 0 20 0 30 0 40 0 50 0]}]}
                                            {"name" "fx_slot" "display" [{"name" "flame" "type" "armature" "path" "flame_child"}]}]}]
                           "animation" [{"name" "move"
                                         "bone" {"arm" [0 7 -1]}
                                         "slot" {"s" [14 21]}}]}]}
        json-bytes (.getBytes (json/write-str meta) StandardCharsets/UTF_8)
        pad (mod (- 4 (mod (alength json-bytes) 4)) 4)
        out (ByteArrayOutputStream.)]
    (.write out (.getBytes "DBDT" StandardCharsets/US_ASCII))
    (.write out (byte-array 4))
    (.write out (.array (doto (ByteBuffer/allocate 4) (.order ByteOrder/LITTLE_ENDIAN) (.putInt (alength json-bytes)))))
    (.write out json-bytes)
    (when (pos? pad) (.write out (byte-array pad)))
    (.write out fi-bytes)
    (.write out ff-bytes)
    (.write out fa-bytes)
    (.write out tl-bytes)
    (let [parsed (dragonbones/parse-dbbin-bytes (.toByteArray out))
          converted (dragonbones/armature->spine-json (first (get parsed "armature")) 24.0 {} "")
          source (:source converted)
          move (get-in source ["animations" "move"])]
      (is (= 2 (count (get-in move ["bones" "arm" "translate"]))))
      (is (= 10.0 (get-in move ["bones" "arm" "translate" 1 "y"])))
      (is (< (abs (- -90.0 (double (get-in move ["bones" "arm" "rotate" 1 "value"])))) 1e-4))
      (is (= "b" (get-in move ["slots" "s" "attachment" 1 "name"])))
      (is (= 2 (count (get-in move ["slots" "s" "rgba2"]))))
      (is (= 1 (count (get source "path"))))
      (is (= 0.8 (get-in source ["path" 0 "mixRotate"])))
      (is (= "flame_child" (:child-armature (first (:nested-armatures converted))))))))

;; Verifies Spine 4.3 forward-compat downgrade strips 4.3-only sliders,
;; bone volume, and transform clamp/cross-property keys with clear warnings.
(deftest spine-43-forward-compat-downgrade-test
  (let [src43 {"skeleton" {"spine" "4.3.12" "width" 100 "height" 100}
               "bones" [{"name" "root" "volume" 1.0}]
               "slots" [{"name" "s" "bone" "root"}]
               "transform" [{"name" "tf" "bones" ["root"] "target" "root" "clamp" true "properties" [{"from" "x" "to" "rotate"}]}]
               "sliders" [{"name" "mood" "animation" "smile"}]
               "skins" [{"name" "default" "attachments" {}}]
               "animations" {"idle" {"sliders" {"mood" [{"time" 0.0 "value" 0.5}]}
                                     "bones" {"root" {"rotate" [{"time" 0.0 "value" 0.0}]}}}}}
        {:keys [source upgraded from-version warnings]} (upgrade/upgrade-spine-json src43)]
    (is (true? (upgrade/spine-43-json? src43)))
    (is (true? upgraded))
    (is (= "4.3.12" from-version))
    (is (= "4.2.43" (get-in source ["skeleton" "spine"])))
    (is (nil? (get source "sliders")))
    (is (nil? (get-in source ["bones" 0 "volume"])))
    (is (nil? (get-in source ["transform" 0 "clamp"])))
    (is (nil? (get-in source ["animations" "idle" "sliders"])))
    (is (>= (count warnings) 4))))

;; Verifies Rig Health Linter detects GPU weight limits (>4 bones), zero-weight
;; vertices, complex clipping (>8 verts), orphan bones, empty slots, two-color
;; tint advisories, and missing event audio files.
(deftest rig-health-linter-test
  (let [tmp-dir (fs/create-temp-directory! "rig-linter-test")]
    (try
      (let [doc {:name "hero"
                 :bones [{:id "root"}
                         {:id "used" :parent "root"}
                         {:id "orphan" :parent "root"}]
                 :slots [{:id "mesh_slot" :bone "used" :dark "112233"
                          :attachment {:type "mesh"
                                       :vertices [[0 0] [10 0] [10 10]]
                                       :triangles [0 1 2]
                                       :weights [[{:bone "a" :weight 0.2} {:bone "b" :weight 0.2}
                                                  {:bone "c" :weight 0.2} {:bone "d" :weight 0.2}
                                                  {:bone "e" :weight 0.2}]
                                                 []
                                                 [{:bone "used" :weight 1.0}]]}}
                         {:id "clip_slot" :bone "used"
                          :attachment {:type "clipping" :end "nonexistent"
                                       :vertices (vec (repeat 10 [0 0]))}}
                         {:id "empty_slot" :bone "used" :attachment nil}]
                 :skins []
                 :events [{:id "boom" :audio "missing.wav"}]
                 :animations []}
            issues (linter/lint-document doc tmp-dir)
            codes (set (map :code issues))
            summary (linter/summarize issues)]
        (is (contains? codes :excess-bone-weights))
        (is (contains? codes :zero-weight-vertex))
        (is (contains? codes :complex-clipping))
        (is (contains? codes :clipping-missing-end))
        (is (contains? codes :empty-slot))
        (is (contains? codes :orphan-bone))
        (is (contains? codes :two-color-tint-used))
        (is (contains? codes :missing-event-audio))
        (is (= 2 (:errors summary)))
        (is (= 3 (:warnings summary))))
      (finally
        (fs/delete-directory! tmp-dir {:fail :silently})))))

;; Verifies Dopesheet Work Area loop range (In/Out) wraps looping playback
;; strictly inside [loop-start, loop-end) and stops non-looping playback at loop-end.
(deftest work-area-loop-range-playback-test
  (let [doc (-> (data/new-document "hero")
                (data/add-animation {:id "walk" :duration 2.0}))
        s0 {:animation "walk" :playing true :loop true :speed 1.0
            :loop-range-enabled true :loop-start 0.5 :loop-end 1.0
            :time 0.5 :playback-time 0.5 :last-clock 0.0}
        s1 (playback/advance s0 doc 0.3)
        s2 (playback/advance s1 doc 0.7)
        s-once (playback/advance (assoc s0 :loop false) doc 0.8)]
    (is (< (abs (- 0.8 (double (:time s1)))) 1e-6))
    ;; 0.5 + 0.7 = 1.2 wraps into [0.5, 1.0) -> 0.7
    (is (< (abs (- 0.7 (double (:time s2)))) 1e-6))
    (is (true? (:playing s2)))
    ;; Non-looping stops right at loop-end = 1.0
    (is (< (abs (- 1.0 (double (:time s-once)))) 1e-6))
    (is (false? (:playing s-once)))))

;; Verifies compact Spine .atlas packing (trim, 90-deg rotate, PMA, POT),
;; Spine 3.8/4.x .atlas parsing + un-rotation/trim restoration, and automatic
;; .skel + .atlas import when no loose PNGs exist.
(deftest spine-atlas-compact-pack-and-skel-atlas-import-test
  (let [tmp-dir (fs/create-temp-directory! "spine-atlas-compact")
        src-proj (doto (io/file tmp-dir "src_proj") .mkdirs)
        dst-proj (doto (io/file tmp-dir "dst_proj") .mkdirs)]
    (try
      ;; Create a 20x40 image with transparent border around a 8x20 solid block (blue marker at top-left of block)
      (let [img (BufferedImage. 20 40 BufferedImage/TYPE_INT_ARGB)]
        (dotimes [y 20]
          (dotimes [x 8]
            (.setRGB img (+ 4 x) (+ 6 y) (unchecked-int (if (and (zero? x) (zero? y)) 0xFF0000FF 0x80FF0000)))))
        (ImageIO/write img "png" (io/file src-proj "blade.png"))
        (let [doc (-> (data/new-document "hero")
                      (data/add-slot {:id "blade_slot" :bone "root"
                                      :attachment {:type "region" :path "/blade.png" :width 20.0 :height 40.0}}))
              atlas-dir (io/file tmp-dir "packed_atlas")
              packed (atlas/export! doc src-proj atlas-dir {:page-width 128 :page-height 128 :padding 2 :extrude 1
                                                            :trim true :rotate true :pma true :pot true})
              page0 (first (:pages packed))
              reg (get-in packed [:regions "blade"])]
          (is (true? (:pma packed)))
          (is (true? (:rotated reg)))
          (is (= 8 (:width reg)))
          (is (= 20 (:height reg)))
          (is (= 20 (:orig-width reg)))
          (is (= 40 (:orig-height reg)))
          (is (= 4 (:offset-x reg)))
          (is (= 14 (:offset-y reg)))
          (is (contains? #{16 32 64 128} (:width page0)))
          (is (contains? #{16 32 64 128} (:height page0)))
          ;; Slice packed atlas back and verify original dimensions + blue marker at (4, 6)
          (let [slice-dir (doto (io/file tmp-dir "sliced") .mkdirs)
                sliced (atlas/slice-spine-atlas! (io/file (:atlas packed)) slice-dir)
                restored (ImageIO/read ^java.io.File (get-in sliced [:region-files "blade"]))]
            (is (= 20 (.getWidth restored)))
            (is (= 40 (.getHeight restored)))
            (is (= (unchecked-int 0xFF0000FF) (.getRGB restored 4 6))))
          ;; Test .skel + companion .atlas auto-import without any loose PNGs
          (let [skel-file (io/file atlas-dir "textures.skel")
                source {"skeleton" {"spine" "4.2.43" "width" 20 "height" 40}
                        "bones" [{"name" "root"}]
                        "slots" [{"name" "blade_slot" "bone" "root" "attachment" "blade"}]
                        "skins" [{"name" "default" "attachments" {"blade_slot" {"blade" {"type" "region" "path" "blade" "width" 20.0 "height" 40.0}}}}]
                        "animations" {}}
                ^bytes skel-bytes (skel/encode-spine-data source)]
            (java.nio.file.Files/write (.toPath skel-file) skel-bytes ^"[Ljava.nio.file.OpenOption;" (make-array java.nio.file.OpenOption 0))
            (let [{:keys [document files warnings]} (animation-io/read-skel-file! skel-file dst-proj)]
              (is (= "textures" (:name document)))
              (is (= 1 (count files)))
              (is (some #(string/includes? % "Auto-sliced companion Spine atlas") warnings))))))
      (finally
        (fs/delete-directory! tmp-dir {:fail :silently})))))

;; Verifies DragonBones .dbbin binary decoding of weighted meshes, FFD deform
;; timelines, ZOrder timelines, and Action/Event frames.
(deftest dbbin-weighted-mesh-ffd-zorder-events-test
  (let [;; intArray: mesh header at 0..10 (vCount=4, triCount=2, uvOff=0, vOff=8, weightOff=11, tris 0 1 2 0 2 3)
        ;; weight block at 11: [boneCount=1, weightFloatOff=16, boneIdx=0, v0=(1,0), v1=(1,0), v2=(1,0), v3=(1,0)]
        int-buf (let [b (doto (ByteBuffer/allocate (* 22 2)) (.order ByteOrder/LITTLE_ENDIAN))]
                  (doseq [v [4 2 0 8 11, 0 1 2 0 2 3,
                             1 16 0, 1 0, 1 0, 1 0, 1 0]]
                    (.putShort b (short v)))
                  b)
        ;; floatArray: 8 UVs + 8 XY verts + 4 bone weights (1.0 each)
        flt-buf (let [b (doto (ByteBuffer/allocate (* 20 4)) (.order ByteOrder/LITTLE_ENDIAN))]
                  (doseq [v [0.0 0.0 1.0 0.0 1.0 1.0 0.0 1.0,
                             -10.0 -10.0 10.0 -10.0 10.0 10.0 -10.0 10.0,
                             1.0 1.0 1.0 1.0]]
                    (.putFloat b (float v)))
                  b)
        ;; frameIntArray:
        ;; FFD descriptors at 0..5: frame0=(vOff=0, vCnt=2, fOff=0), frame1=(vOff=0, vCnt=2, fOff=2)
        ;; ZOrder at 6..8: [pairCount=1, slotIdx=0, delta=1]
        ;; Action at 9: [actionIdx=0]
        fi-buf (let [b (doto (ByteBuffer/allocate (* 10 2)) (.order ByteOrder/LITTLE_ENDIAN))]
                 (doseq [v [0 2 0, 0 2 2, 1 0 1, 0]] (.putShort b (short v)))
                 b)
        ;; frameFloatArray: FFD deltas [0.0 0.0, 3.0 -4.0]
        ff-buf (let [b (doto (ByteBuffer/allocate (* 4 4)) (.order ByteOrder/LITTLE_ENDIAN))]
                 (doseq [v [0.0 0.0 3.0 -4.0]] (.putFloat b (float v)))
                 b)
        ;; frameArray: f0=(pos=0, linear=1, 0), f1=(pos=12, linear=1, 0)
        fa-buf (let [b (doto (ByteBuffer/allocate (* 6 2)) (.order ByteOrder/LITTLE_ENDIAN))]
                 (doseq [v [0 1 0, 12 1 0]] (.putShort b (short v)))
                 b)
        ;; timelineArray:
        ;; tl0 (FFD) at 0..6: [100 0 2 0 0 0 3]
        ;; tl1 (ZOrder) at 7..12: [100 0 1 0 6 0]
        ;; tl2 (Action) at 13..18: [100 0 1 0 9 3]
        tl-buf (let [b (doto (ByteBuffer/allocate (* 19 2)) (.order ByteOrder/LITTLE_ENDIAN))]
                 (doseq [v [100 0 2 0 0 0 3,
                            100 0 1 0 6 0,
                            100 0 1 0 9 3]]
                   (.putShort b (short v)))
                 b)
        ib (.array int-buf) fb (.array flt-buf) fib (.array fi-buf) ffb (.array ff-buf) fab (.array fa-buf) tlb (.array tl-buf)
        o0 0
        o2 (+ o0 (alength ib))
        o4 (+ o2 (alength fb))
        o6 (+ o4 (alength fib))
        o8 (+ o6 (alength ffb))
        o10 (+ o8 (alength fab))
        meta {"frameRate" 24 "version" "5.5" "name" "full_bin"
              "offset" [o0 (alength ib) o2 (alength fb) o4 (alength fib) o6 (alength ffb) o8 (alength fab) o10 (alength tlb)]
              "armature" [{"name" "hero"
                           "bone" [{"name" "root"}]
                           "slot" [{"name" "s0" "parent" "root"} {"name" "s1" "parent" "root"}]
                           "actions" [{"name" "hit_ev"}]
                           "skin" [{"name" "default"
                                    "slot" [{"name" "s0" "display" [{"name" "m" "type" "mesh" "vertices" 0 "width" 20 "height" 20}]}]}]
                           "animation" [{"name" "act"
                                         "ffd" {"default" {"s0" {"m" 0}}}
                                         "zOrder" 7
                                         "action" 13}]}]}
        json-bytes (.getBytes (json/write-str meta) StandardCharsets/UTF_8)
        pad (mod (- 4 (mod (alength json-bytes) 4)) 4)
        out (ByteArrayOutputStream.)]
    (.write out (.getBytes "DBDT" StandardCharsets/US_ASCII))
    (.write out (byte-array 4))
    (.write out (.array (doto (ByteBuffer/allocate 4) (.order ByteOrder/LITTLE_ENDIAN) (.putInt (alength json-bytes)))))
    (.write out json-bytes)
    (when (pos? pad) (.write out (byte-array pad)))
    (doseq [^bytes arr [ib fb fib ffb fab tlb]] (.write out arr))
    (let [parsed (dragonbones/parse-dbbin-bytes (.toByteArray out))
          {:keys [source]} (dragonbones/armature->spine-json (first (get parsed "armature")) 24.0 {} "")
          mesh-att (get-in source ["skins" 0 "attachments" "s0" "m"])
          act (get-in source ["animations" "act"])]
      ;; Weighted vertices expand 4 vertices to 4 * (1 + 4) = 20 numbers (> 8 UVs)
      (is (= 20 (count (get mesh-att "vertices"))))
      (is (= 2 (count (get-in act ["attachments" "default" "s0" "m" "deform"]))))
      (is (= [3.0 4.0] (get-in act ["attachments" "default" "s0" "m" "deform" 1 "vertices"])))
      (is (= 1 (count (get act "drawOrder"))))
      (is (= "hit_ev" (get-in act ["events" 0 "name"]))))))

;; Verifies :create-go-bones false, export-workspace-batch! multi-skeleton export,
;; and game.project extension-spine 4.10.2+ dependency validation warnings.
(deftest batch-export-create-go-bones-and-game-project-check-test
  (let [tmp-dir (fs/create-temp-directory! "spine-batch-export")
        img (BufferedImage. 16 16 BufferedImage/TYPE_INT_ARGB)]
    (try
      (let [g (.createGraphics img)]
        (try (.setColor g Color/WHITE) (.fillRect g 0 0 16 16) (finally (.dispose g))))
      (ImageIO/write img "png" (io/file tmp-dir "part.png"))
      (spit (io/file tmp-dir "game.project")
            "[project]\ndependencies#0 = https://github.com/defold/extension-spine/archive/refs/tags/4.9.2.zip\n")
      (let [doc-a (-> (data/new-document "hero")
                      (data/add-slot {:id "s" :bone "root" :attachment {:type "region" :path "/part.png" :width 16.0 :height 16.0}}))
            doc-b (-> (data/new-document "weapon")
                      (data/add-slot {:id "w" :bone "root" :attachment {:type "region" :path "/part.png" :width 16.0 :height 16.0}}))
            ws-doc (project/assemble [{:name "hero" :document doc-a} {:name "weapon" :document doc-b}] "hero")
            res (animation-io/export-workspace-batch! ws-doc tmp-dir "out"
                                                      {:format :skel :create-go-bones false :emit-native-extension true})
            hero-model (slurp (io/file tmp-dir "out/hero.spinemodel"))
            weapon-model (slurp (io/file tmp-dir "out/weapon.spinemodel"))]
        (is (= 2 (:count res)))
        (is (string/includes? hero-model "create_go_bones: false"))
        (is (string/includes? weapon-model "create_go_bones: false"))
        (is (some #(string/includes? % "4.9.2") (:warnings res)))
        ;; Upgrade game.project to 4.10.2 and verify warning disappears
        (spit (io/file tmp-dir "game.project")
              "[project]\ndependencies#0 = https://github.com/defold/extension-spine/archive/refs/tags/4.10.2.zip\n")
        (let [res2 (animation-io/export-project-with-options! doc-a tmp-dir "out2"
                                                              {:format :json :create-go-bones false :emit-native-extension true})]
          (is (not (some #(string/includes? % "extension-spine") (:warnings res2))))))
      (finally
        (fs/delete-directory! tmp-dir {:fail :silently})))))

;; Verifies timeline/clean-up-keys removes redundant flat keyframes,
;; timeline/bake-animation-to-keys samples bone poses into keyframes,
;; and linter/quick-fix-document prunes >4 bone weights and removes empty slots/orphan bones.
(deftest clean-up-keys-bake-to-keys-and-linter-quick-fix-test
  (let [doc (-> (data/new-document "hero")
                (data/add-bone {:id "arm" :parent "root" :x 10.0 :y 0.0 :length 30.0})
                (data/add-animation {:id "wave" :duration 0.5})
                (data/set-keyframe "wave" "arm" "rotation" 0.0 10.0 "linear")
                (data/set-keyframe "wave" "arm" "rotation" 0.1 10.0 "linear")
                (data/set-keyframe "wave" "arm" "rotation" 0.2 10.0 "linear")
                (data/set-keyframe "wave" "arm" "rotation" 0.4 45.0 "linear")
                (data/set-keyframe "wave" "arm" "rotation" 0.5 45.0 "linear"))
        {:keys [removed-count] cleaned :document} (timeline/clean-up-keys doc "wave")
        wave-cleaned (first (filter #(= "wave" (:id %)) (:animations cleaned)))
        rot-keys (:keys (first (filter #(and (= "arm" (:bone %)) (= "rotation" (:property %))) (:tracks wave-cleaned))))]
    ;; Interior duplicate at 0.1 and trailing duplicate at 0.5 are removed
    (is (= 2 removed-count))
    (is (= [0.0 0.2 0.4] (mapv :time rot-keys)))
    ;; Bake to keys at 20 FPS samples intermediate frames across [0, 0.5]
    (let [{:keys [frames bones-baked] baked :document} (timeline/bake-animation-to-keys cleaned "wave" 20.0)
          wave-baked (first (filter #(= "wave" (:id %)) (:animations baked)))
          baked-rot (first (filter #(and (= "arm" (:bone %)) (= "rotation" (:property %)))
                                   (:tracks wave-baked)))]
      (is (>= frames 10))
      (is (>= bones-baked 1))
      (is (> (count (:keys baked-rot)) 3))))
  ;; Quick Fix prunes 5-bone weight to 4 normalized weights, removes empty slot & orphan bone
  (let [dirty {:name "hero"
               :bones [{:id "root"} {:id "used" :parent "root"} {:id "orphan" :parent "root"}]
               :slots [{:id "mesh_slot" :bone "used"
                        :attachment {:type "mesh"
                                     :vertices [[0 0] [10 0] [10 10]]
                                     :triangles [0 1 2]
                                     :weights [[{:bone "a" :weight 0.4} {:bone "b" :weight 0.25}
                                                {:bone "c" :weight 0.15} {:bone "d" :weight 0.15}
                                                {:bone "e" :weight 0.05}]
                                               [{:bone "used" :weight 1.0}]
                                               [{:bone "used" :weight 1.0}]]}}
                       {:id "empty_slot" :bone "used" :attachment nil}]
               :skins []
               :events []
               :animations []}
        {:keys [fixes] fixed :document} (linter/quick-fix-document dirty)
        v0-weights (get-in fixed [:slots 0 :attachment :weights 0])
        v0-sum (reduce + (map :weight v0-weights))]
    (is (= 3 (count fixes)))
    (is (= 4 (count v0-weights)))
    (is (< (abs (- 1.0 (double v0-sum))) 1e-6))
    (is (= ["mesh_slot"] (mapv :id (:slots fixed))))
    (is (= ["root" "used"] (mapv :id (:bones fixed))))))

;; Verifies Cross-Skeleton Animation Retargeting (exact match, prefix strip/add,
;; explicit bone-map, skipped bone reporting, curve preservation) and Pose Library
;; (capture, save, 50% shortest-angle blend in Setup & Animate modes, delete).
(deftest animation-retargeting-and-pose-library-test
  (let [src (-> (data/new-document "src_hero")
                (data/add-bone {:id "mixamo_torso" :parent "root" :x 0.0 :y 20.0})
                (data/add-bone {:id "mixamo_arm_l" :parent "mixamo_torso" :x 20.0 :y 0.0})
                (data/add-bone {:id "mixamo_cape" :parent "mixamo_torso" :x -10.0 :y 0.0})
                (data/add-animation {:id "jump" :duration 0.6})
                (data/set-keyframe "jump" "mixamo_torso" "y" 0.0 20.0 {:type "bezier" :curve [0.15 25.0 0.45 55.0]})
                (data/set-keyframe "jump" "mixamo_torso" "y" 0.6 60.0 "linear")
                (data/set-keyframe "jump" "mixamo_arm_l" "rotation" 0.0 10.0 "linear")
                (data/set-keyframe "jump" "mixamo_arm_l" "rotation" 0.6 80.0 "linear")
                (data/set-keyframe "jump" "mixamo_cape" "rotation" 0.0 0.0 "linear"))
        dst (-> (data/new-document "dst_knight")
                (data/add-bone {:id "rig_torso" :parent "root" :x 0.0 :y 15.0})
                (data/add-bone {:id "left_arm" :parent "rig_torso" :x 25.0 :y 0.0})
                (data/add-animation {:id "idle" :duration 1.0}))
        {:keys [mapped-bones skipped-bones tracks-copied] retargeted :document}
        (tools-extra/retarget-animation src "jump" dst "jump_retargeted"
                                        {:strip-prefix "mixamo_"
                                         :add-prefix "rig_"
                                         :bone-map {"mixamo_arm_l" "left_arm"}})
        jump-anim (first (filter #(= "jump_retargeted" (:id %)) (:animations retargeted)))
        torso-y (first (filter #(and (= "rig_torso" (:bone %)) (= "y" (:property %))) (:tracks jump-anim)))]
    (is (= {"mixamo_torso" "rig_torso" "mixamo_arm_l" "left_arm"} mapped-bones))
    (is (= ["mixamo_cape"] skipped-bones))
    (is (= 2 tracks-copied))
    (is (= 0.6 (:duration jump-anim)))
    (is (= "bezier" (:interpolation (first (:keys torso-y)))))
    (is (= [0.15 25.0 0.45 55.0] (:curve (first (:keys torso-y))))))
  ;; Pose Library: capture, save, blend 50% shortest-angle in Setup & Animate, delete
  (let [doc (-> (data/new-document "pose_hero")
                (data/add-bone {:id "arm" :parent "root" :x 10.0 :y 0.0 :rotation 350.0})
                (data/add-animation {:id "idle" :duration 1.0}))
        raised-doc (data/update-bone doc "arm" {:x 30.0 :rotation 30.0})
        snap (tools-extra/capture-pose raised-doc)
        with-pose (tools-extra/save-pose doc "wave_up" snap)
        ;; 50% blend from 350 deg to 30 deg via shortest arc (+40 deg) -> 370 deg (10 deg equivalent), x: 10->30 => 20
        {setup-applied :document n-setup :bones-applied}
        (tools-extra/apply-pose with-pose "wave_up" {:mode "setup" :blend 0.5})
        arm-setup (first (filter #(= "arm" (:id %)) (:bones setup-applied)))
        ;; 100% apply in Animate mode at t=0.5 writes keyframes on idle
        {anim-applied :document n-anim :bones-applied}
        (tools-extra/apply-pose with-pose "wave_up" {:mode "animate" :animation-id "idle" :time 0.5 :blend 1.0})
        eval-anim (data/evaluate-pose anim-applied "idle" 0.5)
        arm-anim (first (filter #(= "arm" (:id %)) (:bones eval-anim)))
        after-del (tools-extra/delete-pose with-pose "wave_up")]
    (is (= 2 n-setup))
    (is (< (abs (- 20.0 (double (:x arm-setup)))) 1e-6))
    ;; shortest-angle-lerp(350, 30, 0.5) = 350 + 20 = 370
    (is (< (abs (- 370.0 (double (:rotation arm-setup)))) 1e-6))
    (is (= 2 n-anim))
    (is (< (abs (- 30.0 (double (:x arm-anim)))) 1e-6))
    ;; shortest-angle-lerp(350, 30, 1.0) = 390 (30 deg mod 360, avoiding a -320 deg flip)
    (is (< (abs (- 390.0 (double (:rotation arm-anim)))) 1e-6))
    (is (nil? (get-in after-del [:pose-library "wave_up"])))))

;; Verifies .skeleton JSON write/read round-trip preserves :pose-library string
;; keys (including slash/space names) and new :editor-view preference flags,
;; plus workspace entry unwrapping for multi-skeleton retargeting.
(deftest pose-library-and-view-settings-json-roundtrip-test
  (let [doc (-> (data/new-document "roundtrip_hero")
                (data/add-bone {:id "arm/left" :parent "root" :x 10.0 :y 5.0 :rotation 0.0})
                (assoc :editor-view {:sync-peer-animations true
                                     :export-create-go-bones false
                                     :atlas-trim true
                                     :atlas-rotate true
                                     :atlas-pma true
                                     :atlas-pot true}))
        posed (data/update-bone doc "arm/left" {:x 42.0 :rotation 60.0})
        saved (tools-extra/save-pose doc "combat/wave up" (tools-extra/capture-pose posed))
        reloaded (data/read-json (data/write-json saved))
        vs (project/view-settings reloaded)
        {applied :document n-applied :bones-applied}
        (tools-extra/apply-pose reloaded "combat/wave up" {:mode "setup" :blend 1.0})
        arm (first (filter #(= "arm/left" (:id %)) (:bones applied)))]
    (is (= #{"combat/wave up"} (set (keys (:pose-library reloaded)))))
    (is (= 2 n-applied))
    (is (< (abs (- 42.0 (double (:x arm)))) 1e-6))
    (is (< (abs (- 60.0 (double (:rotation arm)))) 1e-6))
    (is (true? (:sync-peer-animations vs)))
    (is (false? (:export-create-go-bones vs)))
    (is (true? (:atlas-trim vs)))
    (is (true? (:atlas-rotate vs)))
    (is (true? (:atlas-pma vs)))
    (is (true? (:atlas-pot vs))))
  ;; Multi-skeleton workspace entries unwrap via :document for retargeting
  (let [src (-> (data/new-document "src_a")
                (data/add-bone {:id "torso" :parent "root" :x 0.0 :y 10.0})
                (data/add-animation {:id "run" :duration 0.5})
                (data/set-keyframe "run" "torso" "rotation" 0.0 0.0 "linear")
                (data/set-keyframe "run" "torso" "rotation" 0.5 25.0 "linear"))
        dst (-> (data/new-document "dst_b")
                (data/add-bone {:id "torso" :parent "root" :x 0.0 :y 12.0}))
        ws (project/assemble [{:name "src_a" :document src}
                              {:name "dst_b" :document dst}]
                             "dst_b")
        by-name (into {} (map (juxt :name :document)) (project/documents ws))
        res (tools-extra/retarget-animation (get by-name "src_a") "run" (get by-name "dst_b") "run_copy")]
    (is (= 1 (:tracks-copied res)))
    (is (= {"torso" "torso"} (:mapped-bones res)))))
