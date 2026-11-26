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

(ns editor.skeletal-animation-dragonbones
  "Import DragonBones 4.5/5.0/5.5 JSON skeletons and texture atlases into
  first-party Spine 4.2 authoring documents and sliced project PNGs."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as string]
            [editor.fs :as fs]
            [editor.skeletal-animation-constraints :as constraints]
            [editor.skeletal-animation-data :as data]
            [editor.skeletal-animation-geometry :as geometry]
            [editor.skeletal-animation-project :as project]
            [util.coll :as coll])
  (:import [java.awt.image BufferedImage]
           [java.io File]
           [java.nio ByteBuffer ByteOrder]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files]
           [javax.imageio ImageIO]))

(set! *warn-on-reflection* true)

(defn dragonbones-binary?
  "Return true if bytes start with the DragonBones .dbbin magic header 'DBDT'."
  [^bytes raw]
  (and (bytes? raw)
       (>= (alength raw) 12)
       (= (int \D) (bit-and 0xFF (aget raw 0)))
       (= (int \B) (bit-and 0xFF (aget raw 1)))
       (= (int \D) (bit-and 0xFF (aget raw 2)))
       (= (int \T) (bit-and 0xFF (aget raw 3)))))

(defn- read-le-i16-array [^bytes raw ^long byte-offset ^long byte-len]
  (let [n (quot (max 0 byte-len) 2)
        buf (-> (ByteBuffer/wrap raw (int byte-offset) (int (* 2 n)))
                (.order ByteOrder/LITTLE_ENDIAN))]
    (mapv (fn [_] (int (.getShort buf))) (range n))))

(defn- read-le-u16-array [^bytes raw ^long byte-offset ^long byte-len]
  (let [n (quot (max 0 byte-len) 2)
        buf (-> (ByteBuffer/wrap raw (int byte-offset) (int (* 2 n)))
                (.order ByteOrder/LITTLE_ENDIAN))]
    (mapv (fn [_] (bit-and 0xFFFF (int (.getShort buf)))) (range n))))

(defn- read-le-f32-array [^bytes raw ^long byte-offset ^long byte-len]
  (let [n (quot (max 0 byte-len) 4)
        buf (-> (ByteBuffer/wrap raw (int byte-offset) (int (* 4 n)))
                (.order ByteOrder/LITTLE_ENDIAN))]
    (mapv (fn [_] (double (.getFloat buf))) (range n))))

(defn- decode-dbbin-easing [frame-arr frame-off]
  (let [tween-type (int (get frame-arr (+ frame-off 1) 1))]
    (case tween-type
      0 nil ;; stepped
      (1 3) 0.0 ;; linear
      (2 4) (/ (double (get frame-arr (+ frame-off 2) 0)) 100.0)
      0.0)))

(defn- decode-dbbin-timeline-frames
  "Decode a DragonBones 5.x binary timeline from timelineArray / frameArray /
  frameIntArray / frameFloatArray into standard DragonBones frame maps."
  [tl-offset timeline-arr frame-arr frame-int-arr frame-float-arr kind]
  (when (and (integer? tl-offset)
             (>= (int tl-offset) 0)
             (< (+ (int tl-offset) 5) (count timeline-arr)))
    (let [off (int tl-offset)
          kf-count (int (get timeline-arr (+ off 2) 0))
          val-offset (int (get timeline-arr (+ off 4) 0))
          rad->deg (/ 180.0 Math/PI)]
      (when (pos? kf-count)
        (let [positions (mapv (fn [i]
                                (let [fo (int (get timeline-arr (+ off 5 i) 0))]
                                  {:pos (int (get frame-arr fo 0))
                                   :easing (decode-dbbin-easing frame-arr fo)}))
                              (range kf-count))]
          (mapv (fn [i]
                  (let [{:keys [pos easing]} (nth positions i)
                        next-pos (if (< (inc i) kf-count) (:pos (nth positions (inc i))) pos)
                        dur (max 0 (- next-pos pos))
                        base (cond-> {"duration" dur}
                               (nil? easing) (assoc "tweenEasing" nil)
                               (and (number? easing) (not (zero? (double easing)))) (assoc "tweenEasing" easing))]
                    (case kind
                      :translate
                      (let [vi (+ val-offset (* 2 i))]
                        (assoc base
                          "x" (double (get frame-float-arr vi 0.0))
                          "y" (double (get frame-float-arr (inc vi) 0.0))))

                      :rotate
                      (let [vi (+ val-offset (* 2 i))]
                        (assoc base
                          "rotate" (* rad->deg (double (get frame-float-arr vi 0.0)))
                          "skew" (* rad->deg (double (get frame-float-arr (inc vi) 0.0)))))

                      :scale
                      (let [vi (+ val-offset (* 2 i))]
                        (assoc base
                          "x" (double (get frame-float-arr vi 1.0))
                          "y" (double (get frame-float-arr (inc vi) 1.0))))

                      :display
                      (assoc base "value" (int (get frame-int-arr (+ val-offset i) 0)))

                      :color
                      (let [vi (+ val-offset (* 8 i))]
                        (assoc base "value"
                          {"aM" (int (get frame-int-arr vi 100))
                           "rM" (int (get frame-int-arr (+ vi 1) 100))
                           "gM" (int (get frame-int-arr (+ vi 2) 100))
                           "bM" (int (get frame-int-arr (+ vi 3) 100))
                           "aO" (int (get frame-int-arr (+ vi 4) 0))
                           "rO" (int (get frame-int-arr (+ vi 5) 0))
                           "gO" (int (get frame-int-arr (+ vi 6) 0))
                           "bO" (int (get frame-int-arr (+ vi 7) 0))})))))
                (range kf-count)))))))

(defn- decode-dbbin-ffd-frames
  [tl-offset timeline-arr frame-arr frame-int-arr frame-float-arr]
  (when (and (integer? tl-offset)
             (>= (int tl-offset) 0)
             (< (+ (int tl-offset) 5) (count timeline-arr)))
    (let [off (int tl-offset)
          kf-count (int (get timeline-arr (+ off 2) 0))
          val-offset (int (get timeline-arr (+ off 4) 0))]
      (when (pos? kf-count)
        (let [positions (mapv (fn [i]
                                (let [fo (int (get timeline-arr (+ off 5 i) 0))]
                                  {:pos (int (get frame-arr fo 0))
                                   :easing (decode-dbbin-easing frame-arr fo)}))
                              (range kf-count))]
          ;; Each FFD frame descriptor in frameIntArray at val-offset + 3*i:
          ;; [vertexOffset, vertexCount, floatValueOffset]
          (mapv (fn [i]
                  (let [{:keys [pos easing]} (nth positions i)
                        next-pos (if (< (inc i) kf-count) (:pos (nth positions (inc i))) pos)
                        dur (max 0 (- next-pos pos))
                        di (+ val-offset (* 3 i))
                        v-off (int (get frame-int-arr di 0))
                        v-cnt (int (get frame-int-arr (+ di 1) 0))
                        f-off (int (get frame-int-arr (+ di 2) 0))
                        verts (if (and (pos? v-cnt) (<= (+ f-off v-cnt) (count frame-float-arr)))
                                (subvec frame-float-arr f-off (+ f-off v-cnt))
                                [])]
                    (cond-> {"duration" dur "offset" v-off "vertices" verts}
                      (nil? easing) (assoc "tweenEasing" nil)
                      (and (number? easing) (not (zero? (double easing)))) (assoc "tweenEasing" easing))))
                (range kf-count)))))))

