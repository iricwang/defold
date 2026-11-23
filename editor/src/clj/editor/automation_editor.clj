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

(ns editor.automation-editor
  (:require [dynamo.graph :as g]
            [editor.craft-project :as craft]
            [editor.editor-extensions.graph :as ext-graph]
            [editor.editor-extensions.runtime :as rt]
            [editor.properties :as properties]
            [editor.resource :as resource]
            [editor.resource-node :as resource-node]
            [editor.scene :as scene]
            [editor.types :as types]
            [util.coll :as coll]
            [util.digest :as digest]))

(set! *warn-on-reflection* true)

(def ^:private writable #{"position" "rotation" "scale" "size" "manual_size" "text" "enabled" "visible"
                          "pivot" "x_anchor" "y_anchor" "adjust_mode" "size_mode" "alpha"})

(defn- history-revision []
  (digest/string->sha256-hex (pr-str (g/undo-stack-revisions))))

(defn snapshot [service path]
  (let [result (craft/snapshot service path)
        project (:project service)
        scene (craft/ensure-gui-loaded! project path)]
    (assoc result :historyRevision (history-revision)
           :nodes (g/with-auto-evaluation-context context
                    (mapv (fn [{:keys [ref] :as node}]
                            (assoc (dissoc node :ref :parent-ref) :values
                                   (into {} (keep (fn [property]
                                                    (when-let [getter (ext-graph/ext-value-getter ref property project context)]
                                                      [property (getter)])))
                                         writable)))
                          (craft/gui-nodes project scene))))))

