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

(ns editor.skeletal-animation-skel
  "Independent Spine 4.2 binary (.skel) encoder and verification decoder
  matching Esoteric Software Spine 4.2 SkeletonBinary.c byte layout."
  (:require [clojure.string :as string]
            [util.coll :as coll])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream DataInputStream DataOutputStream]
           [java.nio.charset StandardCharsets]
           [java.security MessageDigest]))

(set! *warn-on-reflection* true)

(def ^:private inherit-ordinals
  {"normal" 0
   "onlyTranslation" 1
   "noRotationOrReflection" 2
   "noScale" 3
   "noScaleOrReflection" 4})

(def ^:private ordinal->inherit
  (into {} (map (fn [[k v]] [v k])) inherit-ordinals))

(def ^:private blend-ordinals
  {"normal" 0
   "additive" 1
   "multiply" 2
   "screen" 3})

(def ^:private ordinal->blend
  (into {} (map (fn [[k v]] [v k])) blend-ordinals))

(def ^:private attachment-ordinals
  {"region" 0
   "boundingbox" 1
   "mesh" 2
   "linkedmesh" 3
   "path" 4
   "point" 5
   "clipping" 6})

(def ^:private sequence-mode-ordinals
  {"hold" 0
   "once" 1
   "loop" 2
   "pingpong" 3
   "onceReverse" 4
   "loopReverse" 5
   "pingpongReverse" 6})

(def ^:private ordinal->sequence-mode
  (into {} (map (fn [[k v]] [v k])) sequence-mode-ordinals))

(def ^:private position-mode-ordinals {"fixed" 0 "percent" 1})
(def ^:private ordinal->position-mode {0 "fixed" 1 "percent"})
(def ^:private spacing-mode-ordinals {"length" 0 "fixed" 1 "percent" 2 "proportional" 3})
(def ^:private ordinal->spacing-mode {0 "length" 1 "fixed" 2 "percent" 3 "proportional"})
(def ^:private rotate-mode-ordinals {"tangent" 0 "chain" 1 "chainScale" 2})
(def ^:private ordinal->rotate-mode {0 "tangent" 1 "chain" 2 "chainScale"})

;; Timeline type constants matching SkeletonBinary.c
(def ^:private slot-attachment 0)
(def ^:private slot-rgba 1)
(def ^:private slot-rgb 2)
(def ^:private slot-rgba2 3)
(def ^:private slot-rgb2 4)
(def ^:private slot-alpha 5)

(def ^:private bone-rotate 0)
(def ^:private bone-translate 1)
(def ^:private bone-translatex 2)
(def ^:private bone-translatey 3)
(def ^:private bone-scale 4)
(def ^:private bone-scalex 5)
(def ^:private bone-scaley 6)
(def ^:private bone-shear 7)
(def ^:private bone-shearx 8)
(def ^:private bone-sheary 9)
(def ^:private bone-inherit 10)

(def ^:private path-position 0)
(def ^:private path-spacing 1)
(def ^:private path-mix 2)

(def ^:private physics-inertia 0)
(def ^:private physics-strength 1)
(def ^:private physics-damping 2)
(def ^:private physics-mass 4)
(def ^:private physics-wind 5)
(def ^:private physics-gravity 6)
(def ^:private physics-mix 7)
(def ^:private physics-reset 8)

(def ^:private attachment-deform 0)
(def ^:private attachment-sequence 1)

(def ^:private curve-linear 0)
(def ^:private curve-stepped 1)
(def ^:private curve-bezier 2)

;; ---------------------------------------------------------------------------
;; Low-level binary writer primitives
;; ---------------------------------------------------------------------------

(defn- write-byte! [^DataOutputStream out value]
  (.writeByte out (unchecked-int value)))

(defn- write-bool! [^DataOutputStream out value]
  (.writeByte out (if value 1 0)))

(defn- write-int! [^DataOutputStream out value]
  (.writeInt out (unchecked-int value)))

(defn- write-float! [^DataOutputStream out value]
  (.writeFloat out (float (double value))))

(defn- write-varint! [^DataOutputStream out value optimize-positive]
  (let [v (unchecked-int value)
        encoded (bit-and 0xFFFFFFFF
                         (if optimize-positive
                           v
                           (bit-xor (bit-shift-left v 1) (bit-shift-right v 31))))]
    (if (zero? (unsigned-bit-shift-right encoded 7))
      (.writeByte out (unchecked-int encoded))
      (do
        (.writeByte out (unchecked-int (bit-or (bit-and encoded 0x7F) 0x80)))
        (if (zero? (unsigned-bit-shift-right encoded 14))
          (.writeByte out (unchecked-int (unsigned-bit-shift-right encoded 7)))
          (do
            (.writeByte out (unchecked-int (bit-or (bit-and (unsigned-bit-shift-right encoded 7) 0x7F) 0x80)))
            (if (zero? (unsigned-bit-shift-right encoded 21))
              (.writeByte out (unchecked-int (unsigned-bit-shift-right encoded 14)))
              (do
                (.writeByte out (unchecked-int (bit-or (bit-and (unsigned-bit-shift-right encoded 14) 0x7F) 0x80)))
                (if (zero? (unsigned-bit-shift-right encoded 28))
                  (.writeByte out (unchecked-int (unsigned-bit-shift-right encoded 21)))
                  (do
                    (.writeByte out (unchecked-int (bit-or (bit-and (unsigned-bit-shift-right encoded 21) 0x7F) 0x80)))
                    (.writeByte out (unchecked-int (unsigned-bit-shift-right encoded 28)))))))))))))

(defn- write-string! [^DataOutputStream out ^String value]
  (if (nil? value)
    (write-varint! out 0 true)
    (let [bytes (.getBytes value StandardCharsets/UTF_8)]
      (write-varint! out (inc (alength bytes)) true)
      (when (pos? (alength bytes))
        (.write out bytes 0 (alength bytes))))))

(defn- write-string-ref! [^DataOutputStream out string-index value]
  (if (nil? value)
    (write-varint! out 0 true)
    (if-let [idx (get string-index value)]
      (write-varint! out (inc idx) true)
      (throw (ex-info "String missing from binary string table." {:string value})))))

(defn- parse-hex-bytes [hex expected-bytes]
  (let [cleaned (or hex "")
        padded (if (< (count cleaned) (* 2 expected-bytes))
                 (str cleaned (apply str (repeat (- (* 2 expected-bytes) (count cleaned)) \f)))
                 cleaned)]
    (mapv (fn [i] (Integer/parseInt (subs padded (* 2 i) (+ (* 2 i) 2)) 16))
          (range expected-bytes))))

(defn- write-rgba! [^DataOutputStream out hex]
  (let [[r g b a] (parse-hex-bytes (or hex "ffffffff") 4)]
    (write-byte! out r)
    (write-byte! out g)
    (write-byte! out b)
    (write-byte! out a)))

(defn- write-rgb! [^DataOutputStream out hex]
  (let [[r g b] (parse-hex-bytes (or hex "ffffff") 3)]
    (write-byte! out r)
    (write-byte! out g)
    (write-byte! out b)))

(defn- write-sequence! [^DataOutputStream out seq-map]
  (write-varint! out (int (get seq-map "count" 1)) true)
  (write-varint! out (int (get seq-map "start" 1)) true)
  (write-varint! out (int (get seq-map "digits" 0)) true)
  (write-varint! out (int (get seq-map "setupIndex" 0)) true))

;; ---------------------------------------------------------------------------
;; String table collector
;; ---------------------------------------------------------------------------