(defn- decode-dbbin-zorder-frames
  [tl-offset timeline-arr frame-arr frame-int-arr]
  (when (and (integer? tl-offset)
             (>= (int tl-offset) 0)
             (< (+ (int tl-offset) 5) (count timeline-arr)))
    (let [off (int tl-offset)
          kf-count (int (get timeline-arr (+ off 2) 0))
          val-offset (int (get timeline-arr (+ off 4) 0))]
      (when (pos? kf-count)
        (let [positions (mapv (fn [i]
                                (let [fo (int (get timeline-arr (+ off 5 i) 0))]
                                  (int (get frame-arr fo 0))))
                              (range kf-count))]
          (loop [i 0 cursor val-offset out []]
            (if (>= i kf-count)
              {"frame" out}
              (let [pos (nth positions i)
                    next-pos (if (< (inc i) kf-count) (nth positions (inc i)) pos)
                    dur (max 0 (- next-pos pos))
                    pair-count (int (get frame-int-arr cursor 0))
                    z-end (min (count frame-int-arr) (+ cursor 1 (* 2 pair-count)))
                    z-vec (if (pos? pair-count) (subvec frame-int-arr (inc cursor) z-end) [])]
                (recur (inc i) z-end (conj out {"duration" dur "zOrder" z-vec}))))))))))

(defn- decode-dbbin-action-frames
  [tl-offset timeline-arr frame-arr frame-int-arr action-defs]
  (when (and (integer? tl-offset)
             (>= (int tl-offset) 0)
             (< (+ (int tl-offset) 5) (count timeline-arr)))
    (let [off (int tl-offset)
          kf-count (int (get timeline-arr (+ off 2) 0))
          val-offset (int (get timeline-arr (+ off 4) 0))]
      (when (pos? kf-count)
        (let [positions (mapv (fn [i]
                                (let [fo (int (get timeline-arr (+ off 5 i) 0))]
                                  (int (get frame-arr fo 0))))
                              (range kf-count))]
          (mapv (fn [i]
                  (let [pos (nth positions i)
                        next-pos (if (< (inc i) kf-count) (nth positions (inc i)) pos)
                        dur (max 0 (- next-pos pos))
                        act-idx (int (get frame-int-arr (+ val-offset i) -1))
                        act-def (when (and (>= act-idx 0) (< act-idx (count action-defs)))
                                  (nth action-defs act-idx))
                        ev-name (or (get act-def "name") (get act-def "event"))
                        sound-name (get act-def "sound")]
                    (cond-> {"duration" dur}
                      ev-name (assoc "event" ev-name)
                      sound-name (assoc "sound" sound-name))))
                (range kf-count)))))))

(defn- hydrate-dbbin-animation
  [anim timeline-arr frame-arr frame-int-arr frame-float-arr action-defs]
  (let [raw-bone (get anim "bone")
        raw-slot (get anim "slot")
        raw-ffd (get anim "ffd")
        raw-zorder (get anim "zOrder")
        raw-action (get anim "action")
        hydrated-bones
        (when (and (map? raw-bone) (pos? (count timeline-arr)))
          (coll/into-> raw-bone []
            (keep (fn [[b-name offs]]
                    (let [[tr-off rot-off sc-off] (cond
                                                    (vector? offs) offs
                                                    (map? offs) [(get offs "translate") (get offs "rotate") (get offs "scale")]
                                                    :else [nil nil nil])
                          tr (decode-dbbin-timeline-frames tr-off timeline-arr frame-arr frame-int-arr frame-float-arr :translate)
                          rot (decode-dbbin-timeline-frames rot-off timeline-arr frame-arr frame-int-arr frame-float-arr :rotate)
                          sc (decode-dbbin-timeline-frames sc-off timeline-arr frame-arr frame-int-arr frame-float-arr :scale)]
                      (when (or tr rot sc)
                        (cond-> {"name" b-name}
                          tr (assoc "translateFrame" tr)
                          rot (assoc "rotateFrame" rot)
                          sc (assoc "scaleFrame" sc))))))))
        hydrated-slots
        (when (and (map? raw-slot) (pos? (count timeline-arr)))
          (coll/into-> raw-slot []
            (keep (fn [[s-name offs]]
                    (let [[disp-off col-off] (cond
                                               (vector? offs) offs
                                               (map? offs) [(get offs "display") (get offs "color")]
                                               :else [nil nil])
                          disp (decode-dbbin-timeline-frames disp-off timeline-arr frame-arr frame-int-arr frame-float-arr :display)
                          col (decode-dbbin-timeline-frames col-off timeline-arr frame-arr frame-int-arr frame-float-arr :color)]
                      (when (or disp col)
                        (cond-> {"name" s-name}
                          disp (assoc "displayFrame" disp)
                          col (assoc "colorFrame" col))))))))
        hydrated-ffd
        (when (and (map? raw-ffd) (pos? (count timeline-arr)))
          (vec
            (for [[skin-name slot-map] raw-ffd
                  :when (map? slot-map)
                  [slot-name mesh-map] slot-map
                  :when (map? mesh-map)
                  [mesh-name tl-off] mesh-map
                  :let [frames (decode-dbbin-ffd-frames tl-off timeline-arr frame-arr frame-int-arr frame-float-arr)]
                  :when (seq frames)]
              {"skin" skin-name "slot" slot-name "name" mesh-name "frame" frames})))
        hydrated-zorder
        (when (and (integer? raw-zorder) (pos? (count timeline-arr)))
          (decode-dbbin-zorder-frames raw-zorder timeline-arr frame-arr frame-int-arr))
        hydrated-events
        (when (and (integer? raw-action) (pos? (count timeline-arr)))
          (decode-dbbin-action-frames raw-action timeline-arr frame-arr frame-int-arr action-defs))]
    (cond-> anim
      hydrated-bones (assoc "bone" hydrated-bones)
      hydrated-slots (assoc "slot" hydrated-slots)
      (seq hydrated-ffd) (assoc "ffd" hydrated-ffd)
      hydrated-zorder (assoc "zOrder" hydrated-zorder)
      (seq hydrated-events) (assoc "frame" hydrated-events))))

