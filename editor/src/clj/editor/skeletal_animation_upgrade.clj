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

(ns editor.skeletal-animation-upgrade
  "Automatic lossless migration of legacy Spine 3.8 / 4.0 / 4.1 JSON skeletons
  to Spine 4.2 schema (inherit modes, constraint mix fields, color/twoColor
  timelines, deform attachment nesting, skin arrays, and absolute Bezier curves)."
  (:require [clojure.string :as string]
            [util.coll :as coll]))

(set! *warn-on-reflection* true)

(defn parse-spine-version
  "Return [major minor] integer vector for a Spine version string, or nil."
  [version]
  (when (string? version)
    (when-let [[_ maj min] (re-find #"^(\d+)\.(\d+)" (string/trim version))]
      [(Long/parseLong maj) (Long/parseLong min)])))

(defn legacy-spine-json?
  "True when a parsed Spine JSON map is an older version (< 4.2, e.g. 3.8/4.0/4.1)."
  [source]
  (when-let [[maj min] (parse-spine-version (get-in source ["skeleton" "spine"]))]
    (or (< maj 4) (and (= maj 4) (< min 2)))))

(defn spine-43-json?
  "True when a parsed Spine JSON map is Spine 4.3 or newer."
  [source]
  (when-let [[maj min] (parse-spine-version (get-in source ["skeleton" "spine"]))]
    (or (> maj 4) (and (= maj 4) (>= min 3)))))

(defn- legacy-bezier->42-curve
  "Convert Spine 3.8 normalized Bezier (curve=cx1, c2, c3, c4) or 4-element
  normalized vector [cx1 cy1 cx2 cy2] into Spine 4.2 absolute curve coordinates
  across value pairs [[v0 v1] ...]."
  [frame t0 t1 value-pairs]
  (let [c (get frame "curve")]
    (cond
      (= "stepped" c) "stepped"
      (= "linear" c) nil
      (number? c)
      (let [cx1 (double c)
            cy1 (double (get frame "c2" 0.0))
            cx2 (double (get frame "c3" 1.0))
            cy2 (double (get frame "c4" 1.0))
            dt (- (double t1) (double t0))]
        (coll/into-> value-pairs []
          (mapcat (fn [[v0 v1]]
                    (let [v0 (double v0)
                          dv (- (double v1) v0)]
                      [(+ (double t0) (* dt cx1)) (+ v0 (* dv cy1))
                       (+ (double t0) (* dt cx2)) (+ v0 (* dv cy2))])))))
      (and (vector? c) (= 4 (count c)) (< (count c) (* 4 (count value-pairs))))
      (let [[cx1 cy1 cx2 cy2] (mapv double c)
            dt (- (double t1) (double t0))]
        (coll/into-> value-pairs []
          (mapcat (fn [[v0 v1]]
                    (let [v0 (double v0)
                          dv (- (double v1) v0)]
                      [(+ (double t0) (* dt cx1)) (+ v0 (* dv cy1))
                       (+ (double t0) (* dt cx2)) (+ v0 (* dv cy2))])))))
      (vector? c) c
      :else nil)))

(defn- strip-legacy-curve-keys [frame]
  (dissoc frame "c2" "c3" "c4"))

(defn- upgrade-scalar-frames [frames value-key default-val]
  (let [n (count frames)]
    (mapv (fn [idx]
            (let [f (nth frames idx)
                  next-f (when (< (inc idx) n) (nth frames (inc idx)))
                  t0 (double (get f "time" 0.0))
                  v0 (double (or (get f "value") (get f value-key) default-val))
                  t1 (if next-f (double (get next-f "time" t0)) t0)
                  v1 (if next-f (double (or (get next-f "value") (get next-f value-key) default-val)) v0)
                  curve (when next-f (legacy-bezier->42-curve f t0 t1 [[v0 v1]]))
                  cleaned (-> (strip-legacy-curve-keys f)
                              (dissoc value-key "curve")
                              (assoc "time" t0 "value" v0))]
              (cond-> cleaned
                curve (assoc "curve" curve))))
          (range n))))

(defn- upgrade-vec2-frames [frames default-x default-y]
  (let [n (count frames)]
    (mapv (fn [idx]
            (let [f (nth frames idx)
                  next-f (when (< (inc idx) n) (nth frames (inc idx)))
                  t0 (double (get f "time" 0.0))
                  x0 (double (get f "x" default-x))
                  y0 (double (get f "y" default-y))
                  t1 (if next-f (double (get next-f "time" t0)) t0)
                  x1 (if next-f (double (get next-f "x" default-x)) x0)
                  y1 (if next-f (double (get next-f "y" default-y)) y0)
                  curve (when next-f (legacy-bezier->42-curve f t0 t1 [[x0 x1] [y0 y1]]))
                  cleaned (-> (strip-legacy-curve-keys f)
                              (dissoc "curve")
                              (assoc "time" t0 "x" x0 "y" y0))]
              (cond-> cleaned
                curve (assoc "curve" curve))))
          (range n))))

(defn- hex-rgba [hex]
  (let [h (or hex "ffffffff")]
    (mapv (fn [i]
            (let [off (* 2 i)]
              (if (>= (count h) (+ off 2))
                (/ (double (Integer/parseInt (subs h off (+ off 2)) 16)) 255.0)
                1.0)))
          [0 1 2 3])))

(defn- hex-rgb [hex]
  (let [h (or hex "000000")]
    (mapv (fn [i]
            (let [off (* 2 i)]
              (if (>= (count h) (+ off 2))
                (/ (double (Integer/parseInt (subs h off (+ off 2)) 16)) 255.0)
                0.0)))
          [0 1 2])))

(defn- upgrade-rgba-frames [frames]
  (let [n (count frames)]
    (mapv (fn [idx]
            (let [f (nth frames idx)
                  next-f (when (< (inc idx) n) (nth frames (inc idx)))
                  t0 (double (get f "time" 0.0))
                  c0 (hex-rgba (get f "color"))
                  t1 (if next-f (double (get next-f "time" t0)) t0)
                  c1 (if next-f (hex-rgba (get next-f "color")) c0)
                  curve (when next-f (legacy-bezier->42-curve f t0 t1 (mapv vector c0 c1)))
                  cleaned (-> (strip-legacy-curve-keys f)
                              (dissoc "curve")
                              (assoc "time" t0 "color" (get f "color" "ffffffff")))]
              (cond-> cleaned
                curve (assoc "curve" curve))))
          (range n))))

(defn- upgrade-rgba2-frames [frames]
  (let [n (count frames)]
    (mapv (fn [idx]
            (let [f (nth frames idx)
                  next-f (when (< (inc idx) n) (nth frames (inc idx)))
                  t0 (double (get f "time" 0.0))
                  l0 (hex-rgba (get f "light"))
                  d0 (hex-rgb (get f "dark"))
                  t1 (if next-f (double (get next-f "time" t0)) t0)
                  l1 (if next-f (hex-rgba (get next-f "light")) l0)
                  d1 (if next-f (hex-rgb (get next-f "dark")) d0)
                  curve (when next-f (legacy-bezier->42-curve f t0 t1 (mapv vector (into l0 d0) (into l1 d1))))
                  cleaned (-> (strip-legacy-curve-keys f)
                              (dissoc "curve")
                              (assoc "time" t0
                                     "light" (get f "light" "ffffffff")
                                     "dark" (get f "dark" "000000")))]
              (cond-> cleaned
                curve (assoc "curve" curve))))
          (range n))))

(defn- upgrade-bone [bone]
  (if-let [tf (get bone "transform")]
    (-> (dissoc bone "transform")
        (assoc "inherit" tf))
    bone))

(defn- upgrade-transform-constraint [c]
  (let [rot-mix (get c "rotateMix")
        tr-mix (get c "translateMix")
        sc-mix (get c "scaleMix")
        sh-mix (get c "shearMix")]
    (cond-> (dissoc c "rotateMix" "translateMix" "scaleMix" "shearMix")
      (and (some? rot-mix) (not (contains? c "mixRotate"))) (assoc "mixRotate" rot-mix)
      (and (some? tr-mix) (not (contains? c "mixX"))) (assoc "mixX" tr-mix)
      (and (some? tr-mix) (not (contains? c "mixY"))) (assoc "mixY" tr-mix)
      (and (some? sc-mix) (not (contains? c "mixScaleX"))) (assoc "mixScaleX" sc-mix)
      (and (some? sc-mix) (not (contains? c "mixScaleY"))) (assoc "mixScaleY" sc-mix)
      (and (some? sh-mix) (not (contains? c "mixShearY"))) (assoc "mixShearY" sh-mix))))

(defn- upgrade-path-constraint [c]
  (let [rot-mix (get c "rotateMix")
        tr-mix (get c "translateMix")]
    (cond-> (dissoc c "rotateMix" "translateMix")
      (and (some? rot-mix) (not (contains? c "mixRotate"))) (assoc "mixRotate" rot-mix)
      (and (some? tr-mix) (not (contains? c "mixX"))) (assoc "mixX" tr-mix)
      (and (some? tr-mix) (not (contains? c "mixY"))) (assoc "mixY" tr-mix))))

(defn- upgrade-skins [skins]
  (cond
    (vector? skins) skins
    (map? skins)
    (mapv (fn [[skin-name attachments]]
            {"name" (str skin-name)
             "attachments" attachments})
          skins)
    :else []))

(defn- upgrade-bone-timelines [timelines]
  (reduce-kv
    (fn [acc prop frames]
      (case prop
        "rotate" (assoc acc "rotate" (upgrade-scalar-frames frames "angle" 0.0))
        "translate" (assoc acc "translate" (upgrade-vec2-frames frames 0.0 0.0))
        "scale" (assoc acc "scale" (upgrade-vec2-frames frames 1.0 1.0))
        "shear" (assoc acc "shear" (upgrade-vec2-frames frames 0.0 0.0))
        "translatex" (assoc acc "translatex" (upgrade-scalar-frames frames "value" 0.0))
        "translatey" (assoc acc "translatey" (upgrade-scalar-frames frames "value" 0.0))
        "scalex" (assoc acc "scalex" (upgrade-scalar-frames frames "value" 1.0))
        "scaley" (assoc acc "scaley" (upgrade-scalar-frames frames "value" 1.0))
        "shearx" (assoc acc "shearx" (upgrade-scalar-frames frames "value" 0.0))
        "sheary" (assoc acc "sheary" (upgrade-scalar-frames frames "value" 0.0))
        (assoc acc prop frames)))
    {} timelines))

(defn- upgrade-slot-timelines [timelines]
  (reduce-kv
    (fn [acc prop frames]
      (case prop
        "color" (assoc acc "rgba" (upgrade-rgba-frames frames))
        "rgba" (assoc acc "rgba" (upgrade-rgba-frames frames))
        "twoColor" (assoc acc "rgba2" (upgrade-rgba2-frames frames))
        "rgba2" (assoc acc "rgba2" (upgrade-rgba2-frames frames))
        (assoc acc prop frames)))
    {} timelines))

(defn- upgrade-deform-frames [frames]
  (let [n (count frames)]
    (mapv (fn [idx]
            (let [f (nth frames idx)
                  next-f (when (< (inc idx) n) (nth frames (inc idx)))
                  t0 (double (get f "time" 0.0))
                  t1 (if next-f (double (get next-f "time" t0)) t0)
                  curve (when next-f (legacy-bezier->42-curve f t0 t1 [[0.0 1.0]]))
                  cleaned (-> (strip-legacy-curve-keys f)
                              (dissoc "curve")
                              (assoc "time" t0))]
              (cond-> cleaned
                curve (assoc "curve" curve))))
          (range n))))

(defn- upgrade-animation [anim]
  (let [legacy-deform (get anim "deform")
        legacy-draw-order (get anim "draworder")
        base (dissoc anim "deform" "draworder")
        base (cond-> base
               (get base "bones")
               (update "bones" (fn [bm] (into {} (map (fn [[k v]] [k (upgrade-bone-timelines v)])) bm)))
               (get base "slots")
               (update "slots" (fn [sm] (into {} (map (fn [[k v]] [k (upgrade-slot-timelines v)])) sm)))
               (and legacy-draw-order (not (get base "drawOrder")))
               (assoc "drawOrder" legacy-draw-order))]
    (if-not (map? legacy-deform)
      base
      (reduce-kv
        (fn [a skin-name slot-map]
          (reduce-kv
            (fn [a2 slot-name att-map]
              (reduce-kv
                (fn [a3 att-name frames]
                  (assoc-in a3 ["attachments" skin-name slot-name att-name "deform"]
                            (upgrade-deform-frames frames)))
                a2 att-map))
            a slot-map))
        base legacy-deform))))

(defn- downgrade-43-spine-json
  [source orig-ver]
  (let [warnings (atom [(str "Forward-compat: imported Spine " orig-ver " JSON downgraded to 4.2.43.")])
        sliders (get source "sliders")
        _ (when (and (coll? sliders) (pos? (count sliders)))
            (let [names (keep #(get % "name") sliders)]
              (swap! warnings conj (str "Spine 4.3 Sliders (" (count sliders)
                                        (when (seq names) (str ": " (string/join ", " names)))
                                        ") are not supported in 4.2 runtime and were skipped."))))
        cleaned-bones
        (when-let [bones (get source "bones")]
          (mapv (fn [b]
                  (if (or (contains? b "volume") (contains? b "scaleYVolume"))
                    (do (swap! warnings conj (str "Spine 4.3 volume-preserving scale on bone '" (get b "name") "' downgraded to standard 4.2 bone scale."))
                        (dissoc b "volume" "scaleYVolume"))
                    b))
                bones))
        cleaned-transforms
        (when-let [tfs (get source "transform")]
          (mapv (fn [c]
                  (if (or (contains? c "properties") (contains? c "clamp") (contains? c "to") (contains? c "from"))
                    (do (swap! warnings conj (str "Spine 4.3 Transform constraint clamp/cross-property fields on '" (get c "name") "' downgraded to standard 4.2 mix."))
                        (dissoc c "properties" "clamp" "to" "from"))
                    c))
                tfs))
        cleaned-anims
        (when-let [anims (get source "animations")]
          (into {}
                (map (fn [[a-name a-map]]
                       (if (contains? a-map "sliders")
                         (do (swap! warnings conj (str "Spine 4.3 slider timelines in animation '" a-name "' were skipped."))
                             [a-name (dissoc a-map "sliders")])
                         [a-name a-map])))
                anims))
        downgraded (cond-> (-> source
                               (dissoc "sliders")
                               (assoc-in ["skeleton" "spine"] "4.2.43"))
                     cleaned-bones (assoc "bones" cleaned-bones)
                     cleaned-transforms (assoc "transform" cleaned-transforms)
                     cleaned-anims (assoc "animations" cleaned-anims))]
    {:source downgraded
     :upgraded true
     :from-version orig-ver
     :warnings (vec (distinct @warnings))}))

(defn upgrade-spine-json
  "Migrate a parsed Spine JSON map from 3.8 / 4.0 / 4.1 (or forward-compat
  downgrade from 4.3+) to 4.2.43.
  Returns {:source migrated-map :upgraded boolean :from-version string-or-nil :warnings [...]}."
  [source]
  (let [orig-ver (get-in source ["skeleton" "spine"])]
    (cond
      (legacy-spine-json? source)
      (let [upgraded (cond-> (assoc-in source ["skeleton" "spine"] "4.2.43")
                       (get source "bones") (update "bones" #(mapv upgrade-bone %))
                       (get source "transform") (update "transform" #(mapv upgrade-transform-constraint %))
                       (get source "path") (update "path" #(mapv upgrade-path-constraint %))
                       (contains? source "skins") (update "skins" upgrade-skins)
                       (get source "animations")
                       (update "animations" (fn [anims]
                                              (into {} (map (fn [[k v]] [k (upgrade-animation v)])) anims))))]
        {:source upgraded
         :upgraded true
         :from-version orig-ver
         :warnings [(str "Auto-upgraded Spine JSON from " orig-ver " to 4.2.43.")]})

      (spine-43-json? source)
      (downgrade-43-spine-json source orig-ver)

      :else
      {:source source :upgraded false :from-version orig-ver :warnings []})))
