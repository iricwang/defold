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

(ns editor.skeletal-animation-psd
  "Zero-dependency Adobe Photoshop (.psd) layered importer supporting Spine 4.2
  layer tags ([bone], [slot], [skin], [merge], [ignore]), Raw & PackBits RLE
  channels, Unicode layer names, blend modes, opacity and automatic trimming."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as string]
            [editor.fs :as fs]
            [editor.skeletal-animation-data :as data]
            [util.coll :as coll])
  (:import [java.awt AlphaComposite Graphics2D RenderingHints]
           [java.awt.image BufferedImage]
           [java.io ByteArrayInputStream DataInputStream File]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files]
           [java.util.zip Inflater]
           [javax.imageio ImageIO]))

(set! *warn-on-reflection* true)

(defn- read-ascii [^DataInputStream in n]
  (let [buf (byte-array n)]
    (.readFully in buf)
    (String. buf StandardCharsets/ISO_8859_1)))

(defn- skip-exact! [^DataInputStream in ^long n]
  (when (pos? n)
    (let [buf (byte-array (int (min n 8192)))]
      (loop [remaining n]
        (when (pos? remaining)
          (let [chunk (int (min remaining (alength buf)))]
            (.readFully in buf 0 chunk)
            (recur (- remaining chunk))))))))

(defn- decode-packbits
  "Decode Adobe PackBits RLE stream into expected-len bytes."
  ^bytes [^bytes src ^long offset ^long length ^long expected-len]
  (let [dst (byte-array (int expected-len))
        end (+ offset length)]
    (loop [si (int offset)
           di (int 0)]
      (if (or (>= si end) (>= di expected-len))
        dst
        (let [n (int (aget src si))]
          (cond
            (>= n 0)
            (let [count-bytes (inc n)
                  copy-len (min count-bytes (- (int expected-len) di) (- (int end) (inc si)))]
              (when (pos? copy-len)
                (System/arraycopy src (inc si) dst di copy-len))
              (recur (+ si 1 count-bytes) (+ di copy-len)))

            (= n -128)
            (recur (inc si) di)

            :else
            (let [repeat-count (- 1 n)
                  value (if (< (inc si) end) (aget src (inc si)) (byte 0))
                  fill-len (min repeat-count (- (int expected-len) di))]
              (dotimes [k fill-len]
                (aset-byte dst (+ di k) value))
              (recur (+ si 2) (+ di fill-len)))))))))

(defn- inflate-zip-bytes
  ^bytes [^bytes src ^long offset ^long length ^long expected-len]
  (let [inflater (Inflater.)
        out (byte-array (int expected-len))]
    (try
      (.setInput inflater src (int offset) (int length))
      (loop [pos 0]
        (when (and (< pos expected-len) (not (.finished inflater)) (not (.needsInput inflater)))
          (let [n (.inflate inflater out pos (- (int expected-len) pos))]
            (when (pos? n)
              (recur (+ pos n))))))
      out
      (finally
        (.end inflater)))))

(defn- undo-zip-prediction!
  [^bytes buf ^long width ^long height ^long depth]
  (if (= 16 depth)
    (let [row-stride (* 2 width)]
      (dotimes [y height]
        (let [row-off (* y row-stride)]
          (loop [x 1]
            (when (< x width)
              (let [prev-off (+ row-off (* 2 (dec x)))
                    cur-off (+ row-off (* 2 x))
                    prev-v (bit-or (bit-shift-left (bit-and (aget buf prev-off) 0xFF) 8)
                                   (bit-and (aget buf (inc prev-off)) 0xFF))
                    cur-v (bit-or (bit-shift-left (bit-and (aget buf cur-off) 0xFF) 8)
                                  (bit-and (aget buf (inc cur-off)) 0xFF))
                    sum (bit-and (+ prev-v cur-v) 0xFFFF)]
                (aset-byte buf cur-off (unchecked-byte (unsigned-bit-shift-right sum 8)))
                (aset-byte buf (inc cur-off) (unchecked-byte (bit-and sum 0xFF)))
                (recur (inc x))))))))
    (dotimes [y height]
      (let [row-off (* y width)]
        (loop [x 1]
          (when (< x width)
            (let [idx (+ row-off x)
                  prev (bit-and (aget buf (dec idx)) 0xFF)
                  cur (bit-and (aget buf idx) 0xFF)]
              (aset-byte buf idx (unchecked-byte (bit-and (+ prev cur) 0xFF)))
              (recur (inc x)))))))))

