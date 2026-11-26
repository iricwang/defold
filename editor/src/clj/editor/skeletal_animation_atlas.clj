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

(ns editor.skeletal-animation-atlas
  "Pack project PNGs into portable Spine atlas pages."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as string]
            [editor.fs :as fs]
            [editor.skeletal-animation-data :as data]
            [editor.skeletal-animation-sequence :as sequence]
            [editor.skeletal-animation-textures :as textures]
            [util.coll :as coll])
  (:import [java.awt.image BufferedImage]
           [java.io File]
           [java.nio.file CopyOption Files LinkOption]
           [java.nio.file.attribute FileAttribute]
           [javax.imageio ImageIO ImageReader]))

(set! *warn-on-reflection* true)

(defn- relative-path [path]
  (when-not (and (string? path) (not (string/blank? path))
                 (not (.isAbsolute (io/file path)))
                 (not (re-find #"[:\\\r\n]" path))
                 (coll/not-any? #{"" "." ".."} (string/split path #"/" -1)))
    (throw (ex-info "Atlas image names must be safe relative paths." {:path path})))
  path)

(defn- source-images [document ^File root]
  (let [source (json/read-str (data/export-spine-json document))
        names (coll/into-> (get source "skins") (sorted-set)
                (mapcat #(coll/vals (get % "attachments")))
                (mapcat identity)
                (mapcat (fn [[name raw]]
                          (when (contains? #{"region" "mesh" "linkedmesh"} (get raw "type" "region"))
                            (let [path (relative-path (get raw "path" (get raw "name" name)))]
                              (if-let [config (sequence/decode (get raw "sequence"))]
                                (sequence/frame-paths path config)
                                [path]))))))]
    (when (coll/empty? names)
      (throw (ex-info "An atlas needs at least one image attachment." {})))
    (mapv (fn [name]
            (let [path (if (string/ends-with? (string/lower-case name) ".png") name (str name ".png"))
                  file (.getCanonicalFile (io/file root path))]
              (when-not (and (.startsWith (.toPath file) (.toPath root))
                             (Files/isRegularFile (.toPath file) (make-array LinkOption 0)))
                (throw (ex-info "Atlas image is missing or escapes the project." {:path path})))
              (with-open [stream (ImageIO/createImageInputStream file)]
                (let [readers (when stream (ImageIO/getImageReaders stream))]
                  (when-not (and readers (.hasNext readers))
                    (throw (ex-info "Atlas image is not a readable PNG." {:path path})))
                  (let [^ImageReader reader (.next readers)]
                    (try
                      (when-not (= "png" (string/lower-case (.getFormatName reader)))
                        (throw (ex-info "Atlas inputs must be PNG files." {:path path})))
                      (.setInput reader stream true true)
                      {:name name :file file :width (.getWidth reader 0) :height (.getHeight reader 0)}
                      (finally (.dispose reader))))))))
          names)))

(defn- next-pot ^long [^long n]
  (loop [p 1]
    (if (>= p n) p (recur (bit-shift-left p 1)))))

(defn- trim-buffered-image [^BufferedImage img]
  (let [w (.getWidth img)
        h (.getHeight img)
        pixels (.getRGB img 0 0 w h nil 0 w)]
    (loop [y 0 min-x w min-y h max-x -1 max-y -1]
      (if (>= y h)
        (if (<= min-x max-x)
          (let [tw (inc (- max-x min-x))
                th (inc (- max-y min-y))]
            {:image (.getSubimage img min-x min-y tw th)
             :width tw :height th
             :orig-width w :orig-height h
             ;; Spine atlas offset is measured from bottom-left.
             :offset-x min-x
             :offset-y (- h (+ min-y th))})
          {:image (BufferedImage. 1 1 BufferedImage/TYPE_INT_ARGB)
           :width 1 :height 1
           :orig-width w :orig-height h
           :offset-x 0 :offset-y 0})
        (let [[nx ny rx ry]
              (loop [x 0 lx min-x ly min-y hx max-x hy max-y]
                (if (>= x w)
                  [lx ly hx hy]
                  (let [a (unsigned-bit-shift-right (aget pixels (+ (* y w) x)) 24)]
                    (if (pos? a)
                      (recur (inc x) (min lx x) (min ly y) (max hx x) (max hy y))
                      (recur (inc x) lx ly hx hy)))))]
          (recur (inc y) (long nx) (long ny) (long rx) (long ry)))))))

(defn- premultiply-argb ^long [^long argb]
  (let [a (bit-and (unsigned-bit-shift-right argb 24) 0xFF)]
    (if (= 255 a)
      argb
      (if (zero? a)
        0
        (let [r (quot (+ (* (bit-and (unsigned-bit-shift-right argb 16) 0xFF) a) 127) 255)
              g (quot (+ (* (bit-and (unsigned-bit-shift-right argb 8) 0xFF) a) 127) 255)
              b (quot (+ (* (bit-and argb 0xFF) a) 127) 255)]
          (unchecked-int (bit-or (bit-shift-left a 24)
                                 (bit-shift-left r 16)
                                 (bit-shift-left g 8)
                                 b)))))))

(defn- pack-pages [images width height margin rotate? pot?]
  ;; Height-sorted shelves with optional 90-deg rotation to reduce shelf height
  ;; and optional power-of-two page sizing.
  (let [oriented (mapv (fn [img]
                         (if (and rotate? (> (:height img) (:width img)))
                           (assoc img :rotated true :packed-width (:height img) :packed-height (:width img))
                           (assoc img :rotated false :packed-width (:width img) :packed-height (:height img))))
                       images)
        sorted (sort-by (juxt (comp - :packed-height) (comp - :packed-width) :name) oriented)
        finalize-page (fn [p]
                        (if pot?
                          (-> p
                              (update :width #(min width (next-pot (max 1 (long %)))))
                              (update :height #(min height (next-pot (max 1 (long %))))))
                          p))]
    (loop [remaining (vec sorted) cursor 0 x 0 y 0 row-height 0
           page {:regions [] :width 0 :height 0} pages []]
      (if (= cursor (count remaining))
        (cond-> pages (pos? (count (:regions page))) (conj (finalize-page page)))
        (let [image (get remaining cursor)
              pw (long (:packed-width image))
              ph (long (:packed-height image))
              cell-width (long (+ pw (* 2 margin)))
              cell-height (long (+ ph (* 2 margin)))]
          (when (or (> cell-width width) (> cell-height height))
            (throw (ex-info "An image plus its padding exceeds the atlas page."
                            {:image (:name image) :width (:width image) :height (:height image)
                             :page-width width :page-height height})))
          (cond
            (> (+ x cell-width) width)
            (recur remaining cursor 0 (+ y row-height) 0 page pages)

            (> (+ y cell-height) height)
            (recur remaining cursor 0 0 0 {:regions [] :width 0 :height 0} (conj pages (finalize-page page)))

            :else
            (recur remaining (inc cursor) (+ x cell-width) y (max row-height cell-height)
                   (-> page
                       (update :width max (+ x cell-width))
                       (update :height max (+ y cell-height))
                       (update :regions conj (assoc image :x (+ x margin) :y (+ y margin))))
                   pages)))))))

(defn- write-page! [^File target {:keys [width height regions]} extrude pma?]
  (let [page (BufferedImage. (int width) (int height) BufferedImage/TYPE_INT_ARGB)]
    (doseq [{:keys [file x y width height packed-width packed-height rotated name
                    source-width source-height scale trimmed-image]} regions]
      (let [^BufferedImage base-image
            (if trimmed-image
              trimmed-image
              (let [^BufferedImage loaded (ImageIO/read ^File file)]
                (when-not (and loaded (= source-width (.getWidth loaded)) (= source-height (.getHeight loaded)))
                  (throw (ex-info "An atlas image changed while exporting." {:image name})))
                (textures/resize-image loaded scale)))
            src-w (.getWidth base-image)
            src-h (.getHeight base-image)
            ^ints src-pixels (.getRGB base-image 0 0 src-w src-h nil 0 src-w)
            pw (int (or packed-width width))
            ph (int (or packed-height height))
            ^ints packed-pixels
            (if-not rotated
              src-pixels
              ;; Rotate 90 deg CCW into (H x W): packed(px, py) = src(W - 1 - py, px)
              (let [rot (int-array (* pw ph))]
                (dotimes [py ph]
                  (dotimes [px pw]
                    (let [sx (- (dec src-w) py)
                          sy px]
                      (aset-int rot (+ px (* py pw))
                                (aget src-pixels (+ sx (* sy src-w)))))))
                rot))]
        ;; Duplicate edge pixels around each rectangle. Transparent padding
        ;; outside this band separates regions for linear filtering.
        (dotimes [dy (+ ph (* 2 extrude))]
          (dotimes [dx (+ pw (* 2 extrude))]
            (let [source-x (max 0 (min (dec pw) (- dx extrude)))
                  source-y (max 0 (min (dec ph) (- dy extrude)))
                  raw-px (aget packed-pixels (+ source-x (* source-y pw)))
                  px (if pma? (int (premultiply-argb raw-px)) raw-px)]
              (.setRGB page (+ (int x) (- dx (int extrude))) (+ (int y) (- dy (int extrude))) px))))))
    (when-not (ImageIO/write page "png" target)
      (throw (ex-info "PNG encoder unavailable." {})))))

(defn- atlas-text [pages pma?]
  (coll/join-to-string
    "\n"
    (mapv (fn [{:keys [file width height regions]}]
            (str file "\nsize: " width ", " height
                 "\nformat: RGBA8888\nfilter: Linear, Linear\nrepeat: none\npma: " (if pma? "true" "false") "\n"
                 (coll/join-to-string
                   (mapv (fn [{:keys [name x y width height orig-width orig-height offset-x offset-y rotated]}]
                           (str name "\n  rotate: " (if rotated "90" "false")
                                "\n  xy: " x ", " y
                                "\n  size: " width ", " height
                                "\n  orig: " (or orig-width width) ", " (or orig-height height)
                                "\n  offset: " (or offset-x 0) ", " (or offset-y 0)
                                "\n  index: -1\n")) regions))))
          pages)))

(defn export!
  "Write Spine .atlas and PNG pages into a NEW directory atomically.
  Options: :page-width/:page-height (1024), :padding (2), :extrude (1),
  :trim (false), :rotate (false), :pma (false), :pot (false).
  Returned region names match every source attachment and numbered frame."
  [document project-root destination options]
  (let [{:keys [page-width page-height padding extrude trim rotate pma pot]}
        (merge {:page-width 1024 :page-height 1024 :padding 2 :extrude 1
                :trim false :rotate false :pma false :pot false} options)
        _ (when-not (and (integer? page-width) (integer? page-height)
                         (<= 1 page-width 8192) (<= 1 page-height 8192)
                         (integer? padding) (<= 0 padding 64)
                         (integer? extrude) (<= 0 extrude 16))
            (throw (ex-info "Atlas pages must be 1–8192 px; padding 0–64 and edge bleed 0–16." {})))
        root (.getCanonicalFile (io/file project-root))
        target (.getCanonicalFile (io/file destination))
        parent (.getParentFile target)
        _ (when (or (.exists target) (not (.isDirectory parent)))
            (throw (ex-info "Choose a new atlas directory with an existing parent." {:directory (str target)})))
        factor (textures/scale document)
        images (mapv (fn [{:keys [file width height] :as image}]
                       (let [[w h] (textures/dimensions width height factor)]
                         (if trim
                           (let [^BufferedImage loaded (textures/resize-image (ImageIO/read ^File file) factor)
                                 trimmed (trim-buffered-image loaded)]
                             (assoc image
                               :source-width width :source-height height
                               :width (:width trimmed) :height (:height trimmed)
                               :orig-width (:orig-width trimmed) :orig-height (:orig-height trimmed)
                               :offset-x (:offset-x trimmed) :offset-y (:offset-y trimmed)
                               :trimmed-image (:image trimmed)
                               :scale factor))
                           (assoc image :source-width width :source-height height
                                  :width w :height h :orig-width w :orig-height h
                                  :offset-x 0 :offset-y 0 :scale factor))))
                     (source-images document root))
        packed (pack-pages images page-width page-height (+ padding extrude) (boolean rotate) (boolean pot))
        pages (mapv (fn [index page] (assoc page :file (format "page-%03d.png" (inc index)))) (range (count packed)) packed)
        staging (.toFile (Files/createTempDirectory (.toPath parent) ".spine-atlas-" (make-array FileAttribute 0)))]
    (try
      (doseq [page pages] (write-page! (io/file staging (:file page)) page extrude (boolean pma)))
      (spit (io/file staging "textures.atlas") (atlas-text pages (boolean pma)))
      (Files/move (.toPath staging) (.toPath target) (make-array CopyOption 0))
      {:directory (.getPath target)
       :atlas (.getPath (io/file target "textures.atlas"))
       :pma (boolean pma)
       :pages (mapv #(select-keys % [:file :width :height]) pages)
       :regions (coll/into-> pages {}
                  (mapcat (fn [{:keys [file regions]}]
                            (mapv (fn [region]
                                    [(:name region)
                                     (assoc (select-keys region [:x :y :width :height :orig-width :orig-height :offset-x :offset-y :rotated])
                                       :page file)])
                                  regions))))
       :files (into [(io/file target "textures.atlas")] (mapv #(io/file target (:file %)) pages))}
      (finally
        (when (.exists staging) (fs/delete-directory! staging {:fail :silently}))))))

;; ---------------------------------------------------------------------------
;; Spine 3.8 & 4.x .atlas parser and region slicer (for .skel + .atlas import)
;; ---------------------------------------------------------------------------

(defn- parse-int-list [s]
  (mapv #(Long/parseLong (string/trim %)) (string/split (string/trim s) #",")))

(defn- parse-rotate-degrees [v]
  (let [s (string/lower-case (string/trim (str v)))]
    (cond
      (= "true" s) 90
      (= "false" s) 0
      :else (try (long (Long/parseLong s)) (catch Exception _ 0)))))

(defn parse-spine-atlas
  "Parse Spine 3.8 or 4.x .atlas text into a vector of page maps:
  [{:file string :size [w h] :pma boolean :regions [{:name :x :y :width :height :orig-width :orig-height :offset-x :offset-y :degrees :index}]}]."
  [^String atlas-text]
  (let [lines (string/split-lines (or atlas-text ""))]
    (loop [idx 0
           pages []
           cur-page nil
           cur-region nil]
      (if (>= idx (count lines))
        (let [final-page (if (and cur-page cur-region)
                           (update cur-page :regions conj cur-region)
                           cur-page)]
          (cond-> pages final-page (conj final-page)))
        (let [raw (nth lines idx)
              trimmed (string/trim raw)]
          (cond
            (string/blank? trimmed)
            (let [closed-page (when cur-page
                                (cond-> cur-page cur-region (update :regions conj cur-region)))]
              (recur (inc idx) (cond-> pages closed-page (conj closed-page)) nil nil))

            (nil? cur-page)
            (recur (inc idx) pages {:file trimmed :size nil :pma false :regions []} nil)

            (string/includes? trimmed ":")
            (let [colon (.indexOf trimmed (int \:))
                  k (string/lower-case (string/trim (subs trimmed 0 colon)))
                  v (string/trim (subs trimmed (inc colon)))]
              (if (nil? cur-region)
                (let [next-page (case k
                                  "size" (assoc cur-page :size (parse-int-list v))
                                  "pma" (assoc cur-page :pma (= "true" (string/lower-case v)))
                                  cur-page)]
                  (recur (inc idx) pages next-page nil))
                (let [next-reg (case k
                                 "bounds" (let [[x y w h] (parse-int-list v)]
                                            (assoc cur-region :x x :y y :width w :height h
                                                   :orig-width (or (:orig-width cur-region) w)
                                                   :orig-height (or (:orig-height cur-region) h)))
                                 "offsets" (let [[ox oy ow oh] (parse-int-list v)]
                                             (assoc cur-region :offset-x ox :offset-y oy :orig-width ow :orig-height oh))
                                 "xy" (let [[x y] (parse-int-list v)] (assoc cur-region :x x :y y))
                                 "size" (let [[w h] (parse-int-list v)]
                                          (assoc cur-region :width w :height h
                                                 :orig-width (or (:orig-width cur-region) w)
                                                 :orig-height (or (:orig-height cur-region) h)))
                                 "orig" (let [[ow oh] (parse-int-list v)] (assoc cur-region :orig-width ow :orig-height oh))
                                 "offset" (let [[ox oy] (parse-int-list v)] (assoc cur-region :offset-x ox :offset-y oy))
                                 "rotate" (assoc cur-region :degrees (parse-rotate-degrees v))
                                 "index" (assoc cur-region :index (Long/parseLong v))
                                 cur-region)]
                  (recur (inc idx) pages cur-page next-reg))))

            :else
            ;; New region header line
            (let [next-page (cond-> cur-page cur-region (update :regions conj cur-region))
                  new-reg {:name trimmed :x 0 :y 0 :width 0 :height 0
                           :orig-width nil :orig-height nil :offset-x 0 :offset-y 0 :degrees 0 :index -1}]
              (recur (inc idx) pages next-page new-reg))))))))

(defn- unrotate-region
  ^BufferedImage [^BufferedImage sheet {:keys [x y width height degrees]}]
  (let [w (int width)
        h (int height)
        deg (int (mod (long (or degrees 0)) 360))]
    (condp == deg
      90
      ;; Stored 90 deg CCW as (h x w): dst(dx, dy) = packed(dy, w - 1 - dx)
      (let [sub (.getSubimage sheet (int x) (int y) h w)
            dst (BufferedImage. w h BufferedImage/TYPE_INT_ARGB)]
        (dotimes [dy h]
          (dotimes [dx w]
            (.setRGB dst dx dy (.getRGB sub dy (- (dec w) dx)))))
        dst)

      270
      ;; Stored 90 deg CW as (h x w): dst(dx, dy) = packed(h - 1 - dy, dx)
      (let [sub (.getSubimage sheet (int x) (int y) h w)
            dst (BufferedImage. w h BufferedImage/TYPE_INT_ARGB)]
        (dotimes [dy h]
          (dotimes [dx w]
            (.setRGB dst dx dy (.getRGB sub (- (dec h) dy) dx))))
        dst)

      180
      (let [sub (.getSubimage sheet (int x) (int y) w h)
            dst (BufferedImage. w h BufferedImage/TYPE_INT_ARGB)]
        (dotimes [dy h]
          (dotimes [dx w]
            (.setRGB dst dx dy (.getRGB sub (- (dec w) dx) (- (dec h) dy)))))
        dst)

      (.getSubimage sheet (int x) (int y) w h))))

(defn slice-spine-atlas!
  "Slice a Spine 3.8/4.x .atlas file and its companion page PNG(s) into individual
  PNG files inside target-dir, restoring rotated and trimmed regions.
  Returns {:files [File ...] :region-files {region-name -> File}}."
  [^File atlas-file ^File target-dir]
  (let [atlas-file (.getCanonicalFile atlas-file)
        atlas-dir (.getParentFile atlas-file)
        pages (parse-spine-atlas (slurp atlas-file))
        written (atom [])
        by-name (atom {})]
    (doseq [{:keys [file regions]} pages]
      (let [page-path (relative-path (string/replace file "\\" "/"))
            page-file (.getCanonicalFile (io/file atlas-dir page-path))
            _ (when-not (and (.startsWith (.toPath page-file) (.toPath atlas-dir)) (.isFile page-file))
                (throw (ex-info "Spine atlas page PNG is missing or unsafe." {:atlas (str atlas-file) :page file})))
            ^BufferedImage sheet (ImageIO/read page-file)]
        (when-not sheet
          (throw (ex-info "Unable to decode Spine atlas page PNG." {:page (str page-file)})))
        (doseq [reg regions
                :when (and (pos? (long (:width reg 0))) (pos? (long (:height reg 0))))]
          (let [reg-name (relative-path (string/replace (:name reg) "\\" "/"))
                ^BufferedImage unrot (unrotate-region sheet reg)
                ow (int (or (:orig-width reg) (:width reg)))
                oh (int (or (:orig-height reg) (:height reg)))
                ox (int (or (:offset-x reg) 0))
                oy (int (or (:offset-y reg) 0))
                w (int (:width reg))
                h (int (:height reg))
                ^BufferedImage final-img
                (if (and (= ow w) (= oh h) (zero? ox) (zero? oy))
                  unrot
                  (let [canvas (BufferedImage. ow oh BufferedImage/TYPE_INT_ARGB)
                        g (.createGraphics canvas)
                        top-y (max 0 (- oh h oy))]
                    (try
                      (.drawImage g unrot ox top-y nil)
                      (finally (.dispose g)))
                    canvas))
                rel-png (if (string/ends-with? (string/lower-case reg-name) ".png") reg-name (str reg-name ".png"))
                out-file (.getCanonicalFile (io/file target-dir rel-png))]
            (when-not (.startsWith (.toPath out-file) (.toPath (.getCanonicalFile target-dir)))
              (throw (ex-info "Sliced Spine atlas region escapes target directory." {:region reg-name})))
            (fs/create-parent-directories! out-file)
            (ImageIO/write final-img "png" out-file)
            (swap! written conj out-file)
            (swap! by-name assoc reg-name out-file)))))
    {:files @written :region-files @by-name}))
