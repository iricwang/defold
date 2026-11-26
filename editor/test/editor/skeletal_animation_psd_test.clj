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

(ns editor.skeletal-animation-psd-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [editor.fs :as fs]
            [editor.skeletal-animation-psd :as psd])
  (:import [java.io ByteArrayOutputStream DataOutputStream]
           [java.nio.charset StandardCharsets]
           [java.util.zip Deflater]
           [javax.imageio ImageIO]))

(set! *warn-on-reflection* true)

(defn- encode-packbits-row ^bytes [^bytes row]
  (let [baos (ByteArrayOutputStream.)
        n (alength row)]
    (loop [i 0]
      (when (< i n)
        (let [chunk (min 128 (- n i))]
          (.write baos (dec chunk))
          (.write baos row i chunk)
          (recur (+ i chunk)))))
    (.toByteArray baos)))

(defn- build-extra-bytes ^bytes [^String name divider]
  (let [baos (ByteArrayOutputStream.)
        out (DataOutputStream. baos)
        ^String ascii-str (if (every? #(< (int %) 128) name) name "layer")
        ^bytes ascii (.getBytes ascii-str StandardCharsets/ISO_8859_1)
        pad (mod (- 4 (mod (inc (alength ascii)) 4)) 4)]
    (.writeInt out 0) ;; mask len
    (.writeInt out 0) ;; ranges len
    (.writeByte out (alength ascii))
    (.write out ascii)
    (dotimes [_ pad] (.writeByte out 0))
    ;; Unicode name block (luni)
    (let [chars (.toCharArray ^String name)
          block-len (+ 4 (* 2 (alength chars)))]
      (.writeBytes out "8BIMluni")
      (.writeInt out block-len)
      (.writeInt out (alength chars))
      (dotimes [i (alength chars)] (.writeChar out (int (aget chars i)))))
    (when divider
      (.writeBytes out "8BIMlsct")
      (.writeInt out 4)
      (.writeInt out (int divider)))
    (.flush out)
    (.toByteArray baos)))

(defn- make-channel-data ^bytes [width height value-byte rle?]
  (let [baos (ByteArrayOutputStream.)
        out (DataOutputStream. baos)]
    (if (or (zero? width) (zero? height))
      (.writeShort out 0)
      (if-not rle?
        (do
          (.writeShort out 0)
          (dotimes [_ (* width height)] (.writeByte out value-byte)))
        (let [row (byte-array width (unchecked-byte value-byte))
              encoded (encode-packbits-row row)]
          (.writeShort out 1)
          (dotimes [_ height] (.writeShort out (alength encoded)))
          (dotimes [_ height] (.write out encoded)))))
    (.flush out)
    (.toByteArray baos)))

(defn- build-psd-bytes
  "Build a valid binary Adobe PSD (version 1, 8-bit RGB) with the given layer specs."
  ^bytes [width height layer-specs]
  (let [layer-info-baos (ByteArrayOutputStream.)
        lout (DataOutputStream. layer-info-baos)
        channel-blobs (mapv (fn [{:keys [top left bottom right r g b a rle]
                                  :or {top 0 left 0 bottom 0 right 0 r 255 g 255 b 255 a 255 rle false}}]
                              (let [lw (max 0 (- right left))
                                    lh (max 0 (- bottom top))]
                                [[-1 (make-channel-data lw lh a rle)]
                                 [0 (make-channel-data lw lh r rle)]
                                 [1 (make-channel-data lw lh g rle)]
                                 [2 (make-channel-data lw lh b rle)]]))
                            layer-specs)]
    (.writeShort lout (count layer-specs))
    (doseq [[spec blobs] (map vector layer-specs channel-blobs)]
      (let [{:keys [name divider top left bottom right blend opacity visible]
             :or {top 0 left 0 bottom 0 right 0 blend "norm" opacity 255 visible true}} spec
            extra (build-extra-bytes name divider)]
        (.writeInt lout (int top))
        (.writeInt lout (int left))
        (.writeInt lout (int bottom))
        (.writeInt lout (int right))
        (.writeShort lout (count blobs))
        (doseq [[ch-id ^bytes blob] blobs]
          (.writeShort lout (int ch-id))
          (.writeInt lout (alength blob)))
        (.writeBytes lout "8BIM")
        (.writeBytes lout ^String blend)
        (.writeByte lout (int opacity))
        (.writeByte lout 0)
        (.writeByte lout (if visible 0 2))
        (.writeByte lout 0)
        (.writeInt lout (alength extra))
        (.write lout extra)))
    (doseq [blobs channel-blobs
            [_ ^bytes blob] blobs]
      (.write lout blob))
    (.flush lout)
    (let [layer-info (.toByteArray layer-info-baos)
          padded-len (+ (alength layer-info) (if (odd? (alength layer-info)) 1 0))
          baos (ByteArrayOutputStream.)
          out (DataOutputStream. baos)]
      (.writeBytes out "8BPS")
      (.writeShort out 1)
      (dotimes [_ 6] (.writeByte out 0))
      (.writeShort out 4)
      (.writeInt out (int height))
      (.writeInt out (int width))
      (.writeShort out 8)
      (.writeShort out 3)
      (.writeInt out 0) ;; color mode data
      (.writeInt out 0) ;; image resources
      (.writeInt out (+ 4 padded-len))
      (.writeInt out (alength layer-info))
      (.write out layer-info)
      (when (odd? (alength layer-info)) (.writeByte out 0))
      (.flush out)
      (.toByteArray baos))))

;; Verifies PSD binary parsing for Raw and PackBits RLE channels, Unicode layer
;; names, folder groups, and Spine 4.2 tags ([bone], [slot], [skin], [ignore]).
(deftest psd-parse-and-tag-plan-test
  (let [psd-bytes (build-psd-bytes
                    100 100
                    [;; Bottom layer: ignored reference
                     {:name "ref [ignore]" :top 0 :left 0 :bottom 10 :right 10 :r 100 :g 100 :b 100 :a 255}
                     ;; [bone] torso group containing a [slot] with RLE layer
                     {:name "</group>" :divider 3}
                     {:name "身体" :top 20 :left 30 :bottom 40 :right 50 :r 200 :g 50 :b 50 :a 255 :rle true :blend "lddg" :opacity 128}
                     {:name "torso [bone]" :divider 1}
                     ;; [skin:armor] group
                     {:name "</skin>" :divider 3}
                     {:name "chest [slot:body_slot]" :top 10 :left 10 :bottom 30 :right 30 :r 50 :g 80 :b 220 :a 255}
                     {:name "[skin:armor]" :divider 1}])
        parsed (psd/parse-psd-bytes psd-bytes)
        {:keys [source images]} (psd/psd->spine-plan parsed "hero_images")]
    (is (= 100 (:width parsed)))
    (is (= 100 (:height parsed)))
    ;; Ignored layer must not produce an image or slot
    (is (= 2 (count images)))
    (is (= #{"root" "torso"} (set (map #(get % "name") (get source "bones")))))
    (let [body-slot (first (filter #(= "身体" (get % "name")) (get source "slots")))]
      (is (= "torso" (get body-slot "bone")))
      (is (= "additive" (get body-slot "blend")))
      (is (= "ffffff80" (get body-slot "color"))))
    (let [default-skin (first (filter #(= "default" (get % "name")) (get source "skins")))
          armor-skin (first (filter #(= "armor" (get % "name")) (get source "skins")))
          body-att (get-in default-skin ["attachments" "身体" "身体"])]
      ;; Layer rect (30..50, 20..40) in 100x100 canvas => center (40, 30) => Spine (-10, +20)
      (is (= -10.0 (get body-att "x")))
      (is (= 20.0 (get body-att "y")))
      (is (= 20.0 (get body-att "width")))
      (is (some? (get-in armor-skin ["attachments" "body_slot" "chest"]))))))

;; Verifies end-to-end PSD file import writes trimmed PNGs into the project
;; directory and produces a valid editable .skeleton document.
(deftest psd-import-file-end-to-end-test
  (let [tmp-dir (fs/create-temp-directory! "psd-import-test")
        psd-file (io/file tmp-dir "knight.psd")
        proj-dir (doto (io/file tmp-dir "project") .mkdirs)]
    (try
      (with-open [out (io/output-stream psd-file)]
        (.write out (build-psd-bytes 64 64 [{:name "shield" :top 16 :left 8 :bottom 48 :right 40 :r 10 :g 200 :b 30 :a 255 :rle true}])))
      (let [{:keys [document files]} (psd/import-file! psd-file proj-dir)]
        (is (= "knight" (:name document)))
        (is (= 1 (count files)))
        (let [img (ImageIO/read ^java.io.File (first files))]
          (is (= 32 (.getWidth img)))
          (is (= 32 (.getHeight img)))))
      (finally
        (fs/delete-directory! tmp-dir {:fail :silently})))))

(defn- zip-compress ^bytes [^bytes raw]
  (let [deflater (Deflater.)
        buf (byte-array (+ (alength raw) 64))
        baos (ByteArrayOutputStream.)]
    (try
      (.setInput deflater raw)
      (.finish deflater)
      (loop []
        (when-not (.finished deflater)
          (let [n (.deflate deflater buf)]
            (when (pos? n) (.write baos buf 0 n))
            (recur))))
      (.toByteArray baos)
      (finally (.end deflater)))))

(defn- make-channel-data-ex ^bytes [width height value-byte depth compression]
  (let [baos (ByteArrayOutputStream.)
        out (DataOutputStream. baos)]
    (if (or (zero? width) (zero? height))
      (.writeShort out 0)
      (let [bytes-per-sample (if (= 16 depth) 2 1)
            raw (byte-array (* width height bytes-per-sample))]
        (dotimes [y height]
          (dotimes [x width]
            (let [v (bit-and (+ value-byte (mod x 7)) 0xFF)]
              (if (= 16 depth)
                (let [idx (* 2 (+ (* y width) x))]
                  (aset-byte raw idx (unchecked-byte v))
                  (aset-byte raw (inc idx) (byte 0)))
                (aset-byte raw (+ (* y width) x) (unchecked-byte v))))))
        (when (= 3 compression)
          ;; Apply PSD horizontal difference predictor in-place from right to left
          (dotimes [y height]
            (if (= 16 depth)
              (let [row-off (* y width 2)]
                (doseq [x (range (dec width) 0 -1)]
                  (let [cur-off (+ row-off (* 2 x))
                        prev-off (+ row-off (* 2 (dec x)))
                        cur-v (bit-or (bit-shift-left (bit-and (aget raw cur-off) 0xFF) 8)
                                      (bit-and (aget raw (inc cur-off)) 0xFF))
                        prev-v (bit-or (bit-shift-left (bit-and (aget raw prev-off) 0xFF) 8)
                                       (bit-and (aget raw (inc prev-off)) 0xFF))
                        diff (bit-and (- cur-v prev-v) 0xFFFF)]
                    (aset-byte raw cur-off (unchecked-byte (unsigned-bit-shift-right diff 8)))
                    (aset-byte raw (inc cur-off) (unchecked-byte (bit-and diff 0xFF))))))
              (let [row-off (* y width)]
                (doseq [x (range (dec width) 0 -1)]
                  (let [idx (+ row-off x)
                        diff (bit-and (- (bit-and (aget raw idx) 0xFF) (bit-and (aget raw (dec idx)) 0xFF)) 0xFF)]
                    (aset-byte raw idx (unchecked-byte diff))))))))
        (.writeShort out (int compression))
        (if (contains? #{2 3} compression)
          (.write out (zip-compress raw))
          (.write out raw))))
    (.flush out)
    (.toByteArray baos)))

(defn- build-psd-bytes-ex ^bytes [width height depth layer-specs]
  (let [layer-info-baos (ByteArrayOutputStream.)
        lout (DataOutputStream. layer-info-baos)
        channel-blobs (mapv (fn [{:keys [top left bottom right r g b a compression]
                                  :or {top 0 left 0 bottom 0 right 0 r 255 g 255 b 255 a 255 compression 0}}]
                              (let [lw (max 0 (- right left))
                                    lh (max 0 (- bottom top))]
                                [[-1 (make-channel-data-ex lw lh a depth compression)]
                                 [0 (make-channel-data-ex lw lh r depth compression)]
                                 [1 (make-channel-data-ex lw lh g depth compression)]
                                 [2 (make-channel-data-ex lw lh b depth compression)]]))
                            layer-specs)]
    (.writeShort lout (count layer-specs))
    (doseq [[spec blobs] (map vector layer-specs channel-blobs)]
      (let [{:keys [name divider top left bottom right blend opacity visible]
             :or {top 0 left 0 bottom 0 right 0 blend "norm" opacity 255 visible true}} spec
            extra (build-extra-bytes name divider)]
        (.writeInt lout (int top))
        (.writeInt lout (int left))
        (.writeInt lout (int bottom))
        (.writeInt lout (int right))
        (.writeShort lout (count blobs))
        (doseq [[ch-id ^bytes blob] blobs]
          (.writeShort lout (int ch-id))
          (.writeInt lout (alength blob)))
        (.writeBytes lout "8BIM")
        (.writeBytes lout ^String blend)
        (.writeByte lout (int opacity))
        (.writeByte lout 0)
        (.writeByte lout (if visible 0 2))
        (.writeByte lout 0)
        (.writeInt lout (alength extra))
        (.write lout extra)))
    (doseq [blobs channel-blobs
            [_ ^bytes blob] blobs]
      (.write lout blob))
    (.flush lout)
    (let [layer-info (.toByteArray layer-info-baos)
          padded-len (+ (alength layer-info) (if (odd? (alength layer-info)) 1 0))
          baos (ByteArrayOutputStream.)
          out (DataOutputStream. baos)]
      (.writeBytes out "8BPS")
      (.writeShort out 1)
      (dotimes [_ 6] (.writeByte out 0))
      (.writeShort out 4)
      (.writeInt out (int height))
      (.writeInt out (int width))
      (.writeShort out (int depth))
      (.writeShort out 3)
      (.writeInt out 0)
      (.writeInt out 0)
      (.writeInt out (+ 4 padded-len))
      (.writeInt out (alength layer-info))
      (.write out layer-info)
      (when (odd? (alength layer-info)) (.writeByte out 0))
      (.flush out)
      (.toByteArray baos))))

;; Verifies 16-bit depth PSD decoding, ZIP (compression 2) and ZIP+Prediction
;; (compression 3) channels, plus Spine 4.2 tags: [origin], [mesh], [folder],
;; [scale:x], and [trim:false].
(deftest psd-16bit-zip-and-spine42-tags-test
  (let [psd-bytes (build-psd-bytes-ex
                    100 100 16
                    [{:name "pivot [origin]" :top 80 :left 20 :bottom 100 :right 40 :r 255 :g 255 :b 255 :a 255 :compression 2}
                     {:name "</folder>" :divider 3}
                     {:name "sword [mesh] [scale:0.5]" :top 20 :left 20 :bottom 60 :right 60 :r 120 :g 60 :b 40 :a 255 :compression 3}
                     {:name "weapons [folder]" :divider 1}
                     {:name "aura [trim:false]" :top 0 :left 0 :bottom 20 :right 20 :r 10 :g 20 :b 200 :a 255 :compression 2}])
        parsed (psd/parse-psd-bytes psd-bytes)
        {:keys [source images]} (psd/psd->spine-plan parsed "hero_images")
        default-atts (get-in source ["skins" 0 "attachments"])
        sword-att (get-in default-atts ["sword" "sword"])
        sword-img (first (filter #(clojure.string/includes? (:rel-path %) "weapons/sword.png") images))]
    ;; [origin] layer must not be emitted as an image; only sword + aura
    (is (= 2 (count images)))
    ;; [origin] center is (30, 90) so skeleton x=-30, y=-90
    (is (= -30.0 (get-in source ["skeleton" "x"])))
    (is (= -90.0 (get-in source ["skeleton" "y"])))
    ;; [folder] places sword under hero_images/weapons/sword.png, [scale:0.5] scales 40x40 -> 20x20
    (is (some? sword-img))
    (is (= 20 (.getWidth ^java.awt.image.BufferedImage (:image sword-img))))
    (is (= 20 (.getHeight ^java.awt.image.BufferedImage (:image sword-img))))
    ;; [mesh] produces triangulated quad mesh attachment
    (is (= "mesh" (get sword-att "type")))
    (is (= [0 1 2 0 2 3] (get sword-att "triangles")))
    (is (= 4 (get sword-att "hull")))
    ;; Verify 16-bit ZIP+Prediction pixel value decoded properly (r ~ 120..126)
    (let [rgb (.getRGB ^java.awt.image.BufferedImage (:image sword-img) 0 0)
          r (bit-and (unsigned-bit-shift-right rgb 16) 0xFF)]
      (is (<= 118 r 128)))))

(defn- make-psb-rle-channel ^bytes [width height pixel-fn]
  (let [baos (ByteArrayOutputStream.)
        out (DataOutputStream. baos)
        encoded-rows (mapv (fn [y]
                             (let [row (byte-array width)]
                               (dotimes [x width]
                                 (aset-byte row x (unchecked-byte (pixel-fn x y))))
                               (encode-packbits-row row)))
                           (range height))]
    (.writeShort out 1) ;; RLE PackBits
    (doseq [^bytes er encoded-rows]
      (.writeInt out (alength er))) ;; PSB uses 4-byte scanline counts
    (doseq [^bytes er encoded-rows]
      (.write out er))
    (.flush out)
    (.toByteArray baos)))

(defn- build-psb-cmyk-bytes ^bytes [width height layer-specs]
  (let [layer-info-baos (ByteArrayOutputStream.)
        lout (DataOutputStream. layer-info-baos)
        channel-blobs (mapv (fn [{:keys [top left bottom right c m y k a-fn]}]
                              (let [lw (max 0 (- right left))
                                    lh (max 0 (- bottom top))]
                                [[-1 (make-psb-rle-channel lw lh (or a-fn (fn [_ _] 255)))]
                                 [0 (make-psb-rle-channel lw lh (fn [_ _] c))]
                                 [1 (make-psb-rle-channel lw lh (fn [_ _] m))]
                                 [2 (make-psb-rle-channel lw lh (fn [_ _] y))]
                                 [3 (make-psb-rle-channel lw lh (fn [_ _] k))]]))
                            layer-specs)]
    (.writeShort lout (count layer-specs))
    (doseq [[spec blobs] (map vector layer-specs channel-blobs)]
      (let [{:keys [name top left bottom right clipping]
             :or {clipping 0}} spec
            extra (build-extra-bytes name nil)]
        (.writeInt lout (int top))
        (.writeInt lout (int left))
        (.writeInt lout (int bottom))
        (.writeInt lout (int right))
        (.writeShort lout (count blobs))
        (doseq [[ch-id ^bytes blob] blobs]
          (.writeShort lout (int ch-id))
          (.writeLong lout (long (alength blob)))) ;; PSB uses 8-byte channel lengths
        (.writeBytes lout "8BIMnorm")
        (.writeByte lout 255)
        (.writeByte lout (int clipping))
        (.writeByte lout 0)
        (.writeByte lout 0)
        (.writeInt lout (alength extra))
        (.write lout extra)))
    (doseq [blobs channel-blobs
            [_ ^bytes blob] blobs]
      (.write lout blob))
    (.flush lout)
    (let [layer-info (.toByteArray layer-info-baos)
          padded-len (+ (alength layer-info) (if (odd? (alength layer-info)) 1 0))
          baos (ByteArrayOutputStream.)
          out (DataOutputStream. baos)]
      (.writeBytes out "8BPS")
      (.writeShort out 2) ;; PSB version 2
      (dotimes [_ 6] (.writeByte out 0))
      (.writeShort out 5) ;; C, M, Y, K, A
      (.writeInt out (int height))
      (.writeInt out (int width))
      (.writeShort out 8)
      (.writeShort out 4) ;; CMYK color mode
      (.writeInt out 0)
      (.writeInt out 0)
      (.writeLong out (long (+ 8 padded-len))) ;; PSB 64-bit layer-mask section len
      (.writeLong out (long (alength layer-info))) ;; PSB 64-bit layer-info len
      (.write out layer-info)
      (when (odd? (alength layer-info)) (.writeByte out 0))
      (.flush out)
      (.toByteArray baos))))

;; Verifies Photoshop Big (.psb v2) 64-bit headers & 4-byte RLE scanline counts,
;; CMYK (color-mode 4) to RGB conversion, and clipping mask (clipping=1)
;; SRC_ATOP compositing restricted to the base layer's alpha mask.
(deftest psb-v2-cmyk-and-clipping-mask-test
  (let [psb-bytes (build-psb-cmyk-bytes
                    16 16
                    [{:name "shield_base" :top 0 :left 0 :bottom 8 :right 8
                      ;; Adobe CMYK (inverted): pure red = C:255 M:0 Y:0 K:255
                      :c 255 :m 0 :y 0 :k 255
                      :a-fn (fn [x _] (if (< x 4) 255 0))
                      :clipping 0}
                     {:name "blue_clip" :top 0 :left 0 :bottom 8 :right 8
                      ;; Adobe CMYK (inverted): pure blue = C:0 M:0 Y:255 K:255
                      :c 0 :m 0 :y 255 :k 255
                      :a-fn (fn [_ _] 255)
                      :clipping 1}])
        parsed (psd/parse-psd-bytes psb-bytes)
        layers (:layers parsed)]
    ;; Clipped layer is baked into shield_base via SRC_ATOP
    (is (= 1 (count layers)))
    (is (= "shield_base" (:name (first layers))))
    (let [^java.awt.image.BufferedImage img (:image (first layers))
          inside-rgb (.getRGB img 1 1)
          outside-rgb (.getRGB img 6 1)
          in-a (bit-and (unsigned-bit-shift-right inside-rgb 24) 0xFF)
          in-r (bit-and (unsigned-bit-shift-right inside-rgb 16) 0xFF)
          in-g (bit-and (unsigned-bit-shift-right inside-rgb 8) 0xFF)
          in-b (bit-and inside-rgb 0xFF)
          out-a (bit-and (unsigned-bit-shift-right outside-rgb 24) 0xFF)]
      ;; Inside base opaque region (x<4): blue clipping layer overwrites red base
      (is (= 255 in-a))
      (is (= 0 in-r))
      (is (= 0 in-g))
      (is (= 255 in-b))
      ;; Outside base opaque region (x>=4): must stay completely transparent
      (is (= 0 out-a)))))