(defn- decode-dbbin-mesh-weights [weight-off v-count int-arr float-arr]
  (when (and (>= weight-off 0) (< (+ weight-off 2) (count int-arr)))
    (let [bone-count (int (get int-arr weight-off 0))
          wf-off (int (get int-arr (inc weight-off) 0))
          bone-table-start (+ weight-off 2)
          bone-table (subvec int-arr bone-table-start (min (count int-arr) (+ bone-table-start bone-count)))
          vert-cursor-start (+ bone-table-start bone-count)]
      (loop [v 0 ic vert-cursor-start fc wf-off out (transient [])]
        (if (or (>= v v-count) (>= ic (count int-arr)))
          (persistent! out)
          (let [inf-count (int (get int-arr ic 0))
                _ (conj! out inf-count)]
            (dotimes [j inf-count]
              (let [b-slot (int (get int-arr (+ ic 1 j) 0))
                    b-idx (int (get bone-table b-slot b-slot))
                    w (double (get float-arr (+ fc j) 0.0))]
                (conj! out b-idx)
                (conj! out w)))
            (recur (inc v) (+ ic 1 inf-count) (+ fc inf-count) out)))))))

(defn- hydrate-dbbin-display [display int-arr float-arr]
  (let [dtype (get display "type" "image")]
    (if (and (= "mesh" dtype)
             (integer? (get display "vertices"))
             (pos? (count int-arr))
             (pos? (count float-arr)))
      ;; DragonBones .dbbin mesh vertex descriptor in intArray:
      ;; [vertexCount, triangleCount, uvOffset, vertexOffset, weightOffset, ...]
      (let [off (int (get display "vertices"))
            v-count (int (get int-arr off 0))
            tri-count (int (get int-arr (+ off 1) 0))
            uv-off (int (get int-arr (+ off 2) 0))
            v-off (int (get int-arr (+ off 3) 0))
            weight-off (int (get int-arr (+ off 4) -1))
            tri-base (+ off 5)
            uvs (subvec float-arr uv-off (min (count float-arr) (+ uv-off (* 2 v-count))))
            verts (subvec float-arr v-off (min (count float-arr) (+ v-off (* 2 v-count))))
            tris (subvec int-arr tri-base (min (count int-arr) (+ tri-base (* 3 tri-count))))
            weights (decode-dbbin-mesh-weights weight-off v-count int-arr float-arr)]
        (cond-> (assoc display
                  "vertices" verts
                  "uvs" uvs
                  "triangles" tris)
          (seq weights) (assoc "weights" weights)))
      display)))