(defn- collect-strings [source]
  (let [seen (atom #{})
        ordered (atom [])
        add! (fn add-string! [s]
               (when (and (string? s) (not (contains? @seen s)))
                 (swap! seen conj s)
                 (swap! ordered conj s)))]
    (doseq [slot (get source "slots" [])]
      (add! (get slot "attachment")))
    (doseq [skin (get source "skins" [])
            [_ att-map] (get skin "attachments" {})
            [att-name att] att-map]
      (add! att-name)
      (add! (get att "name"))
      (add! (get att "path"))
      (add! (get att "parent")))
    (doseq [[_ anim] (get source "animations" {})]
      (doseq [[_ slot-tl] (get anim "slots" {})
              frame (get slot-tl "attachment" [])]
        (add! (get frame "name")))
      (doseq [[_ skin-tl] (get anim "attachments" {})
              [_ slot-tl] skin-tl
              [att-name _] slot-tl]
        (add! att-name)))
    (let [strings @ordered
          index (into {} (map-indexed (fn [i s] [s i])) strings)]
      {:strings strings :index index})))

;; ---------------------------------------------------------------------------
;; Vertices & attachments encoding
;; ---------------------------------------------------------------------------

(defn- write-vertices! [^DataOutputStream out vertex-count vertices weighted]
  (write-varint! out vertex-count true)
  (if-not weighted
    (doseq [v vertices]
      (write-float! out v))
    (loop [cursor 0
           v 0]
      (when (< v vertex-count)
        (let [bone-count (int (nth vertices cursor))]
          (write-varint! out bone-count true)
          (dotimes [i bone-count]
            (let [base (+ cursor 1 (* i 4))]
              (write-varint! out (int (nth vertices base)) true)
              (write-float! out (nth vertices (+ base 1)))
              (write-float! out (nth vertices (+ base 2)))
              (write-float! out (nth vertices (+ base 3)))))
          (recur (+ cursor 1 (* 4 bone-count)) (inc v)))))))

(defn- write-attachment!
  [^DataOutputStream out att-name att string-index skin-index-map slot-index-map nonessential]
  (let [att-type (get att "type" "region")
        type-ord (get attachment-ordinals att-type 0)
        explicit-name (get att "name")
        has-name (and (string? explicit-name) (not= explicit-name att-name))]
    (case att-type
      "region"
      (let [path (get att "path")
            has-path (and (string? path) (not= path (or explicit-name att-name)))
            color (get att "color")
            has-color (and (string? color) (not= "ffffffff" (string/lower-case color)))
            seq-map (get att "sequence")
            rotation (double (get att "rotation" 0.0))
            has-rot (not (zero? rotation))
            flags (cond-> type-ord
                    has-name (bit-or 8)
                    has-path (bit-or 16)
                    has-color (bit-or 32)
                    seq-map (bit-or 64)
                    has-rot (bit-or 128))]
        (write-byte! out flags)
        (when has-name (write-string-ref! out string-index explicit-name))
        (when has-path (write-string-ref! out string-index path))
        (when has-color (write-rgba! out color))
        (when seq-map (write-sequence! out seq-map))
        (when has-rot (write-float! out rotation))
        (write-float! out (double (get att "x" 0.0)))
        (write-float! out (double (get att "y" 0.0)))
        (write-float! out (double (get att "scaleX" 1.0)))
        (write-float! out (double (get att "scaleY" 1.0)))
        (write-float! out (double (get att "width" 0.0)))
        (write-float! out (double (get att "height" 0.0))))

      "boundingbox"
      (let [vc (int (get att "vertexCount" (quot (count (get att "vertices" [])) 2)))
            verts (get att "vertices" [])
            weighted (> (count verts) (* 2 vc))
            flags (cond-> type-ord
                    has-name (bit-or 8)
                    weighted (bit-or 16))]
        (write-byte! out flags)
        (when has-name (write-string-ref! out string-index explicit-name))
        (write-vertices! out vc verts weighted)
        (when nonessential
          (write-rgba! out (get att "color" "60f000ff"))))

      "mesh"
      (let [path (get att "path")
            has-path (and (string? path) (not= path (or explicit-name att-name)))
            color (get att "color")
            has-color (and (string? color) (not= "ffffffff" (string/lower-case color)))
            seq-map (get att "sequence")
            uvs (get att "uvs" [])
            verts (get att "vertices" [])
            triangles (get att "triangles" [])
            vc (quot (count uvs) 2)
            weighted (> (count verts) (count uvs))
            ;; SkeletonBinary.c computes trianglesCount = (2*vc - hullLength - 2) * 3.
            ;; Derive hullLength so the reader consumes exact triangle count.
            tri-count (quot (count triangles) 3)
            derived-hull (max 0 (- (* 2 vc) 2 tri-count))
            hull (int (if (= (* 3 (- (* 2 vc) (int (get att "hull" derived-hull)) 2)) (count triangles))
                        (get att "hull" derived-hull)
                        derived-hull))
            flags (cond-> type-ord
                    has-name (bit-or 8)
                    has-path (bit-or 16)
                    has-color (bit-or 32)
                    seq-map (bit-or 64)
                    weighted (bit-or 128))]
        (write-byte! out flags)
        (when has-name (write-string-ref! out string-index explicit-name))
        (when has-path (write-string-ref! out string-index path))
        (when has-color (write-rgba! out color))
        (when seq-map (write-sequence! out seq-map))
        (write-varint! out hull true)
        (write-vertices! out vc verts weighted)
        (doseq [u uvs] (write-float! out u))
        (doseq [t triangles] (write-varint! out (int t) true))
        (when nonessential
          (let [edges (get att "edges" [])]
            (write-varint! out (count edges) true)
            (doseq [e edges] (write-varint! out (int e) true))
            (write-float! out (double (get att "width" 0.0)))
            (write-float! out (double (get att "height" 0.0))))))

      "linkedmesh"
      (let [path (get att "path")
            has-path (and (string? path) (not= path (or explicit-name att-name)))
            color (get att "color")
            has-color (and (string? color) (not= "ffffffff" (string/lower-case color)))
            seq-map (get att "sequence")
            inherit-timelines (get att "timelines" true)
            parent-skin (get att "skin" "default")
            skin-idx (get skin-index-map parent-skin 0)
            flags (cond-> type-ord
                    has-name (bit-or 8)
                    has-path (bit-or 16)
                    has-color (bit-or 32)
                    seq-map (bit-or 64)
                    inherit-timelines (bit-or 128))]
        (write-byte! out flags)
        (when has-name (write-string-ref! out string-index explicit-name))
        (when has-path (write-string-ref! out string-index path))
        (when has-color (write-rgba! out color))
        (when seq-map (write-sequence! out seq-map))
        (write-varint! out skin-idx true)
        (write-string-ref! out string-index (get att "parent"))
        (when nonessential
          (write-float! out (double (get att "width" 0.0)))
          (write-float! out (double (get att "height" 0.0)))))

      "path"
      (let [closed (true? (get att "closed"))
            constant-speed (get att "constantSpeed" true)
            vc (int (get att "vertexCount" (quot (count (get att "vertices" [])) 2)))
            verts (get att "vertices" [])
            weighted (> (count verts) (* 2 vc))
            lengths-len (quot (* 2 vc) 6)
            lengths (get att "lengths" [])
            flags (cond-> type-ord
                    has-name (bit-or 8)
                    closed (bit-or 16)
                    constant-speed (bit-or 32)
                    weighted (bit-or 64))]
        (write-byte! out flags)
        (when has-name (write-string-ref! out string-index explicit-name))
        (write-vertices! out vc verts weighted)
        (dotimes [i lengths-len]
          (write-float! out (double (get lengths i 0.0))))
        (when nonessential
          (write-rgba! out (get att "color" "ff7f00ff"))))

      "point"
      (let [flags (cond-> type-ord has-name (bit-or 8))]
        (write-byte! out flags)
        (when has-name (write-string-ref! out string-index explicit-name))
        (write-float! out (double (get att "rotation" 0.0)))
        (write-float! out (double (get att "x" 0.0)))
        (write-float! out (double (get att "y" 0.0)))
        (when nonessential
          (write-rgba! out (get att "color" "f1f100ff"))))

      "clipping"
      (let [end-slot (get att "end")
            end-idx (get slot-index-map end-slot 0)
            vc (int (get att "vertexCount" (quot (count (get att "vertices" [])) 2)))
            verts (get att "vertices" [])
            weighted (> (count verts) (* 2 vc))
            flags (cond-> type-ord
                    has-name (bit-or 8)
                    weighted (bit-or 16))]
        (write-byte! out flags)
        (when has-name (write-string-ref! out string-index explicit-name))
        (write-varint! out end-idx true)
        (write-vertices! out vc verts weighted)
        (when nonessential
          (write-rgba! out (get att "color" "ce3a3aff"))))

      (throw (ex-info "Unsupported attachment type for .skel binary export." {:type att-type})))))

;; ---------------------------------------------------------------------------
;; Curve & timeline encoding
;; ---------------------------------------------------------------------------

(defn- count-beziers [frames channels]
  (reduce (fn [total index]
            (let [curve (get (nth frames index) "curve")]
              (if (vector? curve) (+ total channels) total)))
          0 (range (max 0 (dec (count frames))))))

(defn- write-curve! [^DataOutputStream out frame channels]
  (let [curve (get frame "curve")]
    (cond
      (= "stepped" curve)
      (write-byte! out curve-stepped)

      (vector? curve)
      (do
        (write-byte! out curve-bezier)
        (dotimes [c channels]
          (let [base (* c 4)]
            (write-float! out (double (nth curve base)))
            (write-float! out (double (nth curve (+ base 1))))
            (write-float! out (double (nth curve (+ base 2))))
            (write-float! out (double (nth curve (+ base 3)))))))

      :else
      (write-byte! out curve-linear))))

(defn- write-curve-timeline1! [^DataOutputStream out frames value-key default-value]
  (let [n (count frames)]
    (write-varint! out n true)
    (write-varint! out (count-beziers frames 1) true)
    (let [f0 (nth frames 0)]
      (write-float! out (double (get f0 "time" 0.0)))
      (write-float! out (double (get f0 value-key default-value)))
      (dotimes [i (dec n)]
        (let [prev (nth frames i)
              curr (nth frames (inc i))]
          (write-float! out (double (get curr "time" 0.0)))
          (write-float! out (double (get curr value-key default-value)))
          (write-curve! out prev 1))))))

(defn- write-curve-timeline2! [^DataOutputStream out frames k1 k2 d1 d2]
  (let [n (count frames)]
    (write-varint! out n true)
    (write-varint! out (count-beziers frames 2) true)
    (let [f0 (nth frames 0)]
      (write-float! out (double (get f0 "time" 0.0)))
      (write-float! out (double (get f0 k1 d1)))
      (write-float! out (double (get f0 k2 d2)))
      (dotimes [i (dec n)]
        (let [prev (nth frames i)
              curr (nth frames (inc i))]
          (write-float! out (double (get curr "time" 0.0)))
          (write-float! out (double (get curr k1 d1)))
          (write-float! out (double (get curr k2 d2)))
          (write-curve! out prev 2))))))

(defn- write-animation!
  [^DataOutputStream out anim indices string-index]
  (let [{:keys [bone-index slot-index ik-index transform-index path-index physics-index skin-index event-index events-by-name]} indices
        slot-entries (coll/into-> (get anim "slots" {}) []
                       (keep (fn [[s-name props]]
                               (when-let [idx (get slot-index s-name)]
                                 (let [valid (coll/into-> props [] (filter #(and (vector? (val %)) (pos? (count (val %))))))]
                                   (when (pos? (count valid)) [idx valid]))))))
        bone-entries (coll/into-> (get anim "bones" {}) []
                       (keep (fn [[b-name props]]
                               (when-let [idx (get bone-index b-name)]
                                 (let [valid (coll/into-> props [] (filter #(and (vector? (val %)) (pos? (count (val %))))))]
                                   (when (pos? (count valid)) [idx valid]))))))
        ik-entries (coll/into-> (get anim "ik" {}) []
                     (keep (fn [[c-name frames]]
                             (when-let [idx (get ik-index c-name)]
                               (when (pos? (count frames)) [idx frames])))))
        tf-entries (coll/into-> (get anim "transform" {}) []
                     (keep (fn [[c-name frames]]
                             (when-let [idx (get transform-index c-name)]
                               (when (pos? (count frames)) [idx frames])))))
        path-entries (coll/into-> (get anim "path" {}) []
                       (keep (fn [[c-name props]]
                               (when-let [idx (get path-index c-name)]
                                 (let [valid (coll/into-> props [] (filter #(and (vector? (val %)) (pos? (count (val %))))))]
                                   (when (pos? (count valid)) [idx valid]))))))
        phys-entries (coll/into-> (get anim "physics" {}) []
                       (keep (fn [[c-name props]]
                               (let [idx (if (= "" c-name) -1 (get physics-index c-name))]
                                 (when (some? idx)
                                   (let [valid (coll/into-> props [] (filter #(and (vector? (val %)) (pos? (count (val %))))))]
                                     (when (pos? (count valid)) [idx valid])))))))
        att-entries (coll/into-> (get anim "attachments" {}) []
                      (keep (fn [[sk-name sk-slots]]
                              (when-let [sk-idx (get skin-index sk-name)]
                                (let [s-list (coll/into-> sk-slots []
                                               (keep (fn [[sl-name sl-atts]]
                                                       (when-let [sl-idx (get slot-index sl-name)]
                                                         (let [a-list (coll/into-> sl-atts []
                                                                        (mapcat (fn [[a-name a-props]]
                                                                                  (coll/into-> a-props []
                                                                                    (keep (fn [[t-name frames]]
                                                                                            (when (and (vector? frames) (pos? (count frames)))
                                                                                              [a-name t-name frames])))))))]
                                                           (when (pos? (count a-list)) [sl-idx a-list]))))))]
                                  (when (pos? (count s-list)) [sk-idx s-list]))))))
        draw-order (vec (get anim "drawOrder" []))
        ev-frames (vec (get anim "events" []))
        num-timelines (+ (transduce (map #(count (second %))) + 0 slot-entries)
                         (transduce (map #(count (second %))) + 0 bone-entries)
                         (count ik-entries)
                         (count tf-entries)
                         (transduce (map #(count (second %))) + 0 path-entries)
                         (transduce (map #(count (second %))) + 0 phys-entries)
                         (transduce (map (fn [[_ sls]] (transduce (map #(count (second %))) + 0 sls))) + 0 att-entries)
                         (if (pos? (count draw-order)) 1 0)
                         (if (pos? (count ev-frames)) 1 0))]
    (write-varint! out num-timelines true)

    ;; 1. Slot timelines
    (write-varint! out (count slot-entries) true)
    (doseq [[idx props] slot-entries]
      (write-varint! out idx true)
      (write-varint! out (count props) true)
      (doseq [[prop-name frames] props]
        (let [n (count frames)]
          (case prop-name
            "attachment"
            (do (write-byte! out slot-attachment)
                (write-varint! out n true)
                (doseq [f frames]
                  (write-float! out (double (get f "time" 0.0)))
                  (write-string-ref! out string-index (get f "name"))))

            "rgba"
            (do (write-byte! out slot-rgba)
                (write-varint! out n true)
                (write-varint! out (count-beziers frames 4) true)
                (write-float! out (double (get (nth frames 0) "time" 0.0)))
                (write-rgba! out (get (nth frames 0) "color"))
                (dotimes [i (dec n)]
                  (write-float! out (double (get (nth frames (inc i)) "time" 0.0)))
                  (write-rgba! out (get (nth frames (inc i)) "color"))
                  (write-curve! out (nth frames i) 4)))

            "rgb"
            (do (write-byte! out slot-rgb)
                (write-varint! out n true)
                (write-varint! out (count-beziers frames 3) true)
                (write-float! out (double (get (nth frames 0) "time" 0.0)))
                (write-rgb! out (get (nth frames 0) "color"))
                (dotimes [i (dec n)]
                  (write-float! out (double (get (nth frames (inc i)) "time" 0.0)))
                  (write-rgb! out (get (nth frames (inc i)) "color"))
                  (write-curve! out (nth frames i) 3)))

            "rgba2"
            (do (write-byte! out slot-rgba2)
                (write-varint! out n true)
                (write-varint! out (count-beziers frames 7) true)
                (write-float! out (double (get (nth frames 0) "time" 0.0)))
                (write-rgba! out (get (nth frames 0) "light"))
                (write-rgb! out (get (nth frames 0) "dark"))
                (dotimes [i (dec n)]
                  (write-float! out (double (get (nth frames (inc i)) "time" 0.0)))
                  (write-rgba! out (get (nth frames (inc i)) "light"))
                  (write-rgb! out (get (nth frames (inc i)) "dark"))
                  (write-curve! out (nth frames i) 7)))

            "rgb2"
            (do (write-byte! out slot-rgb2)
                (write-varint! out n true)
                (write-varint! out (count-beziers frames 6) true)
                (write-float! out (double (get (nth frames 0) "time" 0.0)))
                (write-rgb! out (get (nth frames 0) "light"))
                (write-rgb! out (get (nth frames 0) "dark"))
                (dotimes [i (dec n)]
                  (write-float! out (double (get (nth frames (inc i)) "time" 0.0)))
                  (write-rgb! out (get (nth frames (inc i)) "light"))
                  (write-rgb! out (get (nth frames (inc i)) "dark"))
                  (write-curve! out (nth frames i) 6)))

            "alpha"
            (do (write-byte! out slot-alpha)
                (write-varint! out n true)
                (write-varint! out (count-beziers frames 1) true)
                (write-float! out (double (get (nth frames 0) "time" 0.0)))
                (write-byte! out (long (Math/round (* 255.0 (double (get (nth frames 0) "value" 1.0))))))
                (dotimes [i (dec n)]
                  (write-float! out (double (get (nth frames (inc i)) "time" 0.0)))
                  (write-byte! out (long (Math/round (* 255.0 (double (get (nth frames (inc i)) "value" 1.0))))))
                  (write-curve! out (nth frames i) 1)))))))

    ;; 2. Bone timelines
    (write-varint! out (count bone-entries) true)
    (doseq [[idx props] bone-entries]
      (write-varint! out idx true)
      (write-varint! out (count props) true)
      (doseq [[prop-name frames] props]
        (case prop-name
          "inherit"
          (do (write-byte! out bone-inherit)
              (write-varint! out (count frames) true)
              (doseq [f frames]
                (write-float! out (double (get f "time" 0.0)))
                (write-byte! out (get inherit-ordinals (get f "inherit" "normal") 0))))

          "rotate" (do (write-byte! out bone-rotate) (write-curve-timeline1! out frames "value" 0.0))
          "translate" (do (write-byte! out bone-translate) (write-curve-timeline2! out frames "x" "y" 0.0 0.0))
          "translatex" (do (write-byte! out bone-translatex) (write-curve-timeline1! out frames "value" 0.0))
          "translatey" (do (write-byte! out bone-translatey) (write-curve-timeline1! out frames "value" 0.0))
          "scale" (do (write-byte! out bone-scale) (write-curve-timeline2! out frames "x" "y" 1.0 1.0))
          "scalex" (do (write-byte! out bone-scalex) (write-curve-timeline1! out frames "value" 1.0))
          "scaley" (do (write-byte! out bone-scaley) (write-curve-timeline1! out frames "value" 1.0))
          "shear" (do (write-byte! out bone-shear) (write-curve-timeline2! out frames "x" "y" 0.0 0.0))
          "shearx" (do (write-byte! out bone-shearx) (write-curve-timeline1! out frames "value" 0.0))
          "sheary" (do (write-byte! out bone-sheary) (write-curve-timeline1! out frames "value" 0.0)))))

    ;; 3. IK constraint timelines
    (write-varint! out (count ik-entries) true)
    (doseq [[idx frames] ik-entries]
      (let [n (count frames)
            write-ik-frame! (fn write-ik-frame! [f prev-curve]
                              (let [mix (double (get f "mix" 1.0))
                                    softness (double (get f "softness" 0.0))
                                    bend-pos (get f "bendPositive" true)
                                    compress (true? (get f "compress"))
                                    stretch (true? (get f "stretch"))
                                    flags (cond-> 0
                                            (not (zero? mix)) (bit-or 1)
                                            (and (not (zero? mix)) (not (== 1.0 mix))) (bit-or 2)
                                            (not (zero? softness)) (bit-or 4)
                                            bend-pos (bit-or 8)
                                            compress (bit-or 16)
                                            stretch (bit-or 32)
                                            (= "stepped" prev-curve) (bit-or 64)
                                            (vector? prev-curve) (bit-or 128))]
                                (write-byte! out flags)
                                (write-float! out (double (get f "time" 0.0)))
                                (when (pos? (bit-and flags 2)) (write-float! out mix))
                                (when (pos? (bit-and flags 4)) (write-float! out softness))))]
        (write-varint! out idx true)
        (write-varint! out n true)
        (write-varint! out (count-beziers frames 2) true)
        (write-ik-frame! (nth frames 0) nil)
        (dotimes [i (dec n)]
          (let [prev (nth frames i)
                curr (nth frames (inc i))
                curve (get prev "curve")]
            (write-ik-frame! curr curve)
            (when (vector? curve)
              (dotimes [c 2]
                (let [base (* c 4)]
                  (write-float! out (double (nth curve base)))
                  (write-float! out (double (nth curve (+ base 1))))
                  (write-float! out (double (nth curve (+ base 2))))
                  (write-float! out (double (nth curve (+ base 3)))))))))))

    ;; 4. Transform constraint timelines
    (write-varint! out (count tf-entries) true)
    (doseq [[idx frames] tf-entries]
      (let [n (count frames)
            write-tf! (fn write-tf! [f]
                        (write-float! out (double (get f "time" 0.0)))
                        (write-float! out (double (get f "mixRotate" 1.0)))
                        (write-float! out (double (get f "mixX" 1.0)))
                        (write-float! out (double (get f "mixY" (get f "mixX" 1.0))))
                        (write-float! out (double (get f "mixScaleX" 1.0)))
                        (write-float! out (double (get f "mixScaleY" (get f "mixScaleX" 1.0))))
                        (write-float! out (double (get f "mixShearY" 1.0))))]
        (write-varint! out idx true)
        (write-varint! out n true)
        (write-varint! out (count-beziers frames 6) true)
        (write-tf! (nth frames 0))
        (dotimes [i (dec n)]
          (write-tf! (nth frames (inc i)))
          (write-curve! out (nth frames i) 6))))

    ;; 5. Path constraint timelines
    (write-varint! out (count path-entries) true)
    (doseq [[idx props] path-entries]
      (write-varint! out idx true)
      (write-varint! out (count props) true)
      (doseq [[prop-name frames] props]
        (case prop-name
          "position" (do (write-byte! out path-position) (write-curve-timeline1! out frames "value" 0.0))
          "spacing" (do (write-byte! out path-spacing) (write-curve-timeline1! out frames "value" 0.0))
          "mix"
          (let [n (count frames)
                write-pm! (fn write-pm! [f]
                            (write-float! out (double (get f "time" 0.0)))
                            (write-float! out (double (get f "mixRotate" 1.0)))
                            (write-float! out (double (get f "mixX" 1.0)))
                            (write-float! out (double (get f "mixY" (get f "mixX" 1.0)))))]
            (write-byte! out path-mix)
            (write-varint! out n true)
            (write-varint! out (count-beziers frames 3) true)
            (write-pm! (nth frames 0))
            (dotimes [i (dec n)]
              (write-pm! (nth frames (inc i)))
              (write-curve! out (nth frames i) 3))))))

    ;; 6. Physics constraint timelines (index + 1; 0 represents global -1)
    (write-varint! out (count phys-entries) true)
    (doseq [[idx props] phys-entries]
      (write-varint! out (inc idx) true)
      (write-varint! out (count props) true)
      (doseq [[prop-name frames] props]
        (if (= "reset" prop-name)
          (do (write-byte! out physics-reset)
              (write-varint! out (count frames) true)
              (doseq [f frames]
                (write-float! out (double (get f "time" 0.0)))))
          (let [type-byte (case prop-name
                            "inertia" physics-inertia
                            "strength" physics-strength
                            "damping" physics-damping
                            "mass" physics-mass
                            "wind" physics-wind
                            "gravity" physics-gravity
                            "mix" physics-mix)]
            (write-byte! out type-byte)
            (write-curve-timeline1! out frames "value" 0.0)))))

    ;; 7. Attachment timelines (deform + sequence)
    (write-varint! out (count att-entries) true)
    (doseq [[sk-idx sl-list] att-entries]
      (write-varint! out sk-idx true)
      (write-varint! out (count sl-list) true)
      (doseq [[sl-idx a-list] sl-list]
        (write-varint! out sl-idx true)
        (write-varint! out (count a-list) true)
        (doseq [[att-name t-name frames] a-list]
          (write-string-ref! out string-index att-name)
          (case t-name
            "deform"
            (let [n (count frames)]
              (write-byte! out attachment-deform)
              (write-varint! out n true)
              (write-varint! out (count-beziers frames 1) true)
              (write-float! out (double (get (nth frames 0) "time" 0.0)))
              (dotimes [i n]
                (let [f (nth frames i)
                      verts (get f "vertices" [])
                      end-count (count verts)]
                  (write-varint! out end-count true)
                  (when (pos? end-count)
                    (write-varint! out (int (get f "offset" 0)) true)
                    (doseq [v verts] (write-float! out v)))
                  (when (< i (dec n))
                    (write-float! out (double (get (nth frames (inc i)) "time" 0.0)))
                    (write-curve! out f 1)))))

            "sequence"
            (do (write-byte! out attachment-sequence)
                (write-varint! out (count frames) true)
                (doseq [f frames]
                  (let [mode-ord (get sequence-mode-ordinals (get f "mode" "hold") 0)
                        idx (int (get f "index" 0))
                        packed (bit-or (bit-and mode-ord 0xF) (bit-shift-left idx 4))]
                    (write-float! out (double (get f "time" 0.0)))
                    (write-int! out packed)
                    (write-float! out (double (get f "delay" 0.0))))))))))

    ;; 8. Draw order timeline
    (write-varint! out (count draw-order) true)
    (doseq [f draw-order]
      (write-float! out (double (get f "time" 0.0)))
      (let [offsets (vec (sort-by first
                                  (coll/into-> (get f "offsets" []) []
                                    (keep (fn [o]
                                            (when-let [idx (get slot-index (get o "slot"))]
                                              [idx (int (get o "offset" 0))]))))))]
        (write-varint! out (count offsets) true)
        (doseq [[idx delta] offsets]
          (write-varint! out idx true)
          (write-varint! out delta true))))

    ;; 9. Event timeline
    (write-varint! out (count ev-frames) true)
    (doseq [f ev-frames]
      (let [ev-name (get f "name")
            ev-idx (get event-index ev-name 0)
            ev-def (get events-by-name ev-name {})]
        (write-float! out (double (get f "time" 0.0)))
        (write-varint! out ev-idx true)
        (write-varint! out (int (get f "int" (get ev-def "int" 0))) false)
        (write-float! out (double (get f "float" (get ev-def "float" 0.0))))
        (write-string! out (get f "string"))
        (when (get ev-def "audio")
          (write-float! out (double (get f "volume" (get ev-def "volume" 1.0))))
          (write-float! out (double (get f "balance" (get ev-def "balance" 0.0)))))))))

(defn- write-skin-attachments!
  [^DataOutputStream out skin slot-index string-index skin-index nonessential]
  (let [att-slots (vec (sort-by first
                                (coll/into-> (get skin "attachments" {}) []
                                  (keep (fn [[s-name att-map]]
                                          (when-let [s-idx (get slot-index s-name)]
                                            (when (pos? (count att-map)) [s-idx att-map])))))))]
    (write-varint! out (count att-slots) true)
    (doseq [[s-idx att-map] att-slots]
      (write-varint! out s-idx true)
      (write-varint! out (count att-map) true)
      (doseq [[att-name att] (sort-by key att-map)]
        (write-string-ref! out string-index att-name)
        (write-attachment! out att-name att string-index skin-index slot-index nonessential)))))

(defn- compute-hash-ints [source]
  (let [digest (MessageDigest/getInstance "SHA-256")
        bytes (.digest digest (.getBytes (pr-str source) StandardCharsets/UTF_8))
        read-i32 (fn [offset]
                   (bit-or (bit-shift-left (bit-and (aget bytes offset) 0xFF) 24)
                           (bit-shift-left (bit-and (aget bytes (+ offset 1)) 0xFF) 16)
                           (bit-shift-left (bit-and (aget bytes (+ offset 2)) 0xFF) 8)
                           (bit-and (aget bytes (+ offset 3)) 0xFF)))]
    [(read-i32 0) (read-i32 4)]))

(defn encode-spine-data
  "Encode a validated Spine 4.2 JSON-shaped Clojure map into a Spine 4.2 .skel byte array."
  [source]
  (let [baos (ByteArrayOutputStream.)
        out (DataOutputStream. baos)
        skel (get source "skeleton" {})
        bones (vec (get source "bones" []))
        slots (vec (get source "slots" []))
        iks (vec (get source "ik" []))
        transforms (vec (get source "transform" []))
        paths (vec (get source "path" []))
        physics-list (vec (get source "physics" []))
        raw-skins (vec (get source "skins" []))
        default-skin (coll/first-where #(= "default" (get % "name")) raw-skins)
        named-skins (filterv #(not= "default" (get % "name")) raw-skins)
        ordered-skins (cond-> [] default-skin (conj default-skin) true (into named-skins))
        events-map (get source "events" {})
        event-names (vec (sort (keys events-map)))
        animations (get source "animations" {})
        bone-index (into {} (map-indexed (fn [i b] [(get b "name") i])) bones)
        slot-index (into {} (map-indexed (fn [i s] [(get s "name") i])) slots)
        ik-index (into {} (map-indexed (fn [i c] [(get c "name") i])) iks)
        transform-index (into {} (map-indexed (fn [i c] [(get c "name") i])) transforms)
        path-index (into {} (map-indexed (fn [i c] [(get c "name") i])) paths)
        physics-index (into {} (map-indexed (fn [i c] [(get c "name") i])) physics-list)
        skin-index (into {} (map-indexed (fn [i s] [(get s "name") i])) ordered-skins)
        event-index (into {} (map-indexed (fn [i n] [n i])) event-names)
        {:keys [strings index]} (collect-strings source)
        nonessential false
        [low-hash high-hash] (compute-hash-ints source)]

    ;; Header
    (write-int! out low-hash)
    (write-int! out high-hash)
    (write-string! out (let [v (get skel "spine" "4.2.0")]
                         (if (and (string? v) (string/starts-with? v "4.2")) v "4.2.0")))
    (write-float! out (double (get skel "x" 0.0)))
    (write-float! out (double (get skel "y" 0.0)))
    (write-float! out (double (get skel "width" 0.0)))
    (write-float! out (double (get skel "height" 0.0)))
    (write-float! out (double (get skel "referenceScale" 100.0)))
    (write-bool! out nonessential)

    ;; String table
    (write-varint! out (count strings) true)
    (doseq [s strings] (write-string! out s))

    ;; Bones
    (write-varint! out (count bones) true)
    (dotimes [i (count bones)]
      (let [b (nth bones i)]
        (write-string! out (get b "name"))
        (when (pos? i)
          (write-varint! out (get bone-index (get b "parent") 0) true))
        (write-float! out (double (get b "rotation" 0.0)))
        (write-float! out (double (get b "x" 0.0)))
        (write-float! out (double (get b "y" 0.0)))
        (write-float! out (double (get b "scaleX" 1.0)))
        (write-float! out (double (get b "scaleY" 1.0)))
        (write-float! out (double (get b "shearX" 0.0)))
        (write-float! out (double (get b "shearY" 0.0)))
        (write-float! out (double (get b "length" 0.0)))
        (write-varint! out (get inherit-ordinals (get b "inherit" "normal") 0) true)
        (write-bool! out (true? (get b "skin")))))

    ;; Slots
    (write-varint! out (count slots) true)
    (doseq [s slots]
      (write-string! out (get s "name"))
      (write-varint! out (get bone-index (get s "bone") 0) true)
      (write-rgba! out (get s "color" "ffffffff"))
      (if-let [dark (get s "dark")]
        (let [[dr dg db] (parse-hex-bytes dark 3)]
          ;; SkeletonBinary.c reads (a, r, g, b); 0xFFFFFFFF means no dark color.
          (write-byte! out 0)
          (write-byte! out dr)
          (write-byte! out dg)
          (write-byte! out db))
        (do (write-byte! out 0xFF) (write-byte! out 0xFF) (write-byte! out 0xFF) (write-byte! out 0xFF)))
      (write-string-ref! out index (get s "attachment"))
      (write-varint! out (get blend-ordinals (get s "blend" "normal") 0) true))

    ;; IK constraints
    (write-varint! out (count iks) true)
    (doseq [c iks]
      (let [c-bones (get c "bones" [])
            mix (double (get c "mix" 1.0))
            softness (double (get c "softness" 0.0))
            flags (cond-> 0
                    (true? (get c "skin")) (bit-or 1)
                    (get c "bendPositive" true) (bit-or 2)
                    (true? (get c "compress")) (bit-or 4)
                    (true? (get c "stretch")) (bit-or 8)
                    (true? (get c "uniform")) (bit-or 16)
                    (not (zero? mix)) (bit-or 32)
                    (and (not (zero? mix)) (not (== 1.0 mix))) (bit-or 64)
                    (not (zero? softness)) (bit-or 128))]
        (write-string! out (get c "name"))
        (write-varint! out (int (get c "order" 0)) true)
        (write-varint! out (count c-bones) true)
        (doseq [bn c-bones] (write-varint! out (get bone-index bn 0) true))
        (write-varint! out (get bone-index (get c "target") 0) true)
        (write-byte! out flags)
        (when (pos? (bit-and flags 64)) (write-float! out mix))
        (when (pos? (bit-and flags 128)) (write-float! out softness))))

    ;; Transform constraints
    (write-varint! out (count transforms) true)
    (doseq [c transforms]
      (let [c-bones (get c "bones" [])
            rot (double (get c "rotation" 0.0))
            x (double (get c "x" 0.0))
            y (double (get c "y" 0.0))
            sx (double (get c "scaleX" 0.0))
            sy (double (get c "scaleY" 0.0))
            shy (double (get c "shearY" 0.0))
            mr (double (get c "mixRotate" 1.0))
            mx (double (get c "mixX" 1.0))
            my (double (get c "mixY" mx))
            msx (double (get c "mixScaleX" 1.0))
            msy (double (get c "mixScaleY" msx))
            mshy (double (get c "mixShearY" 1.0))
            f1 (cond-> 0
                 (true? (get c "skin")) (bit-or 1)
                 (true? (get c "local")) (bit-or 2)
                 (true? (get c "relative")) (bit-or 4)
                 (not (zero? rot)) (bit-or 8)
                 (not (zero? x)) (bit-or 16)
                 (not (zero? y)) (bit-or 32)
                 (not (zero? sx)) (bit-or 64)
                 (not (zero? sy)) (bit-or 128))
            f2 (cond-> 0
                 (not (zero? shy)) (bit-or 1)
                 (not (zero? mr)) (bit-or 2)
                 (not (zero? mx)) (bit-or 4)
                 (not (zero? my)) (bit-or 8)
                 (not (zero? msx)) (bit-or 16)
                 (not (zero? msy)) (bit-or 32)
                 (not (zero? mshy)) (bit-or 64))]
        (write-string! out (get c "name"))
        (write-varint! out (int (get c "order" 0)) true)
        (write-varint! out (count c-bones) true)
        (doseq [bn c-bones] (write-varint! out (get bone-index bn 0) true))
        (write-varint! out (get bone-index (get c "target") 0) true)
        (write-byte! out f1)
        (when (pos? (bit-and f1 8)) (write-float! out rot))
        (when (pos? (bit-and f1 16)) (write-float! out x))
        (when (pos? (bit-and f1 32)) (write-float! out y))
        (when (pos? (bit-and f1 64)) (write-float! out sx))
        (when (pos? (bit-and f1 128)) (write-float! out sy))
        (write-byte! out f2)
        (when (pos? (bit-and f2 1)) (write-float! out shy))
        (when (pos? (bit-and f2 2)) (write-float! out mr))
        (when (pos? (bit-and f2 4)) (write-float! out mx))
        (when (pos? (bit-and f2 8)) (write-float! out my))
        (when (pos? (bit-and f2 16)) (write-float! out msx))
        (when (pos? (bit-and f2 32)) (write-float! out msy))
        (when (pos? (bit-and f2 64)) (write-float! out mshy))))

    ;; Path constraints
    (write-varint! out (count paths) true)
    (doseq [c paths]
      (let [c-bones (get c "bones" [])
            pm (get position-mode-ordinals (get c "positionMode" "percent") 1)
            sm (get spacing-mode-ordinals (get c "spacingMode" "length") 0)
            rm (get rotate-mode-ordinals (get c "rotateMode" "tangent") 0)
            rot (double (get c "rotation" 0.0))
            flags (cond-> (bit-or (bit-and pm 1)
                                  (bit-shift-left (bit-and sm 3) 1)
                                  (bit-shift-left (bit-and rm 3) 3))
                    (not (zero? rot)) (bit-or 128))]
        (write-string! out (get c "name"))
        (write-varint! out (int (get c "order" 0)) true)
        (write-bool! out (true? (get c "skin")))
        (write-varint! out (count c-bones) true)
        (doseq [bn c-bones] (write-varint! out (get bone-index bn 0) true))
        (write-varint! out (get slot-index (get c "target") 0) true)
        (write-byte! out flags)
        (when (pos? (bit-and flags 128)) (write-float! out rot))
        (write-float! out (double (get c "position" 0.0)))
        (write-float! out (double (get c "spacing" 0.0)))
        (write-float! out (double (get c "mixRotate" 1.0)))
        (write-float! out (double (get c "mixX" 1.0)))
        (write-float! out (double (get c "mixY" (get c "mixX" 1.0))))))

    ;; Physics constraints (Spine 4.2)
    (write-varint! out (count physics-list) true)
    (doseq [c physics-list]
      (let [x (double (get c "x" 0.0))
            y (double (get c "y" 0.0))
            rot (double (get c "rotate" 0.0))
            sx (double (get c "scaleX" 0.0))
            shx (double (get c "shearX" 0.0))
            limit (double (get c "limit" 5000.0))
            fps (max 1 (min 255 (int (Math/round (double (get c "fps" 60.0))))))
            mass (double (get c "mass" 1.0))
            mass-inv (if (zero? mass) 1.0 (/ 1.0 mass))
            mix (double (get c "mix" 1.0))
            f1 (cond-> 0
                 (true? (get c "skin")) (bit-or 1)
                 (not (zero? x)) (bit-or 2)
                 (not (zero? y)) (bit-or 4)
                 (not (zero? rot)) (bit-or 8)
                 (not (zero? sx)) (bit-or 16)
                 (not (zero? shx)) (bit-or 32)
                 (not (== 5000.0 limit)) (bit-or 64)
                 (not (== 1.0 mass-inv)) (bit-or 128))
            f2 (cond-> 0
                 (true? (get c "inertiaGlobal")) (bit-or 1)
                 (true? (get c "strengthGlobal")) (bit-or 2)
                 (true? (get c "dampingGlobal")) (bit-or 4)
                 (true? (get c "massGlobal")) (bit-or 8)
                 (true? (get c "windGlobal")) (bit-or 16)
                 (true? (get c "gravityGlobal")) (bit-or 32)
                 (true? (get c "mixGlobal")) (bit-or 64)
                 (not (== 1.0 mix)) (bit-or 128))]
        (write-string! out (get c "name"))
        (write-varint! out (int (get c "order" 0)) true)
        (write-varint! out (get bone-index (get c "bone") 0) true)
        (write-byte! out f1)
        (when (pos? (bit-and f1 2)) (write-float! out x))
        (when (pos? (bit-and f1 4)) (write-float! out y))
        (when (pos? (bit-and f1 8)) (write-float! out rot))
        (when (pos? (bit-and f1 16)) (write-float! out sx))
        (when (pos? (bit-and f1 32)) (write-float! out shx))
        (when (pos? (bit-and f1 64)) (write-float! out limit))
        (write-byte! out fps)
        (write-float! out (double (get c "inertia" 1.0)))
        (write-float! out (double (get c "strength" 100.0)))
        (write-float! out (double (get c "damping" 1.0)))
        (when (pos? (bit-and f1 128)) (write-float! out mass-inv))
        (write-float! out (double (get c "wind" 0.0)))
        (write-float! out (double (get c "gravity" 0.0)))
        (write-byte! out f2)
        (when (pos? (bit-and f2 128)) (write-float! out mix))))

    ;; Default skin
    (if default-skin
      (write-skin-attachments! out default-skin slot-index index skin-index nonessential)
      (write-varint! out 0 true))

    ;; Named skins
    (write-varint! out (count named-skins) true)
    (doseq [skin named-skins]
      (write-string! out (get skin "name"))
      (let [s-bones (get skin "bones" [])
            s-iks (get skin "ik" [])
            s-tfs (get skin "transform" [])
            s-paths (get skin "path" [])
            s-phys (get skin "physics" [])]
        (write-varint! out (count s-bones) true)
        (doseq [bn s-bones] (write-varint! out (get bone-index bn 0) true))
        (write-varint! out (count s-iks) true)
        (doseq [cn s-iks] (write-varint! out (get ik-index cn 0) true))
        (write-varint! out (count s-tfs) true)
        (doseq [cn s-tfs] (write-varint! out (get transform-index cn 0) true))
        (write-varint! out (count s-paths) true)
        (doseq [cn s-paths] (write-varint! out (get path-index cn 0) true))
        (write-varint! out (count s-phys) true)
        (doseq [cn s-phys] (write-varint! out (get physics-index cn 0) true))
        (write-skin-attachments! out skin slot-index index skin-index nonessential)))

    ;; Events
    (write-varint! out (count event-names) true)
    (doseq [ev-name event-names]
      (let [ev (get events-map ev-name {})]
        (write-string! out ev-name)
        (write-varint! out (int (get ev "int" 0)) false)
        (write-float! out (double (get ev "float" 0.0)))
        (write-string! out (get ev "string" ""))
        (let [audio (get ev "audio")]
          (write-string! out (when-not (string/blank? audio) audio))
          (when-not (string/blank? audio)
            (write-float! out (double (get ev "volume" 1.0)))
            (write-float! out (double (get ev "balance" 0.0)))))))

    ;; Animations
    (let [anim-names (vec (sort (keys animations)))
          indices {:bone-index bone-index :slot-index slot-index :ik-index ik-index
                   :transform-index transform-index :path-index path-index :physics-index physics-index
                   :skin-index skin-index :event-index event-index :events-by-name events-map}]
      (write-varint! out (count anim-names) true)
      (doseq [anim-name anim-names]
        (write-string! out anim-name)
        (write-animation! out (get animations anim-name) indices index)))

    (.flush out)
    (.toByteArray baos)))

;; ---------------------------------------------------------------------------
;; Structural verification decoder matching SkeletonBinary.c
;; ---------------------------------------------------------------------------

(defn- read-ubyte! [^DataInputStream in]
  (.readUnsignedByte in))

(defn- read-varint! [^DataInputStream in optimize-positive]
  (let [b0 (read-ubyte! in)
        v0 (bit-and b0 0x7F)
        val (if (zero? (bit-and b0 0x80))
              v0
              (let [b1 (read-ubyte! in)
                    v1 (bit-or v0 (bit-shift-left (bit-and b1 0x7F) 7))]
                (if (zero? (bit-and b1 0x80))
                  v1
                  (let [b2 (read-ubyte! in)
                        v2 (bit-or v1 (bit-shift-left (bit-and b2 0x7F) 14))]
                    (if (zero? (bit-and b2 0x80))
                      v2
                      (let [b3 (read-ubyte! in)
                            v3 (bit-or v2 (bit-shift-left (bit-and b3 0x7F) 21))]
                        (if (zero? (bit-and b3 0x80))
                          v3
                          (let [b4 (read-ubyte! in)]
                            (bit-or v3 (bit-shift-left (bit-and b4 0x7F) 28))))))))))]
    (if optimize-positive
      val
      (bit-xor (unsigned-bit-shift-right val 1) (- (bit-and val 1))))))

(defn- read-string! [^DataInputStream in]
  (let [len (read-varint! in true)]
    (if (zero? len)
      nil
      (let [bytes (byte-array (dec len))]
        (when (pos? (dec len))
          (.readFully in bytes))
        (String. bytes StandardCharsets/UTF_8)))))

(defn- read-string-ref! [^DataInputStream in strings]
  (let [idx (read-varint! in true)]
    (when (pos? idx)
      (nth strings (dec idx)))))

(defn- read-rgba-hex! [^DataInputStream in]
  (format "%02x%02x%02x%02x" (read-ubyte! in) (read-ubyte! in) (read-ubyte! in) (read-ubyte! in)))

(defn- read-rgb-hex! [^DataInputStream in]
  (format "%02x%02x%02x" (read-ubyte! in) (read-ubyte! in) (read-ubyte! in)))

(defn- read-bool! [^DataInputStream in]
  (not (zero? (read-ubyte! in))))

(defn- read-sequence! [^DataInputStream in]
  {"count" (read-varint! in true)
   "start" (read-varint! in true)
   "digits" (read-varint! in true)
   "setupIndex" (read-varint! in true)})

(defn- read-vertices! [^DataInputStream in weighted]
  (let [vc (read-varint! in true)]
    (if-not weighted
      {:vertex-count vc
       :vertices (mapv (fn [_] (double (.readFloat in))) (range (* 2 vc)))}
      (let [out (transient [])]
        (dotimes [_ vc]
          (let [bone-count (read-varint! in true)]
            (conj! out bone-count)
            (dotimes [_ bone-count]
              (conj! out (read-varint! in true))
              (conj! out (double (.readFloat in)))
              (conj! out (double (.readFloat in)))
              (conj! out (double (.readFloat in))))))
        {:vertex-count vc
         :vertices (persistent! out)}))))

(defn- read-curve! [^DataInputStream in channels]
  (let [curve-type (read-ubyte! in)]
    (cond
      (= curve-type curve-stepped) "stepped"
      (= curve-type curve-bezier)
      (mapv (fn [_] (double (.readFloat in))) (range (* 4 channels)))
      :else nil)))

(defn- read-curve-timeline1! [^DataInputStream in frame-count value-key]
  (let [_bezier-count (read-varint! in true)
        t0 (double (.readFloat in))
        v0 (double (.readFloat in))]
    (loop [i 0
           t t0
           v v0
           acc []]
      (if (= i (dec frame-count))
        (conj acc {"time" t value-key v})
        (let [t2 (double (.readFloat in))
              v2 (double (.readFloat in))
              curve (read-curve! in 1)
              frame (cond-> {"time" t value-key v}
                      curve (assoc "curve" curve))]
          (recur (inc i) t2 v2 (conj acc frame)))))))

(defn- read-curve-timeline2! [^DataInputStream in frame-count k1 k2]
  (let [_bezier-count (read-varint! in true)
        t0 (double (.readFloat in))
        v1 (double (.readFloat in))
        v2 (double (.readFloat in))]
    (loop [i 0
           t t0
           a v1
           b v2
           acc []]
      (if (= i (dec frame-count))
        (conj acc {"time" t k1 a k2 b})
        (let [t2 (double (.readFloat in))
              a2 (double (.readFloat in))
              b2 (double (.readFloat in))
              curve (read-curve! in 2)
              frame (cond-> {"time" t k1 a k2 b}
                      curve (assoc "curve" curve))]
          (recur (inc i) t2 a2 b2 (conj acc frame)))))))

(defn- read-attachment!
  [^DataInputStream in att-name strings slot-names nonessential]
  (let [flags (read-ubyte! in)
        type-ord (bit-and flags 0x7)
        explicit-name (when (pos? (bit-and flags 8)) (read-string-ref! in strings))
        resolved-name (or explicit-name att-name)]
    (case type-ord
      0 ;; region
      (let [path (when (pos? (bit-and flags 16)) (read-string-ref! in strings))
            color (when (pos? (bit-and flags 32)) (read-rgba-hex! in))
            seq-map (when (pos? (bit-and flags 64)) (read-sequence! in))
            rot (if (pos? (bit-and flags 128)) (double (.readFloat in)) 0.0)
            x (double (.readFloat in))
            y (double (.readFloat in))
            sx (double (.readFloat in))
            sy (double (.readFloat in))
            w (double (.readFloat in))
            h (double (.readFloat in))]
        (cond-> {"type" "region"
                 "x" x "y" y
                 "rotation" rot
                 "scaleX" sx "scaleY" sy
                 "width" w "height" h}
          (and explicit-name (not= explicit-name att-name)) (assoc "name" explicit-name)
          (and path (not= path resolved-name)) (assoc "path" path)
          color (assoc "color" color)
          seq-map (assoc "sequence" seq-map)))

      1 ;; boundingbox
      (let [weighted (pos? (bit-and flags 16))
            {:keys [vertex-count vertices]} (read-vertices! in weighted)
            color (when nonessential (read-rgba-hex! in))]
        (cond-> {"type" "boundingbox"
                 "vertexCount" vertex-count
                 "vertices" vertices}
          (and explicit-name (not= explicit-name att-name)) (assoc "name" explicit-name)
          color (assoc "color" color)))

      2 ;; mesh
      (let [path (when (pos? (bit-and flags 16)) (read-string-ref! in strings))
            color (when (pos? (bit-and flags 32)) (read-rgba-hex! in))
            seq-map (when (pos? (bit-and flags 64)) (read-sequence! in))
            weighted (pos? (bit-and flags 128))
            hull-len (read-varint! in true)
            {:keys [vertex-count vertices]} (read-vertices! in weighted)
            verts-len (* 2 vertex-count)
            uvs (mapv (fn [_] (double (.readFloat in))) (range verts-len))
            tri-count (max 0 (* 3 (- verts-len hull-len 2)))
            triangles (mapv (fn [_] (read-varint! in true)) (range tri-count))
            [edges w h] (if nonessential
                          (let [ec (read-varint! in true)
                                es (mapv (fn [_] (read-varint! in true)) (range ec))
                                mw (double (.readFloat in))
                                mh (double (.readFloat in))]
                            [es mw mh])
                          [nil nil nil])]
        (cond-> {"type" "mesh"
                 "hull" hull-len
                 "uvs" uvs
                 "vertices" vertices
                 "triangles" triangles}
          (and explicit-name (not= explicit-name att-name)) (assoc "name" explicit-name)
          (and path (not= path resolved-name)) (assoc "path" path)
          color (assoc "color" color)
          seq-map (assoc "sequence" seq-map)
          (seq edges) (assoc "edges" edges)
          (some? w) (assoc "width" w)
          (some? h) (assoc "height" h)))

      3 ;; linkedmesh
      (let [path (when (pos? (bit-and flags 16)) (read-string-ref! in strings))
            color (when (pos? (bit-and flags 32)) (read-rgba-hex! in))
            seq-map (when (pos? (bit-and flags 64)) (read-sequence! in))
            inherit-timelines (pos? (bit-and flags 128))
            skin-idx (read-varint! in true)
            parent (read-string-ref! in strings)
            [w h] (if nonessential
                    [(double (.readFloat in)) (double (.readFloat in))]
                    [nil nil])]
        (cond-> {"type" "linkedmesh"
                 "parent" parent
                 "timelines" inherit-timelines
                 ::skin-index skin-idx}
          (and explicit-name (not= explicit-name att-name)) (assoc "name" explicit-name)
          (and path (not= path resolved-name)) (assoc "path" path)
          color (assoc "color" color)
          seq-map (assoc "sequence" seq-map)
          (some? w) (assoc "width" w)
          (some? h) (assoc "height" h)))

      4 ;; path
      (let [closed (pos? (bit-and flags 16))
            const-speed (pos? (bit-and flags 32))
            weighted (pos? (bit-and flags 64))
            {:keys [vertex-count vertices]} (read-vertices! in weighted)
            lengths-len (quot (* 2 vertex-count) 6)
            lengths (mapv (fn [_] (double (.readFloat in))) (range lengths-len))
            color (when nonessential (read-rgba-hex! in))]
        (cond-> {"type" "path"
                 "closed" closed
                 "constantSpeed" const-speed
                 "vertexCount" vertex-count
                 "vertices" vertices
                 "lengths" lengths}
          (and explicit-name (not= explicit-name att-name)) (assoc "name" explicit-name)
          color (assoc "color" color)))

      5 ;; point
      (let [rot (double (.readFloat in))
            x (double (.readFloat in))
            y (double (.readFloat in))
            color (when nonessential (read-rgba-hex! in))]
        (cond-> {"type" "point"
                 "rotation" rot
                 "x" x "y" y}
          (and explicit-name (not= explicit-name att-name)) (assoc "name" explicit-name)
          color (assoc "color" color)))

      6 ;; clipping
      (let [end-idx (read-varint! in true)
            weighted (pos? (bit-and flags 16))
            {:keys [vertex-count vertices]} (read-vertices! in weighted)
            color (when nonessential (read-rgba-hex! in))
            end-slot (get slot-names end-idx)]
        (cond-> {"type" "clipping"
                 "vertexCount" vertex-count
                 "vertices" vertices}
          end-slot (assoc "end" end-slot)
          (and explicit-name (not= explicit-name att-name)) (assoc "name" explicit-name)
          color (assoc "color" color)))

      (throw (ex-info "Unsupported Spine binary attachment type." {:type type-ord :attachment att-name})))))

(defn- read-skin-attachments! [^DataInputStream in slot-count strings slot-names nonessential]
  (reduce (fn [acc _]
            (let [slot-idx (read-varint! in true)
                  slot-name (get slot-names slot-idx (str "slot_" slot-idx))
                  att-count (read-varint! in true)
                  att-map (reduce (fn [m _]
                                    (let [att-name (read-string-ref! in strings)
                                          att (read-attachment! in att-name strings slot-names nonessential)]
                                      (assoc m att-name att)))
                                  {} (range att-count))]
              (assoc acc slot-name att-map)))
          {} (range slot-count)))

(defn- resolve-linked-mesh-skins [skins]
  (let [skin-names (mapv #(get % "name") skins)]
    (mapv (fn [skin]
            (update skin "attachments"
                    (fn [slot-map]
                      (into {}
                            (map (fn [[slot-name att-map]]
                                   [slot-name
                                    (into {}
                                          (map (fn [[att-name att]]
                                                 (if-let [s-idx (::skin-index att)]
                                                   [att-name (-> (dissoc att ::skin-index)
                                                                 (assoc "skin" (get skin-names s-idx "default")))]
                                                   [att-name att])))
                                          att-map)]))
                            slot-map))))
          skins)))

(defn- read-animation!
  [^DataInputStream in {:keys [strings bone-names slot-names ik-names tf-names path-names phys-names skin-names event-names events-by-name]}]
  (let [_num-timelines (read-varint! in true)
        ;; 1. Slot timelines
        slot-tl-count (read-varint! in true)
        slots-map
        (reduce
          (fn [acc _]
            (let [s-idx (read-varint! in true)
                  s-name (get slot-names s-idx (str "slot_" s-idx))
                  prop-count (read-varint! in true)
                  props
                  (reduce
                    (fn [pacc _]
                      (let [t-type (read-ubyte! in)
                            n (read-varint! in true)]
                        (cond
                          (= t-type slot-attachment)
                          (assoc pacc "attachment"
                                 (mapv (fn [_]
                                         (let [t (double (.readFloat in))
                                               nm (read-string-ref! in strings)]
                                           {"time" t "name" nm}))
                                       (range n)))

                          (= t-type slot-rgba)
                          (let [_bz (read-varint! in true)
                                t0 (double (.readFloat in))
                                c0 (read-rgba-hex! in)]
                            (assoc pacc "rgba"
                                   (loop [i 0 t t0 c c0 frames []]
                                     (if (= i (dec n))
                                       (conj frames {"time" t "color" c})
                                       (let [t2 (double (.readFloat in))
                                             c2 (read-rgba-hex! in)
                                             curve (read-curve! in 4)]
                                         (recur (inc i) t2 c2 (conj frames (cond-> {"time" t "color" c} curve (assoc "curve" curve)))))))))

                          (= t-type slot-rgb)
                          (let [_bz (read-varint! in true)
                                t0 (double (.readFloat in))
                                c0 (read-rgb-hex! in)]
                            (assoc pacc "rgb"
                                   (loop [i 0 t t0 c c0 frames []]
                                     (if (= i (dec n))
                                       (conj frames {"time" t "color" c})
                                       (let [t2 (double (.readFloat in))
                                             c2 (read-rgb-hex! in)
                                             curve (read-curve! in 3)]
                                         (recur (inc i) t2 c2 (conj frames (cond-> {"time" t "color" c} curve (assoc "curve" curve)))))))))

                          (= t-type slot-rgba2)
                          (let [_bz (read-varint! in true)
                                t0 (double (.readFloat in))
                                l0 (read-rgba-hex! in)
                                d0 (read-rgb-hex! in)]
                            (assoc pacc "rgba2"
                                   (loop [i 0 t t0 l l0 d d0 frames []]
                                     (if (= i (dec n))
                                       (conj frames {"time" t "light" l "dark" d})
                                       (let [t2 (double (.readFloat in))
                                             l2 (read-rgba-hex! in)
                                             d2 (read-rgb-hex! in)
                                             curve (read-curve! in 7)]
                                         (recur (inc i) t2 l2 d2 (conj frames (cond-> {"time" t "light" l "dark" d} curve (assoc "curve" curve)))))))))

                          (= t-type slot-rgb2)
                          (let [_bz (read-varint! in true)
                                t0 (double (.readFloat in))
                                l0 (read-rgb-hex! in)
                                d0 (read-rgb-hex! in)]
                            (assoc pacc "rgb2"
                                   (loop [i 0 t t0 l l0 d d0 frames []]
                                     (if (= i (dec n))
                                       (conj frames {"time" t "light" l "dark" d})
                                       (let [t2 (double (.readFloat in))
                                             l2 (read-rgb-hex! in)
                                             d2 (read-rgb-hex! in)
                                             curve (read-curve! in 6)]
                                         (recur (inc i) t2 l2 d2 (conj frames (cond-> {"time" t "light" l "dark" d} curve (assoc "curve" curve)))))))))

                          (= t-type slot-alpha)
                          (let [_bz (read-varint! in true)
                                t0 (double (.readFloat in))
                                a0 (/ (double (read-ubyte! in)) 255.0)]
                            (assoc pacc "alpha"
                                   (loop [i 0 t t0 a a0 frames []]
                                     (if (= i (dec n))
                                       (conj frames {"time" t "value" a})
                                       (let [t2 (double (.readFloat in))
                                             a2 (/ (double (read-ubyte! in)) 255.0)
                                             curve (read-curve! in 1)]
                                         (recur (inc i) t2 a2 (conj frames (cond-> {"time" t "value" a} curve (assoc "curve" curve)))))))))

                          :else
                          (throw (ex-info "Unsupported slot timeline type in .skel." {:type t-type})))))
                    {} (range prop-count))]
              (assoc acc s-name props)))
          {} (range slot-tl-count))

        ;; 2. Bone timelines
        bone-tl-count (read-varint! in true)
        bones-map
        (reduce
          (fn [acc _]
            (let [b-idx (read-varint! in true)
                  b-name (get bone-names b-idx (str "bone_" b-idx))
                  prop-count (read-varint! in true)
                  props
                  (reduce
                    (fn [pacc _]
                      (let [t-type (read-ubyte! in)
                            n (read-varint! in true)]
                        (cond
                          (= t-type bone-inherit)
                          (assoc pacc "inherit"
                                 (mapv (fn [_]
                                         {"time" (double (.readFloat in))
                                          "inherit" (get ordinal->inherit (read-ubyte! in) "normal")})
                                       (range n)))

                          (= t-type bone-rotate) (assoc pacc "rotate" (read-curve-timeline1! in n "value"))
                          (= t-type bone-translate) (assoc pacc "translate" (read-curve-timeline2! in n "x" "y"))
                          (= t-type bone-translatex) (assoc pacc "translatex" (read-curve-timeline1! in n "value"))
                          (= t-type bone-translatey) (assoc pacc "translatey" (read-curve-timeline1! in n "value"))
                          (= t-type bone-scale) (assoc pacc "scale" (read-curve-timeline2! in n "x" "y"))
                          (= t-type bone-scalex) (assoc pacc "scalex" (read-curve-timeline1! in n "value"))
                          (= t-type bone-scaley) (assoc pacc "scaley" (read-curve-timeline1! in n "value"))
                          (= t-type bone-shear) (assoc pacc "shear" (read-curve-timeline2! in n "x" "y"))
                          (= t-type bone-shearx) (assoc pacc "shearx" (read-curve-timeline1! in n "value"))
                          (= t-type bone-sheary) (assoc pacc "sheary" (read-curve-timeline1! in n "value"))
                          :else (throw (ex-info "Unsupported bone timeline type in .skel." {:type t-type})))))
                    {} (range prop-count))]
              (assoc acc b-name props)))
          {} (range bone-tl-count))

        ;; 3. IK constraint timelines
        ik-tl-count (read-varint! in true)
        ik-map
        (reduce
          (fn [acc _]
            (let [idx (read-varint! in true)
                  c-name (get ik-names idx (str "ik_" idx))
                  n (read-varint! in true)
                  _bz (read-varint! in true)
                  read-ik! (fn []
                             (let [flags (read-ubyte! in)
                                   t (double (.readFloat in))
                                   mix (if (pos? (bit-and flags 1))
                                         (if (pos? (bit-and flags 2)) (double (.readFloat in)) 1.0)
                                         0.0)
                                   soft (if (pos? (bit-and flags 4)) (double (.readFloat in)) 0.0)]
                               {:flags flags
                                :frame {"time" t
                                        "mix" mix
                                        "softness" soft
                                        "bendPositive" (pos? (bit-and flags 8))
                                        "compress" (pos? (bit-and flags 16))
                                        "stretch" (pos? (bit-and flags 32))}}))
                  first-f (read-ik!)
                  frames (loop [i 0
                                curr (:frame first-f)
                                out []]
                           (if (= i (dec n))
                             (conj out curr)
                             (let [{:keys [flags frame]} (read-ik!)
                                   curve (cond
                                           (pos? (bit-and flags 64)) "stepped"
                                           (pos? (bit-and flags 128))
                                           (mapv (fn [_] (double (.readFloat in))) (range 8))
                                           :else nil)]
                               (recur (inc i) frame (conj out (cond-> curr curve (assoc "curve" curve)))))))]
              (assoc acc c-name frames)))
          {} (range ik-tl-count))

        ;; 4. Transform constraint timelines
        tf-tl-count (read-varint! in true)
        tf-map
        (reduce
          (fn [acc _]
            (let [idx (read-varint! in true)
                  c-name (get tf-names idx (str "transform_" idx))
                  n (read-varint! in true)
                  _bz (read-varint! in true)
                  read-tf! (fn []
                             {"time" (double (.readFloat in))
                              "mixRotate" (double (.readFloat in))
                              "mixX" (double (.readFloat in))
                              "mixY" (double (.readFloat in))
                              "mixScaleX" (double (.readFloat in))
                              "mixScaleY" (double (.readFloat in))
                              "mixShearY" (double (.readFloat in))})
                  f0 (read-tf!)
                  frames (loop [i 0 curr f0 out []]
                           (if (= i (dec n))
                             (conj out curr)
                             (let [nxt (read-tf!)
                                   curve (read-curve! in 6)]
                               (recur (inc i) nxt (conj out (cond-> curr curve (assoc "curve" curve)))))))]
              (assoc acc c-name frames)))
          {} (range tf-tl-count))

        ;; 5. Path constraint timelines
        path-tl-count (read-varint! in true)
        path-map
        (reduce
          (fn [acc _]
            (let [idx (read-varint! in true)
                  c-name (get path-names idx (str "path_" idx))
                  prop-count (read-varint! in true)
                  props
                  (reduce
                    (fn [pacc _]
                      (let [t-type (read-ubyte! in)
                            n (read-varint! in true)]
                        (cond
                          (= t-type path-position) (assoc pacc "position" (read-curve-timeline1! in n "value"))
                          (= t-type path-spacing) (assoc pacc "spacing" (read-curve-timeline1! in n "value"))
                          (= t-type path-mix)
                          (let [_bz (read-varint! in true)
                                read-pm! (fn []
                                           {"time" (double (.readFloat in))
                                            "mixRotate" (double (.readFloat in))
                                            "mixX" (double (.readFloat in))
                                            "mixY" (double (.readFloat in))})
                                f0 (read-pm!)]
                            (assoc pacc "mix"
                                   (loop [i 0 curr f0 out []]
                                     (if (= i (dec n))
                                       (conj out curr)
                                       (let [nxt (read-pm!)
                                             curve (read-curve! in 3)]
                                         (recur (inc i) nxt (conj out (cond-> curr curve (assoc "curve" curve)))))))))
                          :else (throw (ex-info "Unsupported path timeline type in .skel." {:type t-type})))))
                    {} (range prop-count))]
              (assoc acc c-name props)))
          {} (range path-tl-count))

        ;; 6. Physics constraint timelines
        phys-tl-count (read-varint! in true)
        phys-map
        (reduce
          (fn [acc _]
            (let [idx (dec (read-varint! in true))
                  c-name (if (neg? idx) "" (get phys-names idx (str "physics_" idx)))
                  prop-count (read-varint! in true)
                  props
                  (reduce
                    (fn [pacc _]
                      (let [t-type (read-ubyte! in)
                            n (read-varint! in true)]
                        (if (= t-type physics-reset)
                          (assoc pacc "reset" (mapv (fn [_] {"time" (double (.readFloat in))}) (range n)))
                          (let [prop-name (condp = t-type
                                            physics-inertia "inertia"
                                            physics-strength "strength"
                                            physics-damping "damping"
                                            physics-mass "mass"
                                            physics-wind "wind"
                                            physics-gravity "gravity"
                                            physics-mix "mix"
                                            (throw (ex-info "Unsupported physics timeline type in .skel." {:type t-type})))]
                            (assoc pacc prop-name (read-curve-timeline1! in n "value"))))))
                    {} (range prop-count))]
              (assoc acc c-name props)))
          {} (range phys-tl-count))

        ;; 7. Attachment timelines (deform + sequence)
        att-skin-count (read-varint! in true)
        attachments-map
        (reduce
          (fn [acc _]
            (let [sk-idx (read-varint! in true)
                  sk-name (get skin-names sk-idx "default")
                  sl-count (read-varint! in true)]
              (reduce
                (fn [acc2 _]
                  (let [sl-idx (read-varint! in true)
                        sl-name (get slot-names sl-idx (str "slot_" sl-idx))
                        a-count (read-varint! in true)]
                    (reduce
                      (fn [acc3 _]
                        (let [att-name (read-string-ref! in strings)
                              t-type (read-ubyte! in)
                              n (read-varint! in true)]
                          (cond
                            (= t-type attachment-deform)
                            (let [_bz (read-varint! in true)
                                  t0 (double (.readFloat in))
                                  frames
                                  (loop [i 0 t t0 out []]
                                    (let [end-count (read-varint! in true)
                                          [off verts] (if (zero? end-count)
                                                        [0 nil]
                                                        (let [start (read-varint! in true)
                                                              vs (mapv (fn [_] (double (.readFloat in))) (range end-count))]
                                                          [start vs]))
                                          base (cond-> {"time" t}
                                                 (pos? off) (assoc "offset" off)
                                                 verts (assoc "vertices" verts))]
                                      (if (= i (dec n))
                                        (conj out base)
                                        (let [t2 (double (.readFloat in))
                                              curve (read-curve! in 1)]
                                          (recur (inc i) t2 (conj out (cond-> base curve (assoc "curve" curve))))))))]
                              (assoc-in acc3 [sk-name sl-name att-name "deform"] frames))

                            (= t-type attachment-sequence)
                            (let [frames (mapv (fn [_]
                                                 (let [t (double (.readFloat in))
                                                       packed (.readInt in)
                                                       mode (get ordinal->sequence-mode (bit-and packed 0xF) "hold")
                                                       idx (bit-shift-right packed 4)
                                                       delay (double (.readFloat in))]
                                                   {"time" t "mode" mode "index" idx "delay" delay}))
                                               (range n))]
                              (assoc-in acc3 [sk-name sl-name att-name "sequence"] frames))

                            :else
                            (throw (ex-info "Unsupported attachment timeline type in .skel." {:type t-type})))))
                      acc2 (range a-count))))
                acc (range sl-count))))
          {} (range att-skin-count))

        ;; 8. Draw order timeline
        draw-order-count (read-varint! in true)
        draw-order
        (when (pos? draw-order-count)
          (mapv (fn [_]
                  (let [t (double (.readFloat in))
                        off-count (read-varint! in true)
                        offsets (mapv (fn [_]
                                        (let [s-idx (read-varint! in true)
                                              delta (unchecked-int (read-varint! in true))]
                                          {"slot" (get slot-names s-idx (str "slot_" s-idx))
                                           "offset" delta}))
                                      (range off-count))]
                    (cond-> {"time" t}
                      (pos? (count offsets)) (assoc "offsets" offsets))))
                (range draw-order-count)))

        ;; 9. Event timeline
        ev-count (read-varint! in true)
        events
        (when (pos? ev-count)
          (mapv (fn [_]
                  (let [t (double (.readFloat in))
                        ev-idx (read-varint! in true)
                        ev-name (get event-names ev-idx (str "event_" ev-idx))
                        ev-def (get events-by-name ev-name {})
                        int-val (read-varint! in false)
                        float-val (double (.readFloat in))
                        str-val (read-string! in)
                        has-audio (some? (get ev-def "audio"))
                        vol (when has-audio (double (.readFloat in)))
                        bal (when has-audio (double (.readFloat in)))]
                    (cond-> {"time" t
                             "name" ev-name
                             "int" int-val
                             "float" float-val
                             "string" (if (some? str-val) str-val (get ev-def "string" ""))}
                      has-audio (assoc "volume" vol "balance" bal))))
                (range ev-count)))]
    (cond-> {}
      (pos? (count slots-map)) (assoc "slots" slots-map)
      (pos? (count bones-map)) (assoc "bones" bones-map)
      (pos? (count ik-map)) (assoc "ik" ik-map)
      (pos? (count tf-map)) (assoc "transform" tf-map)
      (pos? (count path-map)) (assoc "path" path-map)
      (pos? (count phys-map)) (assoc "physics" phys-map)
      (pos? (count attachments-map)) (assoc "attachments" attachments-map)
      draw-order (assoc "drawOrder" draw-order)
      events (assoc "events" events))))

(defn decode-skel
  "Decode a Spine 4.2 binary (.skel) byte array into a complete Spine 4.2
  JSON-compatible Clojure map (skeleton, bones, slots, ik, transform, path,
  physics, skins, events, animations)."
  [^bytes payload]
  (let [in (DataInputStream. (ByteArrayInputStream. payload))
        low-hash (.readInt in)
        high-hash (.readInt in)
        version (read-string! in)
        _ (when-not (and (string? version) (string/starts-with? version "4.2"))
            (throw (ex-info "Unsupported .skel binary version (only Spine 4.2 binary skeletons are supported)."
                            {:version version})))
        x (double (.readFloat in))
        y (double (.readFloat in))
        width (double (.readFloat in))
        height (double (.readFloat in))
        ref-scale (double (.readFloat in))
        nonessential (read-bool! in)
        [fps images-path audio-path] (if nonessential
                                       [(double (.readFloat in))
                                        (or (read-string! in) "")
                                        (or (read-string! in) "")]
                                       [30.0 "" ""])
        str-count (read-varint! in true)
        strings (mapv (fn [_] (read-string! in)) (range str-count))

        ;; Bones
        bone-count (read-varint! in true)
        bones (loop [i 0 acc []]
                (if (>= i bone-count)
                  acc
                  (let [nm (read-string! in)
                        parent-idx (when (pos? i) (read-varint! in true))
                        parent-name (when (some? parent-idx) (get (nth acc parent-idx) "name"))
                        rot (double (.readFloat in))
                        bx (double (.readFloat in))
                        by (double (.readFloat in))
                        sx (double (.readFloat in))
                        sy (double (.readFloat in))
                        shx (double (.readFloat in))
                        shy (double (.readFloat in))
                        length (double (.readFloat in))
                        inherit (get ordinal->inherit (read-varint! in true) "normal")
                        skin-req (read-bool! in)
                        color (when nonessential
                                (let [c (read-rgba-hex! in)
                                      _icon (read-string! in)
                                      _vis (read-bool! in)]
                                  c))
                        bone (cond-> {"name" nm
                                      "length" length
                                      "x" bx "y" by
                                      "rotation" rot
                                      "scaleX" sx "scaleY" sy
                                      "shearX" shx "shearY" shy}
                               parent-name (assoc "parent" parent-name)
                               (not= "normal" inherit) (assoc "inherit" inherit)
                               skin-req (assoc "skin" true)
                               color (assoc "color" color))]
                    (recur (inc i) (conj acc bone)))))
        bone-names (mapv #(get % "name") bones)

        ;; Slots
        slot-count (read-varint! in true)
        slots (mapv (fn [_]
                      (let [nm (read-string! in)
                            bone-idx (read-varint! in true)
                            color (read-rgba-hex! in)
                            da (read-ubyte! in) dr (read-ubyte! in) dg (read-ubyte! in) db (read-ubyte! in)
                            dark (when-not (and (= 255 da) (= 255 dr) (= 255 dg) (= 255 db))
                                   (format "%02x%02x%02x" dr dg db))
                            att (read-string-ref! in strings)
                            blend (get ordinal->blend (read-varint! in true) "normal")
                            _ (when nonessential (read-bool! in))]
                        (cond-> {"name" nm
                                 "bone" (get bone-names bone-idx (first bone-names))
                                 "color" color
                                 "blend" blend}
                          dark (assoc "dark" dark)
                          att (assoc "attachment" att))))
                    (range slot-count))
        slot-names (mapv #(get % "name") slots)

        ;; IK constraints
        ik-count (read-varint! in true)
        iks (mapv (fn [_]
                    (let [nm (read-string! in)
                          order (read-varint! in true)
                          bc (read-varint! in true)
                          c-bones (mapv (fn [_] (get bone-names (read-varint! in true))) (range bc))
                          target (get bone-names (read-varint! in true))
                          flags (read-ubyte! in)
                          skin-req (pos? (bit-and flags 1))
                          bend-pos (pos? (bit-and flags 2))
                          compress (pos? (bit-and flags 4))
                          stretch (pos? (bit-and flags 8))
                          uniform (pos? (bit-and flags 16))
                          mix (if (pos? (bit-and flags 32))
                                (if (pos? (bit-and flags 64)) (double (.readFloat in)) 1.0)
                                0.0)
                          softness (if (pos? (bit-and flags 128)) (double (.readFloat in)) 0.0)]
                      (cond-> {"name" nm
                               "order" order
                               "bones" c-bones
                               "target" target
                               "bendPositive" bend-pos
                               "mix" mix
                               "softness" softness}
                        skin-req (assoc "skin" true)
                        compress (assoc "compress" true)
                        stretch (assoc "stretch" true)
                        uniform (assoc "uniform" true))))
                  (range ik-count))
        ik-names (mapv #(get % "name") iks)

        ;; Transform constraints
        tf-count (read-varint! in true)
        transforms (mapv (fn [_]
                           (let [nm (read-string! in)
                                 order (read-varint! in true)
                                 bc (read-varint! in true)
                                 c-bones (mapv (fn [_] (get bone-names (read-varint! in true))) (range bc))
                                 target (get bone-names (read-varint! in true))
                                 f1 (read-ubyte! in)
                                 skin-req (pos? (bit-and f1 1))
                                 local (pos? (bit-and f1 2))
                                 relative (pos? (bit-and f1 4))
                                 rot (if (pos? (bit-and f1 8)) (double (.readFloat in)) 0.0)
                                 tx (if (pos? (bit-and f1 16)) (double (.readFloat in)) 0.0)
                                 ty (if (pos? (bit-and f1 32)) (double (.readFloat in)) 0.0)
                                 sx (if (pos? (bit-and f1 64)) (double (.readFloat in)) 0.0)
                                 sy (if (pos? (bit-and f1 128)) (double (.readFloat in)) 0.0)
                                 f2 (read-ubyte! in)
                                 shy (if (pos? (bit-and f2 1)) (double (.readFloat in)) 0.0)
                                 mr (if (pos? (bit-and f2 2)) (double (.readFloat in)) 0.0)
                                 mx (if (pos? (bit-and f2 4)) (double (.readFloat in)) 0.0)
                                 my (if (pos? (bit-and f2 8)) (double (.readFloat in)) 0.0)
                                 msx (if (pos? (bit-and f2 16)) (double (.readFloat in)) 0.0)
                                 msy (if (pos? (bit-and f2 32)) (double (.readFloat in)) 0.0)
                                 mshy (if (pos? (bit-and f2 64)) (double (.readFloat in)) 0.0)]
                             (cond-> {"name" nm
                                      "order" order
                                      "bones" c-bones
                                      "target" target
                                      "rotation" rot
                                      "x" tx "y" ty
                                      "scaleX" sx "scaleY" sy
                                      "shearY" shy
                                      "mixRotate" mr
                                      "mixX" mx "mixY" my
                                      "mixScaleX" msx "mixScaleY" msy
                                      "mixShearY" mshy}
                               skin-req (assoc "skin" true)
                               local (assoc "local" true)
                               relative (assoc "relative" true))))
                         (range tf-count))
        tf-names (mapv #(get % "name") transforms)

        ;; Path constraints
        path-count (read-varint! in true)
        paths (mapv (fn [_]
                      (let [nm (read-string! in)
                            order (read-varint! in true)
                            skin-req (read-bool! in)
                            bc (read-varint! in true)
                            c-bones (mapv (fn [_] (get bone-names (read-varint! in true))) (range bc))
                            target (get slot-names (read-varint! in true))
                            flags (read-ubyte! in)
                            pm (get ordinal->position-mode (bit-and flags 1) "percent")
                            sm (get ordinal->spacing-mode (bit-and (unsigned-bit-shift-right flags 1) 3) "length")
                            rm (get ordinal->rotate-mode (bit-and (unsigned-bit-shift-right flags 3) 3) "tangent")
                            rot (if (pos? (bit-and flags 128)) (double (.readFloat in)) 0.0)
                            pos-val (double (.readFloat in))
                            sp-val (double (.readFloat in))
                            mr (double (.readFloat in))
                            mx (double (.readFloat in))
                            my (double (.readFloat in))]
                        (cond-> {"name" nm
                                 "order" order
                                 "bones" c-bones
                                 "target" target
                                 "positionMode" pm
                                 "spacingMode" sm
                                 "rotateMode" rm
                                 "rotation" rot
                                 "position" pos-val
                                 "spacing" sp-val
                                 "mixRotate" mr
                                 "mixX" mx
                                 "mixY" my}
                          skin-req (assoc "skin" true))))
                    (range path-count))
        path-names (mapv #(get % "name") paths)

        ;; Physics constraints
        phys-count (read-varint! in true)
        physics-list (mapv (fn [_]
                             (let [nm (read-string! in)
                                   order (read-varint! in true)
                                   bone-name (get bone-names (read-varint! in true))
                                   f1 (read-ubyte! in)
                                   skin-req (pos? (bit-and f1 1))
                                   px (if (pos? (bit-and f1 2)) (double (.readFloat in)) 0.0)
                                   py (if (pos? (bit-and f1 4)) (double (.readFloat in)) 0.0)
                                   rot (if (pos? (bit-and f1 8)) (double (.readFloat in)) 0.0)
                                   sx (if (pos? (bit-and f1 16)) (double (.readFloat in)) 0.0)
                                   shx (if (pos? (bit-and f1 32)) (double (.readFloat in)) 0.0)
                                   limit (if (pos? (bit-and f1 64)) (double (.readFloat in)) 5000.0)
                                   step-fps (double (max 1 (read-ubyte! in)))
                                   inertia (double (.readFloat in))
                                   strength (double (.readFloat in))
                                   damping (double (.readFloat in))
                                   mass-inv (if (pos? (bit-and f1 128)) (double (.readFloat in)) 1.0)
                                   mass (if (zero? mass-inv) 1.0 (/ 1.0 mass-inv))
                                   wind (double (.readFloat in))
                                   gravity (double (.readFloat in))
                                   f2 (read-ubyte! in)
                                   mix (if (pos? (bit-and f2 128)) (double (.readFloat in)) 1.0)]
                               (cond-> {"name" nm
                                        "order" order
                                        "bone" bone-name
                                        "x" px "y" py
                                        "rotate" rot
                                        "scaleX" sx "shearX" shx
                                        "limit" limit
                                        "fps" step-fps
                                        "inertia" inertia
                                        "strength" strength
                                        "damping" damping
                                        "mass" mass
                                        "wind" wind
                                        "gravity" gravity
                                        "mix" mix}
                                 skin-req (assoc "skin" true)
                                 (pos? (bit-and f2 1)) (assoc "inertiaGlobal" true)
                                 (pos? (bit-and f2 2)) (assoc "strengthGlobal" true)
                                 (pos? (bit-and f2 4)) (assoc "dampingGlobal" true)
                                 (pos? (bit-and f2 8)) (assoc "massGlobal" true)
                                 (pos? (bit-and f2 16)) (assoc "windGlobal" true)
                                 (pos? (bit-and f2 32)) (assoc "gravityGlobal" true)
                                 (pos? (bit-and f2 64)) (assoc "mixGlobal" true))))
                           (range phys-count))
        phys-names (mapv #(get % "name") physics-list)

        ;; Default skin
        default-slot-count (read-varint! in true)
        default-skin (when (pos? default-slot-count)
                       {"name" "default"
                        "attachments" (read-skin-attachments! in default-slot-count strings slot-names nonessential)})

        ;; Named skins
        named-skin-count (read-varint! in true)
        named-skins (mapv (fn [_]
                            (let [nm (read-string! in)
                                  _ (when nonessential (read-rgba-hex! in))
                                  sb (mapv (fn [_] (get bone-names (read-varint! in true))) (range (read-varint! in true)))
                                  sik (mapv (fn [_] (get ik-names (read-varint! in true))) (range (read-varint! in true)))
                                  stf (mapv (fn [_] (get tf-names (read-varint! in true))) (range (read-varint! in true)))
                                  spath (mapv (fn [_] (get path-names (read-varint! in true))) (range (read-varint! in true)))
                                  sphys (mapv (fn [_] (get phys-names (read-varint! in true))) (range (read-varint! in true)))
                                  sc (read-varint! in true)
                                  atts (read-skin-attachments! in sc strings slot-names nonessential)]
                              (cond-> {"name" nm "attachments" atts}
                                (pos? (count sb)) (assoc "bones" sb)
                                (pos? (count sik)) (assoc "ik" sik)
                                (pos? (count stf)) (assoc "transform" stf)
                                (pos? (count spath)) (assoc "path" spath)
                                (pos? (count sphys)) (assoc "physics" sphys))))
                          (range named-skin-count))
        raw-skins (cond-> []
                    default-skin (conj default-skin)
                    true (into named-skins))
        skins (if (pos? (count raw-skins))
                (resolve-linked-mesh-skins raw-skins)
                [{"name" "default" "attachments" {}}])
        skin-names (mapv #(get % "name") raw-skins)

        ;; Events
        ev-count (read-varint! in true)
        events-vec (mapv (fn [_]
                           (let [nm (read-string! in)
                                 iv (read-varint! in false)
                                 fv (double (.readFloat in))
                                 sv (or (read-string! in) "")
                                 audio (read-string! in)
                                 [vol bal] (if (some? audio)
                                             [(double (.readFloat in)) (double (.readFloat in))]
                                             [nil nil])]
                             [nm (cond-> {"int" iv "float" fv "string" sv}
                                   (some? audio) (assoc "audio" audio "volume" vol "balance" bal))]))
                         (range ev-count))
        event-names (mapv first events-vec)
        events-map (into {} events-vec)

        ;; Animations
        anim-count (read-varint! in true)
        anim-ctx {:strings strings :bone-names bone-names :slot-names slot-names
                  :ik-names ik-names :tf-names tf-names :path-names path-names
                  :phys-names phys-names :skin-names skin-names
                  :event-names event-names :events-by-name events-map}
        animations (into {}
                         (map (fn [_]
                                (let [anim-name (read-string! in)]
                                  [anim-name (read-animation! in anim-ctx)])))
                         (range anim-count))]
    (cond-> {"skeleton" {"hash" (format "%x%x" high-hash low-hash)
                         "spine" version
                         "x" x "y" y
                         "width" width "height" height
                         "referenceScale" ref-scale
                         "fps" fps
                         "images" images-path
                         "audio" audio-path}
             "bones" bones
             "slots" slots
             "skins" skins
             "animations" animations}
      (pos? (count iks)) (assoc "ik" iks)
      (pos? (count transforms)) (assoc "transform" transforms)
      (pos? (count paths)) (assoc "path" paths)
      (pos? (count physics-list)) (assoc "physics" physics-list)
      (pos? (count events-map)) (assoc "events" events-map))))

(defn inspect-skel
  "Decode header, bones, slots, constraints and string table of a Spine 4.2 .skel
  byte array for roundtrip validation."
  [^bytes payload]
  (let [in (DataInputStream. (ByteArrayInputStream. payload))
        low-hash (.readInt in)
        high-hash (.readInt in)
        version (read-string! in)
        x (.readFloat in)
        y (.readFloat in)
        width (.readFloat in)
        height (.readFloat in)
        ref-scale (.readFloat in)
        nonessential (not (zero? (read-ubyte! in)))
        _ (when nonessential (.readFloat in) (read-string! in) (read-string! in))
        str-count (read-varint! in true)
        strings (mapv (fn [_] (read-string! in)) (range str-count))
        bone-count (read-varint! in true)
        bones (mapv (fn [i]
                      (let [name (read-string! in)
                            parent (when (pos? i) (read-varint! in true))
                            rot (.readFloat in) bx (.readFloat in) by (.readFloat in)
                            sx (.readFloat in) sy (.readFloat in) shx (.readFloat in) shy (.readFloat in)
                            length (.readFloat in)
                            inherit (get ordinal->inherit (read-varint! in true) "normal")
                            skin-req (not (zero? (read-ubyte! in)))]
                        (when nonessential (read-rgba-hex! in) (read-string! in) (read-ubyte! in))
                        {:name name :parent parent :rotation rot :x bx :y by
                         :scale-x sx :scale-y sy :shear-x shx :shear-y shy
                         :length length :inherit inherit :skin skin-req}))
                    (range bone-count))
        slot-count (read-varint! in true)
        slots (mapv (fn [_]
                      (let [name (read-string! in)
                            bone (read-varint! in true)
                            color (read-rgba-hex! in)
                            da (read-ubyte! in) dr (read-ubyte! in) dg (read-ubyte! in) db (read-ubyte! in)
                            dark (when-not (and (= 255 da) (= 255 dr) (= 255 dg) (= 255 db))
                                   (format "%02x%02x%02x" dr dg db))
                            att (read-string-ref! in strings)
                            blend (get ordinal->blend (read-varint! in true) "normal")]
                        (when nonessential (read-ubyte! in))
                        {:name name :bone bone :color color :dark dark :attachment att :blend blend}))
                    (range slot-count))
        ik-count (read-varint! in true)]
    {:hash (format "%x%x" high-hash low-hash)
     :version version
     :x x :y y :width width :height height :reference-scale ref-scale
     :nonessential nonessential
     :strings strings
     :bones bones
     :slots slots
     :ik-count ik-count
     :byte-length (alength payload)}))
