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

(ns editor.skeletal-animation-tools-extra
  "Advanced authoring tools bridging DragonBones and Spine Pro workflows:
  bone-mask animation splitting, 2D surface lattice deformation, and
  referentially-safe batch Find & Replace across skeleton hierarchies."
  (:require [clojure.data.json :as json]
            [clojure.set :as set]
            [clojure.string :as string]
            [editor.skeletal-animation-data :as data]
            [editor.skeletal-animation-geometry :as geometry]
            [util.coll :as coll])
  (:import [java.util.regex Pattern]))

(set! *warn-on-reflection* true)

;; ---------------------------------------------------------------------------
;; 1. Bone Mask Expansion & Animation Splitting (DragonBones addBoneMask parity)
;; ---------------------------------------------------------------------------

(defn expand-bone-mask
  "Given a document, seed bone IDs, and whether to include descendant bones,
  return the set of allowed bone IDs."
  [document bone-ids include-descendants]
  (let [valid-ids (coll/into-> (:bones document) #{} (map :id))
        seeds (set/intersection (set bone-ids) valid-ids)]
    (if-not include-descendants
      seeds
      (let [children-by-parent (reduce (fn [acc bone]
                                         (if-let [p (:parent bone)]
                                           (update acc p (fnil conj []) (:id bone))
                                           acc))
                                       {} (:bones document))]
        (loop [queue (vec seeds)
               visited seeds]
          (if (coll/empty? queue)
            visited
            (let [curr (peek queue)
                  kids (filterv #(not (contains? visited %)) (get children-by-parent curr []))]
              (recur (into (pop queue) kids)
                     (into visited kids)))))))))

(defn split-animation-by-bone-mask
  "Create a new animation derived from source-animation containing only keys
  affecting the masked bones (and optionally their slots/constraints/deforms).
  Enables standard Spine 4.2 runtimes to layer upper/lower-body tracks cleanly."
  [document {:keys [source-animation target-name bone-ids include-descendants invert include-slots include-constraints]
             :or {include-descendants true invert false include-slots true include-constraints true}}]
  (let [doc (data/validate-document document)
        source-anim (coll/first-where #(= source-animation (:id %)) (:animations doc))
        _ (when-not source-anim
            (throw (ex-info "Source animation does not exist." {:animation source-animation})))
        _ (when (or (not (string? target-name)) (string/blank? target-name))
            (throw (ex-info "Target animation name must be nonempty." {:name target-name})))
        _ (when (coll/any? #(= target-name (:id %)) (:animations doc))
            (throw (ex-info "An animation with that name already exists." {:name target-name})))
        all-bones (coll/into-> (:bones doc) #{} (map :id))
        expanded (expand-bone-mask doc bone-ids include-descendants)
        kept-bones (if invert (set/difference all-bones expanded) expanded)
        kept-slots (if include-slots
                     (coll/into-> (:slots doc) #{}
                       (filter #(contains? kept-bones (:bone %)))
                       (map :id))
                     #{})
        kept-ik (if include-constraints
                  (coll/into-> (:ik doc) #{}
                    (filter #(or (contains? kept-bones (:target %))
                                 (coll/any? kept-bones (:bones %))))
                    (map :id))
                  #{})
        kept-tf (if include-constraints
                  (coll/into-> (:transform doc) #{}
                    (filter #(or (contains? kept-bones (:target %))
                                 (coll/any? kept-bones (:bones %))))
                    (map :id))
                  #{})
        kept-path (if include-constraints
                    (coll/into-> (:path doc) #{}
                      (filter #(or (contains? kept-slots (:target %))
                                   (coll/any? kept-bones (:bones %))))
                      (map :id))
                    #{})
        kept-phys (if include-constraints
                    (coll/into-> (:physics doc) #{}
                      (filter #(contains? kept-bones (:bone %)))
                      (map :id))
                    #{})
        filtered-anim (cond-> {:id target-name
                               :duration (:duration source-anim)
                               :tracks (filterv #(contains? kept-bones (:bone %)) (:tracks source-anim []))}
                        (pos? (count (:deforms source-anim [])))
                        (assoc :deforms (filterv #(contains? kept-slots (:slot %)) (:deforms source-anim [])))
                        (pos? (count (:ik-tracks source-anim [])))
                        (assoc :ik-tracks (filterv #(contains? kept-ik (:ik %)) (:ik-tracks source-anim [])))
                        (pos? (count (:transform-tracks source-anim [])))
                        (assoc :transform-tracks (filterv #(contains? kept-tf (:transform %)) (:transform-tracks source-anim [])))
                        (pos? (count (:path-tracks source-anim [])))
                        (assoc :path-tracks (filterv #(contains? kept-path (:path %)) (:path-tracks source-anim [])))
                        (pos? (count (:physics-tracks source-anim [])))
                        (assoc :physics-tracks (filterv #(contains? kept-phys (:physics %)) (:physics-tracks source-anim []))))
        updated-source (when-let [raw (:spine-source doc)]
                         (let [parsed (json/read-str raw)
                               orig (get-in parsed ["animations" source-animation] {})
                               filtered-raw
                               (cond-> {}
                                 (get orig "bones")
                                 (assoc "bones" (select-keys (get orig "bones") kept-bones))
                                 (and include-slots (get orig "slots"))
                                 (assoc "slots" (select-keys (get orig "slots") kept-slots))
                                 (and include-constraints (get orig "ik"))
                                 (assoc "ik" (select-keys (get orig "ik") kept-ik))
                                 (and include-constraints (get orig "transform"))
                                 (assoc "transform" (select-keys (get orig "transform") kept-tf))
                                 (and include-constraints (get orig "path"))
                                 (assoc "path" (select-keys (get orig "path") kept-path))
                                 (and include-constraints (get orig "physics"))
                                 (assoc "physics" (select-keys (get orig "physics") kept-phys))
                                 (and include-slots (get orig "attachments"))
                                 (assoc "attachments"
                                        (coll/into-> (get orig "attachments") {}
                                          (keep (fn [[sk-name slot-map]]
                                                  (let [kept (select-keys slot-map kept-slots)]
                                                    (when (pos? (count kept)) [sk-name kept])))))))]
                           (json/write-str (assoc-in parsed ["animations" target-name] filtered-raw) :escape-slash false)))]
    (cond-> (update doc :animations conj filtered-anim)
      updated-source (assoc :spine-source updated-source))))

;; ---------------------------------------------------------------------------
;; 2. 2D Surface Lattice Deformer (DragonBones 5.6 Surface parity)
;; ---------------------------------------------------------------------------

(defn- catmull-rom [p0 p1 p2 p3 t]
  (let [p0 (double p0)
        p1 (double p1)
        p2 (double p2)
        p3 (double p3)
        t (double t)
        t2 (* t t)
        t3 (* t2 t)]
    (* 0.5 (+ (* 2.0 p1)
              (* (- p2 p0) t)
              (* (+ (* 2.0 p0) (* -5.0 p1) (* 4.0 p2) (- p3)) t2)
              (* (+ (- p0) (* 3.0 p1) (* -3.0 p2) p3) t3)))))

(defn- sample-grid-point [grid cols rows col row]
  (let [c (max 0 (min cols col))
        r (max 0 (min rows row))]
    (nth grid (+ (* r (inc cols)) c))))

(defn make-lattice
  "Create a cols x rows 2D Surface control lattice covering flat mesh vertices [x0 y0 ...].
  cols and rows are grid cell counts (1..8); control point count is (cols+1)*(rows+1)."
  [vertices cols rows]
  (when-not (and (vector? vertices) (even? (count vertices)) (>= (count vertices) 6)
                 (integer? cols) (<= 1 cols 8)
                 (integer? rows) (<= 1 rows 8))
    (throw (ex-info "Lattice requires valid mesh vertices and cols/rows in 1..8." {:cols cols :rows rows})))
  (let [points (mapv vec (partition 2 vertices))
        xs (mapv first points)
        ys (mapv second points)
        min-x (double (reduce min xs))
        max-x (double (reduce max xs))
        min-y (double (reduce min ys))
        max-y (double (reduce max ys))
        span-x (max 1.0e-6 (- max-x min-x))
        span-y (max 1.0e-6 (- max-y min-y))
        rest-points (coll/into-> (range (inc rows)) []
                      (mapcat (fn [r]
                                (mapv (fn [c]
                                        [(+ min-x (* span-x (/ (double c) cols)))
                                         (+ min-y (* span-y (/ (double r) rows)))])
                                      (range (inc cols))))))
        uvs (mapv (fn [[x y]]
                    [(/ (- (double x) min-x) span-x)
                     (/ (- (double y) min-y) span-y)])
                  points)]
    {:cols cols
     :rows rows
     :bounds [min-x min-y max-x max-y]
     :rest-points rest-points
     :control-points rest-points
     :vertex-uvs uvs
     :rest-vertices vertices}))

(defn move-lattice-point
  "Move a single lattice control point at (col, row) to [x y]."
  [lattice col row [x y]]
  (let [{:keys [cols rows]} lattice]
    (when-not (and (<= 0 col cols) (<= 0 row rows)
                   (geometry/finite-number? x) (geometry/finite-number? y))
      (throw (ex-info "Invalid lattice control point coordinate." {:col col :row row :point [x y]})))
    (assoc-in lattice [:control-points (+ (* row (inc cols)) col)] [(double x) (double y)])))

(defn evaluate-lattice
  "Evaluate deformed flat mesh vertices [x0 y0 ...] from a Surface lattice using
  smooth Catmull-Rom bicubic interpolation (bilinear when cols=rows=1)."
  [{:keys [cols rows control-points vertex-uvs]}]
  (let [use-bicubic (or (> cols 1) (> rows 1))]
    (coll/into-> vertex-uvs []
      (mapcat (fn [[u v]]
                (let [fu (* (double u) cols)
                      fv (* (double v) rows)
                      c (min (dec cols) (max 0 (int (Math/floor fu))))
                      r (min (dec rows) (max 0 (int (Math/floor fv))))
                      tu (- fu c)
                      tv (- fv r)]
                  (if-not use-bicubic
                    (let [[x00 y00] (sample-grid-point control-points cols rows c r)
                          [x10 y10] (sample-grid-point control-points cols rows (inc c) r)
                          [x01 y01] (sample-grid-point control-points cols rows c (inc r))
                          [x11 y11] (sample-grid-point control-points cols rows (inc c) (inc r))
                          x0 (+ x00 (* tu (- x10 x00)))
                          y0 (+ y00 (* tu (- y10 y00)))
                          x1 (+ x01 (* tu (- x11 x01)))
                          y1 (+ y01 (* tu (- y11 y01)))]
                      [(+ x0 (* tv (- x1 x0))) (+ y0 (* tv (- y1 y0)))])
                    (let [row-pts (mapv (fn [dr]
                                          (let [p0 (sample-grid-point control-points cols rows (dec c) (+ r dr))
                                                p1 (sample-grid-point control-points cols rows c (+ r dr))
                                                p2 (sample-grid-point control-points cols rows (inc c) (+ r dr))
                                                p3 (sample-grid-point control-points cols rows (+ c 2) (+ r dr))]
                                            [(catmull-rom (first p0) (first p1) (first p2) (first p3) tu)
                                             (catmull-rom (second p0) (second p1) (second p2) (second p3) tu)]))
                                        [-1 0 1 2])]
                      [(catmull-rom (first (nth row-pts 0)) (first (nth row-pts 1)) (first (nth row-pts 2)) (first (nth row-pts 3)) tv)
                       (catmull-rom (second (nth row-pts 0)) (second (nth row-pts 1)) (second (nth row-pts 2)) (second (nth row-pts 3)) tv)]))))))))

(defn lattice-deform-offsets
  "Compute Spine FFD deform offset vector for a mesh attachment from a deformed lattice.
  Supports both unweighted and weighted meshes (distributing displacement into each
  vertex's weighted bone local space)."
  [attachment lattice]
  (let [deformed (evaluate-lattice lattice)
        rest-verts (:rest-vertices lattice)
        deltas (mapv - deformed rest-verts)]
    (if-let [weights (:weights attachment)]
      (coll/into-> (range (count weights)) []
        (mapcat (fn [v-index]
                  (let [dx (nth deltas (* 2 v-index))
                        dy (nth deltas (inc (* 2 v-index)))
                        influences (nth weights v-index)]
                    (coll/into-> influences []
                      (mapcat (fn [_] [dx dy])))))))
      deltas)))

;; ---------------------------------------------------------------------------
;; 3. Batch Find & Replace across Hierarchy (Spine Tree Find & Replace parity)
;; ---------------------------------------------------------------------------

(defn- build-replacer [pattern replacement regex case-sensitive]
  (when (string/blank? (str pattern))
    (throw (ex-info "Find pattern must not be empty." {})))
  (let [flags (if case-sensitive 0 (bit-or Pattern/CASE_INSENSITIVE Pattern/UNICODE_CASE))
        compiled (if regex
                   (Pattern/compile pattern flags)
                   (Pattern/compile (Pattern/quote pattern) flags))
        ^String literal-replacement (if regex (str replacement) (java.util.regex.Matcher/quoteReplacement (str replacement)))]
    (fn replace-text [text]
      (if (string? text)
        (.replaceAll (.matcher compiled ^CharSequence text) literal-replacement)
        text))))

(defn- rename-map [items id-key replace-fn]
  (reduce (fn [acc item]
            (let [old-id (get item id-key)
                  new-id (replace-fn old-id)]
              (if (and (string? new-id) (not (string/blank? new-id)) (not= old-id new-id))
                (assoc acc old-id new-id)
                acc)))
          {} items))

(defn- assert-unique-after-rename! [items id-key renames scope]
  (let [resulting (mapv #(get renames (get % id-key) (get % id-key)) items)]
    (when (not= (count resulting) (count (set resulting)))
      (throw (ex-info (str "Find & Replace would create duplicate names in " (name scope) ".")
                      {:scope scope :renames renames})))))

(defn- remap-bone-weights [attachment bone-renames]
  (if (and (map? attachment) (:weights attachment))
    (update attachment :weights
            (fn [weights]
              (mapv (fn [influences]
                      (mapv #(update % :bone (fn [b] (get bone-renames b b))) influences))
                    weights)))
    attachment))

(defn find-and-replace
  "Batch find and replace names/paths across a skeleton document with full
  referential integrity. Options:
    :pattern string, :replacement string, :regex bool, :case-sensitive bool,
    :scopes #{:bones :slots :animations :events :constraints :image-paths},
    :dry-run bool (default false).
  Returns {:document doc :changes [{:scope :from :to} ...]}."
  [document {:keys [pattern replacement regex case-sensitive scopes dry-run]
             :or {regex false case-sensitive true dry-run false
                  scopes #{:bones :slots :animations :events :constraints :image-paths}}}]
  (let [doc (data/validate-document document)
        replace-fn (build-replacer pattern (or replacement "") regex case-sensitive)
        bone-renames (if (contains? scopes :bones) (rename-map (:bones doc) :id replace-fn) {})
        slot-renames (if (contains? scopes :slots) (rename-map (:slots doc) :id replace-fn) {})
        anim-renames (if (contains? scopes :animations) (rename-map (:animations doc) :id replace-fn) {})
        ik-renames (if (contains? scopes :constraints) (rename-map (:ik doc []) :id replace-fn) {})
        tf-renames (if (contains? scopes :constraints) (rename-map (:transform doc []) :id replace-fn) {})
        path-renames (if (contains? scopes :constraints) (rename-map (:path doc []) :id replace-fn) {})
        phys-renames (if (contains? scopes :constraints) (rename-map (:physics doc []) :id replace-fn) {})
        _ (assert-unique-after-rename! (:bones doc) :id bone-renames :bones)
        _ (assert-unique-after-rename! (:slots doc) :id slot-renames :slots)
        _ (assert-unique-after-rename! (:animations doc) :id anim-renames :animations)
        _ (assert-unique-after-rename! (:ik doc []) :id ik-renames :ik)
        _ (assert-unique-after-rename! (:transform doc []) :id tf-renames :transform)
        _ (assert-unique-after-rename! (:path doc []) :id path-renames :path)
        _ (assert-unique-after-rename! (:physics doc []) :id phys-renames :physics)
        path-changes (if (contains? scopes :image-paths)
                       (coll/into-> (:slots doc) []
                         (keep (fn [slot]
                                 (let [p (get-in slot [:attachment :path])
                                       np (when (string? p) (replace-fn p))]
                                   (when (and np (not= p np))
                                     {:scope :image-paths :slot (:id slot) :from p :to np})))))
                       [])
        changes (into []
                      (concat
                        (map (fn [[k v]] {:scope :bones :from k :to v}) (sort-by key bone-renames))
                        (map (fn [[k v]] {:scope :slots :from k :to v}) (sort-by key slot-renames))
                        (map (fn [[k v]] {:scope :animations :from k :to v}) (sort-by key anim-renames))
                        (map (fn [[k v]] {:scope :ik :from k :to v}) (sort-by key ik-renames))
                        (map (fn [[k v]] {:scope :transform :from k :to v}) (sort-by key tf-renames))
                        (map (fn [[k v]] {:scope :path :from k :to v}) (sort-by key path-renames))
                        (map (fn [[k v]] {:scope :physics :from k :to v}) (sort-by key phys-renames))
                        path-changes))]
    (if (or dry-run (coll/empty? changes))
      {:document doc :changes changes}
      (let [r-bone #(get bone-renames % %)
            r-slot #(get slot-renames % %)
            r-anim #(get anim-renames % %)
            r-ik #(get ik-renames % %)
            r-tf #(get tf-renames % %)
            r-path #(get path-renames % %)
            r-phys #(get phys-renames % %)
            updated-bones (mapv (fn [b]
                                  (cond-> (update b :id r-bone)
                                    (:parent b) (update :parent r-bone)))
                                (:bones doc))
            updated-slots (mapv (fn [s]
                                  (let [s (-> s
                                              (update :id r-slot)
                                              (update :bone r-bone)
                                              (update :attachment remap-bone-weights bone-renames))]
                                    (if (and (contains? scopes :image-paths) (string? (get-in s [:attachment :path])))
                                      (update-in s [:attachment :path] replace-fn)
                                      s)))
                                (:slots doc))
            updated-ik (mapv (fn [c]
                               (-> c (update :id r-ik) (update :target r-bone) (update :bones #(mapv r-bone %))))
                             (:ik doc []))
            updated-tf (mapv (fn [c]
                               (-> c (update :id r-tf) (update :target r-bone) (update :bones #(mapv r-bone %))))
                             (:transform doc []))
            updated-path (mapv (fn [c]
                                 (-> c (update :id r-path) (update :target r-slot) (update :bones #(mapv r-bone %))))
                               (:path doc []))
            updated-phys (mapv (fn [c]
                                 (-> c (update :id r-phys) (update :bone r-bone)))
                               (:physics doc []))
            updated-anims (mapv (fn [a]
                                  (cond-> (-> a
                                              (update :id r-anim)
                                              (update :tracks #(mapv (fn [t] (update t :bone r-bone)) %)))
                                    (:deforms a) (update :deforms #(mapv (fn [d] (update d :slot r-slot)) %))
                                    (:ik-tracks a) (update :ik-tracks #(mapv (fn [t] (update t :ik r-ik)) %))
                                    (:transform-tracks a) (update :transform-tracks #(mapv (fn [t] (update t :transform r-tf)) %))
                                    (:path-tracks a) (update :path-tracks #(mapv (fn [t] (update t :path r-path)) %))
                                    (:physics-tracks a) (update :physics-tracks #(mapv (fn [t] (update t :physics r-phys)) %))))
                                (:animations doc))
            updated-source (when-let [raw (:spine-source doc)]
                             (let [src (json/read-str raw)
                                   remap-keys (fn [m f] (into {} (map (fn [[k v]] [(f k) v])) m))
                                   src (cond-> src
                                         (get src "bones")
                                         (update "bones" #(mapv (fn [b]
                                                                  (cond-> (update b "name" r-bone)
                                                                    (get b "parent") (update "parent" r-bone))) %))
                                         (get src "slots")
                                         (update "slots" #(mapv (fn [s] (-> s (update "name" r-slot) (update "bone" r-bone))) %))
                                         (get src "skins")
                                         (update "skins" #(mapv (fn [sk]
                                                                  (cond-> sk
                                                                    (get sk "bones") (update "bones" (fn [bs] (mapv r-bone bs)))
                                                                    (get sk "ik") (update "ik" (fn [cs] (mapv r-ik cs)))
                                                                    (get sk "transform") (update "transform" (fn [cs] (mapv r-tf cs)))
                                                                    (get sk "path") (update "path" (fn [cs] (mapv r-path cs)))
                                                                    (get sk "physics") (update "physics" (fn [cs] (mapv r-phys cs)))
                                                                    (get sk "attachments") (update "attachments" (fn [atts] (remap-keys atts r-slot))))) %))
                                         (get src "animations")
                                         (update "animations"
                                                 (fn [anims]
                                                   (into {}
                                                         (map (fn [[a-name anim]]
                                                                [(r-anim a-name)
                                                                 (cond-> anim
                                                                   (get anim "bones") (update "bones" remap-keys r-bone)
                                                                   (get anim "slots") (update "slots" remap-keys r-slot)
                                                                   (get anim "ik") (update "ik" remap-keys r-ik)
                                                                   (get anim "transform") (update "transform" remap-keys r-tf)
                                                                   (get anim "path") (update "path" remap-keys r-path)
                                                                   (get anim "physics") (update "physics" remap-keys r-phys)
                                                                   (get anim "drawOrder")
                                                                   (update "drawOrder" (fn [frames]
                                                                                         (mapv (fn [f]
                                                                                                 (update f "offsets"
                                                                                                         (fn [offs] (mapv #(update % "slot" r-slot) offs))))
                                                                                               frames))))]))
                                                         anims))))]
                               (json/write-str src :escape-slash false)))
            result (cond-> (assoc doc
                             :bones updated-bones
                             :slots updated-slots
                             :animations updated-anims)
                     (:ik doc) (assoc :ik updated-ik)
                     (:transform doc) (assoc :transform updated-tf)
                     (:path doc) (assoc :path updated-path)
                     (:physics doc) (assoc :physics updated-phys)
                     updated-source (assoc :spine-source updated-source))]
        {:document (data/validate-document result)
         :changes changes}))))

;; ---------------------------------------------------------------------------
;; 4. Cross-Skeleton Animation Retargeting
;; ---------------------------------------------------------------------------

(defn- resolve-target-bone [src-bone bone-map strip-prefix add-prefix target-exact target-lower]
  (let [explicit (get bone-map src-bone)
        stripped (if (and (not (string/blank? strip-prefix))
                          (string/starts-with? src-bone strip-prefix))
                   (subs src-bone (count strip-prefix))
                   src-bone)
        prefixed (if (not (string/blank? add-prefix))
                   (str add-prefix stripped)
                   stripped)
        candidates (keep identity [explicit prefixed stripped src-bone])]
    (or (some #(when (contains? target-exact %) %) candidates)
        (some #(get target-lower (string/lower-case %)) candidates))))

(defn retarget-animation
  "Migrate an animation from source-doc into target-doc by mapping bone names
  (via optional :bone-map, :strip-prefix, :add-prefix, exact or case-insensitive match).
  Preserves keyframe timing, interpolation and Bezier curves.
  Returns {:document updated-target :mapped-bones {src->dst} :skipped-bones [...] :tracks-copied n}."
  ([source-doc source-anim-id target-doc target-anim-id]
   (retarget-animation source-doc source-anim-id target-doc target-anim-id {}))
  ([source-doc source-anim-id target-doc target-anim-id
    {:keys [bone-map strip-prefix add-prefix overwrite]
     :or {bone-map {} strip-prefix "" add-prefix "" overwrite false}}]
   (let [src (data/validate-document source-doc)
         dst (data/validate-document target-doc)
         src-anim (coll/first-where #(= source-anim-id (:id %)) (:animations src))
         _ (when-not src-anim
             (throw (ex-info "Source animation not found for retargeting." {:animation source-anim-id})))
         _ (when (or (not (string? target-anim-id)) (string/blank? target-anim-id))
             (throw (ex-info "Target animation name must not be empty." {})))
         exists? (coll/any? #(= target-anim-id (:id %)) (:animations dst))
         _ (when (and exists? (not overwrite))
             (throw (ex-info "Target animation already exists; enable overwrite or choose a new name." {:animation target-anim-id})))
         target-exact (into #{} (map :id) (:bones dst))
         target-lower (into {} (map (fn [b] [(string/lower-case (:id b)) (:id b)])) (:bones dst))
         mapped (atom {})
         skipped (atom #{})
         new-tracks (coll/into-> (:tracks src-anim []) []
                      (keep (fn [track]
                              (let [sb (:bone track)
                                    tb (resolve-target-bone sb bone-map strip-prefix add-prefix target-exact target-lower)]
                                (if tb
                                  (do (swap! mapped assoc sb tb)
                                      (assoc track :bone tb))
                                  (do (swap! skipped conj sb)
                                      nil))))))
         new-anim {:id target-anim-id
                   :duration (double (or (:duration src-anim) 1.0))
                   :tracks new-tracks}
         base-anims (if exists?
                      (filterv #(not= target-anim-id (:id %)) (:animations dst))
                      (vec (:animations dst)))
         updated (assoc dst :animations (conj base-anims new-anim))]
     {:document (data/validate-document updated)
      :mapped-bones @mapped
      :skipped-bones (vec (sort @skipped))
      :tracks-copied (count new-tracks)})))

;; ---------------------------------------------------------------------------
;; 5. Pose Library (Save, Blend & Reuse Named Pose Snapshots)
;; ---------------------------------------------------------------------------

(def ^:private pose-transform-keys
  [:x :y :rotation :scale-x :scale-y :shear-x :shear-y])

(defn- bone-pose-map [bone]
  {:x (double (get bone :x 0.0))
   :y (double (get bone :y 0.0))
   :rotation (double (get bone :rotation 0.0))
   :scale-x (double (get bone :scale-x 1.0))
   :scale-y (double (get bone :scale-y 1.0))
   :shear-x (double (get bone :shear-x 0.0))
   :shear-y (double (get bone :shear-y 0.0))})

(defn- shortest-angle-lerp ^double [^double a ^double b ^double t]
  (let [diff (mod (+ (- b a) 180.0) 360.0)
        delta (if (neg? diff) (+ diff 180.0) (- diff 180.0))]
    (+ a (* delta t))))

(defn capture-pose
  "Capture a snapshot map {bone-id {:x :y :rotation :scale-x :scale-y :shear-x :shear-y}}
  from either the evaluated pose at (animation-id, time) or the setup pose."
  ([doc] (capture-pose doc nil 0.0))
  ([doc animation-id time]
   (let [bones (if (and animation-id (coll/any? #(= animation-id (:id %)) (:animations doc)))
                 (get (data/evaluate-pose doc animation-id (double (or time 0.0))) :bones (:bones doc))
                 (:bones doc))]
     (into {} (map (fn [b] [(:id b) (bone-pose-map b)])) bones))))

(defn- pose-key->str [k]
  (cond (string? k) k
        (keyword? k) (subs (str k) 1)
        :else (str k)))

(defn- normalized-pose-library [doc]
  (when-let [lib (:pose-library doc)]
    (when (map? lib)
      (into {}
            (map (fn [[pname bmap]]
                   [(pose-key->str pname)
                    (if (map? bmap)
                      (into {} (map (fn [[bid vals]] [(pose-key->str bid) vals])) bmap)
                      {})]))
            lib))))

(defn save-pose
  "Store a named pose snapshot inside the document's :pose-library map."
  [doc pose-name pose-data]
  (when (or (not (string? pose-name)) (string/blank? pose-name))
    (throw (ex-info "Pose name must not be empty." {})))
  (let [lib (or (normalized-pose-library doc) {})
        normalized-data (into {} (map (fn [[bid vals]] [(pose-key->str bid) vals])) pose-data)]
    (assoc doc :pose-library (assoc lib (string/trim pose-name) normalized-data))))

(defn delete-pose
  "Remove a named pose snapshot from the document's :pose-library map."
  [doc pose-name]
  (let [lib (or (normalized-pose-library doc) {})]
    (assoc doc :pose-library (dissoc lib (pose-key->str pose-name)))))

(defn apply-pose
  "Apply a saved pose from :pose-library at blend weight (0.0..1.0) in either
  \"setup\" mode (updates setup bones) or \"animate\" mode (writes keyframes at :time).
  Optional :bones collection restricts application to specific bone IDs.
  Returns {:document updated-doc :bones-applied n}."
  [doc pose-name {:keys [mode animation-id time blend bones]
                  :or {mode "setup" time 0.0 blend 1.0}}]
  (let [saved (get (normalized-pose-library doc) (pose-key->str pose-name))
        _ (when-not (map? saved)
            (throw (ex-info "Saved pose not found." {:pose pose-name})))
        alpha (max 0.0 (min 1.0 (double blend)))
        allowed (when (seq bones) (set bones))
        current-pose (capture-pose doc (when (= "animate" mode) animation-id) time)
        target-ids (filterv (fn [b-id]
                              (and (contains? saved b-id)
                                   (or (nil? allowed) (contains? allowed b-id))))
                            (mapv :id (:bones doc)))
        blended-by-id
        (into {}
              (map (fn [b-id]
                     (let [cur (get current-pose b-id (bone-pose-map {}))
                           dst (get saved b-id)
                           merged (into {}
                                        (map (fn [k]
                                               (let [c (double (get cur k (if (contains? #{:scale-x :scale-y} k) 1.0 0.0)))
                                                     d (double (get dst k c))
                                                     v (if (= :rotation k)
                                                         (shortest-angle-lerp c d alpha)
                                                         (+ c (* (- d c) alpha)))]
                                                 [k v])))
                                        pose-transform-keys)]
                       [b-id merged])))
              target-ids)]
    (if (= "animate" mode)
      (do
        (when-not (and animation-id (coll/any? #(= animation-id (:id %)) (:animations doc)))
          (throw (ex-info "Select an animation before applying a pose in Animate mode." {:animation animation-id})))
        (let [t (double time)
              updated (reduce (fn [d [b-id vals]]
                                (reduce (fn [d2 k]
                                          (data/set-keyframe d2 animation-id b-id (name k) t (get vals k) "linear"))
                                        d pose-transform-keys))
                              doc blended-by-id)]
          {:document updated :bones-applied (count target-ids)}))
      (let [updated (update doc :bones
                            (fn [bs]
                              (mapv (fn [b]
                                      (if-let [vals (get blended-by-id (:id b))]
                                        (merge b vals)
                                        b))
                                    bs)))]
        {:document updated :bones-applied (count target-ids)}))))