(defn- downsample-16->8
  ^bytes [^bytes raw ^long pixel-count]
  (let [out (byte-array (int pixel-count))]
    (dotimes [i pixel-count]
      (aset-byte out i (aget raw (* 2 i))))
    out))

(defn- decode-channel-bytes
  ^bytes [^bytes data width height depth psb?]
  (let [bytes-per-sample (if (= 16 depth) 2 1)
        row-bytes (* width bytes-per-sample)
        expected-bytes (* row-bytes height)
        pixel-count (* width height)]
    (if (or (zero? pixel-count) (< (alength data) 2))
      (byte-array pixel-count)
      (let [compression (bit-or (bit-shift-left (bit-and (aget data 0) 0xFF) 8)
                                (bit-and (aget data 1) 0xFF))
            ^bytes raw-decoded
            (case compression
              0
              (let [out (byte-array expected-bytes)
                    copy-len (min expected-bytes (- (alength data) 2))]
                (when (pos? copy-len)
                  (System/arraycopy data 2 out 0 copy-len))
                out)

              1
              (let [out (byte-array expected-bytes)
                    counts-offset 2
                    count-bytes (if psb? 4 2)
                    data-start (+ 2 (* count-bytes height))]
                (loop [row 0
                       src-pos data-start]
                  (if (>= row height)
                    out
                    (let [c-pos (+ counts-offset (* count-bytes row))
                          row-len (if psb?
                                    (bit-or (bit-shift-left (bit-and (aget data c-pos) 0xFF) 24)
                                            (bit-shift-left (bit-and (aget data (+ c-pos 1)) 0xFF) 16)
                                            (bit-shift-left (bit-and (aget data (+ c-pos 2)) 0xFF) 8)
                                            (bit-and (aget data (+ c-pos 3)) 0xFF))
                                    (bit-or (bit-shift-left (bit-and (aget data c-pos) 0xFF) 8)
                                            (bit-and (aget data (inc c-pos)) 0xFF)))
                          row-data (decode-packbits data src-pos row-len row-bytes)]
                      (System/arraycopy row-data 0 out (* row row-bytes) row-bytes)
                      (recur (inc row) (+ src-pos row-len))))))

              2
              (inflate-zip-bytes data 2 (- (alength data) 2) expected-bytes)

              3
              (let [out (inflate-zip-bytes data 2 (- (alength data) 2) expected-bytes)]
                (undo-zip-prediction! out width height depth)
                out)

              (throw (ex-info "Unsupported PSD channel compression (supported: Raw, RLE PackBits, ZIP, ZIP+Prediction)."
                              {:compression compression})))]
        (if (= 16 depth)
          (downsample-16->8 raw-decoded pixel-count)
          raw-decoded)))))