(defn parse-dbbin-bytes
  "Parse DragonBones Pro 5.x .dbbin binary skeleton bytes into a standard
  DragonBones JSON map suitable for armature->spine-json."
  [^bytes raw]
  (when-not (dragonbones-binary? raw)
    (throw (ex-info "Invalid DragonBones .dbbin file: missing DBDT header." {})))
  (let [hdr-buf (-> (ByteBuffer/wrap raw 8 4) (.order ByteOrder/LITTLE_ENDIAN))
        json-len (long (bit-and 0xFFFFFFFF (.getInt hdr-buf)))
        _ (when (or (<= json-len 0) (> (+ 12 json-len) (alength raw)))
            (throw (ex-info "Corrupted DragonBones .dbbin header length." {:header-length json-len})))
        json-text (String. raw 12 (int json-len) StandardCharsets/UTF_8)
        meta (json/read-str json-text)
        bin-start (+ 12 json-len (mod (- 4 (mod json-len 4)) 4))
        offsets (get meta "offset")
        slice-arr (fn [idx read-fn]
                    (if (and (vector? offsets) (>= (count offsets) (+ idx 2)) (<= bin-start (alength raw)))
                      (let [off (long (nth offsets idx 0))
                            len (long (nth offsets (inc idx) 0))]
                        (if (and (pos? len) (<= (+ bin-start off len) (alength raw)))
                          (read-fn raw (+ bin-start off) len)
                          []))
                      []))
        int-arr (slice-arr 0 read-le-i16-array)
        float-arr (slice-arr 2 read-le-f32-array)
        frame-int-arr (slice-arr 4 read-le-i16-array)
        frame-float-arr (slice-arr 6 read-le-f32-array)
        frame-arr (slice-arr 8 read-le-i16-array)
        timeline-arr (slice-arr 10 read-le-u16-array)]
    (if (and (vector? (get meta "armature"))
             (or (pos? (count int-arr)) (pos? (count float-arr)) (pos? (count timeline-arr))))
      (update meta "armature"
              (fn [arms]
                (mapv (fn [arm]
                        (cond-> arm
                          (vector? (get arm "skin"))
                          (update "skin"
                                  (fn [skins]
                                    (mapv (fn [sk]
                                            (if-not (vector? (get sk "slot"))
                                              sk
                                              (update sk "slot"
                                                      (fn [slots]
                                                        (mapv (fn [sl]
                                                                (if-not (vector? (get sl "display"))
                                                                  sl
                                                                  (update sl "display"
                                                                          #(mapv (fn [d] (hydrate-dbbin-display d int-arr float-arr)) %))))
                                                              slots)))))
                                          skins)))
                          (and (vector? (get arm "animation")) (pos? (count timeline-arr)))
                          (update "animation"
                                  (fn [anims]
                                    (let [action-defs (vec (or (get arm "defaultActions") (get arm "actions") (get meta "userData") []))]
                                      (mapv #(hydrate-dbbin-animation % timeline-arr frame-arr frame-int-arr frame-float-arr action-defs) anims))))))
                      arms)))
      meta)))

(defn dragonbones-json?
  "Return true if a parsed JSON map represents a DragonBones skeleton file."
  [source]
  (and (map? source)
       (vector? (get source "armature"))
       (pos? (count (get source "armature")))
       (nil? (get source "skeleton"))))

(defn- safe-relative-path [path]
  (let [normalized (string/replace (str path) "\\" "/")]
    (when-not (and (not (string/blank? normalized))
                   (not (string/starts-with? normalized "/"))
                   (not (string/includes? normalized ":"))
                   (coll/not-any? #{"" "." ".."} (string/split normalized #"/" -1)))
      (throw (ex-info "DragonBones asset paths must be relative and safe." {:path path})))
    normalized))

(defn- project-file
  ^File [^File root relative-path]
  (let [file (.getCanonicalFile (io/file root (safe-relative-path relative-path)))]
    (when-not (.startsWith (.toPath file) (.toPath root))
      (throw (ex-info "DragonBones asset path resolves outside the project." {:path relative-path})))
    file))

(defn- available-asset-directory
  ^File [^File root stem kind]
  (loop [index 1]
    (let [directory (project-file root (str stem "_" kind (when (> index 1) (str "_" index))))]
      (if (.exists directory)
        (recur (inc index))
        directory))))

(defn- clamp01 ^double [^double value]
  (max 0.0 (min 1.0 value)))

(defn- channel->hex [^double value]
  (format "%02x" (long (Math/round (* 255.0 (clamp01 value))))))

(defn- db-color->spine
  "Convert DragonBones ColorTransform (aM/rM/gM/bM 0..100, aO/rO/gO/bO -255..255)
  into {:color rgba-hex :dark rgb-hex-or-nil :warnings [...]}"
  [color]
  (let [rm (/ (double (get color "rM" 100.0)) 100.0)
        gm (/ (double (get color "gM" 100.0)) 100.0)
        bm (/ (double (get color "bM" 100.0)) 100.0)
        am (/ (double (get color "aM" 100.0)) 100.0)
        ro (double (get color "rO" 0.0))
        go (double (get color "gO" 0.0))
        bo (double (get color "bO" 0.0))
        ao (double (get color "aO" 0.0))
        has-dark (or (pos? ro) (pos? go) (pos? bo))
        negative-offset (or (neg? ro) (neg? go) (neg? bo) (not (zero? ao)))]
    {:color (str (channel->hex rm) (channel->hex gm) (channel->hex bm) (channel->hex am))
     :dark (when has-dark
             (str (channel->hex (/ ro 255.0))
                  (channel->hex (/ go 255.0))
                  (channel->hex (/ bo 255.0))))
     :warnings (if negative-offset
                 ["DragonBones negative RGB or alpha color offsets were clamped during Spine two-color conversion."]
                 [])}))

(defn- db-blend->spine [blend-mode warnings]
  (let [normalized (some-> blend-mode string/lower-case)]
    (cond
      (or (nil? normalized) (= "" normalized) (= "normal" normalized)) "normal"
      (= "add" normalized) "additive"
      (= "multiply" normalized) "multiply"
      (= "screen" normalized) "screen"
      :else
      (do (swap! warnings conj (str "Unsupported DragonBones blend mode '" blend-mode "' mapped to normal."))
          "normal"))))

(defn- db-inherit->spine [bone]
  (let [inherit-rot (get bone "inheritRotation" true)
        inherit-scale (get bone "inheritScale" true)
        inherit-reflection (get bone "inheritReflection" true)]
    (cond
      (and (not inherit-rot) (not inherit-scale)) "onlyTranslation"
      (not inherit-rot) "noRotationOrReflection"
      (and (not inherit-scale) (not inherit-reflection)) "noScaleOrReflection"
      (not inherit-scale) "noScale"
      :else "normal")))

(defn- db-transform->spine [transform]
  (let [x (double (get transform "x" 0.0))
        y (- (double (get transform "y" 0.0)))
        sk-x (double (get transform "skX" 0.0))
        sk-y (double (get transform "skY" sk-x))
        sc-x (double (get transform "scX" 1.0))
        sc-y (double (get transform "scY" 1.0))
        rotation (- sk-y)
        shear-y (- sk-y sk-x)]
    {:x x :y y :rotation rotation :scaleX sc-x :scaleY sc-y :shearX 0.0 :shearY shear-y}))

(defn- easing->normalized-curve
  "Convert DragonBones tweenEasing or curve array to :linear, :stepped, or
  normalized [cx1 cy1 cx2 cy2]."
  [frame]
  (let [curve (get frame "curve")]
    (cond
      (and (vector? curve) (= 4 (count curve)) (coll/every? number? curve))
      (mapv double curve)

      (contains? frame "tweenEasing")
      (let [easing (get frame "tweenEasing")]
        (cond
          (nil? easing) :stepped
          (not (number? easing)) :linear
          :else
          (let [e (double easing)]
            (cond
              (<= e -1.0) :stepped
              (== e 0.0) :linear
              (neg? e) (let [s (clamp01 (- e))] [(* 0.42 s) 0.0 1.0 1.0])
              (<= e 1.0) [0.0 0.0 (- 1.0 (* 0.42 e)) 1.0]
              :else (let [s (clamp01 (- e 1.0))] [(* 0.42 s) 0.0 (- 1.0 (* 0.42 s)) 1.0])))))

      :else :linear)))

(defn- spine-curve-for-channels
  "Convert normalized [cx1 cy1 cx2 cy2] to Spine 4.2 absolute Bezier curve array
  for one or more value pairs [[v0 v1] ...]."
  [easing t0 t1 value-pairs]
  (cond
    (= :stepped easing) "stepped"
    (= :linear easing) nil
    (<= t1 t0) nil
    :else
    (let [[cx1 cy1 cx2 cy2] easing
          dt (- t1 t0)
          ct1 (+ t0 (* dt cx1))
          ct2 (+ t0 (* dt cx2))]
      (coll/into-> value-pairs []
        (mapcat (fn [[v0 v1]]
                  (let [dv (- (double v1) (double v0))]
                    [ct1 (+ (double v0) (* dv cy1))
                     ct2 (+ (double v0) (* dv cy2))])))))))

(defn- accumulate-frames [frames fps]
  (loop [index 0
         elapsed 0.0
         result []]
    (if (>= index (count frames))
      result
      (let [frame (nth frames index)
            duration (double (get frame "duration" 0.0))
            next-time (+ elapsed (/ duration fps))]
        (recur (inc index)
               next-time
               (conj result (assoc frame ::time elapsed ::next-time next-time)))))))

(defn- convert-scalar-frames [frames fps value-fn]
  (let [timed (accumulate-frames frames fps)
        n (count timed)]
    (mapv (fn [index]
            (let [frame (nth timed index)
                  t0 (::time frame)
                  v0 (double (value-fn frame))
                  next-frame (when (< (inc index) n) (nth timed (inc index)))
                  easing (easing->normalized-curve frame)
                  curve (when next-frame
                          (spine-curve-for-channels easing t0 (::time next-frame) [[v0 (double (value-fn next-frame))]]))]
              (cond-> {"time" t0 "value" v0}
                curve (assoc "curve" curve))))
          (range n))))

(defn- convert-pair-frames [frames fps pair-fn x-key y-key]
  (let [timed (accumulate-frames frames fps)
        n (count timed)]
    (mapv (fn [index]
            (let [frame (nth timed index)
                  t0 (::time frame)
                  [x0 y0] (pair-fn frame)
                  next-frame (when (< (inc index) n) (nth timed (inc index)))
                  [x1 y1] (when next-frame (pair-fn next-frame))
                  easing (easing->normalized-curve frame)
                  curve (when next-frame
                          (spine-curve-for-channels easing t0 (::time next-frame) [[x0 x1] [y0 y1]]))]
              (cond-> {"time" t0 x-key (double x0) y-key (double y0)}
                curve (assoc "curve" curve))))
          (range n))))

(defn- ellipse-vertices [width height segments]
  (let [rx (/ (double width) 2.0)
        ry (/ (double height) 2.0)]
    (coll/into-> (range segments) []
      (mapcat (fn [index]
                (let [angle (* 2.0 Math/PI (/ (double index) segments))]
                  [(* rx (Math/cos angle)) (* ry (Math/sin angle))]))))))

(defn- rect-vertices [width height]
  (let [hx (/ (double width) 2.0)
        hy (/ (double height) 2.0)]
    [(- hx) (- hy) hx (- hy) hx hy (- hx) hy]))

(defn- parse-db-mesh-weights
  "Convert DragonBones flat weights array ([count bIdx w ...]) and Y-up vertices
  into Spine 4.2 weighted vertices array ([count bIdx lx ly w ...])."
  [weights-array vertices-xy slot-world bone-worlds]
  (let [vertex-count (quot (count vertices-xy) 2)]
    (loop [v 0
           cursor 0
           result []]
      (if (>= v vertex-count)
        result
        (let [influence-count (int (nth weights-array cursor))
              vx (double (nth vertices-xy (* 2 v)))
              vy (double (nth vertices-xy (inc (* 2 v))))
              [wx wy] (geometry/transform-point slot-world [vx vy])
              influences (loop [i 0
                                pos (inc cursor)
                                acc []]
                           (if (>= i influence-count)
                             acc
                             (let [bone-index (int (nth weights-array pos))
                                   weight (double (nth weights-array (inc pos)))
                                   bone-world (get bone-worlds bone-index geometry/identity-transform)
                                   [lx ly] (geometry/transform-point (geometry/inverse-transform bone-world) [wx wy])]
                               (recur (inc i) (+ pos 2) (conj acc bone-index lx ly weight)))))]
          (recur (inc v)
                 (+ cursor 1 (* 2 influence-count))
                 (into (conj result influence-count) influences)))))))

(defn- subtexture-dimensions [atlas-map name]
  (when-let [sub (get atlas-map name)]
    [(double (or (get sub "frameWidth") (get sub "width") 64.0))
     (double (or (get sub "frameHeight") (get sub "height") 64.0))]))

(defn- convert-display
  [display slot-bone-index bone-worlds atlas-map path-prefix warnings]
  (let [display-type (get display "type" "image")
        raw-name (get display "name" "attachment")
        raw-path (get display "path" raw-name)
        prefixed-path (if (string/blank? path-prefix) raw-path (str path-prefix "/" raw-path))
        tf (db-transform->spine (get display "transform" {}))
        slot-world (get bone-worlds slot-bone-index geometry/identity-transform)]
    (case display-type
      "image"
      (let [[w h] (or (subtexture-dimensions atlas-map raw-path)
                      (subtexture-dimensions atlas-map raw-name)
                      [(double (get display "width" 64.0)) (double (get display "height" 64.0))])]
        [raw-name {"type" "region"
                   "path" prefixed-path
                   "x" (:x tf) "y" (:y tf)
                   "rotation" (:rotation tf)
                   "scaleX" (:scaleX tf) "scaleY" (:scaleY tf)
                   "width" w "height" h}])

      "mesh"
      (let [raw-verts (mapv double (get display "vertices" []))
            verts-yup (mapv (fn [index]
                              (let [v (nth raw-verts index)]
                                (if (odd? index) (- v) v)))
                            (range (count raw-verts)))
            uvs (mapv double (get display "uvs" []))
            triangles (mapv int (get display "triangles" []))
            edges (when-let [e (get display "edges")] (mapv int e))
            weights (get display "weights")
            spine-verts (if (and (vector? weights) (pos? (count weights)))
                          (parse-db-mesh-weights weights verts-yup slot-world bone-worlds)
                          verts-yup)
            [w h] (or (subtexture-dimensions atlas-map raw-path)
                      (subtexture-dimensions atlas-map raw-name)
                      [(double (get display "width" 64.0)) (double (get display "height" 64.0))])]
        [raw-name (cond-> {"type" "mesh"
                           "path" prefixed-path
                           "uvs" uvs
                           "triangles" triangles
                           "vertices" spine-verts
                           "hull" (quot (count verts-yup) 2)
                           "width" w "height" h}
                    edges (assoc "edges" edges))])

      "boundingBox"
      (let [sub-type (get display "subType" "polygon")
            verts (case sub-type
                    "rectangle" (rect-vertices (get display "width" 64.0) (get display "height" 64.0))
                    "ellipse" (ellipse-vertices (get display "width" 64.0) (get display "height" 64.0) 16)
                    (let [raw (mapv double (get display "vertices" []))]
                      (mapv (fn [index] (if (odd? index) (- (nth raw index)) (nth raw index)))
                            (range (count raw)))))]
        [raw-name {"type" "boundingbox"
                   "vertexCount" (quot (count verts) 2)
                   "vertices" verts}])

      "path"
      (let [raw (mapv double (get display "vertices" []))
            verts-yup (mapv (fn [index] (if (odd? index) (- (nth raw index)) (nth raw index)))
                            (range (count raw)))
            vc (quot (count verts-yup) 2)
            lengths (mapv double (get display "lengths" (repeat (max 0 (quot vc 3)) 100.0)))]
        [raw-name {"type" "path"
                   "closed" (true? (get display "closed"))
                   "constantSpeed" (get display "constantSpeed" true)
                   "vertexCount" vc
                   "vertices" verts-yup
                   "lengths" lengths}])

      "armature"
      (do
        (swap! warnings conj (str "Nested DragonBones child armature '" raw-name "' converted to a point attachment; its child armature is imported into the workspace."))
        [raw-name {"type" "point" "x" (:x tf) "y" (:y tf) "rotation" (:rotation tf)}])

      (do
        (swap! warnings conj (str "Unsupported DragonBones display type '" display-type "' on '" raw-name "' was skipped."))
        nil))))

(defn- convert-bone-animation [bone-anim fps]
  (let [legacy-frames (get bone-anim "frame")
        translate-frames (get bone-anim "translateFrame")
        rotate-frames (get bone-anim "rotateFrame")
        scale-frames (get bone-anim "scaleFrame")]
    (cond-> {}
      (and (vector? translate-frames) (pos? (count translate-frames)))
      (assoc "translate" (convert-pair-frames translate-frames fps
                                              (fn [f] [(double (get f "x" 0.0)) (- (double (get f "y" 0.0)))])
                                              "x" "y"))

      (and (vector? rotate-frames) (pos? (count rotate-frames)))
      (assoc "rotate" (convert-scalar-frames rotate-frames fps
                                             (fn [f] (- (double (get f "rotate" 0.0))))))

      (and (vector? scale-frames) (pos? (count scale-frames)))
      (assoc "scale" (convert-pair-frames scale-frames fps
                                          (fn [f] [(double (get f "x" 1.0)) (double (get f "y" 1.0))])
                                          "x" "y"))

      (and (vector? legacy-frames) (pos? (count legacy-frames))
           (coll/empty? translate-frames) (coll/empty? rotate-frames) (coll/empty? scale-frames))
      (assoc "translate" (convert-pair-frames legacy-frames fps
                                              (fn [f] (let [tf (get f "transform" {})]
                                                        [(double (get tf "x" 0.0)) (- (double (get tf "y" 0.0)))]))
                                              "x" "y")
             "rotate" (convert-scalar-frames legacy-frames fps
                                             (fn [f] (let [tf (get f "transform" {})]
                                                       (- (double (get tf "skY" (get tf "skX" 0.0)))))))
             "scale" (convert-pair-frames legacy-frames fps
                                          (fn [f] (let [tf (get f "transform" {})]
                                                    [(double (get tf "scX" 1.0)) (double (get tf "scY" 1.0))]))
                                          "x" "y")))))

(defn- convert-slot-animation [slot-anim display-names fps warnings]
  (let [display-frames (or (get slot-anim "displayFrame") (get slot-anim "frame"))
        color-frames (get slot-anim "colorFrame")
        has-display (and (vector? display-frames) (coll/any? #(or (contains? % "value") (contains? % "displayIndex")) display-frames))
        has-color (and (vector? color-frames) (pos? (count color-frames)))
        color-entry (when has-color
                      (let [timed (accumulate-frames color-frames fps)
                            converted (mapv (fn [frame]
                                              (let [c (db-color->spine (get frame "value" {}))]
                                                (swap! warnings into (:warnings c))
                                                (assoc c :time (::time frame) :frame frame)))
                                            timed)
                            any-dark (coll/any? :dark converted)]
                        (if any-dark
                          ["rgba2" (mapv (fn [{:keys [time color dark]}]
                                           {"time" time "light" color "dark" (or dark "000000")})
                                         converted)]
                          ["rgba" (mapv (fn [{:keys [time color]}]
                                          {"time" time "color" color})
                                        converted)])))]
    (cond-> {}
      has-display
      (assoc "attachment"
             (mapv (fn [frame]
                     (let [idx (int (get frame "value" (get frame "displayIndex" 0)))
                           att-name (when (and (>= idx 0) (< idx (count display-names)))
                                      (nth display-names idx))]
                       {"time" (::time frame) "name" att-name}))
                   (accumulate-frames display-frames fps)))

      color-entry
      (assoc (first color-entry) (second color-entry)))))

(defn- convert-ffd-animation [ffd fps]
  (let [timed (accumulate-frames (get ffd "frame" []) fps)
        n (count timed)]
    (mapv (fn [index]
            (let [frame (nth timed index)
                  offset (int (get frame "offset" 0))
                  raw-verts (mapv double (get frame "vertices" []))
                  verts-yup (mapv (fn [i]
                                    (let [v (nth raw-verts i)]
                                      (if (odd? (+ offset i)) (- v) v)))
                                  (range (count raw-verts)))
                  easing (easing->normalized-curve frame)
                  entry (cond-> {"time" (::time frame)}
                          (pos? offset) (assoc "offset" offset)
                          (pos? (count verts-yup)) (assoc "vertices" verts-yup))]
              (if (= :stepped easing)
                (assoc entry "curve" "stepped")
                entry)))
          (range n))))

(defn- convert-zorder-animation [z-order slot-names fps]
  (let [frames (get z-order "frame" [])]
    (mapv (fn [frame]
            (let [pairs (partition 2 (get frame "zOrder" []))
                  offsets (coll/into-> pairs []
                            (keep (fn [[slot-idx delta]]
                                    (when (and (integer? slot-idx) (< -1 slot-idx (count slot-names)))
                                      {"slot" (nth slot-names slot-idx) "offset" (int delta)}))))]
              {"time" (::time frame) "offsets" offsets}))
          (accumulate-frames frames fps))))

(defn armature->spine-json
  "Convert a single DragonBones armature map into {:name string :source Spine-JSON-map :warnings [...]}.
  atlas-map is an optional {subtexture-name -> SubTexture-map}. path-prefix is prepended to image paths."
  [armature default-fps atlas-map path-prefix]
  (let [warnings (atom [])
         fps (double (get armature "frameRate" (or default-fps 24.0)))
         name (get armature "name" "Armature")
         raw-bones (get armature "bone" [])
         bone-index-by-name (into {} (map-indexed (fn [i b] [(get b "name") i])) raw-bones)
         bone-parent-by-name (into {} (map (fn [b] [(get b "name") (get b "parent")])) raw-bones)
         spine-bones (mapv (fn [bone]
                             (let [tf (db-transform->spine (get bone "transform" {}))
                                   parent (get bone "parent")
                                   inherit (db-inherit->spine bone)]
                               (cond-> {"name" (get bone "name")
                                        "length" (double (get bone "length" 0.0))
                                        "x" (:x tf) "y" (:y tf)
                                        "rotation" (:rotation tf)
                                        "scaleX" (:scaleX tf) "scaleY" (:scaleY tf)
                                        "shearX" (:shearX tf) "shearY" (:shearY tf)}
                                 parent (assoc "parent" parent)
                                 (not= "normal" inherit) (assoc "inherit" inherit))))
                           raw-bones)
         ;; Compute setup-pose world transforms for weighted mesh binding conversion.
         pose-bones (mapv (fn [b]
                            {:id (get b "name") :parent (get b "parent")
                             :x (get b "x") :y (get b "y") :rotation (get b "rotation")
                             :scale-x (get b "scaleX") :scale-y (get b "scaleY")
                             :shear-x (get b "shearX") :shear-y (get b "shearY")
                             :inherit (get b "inherit" "normal")})
                          spine-bones)
         world-by-name (if (pos? (count pose-bones)) (constraints/world-transforms pose-bones) {})
         bone-worlds (into {} (map-indexed (fn [i b] [i (get world-by-name (get b "name") geometry/identity-transform)])) raw-bones)
         raw-slots (get armature "slot" [])
         slot-names (mapv #(get % "name") raw-slots)
         slot-bone-index-map (into {} (map (fn [s] [(get s "name") (get bone-index-by-name (get s "parent") 0)])) raw-slots)
         raw-skins (get armature "skin" [])
         ;; Collect display list per slot from the first skin for displayIndex lookup.
         first-skin-slots (into {} (map (fn [s] [(get s "name") (get s "display" [])]))
                                (get (first raw-skins) "slot" []))
         display-names-by-slot (into {} (map (fn [[s-name displays]]
                                               [s-name (mapv #(get % "name") displays)]))
                                     first-skin-slots)
         spine-slots (mapv (fn [slot]
                             (let [s-name (get slot "name")
                                   display-idx (int (get slot "displayIndex" 0))
                                   displays (get display-names-by-slot s-name [])
                                   attachment (when (and (>= display-idx 0) (< display-idx (count displays)))
                                                (nth displays display-idx))
                                   color-info (when-let [c (get slot "color")] (db-color->spine c))
                                   _ (when color-info (swap! warnings into (:warnings color-info)))
                                   blend (db-blend->spine (get slot "blendMode") warnings)]
                               (cond-> {"name" s-name
                                        "bone" (get slot "parent" (get (first raw-bones) "name" "root"))
                                        "color" (or (:color color-info) "ffffffff")
                                        "blend" blend}
                                 attachment (assoc "attachment" attachment)
                                 (:dark color-info) (assoc "dark" (:dark color-info)))))
                           raw-slots)
         spine-skins (if (coll/empty? raw-skins)
                       [{"name" "default" "attachments" {}}]
                       (mapv (fn [index skin]
                               (let [skin-name (let [n (get skin "name" "")]
                                                 (if (and (zero? index) (string/blank? n)) "default" (if (string/blank? n) (str "skin_" index) n)))
                                     attachments (reduce (fn [acc slot-entry]
                                                           (let [s-name (get slot-entry "name")
                                                                 bone-idx (get slot-bone-index-map s-name 0)
                                                                 converted (coll/into-> (get slot-entry "display" []) {}
                                                                             (keep #(convert-display % bone-idx bone-worlds atlas-map path-prefix warnings)))]
                                                             (if (pos? (count converted))
                                                               (assoc acc s-name converted)
                                                               acc)))
                                                         {} (get skin "slot" []))]
                                 {"name" skin-name "attachments" attachments}))
                             (range (count raw-skins)) raw-skins))
         spine-ik (coll/into-> (get armature "ik" []) []
                    (keep-indexed
                      (fn [index ik]
                        (let [end-bone (get ik "bone")
                              target (get ik "target")
                              chain (int (get ik "chain" 0))
                              parent-bone (when (pos? chain) (get bone-parent-by-name end-bone))
                              bones (if parent-bone [parent-bone end-bone] [end-bone])
                              bend-positive (not (boolean (get ik "bendPositive" true)))
                              mix (double (get ik "weight" 1.0))]
                          (when (and end-bone target)
                            {"name" (get ik "name" (str "ik_" index))
                             "order" index
                             "bones" bones
                             "target" target
                             "bendPositive" bend-positive
                             "mix" mix})))))
         spine-path (coll/into-> (get armature "path" []) []
                      (keep-indexed
                        (fn [index p]
                          (let [target (get p "target")
                                bones (vec (or (get p "bones")
                                               (when-let [b (get p "bone")] [b])
                                               []))]
                            (when (and target (pos? (count bones)))
                              {"name" (get p "name" (str "path_" index))
                               "order" (+ (count spine-ik) index)
                               "bones" bones
                               "target" target
                               "positionMode" (get p "positionMode" "percent")
                               "spacingMode" (get p "spacingMode" "length")
                               "rotateMode" (get p "rotateMode" "tangent")
                               "rotation" (- (double (get p "rotateOffset" (get p "rotation" 0.0))))
                               "position" (double (get p "position" 0.0))
                               "spacing" (double (get p "spacing" 0.0))
                               "mixRotate" (double (get p "rotateMix" (get p "mixRotate" 1.0)))
                               "mixX" (double (get p "translateMix" (get p "mixX" 1.0)))
                               "mixY" (double (get p "translateMix" (get p "mixY" 1.0)))})))))
         nested-armatures (coll/into-> (get (first raw-skins) "slot" []) []
                            (mapcat (fn [slot-entry]
                                      (let [s-name (get slot-entry "name")
                                            bone-name (some #(when (= s-name (get % "name")) (get % "parent")) raw-slots)]
                                        (coll/into-> (get slot-entry "display" []) []
                                          (keep (fn [d]
                                                  (when (= "armature" (get d "type"))
                                                    {:bone (or bone-name "root")
                                                     :slot s-name
                                                     :child-armature (get d "path" (get d "name"))}))))))))
         events-defs (atom {})
         spine-animations
         (coll/into-> (get armature "animation" []) {}
           (map (fn [anim]
                  (let [anim-name (get anim "name" "anim")
                        bones-map (coll/into-> (get anim "bone" []) {}
                                    (keep (fn [b]
                                            (let [tl (convert-bone-animation b fps)]
                                              (when (pos? (count tl)) [(get b "name") tl])))))
                        slots-map (coll/into-> (get anim "slot" []) {}
                                    (keep (fn [s]
                                            (let [s-name (get s "name")
                                                  tl (convert-slot-animation s (get display-names-by-slot s-name []) fps warnings)]
                                              (when (pos? (count tl)) [s-name tl])))))
                        attachments-map (reduce (fn [acc ffd]
                                                  (let [skin-name (let [s (get ffd "skin" "")] (if (string/blank? s) "default" s))
                                                        slot-name (get ffd "slot")
                                                        att-name (get ffd "name")
                                                        frames (convert-ffd-animation ffd fps)]
                                                    (if (and slot-name att-name (pos? (count frames)))
                                                      (assoc-in acc [skin-name slot-name att-name "deform"] frames)
                                                      acc)))
                                                {} (get anim "ffd" []))
                        draw-order (when-let [z (get anim "zOrder")]
                                     (let [converted (convert-zorder-animation z slot-names fps)]
                                       (when (pos? (count converted)) converted)))
                        event-frames (coll/into-> (accumulate-frames (get anim "frame" []) fps) []
                                       (keep (fn [frame]
                                               (let [ev-name (get frame "event")
                                                     sound-name (get frame "sound")]
                                                 (cond
                                                   (not (string/blank? ev-name))
                                                   (do (swap! events-defs assoc ev-name {"int" 0 "float" 0.0 "string" ""})
                                                       {"time" (::time frame) "name" ev-name})

                                                   (not (string/blank? sound-name))
                                                   (let [ev-id (str "sound_" sound-name)]
                                                     (swap! events-defs assoc ev-id {"audio" sound-name})
                                                     {"time" (::time frame) "name" ev-id})

                                                   :else nil)))))]
                    [anim-name (cond-> {}
                                 (pos? (count bones-map)) (assoc "bones" bones-map)
                                 (pos? (count slots-map)) (assoc "slots" slots-map)
                                 (pos? (count attachments-map)) (assoc "attachments" attachments-map)
                                 draw-order (assoc "drawOrder" draw-order)
                                 (pos? (count event-frames)) (assoc "events" event-frames))]))))
         aabb (get armature "aabb" {})
         source (cond-> {"skeleton" {"spine" "4.2.0"
                                     "x" (double (get aabb "x" 0.0))
                                     "y" (- (+ (double (get aabb "y" 0.0)) (double (get aabb "height" 0.0))))
                                     "width" (double (get aabb "width" 0.0))
                                     "height" (double (get aabb "height" 0.0))
                                     "fps" fps
                                     "images" ""
                                     "audio" ""}
                         "bones" spine-bones
                         "slots" spine-slots
                         "skins" spine-skins
                         "animations" spine-animations}
                  (pos? (count spine-ik)) (assoc "ik" spine-ik)
                  (pos? (count spine-path)) (assoc "path" spine-path)
                  (pos? (count @events-defs)) (assoc "events" @events-defs))]
     {:name name :source source :nested-armatures nested-armatures :warnings (vec (distinct @warnings))}))

(defn- slice-subtexture
  ^BufferedImage [^BufferedImage sheet sub]
  (let [sx (int (get sub "x" 0))
        sy (int (get sub "y" 0))
        w (int (get sub "width" 1))
        h (int (get sub "height" 1))
        rotated (true? (get sub "rotated"))
        src-w (if rotated h w)
        src-h (if rotated w h)
        cropped (.getSubimage sheet sx sy src-w src-h)
        unrotated (if-not rotated
                    cropped
                    ;; DragonBones rotated subtextures are stored 90 deg CW; rotate 90 deg CCW.
                    (let [dst (BufferedImage. w h BufferedImage/TYPE_INT_ARGB)]
                      (dotimes [y src-h]
                        (dotimes [x src-w]
                          (.setRGB dst y (- (dec src-w) x) (.getRGB cropped x y))))
                      dst))
        frame-w (int (get sub "frameWidth" w))
        frame-h (int (get sub "frameHeight" h))
        frame-x (int (get sub "frameX" 0))
        frame-y (int (get sub "frameY" 0))]
    (if (and (= frame-w w) (= frame-h h) (zero? frame-x) (zero? frame-y))
      unrotated
      (let [canvas (BufferedImage. frame-w frame-h BufferedImage/TYPE_INT_ARGB)
            g (.createGraphics canvas)]
        (try
          (.drawImage g unrotated (- frame-x) (- frame-y) nil)
          (finally (.dispose g)))
        canvas))))

(defn- discover-atlas-file
  ^File [^File ske-file]
  (let [parent (.getParentFile ske-file)
        name (.getName ske-file)
        stem (string/replace name #"(?:_ske)?\.(?:json|dbbin|dbproj)$" "")
        candidates [(io/file parent (str stem "_tex.json"))
                    (io/file parent "texture.json")]]
    (coll/first-where #(.isFile ^File %) candidates)))

(defn- collect-dbproj-loose-images!
  "Copy loose PNG assets referenced by a DragonBones .dbproj (from ./library/ or
  same folder) into target-dir and synthesize an atlas-map with real dimensions."
  [^File ske-file source ^File target-dir]
  (let [parent (.getParentFile ske-file)
        lib-dir (io/file parent "library")
        roots (cond-> []
                (.isDirectory lib-dir) (conj lib-dir)
                true (conj parent))
        names (into (sorted-set)
                    (for [arm (get source "armature" [])
                          skin (get arm "skin" [])
                          slot (get skin "slot" [])
                          disp (get slot "display" [])
                          :when (contains? #{"image" "mesh"} (get disp "type" "image"))
                          :let [raw-path (get disp "path" (get disp "name"))]
                          :when (and (string? raw-path) (not (string/blank? raw-path)))]
                      raw-path))
        atlas-map (atom {})
        files (atom [])]
    (doseq [raw-name names]
      (let [safe (safe-relative-path raw-name)
            rel-png (if (string/ends-with? (string/lower-case safe) ".png") safe (str safe ".png"))
            src-file (some (fn [^File r]
                             (let [f (.getCanonicalFile (io/file r rel-png))]
                               (when (and (.startsWith (.toPath f) (.toPath (.getCanonicalFile r)))
                                          (.isFile f))
                                 f)))
                           roots)]
        (when src-file
          (let [^BufferedImage img (ImageIO/read ^File src-file)
                out-file (project-file target-dir rel-png)]
            (when img
              (fs/create-parent-directories! out-file)
              (ImageIO/write img "png" out-file)
              (swap! files conj out-file)
              (swap! atlas-map assoc raw-name {"name" raw-name "width" (.getWidth img) "height" (.getHeight img)}))))))
    {:atlas-map @atlas-map :files @files}))

(defn- slice-atlas!
  "Slice a DragonBones *_tex.json + *_tex.png atlas into target-dir.
  Returns {:atlas-map {name -> SubTexture} :files [File ...]}."
  [^File atlas-file ^File target-dir]
  (let [atlas-data (json/read-str (slurp atlas-file))
        image-name (get atlas-data "imagePath")
        sheet-file (when (string? image-name)
                     (project-file (.getParentFile atlas-file) image-name))
        _ (when-not (and sheet-file (.isFile sheet-file))
            (throw (ex-info "DragonBones texture atlas PNG is missing." {:atlas (str atlas-file) :image image-name})))
        sheet (ImageIO/read sheet-file)
        _ (when-not sheet
            (throw (ex-info "Unable to decode DragonBones texture atlas PNG." {:image (str sheet-file)})))
        subs (get atlas-data "SubTexture" [])
        atlas-map (into {} (map (juxt #(get % "name") identity)) subs)
        files (mapv (fn [sub]
                      (let [sub-name (safe-relative-path (get sub "name"))
                            rel-png (if (string/ends-with? (string/lower-case sub-name) ".png")
                                      sub-name (str sub-name ".png"))
                            out-file (project-file target-dir rel-png)
                            image (slice-subtexture sheet sub)]
                        (fs/create-parent-directories! out-file)
                        (ImageIO/write image "png" out-file)
                        out-file))
                    subs)]
    {:atlas-map atlas-map :files files}))

(defn- project-relative-dir [^File root ^File dir]
  (string/replace (str (.relativize (.toPath root) (.toPath dir))) "\\" "/"))

(defn import-file!
  "Import a DragonBones JSON or .dbbin binary skeleton file (and companion
  *_tex.json atlas if present) into a multi-skeleton authoring document, writing
  sliced PNGs into project-root.
  Returns {:document doc :warnings [...] :files [File ...]}."
  [file project-root]
  (let [ske-file (.getCanonicalFile (io/file file))
        root (.getCanonicalFile (io/file project-root))
        raw-bytes (Files/readAllBytes (.toPath ske-file))
        source (if (dragonbones-binary? raw-bytes)
                 (parse-dbbin-bytes raw-bytes)
                 (json/read-str (String. raw-bytes StandardCharsets/UTF_8)))
        _ (when-not (dragonbones-json? source)
            (throw (ex-info "The selected file is not a valid DragonBones JSON or .dbbin skeleton." {:file (str ske-file)})))
        default-fps (double (get source "frameRate" 24.0))
        stem (-> (.getName ske-file)
                 (string/replace #"(?:_ske)?\.[^.]+$" "")
                 (string/replace #"[^\p{L}\p{N}_-]" "_"))
        image-dir (available-asset-directory root stem "images")
        atlas-file (discover-atlas-file ske-file)]
    (try
      (let [{:keys [atlas-map files]} (if atlas-file
                                        (slice-atlas! atlas-file image-dir)
                                        (collect-dbproj-loose-images! ske-file source image-dir))
            path-prefix (if (pos? (count files)) (project-relative-dir root image-dir) "")
            converted (mapv #(armature->spine-json % default-fps atlas-map path-prefix)
                            (get source "armature"))
            skeletons (mapv (fn [{:keys [name source nested-armatures warnings]}]
                              (let [doc (cond-> (-> (data/import-spine-json (json/write-str source :escape-slash false))
                                                    (assoc :name name)
                                                    (update :warnings #(into (vec %) warnings)))
                                          (pos? (count nested-armatures)) (assoc :nested-armatures nested-armatures))]
                                {:name name :document doc}))
                            converted)
            assembled (if (= 1 (count skeletons))
                        (:document (first skeletons))
                        (project/assemble skeletons (:name (first skeletons))))
            all-warnings (coll/into-> skeletons [] (mapcat #(get-in % [:document :warnings])))]
        {:document assembled
         :warnings (vec (distinct all-warnings))
         :files files})
      (catch Exception error
        (when (.exists image-dir)
          (fs/delete-directory! image-dir {:fail :silently}))
        (throw error)))))