(def ^:private selection-edit-types
  #{g/Str g/Bool g/Int g/Num types/Vec2 types/Vec3 types/Vec4 types/Color
    :slider :multi-line-text :choicebox 'editor.resource.Resource})

(defn- inspector-properties [id root ctx]
  (coll/into-> (:properties (g/node-value id :_properties ctx)) (sorted-map)
    (keep (fn [[key prop]]
            (when (and (simple-keyword? key)
                       (properties/visible? prop)
                       (not (properties/read-only? prop))
                       (contains? selection-edit-types (properties/property-edit-type-id prop))
                       (:node-id prop)
                       (= root (resource-node/owner-resource-node-id (:basis ctx) (:node-id prop))))
              [(name key) (assoc prop :prop-kw (:prop-kw prop key))])))))

(defn selection [service]
  (g/with-auto-evaluation-context ctx
    (let [basis (:basis ctx)
          app (:app-view service)
          localize (or (:localization service) str)
          view (g/node-value app :active-view ctx)
          asset (g/node-value app :active-resource ctx)
          root (g/node-value app :active-resource-node ctx)]
      (when-not (and view asset (or (g/node-instance? basis scene/SceneView view)
                                    (g/node-instance? basis scene/PreviewView view)))
        (craft/fail! "NO_ACTIVE_SCENE" "Select an object in an open scene view" {}))
      (let [path (resource/proj-path asset)
            ids (g/node-value app :selected-node-ids ctx)
            _ (when (< 64 (count ids))
                (craft/fail! "SELECTION_LIMIT" "Select at most 64 scene objects" {}))
            nodes (mapv
                    (fn selected-object [id]
                      (when-not (g/node-exists? basis id)
                        (craft/fail! "EDITOR_CONFLICT" "Selection is no longer available" {}))
                      (let [props (when (and (resource/editable? asset) (not (resource/read-only? asset)))
                                    (inspector-properties id root ctx))
                            values (coll/into-> props (sorted-map)
                                     (map (fn [[key prop]]
                                            (let [to (:to (ext-graph/edit-type-id->value-converter (properties/property-edit-type-id prop)))]
                                              [key (some-> (properties/value prop) to)]))))]
                        {:ref (str id)
                         :label (localize (:label (g/node-value id :node-outline ctx)))
                         :values values}))
                    ids)
            session (craft/session-id service)]
        {:editorSessionId session
         :path path
         :nodes nodes
         :historyRevision (history-revision)
         :editorGraphRevision (digest/string->sha256-hex (pr-str [session view path nodes]))}))))

(defn- check-baseline! [current request]
  (when-not (= (:editorSessionId current) (:editorSessionId request))
    (craft/fail! "EDITOR_SESSION_CHANGED" "Obtain a new snapshot after restarting the editor" {}))
  (when-not (and (= (:path current) (:path request))
                 (= (:editorGraphRevision current) (:expectedRevision request))
                 (= (:historyRevision current) (:expectedHistory request)))
    (craft/fail! "EDITOR_CONFLICT" "The editor or undo history changed; inspect a new snapshot" {}))
  current)

(defn- target-snapshot [service path selected]
  (if selected (selection service) (snapshot service path)))

(defn- selected-property-steps [service allowed runtime context {:keys [ref property value]}]
  (when-not (contains? (get allowed ref) property)
    (craft/fail! "INVALID_PROPERTY" "Select an editable node and a supported property" {:property property}))
  (let [root (g/node-value (:app-view service) :active-resource-node context)
        prop (get (inspector-properties (Long/parseLong ref) root context) property)
        edit-type (properties/property-edit-type prop)
        from (:from (ext-graph/edit-type-id->value-converter (properties/edit-type-id edit-type)))]
    (properties/set-value context prop (from (rt/->lua value) runtime edit-type (:project service) context))))

(defn- gui-property-steps [project nodes runtime context {:keys [id property value]}]
  (let [node (get nodes id)]
    (when-not (and node (contains? writable property))
      (craft/fail! "INVALID_PROPERTY" "Expected an existing GUI node and a supported base-layout property" {:id id :property property}))
    (if-let [setter (ext-graph/ext-lua-value-setter node property runtime project context)]
      (setter (rt/->lua value))
      (craft/fail! "READ_ONLY_PROPERTY" "Property is not writable in the current view" {:property property}))))

(defn- apply-edit! [service request selected]
  (let [path (:path request)
        current (check-baseline! (target-snapshot service path selected) request)
        project (:project service)
        allowed (when selected (coll/into-> (:nodes current) {} (map (juxt :ref :values))))
        gui-nodes (when-not selected
                    (coll/into-> (craft/gui-nodes project (craft/ensure-gui-loaded! project path)) {}
                      (map (juxt :id :ref))))
        runtime (rt/make)
        operation (:operationId request)
        state (:automation-state service)]
    (when-not (and (string? operation) (<= 1 (count operation) 128) state
                   (vector? (:changes request)) (<= 1 (count (:changes request)) 64))
      (craft/fail! "INVALID_REQUEST" "Expected 1-64 property changes and an operation ID" {}))
    (when (contains? @state operation)
      (craft/fail! "OPERATION_EXISTS" "Do not repeat an editor operation" {}))
    (when (<= 1024 (count @state))
      (craft/fail! "OPERATION_LIMIT" "Editor automation receipt limit reached" {}))
    (let [steps (g/with-auto-evaluation-context context
                  (let [prepare (if selected
                                  (partial selected-property-steps service allowed runtime context)
                                  (partial gui-property-steps project gui-nodes runtime context))]
                    (coll/into-> (:changes request) [] (mapcat prepare))))
          before (history-revision)]
      (try
        (g/transact (into (into (vec (g/operation-sequence operation))
                                (g/operation-label (if selected "Edit selected scene objects" "Game automation GUI edit"))) steps))
        (let [after (history-revision)]
          (when (= before after)
            (craft/fail! "NO_CHANGE" "The transaction did not change the document" {}))
          (swap! state assoc operation {:path path :selected selected :state :applied :history after})
          (assoc (target-snapshot service path selected) :operationId operation :transactionState "applied"))
        (catch Exception error
          (swap! state dissoc operation)
          (g/cancel! :undo/global operation)
          (throw error))))))

(defn edit! [service request]
  (apply-edit! service request false))

(defn edit-selection! [service request]
  (apply-edit! service request true))

(defn history! [service request]
  (let [operation (:transactionId request)
        record (get @(:automation-state service) operation)
        action (:action request)]
    (check-baseline! (target-snapshot service (:path request) (:selected record)) request)
    (when-not (and record (= (:path request) (:path record))
                   (= (:history record) (history-revision))
                   (or (and (= "undo" action) (= :applied (:state record)))
                       (and (= "redo" action) (= :undone (:state record)))))
      (craft/fail! "UNDO_CONFLICT" "Only the unchanged top automation transaction can be undone or redone" {}))
    (case action
      "undo" (g/undo! :undo/global)
      "redo" (g/redo! :undo/global))
    (let [next-state (if (= action "undo") :undone :applied)]
      (swap! (:automation-state service) assoc operation (assoc record :state next-state :history (history-revision)))
      (assoc (target-snapshot service (:path request) (:selected record)) :operationId operation :transactionState (name next-state)))))