(def ^:private psb-long-block-keys
  #{"LMsk" "Lr16" "Lr32" "Layr" "Mt16" "Mt32" "Mtrn" "Alph" "FMsk" "lnk2" "FEid" "FXid" "PxSD"})

(defn- parse-extra-data [^bytes extra-bytes psb?]
  (let [in (DataInputStream. (ByteArrayInputStream. extra-bytes))
        total (alength extra-bytes)
        mask-len (bit-and (.readInt in) 0xFFFFFFFF)
        _ (skip-exact! in mask-len)
        ranges-len (bit-and (.readInt in) 0xFFFFFFFF)
        _ (skip-exact! in ranges-len)
        name-len (.readUnsignedByte in)
        name-bytes (byte-array name-len)
        _ (when (pos? name-len) (.readFully in name-bytes))
        pascal-name (String. name-bytes StandardCharsets/ISO_8859_1)
        pad (mod (- 4 (mod (inc name-len) 4)) 4)
        _ (skip-exact! in pad)
        consumed (+ 4 mask-len 4 ranges-len 1 name-len pad)]
    (loop [pos consumed
           unicode-name nil
           divider nil]
      (if (> (+ pos 12) total)
        {:name (or unicode-name pascal-name)
         :divider divider}
        (let [sig (read-ascii in 4)
              key (read-ascii in 4)
              long-len? (and psb? (contains? psb-long-block-keys key))
              header-size (if long-len? 16 12)
              block-len (if long-len?
                          (.readLong in)
                          (bit-and (.readInt in) 0xFFFFFFFF))
              padded-len (+ block-len (if (odd? block-len) 1 0))]
          (if (or (not (contains? #{"8BIM" "8B64"} sig))
                  (> (+ pos header-size padded-len) total))
            {:name (or unicode-name pascal-name)
             :divider divider}
            (let [payload (byte-array (int block-len))
                  _ (when (pos? block-len) (.readFully in payload))
                  _ (when (odd? block-len) (.readUnsignedByte in))
                  next-unicode (if (and (= "luni" key) (>= block-len 4))
                                 (let [bin (DataInputStream. (ByteArrayInputStream. payload))
                                       char-count (.readInt bin)
                                       chars (char-array char-count)]
                                   (dotimes [i char-count]
                                     (aset-char chars i (.readChar bin)))
                                   (string/replace (String. chars) #"\u0000+$" ""))
                                 unicode-name)
                  next-divider (if (and (contains? #{"lsct" "lsdk"} key) (>= block-len 4))
                                 (let [bin (DataInputStream. (ByteArrayInputStream. payload))]
                                   (.readInt bin))
                                 divider)]
              (recur (+ pos header-size padded-len) next-unicode next-divider))))))))

(defn- apply-clipping-masks
  "Composite Photoshop clipping mask layers (:clipping true) onto the alpha mask
  of their nearest preceding base layer below in PSD bottom-to-top order."
  [layers]
  (loop [remaining layers
         out []]
    (if-let [layer (first remaining)]
      (if (and (:clipping layer) (nil? (:divider layer)))
        (let [base-idx (loop [i (dec (count out))]
                         (when (>= i 0)
                           (let [cand (nth out i)]
                             (if (and (nil? (:divider cand)) (:image cand))
                               i
                               (recur (dec i))))))]
          (if (and base-idx (:visible layer) (:image layer))
            (let [base (nth out base-idx)
                  ^BufferedImage base-img (:image base)
                  bw (.getWidth base-img)
                  bh (.getHeight base-img)
                  copy (BufferedImage. bw bh BufferedImage/TYPE_INT_ARGB)
                  ^Graphics2D g (.createGraphics copy)]
              (try
                (.drawImage g base-img 0 0 nil)
                (.setComposite g (AlphaComposite/getInstance AlphaComposite/SRC_ATOP
                                                             (float (max 0.0 (min 1.0 (double (:opacity layer 1.0)))))))
                (.drawImage g ^BufferedImage (:image layer)
                            (int (- (long (:left layer 0)) (long (:left base 0))))
                            (int (- (long (:top layer 0)) (long (:top base 0))))
                            nil)
                (finally (.dispose g)))
              (recur (next remaining) (assoc out base-idx (assoc base :image copy))))
            (recur (next remaining) out)))
        (recur (next remaining) (conj out layer)))
      out)))

(defn parse-psd-bytes
  "Parse an 8-bit or 16-bit RGB/Grayscale/CMYK Adobe PSD (v1) or PSB (v2) byte
  array into {:width :height :layers [...]}. Layers are returned in PSD
  bottom-to-top order with decoded BufferedImage pixels and clipping masks baked."
  [^bytes payload]
  (let [in (DataInputStream. (ByteArrayInputStream. payload))
        sig (read-ascii in 4)
        _ (when-not (= "8BPS" sig)
            (throw (ex-info "Invalid PSD/PSB signature." {:signature sig})))
        version (.readUnsignedShort in)
        _ (when-not (contains? #{1 2} version)
            (throw (ex-info "Only Adobe PSD (version 1) and PSB (version 2) are supported." {:version version})))
        psb? (= 2 version)
        _ (skip-exact! in 6)
        _channels (.readUnsignedShort in)
        height (.readInt in)
        width (.readInt in)
        depth (.readUnsignedShort in)
        color-mode (.readUnsignedShort in)
        _ (when-not (contains? #{8 16} depth)
            (throw (ex-info "Only 8-bit and 16-bit per channel PSD/PSB files are supported." {:depth depth})))
        _ (when-not (contains? #{1 3 4} color-mode)
            (throw (ex-info "Only RGB, Grayscale and CMYK PSD/PSB files are supported." {:color-mode color-mode})))
        color-data-len (bit-and (.readInt in) 0xFFFFFFFF)
        _ (skip-exact! in color-data-len)
        resources-len (bit-and (.readInt in) 0xFFFFFFFF)
        _ (skip-exact! in resources-len)
        layer-mask-len (if psb? (.readLong in) (bit-and (.readInt in) 0xFFFFFFFF))]
    (if (zero? layer-mask-len)
      {:width width :height height :layers []}
      (let [layer-info-len (if psb? (.readLong in) (bit-and (.readInt in) 0xFFFFFFFF))]
        (if (zero? layer-info-len)
          {:width width :height height :layers []}
          (let [raw-count (.readShort in)
                layer-count (Math/abs (int raw-count))
                records (mapv (fn [_]
                                (let [top (.readInt in)
                                      left (.readInt in)
                                      bottom (.readInt in)
                                      right (.readInt in)
                                      ch-count (.readUnsignedShort in)
                                      ch-specs (mapv (fn [_]
                                                       {:id (.readShort in)
                                                        :length (if psb? (.readLong in) (bit-and (.readInt in) 0xFFFFFFFF))})
                                                     (range ch-count))
                                      _blend-sig (read-ascii in 4)
                                      blend-key (read-ascii in 4)
                                      opacity (.readUnsignedByte in)
                                      clipping (.readUnsignedByte in)
                                      flags (.readUnsignedByte in)
                                      _filler (.readUnsignedByte in)
                                      extra-len (bit-and (.readInt in) 0xFFFFFFFF)
                                      extra-bytes (byte-array (int extra-len))
                                      _ (when (pos? extra-len) (.readFully in extra-bytes))
                                      extra (parse-extra-data extra-bytes psb?)]
                                  {:name (:name extra)
                                   :divider (:divider extra)
                                   :top top :left left :bottom bottom :right right
                                   :width (max 0 (- right left))
                                   :height (max 0 (- bottom top))
                                   :channels ch-specs
                                   :blend blend-key
                                   :opacity (/ (double opacity) 255.0)
                                   :clipping (not (zero? clipping))
                                   :visible (zero? (bit-and flags 2))}))
                              (range layer-count))
                raw-layers (mapv (fn [rec]
                                   (let [lw (:width rec)
                                         lh (:height rec)
                                         decoded (reduce (fn [acc {:keys [id length]}]
                                                           (let [raw (byte-array (int length))]
                                                             (when (pos? length) (.readFully in raw))
                                                             (if (and (pos? lw) (pos? lh) (contains? #{-1 0 1 2 3} id))
                                                               (assoc acc id (decode-channel-bytes raw lw lh depth psb?))
                                                               acc)))
                                                         {} (:channels rec))
                                         image (when (and (pos? lw) (pos? lh) (or (get decoded 0) (get decoded -1)))
                                                 (let [img (BufferedImage. lw lh BufferedImage/TYPE_INT_ARGB)
                                                       ^bytes c0 (get decoded 0)
                                                       ^bytes c1 (or (get decoded 1) c0)
                                                       ^bytes c2 (or (get decoded 2) c0)
                                                       ^bytes c3 (get decoded 3)
                                                       ^bytes a-ch (get decoded -1)
                                                       pixels (int-array (* lw lh))
                                                       cmyk? (= 4 color-mode)]
                                                   (dotimes [i (* lw lh)]
                                                     (let [a (if a-ch (bit-and (aget a-ch i) 0xFF) 255)
                                                           r (if cmyk?
                                                               (let [c (if c0 (bit-and (aget c0 i) 0xFF) 255)
                                                                     k (if c3 (bit-and (aget c3 i) 0xFF) 255)]
                                                                 (quot (* c k) 255))
                                                               (if c0 (bit-and (aget c0 i) 0xFF) 255))
                                                           g (if cmyk?
                                                               (let [m (if c1 (bit-and (aget c1 i) 0xFF) 255)
                                                                     k (if c3 (bit-and (aget c3 i) 0xFF) 255)]
                                                                 (quot (* m k) 255))
                                                               (if c1 (bit-and (aget c1 i) 0xFF) r))
                                                           b (if cmyk?
                                                               (let [y (if c2 (bit-and (aget c2 i) 0xFF) 255)
                                                                     k (if c3 (bit-and (aget c3 i) 0xFF) 255)]
                                                                 (quot (* y k) 255))
                                                               (if c2 (bit-and (aget c2 i) 0xFF) r))]
                                                       (aset-int pixels i (unchecked-int
                                                                            (bit-or (bit-shift-left a 24)
                                                                                    (bit-shift-left r 16)
                                                                                    (bit-shift-left g 8)
                                                                                    b)))))
                                                   (.setRGB img 0 0 lw lh pixels 0 lw)
                                                   img))]
                                     (-> rec (dissoc :channels) (assoc :image image))))
                                 records)
                layers (apply-clipping-masks raw-layers)]
            {:width width :height height :layers layers}))))))

;; ---------------------------------------------------------------------------
;; Spine 4.2 PSD tag parsing & hierarchy reconstruction
;; ---------------------------------------------------------------------------

(defn parse-layer-tags
  "Parse Spine 4.2 PSD tags ([bone], [slot], [skin], [merge], [ignore]) from a layer name."
  [raw-name]
  (let [name-str (or raw-name "")
        matcher (re-seq #"\[([a-zA-Z]+)(?::([^\]]+))?\]" name-str)
        tags (reduce (fn [acc [_ tag-key tag-val]]
                       (assoc acc (keyword (string/lower-case tag-key))
                              (if (string/blank? tag-val) true (string/trim tag-val))))
                     {} matcher)
        clean-name (-> name-str
                       (string/replace #"\[[a-zA-Z]+(?::[^\]]+)?\]" "")
                       (string/trim))]
    {:name (if (string/blank? clean-name) "layer" clean-name)
     :tags tags}))

(defn- psd-blend->spine [blend-key]
  (case blend-key
    ("lddg" "add ") "additive"
    "mul " "multiply"
    "scrn" "screen"
    "normal"))

(defn- trim-image
  "Trim transparent border pixels from a BufferedImage.
  Returns {:image BufferedImage :offset-x int :offset-y int :width int :height int} or nil if fully transparent."
  [^BufferedImage image]
  (when image
    (let [w (.getWidth image)
          h (.getHeight image)
          pixels (.getRGB image 0 0 w h nil 0 w)]
      (loop [y 0 min-x w min-y h max-x -1 max-y -1]
        (if (>= y h)
          (when (<= min-x max-x)
            (let [tw (inc (- max-x min-x))
                  th (inc (- max-y min-y))]
              {:image (.getSubimage image min-x min-y tw th)
               :offset-x min-x :offset-y min-y
               :width tw :height th}))
          (let [[nmin-x nmin-y nmax-x nmax-y]
                (loop [x 0 lx min-x ly min-y rx max-x ry max-y]
                  (if (>= x w)
                    [lx ly rx ry]
                    (let [alpha (unsigned-bit-shift-right (aget pixels (+ (* y w) x)) 24)]
                      (if (pos? alpha)
                        (recur (inc x) (min lx x) (min ly y) (max rx x) (max ry y))
                        (recur (inc x) lx ly rx ry)))))]
            (recur (inc y) (long nmin-x) (long nmin-y) (long nmax-x) (long nmax-y))))))))

(defn- build-layer-tree
  "Convert PSD bottom-to-top flat layer list (with divider=3 start / divider=1|2 end)
  into a bottom-to-top nested tree of {:kind :group|:layer ...}."
  [layers]
  (let [stack (atom [{:kind :root :children []}])]
    (doseq [layer layers]
      (let [divider (:divider layer)]
        (cond
          (= 3 divider)
          (swap! stack conj {:kind :group :children []})

          (contains? #{1 2} divider)
          (if (> (count @stack) 1)
            (let [group (peek @stack)
                  parsed (parse-layer-tags (:name layer))
                  completed (assoc group
                              :name (:name parsed)
                              :tags (:tags parsed)
                              :visible (:visible layer)
                              :opacity (:opacity layer)
                              :blend (:blend layer))]
              (swap! stack pop)
              (swap! stack update (dec (count @stack)) update :children conj completed))
            nil)

          :else
          (let [parsed (parse-layer-tags (:name layer))
                leaf (assoc layer
                       :kind :layer
                       :name (:name parsed)
                       :tags (:tags parsed))]
            (swap! stack update (dec (count @stack)) update :children conj leaf)))))
    (:children (first @stack))))

(defn- merge-group-layers
  "Composite all visible leaf layers in a [merge] group onto a single trimmed BufferedImage."
  [node canvas-w canvas-h]
  (let [leaves (letfn [(collect [n]
                         (if (= :group (:kind n))
                           (if (or (not (:visible n)) (get-in n [:tags :ignore]))
                             []
                             (coll/into-> (:children n) [] (mapcat collect)))
                           (if (and (:visible n) (not (get-in n [:tags :ignore])) (:image n))
                             [n]
                             [])))]
                 (collect node))]
    (when (pos? (count leaves))
      (let [canvas (BufferedImage. (int canvas-w) (int canvas-h) BufferedImage/TYPE_INT_ARGB)
            ^Graphics2D g (.createGraphics canvas)]
        (try
          (doseq [leaf leaves]
            (let [alpha (float (max 0.0 (min 1.0 (* (double (:opacity leaf 1.0)) (double (:opacity node 1.0))))))]
              (.setComposite g (AlphaComposite/getInstance AlphaComposite/SRC_OVER alpha))
              (.drawImage g ^BufferedImage (:image leaf) (int (:left leaf)) (int (:top leaf)) nil)))
          (finally (.dispose g)))
        (when-let [trimmed (trim-image canvas)]
          (assoc trimmed :left (:offset-x trimmed) :top (:offset-y trimmed)))))))

(defn- sanitize-filename [name]
  (let [cleaned (string/replace (str name) #"[^\p{L}\p{N}_-]" "_")]
    (if (string/blank? cleaned) "layer" cleaned)))

(defn- unique-name [used base]
  (if-not (contains? @used base)
    (do (swap! used conj base) base)
    (loop [i 2]
      (let [candidate (str base "_" i)]
        (if-not (contains? @used candidate)
          (do (swap! used conj candidate) candidate)
          (recur (inc i)))))))

(defn- available-asset-directory
  ^File [^File root stem kind]
  (loop [index 1]
    (let [directory (.getCanonicalFile (io/file root (str stem "_" kind (when (> index 1) (str "_" index)))))]
      (when-not (.startsWith (.toPath directory) (.toPath root))
        (throw (ex-info "PSD output directory resolves outside the project." {})))
      (if (.exists directory)
        (recur (inc index))
        directory))))

(defn- scale-buffered-image
  ^BufferedImage [^BufferedImage src ^double scale]
  (let [nw (max 1 (int (Math/round (* (.getWidth src) scale))))
        nh (max 1 (int (Math/round (* (.getHeight src) scale))))
        dst (BufferedImage. nw nh BufferedImage/TYPE_INT_ARGB)
        ^Graphics2D g (.createGraphics dst)]
    (try
      (.setRenderingHint g RenderingHints/KEY_INTERPOLATION RenderingHints/VALUE_INTERPOLATION_BILINEAR)
      (.drawImage g src 0 0 nw nh nil)
      (finally (.dispose g)))
    dst))

(defn- parse-scale-tag [scale-val]
  (when scale-val
    (try
      (let [v (Double/parseDouble (str scale-val))]
        (when (and (Double/isFinite v) (pos? v)) v))
      (catch Exception _ nil))))

(defn- find-origin-center [nodes]
  (some (fn [node]
          (cond
            (get-in node [:tags :origin])
            (if-let [trimmed (trim-image (:image node))]
              [(+ (double (:left node 0)) (double (:offset-x trimmed)) (/ (double (:width trimmed)) 2.0))
               (+ (double (:top node 0)) (double (:offset-y trimmed)) (/ (double (:height trimmed)) 2.0))]
              [(+ (double (:left node 0)) (/ (double (:width node 0)) 2.0))
               (+ (double (:top node 0)) (/ (double (:height node 0)) 2.0))])

            (= :group (:kind node))
            (find-origin-center (:children node))

            :else nil))
        nodes))

(defn psd->spine-plan
  "Convert parsed PSD data into {:source Spine-JSON-map :images [{:rel-path :image} ...] :warnings [...]}.
  Pure data transformation (no disk writes). Supports Spine 4.2 tags:
  [bone], [slot], [skin], [merge], [ignore], [origin], [mesh], [folder], [scale:x], [trim:false]."
  [{:keys [width height layers]} path-prefix]
  (let [tree (build-layer-tree layers)
        [cx cy] (or (find-origin-center tree)
                    [(/ (double width) 2.0) (/ (double height) 2.0)])
        bones (atom [{"name" "root" "x" 0.0 "y" 0.0}])
        bone-worlds (atom {"root" [0.0 0.0]})
        used-bones (atom #{"root"})
        slots (atom [])
        slot-by-name (atom {})
        used-slots (atom #{})
        skins (atom {"default" {}})
        images (atom [])
        used-paths (atom #{})
        warnings (atom [])
        ensure-slot! (fn ensure-slot! [slot-name bone-name blend opacity default-att]
                       (if (contains? @slot-by-name slot-name)
                         slot-name
                         (let [alpha-hex (format "%02x" (long (Math/round (* 255.0 (max 0.0 (min 1.0 (double opacity)))))))
                               slot-map (cond-> {"name" slot-name
                                                 "bone" bone-name
                                                 "color" (str "ffffff" alpha-hex)
                                                 "blend" blend}
                                          default-att (assoc "attachment" default-att))]
                           (swap! slots conj slot-map)
                           (swap! slot-by-name assoc slot-name slot-map)
                           (swap! used-slots conj slot-name)
                           slot-name)))
        emit-attachment! (fn emit-attachment! [att-name trimmed left top bone-name slot-name skin-name blend opacity folder-parts scale-factor as-mesh]
                           (let [[bx by] (get @bone-worlds bone-name [0.0 0.0])
                                 orig-tw (:width trimmed)
                                 orig-th (:height trimmed)
                                 scaled? (and (number? scale-factor) (not (== 1.0 (double scale-factor))))
                                 ^BufferedImage out-img (if scaled?
                                                          (scale-buffered-image (:image trimmed) (double scale-factor))
                                                          (:image trimmed))
                                 tw (.getWidth out-img)
                                 th (.getHeight out-img)
                                 wx (- (+ (double left) (/ (double orig-tw) 2.0)) cx)
                                 wy (- cy (+ (double top) (/ (double orig-th) 2.0)))
                                 lx (- wx bx)
                                 ly (- wy by)
                                 file-stem (unique-name used-paths (sanitize-filename att-name))
                                 dir-parts (cond-> []
                                             (not (string/blank? path-prefix)) (conj path-prefix)
                                             (seq folder-parts) (into folder-parts))
                                 rel-path (if (seq dir-parts)
                                            (str (string/join "/" dir-parts) "/" file-stem)
                                            file-stem)
                                 png-rel (str rel-path ".png")
                                 attachment-map
                                 (if as-mesh
                                   (let [hx (/ (double tw) 2.0)
                                         hy (/ (double th) 2.0)]
                                     {"type" "mesh"
                                      "path" rel-path
                                      "uvs" [0.0 0.0 1.0 0.0 1.0 1.0 0.0 1.0]
                                      "vertices" [(- lx hx) (+ ly hy)
                                                  (+ lx hx) (+ ly hy)
                                                  (+ lx hx) (- ly hy)
                                                  (- lx hx) (- ly hy)]
                                      "triangles" [0 1 2 0 2 3]
                                      "hull" 4
                                      "width" (double tw)
                                      "height" (double th)})
                                   {"type" "region"
                                    "path" rel-path
                                    "x" lx "y" ly
                                    "width" (double tw) "height" (double th)})]
                             (swap! images conj {:rel-path png-rel :image out-img})
                             (ensure-slot! slot-name bone-name blend opacity (when (= "default" skin-name) att-name))
                             (swap! skins assoc-in [skin-name slot-name att-name] attachment-map)))
        walk! (fn walk! [nodes parent-bone active-slot active-skin parent-opacity folder-parts parent-scale]
                (doseq [node nodes]
                  (let [tags (:tags node)]
                    (when (and (:visible node) (not (:ignore tags)) (not (:origin tags)))
                      (let [eff-opacity (* (double parent-opacity) (double (:opacity node 1.0)))
                            eff-scale (or (parse-scale-tag (:scale tags)) parent-scale)
                            node-skin (cond
                                        (string? (:skin tags)) (:skin tags)
                                        (true? (:skin tags)) (:name node)
                                        :else active-skin)
                            node-slot (cond
                                        (string? (:slot tags)) (:slot tags)
                                        (true? (:slot tags)) (:name node)
                                        :else active-slot)
                            next-folders (cond
                                           (string? (:folder tags)) (conj folder-parts (sanitize-filename (:folder tags)))
                                           (true? (:folder tags)) (conj folder-parts (sanitize-filename (:name node)))
                                           :else folder-parts)
                            as-mesh (boolean (:mesh tags))
                            no-trim (or (true? (:notrim tags))
                                        (= "false" (some-> (:trim tags) str string/lower-case)))]
                        (cond
                          (and (= :group (:kind node)) (:merge tags))
                          (when-let [merged (merge-group-layers node width height)]
                            (let [s-name (or node-slot (unique-name used-slots (:name node)))]
                              (emit-attachment! (:name node) merged (:left merged) (:top merged)
                                                parent-bone s-name node-skin (psd-blend->spine (:blend node))
                                                eff-opacity next-folders eff-scale as-mesh)))

                          (= :group (:kind node))
                          (let [next-bone (if (:bone tags)
                                            (let [b-name (unique-name used-bones (if (string? (:bone tags)) (:bone tags) (:name node)))
                                                  [px py] (get @bone-worlds parent-bone [0.0 0.0])]
                                              (swap! bones conj {"name" b-name "parent" parent-bone "x" 0.0 "y" 0.0})
                                              (swap! bone-worlds assoc b-name [px py])
                                              b-name)
                                            parent-bone)]
                            (walk! (:children node) next-bone node-slot node-skin eff-opacity next-folders eff-scale))

                          :else
                          (let [^BufferedImage img (:image node)
                                trimmed (when img
                                          (if no-trim
                                            {:image img :offset-x 0 :offset-y 0 :width (.getWidth img) :height (.getHeight img)}
                                            (trim-image img)))]
                            (when trimmed
                              (let [s-name (or node-slot (unique-name used-slots (:name node)))
                                    att-name (:name node)]
                                (emit-attachment! att-name trimmed
                                                  (+ (:left node) (:offset-x trimmed))
                                                  (+ (:top node) (:offset-y trimmed))
                                                  parent-bone s-name node-skin (psd-blend->spine (:blend node))
                                                  eff-opacity next-folders eff-scale as-mesh))))))))))]
    (walk! tree "root" nil "default" 1.0 [] 1.0)
    (when (zero? (count @images))
      (swap! warnings conj "PSD file contained no visible non-empty image layers."))
    (let [skin-list (into [{"name" "default" "attachments" (get @skins "default" {})}]
                          (keep (fn [[sk-name atts]]
                                  (when (not= "default" sk-name)
                                    {"name" sk-name "attachments" atts})))
                          (sort-by key @skins))
          source {"skeleton" {"spine" "4.2.0"
                              "x" (- cx) "y" (- cy)
                              "width" (double width) "height" (double height)
                              "fps" 30.0
                              "images" ""
                              "audio" ""}
                  "bones" @bones
                  "slots" @slots
                  "skins" skin-list
                  "animations" {}}]
      {:source source
       :images @images
       :warnings @warnings})))

(defn import-file!
  "Import an Adobe .psd file into an editable .skeleton document, extracting
  trimmed layer PNGs into a fresh project-owned directory.
  Returns {:document doc :warnings [...] :files [File ...]}."
  [file project-root]
  (let [psd-file (.getCanonicalFile (io/file file))
        root (.getCanonicalFile (io/file project-root))
        stem (-> (.getName psd-file)
                 (string/replace #"\.[^.]+$" "")
                 (string/replace #"[^\p{L}\p{N}_-]" "_"))
        image-dir (available-asset-directory root stem "images")
        path-prefix (string/replace (str (.relativize (.toPath root) (.toPath image-dir))) "\\" "/")]
    (try
      (let [parsed (parse-psd-bytes (Files/readAllBytes (.toPath psd-file)))
            {:keys [source images warnings]} (psd->spine-plan parsed path-prefix)
            files (mapv (fn [{:keys [rel-path image]}]
                          (let [out-file (.getCanonicalFile (io/file root rel-path))]
                            (when-not (.startsWith (.toPath out-file) (.toPath root))
                              (throw (ex-info "PSD layer output resolves outside the project." {:path rel-path})))
                            (fs/create-parent-directories! out-file)
                            (ImageIO/write ^BufferedImage image "png" out-file)
                            out-file))
                        images)
            doc (-> (data/import-spine-json (json/write-str source :escape-slash false))
                    (assoc :name stem)
                    (update :warnings #(into (vec %) warnings)))]
        {:document doc :warnings (vec (distinct (:warnings doc))) :files files})
      (catch Exception error
        (when (.exists image-dir)
          (fs/delete-directory! image-dir {:fail :silently}))
        (throw error)))))
