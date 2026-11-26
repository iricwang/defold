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

(ns editor.skeletal-animation-linter
  "Static rig & export health analyzer for skeletal animation documents.
  Detects GPU skinning weight hazards, clipping complexity, high-density meshes,
  orphan bones, empty slots, two-color material requirements, and missing audio."
  (:require [clojure.string :as string]
            [editor.skeletal-animation-audio :as audio]
            [util.coll :as coll]))

(set! *warn-on-reflection* true)

(defn- collect-all-attachments [doc]
  (let [from-slots (keep (fn [slot]
                           (when-let [att (:attachment slot)]
                             {:slot-id (:id slot) :skin "default" :attachment att}))
                         (:slots doc))
        from-skins (for [skin (:skins doc)
                         [slot-id att-map] (:attachments skin)
                         [att-name att] att-map]
                     {:slot-id slot-id :skin (:id skin) :name att-name :attachment att})]
    (if (seq from-skins)
      (vec from-skins)
      (vec from-slots))))

(defn- referenced-bone-ids [doc all-attachments]
  (let [parent-bones (into #{} (keep :parent) (:bones doc))
        slot-bones (into #{} (keep :bone) (:slots doc))
        ik-bones (into #{} (mapcat (fn [c] (conj (vec (:bones c)) (:target c)))) (:ik-constraints doc))
        tf-bones (into #{} (mapcat (fn [c] (conj (vec (:bones c)) (:target c)))) (:transform-constraints doc))
        path-bones (into #{} (mapcat :bones) (:path-constraints doc))
        phys-bones (into #{} (keep :bone) (:physics-constraints doc))
        weight-bones (into #{}
                           (for [{:keys [attachment]} all-attachments
                                 influences (:weights attachment)
                                 inf influences
                                 :when (pos? (double (:weight inf 0.0)))]
                             (:bone inf)))]
    (into #{} cat [parent-bones slot-bones ik-bones tf-bones path-bones phys-bones weight-bones])))

(defn lint-document
  "Run health checks on a skeletal animation document.
  Returns a vector of issue maps {:severity :error|:warning|:info :code :message :kind :id}."
  ([doc] (lint-document doc nil))
  ([doc project-root]
   (let [issues (transient [])
         add! (fn [severity code message kind id]
                (conj! issues {:severity severity :code code :message message :kind kind :id id}))
         slot-ids (into #{} (map :id) (:slots doc))
         all-atts (collect-all-attachments doc)
         seen-att-keys (atom #{})]

     ;; 1. Attachment geometry & weight checks
     (doseq [{:keys [slot-id skin attachment]} all-atts
             :let [att-type (:type attachment)
                   att-key [slot-id (:id attachment) (:path attachment) att-type]]
             :when (and attachment (not (contains? @seen-att-keys att-key)))]
       (swap! seen-att-keys conj att-key)
       (case att-type
         "mesh"
         (let [verts (:vertices attachment)
               v-count (count verts)
               tri-count (quot (count (:triangles attachment)) 3)
               weights (:weights attachment)]
           (when (or (> v-count 100) (> tri-count 150))
             (add! :warning :high-density-mesh
                   (str "Slot '" slot-id "' (" skin ") has a high-density mesh (" v-count " vertices, " tri-count " triangles).")
                   :slot slot-id))
           (when (seq weights)
             (let [over-limit (count (filter #(> (count %) 4) weights))
                   zero-weight (count (filter (fn [infs]
                                                (<= (transduce (map #(double (:weight % 0.0))) + 0.0 infs) 1.0e-6))
                                              weights))]
               (when (pos? over-limit)
                 (add! :warning :excess-bone-weights
                       (str "Slot '" slot-id "' mesh has " over-limit " vertex(es) with > 4 bone influences (consider pruning weights).")
                       :slot slot-id))
               (when (pos? zero-weight)
                 (add! :error :zero-weight-vertex
                       (str "Slot '" slot-id "' mesh has " zero-weight " vertex(es) with zero total bone weight.")
                       :slot slot-id)))))

         "clipping"
         (let [v-count (count (:vertices attachment))
               end-slot (:end attachment)]
           (when (> v-count 8)
             (add! :warning :complex-clipping
                   (str "Clipping polygon on slot '" slot-id "' has " v-count " vertices (> 8 degrades runtime draw performance).")
                   :slot slot-id))
           (when (and (not (string/blank? end-slot)) (not (contains? slot-ids end-slot)))
             (add! :warning :clipping-missing-end
                   (str "Clipping attachment on slot '" slot-id "' references missing end slot '" end-slot "'.")
                   :slot slot-id)))

         nil))

     ;; 2. Empty slots
     (let [slots-with-skin-att (into #{}
                                     (for [skin (:skins doc)
                                           [s-id atts] (:attachments skin)
                                           :when (pos? (count atts))]
                                       s-id))]
       (doseq [slot (:slots doc)]
         (when (and (nil? (:attachment slot))
                    (not (contains? slots-with-skin-att (:id slot))))
           (add! :info :empty-slot
                 (str "Slot '" (:id slot) "' has no default or skin attachments.")
                 :slot (:id slot)))))

     ;; 3. Orphan bones
     (let [used-bones (referenced-bone-ids doc all-atts)
           root-id (:id (first (:bones doc)))]
       (doseq [bone (:bones doc)
               :let [b-id (:id bone)]
               :when (and (not= b-id root-id) (not (contains? used-bones b-id)))]
         (add! :info :orphan-bone
               (str "Bone '" b-id "' has no child bones, slots, constraints, or mesh weights.")
               :bone b-id)))

     ;; 4. Two-color tint advisory
     (let [has-dark-slot (coll/any? #(not (string/blank? (:dark %))) (:slots doc))
           has-dark-anim (coll/any? (fn [anim]
                                      (coll/any? (fn [[_ st]]
                                                   (or (seq (:rgba2 st)) (seq (:rgb2 st))))
                                                 (:slots anim)))
                                    (:animations doc))]
       (when (or has-dark-slot has-dark-anim)
         (add! :info :two-color-tint-used
               "Document uses two-color dark tinting. Enable 'Two-Color Material' on export for runtime dark tint rendering."
               :document nil)))

     ;; 5. Missing event audio files
     (when project-root
       (doseq [ev (:events doc)
               :let [audio-path (:audio ev)]
               :when (not (string/blank? audio-path))]
         (let [resolved (try (audio/resolve-file project-root doc audio-path)
                             (catch Exception _ nil))]
           (when-not (and resolved (.isFile ^java.io.File resolved))
             (add! :error :missing-event-audio
                   (str "Event '" (:id ev) "' references missing audio file: " audio-path)
                   :event (:id ev))))))

     (persistent! issues))))

(defn summarize
  "Return counts of {:errors :warnings :infos :total} for a lint issue list."
  [issues]
  (reduce (fn [acc {:keys [severity]}]
            (-> acc
                (update :total inc)
                (update (case severity
                          :error :errors
                          :warning :warnings
                          :infos)
                        inc)))
          {:errors 0 :warnings 0 :infos 0 :total 0}
          issues))

(defn- prune-vertex-influences [influences max-bones]
  (if (<= (count influences) max-bones)
    influences
    (let [top (vec (take max-bones (sort-by #(- (double (:weight % 0.0))) influences)))
          total (transduce (map #(double (:weight % 0.0))) + 0.0 top)]
      (if (pos? total)
        (mapv #(update % :weight (fn [w] (/ (double w) total))) top)
        top))))

(defn- prune-attachment-weights [att max-bones pruned-counter]
  (if (and (= "mesh" (:type att)) (seq (:weights att)))
    (let [new-weights (mapv (fn [infs]
                              (if (> (count infs) max-bones)
                                (do (swap! pruned-counter inc)
                                    (prune-vertex-influences infs max-bones))
                                infs))
                            (:weights att))]
      (assoc att :weights new-weights))
    att))

(defn quick-fix-document
  "Automatically fix safe Rig Health issues:
   1. Prune mesh vertices with > 4 bone weights down to top-4 normalized weights.
   2. Remove empty slots (not referenced by skins, path constraints, or clipping ends).
   3. Remove non-root orphan bones with no children, slots, constraints, or weights.
  Returns {:document fixed-doc :fixes [{:code :count :message} ...]}."
  [doc]
  (let [pruned-verts (atom 0)
        doc1 (-> doc
                 (update :slots (fn [slots]
                                  (mapv #(if (:attachment %)
                                           (update % :attachment prune-attachment-weights 4 pruned-verts)
                                           %)
                                        slots)))
                 (update :skins (fn [skins]
                                  (mapv (fn [sk]
                                          (update sk :attachments
                                                  (fn [smap]
                                                    (into {}
                                                          (map (fn [[sid amap]]
                                                                 [sid (into {}
                                                                            (map (fn [[aname att]]
                                                                                   [aname (prune-attachment-weights att 4 pruned-verts)]))
                                                                            amap)]))
                                                          smap))))
                                        skins))))
        slots-with-skin-att (into #{}
                                  (for [skin (:skins doc1)
                                        [s-id atts] (:attachments skin)
                                        :when (pos? (count atts))]
                                    s-id))
        protected-slots (into slots-with-skin-att
                              (concat (keep :target (:path-constraints doc1))
                                      (keep #(get-in % [:attachment :end]) (:slots doc1))))
        kept-slots (filterv (fn [s] (or (some? (:attachment s)) (contains? protected-slots (:id s)))) (:slots doc1))
        removed-slots (- (count (:slots doc1)) (count kept-slots))
        doc2 (assoc doc1 :slots kept-slots)
        all-atts (collect-all-attachments doc2)
        used-bones (referenced-bone-ids doc2 all-atts)
        root-id (:id (first (:bones doc2)))
        kept-bones (filterv (fn [b] (or (= (:id b) root-id) (contains? used-bones (:id b)))) (:bones doc2))
        removed-bones (- (count (:bones doc2)) (count kept-bones))
        doc3 (assoc doc2 :bones kept-bones)
        fixes (cond-> []
                (pos? @pruned-verts)
                (conj {:code :excess-bone-weights
                       :count @pruned-verts
                       :message (str "Pruned " @pruned-verts " vertex(es) down to <= 4 bone weights.")})
                (pos? removed-slots)
                (conj {:code :empty-slot
                       :count removed-slots
                       :message (str "Removed " removed-slots " empty slot(s).")})
                (pos? removed-bones)
                (conj {:code :orphan-bone
                       :count removed-bones
                       :message (str "Removed " removed-bones " orphan bone(s).")}))]
    {:document doc3
     :fixes fixes}))
